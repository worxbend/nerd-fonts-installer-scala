package io.worxbend.nerdfonts.http

import io.worxbend.nerdfonts.http.InMemoryHttpClient.Response

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

import zio.Chunk
import zio.IO
import zio.Ref
import zio.Scope
import zio.ZIO
import zio.stream.ZChannel
import zio.stream.ZStream
import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/**
 * The `HttpClient` contract, exercised through the in-memory fake. The fake delegates to the same
 * `ResponseDelivery` as the production adapter, so these assertions hold there as well. Anything true only
 * of `InMemoryHttpClient` itself (its route map, its request log, how it opens a streamed body) belongs in
 * [[InMemoryHttpClientSuite]] instead, so this suite's claim stays accurate.
 */
object HttpClientContractSuite extends ZIOSpecDefault:
  private val url             = Url("https://example.test/asset.zip")
  private val limit           = ByteLimit.bytes(8)
  private val multiChunkLimit = ByteLimit.bytes(5000)

  private def patternBytes(size: Int): Array[Byte] = Array.tabulate(size)(i => (i * 31 + 7).toByte)

  private def chunksOf4096(bytes: Array[Byte]): Seq[Chunk[Byte]] = Chunk.fromArray(bytes).grouped(4096).toSeq

  private def client(response: Response): InMemoryHttpClient = InMemoryHttpClient(Map(url -> response))

  private def collect(response: Response, overflow: Overflow = Overflow.Reject): IO[HttpError, Int] =
    client(response).getBytes(HttpRequest(url), limit, overflow).map(_.length)

  private def closable(closed: AtomicBoolean, bytes: Array[Byte]): InMemoryHttpClient.Body =
    InMemoryHttpClient.Body.Streamed: () =>
      new ByteArrayInputStream(bytes):
        override def close(): Unit = closed.set(true)

  /** A body that records in `opened` whether anything ever opened it, to prove a refusal never reads it. */
  private def tracked(opened: AtomicBoolean, bytes: Array[Byte]): InMemoryHttpClient.Body =
    InMemoryHttpClient.Body.Streamed: () =>
      opened.set(true)
      ByteArrayInputStream(bytes)

  /** Serves `body` at `url` and records in `released` when the response's `Scope` closes. */
  private def releasing(released: AtomicBoolean): HttpClient = new HttpClient:
    private val served = client(Response.ok("body"))

    def get(request: HttpRequest, limit: ByteLimit, overflow: Overflow): ZIO[Scope, HttpError, HttpResponse] =
      ZIO.addFinalizer(ZIO.succeed(released.set(true))) *> served.get(request, limit, overflow)

  // Sends explicit chunk boundaries directly through `ResponseDelivery` so empty chunks reach `rejectOver`
  // untouched without `ZStream.fromInputStream` re-chunking or buffering them.
  private def deliverChunks(
      chunks: Chunk[Byte]*,
  ): IO[Nothing, (Either[HttpError, Unit], Vector[Chunk[Byte]])] =
    deliverWith(limit, Overflow.Reject, chunks*)

  private def deliverWith(
      cap: ByteLimit,
      overflow: Overflow,
      chunks: Chunk[Byte]*,
  ): IO[Nothing, (Either[HttpError, Unit], Vector[Chunk[Byte]])] =
    val rawBody: ZStream[Any, Throwable, Byte] = ZStream.fromChannel(ZChannel.writeAll(chunks*))
    for
      emitted  <- Ref.make(Vector.empty[Chunk[Byte]])
      outcome  <- ResponseDelivery
                    .deliver(200, None, cap, overflow, rawBody)
                    .flatMap(_.body.runForeachChunk(chunk => emitted.update(_ :+ chunk)))
                    .either
      recorded <- emitted.get
    yield (outcome, recorded)

  override def spec: Spec[TestEnvironment, Any] = suite("HttpClient contract")(
    test("a non-2xx status is rejected before the body is ever read"):
      val opened = AtomicBoolean(false)
      collect(
        Response.Served(404, Map.empty, tracked(opened, "missing".getBytes(StandardCharsets.UTF_8))),
      ).either.map(result => assertTrue(result == Left(HttpError.Status(404)), !opened.get()))
    ,
    test("a 3xx status is rejected like any other non-success"):
      collect(Response.status(302)).either.map(result => assertTrue(result == Left(HttpError.Status(302))))
    ,
    test("a Content-Length above the limit is rejected before the body is ever read"):
      val opened   = AtomicBoolean(false)
      val response = Response.Served(200, Map("Content-Length" -> "9"), tracked(opened, Array.ofDim[Byte](2)))
      collect(response).either.map(result =>
        assertTrue(result == Left(HttpError.TooLarge(limit, Some(9L))), !opened.get()),
      )
    ,
    test("a Content-Length equal to the limit is delivered whole"):
      collect(Response.okDeclaring(contentLength = 8, bytes = Array.ofDim[Byte](8))).map(length =>
        assertTrue(length == 8),
      )
    ,
    test("status 299, the last 2xx code, is delivered"):
      collect(Response.status(299, "edge")).map(length => assertTrue(length == 4))
    ,
    test("statuses 199 and 300, just outside 2xx, are refused with their own code"):
      for
        below <- collect(Response.status(199, "info")).either
        above <- collect(Response.status(300, "choices")).either
      yield assertTrue(below == Left(HttpError.Status(199)), above == Left(HttpError.Status(300)))
    ,
    test("a body of limit + 1 bytes without Content-Length is TooLarge even though it was fully read"):
      collect(Response.ok(Array.ofDim[Byte](9))).either.map(result =>
        assertTrue(result == Left(HttpError.TooLarge(limit, None))),
      )
    ,
    test("a body of exactly the limit is delivered whole"):
      collect(Response.ok(Array.ofDim[Byte](8))).map(length => assertTrue(length == 8))
    ,
    test(
      "multi-chunk streams with empty chunks deliver up to exact limit and reject limit + 1 without emitting the overflowing chunk",
    ):
      val first      = Chunk[Byte](1, 2, 3)
      val second     = Chunk[Byte](4, 5)
      val exactThird = Chunk[Byte](6, 7, 8)
      val overThird  = Chunk[Byte](6, 7, 8, 9)
      for
        (exactOutcome, exactEmitted) <-
          deliverChunks(Chunk.empty, first, Chunk.empty, second, Chunk.empty, exactThird, Chunk.empty)
        (overOutcome, overEmitted)   <-
          deliverChunks(Chunk.empty, first, Chunk.empty, second, Chunk.empty, overThird)
      yield assertTrue(
        exactOutcome == Right(()),
        exactEmitted == Vector(first, second, exactThird),
        overOutcome == Left(HttpError.TooLarge(limit, None)),
        overEmitted == Vector(first, second),
      )
    ,
    test("reject mode with Long.MaxValue limit delivers the body without overflowing"):
      client(Response.ok("0123456789"))
        .getString(HttpRequest(url), ByteLimit.bytes(Long.MaxValue), Overflow.Reject)
        .map(text => assertTrue(text == "0123456789"))
    ,
    test("truncate mode returns the first limit bytes of a longer body"):
      client(Response.ok("0123456789"))
        .getString(HttpRequest(url), limit, Overflow.Truncate)
        .map(text => assertTrue(text == "01234567"))
    ,
    test("reject mode delivers a 5000-byte multi-chunk body at a 5000-byte limit across 4096-byte chunks"):
      val bytes  = patternBytes(5000)
      val chunks = chunksOf4096(bytes)
      for
        fetched                   <-
          client(Response.ok(bytes)).getBytes(HttpRequest(url), multiChunkLimit, Overflow.Reject).either
        (delivered, emittedChunk) <- deliverWith(multiChunkLimit, Overflow.Reject, chunks*)
      yield assertTrue(
        fetched == Right(Chunk.fromArray(bytes)),
        delivered == Right(()),
        emittedChunk == chunks.toVector,
      )
    ,
    test(
      "reject mode refuses a 5001-byte multi-chunk body at a 5000-byte limit without emitting the overflowing chunk",
    ):
      val bytes  = patternBytes(5001)
      val chunks = chunksOf4096(bytes)
      for
        fetched                   <-
          client(Response.ok(bytes)).getBytes(HttpRequest(url), multiChunkLimit, Overflow.Reject).either
        (delivered, emittedChunk) <- deliverWith(multiChunkLimit, Overflow.Reject, chunks*)
      yield assertTrue(
        fetched == Left(HttpError.TooLarge(multiChunkLimit, None)),
        delivered == Left(HttpError.TooLarge(multiChunkLimit, None)),
        emittedChunk == Vector(Chunk.fromArray(bytes.take(4096))),
      )
    ,
    test(
      "reject mode refuses a 9000-byte multi-chunk body at a 5000-byte limit without emitting the second chunk",
    ):
      val bytes  = patternBytes(9000)
      val chunks = chunksOf4096(bytes)
      for
        fetched                   <-
          client(Response.ok(bytes)).getBytes(HttpRequest(url), multiChunkLimit, Overflow.Reject).either
        (delivered, emittedChunk) <- deliverWith(multiChunkLimit, Overflow.Reject, chunks*)
      yield assertTrue(
        fetched == Left(HttpError.TooLarge(multiChunkLimit, None)),
        delivered == Left(HttpError.TooLarge(multiChunkLimit, None)),
        emittedChunk == Vector(Chunk.fromArray(bytes.take(4096))),
      )
    ,
    test("truncate mode delivers a 5000-byte multi-chunk body at a 5000-byte limit intact"):
      val bytes  = patternBytes(5000)
      val chunks = chunksOf4096(bytes)
      for
        fetched                   <-
          client(Response.ok(bytes)).getBytes(HttpRequest(url), multiChunkLimit, Overflow.Truncate).either
        (delivered, emittedChunk) <- deliverWith(multiChunkLimit, Overflow.Truncate, chunks*)
      yield assertTrue(
        fetched == Right(Chunk.fromArray(bytes)),
        delivered == Right(()),
        emittedChunk == chunks.toVector,
      )
    ,
    test("truncate mode cuts a 5001-byte multi-chunk body across 4096-byte chunks to the first 5000 bytes"):
      val bytes  = patternBytes(5001)
      val chunks = chunksOf4096(bytes)
      for
        fetched                   <-
          client(Response.ok(bytes)).getBytes(HttpRequest(url), multiChunkLimit, Overflow.Truncate).either
        (delivered, emittedChunk) <- deliverWith(multiChunkLimit, Overflow.Truncate, chunks*)
      yield assertTrue(
        fetched == Right(Chunk.fromArray(bytes.take(5000))),
        delivered == Right(()),
        emittedChunk == chunksOf4096(bytes.take(5000)).toVector,
      )
    ,
    test("truncate mode cuts a 9000-byte multi-chunk body across 4096-byte chunks to the first 5000 bytes"):
      val bytes  = patternBytes(9000)
      val chunks = chunksOf4096(bytes)
      for
        fetched                   <-
          client(Response.ok(bytes)).getBytes(HttpRequest(url), multiChunkLimit, Overflow.Truncate).either
        (delivered, emittedChunk) <- deliverWith(multiChunkLimit, Overflow.Truncate, chunks*)
      yield assertTrue(
        fetched == Right(Chunk.fromArray(bytes.take(5000))),
        delivered == Right(()),
        emittedChunk == chunksOf4096(bytes.take(5000)).toVector,
      )
    ,
    test("the body is closed once it is fully consumed"):
      val closed = AtomicBoolean(false)
      client(Response.Served(200, Map.empty, closable(closed, "payload".getBytes(StandardCharsets.UTF_8))))
        .getBytes(HttpRequest(url), limit)
        .map(_ => assertTrue(closed.get()))
    ,
    test("the body is closed even when it fails the byte cap"):
      val closed = AtomicBoolean(false)
      client(Response.Served(200, Map.empty, closable(closed, Array.ofDim[Byte](20))))
        .getBytes(HttpRequest(url), limit)
        .either
        .map(result => assertTrue(result == Left(HttpError.TooLarge(limit, None)), closed.get()))
    ,
    test("the body is closed even when the caller's own processing fails after the response is delivered"):
      val closed = AtomicBoolean(false)
      ZIO
        .scoped(
          client(
            Response.Served(200, Map.empty, closable(closed, "payload".getBytes(StandardCharsets.UTF_8))),
          )
            .get(HttpRequest(url), limit)
            .flatMap(_.body.runForeachChunk(_ => ZIO.fail(HttpError.Transport("boom")))),
        )
        .either
        .map(result => assertTrue(result == Left(HttpError.Transport("boom")), closed.get()))
    ,
    test("a transport failure is reported as such"):
      collect(Response.transport("connection reset")).either.map(result =>
        assertTrue(result == Left(HttpError.Transport("connection reset"))),
      )
    ,
    test("getString decodes the body as UTF-8"):
      client(Response.ok("héllo"))
        .getString(HttpRequest(url), ByteLimit.bytes(64))
        .map(text => assertTrue(text == "héllo"))
    ,
    test("getString reports a mid-body IOException as Transport instead of letting it escape"):
      val failingAfterAFewBytes = InMemoryHttpClient.Body.failingAfter(3, "Connection reset")
      client(Response.Served(200, Map.empty, failingAfterAFewBytes))
        .getString(HttpRequest(url), limit)
        .either
        .map(result => assertTrue(result == Left(HttpError.Transport("Connection reset"))))
    ,
    test("readBytes leaves the response open until the caller's scope closes"):
      val released = AtomicBoolean(false)
      for
        inside <- ZIO.scoped(
                    releasing(released)
                      .readBytes(HttpRequest(url), limit)
                      .map(bytes => (String(bytes.toArray, StandardCharsets.UTF_8), released.get())),
                  )
        after  <- ZIO.succeed(released.get())
      yield assertTrue(inside == ("body", false), after)
    ,
    test("readString leaves the response open until the caller's scope closes"):
      val released = AtomicBoolean(false)
      for
        inside <- ZIO.scoped(releasing(released).readString(HttpRequest(url), limit).map((_, released.get())))
        after  <- ZIO.succeed(released.get())
      yield assertTrue(inside == ("body", false), after)
    ,
    test("getString releases the response before it returns"):
      val released = AtomicBoolean(false)
      (releasing(released).getString(HttpRequest(url), limit) *> ZIO.succeed(released.get())).map(closed =>
        assertTrue(closed),
      ),
  )
