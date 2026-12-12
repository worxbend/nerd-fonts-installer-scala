package io.worxbend.nerdfonts.http

import io.worxbend.nerdfonts.Deadline

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.ListHasAsScala
import scala.util.Using

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import zio.Chunk
import zio.IO
import zio.Promise
import zio.Scope
import zio.UIO
import zio.ZIO
import zio.ZLayer
import zio.durationInt
import zio.http.ClientSSLConfig
import zio.http.ConnectionPoolConfig
import zio.http.URL
import zio.test.SmartAssertionOps
import zio.test.Spec
import zio.test.TestAspect
import zio.test.TestEnvironment
import zio.test.TestLensAnyOps
import zio.test.TestLensEitherOps
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/**
 * `ZioHttpClient` against a loopback `HttpServer`: no network leaves the machine, but the real zio-http /
 * Netty stack, its header handling and its exceptions are exercised.
 *
 * The old JDK adapter's `wrapsInterrupt` tests have no equivalent here: that was a workaround for
 * `java.net.http`'s habit of reporting a `Thread.interrupt()` as a plain `IOException`, which the
 * `HttpClient`'s caller had to unwrap by hand to keep interruption working. zio-http's Netty transport is
 * driven by ZIO's own fiber interruption, so there is no such wrapping left to unit test.
 */
object ZioHttpClientSuite extends ZIOSpecDefault:
  private val limit = ByteLimit.bytes(64)

  final private case class Served(
      status: Int,
      body: String,
      contentLength: Option[Long] = None,
      location: Option[String] = None,
      chunked: Boolean = false,
  )

  final private case class RedirectObservation(
      result: Either[HttpError, String],
      targetPath: Option[String],
      originCredentials: Map[String, String],
      credentials: Map[String, String],
      keptHeaders: Map[String, Option[String]],
  )

  private val keptRedirectHeaders: List[String] = List("Accept", "User-Agent")
  private val octetStreamMime: String           = "application/octet-stream"

  private def observeTwoServerRedirect(
      locationFor: String => String,
      sentCredentials: Map[String, String] = credentials,
  ): ZIO[HttpClient, Nothing, RedirectObservation] =
    val seenByOrigin = AtomicReference(Map.empty[String, String])
    val seenByTarget = AtomicReference(Map("not" -> "reached"))
    val keptByTarget = AtomicReference(Map.empty[String, Option[String]])
    val targetPath   = AtomicReference(Option.empty[String])
    ZIO.scoped:
      for
        target <- serving: exchange =>
                    targetPath.set(Option(exchange.getRequestURI.getPath))
                    seenByTarget.set(credentialsOf(exchange))
                    keptByTarget.set(
                      keptRedirectHeaders
                        .map(name => name -> Option(exchange.getRequestHeaders.getFirst(name)))
                        .toMap,
                    )
                    Served(200, "arrived")
        origin <- serving: exchange =>
                    seenByOrigin.set(credentialsOf(exchange))
                    Served(302, "", location = Some(locationFor(target)))
        client <- ZIO.service[HttpClient]
        request = HttpRequest(Url(s"$origin/asset"), sentCredentials + ("Accept" -> octetStreamMime))
        result <- client.getString(request, limit).either
      yield RedirectObservation(
        result,
        targetPath.get(),
        seenByOrigin.get(),
        seenByTarget.get(),
        keptByTarget.get(),
      )

  private def withServer[A](respond: HttpExchange => Served)(
      test: (HttpClient, Url) => IO[Nothing, A],
  ): ZIO[HttpClient, Nothing, A] = ZIO.scoped:
    for
      origin <- serving(respond)
      client <- ZIO.service[HttpClient]
      result <- test(client, Url(s"$origin/asset"))
    yield result

  final private case class RunningServer(server: HttpServer, executor: ExecutorService):
    def stop(): Unit =
      server.stop(0)
      val _ = executor.shutdownNow()

    def port: Int = server.getAddress.getPort

  /** A loopback server stopped with the scope; yields its origin, `http://127.0.0.1:<port>`. */
  private def serving(respond: HttpExchange => Served): ZIO[Scope, Nothing, String] =
    servingExchange(exchange => writeServed(exchange, respond(exchange)))

  /** A loopback server with an explicit multi-threaded executor, allowing concurrent or stalling exchanges. */
  private def servingExchange(handle: HttpExchange => Unit): ZIO[Scope, Nothing, String] =
    servingRaw("http", HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0), handle).orDie

  /**
   * Starts a server whose handler receives a scope-released `release` latch; the finalizer opening `release`
   * is registered after the server so `release.countDown()` runs before `server.stop(0)`.
   */
  private def servingStallable(
      handle: (HttpExchange, CountDownLatch) => Unit,
  ): ZIO[Scope, Nothing, String] =
    for
      release <- ZIO.succeed(CountDownLatch(1))
      origin  <- servingExchange(exchange => handle(exchange, release))
      _       <- ZIO.addFinalizer(ZIO.succeed(release.countDown()))
    yield origin

  private def servingRaw(
      scheme: String,
      createServer: => HttpServer,
      handle: HttpExchange => Unit,
  ): ZIO[Scope, Throwable, String] = ZIO
    .acquireRelease(ZIO.attemptBlockingIO(startRawServer(createServer, handle)))(running =>
      ZIO.attemptBlocking(running.stop()).orDie,
    )
    .map(running => s"$scheme://127.0.0.1:${running.port}")

  private def startRawServer(
      createServer: => HttpServer,
      handle: HttpExchange => Unit,
  ): RunningServer =
    val server   = createServer
    val executor = Executors.newCachedThreadPool()
    server.setExecutor(executor)
    server.createContext("/", exchange => handle(exchange))
    server.start()
    RunningServer(server, executor)

  private def awaitQuietly(latch: CountDownLatch): Unit =
    try latch.await()
    catch case _: InterruptedException => ()

  private def awaitLatch(latch: CountDownLatch): IO[Nothing, Unit] =
    ZIO.attemptBlockingInterrupt(latch.await()).orDie

  private def streamChunkedThenStall(
      exchange: HttpExchange,
      status: Int,
      release: CountDownLatch,
      initialBody: String = "partial-chunk",
  ): Unit =
    try
      exchange.sendResponseHeaders(status, 0L)
      val out = exchange.getResponseBody
      out.write(initialBody.getBytes(StandardCharsets.UTF_8))
      out.flush()
      awaitQuietly(release)
      out.close()
    catch case _: IOException => ()

  /**
   * Wraps `client` with a fresh `Promise` completed when the consumer receives the first non-empty response
   * chunk, proving the client is actively mid-body without racing a server-side flush or a fixed sleep.
   */
  private def withFirstChunkSignal(client: HttpClient): UIO[(HttpClient, Promise[Nothing, Unit])] = Promise
    .make[Nothing, Unit]
    .map: chunkReceived =>
      val wrapped = new HttpClient:
        def get(
            request: HttpRequest,
            limit: ByteLimit,
            overflow: Overflow,
        ): ZIO[Scope, HttpError, HttpResponse] = client
          .get(request, limit, overflow)
          .map: response =>
            response.copy(
              body = response.body.tapChunks: chunk =>
                if chunk.nonEmpty then chunkReceived.succeed(()).unit else ZIO.unit,
            )
      (wrapped, chunkReceived)

  private def assertCrossOriginHostReplaced(
      headerName: String,
  ): ZIO[HttpClient, Nothing, zio.test.TestResult] =
    val seenByOrigin = AtomicReference(Option.empty[String])
    val seenByTarget = AtomicReference(Option.empty[String])
    ZIO.scoped:
      for
        target        <- serving: exchange =>
                           seenByTarget.set(Option(exchange.getRequestHeaders.getFirst("Host")))
                           Served(200, "arrived")
        origin        <- serving: exchange =>
                           seenByOrigin.set(Option(exchange.getRequestHeaders.getFirst("Host")))
                           Served(302, "", location = Some(s"$target/landing"))
        client        <- ZIO.service[HttpClient]
        originHostPort = origin.stripPrefix("http://")
        targetHostPort = target.stripPrefix("http://")
        result        <- client
                           .getString(HttpRequest(Url(s"$origin/asset"), Map(headerName -> originHostPort)), limit)
                           .either
      yield assertTrue(
        result == Right("arrived"),
        seenByOrigin.get().contains(originHostPort),
        seenByTarget.get().contains(targetHostPort),
      )

  private def assertRejectedRequestsReleasePool(
      fetch: (HttpClient, HttpRequest) => ZIO[Scope, HttpError, String],
  ): ZIO[HttpClient, Nothing, zio.test.TestResult] =
    val respond: HttpExchange => Served = exchange =>
      exchange.getRequestURI.getPath match
        case "/not-found" => Served(404, "missing " * 10, chunked = true)
        case "/too-large" => Served(200, "x" * 100, contentLength = Some(100L))
        case _            => Served(200, "ok")
    val paths                           = List.fill(12)(List("/not-found", "/too-large")).flatten
    val expected                        =
      List.fill(12)(List(Left(HttpError.Status(404)), Left(HttpError.TooLarge(limit, Some(100L))))).flatten
    ZIO.scoped:
      for
        origin   <- serving(respond)
        client   <- ZIO.service[HttpClient]
        results  <- ZIO
                      .foreach(paths)(path => fetch(client, HttpRequest(Url(s"$origin$path"))).either)
                      .timeout(10.seconds)
        followUp <- fetch(client, HttpRequest(Url(s"$origin/ok"))).either.timeout(10.seconds)
      yield assertTrue(results.contains(expected), followUp.contains(Right("ok")))

  private def assertOverLimitStreamsReleasePool[A](
      fetch: (HttpClient, HttpRequest) => ZIO[Scope, HttpError, A],
      followUpFetch: (HttpClient, HttpRequest) => ZIO[Scope, HttpError, String],
  ): ZIO[HttpClient, Nothing, zio.test.TestResult] =
    val paths    = List.fill(12)(List("/over-chunked", "/over-stall")).flatten
    val expected = List.fill(24)(Left(HttpError.TooLarge(limit, None)))
    ZIO.scoped:
      for
        origin   <- servingStallable: (exchange, release) =>
                      exchange.getRequestURI.getPath match
                        case "/over-chunked" => writeServed(exchange, Served(200, "x" * 65, chunked = true))
                        case "/over-stall"   =>
                          streamChunkedThenStall(exchange, 200, release, initialBody = "x" * 65)
                        case "/after"        => writeServed(exchange, Served(200, "still-healthy"))
                        case _               => writeServed(exchange, Served(404, "unexpected"))
        client   <- ZIO.service[HttpClient]
        results  <- ZIO
                      .foreach(paths)(path => fetch(client, HttpRequest(Url(s"$origin$path"))).either)
                      .timeout(10.seconds)
        followUp <- followUpFetch(client, HttpRequest(Url(s"$origin/after"))).either.timeout(10.seconds)
      yield assertTrue(results.contains(expected), followUp.contains(Right("still-healthy")))

  private def assertTruncatedStreamsReleasePool[A](
      fetch: (HttpClient, HttpRequest, Overflow) => ZIO[Scope, HttpError, A],
      expectedTruncated: String => A,
      followUpFetch: (HttpClient, HttpRequest) => ZIO[Scope, HttpError, String],
  ): ZIO[HttpClient, Nothing, zio.test.TestResult] =
    val body     = ("0123456789abcdef" * 4) + "overflow"
    val expected = List.fill(12)(Right(expectedTruncated(body.take(64))))
    ZIO.scoped:
      for
        origin   <- servingStallable: (exchange, release) =>
                      exchange.getRequestURI.getPath match
                        case "/truncate-stall" =>
                          streamChunkedThenStall(exchange, 200, release, initialBody = body)
                        case "/after"          => writeServed(exchange, Served(200, "still-healthy"))
                        case _                 => writeServed(exchange, Served(404, "unexpected"))
        client   <- ZIO.service[HttpClient]
        results  <- ZIO
                      .foreach(1 to 12)(_ =>
                        fetch(client, HttpRequest(Url(s"$origin/truncate-stall")), Overflow.Truncate).either,
                      )
                      .timeout(10.seconds)
        followUp <- followUpFetch(client, HttpRequest(Url(s"$origin/after"))).either.timeout(10.seconds)
      yield assertTrue(results.contains(expected), followUp.contains(Right("still-healthy")))

  /** The credential headers a request carried, keyed by the name asked for; the JDK server matches case-insensitively. */
  private def credentialsOf(exchange: HttpExchange): Map[String, String] =
    credentialNames.flatMap(name => Option(exchange.getRequestHeaders.getFirst(name)).map(name -> _)).toMap

  private val credentialNames: List[String] = List("Authorization", "Proxy-Authorization", "Cookie")

  // `cookie` in lower case: the redirect rule must match header names case-insensitively (RFC 9110 §5.1).
  private val credentials: Map[String, String] =
    Map("Authorization" -> "token x", "Proxy-Authorization" -> "Basic cHJveHk=", "cookie" -> "session=s")

  private def writeServed(exchange: HttpExchange, served: Served): Unit =
    val bytes  = served.body.getBytes(StandardCharsets.UTF_8)
    served.contentLength.foreach(length => exchange.getResponseHeaders.set("Content-Length", length.toString))
    served.location.foreach(value => exchange.getResponseHeaders.set("Location", value))
    // A response length of 0 makes `HttpServer` stream the body chunked, with no `Content-Length` at all.
    val length = if served.chunked then 0L else if bytes.isEmpty then -1L else bytes.length.toLong
    exchange.sendResponseHeaders(served.status, length)
    try Using.resource(exchange.getResponseBody)(_.write(bytes))
    catch case _: IOException => ()

  // Self-signed test certificates; `resources/tls/README.md` says how they were made. `wrong-host.p12`
  // names only `dns:wrong.invalid`; `loopback.p12` names `ip:127.0.0.1`, the control that proves a swapped
  // trust store is honoured, so the wrong-host refusal can only be the hostname check.
  private val wrongHost        = "tls/wrong-host.p12"
  private val loopback         = "tls/loopback.p12"
  private val keyStorePassword = "changeit"

  /** A loopback TLS server presenting `keyStore`'s certificate, stopped with the scope; yields its origin. */
  private def servingTls(
      keyStore: String,
      respond: HttpExchange => Served = _ => Served(200, ""),
  ): ZIO[Scope, Throwable, String] = ZIO
    .acquireRelease(ZIO.attemptBlocking(startTlsServer(keyStore, respond)))(running =>
      ZIO.attemptBlocking(running.stop()).orDie,
    )
    .map(running => s"https://127.0.0.1:${running.port}")

  private def startTlsServer(
      keyStore: String,
      respond: HttpExchange => Served,
  ): RunningServer =
    val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    keys.init(loadKeyStore(keyStore), keyStorePassword.toCharArray)
    val tls  = SSLContext.getInstance("TLS")
    tls.init(keys.getKeyManagers, Array.empty, SecureRandom())
    startRawServer(
      createTlsServer(tls),
      exchange => writeServed(exchange, respond(exchange)),
    )

  private def createTlsServer(tls: SSLContext): HttpsServer =
    val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.setHttpsConfigurator(HttpsConfigurator(tls))
    server

  private def loadKeyStore(resource: String): KeyStore =
    val keyStore = KeyStore.getInstance("PKCS12")
    Using.resource(getClass.getClassLoader.getResourceAsStream(resource))(stream =>
      keyStore.load(stream, keyStorePassword.toCharArray),
    )
    keyStore

  /** `ZioHttpClient.hardenedClient`'s wiring and config, with only the trust store swapped for `keyStore`. */
  private def clientTrusting(keyStore: String): ZLayer[Any, Throwable, HttpClient] = ZioHttpClient.clientWith(
    ZioHttpClient.clientConfig.ssl(
      ClientSSLConfig
        .FromJavaxNetSsl()
        .trustManagerKeyStoreType("PKCS12")
        .trustManagerResource(keyStore)
        .trustManagerPassword(keyStorePassword)
        .build(),
    ),
  ) >>> ZioHttpClient.layer

  private def tlsGet(served: String): ZIO[HttpClient, Throwable, Either[HttpError, String]] = ZIO.scoped:
    for
      origin <- servingTls(served)
      client <- ZIO.service[HttpClient]
      result <- client.getString(HttpRequest(Url(s"$origin/")), limit).either
    yield result

  /**
   * A loopback port that refuses connections for the scope: bound by a socket that never listens. A port freed
   * before the request could be rebound by another test's server, and a plaintext request wedges the JDK
   * `HttpsServer`'s inline handshake, failing that other test.
   */
  private val refusingPort: ZIO[Scope, Throwable, Int] =
    ZIO.fromAutoCloseable(ZIO.attemptBlockingIO(boundSocket())).map(_.getLocalPort)

  private def boundSocket(): Socket =
    val socket = Socket()
    socket.bind(InetSocketAddress(InetAddress.getLoopbackAddress, 0))
    socket

  private def url(raw: String): URL = URL.decode(raw).getOrElse(throw IllegalArgumentException(raw))

  private def assertResolvedPreservesEncoding(
      base: String,
      expectedByLocation: (String, String)*,
  ): zio.test.TestResult = expectedByLocation
    .map: (location, expected) =>
      val resolved = ZioHttpClient.resolveLocation(url(base), location)
      assertTrue(
        resolved == Right(Some(url(expected))),
        resolved.map(_.map(_.encode)) == Right(Some(expected)),
      )
    .foldLeft(assertTrue(true))(_ && _)

  override def spec: Spec[TestEnvironment, Any] = suite("ZioHttpClient")(
    test("a 200 body is delivered and decoded"):
      withServer(_ => Served(200, "hello")): (client, url) =>
        client.getString(HttpRequest(url), limit).either.map(result => assertTrue(result == Right("hello")))
    ,
    test("the default User-Agent is sent and request headers are forwarded"):
      val seen                            = AtomicReference(Map.empty[String, String])
      val respond: HttpExchange => Served = exchange =>
        seen.set(
          Map(
            "User-Agent" -> exchange.getRequestHeaders.getFirst("User-Agent"),
            "Accept"     -> exchange.getRequestHeaders.getFirst("Accept"),
          ),
        )
        Served(200, "ok")
      withServer(respond): (client, url) =>
        val request = HttpRequest(url, Map("Accept" -> "application/vnd.github+json"))
        client.getString(request, limit).either.map { result =>
          assertTrue(
            result == Right("ok"),
            seen
              .get() == Map("User-Agent" -> "nerd-fonts-installer", "Accept" -> "application/vnd.github+json"),
          )
        }
    ,
    // Five caller headers push the merged map past `Map4`, so its iteration order is unspecified: the case
    // must hold whichever of the two User-Agent spellings would otherwise be emitted last.
    test("a caller User-Agent replaces the default regardless of header-name case"):
      val seen                            = AtomicReference(List.empty[String])
      val respond: HttpExchange => Served = exchange =>
        seen.set(Option(exchange.getRequestHeaders.get("User-Agent")).fold(Nil)(_.asScala.toList))
        Served(200, "ok")
      withServer(respond): (client, url) =>
        client
          .getString(
            HttpRequest(
              url,
              Map("user-agent" -> "custom", "X-A" -> "a", "X-B" -> "b", "X-C" -> "c", "X-D" -> "d"),
            ),
            limit,
          )
          .either
          .map { result => assertTrue(result == Right("ok"), seen.get() == List("custom")) }
    ,
    test("a non-2xx response is a Status error carrying the code"):
      withServer(_ => Served(404, "nope")): (client, url) =>
        client
          .getString(HttpRequest(url), limit)
          .either
          .map(result => assertTrue(result == Left(HttpError.Status(404))))
    ,
    test("a Content-Length above the limit is rejected with the declared size"):
      val body = "x" * 100
      withServer(_ => Served(200, body, Some(body.length.toLong))): (client, url) =>
        client
          .getString(HttpRequest(url), limit)
          .either
          .map(result => assertTrue(result == Left(HttpError.TooLarge(limit, Some(100L)))))
    ,
    test("a chunked body one byte over the limit is rejected without a declared size"):
      withServer(_ => Served(200, "x" * 65, chunked = true)): (client, url) =>
        client
          .getString(HttpRequest(url), limit)
          .either
          .map(result => assertTrue(result == Left(HttpError.TooLarge(limit, None))))
    ,
    test("a chunked body of exactly the limit is delivered"):
      val body = "x" * 64
      withServer(_ => Served(200, body, chunked = true)): (client, url) =>
        client.getString(HttpRequest(url), limit).either.map(result => assertTrue(result == Right(body)))
    ,
    test("a chunked body over the limit is cut to the first limit bytes when truncation is asked for"):
      val body = ("0123456789abcdef" * 4) + "overflow"
      withServer(_ => Served(200, body, chunked = true)): (client, url) =>
        client
          .getString(HttpRequest(url), limit, Overflow.Truncate)
          .either
          .map(result => assertTrue(result == Right(body.take(64))))
    ,
    test("a refused connection is a Transport error"):
      ZIO.scoped:
        for
          port   <- refusingPort
          client <- ZIO.service[HttpClient]
          result <- client.getString(HttpRequest(Url(s"http://127.0.0.1:$port/")), limit).either
        // Netty's text names the native transport and errno, so only the case is portable.
        yield assertTrue(result.is(_.left.subtype[HttpError.Transport].anything))
    ,
    test("a malformed URL is a Transport error rather than an exception"):
      for
        client <- ZIO.service[HttpClient]
        result <- client.getString(HttpRequest(Url("not a url")), limit).either
      yield assertTrue(result == Left(HttpError.Transport("Invalid URL: \"not a url\"")))
    ,
    test("a non-HTTP(S) initial URL is a Transport error rather than a defect"):
      for
        client <- ZIO.service[HttpClient]
        result <- client.getString(HttpRequest(Url("ftp://example.test/asset")), limit).either
      yield assertTrue(result.is(_.left.subtype[HttpError.Transport].anything))
    ,
    test("a relative initial URL is a Transport error rather than a defect"):
      for
        client <- ZIO.service[HttpClient]
        result <- client.getString(HttpRequest(Url("/relative/asset")), limit).either
      yield assertTrue(result.is(_.left.subtype[HttpError.Transport].anything))
    ,
    test("an initial URL with an uppercase HTTP scheme succeeds"):
      withServer(_ => Served(200, "upper")): (client, url) =>
        val uppercaseUrl = Url(url.value.replaceFirst("^http://", "HTTP://"))
        client
          .getString(HttpRequest(uppercaseUrl), limit)
          .either
          .map(result => assertTrue(result == Right("upper")))
    ,
    test("a redirect is followed to the final body"):
      val respond: HttpExchange => Served = exchange =>
        if exchange.getRequestURI.getPath == "/asset" then Served(302, "", location = Some("/moved"))
        else Served(200, "arrived")
      withServer(respond): (client, url) =>
        client.getString(HttpRequest(url), limit).either.map(result => assertTrue(result == Right("arrived")))
    ,
    test("a relative Location is resolved against the current URL"):
      val respond: HttpExchange => Served = exchange =>
        if exchange.getRequestURI.getPath == "/asset" then Served(302, "", location = Some("sibling"))
        else Served(200, exchange.getRequestURI.getPath)
      withServer(respond): (client, url) =>
        client
          .getString(HttpRequest(url), limit)
          .either
          .map(result => assertTrue(result == Right("/sibling")))
    ,
    test("a live redirect with Location ../moved from /a/b/c reaches /a/moved"):
      val respond: HttpExchange => Served = exchange =>
        if exchange.getRequestURI.getPath == "/a/b/c" then Served(302, "", location = Some("../moved"))
        else Served(200, exchange.getRequestURI.getPath)
      ZIO.scoped:
        for
          origin <- serving(respond)
          client <- ZIO.service[HttpClient]
          result <- client.getString(HttpRequest(Url(s"$origin/a/b/c")), limit).either
        yield assertTrue(result == Right("/a/moved"))
    ,
    test("a live redirect with Location sibling from /a/b/ reaches /a/b/sibling"):
      val respond: HttpExchange => Served = exchange =>
        if exchange.getRequestURI.getPath == "/a/b/" then Served(302, "", location = Some("sibling"))
        else Served(200, exchange.getRequestURI.getPath)
      ZIO.scoped:
        for
          origin <- serving(respond)
          client <- ZIO.service[HttpClient]
          result <- client.getString(HttpRequest(Url(s"$origin/a/b/")), limit).either
        yield assertTrue(result == Right("/a/b/sibling"))
    ,
    test(
      "a live 302 redirect from a percent-encoded path to a relative sibling preserves encoding and delivers the body",
    ):
      val rawPaths                        = AtomicReference(List.empty[String])
      val respond: HttpExchange => Served = exchange =>
        val rawPath = exchange.getRequestURI.getRawPath
        val _       = rawPaths.updateAndGet(_ :+ rawPath)
        rawPath match
          case "/release%20candidate/Symbols%20Nerd%20Font.zip" =>
            Served(302, "", location = Some("sibling.zip"))
          case "/release%20candidate/sibling.zip"               => Served(200, "arrived")
          case _                                                => Served(404, "unexpected")
      ZIO.scoped:
        for
          origin <- serving(respond)
          client <- ZIO.service[HttpClient]
          result <-
            client
              .getString(HttpRequest(Url(s"$origin/release%20candidate/Symbols%20Nerd%20Font.zip")), limit)
              .either
        yield assertTrue(
          result == Right("arrived"),
          rawPaths.get() == List(
            "/release%20candidate/Symbols%20Nerd%20Font.zip",
            "/release%20candidate/sibling.zip",
          ),
        )
    ,
    test("a redirect with an uppercase HTTP Location scheme is followed"):
      val respond: HttpExchange => Served = exchange =>
        if exchange.getRequestURI.getPath == "/asset" then
          Served(302, "", location = Some(s"HTTP://127.0.0.1:${exchange.getLocalAddress.getPort}/moved"))
        else if exchange.getRequestURI.getPath == "/moved" then Served(200, "moved")
        else Served(404, "unexpected")
      withServer(respond): (client, url) =>
        client.getString(HttpRequest(url), limit).either.map(result => assertTrue(result == Right("moved")))
    ,
    test("a redirect with a triple-slash Location is delivered as its status"):
      withServer(_ => Served(302, "", location = Some("///bad"))): (client, url) =>
        client
          .getString(HttpRequest(url), limit)
          .either
          .map(result => assertTrue(result == Left(HttpError.Status(302))))
    ,
    test("a redirect chain longer than the cap stops instead of looping"):
      // Every hop redirects, so only the cap can end this. The last 3xx is delivered as a Status error.
      val exchanges                       = AtomicInteger(0)
      val respond: HttpExchange => Served = _ =>
        val _ = exchanges.incrementAndGet()
        Served(302, "", location = Some("/next"))
      withServer(respond): (client, url) =>
        client
          .getString(HttpRequest(url), limit)
          .either
          // The initial request plus the five redirects the cap allows.
          .map(result => assertTrue(result == Left(HttpError.Status(302)), exchanges.get() == 6))
    ,
    test("a cross-origin redirect drops the credential headers and keeps Accept and User-Agent"):
      observeTwoServerRedirect(target => s"$target/landing").map: observed =>
        assertTrue(
          observed.result == Right("arrived"),
          observed.credentials.isEmpty,
          observed.keptHeaders == Map(
            "Accept"     -> Some(octetStreamMime),
            "User-Agent" -> Some(HttpRequest.userAgent),
          ),
        )
    ,
    test("a protocol-relative redirect routes to the target host and drops credential headers"):
      observeTwoServerRedirect(target => s"${target.stripPrefix("http:")}/landing").map: observed =>
        assertTrue(
          observed.result == Right("arrived"),
          observed.targetPath.contains("/landing"),
          observed.credentials.isEmpty,
          observed.keptHeaders == Map(
            "Accept"     -> Some(octetStreamMime),
            "User-Agent" -> Some(HttpRequest.userAgent),
          ),
        )
    ,
    test("a same-origin redirect keeps the Authorization, Proxy-Authorization and Cookie headers"):
      val seenAfterRedirect               = AtomicReference(Map.empty[String, String])
      val respond: HttpExchange => Served = exchange =>
        if exchange.getRequestURI.getPath == "/asset" then Served(302, "", location = Some("/moved"))
        else
          seenAfterRedirect.set(credentialsOf(exchange))
          Served(200, "arrived")
      withServer(respond): (client, url) =>
        client
          .getString(HttpRequest(url, credentials), limit)
          .either
          .map: result =>
            assertTrue(
              result == Right("arrived"),
              seenAfterRedirect.get() == Map(
                "Authorization"       -> "token x",
                "Proxy-Authorization" -> "Basic cHJveHk=",
                "Cookie"              -> "session=s",
              ),
            )
    ,
    test("non-redirect 3xx responses (300, 304, 305) are not followed even with a Location header"):
      val codes      = List(300, 304, 305)
      val hitsByPath = AtomicReference(List.empty[String])
      withServer(exchange =>
        val path = exchange.getRequestURI.getPath
        val _    = hitsByPath.updateAndGet(_ :+ path)
        path.stripPrefix("/asset").toIntOption.filter(codes.contains) match
          case Some(status) => Served(status, "", location = Some("/moved"))
          case None         => Served(200, "unexpected"),
      ): (client, base) =>
        for results <- ZIO.foreach(codes)(code =>
                         client.getString(HttpRequest(Url(s"${base.value}$code")), limit).either,
                       )
        yield assertTrue(
          results == codes.map(code => Left(HttpError.Status(code))),
          hitsByPath.get() == codes.map(code => s"/asset$code"),
        )
    ,
    test("a redirect without a Location header is delivered as its status"):
      withServer(_ => Served(302, "")): (client, url) =>
        client
          .getString(HttpRequest(url), limit)
          .either
          .map(result => assertTrue(result == Left(HttpError.Status(302))))
    ,
    test("an https response may not redirect to plain http"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.downgrades(url("https://github.com/a"), url("http://evil.example/a")),
          // A same-host downgrade is still a downgrade.
          ZioHttpClient.downgrades(url("https://github.com/a"), url("http://github.com/a")),
        ),
      )
    ,
    test("an upgrade and a same-scheme hop are both allowed"):
      ZIO.succeed(
        assertTrue(
          !ZioHttpClient.downgrades(url("http://example.test/a"), url("https://example.test/a")),
          !ZioHttpClient.downgrades(url("https://github.com/a"), url("https://objects.example/a")),
        ),
      )
    ,
    test("downgrades treats uppercase and mixed-case schemes identically to lowercase"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.downgrades(url("HTTPS://github.com/a"), url("http://evil.example/a")),
          ZioHttpClient.downgrades(url("Https://github.com/a"), url("HTTP://evil.example/a")),
          !ZioHttpClient.downgrades(url("HTTP://example.test/a"), url("HTTPS://example.test/a")),
          !ZioHttpClient.downgrades(url("https://github.com/a"), url("HTTPS://objects.example/a")),
        ),
      )
    ,
    test("redirectTarget refuses an https to http hop with the user-visible reason"):
      val refused = ZioHttpClient.redirectTarget(url("https://github.com/a"), url("http://evil.example/a"))
      ZIO.succeed(
        assertTrue(
          refused.left.map(_.getMessage) ==
            Left("refusing to follow a redirect from https to http: http://evil.example/a"),
        ),
      )
    ,
    test("redirectTarget resolves a relative Location against the current URL"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.redirectTarget(url("https://github.com/a/b"), url("c")) ==
            Right(Some(url("https://github.com/a/c"))),
        ),
      )
    ,
    test("redirectTarget refuses a non-HTTP(S) scheme from an http origin"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.redirectTarget(url("http://example.test/a"), url("ftp://example.test/b")) ==
            Right(None),
        ),
      )
    ,
    test("redirectTarget refuses an https redirect to a non-http scheme with DowngradedRedirect"):
      val lower: Either[ZioHttpClient.DowngradedRedirect, Option[URL]]         =
        ZioHttpClient.redirectTarget(url("https://github.com/a"), url("ftp://evil.example/a"))
      val upper: Either[ZioHttpClient.DowngradedRedirect, Option[URL]]         =
        ZioHttpClient.redirectTarget(url("https://github.com/a"), url("FTP://evil.example/a"))
      val fromUpperBase: Either[ZioHttpClient.DowngradedRedirect, Option[URL]] =
        ZioHttpClient.redirectTarget(url("HTTPS://github.com/a"), url("FTP://evil.example/a"))
      ZIO.succeed(
        assertTrue(
          lower.left.map(_.getMessage) ==
            Left("refusing to follow a redirect from https to ftp: ftp://evil.example/a"),
          upper.left.map(_.getMessage) ==
            Left("refusing to follow a redirect from https to ftp: ftp://evil.example/a"),
          fromUpperBase.left.map(_.getMessage) ==
            Left("refusing to follow a redirect from https to ftp: ftp://evil.example/a"),
        ),
      )
    ,
    test("redirectTarget follows an https to https hop to another host"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.redirectTarget(url("https://github.com/a"), url("https://objects.example/b")) ==
            Right(Some(url("https://objects.example/b"))),
        ),
      )
    ,
    test("redirectTarget normalizes uppercase and mixed-case schemes on base, target, and result"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.redirectTarget(url("HTTPS://github.com/a/b"), url("c")) ==
            Right(Some(url("https://github.com/a/c"))),
          ZioHttpClient.redirectTarget(url("HTTP://example.test/a"), url("Https://objects.example/b")) ==
            Right(Some(url("https://objects.example/b"))),
          ZioHttpClient
            .redirectTarget(url("HTTPS://github.com/a"), url("HTTP://evil.example/a"))
            .left
            .map(_.getMessage) ==
            Left("refusing to follow a redirect from https to http: http://evil.example/a"),
        ),
      )
    ,
    test("resolveLocation resolves a protocol-relative Location against the request scheme"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.resolveLocation(url("https://github.com/a"), "//objects.example/b.zip") ==
            Right(Some(url("https://objects.example/b.zip"))),
          ZioHttpClient.resolveLocation(url("http://example.test/a"), "  //objects.example/b.zip  ") ==
            Right(Some(url("http://objects.example/b.zip"))),
          ZioHttpClient.resolveLocation(url("HTTPS://github.com/a"), "//objects.example/b.zip") ==
            Right(Some(url("https://objects.example/b.zip"))),
        ),
      )
    ,
    test("resolveLocation rejects a triple-slash or empty-authority Location with None"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.resolveLocation(url("https://github.com/a"), "///bad") == Right(None),
          ZioHttpClient.resolveLocation(url("https://github.com/a"), "//") == Right(None),
          ZioHttpClient.resolveLocation(url("https://github.com/a"), "//:80/bad") == Right(None),
          ZioHttpClient.resolveLocation(url("https://github.com/a"), "   ") == Right(None),
        ),
      )
    ,
    test("resolveLocation resolves dot segments and relative paths against the base path per RFC 3986"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.resolveLocation(url("https://github.com/a/b/c"), "../moved") ==
            Right(Some(url("https://github.com/a/moved"))),
          ZioHttpClient.resolveLocation(url("https://github.com/a/b/c"), "..") ==
            Right(Some(url("https://github.com/a/"))),
          ZioHttpClient.resolveLocation(url("https://github.com/a/b/c"), ".") ==
            Right(Some(url("https://github.com/a/b/"))),
          ZioHttpClient.resolveLocation(url("https://github.com/a/b/c"), "./x") ==
            Right(Some(url("https://github.com/a/b/x"))),
          ZioHttpClient.resolveLocation(url("https://github.com/a/b"), "../moved") ==
            Right(Some(url("https://github.com/moved"))),
          ZioHttpClient.resolveLocation(url("https://github.com/a/b"), "..") ==
            Right(Some(url("https://github.com/"))),
          ZioHttpClient.resolveLocation(url("https://github.com/a/b"), ".") ==
            Right(Some(url("https://github.com/a/"))),
          ZioHttpClient.resolveLocation(url("https://github.com/a/b"), "./x") ==
            Right(Some(url("https://github.com/a/x"))),
        ),
      )
    ,
    test("resolveLocation preserves a trailing slash on the base path when resolving a sibling"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.resolveLocation(url("https://github.com/a/b/"), "sibling") ==
            Right(Some(url("https://github.com/a/b/sibling"))),
        ),
      )
    ,
    test("resolveLocation resolves relative paths against an authority-only base URL"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.resolveLocation(url("https://github.com"), "moved") ==
            Right(Some(url("https://github.com/moved"))),
          ZioHttpClient.resolveLocation(url("https://github.com"), "../moved") ==
            Right(Some(url("https://github.com/moved"))),
          ZioHttpClient.resolveLocation(url("https://github.com"), "./moved") ==
            Right(Some(url("https://github.com/moved"))),
          ZioHttpClient.resolveLocation(url("https://github.com"), ".") ==
            Right(Some(url("https://github.com/"))),
          ZioHttpClient.resolveLocation(url("https://github.com"), "..") ==
            Right(Some(url("https://github.com/"))),
        ),
      )
    ,
    test("resolveLocation retains the base path on empty-path query and fragment references"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.resolveLocation(url("https://github.com/a/b/c"), "?v=2") ==
            Right(Some(url("https://github.com/a/b/c?v=2"))),
          ZioHttpClient.resolveLocation(url("https://github.com/a/b"), "?v=2") ==
            Right(Some(url("https://github.com/a/b?v=2"))),
          ZioHttpClient.resolveLocation(url("https://github.com/a/b/c"), "#frag") ==
            Right(Some(url("https://github.com/a/b/c#frag"))),
          ZioHttpClient.resolveLocation(url("https://github.com/a/b/c?v=1"), "#frag") ==
            Right(Some(url("https://github.com/a/b/c?v=1#frag"))),
        ),
      )
    ,
    test("resolveLocation returns None for non-HTTP(S) Location schemes from an http origin"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.resolveLocation(url("http://example.test/a"), "ftp://example.test/b") == Right(None),
          ZioHttpClient.resolveLocation(url("http://example.test/a"), "mailto:user@example.test") ==
            Right(None),
        ),
      )
    ,
    test("resolveLocation refuses an https redirect to a non-http scheme with DowngradedRedirect"):
      val lower: Either[ZioHttpClient.DowngradedRedirect, Option[URL]]         =
        ZioHttpClient.resolveLocation(url("https://github.com/a"), "ftp://evil.example/a")
      val upper: Either[ZioHttpClient.DowngradedRedirect, Option[URL]]         =
        ZioHttpClient.resolveLocation(url("https://github.com/a"), "FTP://evil.example/a")
      val fromUpperBase: Either[ZioHttpClient.DowngradedRedirect, Option[URL]] =
        ZioHttpClient.resolveLocation(url("HTTPS://github.com/a"), "FTP://evil.example/a")
      ZIO.succeed(
        assertTrue(
          lower.left.map(_.getMessage) ==
            Left("refusing to follow a redirect from https to ftp: ftp://evil.example/a"),
          upper.left.map(_.getMessage) ==
            Left("refusing to follow a redirect from https to ftp: ftp://evil.example/a"),
          fromUpperBase.left.map(_.getMessage) ==
            Left("refusing to follow a redirect from https to ftp: ftp://evil.example/a"),
        ),
      )
    ,
    test("resolveLocation resolves relative path references with a colon after a slash as relative URLs"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.resolveLocation(url("https://github.com/a/b/c"), "./this:that") ==
            Right(Some(url("https://github.com/a/b/this:that"))),
          ZioHttpClient.resolveLocation(url("http://example.test/a/b/"), "./this:that") ==
            Right(Some(url("http://example.test/a/b/this:that"))),
          ZioHttpClient.resolveLocation(url("https://github.com/a/b/c"), "foo/bar:baz") ==
            Right(Some(url("https://github.com/a/b/foo/bar:baz"))),
          ZioHttpClient.resolveLocation(url("http://example.test/a/b/"), "foo/bar:baz") ==
            Right(Some(url("http://example.test/a/b/foo/bar:baz"))),
        ),
      )
    ,
    test("resolveLocation resolves query and fragment references containing a colon as relative URLs"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.resolveLocation(url("https://github.com/a/b/c"), "?next=https://example.test/a") ==
            Right(Some(url("https://github.com/a/b/c?next=https://example.test/a"))),
          ZioHttpClient.resolveLocation(url("http://example.test/a/b?v=1"), "?next=https://example.test/a") ==
            Right(Some(url("http://example.test/a/b?next=https://example.test/a"))),
          ZioHttpClient.resolveLocation(url("https://github.com/a/b/c"), "#a:b") ==
            Right(Some(url("https://github.com/a/b/c#a:b"))),
          ZioHttpClient.resolveLocation(url("http://example.test/a/b?v=1"), "#a:b") ==
            Right(Some(url("http://example.test/a/b?v=1#a:b"))),
        ),
      )
    ,
    test("resolveLocation preserves %20 percent-encoding in base paths across relative references"):
      ZIO.succeed(
        assertResolvedPreservesEncoding(
          "https://example.test/release%20candidate/sub%20dir/Symbols%20Nerd%20Font.zip",
          "?v=2"           -> "https://example.test/release%20candidate/sub%20dir/Symbols%20Nerd%20Font.zip?v=2",
          "#frag"          -> "https://example.test/release%20candidate/sub%20dir/Symbols%20Nerd%20Font.zip#frag",
          "sibling.zip"    -> "https://example.test/release%20candidate/sub%20dir/sibling.zip",
          "../v2/Hack.zip" -> "https://example.test/release%20candidate/v2/Hack.zip",
        ) && assertResolvedPreservesEncoding(
          "https://example.test/release%20candidate/sub%20dir/Symbols%20Nerd%20Font.zip?v=1",
          "#frag" -> "https://example.test/release%20candidate/sub%20dir/Symbols%20Nerd%20Font.zip?v=1#frag",
        ),
      )
    ,
    test("resolveLocation preserves %3F percent-encoding in base paths across relative references"):
      ZIO.succeed(
        assertResolvedPreservesEncoding(
          "https://example.test/dir%3Fa/sub%3Fb/font%3Fc.zip",
          "?v=2"           -> "https://example.test/dir%3Fa/sub%3Fb/font%3Fc.zip?v=2",
          "#frag"          -> "https://example.test/dir%3Fa/sub%3Fb/font%3Fc.zip#frag",
          "sibling.zip"    -> "https://example.test/dir%3Fa/sub%3Fb/sibling.zip",
          "../v2/Hack.zip" -> "https://example.test/dir%3Fa/v2/Hack.zip",
        ),
      )
    ,
    test("resolveLocation preserves %23 percent-encoding in base paths across relative references"):
      ZIO.succeed(
        assertResolvedPreservesEncoding(
          "https://example.test/dir%23a/sub%23b/font%23c.zip",
          "?v=2"           -> "https://example.test/dir%23a/sub%23b/font%23c.zip?v=2",
          "#frag"          -> "https://example.test/dir%23a/sub%23b/font%23c.zip#frag",
          "sibling.zip"    -> "https://example.test/dir%23a/sub%23b/sibling.zip",
          "../v2/Hack.zip" -> "https://example.test/dir%23a/v2/Hack.zip",
        ),
      )
    ,
    test("resolveLocation preserves %25 percent-encoding in base paths across relative references"):
      ZIO.succeed(
        assertResolvedPreservesEncoding(
          "https://example.test/dir%2520/sub%25/font%25.zip",
          "?v=2"           -> "https://example.test/dir%2520/sub%25/font%25.zip?v=2",
          "#frag"          -> "https://example.test/dir%2520/sub%25/font%25.zip#frag",
          "sibling.zip"    -> "https://example.test/dir%2520/sub%25/sibling.zip",
          "../v2/Hack.zip" -> "https://example.test/dir%2520/v2/Hack.zip",
        ),
      )
    ,
    test("resolveLocation preserves %2F percent-encoding as single segments across relative references"):
      ZIO.succeed(
        assertResolvedPreservesEncoding(
          "https://example.test/dir%2Fa/sub%2Fb/font%2Fc.zip",
          "?v=2"           -> "https://example.test/dir%2Fa/sub%2Fb/font%2Fc.zip?v=2",
          "#frag"          -> "https://example.test/dir%2Fa/sub%2Fb/font%2Fc.zip#frag",
          "sibling.zip"    -> "https://example.test/dir%2Fa/sub%2Fb/sibling.zip",
          "../v2/Hack.zip" -> "https://example.test/dir%2Fa/v2/Hack.zip",
        ),
      )
    ,
    // The TLS refusals below surface only zio-http's generic "Channel closed" text, so the case is all a test
    // can pin; the loopback control is what ties the wrong-host refusal to the hostname check.
    test("the hardened client refuses a certificate the JDK trust store does not vouch for"):
      tlsGet(loopback).map(result => assertTrue(result.is(_.left.subtype[HttpError.Transport].anything)))
    ,
    test("a trusted certificate naming the host it is reached on is accepted"):
      tlsGet(loopback).provideLayer(clientTrusting(loopback)).map(result => assertTrue(result == Right("")))
    ,
    // Hostname checking comes from Netty 4.2's default endpoint identification, not from this code or
    // zio-http: trusting the certificate must still not let it vouch for 127.0.0.1.
    test("a trusted certificate for another host is still refused"):
      tlsGet(wrongHost)
        .provideLayer(clientTrusting(wrongHost))
        .map(result => assertTrue(result.is(_.left.subtype[HttpError.Transport].anything)))
    ,
    test("the hardened client times only the connect attempt"):
      val config = ZioHttpClient.clientConfig
      ZIO.succeed(
        assertTrue(
          config.ssl.contains(ClientSSLConfig.FromJavaxNetSsl()),
          config.connectionPool == ConnectionPoolConfig.Dynamic(0, 8, 30.seconds),
          config.connectionTimeout.contains(30.seconds),
          config.idleTimeout.isEmpty,
          config.bodyReadTimeout.isEmpty,
        ),
      )
    ,
    test("credentials travel only within one origin"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.sameOrigin(url("https://github.com/a"), url("https://github.com/b")),
          ZioHttpClient.sameOrigin(url("https://github.com/a"), url("https://github.com:443/b")),
          ZioHttpClient.sameOrigin(url("http://example.test/a"), url("http://example.test:80/b")),
          ZioHttpClient.sameOrigin(url("https://github.com/a"), url("https://GitHub.com/b")),
          !ZioHttpClient.sameOrigin(url("https://github.com/a"), url("https://objects.example/b")),
          // A scheme change alone is a different origin, which the host-only check used to miss.
          !ZioHttpClient.sameOrigin(url("https://github.com/a"), url("http://github.com/b")),
          !ZioHttpClient.sameOrigin(url("https://github.com:443/a"), url("https://github.com:8443/b")),
        ),
      )
    ,
    test("sameOrigin treats uppercase and mixed-case schemes identically to lowercase"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.sameOrigin(url("HTTPS://github.com/a"), url("https://github.com/b")),
          ZioHttpClient.sameOrigin(url("HTTP://example.test/a"), url("Http://example.test:80/b")),
          !ZioHttpClient.sameOrigin(url("HTTPS://github.com/a"), url("HTTP://github.com/b")),
        ),
      )
    ,
    test("interrupting getString while headers stall exits promptly as interrupted"):
      ZIO.scoped:
        for
          arrived <- ZIO.succeed(CountDownLatch(1))
          origin  <- servingStallable: (_, release) =>
                       arrived.countDown()
                       awaitQuietly(release)
          client  <- ZIO.service[HttpClient]
          fiber   <- client.getString(HttpRequest(Url(s"$origin/stall-headers")), limit).fork
          _       <- awaitLatch(arrived)
          exit    <- fiber.interrupt.timeout(10.seconds)
        yield assertTrue(exit.exists(_.causeOption.exists(_.isInterruptedOnly)))
    ,
    test("interrupting getString mid-body during a chunked response exits promptly as interrupted"):
      ZIO.scoped:
        for
          origin                <- servingStallable((exchange, release) => streamChunkedThenStall(exchange, 200, release))
          client                <- ZIO.service[HttpClient]
          (wrapped, firstChunk) <- withFirstChunkSignal(client)
          fiber                 <- wrapped.getString(HttpRequest(Url(s"$origin/stall-body")), limit).fork
          exit                  <- (firstChunk.await *> fiber.interrupt).timeout(10.seconds)
        yield assertTrue(exit.exists(_.causeOption.exists(_.isInterruptedOnly)))
    ,
    test("Deadline.awaited around readString returns HttpError.timedOut promptly when headers stall"):
      val timeout = FiniteDuration(150L, TimeUnit.MILLISECONDS)
      ZIO.scoped:
        for
          origin <- servingStallable((_, release) => awaitQuietly(release))
          client <- ZIO.service[HttpClient]
          result <- ZIO
                      .scoped(
                        Deadline.awaited(timeout, HttpError.timedOut(timeout))(
                          client.readString(HttpRequest(Url(s"$origin/stall-headers")), limit),
                        ),
                      )
                      .either
                      .timeout(10.seconds)
        yield assertTrue(result.contains(Left(HttpError.timedOut(timeout))))
    ,
    test("Deadline.awaited around readString returns HttpError.timedOut promptly when a chunked body stalls"):
      val timeout = FiniteDuration(150L, TimeUnit.MILLISECONDS)
      ZIO.scoped:
        for
          origin <- servingStallable((exchange, release) => streamChunkedThenStall(exchange, 200, release))
          client <- ZIO.service[HttpClient]
          result <- ZIO
                      .scoped(
                        Deadline.awaited(timeout, HttpError.timedOut(timeout))(
                          client.readString(HttpRequest(Url(s"$origin/stall-body")), limit),
                        ),
                      )
                      .either
                      .timeout(10.seconds)
        yield assertTrue(result.contains(Left(HttpError.timedOut(timeout))))
    ,
    test(
      "following a 302 redirect with a non-empty unread body closes the hop and a subsequent request succeeds",
    ):
      val respond: HttpExchange => Served = exchange =>
        exchange.getRequestURI.getPath match
          case "/asset" => Served(302, "redirect body " * 10, location = Some("/moved"), chunked = true)
          case "/moved" => Served(200, "arrived")
          case "/after" => Served(200, "still-healthy")
          case _        => Served(404, "unexpected")
      ZIO.scoped:
        for
          origin   <- serving(respond)
          client   <- ZIO.service[HttpClient]
          redirect <-
            ZIO
              .foreach(1 to 12)(_ => client.getString(HttpRequest(Url(s"$origin/asset")), limit).either)
              .timeout(10.seconds)
          followUp <- client.getString(HttpRequest(Url(s"$origin/after")), limit).either.timeout(10.seconds)
        yield assertTrue(
          redirect.contains(List.fill(12)(Right("arrived"))),
          followUp.contains(Right("still-healthy")),
        )
    ,
    test(
      "following a 302 redirect whose chunked body stalls mid-stream closes the hop and a subsequent request succeeds",
    ):
      ZIO.scoped:
        for
          origin   <- servingStallable: (exchange, release) =>
                        exchange.getRequestURI.getPath match
                          case "/asset" =>
                            exchange.getResponseHeaders.set("Location", "/moved")
                            streamChunkedThenStall(exchange, 302, release)
                          case "/moved" => writeServed(exchange, Served(200, "arrived"))
                          case "/after" => writeServed(exchange, Served(200, "still-healthy"))
                          case _        => writeServed(exchange, Served(404, "unexpected"))
          client   <- ZIO.service[HttpClient]
          first    <- client.getString(HttpRequest(Url(s"$origin/asset")), limit).either.timeout(10.seconds)
          followUp <- client.getString(HttpRequest(Url(s"$origin/after")), limit).either.timeout(10.seconds)
        yield assertTrue(first.contains(Right("arrived")), followUp.contains(Right("still-healthy")))
    ,
    test("sequential failed getString requests inside one scope release pooled connections"):
      assertRejectedRequestsReleasePool((client, request) => client.getString(request, limit))
    ,
    test(
      "sequential failed readString requests inside one scope close rejected hops without exhausting the pool",
    ):
      assertRejectedRequestsReleasePool((client, request) => client.readString(request, limit))
    ,
    test(
      "sequential getString requests exceeding the limit mid-stream including stalling chunked bodies release pooled connections",
    ):
      assertOverLimitStreamsReleasePool(
        (client, request) => client.getString(request, limit),
        (client, request) => client.getString(request, limit),
      )
    ,
    test(
      "sequential readString requests exceeding the limit mid-stream including stalling chunked bodies release pooled connections",
    ):
      assertOverLimitStreamsReleasePool(
        (client, request) => client.readString(request, limit),
        (client, request) => client.readString(request, limit),
      )
    ,
    test(
      "sequential readBytes requests exceeding the limit mid-stream including stalling chunked bodies release pooled connections",
    ):
      assertOverLimitStreamsReleasePool(
        (client, request) => client.readBytes(request, limit),
        (client, request) => client.readString(request, limit),
      )
    ,
    test("sequential getString requests truncating stalling chunked bodies release pooled connections"):
      assertTruncatedStreamsReleasePool(
        (client, request, overflow) => client.getString(request, limit, overflow),
        identity,
        (client, request) => client.getString(request, limit),
      )
    ,
    test("sequential readString requests truncating stalling chunked bodies release pooled connections"):
      assertTruncatedStreamsReleasePool(
        (client, request, overflow) => client.readString(request, limit, overflow),
        identity,
        (client, request) => client.readString(request, limit),
      )
    ,
    test("sequential readBytes requests truncating stalling chunked bodies release pooled connections"):
      assertTruncatedStreamsReleasePool(
        (client, request, overflow) => client.readBytes(request, limit, overflow),
        text => Chunk.fromArray(text.getBytes(StandardCharsets.UTF_8)),
        (client, request) => client.readString(request, limit),
      )
    ,
    test(
      "sequentially interrupting readString mid-body inside one scope releases pooled connections",
    ):
      ZIO.scoped:
        for
          origin   <- servingStallable: (exchange, release) =>
                        exchange.getRequestURI.getPath match
                          case "/after"                           => writeServed(exchange, Served(200, "still-healthy"))
                          case path if path.startsWith("/stall/") =>
                            streamChunkedThenStall(exchange, 200, release)
                          case _                                  => writeServed(exchange, Served(404, "unexpected"))
          client   <- ZIO.service[HttpClient]
          exits    <- ZIO
                        .foreach(0 until 12): index =>
                          for
                            (wrapped, firstChunk) <- withFirstChunkSignal(client)
                            fiber                 <- wrapped
                                                       .readString(HttpRequest(Url(s"$origin/stall/$index")), limit)
                                                       .fork
                            _                     <- firstChunk.await
                            exit                  <- fiber.interrupt
                          yield exit
                        .timeout(10.seconds)
          followUp <- client.readString(HttpRequest(Url(s"$origin/after")), limit).either.timeout(10.seconds)
        yield assertTrue(
          exits.exists(results =>
            results.size == 12 && results.forall(_.causeOption.exists(_.isInterruptedOnly)),
          ),
          followUp.contains(Right("still-healthy")),
        )
    ,
    test("closing Scope on sequential unpulled HttpClient.get responses releases pooled connections"):
      ZIO.scoped:
        for
          origin   <- servingStallable: (exchange, release) =>
                        exchange.getRequestURI.getPath match
                          case "/stall" => streamChunkedThenStall(exchange, 200, release)
                          case "/after" => writeServed(exchange, Served(200, "still-healthy"))
                          case _        => writeServed(exchange, Served(404, "unexpected"))
          client   <- ZIO.service[HttpClient]
          unpulled <- ZIO
                        .foreach(1 to 12)(_ =>
                          ZIO.scoped(client.get(HttpRequest(Url(s"$origin/stall")), limit).unit).either,
                        )
                        .timeout(10.seconds)
          followUp <- client.getString(HttpRequest(Url(s"$origin/after")), limit).either.timeout(10.seconds)
        yield assertTrue(
          unpulled.contains(List.fill(12)(Right(()))),
          followUp.contains(Right("still-healthy")),
        )
    ,
    test("repeatedly closing a client immediately after an invalidated TLS request drains cleanly"):
      ZIO
        .foreach(1 to 12): _ =>
          tlsGet(wrongHost).provideLayer(clientTrusting(wrongHost))
        .timeout(30.seconds)
        .map: results =>
          val drainedAll = results.exists: rs =>
            rs.size == 12 && rs.forall:
              case Left(_: HttpError.Transport) => true
              case _                            => false
          assertTrue(drainedAll)
    ,
    test("live 301, 303, 307 and 308 redirects are each followed to the final body"):
      val codes                           = List(301, 303, 307, 308)
      val respond: HttpExchange => Served = exchange =>
        exchange.getRequestURI.getPath.stripPrefix("/") match
          case code if codes.exists(_.toString == code) =>
            Served(code.toInt, "", location = Some(s"/moved-$code"))
          case path if path.startsWith("moved-")        => Served(200, path)
          case _                                        => Served(404, "unexpected")
      ZIO.scoped:
        for
          origin  <- serving(respond)
          client  <- ZIO.service[HttpClient]
          results <-
            ZIO.foreach(codes)(code => client.getString(HttpRequest(Url(s"$origin/$code")), limit).either)
        yield assertTrue(results == codes.map(code => Right(s"moved-$code")))
    ,
    test("a cross-origin redirect strips lowercase authorization and proxy-authorization headers"):
      val lowercaseCredentials =
        Map("authorization" -> "token x", "proxy-authorization" -> "Basic cHJveHk=", "cookie" -> "session=s")
      observeTwoServerRedirect(target => s"$target/landing", lowercaseCredentials).map: observed =>
        assertTrue(
          observed.result == Right("arrived"),
          observed.originCredentials == Map(
            "Authorization"       -> "token x",
            "Proxy-Authorization" -> "Basic cHJveHk=",
            "Cookie"              -> "session=s",
          ),
          observed.credentials.isEmpty,
          observed.keptHeaders == Map(
            "Accept"     -> Some(octetStreamMime),
            "User-Agent" -> Some(HttpRequest.userAgent),
          ),
        )
    ,
    test("a cross-origin redirect strips caller Host so the target receives its own host:port"):
      assertCrossOriginHostReplaced("Host")
    ,
    test("a cross-origin redirect strips lowercase host so the target receives its own host:port"):
      assertCrossOriginHostReplaced("host")
    ,
    test("a live https redirect to plain http is refused without contacting the http target"):
      val plainHits = AtomicInteger(0)
      val effect    = ZIO.scoped:
        for
          plainOrigin <- serving: _ =>
                           val _ = plainHits.incrementAndGet()
                           Served(200, "downgraded")
          targetUrl    = s"$plainOrigin/downgraded"
          tlsOrigin   <- servingTls(loopback, _ => Served(302, "", location = Some(targetUrl)))
          client      <- ZIO.service[HttpClient]
          result      <- client.getString(HttpRequest(Url(s"$tlsOrigin/start")), limit).either
        yield assertTrue(
          result == Left(
            HttpError.Transport(s"refusing to follow a redirect from https to http: $targetUrl"),
          ),
          plainHits.get() == 0,
        )
      effect.provideLayer(clientTrusting(loopback))
    ,
    test(
      "a live https to https cross-origin redirect delivers the body and strips credentials and origin Host",
    ):
      val originCredentials = AtomicReference(Map.empty[String, String])
      val originHosts       = AtomicReference(List.empty[String])
      val targetCredentials = AtomicReference(Map("not" -> "reached"))
      val targetHosts       = AtomicReference(List.empty[String])
      val effect            = ZIO.scoped:
        for
          target        <- servingTls(
                             loopback,
                             exchange =>
                               targetCredentials.set(credentialsOf(exchange))
                               targetHosts.set(
                                 Option(exchange.getRequestHeaders.get("Host")).fold(Nil)(_.asScala.toList),
                               )
                               if exchange.getRequestURI.getPath == "/landing" then Served(200, "arrived")
                               else Served(404, "unexpected"),
                           )
          origin        <- servingTls(
                             loopback,
                             exchange =>
                               originCredentials.set(credentialsOf(exchange))
                               originHosts.set(
                                 Option(exchange.getRequestHeaders.get("Host")).fold(Nil)(_.asScala.toList),
                               )
                               Served(302, "", location = Some(s"$target/landing")),
                           )
          client        <- ZIO.service[HttpClient]
          originHostPort = origin.stripPrefix("https://")
          targetHostPort = target.stripPrefix("https://")
          result        <- client
                             .getString(
                               HttpRequest(Url(s"$origin/asset"), credentials + ("Host" -> originHostPort)),
                               limit,
                             )
                             .either
        yield assertTrue(
          originHostPort != targetHostPort,
          result == Right("arrived"),
          originCredentials.get() == Map(
            "Authorization"       -> "token x",
            "Proxy-Authorization" -> "Basic cHJveHk=",
            "Cookie"              -> "session=s",
          ),
          originHosts.get() == List(originHostPort),
          targetCredentials.get().isEmpty,
          targetHosts.get() == List(targetHostPort),
        )
      effect.provideLayer(clientTrusting(loopback)),
  ).provideLayerShared(ZioHttpClient.live) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
