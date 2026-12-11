package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.http.ByteLimit
import io.worxbend.nerdfonts.http.HttpClient
import io.worxbend.nerdfonts.http.HttpError
import io.worxbend.nerdfonts.http.HttpRequest
import io.worxbend.nerdfonts.http.HttpResponse
import io.worxbend.nerdfonts.http.Overflow

import zio.Scope
import zio.ZIO

/**
 * Wraps a delegate `HttpClient`, handing every request and the delegate's (not yet run) answer to `tap`, so
 * a test can delay a request, register a finalizer in its response `Scope`, or rewrite its body without
 * writing a whole `HttpClient`. A tap that does not care about a request returns the answer unchanged.
 */
final private[install] class TappedHttpClient(delegate: HttpClient)(
    tap: (HttpRequest, ZIO[Scope, HttpError, HttpResponse]) => ZIO[Scope, HttpError, HttpResponse],
) extends HttpClient:
  def get(
      request: HttpRequest,
      limit: ByteLimit,
      overflow: Overflow,
  ): ZIO[Scope, HttpError, HttpResponse] = tap(request, delegate.get(request, limit, overflow))
