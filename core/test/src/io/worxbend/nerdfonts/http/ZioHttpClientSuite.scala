package io.worxbend.nerdfonts.http

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

import scala.jdk.CollectionConverters.ListHasAsScala
import scala.util.Using

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import zio.IO
import zio.Scope
import zio.ZIO
import zio.ZLayer
import zio.durationInt
import zio.http.ClientSSLConfig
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

  private def withServer[A](respond: HttpExchange => Served)(
      test: (HttpClient, Url) => IO[Nothing, A],
  ): ZIO[HttpClient, Nothing, A] = ZIO.scoped:
    for
      origin <- serving(respond)
      client <- ZIO.service[HttpClient]
      result <- test(client, Url(s"$origin/asset"))
    yield result

  /** A loopback server stopped with the scope; yields its origin, `http://127.0.0.1:<port>`. */
  private def serving(respond: HttpExchange => Served): ZIO[Scope, Nothing, String] = ZIO
    .acquireRelease(ZIO.attemptBlockingIO(startServer(respond)).orDie)(server =>
      ZIO.attemptBlocking(server.stop(0)).orDie,
    )
    .map(server => s"http://127.0.0.1:${server.getAddress.getPort}")

  /** The credential headers a request carried, keyed by the name asked for; the JDK server matches case-insensitively. */
  private def credentialsOf(exchange: HttpExchange): Map[String, String] =
    credentialNames.flatMap(name => Option(exchange.getRequestHeaders.getFirst(name)).map(name -> _)).toMap

  private val credentialNames: List[String] = List("Authorization", "Proxy-Authorization", "Cookie")

  // `cookie` in lower case: the redirect rule must match header names case-insensitively (RFC 9110 §5.1).
  private val credentials: Map[String, String] =
    Map("Authorization" -> "token x", "Proxy-Authorization" -> "Basic cHJveHk=", "cookie" -> "session=s")

  private def startServer(respond: HttpExchange => Served): HttpServer =
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      exchange =>
        val served = respond(exchange)
        val bytes  = served.body.getBytes(java.nio.charset.StandardCharsets.UTF_8)
        served.contentLength.foreach(length =>
          exchange.getResponseHeaders.set("Content-Length", length.toString),
        )
        served.location.foreach(value => exchange.getResponseHeaders.set("Location", value))
        // A response length of 0 makes `HttpServer` stream the body chunked, with no `Content-Length` at all.
        val length = if served.chunked then 0L else if bytes.isEmpty then -1L else bytes.length.toLong
        exchange.sendResponseHeaders(served.status, length)
        Using.resource(exchange.getResponseBody)(_.write(bytes)),
    )
    server.start()
    server

  // Self-signed test certificates; `resources/tls/README.md` says how they were made. `wrong-host.p12`
  // names only `dns:wrong.invalid`; `loopback.p12` names `ip:127.0.0.1`, the control that proves a swapped
  // trust store is honoured, so the wrong-host refusal can only be the hostname check.
  private val wrongHost        = "tls/wrong-host.p12"
  private val loopback         = "tls/loopback.p12"
  private val keyStorePassword = "changeit"

  /** A loopback TLS server presenting `keyStore`'s certificate, stopped with the scope; yields its origin. */
  private def servingTls(keyStore: String): ZIO[Scope, Throwable, String] = ZIO
    .acquireRelease(ZIO.attemptBlocking(startTlsServer(keyStore)))(server =>
      ZIO.attemptBlocking(server.stop(0)).orDie,
    )
    .map(server => s"https://127.0.0.1:${server.getAddress.getPort}")

  private def startTlsServer(keyStore: String): HttpsServer =
    val keys   = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    keys.init(loadKeyStore(keyStore), keyStorePassword.toCharArray)
    val tls    = SSLContext.getInstance("TLS")
    tls.init(keys.getKeyManagers, Array.empty, SecureRandom())
    val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.setHttpsConfigurator(HttpsConfigurator(tls))
    server.createContext("/", exchange => exchange.sendResponseHeaders(200, -1L))
    server.start()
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
      val seenByTarget        = AtomicReference(Map("not" -> "reached"))
      val keptByTarget        = AtomicReference(Map.empty[String, Option[String]])
      val keptNames           = List("Accept", "User-Agent")
      val octetStream: String = "application/octet-stream"
      ZIO.scoped:
        for
          target <- serving: exchange =>
                      seenByTarget.set(credentialsOf(exchange))
                      keptByTarget.set(
                        keptNames.map(name => name -> Option(exchange.getRequestHeaders.getFirst(name))).toMap,
                      )
                      Served(200, "arrived")
          origin <- serving(_ => Served(302, "", location = Some(s"$target/landing")))
          client <- ZIO.service[HttpClient]
          request = HttpRequest(Url(s"$origin/asset"), credentials + ("Accept" -> octetStream))
          result <- client.getString(request, limit).either
        yield assertTrue(
          result == Right("arrived"),
          seenByTarget.get().isEmpty,
          keptByTarget.get() == Map(
            "Accept"     -> Some(octetStream),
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
    test("non-redirect 3xx responses (304, 305) are not followed even with a Location header"):
      val hits = AtomicInteger(0)
      withServer(exchange =>
        val _ = hits.incrementAndGet()
        if exchange.getRequestURI.getPath.endsWith("304") then Served(304, "", location = Some("/moved"))
        else Served(305, "", location = Some("/moved")),
      ): (client, base) =>
        for
          notModified <- client.getString(HttpRequest(Url(s"${base.value}304")), limit).either
          useProxy    <- client.getString(HttpRequest(Url(s"${base.value}305")), limit).either
        yield assertTrue(
          notModified == Left(HttpError.Status(304)),
          useProxy == Left(HttpError.Status(305)),
          hits.get() == 2,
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
    test("redirectTarget follows an https to https hop to another host"):
      ZIO.succeed(
        assertTrue(
          ZioHttpClient.redirectTarget(url("https://github.com/a"), url("https://objects.example/b")) ==
            Right(Some(url("https://objects.example/b"))),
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
          !ZioHttpClient.sameOrigin(url("https://github.com/a"), url("https://objects.example/b")),
          // A scheme change alone is a different origin, which the host-only check used to miss.
          !ZioHttpClient.sameOrigin(url("https://github.com/a"), url("http://github.com/b")),
          !ZioHttpClient.sameOrigin(url("https://github.com:443/a"), url("https://github.com:8443/b")),
        ),
      ),
  ).provideLayerShared(ZioHttpClient.live) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
