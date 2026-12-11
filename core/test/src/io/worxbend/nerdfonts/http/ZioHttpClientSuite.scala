package io.worxbend.nerdfonts.http

import io.worxbend.nerdfonts.http.HttpClient.getString

import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import scala.jdk.CollectionConverters.ListHasAsScala
import scala.util.Using

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import zio.IO
import zio.Scope
import zio.ZIO
import zio.durationInt
import zio.http.ClientSSLConfig
import zio.http.URL
import zio.test.Spec
import zio.test.TestEnvironment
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
    .acquireRelease(ZIO.succeed(startServer(respond)))(server => ZIO.succeed(server.stop(0)))
    .map(server => s"http://127.0.0.1:${server.getAddress.getPort}")

  private def authorizationOf(exchange: HttpExchange): Option[String] =
    Option(exchange.getRequestHeaders.getFirst("Authorization"))

  private def startServer(respond: HttpExchange => Served): HttpServer =
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      exchange =>
        val served = respond(exchange)
        val bytes  = served.body.getBytes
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
      for
        port   <- ZIO.succeed(
                    Using.resource(ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress))(_.getLocalPort),
                  )
        client <- ZIO.service[HttpClient]
        result <- client.getString(HttpRequest(Url(s"http://127.0.0.1:$port/")), limit).either
      yield assertTrue(result.left.exists(_.isInstanceOf[HttpError.Transport]))
    ,
    test("a malformed URL is a Transport error rather than an exception"):
      for
        client <- ZIO.service[HttpClient]
        result <- client.getString(HttpRequest(Url("not a url")), limit).either
      yield assertTrue(result.left.exists(_.isInstanceOf[HttpError.Transport]))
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
    test("a cross-origin redirect drops the Authorization header"):
      val seenByTarget = AtomicReference(Option("not reached"))
      ZIO.scoped:
        for
          target <- serving: exchange =>
                      seenByTarget.set(authorizationOf(exchange))
                      Served(200, "arrived")
          origin <- serving(_ => Served(302, "", location = Some(s"$target/landing")))
          client <- ZIO.service[HttpClient]
          request = HttpRequest(Url(s"$origin/asset"), Map("Authorization" -> "token x"))
          result <- client.getString(request, limit).either
        yield assertTrue(result == Right("arrived"), seenByTarget.get().isEmpty)
    ,
    test("a same-origin redirect keeps the Authorization header"):
      val seenAfterRedirect               = AtomicReference(Option.empty[String])
      val respond: HttpExchange => Served = exchange =>
        if exchange.getRequestURI.getPath == "/asset" then Served(302, "", location = Some("/moved"))
        else
          seenAfterRedirect.set(authorizationOf(exchange))
          Served(200, "arrived")
      withServer(respond): (client, url) =>
        client
          .getString(HttpRequest(url, Map("Authorization" -> "token x")), limit)
          .either
          .map(result => assertTrue(result == Right("arrived"), seenAfterRedirect.get().contains("token x")))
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
  ).provideLayerShared(ZioHttpClient.live)
