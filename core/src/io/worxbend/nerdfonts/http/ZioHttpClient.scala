package io.worxbend.nerdfonts.http

import io.worxbend.nerdfonts.Diagnostics
import io.worxbend.nerdfonts.Quoting

import java.net.InetSocketAddress
import java.net.URI
import java.util.Locale

import scala.annotation.tailrec
import scala.util.Try

import zio.Duration
import zio.Exit
import zio.IO
import zio.Promise
import zio.Ref
import zio.Scope
import zio.Trace
import zio.UIO
import zio.ZIO
import zio.ZLayer
import zio.durationInt
import zio.http.Client
import zio.http.ClientDriver
import zio.http.ClientSSLConfig
import zio.http.ConnectionPool
import zio.http.ConnectionPoolConfig
import zio.http.Decompression
import zio.http.DnsResolver
import zio.http.Header
import zio.http.Headers
import zio.http.Proxy
import zio.http.Request
import zio.http.Response
import zio.http.Scheme
import zio.http.URL
import zio.http.WebSocketApp
import zio.http.WebSocketConfig
import zio.http.ZClient
import zio.http.internal.ChannelState
import zio.http.netty.NettyConfig
import zio.http.netty.client.NettyClientDriver

/**
 * The production `HttpClient`, backed by zio-http/Netty.
 *
 * Two things this adapter insists on that the library does not give for free:
 *   - TLS validation. `Client.default` accepts expired and self-signed certificates in zio-http 3.11.x
 *     (re-checked on the pinned 3.11.6; the TLS behaviour tests in `ZioHttpClientSuite` are the guard), so
 *     [[ZioHttpClient.hardenedClient]] builds a `Client` explicitly from the JDK's own trust store instead.
 *   - Redirects that never leak credentials or stale `Host` cross-origin and never downgrade the transport.
 *     zio-http has redirects off by default (every GitHub release download redirects at least once), and its
 *     built-in `ZClientAspect.followRedirects` forwards every request header, `Authorization` included, to
 *     whatever host the redirect points at. `followRedirects` is a small hand-rolled loop instead, so `Host`
 *     is stripped case-insensitively alongside `Authorization`, `Proxy-Authorization`, and `Cookie` — none is
 *     sent today, but this is the invariant that must hold if one ever is — whenever the redirect target's
 *     scheme, host (case-insensitively), or effective port changes (so `NettyRequestEncoder` populates the
 *     target's `host:port`), and an `https` response may never redirect to any non-`https` scheme (regardless
 *     of scheme casing, not only plain `http`): any such downgrade is refused without contacting the target
 *     and surfaces as
 *     `HttpError.Transport("refusing to follow a redirect from https to <scheme>: <target url>")`. zio-http
 *     provides neither rule.
 *
 * Initial request URLs must be absolute `http` or `https` URLs (schemes matched case-insensitively and
 * normalized); malformed, relative, and non-HTTP(S) initial URLs are rejected as `HttpError.Transport`. At
 * most five redirects are followed, and only for the RFC 9110 redirect codes `301`, `302`, `303`, `307`,
 * and `308`. A redirect past the fifth hop, one whose `Location` is missing or does not resolve, or an `http`
 * redirect targeting a non-HTTP(S) scheme is not followed: the 3xx itself is delivered as
 * `HttpError.Status(code)` (e.g. `302 Found`).
 *
 * Each redirect hop's response lives in its own child scope, forked from the caller's scope and closed
 * before the next hop is requested, immediately when a hop is rejected (non-2xx, oversized `Content-Length`,
 * or downgraded redirect), and immediately via `ensuring` when `delivered.body` finishes, truncates, fails,
 * or is interrupted. A redirect chain therefore holds at most one open connection, a pulled stream releases
 * its Netty channel and pool slot as soon as the stream ends, and only an unpulled `HttpResponse` stays
 * open until the caller's scope closes.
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
      url             <- validatedUrl(request.url)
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
    yield delivered.copy(body = delivered.body.ensuring(hop.close(Exit.unit)))

  // The instance `apply` (what `ZClient.streaming` calls) streams the body; not the deprecated instance
  // `request`/`batched`: `batched` materialises the whole body in memory before this method even returns,
  // which a 768 MiB font archive must never do.
  // Each hop runs in a child of the caller's scope. A followed redirect or rejected hop closes its child
  // immediately; `get` also closes an accepted hop as soon as `delivered.body` finishes, truncates, fails,
  // or is interrupted, so only an unpulled response stays open until the caller's scope exits.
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
      response.rawHeader(Header.Location) match
        case None              => ZIO.none
        case Some(rawLocation) => ZIO
            .fromEither(ZioHttpClient.resolveLocation(request.url, rawLocation))
            .map(_.map(next => request.copy(url = next, headers = headersForRedirect(request, next))))

  private def validatedUrl(raw: Url): IO[HttpError, URL] = ZIO
    .fromEither(URL.decode(raw.value))
    .mapError(transportError)
    .map(ZioHttpClient.normalizeScheme)
    .flatMap: url =>
      if url.kind.isAbsolute && ZioHttpClient.isHttpScheme(url) then ZIO.succeed(url)
      else ZIO.fail(HttpError.Transport(s"unsupported URL: ${Quoting.quote(raw.value)}"))

  // Keyed on the whole origin, not the host alone: a same-host `https` -> `http` hop is a different origin
  // and must not carry credentials or the prior origin's `Host` (stripping `Host` lets `NettyRequestEncoder`
  // populate the redirect target's `hostPort`).
  private def headersForRedirect(request: Request, next: URL): Headers =
    if ZioHttpClient.sameOrigin(request.url, next) then request.headers
    else Headers(request.headers.filterNot(header => ZioHttpClient.isOriginBound(header.headerName)))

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

  private val defaultMaxPoolConnections: Int = 8

  private val defaultPoolIdleTtl = 30.seconds

  /** RFC 9110 redirect codes that carry a `Location` target; excludes 300, 304 and deprecated 305. */
  private val redirectStatuses: Set[Int] = Set(301, 302, 303, 307, 308)

  /**
   * Parses and resolves a raw `Location` header value against `from` per RFC 3986 §5.2, preserving
   * network-path references (`//host/path`) that `zio.http.URL.decode` would otherwise treat as relative
   * paths and rejecting empty or hostless authorities (`///path`) so the 3xx status is delivered unchanged.
   *
   * Non-`//` relative references are resolved before `URL.decode`: `Path.decodeRaw` eagerly calls
   * `removeDotSegments()` (stripping leading `.` and `..` before `URL.resolve` sees the base path), and
   * `URL.resolve` ignores `hasTrailingSlash` on relative merges.
   */
  private[http] def resolveLocation(from: URL, rawLocation: String): Either[DowngradedRedirect, Option[URL]] =
    val normalizedFrom = normalizeScheme(from)
    val trimmed        = rawLocation.trim
    if trimmed.isEmpty then Right(None)
    else
      val decoded =
        if trimmed.startsWith("//") then decodeNetworkPath(normalizedFrom, trimmed)
        else if hasSchemePrefix(trimmed) then URL.decode(trimmed).toOption
        else resolveRelativeReference(normalizedFrom, trimmed)
      decoded match
        case None           => Right(None)
        case Some(location) => redirectTarget(normalizedFrom, location)

  private def decodeNetworkPath(normalizedFrom: URL, reference: String): Option[URL] =
    val hasValidHost = Try(URI(reference)).toOption.exists(uri => Option(uri.getHost).exists(_.nonEmpty))
    if hasValidHost then URL.decode(s"${scheme(normalizedFrom)}:$reference").toOption else None

  // RFC 3986 §3.1 / §4.2: a scheme precedes `:` before any `/`, `?`, or `#`; a relative reference's first
  // segment cannot contain `:` (`./this:that` or `foo/bar:baz` has `.` or `/` before `:`).
  private def hasSchemePrefix(reference: String): Boolean =
    val prefixEnd = reference.indexWhere(ch => ch == '/' || ch == '?' || ch == '#')
    val prefix    = if prefixEnd < 0 then reference else reference.substring(0, prefixEnd)
    prefix.contains(':')

  // RFC 3986 §5.2.2 without `java.net.URI`'s RFC 2396 quirk (which drops the last base path segment on `?query`).
  private def resolveRelativeReference(normalizedFrom: URL, reference: String): Option[URL] =
    normalizedFrom.kind match
      case URL.Location.Relative                              => None
      case URL.Location.Absolute(baseScheme, host, maybePort) =>
        val (beforeFragment, rFragment) = splitAtFirst(reference, '#')
        val (rPath, rQuery)             = splitAtFirst(beforeFragment, '?')
        // `Path.encode` joins decoded segments without percent-encoding, and `Path.encodeBuilder` is `private[http]`;
        // `URL(path).encode` delegates to `encodeBuilder().toString` so percent-encoding survives before
        // `queryParams.encode` runs.
        val basePath                    = URL(normalizedFrom.path).encode
        val (targetPath, targetQuery)   =
          if rPath.isEmpty then (basePath, rQuery.fold(normalizedFrom.queryParams.encode)(q => s"?$q"))
          else
            val merged = if rPath.startsWith("/") then rPath else mergePaths(basePath, rPath)
            (removeDotSegments(merged), rQuery.fold("")(q => s"?$q"))
        val portPart                    = maybePort.fold("")(p => s":$p")
        val fragmentPart                = rFragment.fold("")(f => s"#$f")
        URL.decode(s"${baseScheme.encode}://$host$portPart$targetPath$targetQuery$fragmentPart").toOption

  private def splitAtFirst(value: String, delimiter: Char): (String, Option[String]) =
    val index = value.indexOf(delimiter.toInt)
    if index < 0 then (value, None)
    else (value.substring(0, index), Some(value.substring(index + 1)))

  private def mergePaths(basePath: String, relativePath: String): String =
    if basePath.isEmpty then s"/$relativePath"
    else
      val lastSlash = basePath.lastIndexOf('/')
      if lastSlash >= 0 then basePath.substring(0, lastSlash + 1) + relativePath
      else s"/$relativePath"

  // RFC 3986 §5.2.4 dot-segment removal.
  @tailrec
  private def removeDotSegments(input: String, output: String = ""): String =
    if input.isEmpty then output
    else if input.startsWith("../") then removeDotSegments(input.substring(3), output)
    else if input.startsWith("./") then removeDotSegments(input.substring(2), output)
    else if input.startsWith("/./") then removeDotSegments(input.substring(2), output)
    else if input == "/." then removeDotSegments("/", output)
    else if input.startsWith("/../") then removeDotSegments(input.substring(3), dropLastSegment(output))
    else if input == "/.." then removeDotSegments("/", dropLastSegment(output))
    else if input == "." || input == ".." then output
    else
      val startFrom = if input.startsWith("/") then 1 else 0
      val nextSlash = input.indexOf('/', startFrom)
      if nextSlash < 0 then output + input
      else removeDotSegments(input.substring(nextSlash), output + input.substring(0, nextSlash))

  private def dropLastSegment(output: String): String =
    val lastSlash = output.lastIndexOf('/')
    if lastSlash >= 0 then output.substring(0, lastSlash) else ""

  /**
   * Where a `Location` sends a request for `from`: a [[DowngradedRedirect]] when an `https` request would leave
   * `https` for any non-`https` scheme, `None` when `location` does not resolve or an `http` request targets a
   * non-HTTP(S) scheme (the redirect is then delivered as its own status), else `Some(next)`. Pure, so the
   * downgrade refusal is tested directly rather than through a trusted TLS server that redirects.
   */
  private[http] def redirectTarget(from: URL, location: URL): Either[DowngradedRedirect, Option[URL]] =
    val normalizedFrom     = normalizeScheme(from)
    val normalizedLocation = normalizeScheme(location)
    normalizedFrom.resolve(normalizedLocation) match
      case Left(_)     => Right(None)
      case Right(next) =>
        val normalizedNext = normalizeScheme(next)
        if downgrades(normalizedFrom, normalizedNext) then
          Left(DowngradedRedirect(normalizedFrom, normalizedNext))
        else if !isHttpScheme(normalizedNext) then Right(None)
        else Right(Some(normalizedNext))

  /** An `https` response may never leave `https` for any non-`https` scheme; zio-http offers no such rule. */
  private[http] def downgrades(from: URL, to: URL): Boolean =
    isSecure(normalizeScheme(from)) && !isSecure(normalizeScheme(to))

  /** Credentials travel only within one origin; scheme, case-folded host, and effective port must all match. */
  private[http] def sameOrigin(from: URL, to: URL): Boolean =
    val normalizedFrom = normalizeScheme(from)
    val normalizedTo   = normalizeScheme(to)
    normalizedFrom.host.map(_.toLowerCase(Locale.ROOT)) == normalizedTo.host.map(
      _.toLowerCase(Locale.ROOT),
    ) &&
    normalizedFrom.scheme == normalizedTo.scheme &&
    normalizedFrom.portOrDefault == normalizedTo.portOrDefault

  // zio-http's `Scheme.decode` only recognises lowercase `http` and `https`; uppercase/mixed-case schemes
  // decode as `Scheme.Custom`, which has no `defaultPort` and trips `NettyConnectionPool` (`None.get`).
  private def normalizeScheme(url: URL): URL = url.kind match
    case location @ URL.Location.Absolute(Scheme.Custom(s), _, _) if s.equalsIgnoreCase("http")  =>
      url.copy(kind = location.copy(scheme = Scheme.HTTP))
    case location @ URL.Location.Absolute(Scheme.Custom(s), _, _) if s.equalsIgnoreCase("https") =>
      url.copy(kind = location.copy(scheme = Scheme.HTTPS))
    case _                                                                                       => url

  /** Headers that carry credentials and so never cross an origin; matched case-insensitively (RFC 9110 §5.1). */
  private val credentialHeaders: Set[String] = Set("Authorization", "Proxy-Authorization", "Cookie")

  // `Host` is origin-bound rather than a credential; keeping it out of `credentialHeaders` keeps that set
  // focused on secrets while ensuring cross-origin redirects let `NettyRequestEncoder` populate the new host.
  private def isOriginBound(headerName: String): Boolean =
    headerName.equalsIgnoreCase("Host") || credentialHeaders.exists(_.equalsIgnoreCase(headerName))

  private def isSecure(url: URL): Boolean = url.scheme.contains(Scheme.HTTPS)

  private def isHttpScheme(url: URL): Boolean = url.scheme.exists(s => s == Scheme.HTTP || s == Scheme.HTTPS)

  /**
   * Raised when an `https` response redirects to any non-`https` scheme (regardless of scheme casing, not
   * only plain `http`). Carried as a `Throwable` so it travels the same path as any other transport problem
   * and surfaces as `HttpError.Transport`; `Diagnostics.describe` reads `getMessage`, so the message is the
   * whole user-visible text.
   */
  final private[http] class DowngradedRedirect(from: URL, to: URL)
      extends RuntimeException(
        s"refusing to follow a redirect from ${scheme(from)} to ${scheme(to)}: ${to.encode}",
      )

  private def scheme(url: URL): String = url.scheme.map(_.encode).getOrElse("unknown")

  // Dynamic pool avoids zio-http's default `Fixed(10)`, which pre-allocates 10 idle connections per origin/SSL
  // config and spawns replacements on TLS handshake failures.
  private[http] val clientConfig: ZClient.Config = ZClient.Config.default
    .ssl(ClientSSLConfig.FromJavaxNetSsl())
    .dynamicConnectionPool(minimum = 0, maximum = defaultMaxPoolConnections, ttl = defaultPoolIdleTtl)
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
    NettyClientDriver.live >>> ZLayer.fromFunction(drainPoolShutdown),
    // Fast shutdown avoids Netty's 2-second idle quiet period when a test or caller Scope closes.
    ZLayer.succeed(NettyConfig.defaultWithFastShutdown),
    DnsResolver.default,
  )

  private enum PoolLeaseState:
    case Open(active: Int)
    case Draining(active: Int, drained: Promise[Nothing, Unit])

  // ZClient.DriverLive leases and releases connections inside a daemon fiber and resumes the caller once
  // `onResponse` completes, without awaiting that daemon's cleanup. When a failed request invalidates a
  // closed channel (e.g. a TLS mismatch) right before the Client layer closes, ZIO's `ZPool.DefaultPool`
  // `release` enters `finalizeInvalid` and drops `size` to 0 without calling `getAndShutdown`, leaving a
  // concurrent `ZPool.shutdown` suspended forever on `items.awaitShutdown`. Waiting for every in-flight
  // `ConnectionPool.get` scope to finish before closing the pool's inner Scope prevents that race.
  private def drainPoolShutdown(driver: ClientDriver): ClientDriver = new ClientDriver:
    override type Connection = driver.Connection

    override def createConnectionPool(
        dnsResolver: DnsResolver,
        config: ConnectionPoolConfig,
    )(using trace: Trace): ZIO[Scope, Nothing, ConnectionPool[Connection]] = ZIO.uninterruptible:
      for
        gate       <- Ref.make[PoolLeaseState](PoolLeaseState.Open(0))
        innerScope <- ZIO.acquireRelease(Scope.make)(drainAndClose(gate, _))
        pool       <- innerScope.extend(driver.createConnectionPool(dnsResolver, config))
      yield guardedPool(pool, gate)

    override def requestOnChannel(
        channel: Connection,
        location: URL.Location.Absolute,
        request: Request,
        onResponse: Promise[Throwable, Response],
        onComplete: Promise[Throwable, ChannelState],
        enableKeepAlive: Boolean,
        createSocketApp: () => WebSocketApp[Any],
        webSocketConfig: WebSocketConfig,
        bodyReadTimeoutMillis: Option[Long],
    )(using trace: Trace): ZIO[Scope, Throwable, ClientDriver.ChannelInterface] = driver.requestOnChannel(
      channel,
      location,
      request,
      onResponse,
      onComplete,
      enableKeepAlive,
      createSocketApp,
      webSocketConfig,
      bodyReadTimeoutMillis,
    )

  private def guardedPool[A](
      pool: ConnectionPool[A],
      gate: Ref[PoolLeaseState],
  ): ConnectionPool[A] = new ConnectionPool[A]:
    override def get(
        location: URL.Location.Absolute,
        proxy: Option[Proxy],
        sslOptions: ClientSSLConfig,
        maxInitialLineLength: Int,
        maxHeaderSize: Int,
        decompression: Decompression,
        idleTimeout: Option[Duration],
        connectionTimeout: Option[Duration],
        localAddress: Option[InetSocketAddress],
    )(using trace: Trace): ZIO[Scope, Throwable, A] = ZIO.uninterruptibleMask: restore =>
      tryEnterLease(gate).flatMap:
        case false => ZIO.interrupt
        case true  =>
          // Register our slot release before `pool.get` adds its own finalizer so Scope's LIFO close runs
          // `ZPool.release` completely before decrementing the active count and unblocking shutdown.
          ZIO.addFinalizer(leaveLease(gate)) *>
            restore(
              pool.get(
                location,
                proxy,
                sslOptions,
                maxInitialLineLength,
                maxHeaderSize,
                decompression,
                idleTimeout,
                connectionTimeout,
                localAddress,
              ),
            )

    override def invalidate(connection: A)(using trace: Trace): UIO[Unit] = pool.invalidate(connection)

    override def enableKeepAlive: Boolean = pool.enableKeepAlive

  private def tryEnterLease(gate: Ref[PoolLeaseState]): UIO[Boolean] = gate.modify:
    case PoolLeaseState.Open(active) => (true, PoolLeaseState.Open(active + 1))
    case d: PoolLeaseState.Draining  => (false, d)

  private def leaveLease(gate: Ref[PoolLeaseState]): UIO[Unit] = gate
    .modify:
      case PoolLeaseState.Open(active)                             => (ZIO.unit, PoolLeaseState.Open(active - 1))
      case PoolLeaseState.Draining(active, drained) if active <= 1 =>
        (drained.succeed(()).unit, PoolLeaseState.Draining(0, drained))
      case PoolLeaseState.Draining(active, drained)                =>
        (ZIO.unit, PoolLeaseState.Draining(active - 1, drained))
    .flatten

  private def drainAndClose(gate: Ref[PoolLeaseState], innerScope: Scope.Closeable): UIO[Unit] = Promise
    .make[Nothing, Unit]
    .flatMap: drained =>
      gate
        .modify:
          case PoolLeaseState.Open(0)            => (ZIO.unit, PoolLeaseState.Draining(0, drained))
          case PoolLeaseState.Open(active)       => (drained.await, PoolLeaseState.Draining(active, drained))
          case d @ PoolLeaseState.Draining(0, _) => (ZIO.unit, d)
          case d @ PoolLeaseState.Draining(_, w) => (w.await, d)
        .flatten
        .ensuring(innerScope.close(Exit.unit))

  /**
   * The `HttpClient` port, wired onto whatever `Client` is in the environment. TLS validation and timeouts
   * come from that `Client`, so this layer alone does not meet the TLS invariant: [[live]]
   * (`hardenedClient >>> layer`) is the only wiring that does. `layer` exists for tests that swap the trust
   * store through `clientWith`.
   */
  val layer: ZLayer[Client, Nothing, HttpClient] = ZLayer.fromFunction(ZioHttpClient(_))

  /** The hardened client wired straight through to the port; the only layer a production run needs. */
  val live: ZLayer[Any, Throwable, HttpClient] = hardenedClient >>> layer
