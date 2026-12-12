package io.worxbend.nerdfonts.http

import io.worxbend.nerdfonts.Diagnostics

import zio.Exit
import zio.IO
import zio.Scope
import zio.ZIO
import zio.ZLayer
import zio.durationInt
import zio.http.Client
import zio.http.ClientSSLConfig
import zio.http.DnsResolver
import zio.http.Header
import zio.http.Headers
import zio.http.Request
import zio.http.Response
import zio.http.Scheme
import zio.http.URL
import zio.http.ZClient
import zio.http.netty.NettyConfig
import zio.http.netty.client.NettyClientDriver

/**
 * The production `HttpClient`, backed by zio-http/Netty.
 *
 * Two things this adapter insists on that the library does not give for free:
 *   - TLS validation. `Client.default` accepts expired and self-signed certificates in zio-http 3.11.x
 *     (re-checked on the pinned 3.11.6; the TLS behaviour tests in `ZioHttpClientSuite` are the guard), so
 *     [[ZioHttpClient.hardenedClient]] builds a `Client` explicitly from the JDK's own trust store instead.
 *   - Redirects that never leak credentials cross-host, and never silently downgrade the transport. zio-http
 *     has redirects off by default (every GitHub release download redirects at least once), and its built-in
 *     `ZClientAspect.followRedirects` forwards every request header, `Authorization` included, to whatever
 *     host the redirect points at. `followRedirects` is a small hand-rolled loop instead, so the credential
 *     headers `Authorization`, `Proxy-Authorization` and `Cookie` — none is sent today, but this is the
 *     invariant that must hold if one ever is — are dropped, whatever their case, the moment the redirect
 *     target's scheme, host or port differs from the original request's, and an `https` response may never
 *     redirect to plain `http`; zio-http provides neither rule.
 *
 * At most five redirects are followed, and only for the RFC 9110 redirect codes `301`, `302`, `303`, `307`,
 * and `308`. A redirect past the fifth hop, one whose `Location` is missing or does not resolve, or an `http`
 * redirect targeting a non-HTTP(S) scheme is not followed: the 3xx itself is delivered as
 * `HttpError.Status(code)` (e.g. `302 Found`).
 *
 * Each redirect hop's response lives in its own child scope, closed before the next hop is requested or
 * immediately when a hop is rejected (non-2xx, oversized `Content-Length`, or downgraded redirect), so a
 * redirect chain holds at most one open connection and only an accepted final response stays open until the
 * caller's scope closes.
 *
 * TLS validation and timeouts come from the supplied `client`, not from this class: [[ZioHttpClient.live]]
 * (`hardenedClient >>> layer`) is the only wiring that meets the TLS invariant.
 */
final class ZioHttpClient(client: Client) extends HttpClient:
  def get(
      request: HttpRequest,
      limit: ByteLimit,
      overflow: Overflow,
  ): ZIO[Scope, HttpError, HttpResponse] =
    for
      url             <- ZIO.fromEither(URL.decode(request.url.value)).mapError(transportError)
      (hop, response) <-
        followRedirects(Request.get(url).addHeaders(headersFor(request)), ZioHttpClient.maxRedirects)
          .mapError(transportError)
      delivered       <- ResponseDelivery
                           .deliver(
                             response.status.code,
                             contentLength(response),
                             limit,
                             overflow,
                             response.body.asStream,
                           )
                           .onError(cause => hop.close(Exit.failCause(cause)))
    yield delivered

  // The instance `apply` (what `ZClient.streaming` calls) streams the body; not the deprecated instance
  // `request`/`batched`: `batched` materialises the whole body in memory before this method even returns,
  // which a 768 MiB font archive must never do.
  // Each hop runs in a child of the caller's scope. A followed redirect or rejected hop closes its child
  // immediately; only an accepted response stays open until the caller's scope closes.
  private def followRedirects(
      request: Request,
      remaining: Int,
  ): ZIO[Scope, Throwable, (Scope.Closeable, Response)] =
    for
      hop      <- ZIO.scopeWith(_.fork)
      response <- hop.extend[Any](client(request)).onError(cause => hop.close(Exit.failCause(cause)))
      redirect <- nextHop(request, response, remaining).onError(cause => hop.close(Exit.failCause(cause)))
      finalHop <- redirect match
                    case Some(next) => hop.close(Exit.unit) *> followRedirects(next, remaining - 1)
                    case None       => ZIO.succeed((hop, response))
    yield finalHop

  /** The request a redirect response sends us to, if it is one this client follows; a downgrade fails. */
  private def nextHop(
      request: Request,
      response: Response,
      remaining: Int,
  ): IO[Throwable, Option[Request]] =
    if !ZioHttpClient.redirectStatuses.contains(response.status.code) || remaining <= 0 then ZIO.none
    else
      response.header(Header.Location) match
        case None                            => ZIO.none
        case Some(Header.Location(location)) => ZIO
            .fromEither(ZioHttpClient.redirectTarget(request.url, location))
            .map(_.map(next => request.copy(url = next, headers = headersForRedirect(request, next))))

  // Keyed on the whole origin, not the host alone: a same-host `https` -> `http` hop is a different origin
  // and must not carry credentials either.
  private def headersForRedirect(request: Request, next: URL): Headers =
    if ZioHttpClient.sameOrigin(request.url, next) then request.headers
    else Headers(request.headers.filterNot(header => ZioHttpClient.isCredential(header.headerName)))

  private def headersFor(request: HttpRequest): Headers =
    // Header names are case-insensitive (RFC 9110 §5.1), so a caller's `user-agent` must displace the
    // default too; otherwise both reach zio-http, which keeps whichever the map happens to iterate last.
    val defaults = Map("User-Agent" -> HttpRequest.userAgent)
      .filterNot((name, _) => request.headers.keysIterator.exists(_.equalsIgnoreCase(name)))
    val merged   = defaults ++ request.headers
    Headers(merged.toSeq.map((name, value) => Header.Custom(name, value)))

  private def contentLength(response: Response): Option[Long] =
    response.header(Header.ContentLength).map(_.length)

  private def transportError(cause: Throwable): HttpError = HttpError.Transport(Diagnostics.describe(cause))

object ZioHttpClient:
  private val maxRedirects: Int = 5

  private val defaultConnectionTimeout = 30.seconds

  /** RFC 9110 redirect codes that carry a `Location` target; excludes 300, 304 and deprecated 305. */
  private val redirectStatuses: Set[Int] = Set(301, 302, 303, 307, 308)

  /**
   * Where a `Location` sends a request for `from`: a [[DowngradedRedirect]] when an `https` request would leave
   * `https` for any non-`https` scheme, `None` when `location` does not resolve or an `http` request targets a
   * non-HTTP(S) scheme (the redirect is then delivered as its own status), else `Some(next)`. Pure, so the
   * downgrade refusal is tested directly rather than through a trusted TLS server that redirects.
   */
  private[http] def redirectTarget(from: URL, location: URL): Either[DowngradedRedirect, Option[URL]] =
    from.resolve(location) match
      case Left(_)                               => Right(None)
      case Right(next) if downgrades(from, next) => Left(DowngradedRedirect(from, next))
      case Right(next) if !isHttpScheme(next)    => Right(None)
      case Right(next)                           => Right(Some(next))

  /** An `https` response may never leave `https` for any non-`https` scheme; zio-http offers no such rule. */
  private[http] def downgrades(from: URL, to: URL): Boolean = isSecure(from) && !isSecure(to)

  /** Credentials travel only within one origin; a scheme or port change is a different origin than the host alone. */
  private[http] def sameOrigin(from: URL, to: URL): Boolean =
    from.host == to.host && from.scheme == to.scheme && from.port == to.port

  /** Headers that carry credentials and so never cross an origin; matched case-insensitively (RFC 9110 §5.1). */
  private val credentialHeaders: Set[String] = Set("Authorization", "Proxy-Authorization", "Cookie")

  private def isCredential(headerName: String): Boolean =
    credentialHeaders.exists(_.equalsIgnoreCase(headerName))

  private def isSecure(url: URL): Boolean = url.scheme.contains(Scheme.HTTPS)

  private def isHttpScheme(url: URL): Boolean = url.scheme.exists(s => s == Scheme.HTTP || s == Scheme.HTTPS)

  /**
   * Raised when a secure response redirects to plain `http`. Carried as a `Throwable` so it travels the same
   * path as any other transport problem and surfaces as `HttpError.Transport`; `Diagnostics.describe` reads
   * `getMessage`, so the message is the whole user-visible text.
   */
  final private[http] class DowngradedRedirect(from: URL, to: URL)
      extends RuntimeException(
        s"refusing to follow a redirect from ${scheme(from)} to ${scheme(to)}: ${to.encode}",
      )

  private def scheme(url: URL): String = url.scheme.map(_.encode).getOrElse("unknown")

  private[http] val clientConfig: ZClient.Config = ZClient.Config.default
    .ssl(ClientSSLConfig.FromJavaxNetSsl())
    .connectionTimeout(defaultConnectionTimeout)
    .noIdleTimeout

  /**
   * The TLS-hardened `Client` layer: `ClientSSLConfig.FromJavaxNetSsl()` uses the JDK's default trust
   * manager, which — unlike `Client.default` — actually rejects expired and self-signed certificates.
   * The only client timer is the connect attempt. zio-http's default idle timeout of 50 seconds would
   * install a Netty read timeout and close a quiet transfer inside the caller's deadline.
   */
  val hardenedClient: ZLayer[Any, Throwable, Client] = clientWith(clientConfig)

  /** The one Netty `Client` wiring, over `config`; tests reuse it to swap only the trust store. */
  private[http] def clientWith(config: ZClient.Config): ZLayer[Any, Throwable, Client] = ZLayer.make[Client](
    ZLayer.succeed(config),
    ZClient.customized,
    NettyClientDriver.live,
    ZLayer.succeed(NettyConfig.default),
    DnsResolver.default,
  )

  /**
   * The `HttpClient` port, wired onto whatever `Client` is in the environment. TLS validation and timeouts
   * come from that `Client`, so this layer alone does not meet the TLS invariant: [[live]]
   * (`hardenedClient >>> layer`) is the only wiring that does. `layer` exists for tests that swap the trust
   * store through `clientWith`.
   */
  val layer: ZLayer[Client, Nothing, HttpClient] = ZLayer.fromFunction(ZioHttpClient(_))

  /** The hardened client wired straight through to the port; the only layer a production run needs. */
  val live: ZLayer[Any, Throwable, HttpClient] = hardenedClient >>> layer
