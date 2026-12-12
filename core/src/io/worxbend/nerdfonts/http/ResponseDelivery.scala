package io.worxbend.nerdfonts.http

import io.worxbend.nerdfonts.Diagnostics

import zio.Chunk
import zio.IO
import zio.ZIO
import zio.stream.ZChannel
import zio.stream.ZPipeline
import zio.stream.ZStream

/**
 * The response discipline every `HttpClient` shares, kept in one place so the production adapter and the
 * test fake cannot disagree about it: a non-2xx status and a too-large `Content-Length` are refused before
 * a caller ever sees a body, and the body itself is capped by `cappedBody`.
 */
object ResponseDelivery:
  /**
   * Turns a received response into what the `HttpClient` contract promises. Every adapter must route its
   * response through here; an adapter that hands back a body any other way breaks that contract.
   *
   * @param status        the numeric HTTP status; anything outside 2xx fails with `HttpError.Status`
   * @param contentLength the declared `Content-Length`, if the response carried one; above `limit` it fails
   *                      with `HttpError.TooLarge(limit, Some(declared))` before the body is touched
   * @param limit         the most body bytes a caller may receive
   * @param overflow      what happens past `limit`: `Reject` fails the stream with `TooLarge(limit, None)`,
   *                      `Truncate` ends it at `limit`
   * @param body          the raw body; its failures surface as `HttpError.Transport`
   */
  def deliver(
      status: Int,
      contentLength: Option[Long],
      limit: ByteLimit,
      overflow: Overflow,
      body: ZStream[Any, Throwable, Byte],
  ): IO[HttpError, HttpResponse] = refusal(status, contentLength, limit) match
    case Some(error) => ZIO.fail(error)
    case None        => ZIO.succeed(HttpResponse(cappedBody(body, limit, overflow)))

  private def refusal(status: Int, contentLength: Option[Long], limit: ByteLimit): Option[HttpError] =
    if !isSuccess(status) then Some(HttpError.Status(status))
    else contentLength.filter(limit.exceededBy).map(declared => HttpError.TooLarge(limit, Some(declared)))

  private def isSuccess(status: Int): Boolean = status >= 200 && status <= 299

  /**
   * Caps a raw byte stream at `limit`, translating any transport failure into `HttpError.Transport` along
   * the way.
   *
   * Enforced chunk-at-a-time, never byte-at-a-time: per-byte effect allocation would dominate the cost of
   * hashing and copying a 768 MiB archive. `Overflow.Truncate` relies on `ZStream#take`, which already stops
   * pulling upstream once enough elements have been produced; `Overflow.Reject` pipes chunks through
   * `rejectOver` (`ZPipeline.fromChannel`) and fails with `TooLarge` the moment a chunk would push the total
   * past `limit`, without ever needing to buffer the excess.
   */
  private def cappedBody(
      body: ZStream[Any, Throwable, Byte],
      limit: ByteLimit,
      overflow: Overflow,
  ): ZStream[Any, HttpError, Byte] =
    val transported = body.mapError(error => HttpError.Transport(Diagnostics.describe(error)))
    overflow match
      case Overflow.Truncate => transported.take(limit.value)
      case Overflow.Reject   => transported.via(rejectOver(limit))

  /**
   * Enforces `limit` across incoming chunks using a primitive `Long` running total in a single channel
   * stage, avoiding the three-stage `.chunks.mapAccumZIO(...).flattenChunks` pipeline. Empty chunks are
   * skipped, `limit.value - total` preserves `Long.MaxValue` overflow safety, and upstream failures or
   * interruptions propagate untouched via `ZChannel.refailCause`.
   */
  private def rejectOver(limit: ByteLimit): ZPipeline[Any, HttpError, Byte, Byte] =
    def loop(total: Long): ZChannel[Any, Nothing, Chunk[Byte], Any, HttpError, Chunk[Byte], Unit] =
      ZChannel.readWithCause(
        in = chunk =>
          if chunk.isEmpty then loop(total)
          else if chunk.length.toLong > limit.value - total then
            ZChannel.fail(HttpError.TooLarge(limit, None))
          else ZChannel.write(chunk) *> loop(total + chunk.length.toLong),
        halt = cause => ZChannel.refailCause(cause),
        done = _ => ZChannel.unit,
      )
    ZPipeline.fromChannel(loop(0L))
