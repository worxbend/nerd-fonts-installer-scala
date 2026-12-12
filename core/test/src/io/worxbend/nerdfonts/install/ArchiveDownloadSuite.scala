package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.TestValues.digest
import io.worxbend.nerdfonts.TestValues.family
import io.worxbend.nerdfonts.Workspace
import io.worxbend.nerdfonts.fonts.ReleaseSelector
import io.worxbend.nerdfonts.http.ByteLimit
import io.worxbend.nerdfonts.http.HttpClient
import io.worxbend.nerdfonts.http.HttpError
import io.worxbend.nerdfonts.http.HttpRequest
import io.worxbend.nerdfonts.http.HttpResponse
import io.worxbend.nerdfonts.http.InMemoryHttpClient
import io.worxbend.nerdfonts.http.Overflow
import io.worxbend.nerdfonts.http.ResponseDelivery
import io.worxbend.nerdfonts.releases.ReleaseUrls
import io.worxbend.nerdfonts.releases.Sha256Digest

import java.io.IOException

import zio.Chunk
import zio.IO
import zio.Scope
import zio.ZIO
import zio.stream.ZChannel
import zio.stream.ZStream
import zio.test.SmartAssertionOps
import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.TestLensAnyOps
import zio.test.TestLensEitherOps
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object ArchiveDownloadSuite extends ZIOSpecDefault:
  private val url         = ReleaseUrls.github.download(ReleaseSelector.Latest, family("Hack"))
  private val emptySha256 = digest("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")

  private def chunksClient(chunks: Chunk[Byte]*): HttpClient = new HttpClient:
    def get(
        request: HttpRequest,
        limit: ByteLimit,
        overflow: Overflow,
    ): ZIO[Scope, HttpError, HttpResponse] =
      ResponseDelivery.deliver(200, None, limit, overflow, ZStream.fromChannel(ZChannel.writeAll(chunks*)))

  // Delivers chunks directly so empty chunks reach `copyHashing` without `ResponseDelivery` stripping them.
  private def rawChunksClient(chunks: Chunk[Byte]*): HttpClient = new HttpClient:
    def get(
        request: HttpRequest,
        limit: ByteLimit,
        overflow: Overflow,
    ): ZIO[Scope, HttpError, HttpResponse] =
      ZIO.succeed(HttpResponse(ZStream.fromChannel(ZChannel.writeAll(chunks*))))

  private def fetchAndRead(
      http: HttpClient,
      limit: ByteLimit,
  ): IO[IOException, (Either[FamilyInstallError, Sha256Digest], Vector[Byte])] = ZIO.scoped:
    for
      dir     <- Workspace.scoped("archive-download")
      zip      = dir / "nerd-font-x.zip"
      _       <- ZIO.attemptBlockingIO(os.write(zip, Array.emptyByteArray))
      result  <-
        ZIO
          .scoped(ArchiveDownload.open(url, zip).flatMap(ArchiveDownload.fetchHashed(http, url, limit, _)))
          .either
      written <- ZIO.attemptBlockingIO(os.read.bytes(zip).toVector)
    yield (result, written)

  override def spec: Spec[TestEnvironment, Any] = suite("ArchiveDownload")(
    test("a symlink planted on the temp zip path is refused as a copy failure and its target is untouched"):
      Workspace.use("archive-download") { dir =>
        val outside = dir / "outside.txt"
        val zip     = dir / "nerd-font-x.zip"
        ZIO.attemptBlockingIO {
          os.write(outside, "keep me")
          os.symlink(zip, outside)
        } *> ZIO.scoped(ArchiveDownload.open(url, zip)).either.map { result =>
          assertTrue(
            result.is(_.left.subtype[FamilyInstallError.Copy]).url == url,
            result.is(_.left.subtype[FamilyInstallError.Copy]).zip == zip,
            os.read(outside) == "keep me",
            os.isLink(zip),
          )
        }
      }
    ,
    test("a body spanning several chunks is hashed and written whole, in order"):
      // The in-memory client streams in 4096-byte chunks, so this body crosses three chunk boundaries and
      // exercises the per-chunk digest update and write.
      val bytes = Array.tabulate(3 * 4096 + 17)(_.toByte)
      val http  = InMemoryHttpClient(Map(url.url -> InMemoryHttpClient.Response.ok(bytes)))
      fetchAndRead(http, ByteLimit.bytes(bytes.length.toLong + 1)).map: (result, written) =>
        assertTrue(result == Right(FontZips.digest(bytes)), written == bytes.toVector)
    ,
    test(
      "a sliced ByteArray chunk with non-zero offset and trailing padding hashes and writes only the slice",
    ):
      val backing  = Array.tabulate(32)(i => (i * 11 + 3).toByte)
      val offset   = 5
      val length   = 17
      val expected = backing.slice(offset, offset + length)
      val sliced   = Chunk.ByteArray(backing, offset, length)
      fetchAndRead(chunksClient(sliced), ByteLimit.bytes(expected.length.toLong)).map: (result, written) =>
        assertTrue(
          sliced.offset > 0,
          backing.length > sliced.offset + sliced.length,
          result == Right(FontZips.digest(expected)),
          written == expected.toVector,
        )
    ,
    test("a non-ByteArray chunk such as concatenated chunks is hashed and written whole"):
      val left     = Array.tabulate(29)(i => (i * 7 + 1).toByte)
      val right    = Array.tabulate(43)(i => (i * 13 + 5).toByte)
      val expected = left ++ right
      val chunk    = Chunk.fromArray(left) ++ Chunk.fromArray(right)
      val nonArray = chunk match
        case _: Chunk.ByteArray => false
        case _                  => true
      fetchAndRead(chunksClient(chunk), ByteLimit.bytes(expected.length.toLong + 1L)).map:
        (result, written) =>
          assertTrue(
            nonArray,
            result == Right(FontZips.digest(expected)),
            written == expected.toVector,
          )
    ,
    test("a local IOException from the archive channel during copy maps to Copy"):
      Workspace.use("archive-download") { dir =>
        val zip  = dir / "nerd-font-x.zip"
        val http = InMemoryHttpClient(Map(url.url -> InMemoryHttpClient.Response.ok("font bytes")))
        ZIO.attemptBlockingIO(os.write(zip, Array.emptyByteArray)) *>
          ZIO
            .scoped(
              ArchiveDownload.open(url, zip).flatMap { archive =>
                ZIO.attemptBlockingIO(archive.channel.close()).orDie *>
                  ArchiveDownload.fetchHashed(http, url, ByteLimit.bytes(64), archive)
              },
            )
            .either
            .map { result =>
              assertTrue(result == Left(FamilyInstallError.Copy(url, zip, "ClosedChannelException")))
            }
      }
    ,
    test("a mid-stream TooLarge error from the response body maps to Download"):
      val limit  = ByteLimit.bytes(8)
      val first  = Chunk.fromArray(Array.fill[Byte](4)('a'.toByte))
      val second = Chunk.fromArray(Array.fill[Byte](5)('b'.toByte))
      fetchAndRead(chunksClient(first, second), limit).map: (result, written) =>
        assertTrue(
          result == Left(FamilyInstallError.Download(url, HttpError.TooLarge(limit, None))),
          written == first.toVector,
        )
    ,
    test("a 0-byte body hashes to the empty SHA-256 digest and writes zero bytes"):
      val http = InMemoryHttpClient(Map(url.url -> InMemoryHttpClient.Response.ok(Array.emptyByteArray)))
      fetchAndRead(http, ByteLimit.bytes(64)).map: (result, written) =>
        assertTrue(result == Right(emptySha256), written.isEmpty)
    ,
    test("a stream of only empty chunks hashes to the empty SHA-256 digest and writes zero bytes"):
      fetchAndRead(rawChunksClient(Chunk.empty, Chunk.empty), ByteLimit.bytes(64)).map: (result, written) =>
        assertTrue(result == Right(emptySha256), written.isEmpty)
    ,
    test("interspersed empty chunks are skipped while non-empty chunks are hashed and written in order"):
      val left     = Array.tabulate(13)(i => (i * 5 + 1).toByte)
      val right    = Array.tabulate(19)(i => (i * 9 + 2).toByte)
      val expected = left ++ right
      val http     = rawChunksClient(
        Chunk.empty,
        Chunk.fromArray(left),
        Chunk.empty,
        Chunk.fromArray(right),
        Chunk.empty,
      )
      fetchAndRead(http, ByteLimit.bytes(expected.length.toLong + 1L)).map: (result, written) =>
        assertTrue(result == Right(FontZips.digest(expected)), written == expected.toVector),
  )
