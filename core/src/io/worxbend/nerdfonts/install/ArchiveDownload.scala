package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.Diagnostics
import io.worxbend.nerdfonts.http.ByteLimit
import io.worxbend.nerdfonts.http.HttpClient
import io.worxbend.nerdfonts.http.HttpError
import io.worxbend.nerdfonts.http.HttpRequest
import io.worxbend.nerdfonts.releases.DownloadUrl
import io.worxbend.nerdfonts.releases.Sha256Digest

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

import scala.annotation.tailrec

import zio.Chunk
import zio.IO
import zio.Scope
import zio.ZIO
import zio.stream.ZStream

/**
 * The temp zip of one family's download: its path, named in errors, and the channel held open on it from the
 * hashed write through extraction. Every read and write goes through `channel`, never a reopen of `path`.
 */
final private[install] case class TempArchive(path: os.Path, channel: FileChannel)

/**
 * The byte mechanics of one family's download: open the temp zip's channel, stream the response body into it and
 * hash it on the way.
 *
 * `FontInstaller` owns the order of the steps and the deadlines; this object owns only how the bytes move and
 * how a failure on the way maps onto `FamilyInstallError`.
 */
private[install] object ArchiveDownload:

  // Held open from the hashed write through extraction, then closed on the blocking pool. Inflation reads
  // this descriptor, so a regular file swapped onto the path is not unpacked. `NOFOLLOW_LINKS` refuses a
  // symlink planted before this open. A close failure is a defect, same as the other finalizers.
  def open(url: DownloadUrl, zip: os.Path): ZIO[Scope, FamilyInstallError, TempArchive] = ZIO
    .acquireRelease(
      ZIO.attemptBlockingIO(
        FileChannel.open(
          zip.toNIO,
          StandardOpenOption.READ,
          StandardOpenOption.WRITE,
          StandardOpenOption.TRUNCATE_EXISTING,
          LinkOption.NOFOLLOW_LINKS,
        ),
      ),
    )(channel => ZIO.attemptBlockingIO(channel.close()).orDie)
    .mapBoth(error => FamilyInstallError.Copy(url, zip, Diagnostics.describe(error)), TempArchive(zip, _))

  // Both size checks are the port's; only `HttpError.TooLarge` surfacing while the body is drained is still a
  // download failure, matching the `get` call's own oversize-`Content-Length` rejection. Any other failure
  // seen while writing the response — a transport reset mid-stream, or a local `IOException` — is a copy
  // failure, because headers were already accepted by the time it happened. The response `Scope` is the
  // caller's, so a caller that puts a deadline on the download can open it outside the deadline race
  // (`Deadline.awaited`).
  def fetchHashed(
      http: HttpClient,
      url: DownloadUrl,
      limit: ByteLimit,
      archive: TempArchive,
  ): ZIO[Scope, FamilyInstallError, Sha256Digest] = http
    .get(HttpRequest(url.url), limit)
    .mapError(FamilyInstallError.Download(url, _))
    .flatMap(response =>
      copyHashing(response.body, archive.channel).mapError:
        case error: HttpError.TooLarge                       => FamilyInstallError.Download(url, error)
        case error: (HttpError.Transport | HttpError.Status) =>
          FamilyInstallError.Copy(url, archive.path, error.render)
        case error: IOException                              => FamilyInstallError.Copy(url, archive.path, Diagnostics.describe(error)),
    )

  // Hashed while copied so the network body is read once and never held in memory. Running the loop under
  // one `ZIO.blocking` keeps chunk handling on the blocking pool while preserving per-chunk interruption.
  private def copyHashing(
      body: ZStream[Any, HttpError, Byte],
      channel: FileChannel,
  ): IO[HttpError | IOException, Sha256Digest] = ZIO
    .succeed(MessageDigest.getInstance("SHA-256"))
    .flatMap(digest =>
      ZIO.blocking(
        body.runForeachChunk[Any, HttpError | IOException](chunk =>
          if chunk.isEmpty then ZIO.unit
          else ZIO.attempt(hashAndWrite(chunk, digest, channel)).refineToOrDie[IOException],
        ),
      ) *> ZIO.succeed(Sha256Digest.fromBytes(digest.digest())),
    )

  private def hashAndWrite(chunk: Chunk[Byte], digest: MessageDigest, channel: FileChannel): Unit =
    chunk match
      case bytes: Chunk.ByteArray =>
        digest.update(bytes.array, bytes.offset, bytes.length)
        writeFully(channel, ByteBuffer.wrap(bytes.array, bytes.offset, bytes.length))
      case other                  =>
        val bytes = other.toArray
        digest.update(bytes)
        writeFully(channel, ByteBuffer.wrap(bytes))

  /** Writes every remaining byte of `buffer`, throwing if the channel makes no progress. */
  @tailrec
  private[install] def writeFully(channel: FileChannel, buffer: ByteBuffer): Unit =
    if buffer.hasRemaining then
      val wrote = channel.write(buffer)
      if wrote <= 0 then throw IOException("zip channel write made no progress")
      writeFully(channel, buffer)
