package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.Catching.catching
import io.worxbend.nerdfonts.Diagnostics
import io.worxbend.nerdfonts.PosixPath
import io.worxbend.nerdfonts.TerminalSafe
import io.worxbend.nerdfonts.http.BoundedInputStream
import io.worxbend.nerdfonts.http.ByteLimit
import io.worxbend.nerdfonts.http.Overflow

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

import scala.annotation.tailrec

import zio.IO
import zio.ZIO

/**
 * Extracts the font files of a downloaded archive into a staging directory.
 *
 * Only `.ttf`, `.otf` and `.ttc` entries are written, flattened to their base name: the archive is untrusted
 * upstream data, so an entry's path never decides where a byte lands, and directories, licences and readmes
 * never reach the font directory. Three caps bound a decompression or inode bomb: an entry's declared size is
 * refused before a byte is inflated, the stream is then capped at the tighter of `fontFile` and the remaining
 * `archive` budget so a lying header is caught without extra disk writes, and total zip entries are capped at
 * 65,535. Every written file is fsynced and closed explicitly, because a silently dropped flush error (ENOSPC,
 * EIO, quota) would promote a truncated font as a successful install.
 */
object ArchiveExtractor:
  private val fontExtensions = Set("ttf", "otf", "ttc")

  // `ZipInputStream` refills through a 512-byte buffer; reading the source in larger blocks avoids a
  // syscall per refill. The bytes inflated are the same.
  private val readBufferSize: Int = 64 * 1024

  // Bounds the total number of zip entries (classic ZIP-32 ceiling) so a tiny archive of 0-byte entries
  // cannot exhaust filesystem inodes or fsync I/O.
  private val maxEntries: Int = 65_535

  /**
   * Extracts on the blocking pool, one entry per synchronous step inside a single `ZIO.blocking` region. An
   * interrupt (SIGINT, a failing sibling, the family deadline) is honoured between entries; a single entry's
   * inflate, write and fsync run to completion, because `ZIO.attempt` inside `ZIO.blocking` never interrupts
   * its thread. The per-entry writer turns its own I/O failures into typed errors; any other exception that
   * escapes, such as a failure to close the archive, is a defect.
   *
   * Entries are flattened to their base name, so a later entry with the same base name overwrites an earlier
   * one (last wins). A symlink at a target path is refused rather than followed.
   *
   * @param zip
   *   the archive to read; opened without following a symlink
   * @param into
   *   an existing, caller-owned directory; a missing one fails the first font write as
   *   `ArchiveError.Entry(_, ArchiveEntryError.Create(...))`
   * @param limits
   *   the per-entry and whole-archive byte caps
   * @return
   *   the number of font entries written, always at least 1; `ArchiveError.NoFontFiles` when no entry matches
   */
  def extract(zip: os.Path, into: os.Path, limits: SizeLimits): IO[ArchiveError, ExtractedCount] =
    extractFrom(ZIO.attemptBlockingIO(open(zip)).orDie.absolve, zip, into, limits)

  /**
   * Rewinds the archive's channel and inflates it from the start; its path is only named in errors. Closing
   * the zip stream closes the channel, so its owner must tolerate an already-closed channel.
   */
  private[install] def extract(
      archive: TempArchive,
      into: os.Path,
      limits: SizeLimits,
  ): IO[ArchiveError, ExtractedCount] =
    val rewound = ZIO
      .attemptBlockingIO(archive.channel.position(0L))
      .mapError(error => ArchiveError.Open(archive.path, Diagnostics.describe(error)))
    extractFrom(
      rewound *> ZIO.succeed(zipStream(Channels.newInputStream(archive.channel))),
      archive.path,
      into,
      limits,
    )

  private def extractFrom(
      acquire: IO[ArchiveError, ZipInputStream],
      zip: os.Path,
      into: os.Path,
      limits: SizeLimits,
  ): IO[ArchiveError, ExtractedCount] = ZIO.acquireReleaseWith(acquire)(entries =>
    ZIO.attemptBlockingIO(entries.close()).orDie,
  )(entries => ZIO.blocking(Session(zip, limits, entries, FontOutput(into)).extractEntries(Progress.start)))

  /** Runs `block`, turning an `IOException` into the typed error `wrap` builds from its description. */
  private def describingIO[E, A](wrap: String => E)(block: => A): Either[E, A] =
    catching[IOException](block).left.map(error => wrap(Diagnostics.describe(error)))

  private def zipStream(source: InputStream): ZipInputStream =
    ZipInputStream(BufferedInputStream(source, readBufferSize))

  // Refuses a symlink at this path. It does not pin an inode from an earlier open; a verified download
  // is inflated from the channel that was hashed, not from this path open.
  private def open(zip: os.Path): Either[ArchiveError, ZipInputStream] = describingIO(
    ArchiveError.Open(zip, _),
  )(zipStream(Files.newInputStream(zip.toNIO, LinkOption.NOFOLLOW_LINKS)))

  /** The extension is whatever follows the last dot of the POSIX base name (see `PosixPath`). */
  private def isFontFile(base: String): Boolean = PosixPath.extension(base).exists(fontExtensions.contains)

  /** The byte cap for one entry: the tighter of `limits.fontFile` and the remaining archive budget. */
  private enum EntryCap(val limit: ByteLimit):
    case Archive(cap: ByteLimit)  extends EntryCap(cap)
    case FontFile(cap: ByteLimit) extends EntryCap(cap)

  /** One extraction pass: entry iteration and byte/entry-cap accounting over `entries`. */
  final private case class Session(
      zip: os.Path,
      limits: SizeLimits,
      entries: ZipInputStream,
      output: FontOutput,
  ):
    private val buffer: Array[Byte]    = new Array[Byte](readBufferSize)
    private val byteBuffer: ByteBuffer = ByteBuffer.wrap(buffer)

    def extractEntries(progress: Progress): IO[ArchiveError, ExtractedCount] =
      blockingStep(nextEntry()).flatMap:
        case None        => ZIO.fromEither(finished(progress))
        case Some(entry) => blockingStep(extractEntry(entry, progress)).flatMap(extractEntries)

    /** One synchronous step inside the outer `ZIO.blocking` region; an escaping exception is a defect. */
    private def blockingStep[A](step: => Either[ArchiveError, A]): IO[ArchiveError, A] =
      ZIO.attempt(step).orDie.absolve

    // A header that cannot be read — including a non-UTF-8 entry name, which `ZipInputStream.getNextEntry`
    // reports as `IllegalArgumentException` — is reported as an unopenable archive rather than a defect.
    private def nextEntry(): Either[ArchiveError, Option[ZipEntry]] =
      try Right(Option(entries.getNextEntry))
      catch
        case error: (IOException | IllegalArgumentException) =>
          Left(ArchiveError.Open(zip, Diagnostics.describe(error)))

    private def finished(progress: Progress): Either[ArchiveError, ExtractedCount] =
      if progress.extracted == 0 then Left(ArchiveError.NoFontFiles(zip))
      else Right(ExtractedCount(progress.extracted))

    private def extractEntry(entry: ZipEntry, progress: Progress): Either[ArchiveError, Progress] =
      if progress.entriesSeen >= maxEntries then
        Left(ArchiveError.Open(zip, s"archive exceeds $maxEntries entry limit"))
      else if entry.isDirectory then skipCapped(entry, progress)
      else
        val base = PosixPath.baseName(entry.getName)
        if !isFontFile(base) then skipCapped(entry, progress)
        else capped(entry, progress)(writeFont(entry.getName, base, _))(_.addFont(_))

    // The next `getNextEntry` inflates any unread tail via `closeEntry`, so a skipped member is drained
    // under the same caps as a font.
    private def skipCapped(entry: ZipEntry, progress: Progress): Either[ArchiveError, Progress] =
      capped(entry, progress)(drainCapped(entry.getName, _))(_.addBytes(_))

    /**
     * Refuses a declared size over the caps, runs `move` under the tighter of the per-entry and
     * remaining-archive caps, and records its byte count.
     */
    private def capped(entry: ZipEntry, progress: Progress)(
        move: EntryCap => Either[ArchiveError, Long],
    )(record: (Progress, Long) => Progress): Either[ArchiveError, Progress] =
      for
        _     <- refuseDeclared(entry, progress)
        moved <- move(entryCap(progress))
      yield record(progress, moved)

    private def refuseDeclared(entry: ZipEntry, progress: Progress): Either[ArchiveError, Unit] =
      declaredSize(entry) match
        case Some(size) if limits.fontFile.exceededBy(size)          =>
          Left(ArchiveError.EntryTooLarge(zip, entry.getName, size, limits.fontFile))
        case Some(size) if size > progress.remaining(limits.archive) =>
          Left(ArchiveError.ArchiveTooLarge(zip, limits.archive))
        case _                                                       => Right(())

    // A streaming reader only knows the size when the local header carries it; `-1` means "in the trailing
    // data descriptor", in which case the stream cap enforces both the per-entry and archive bounds.
    private def declaredSize(entry: ZipEntry): Option[Long] =
      val size = entry.getSize
      Option.when(size >= 0)(size)

    private def entryCap(progress: Progress): EntryCap =
      val remaining = progress.remaining(limits.archive)
      if remaining < limits.fontFile.value then EntryCap.Archive(ByteLimit.bytes(remaining))
      else EntryCap.FontFile(limits.fontFile)

    // A read failure on a member that is not being written (a header, or a skipped member's data) is reported
    // as one `ArchiveError.Open`; only a failure while writing a font file is an entry-level `Copy` error.
    private def drainCapped(name: String, cap: EntryCap): Either[ArchiveError, Long] =
      transferCapped(name, cap)(error => ArchiveError.Open(zip, Diagnostics.describe(error)))(_ => ())

    private def writeFont(name: String, base: String, cap: EntryCap): Either[ArchiveError, Long] =
      output.write(name, base)((writeChunk, onIO) =>
        transferCapped(name, cap)(onIO)(read => writeChunk(byteBuffer.clear().limit(read))),
      )

    // Reads the current entry capped at `cap.limit + 1`, failing immediately on overflow without passing the
    // excess chunk to `consume` or buffering past the remaining archive budget.
    private def transferCapped(name: String, cap: EntryCap)(
        onIO: IOException => ArchiveError,
    )(consume: Int => Unit): Either[ArchiveError, Long] =
      val bounded = BoundedInputStream(entries, cap.limit, Overflow.Reject)

      @tailrec
      def loop(moved: Long): Either[ArchiveError, Long] =
        val read = bounded.read(buffer, 0, buffer.length)
        if read < 0 then Right(moved)
        else if bounded.exceeded then Left(exceededError(name, cap))
        else if read == 0 then loop(moved)
        else
          consume(read)
          loop(moved + read.toLong)

      catching[IOException](loop(0L)).fold(error => Left(onIO(error)), identity)

    private def exceededError(name: String, cap: EntryCap): ArchiveError = cap match
      case EntryCap.Archive(_)  => ArchiveError.ArchiveTooLarge(zip, limits.archive)
      case EntryCap.FontFile(_) => ArchiveError.Entry(name, ArchiveEntryError.Oversize(name, limits.fontFile))

  /**
   * Owns the per-entry font target lifecycle under `into`: path construction, symlink-safe creation,
   * full-drain writes, fsync, explicit close, and wrapping entry-level failures in `ArchiveError.Entry`.
   */
  final private case class FontOutput(into: os.Path):
    def write(name: String, base: String)(
        transfer: (ByteBuffer => Unit, IOException => ArchiveError) => Either[ArchiveError, Long],
    ): Either[ArchiveError, Long] =
      val wrap = wrapEntry(name)
      for
        target  <- targetOf(name, base).left.map(wrap)
        channel <- openOutput(target).left.map(wrap)
        written <- writeAndFinalize(channel, target, name)(transfer)
      yield written

    // The normal path closes `channel` once via `close`; `closeOnFailure` acts as the safety net only when
    // transfer or fsync returns `Left` or throws.
    private def writeAndFinalize(
        channel: FileChannel,
        target: os.Path,
        name: String,
    )(
        transfer: (ByteBuffer => Unit, IOException => ArchiveError) => Either[ArchiveError, Long],
    ): Either[ArchiveError, Long] =
      val wrap       = wrapEntry(name)
      val writeChunk = (chunk: ByteBuffer) => ChannelIO.writeFully(channel, chunk, "font file channel")
      val onCopyIO   =
        (error: IOException) => wrap(ArchiveEntryError.Copy(name, target, Diagnostics.describe(error)))
      closeOnFailure(channel)(
        for
          written <- transfer(writeChunk, onCopyIO)
          _       <- sync(channel, target).left.map(wrap)
        yield written,
      ).flatMap(written => close(channel, target).left.map(wrap).map(_ => written))

    private def closeOnFailure[A](channel: FileChannel)(
        step: => Either[ArchiveError, A],
    ): Either[ArchiveError, A] =
      try
        step match
          case left @ Left(_) =>
            closeQuietly(channel)
            left
          case right          => right
      catch
        case error: Throwable =>
          closeQuietly(channel)
          throw error

    private def wrapEntry(name: String)(cause: ArchiveEntryError): ArchiveError =
      ArchiveError.Entry(name, cause)

    private def targetOf(name: String, base: String): Either[ArchiveEntryError, os.Path] = PosixPath
      .building(into / base)
      .left
      .map(error => ArchiveEntryError.InvalidName(name, Diagnostics.describe(error)))

    // `NOFOLLOW_LINKS` refuses a symlink planted at `<into>/<base>` (ELOOP), so a font byte never lands
    // outside `into`; a regular file left there by a duplicate entry is still truncated and overwritten.
    private def openOutput(target: os.Path): Either[ArchiveEntryError, FileChannel] = describingIO(
      ArchiveEntryError.Create(target, _),
    )(
      FileChannel.open(
        target.toNIO,
        StandardOpenOption.WRITE,
        StandardOpenOption.CREATE,
        StandardOpenOption.TRUNCATE_EXISTING,
        LinkOption.NOFOLLOW_LINKS,
      ),
    )

    private def sync(channel: FileChannel, target: os.Path): Either[ArchiveEntryError, Unit] =
      describingIO(ArchiveEntryError.Flush(target, _))(channel.force(true))

    private def close(channel: FileChannel, target: os.Path): Either[ArchiveEntryError, Unit] =
      describingIO(ArchiveEntryError.Finalize(target, _))(channel.close())

    private def closeQuietly(channel: FileChannel): Unit =
      val _ = catching[IOException](channel.close())

  /** The immutable running state threaded through the entry loop. */
  final private case class Progress(extracted: Int, totalBytes: Long, entriesSeen: Int):
    def remaining(archive: ByteLimit): Long = archive.value - totalBytes

    def addFont(written: Long): Progress = Progress(extracted + 1, totalBytes + written, entriesSeen + 1)

    def addBytes(bytes: Long): Progress = Progress(extracted, totalBytes + bytes, entriesSeen + 1)

  private object Progress:
    val start: Progress = Progress(0, 0L, 0)

/**
 * How many font entries an extraction wrote; distinct from a bare `Int` so it cannot be confused with a size.
 * Entries are flattened to their base name, so a later entry with the same base name overwrites an earlier
 * one and both are counted: the count can exceed the number of files left on disk.
 */
opaque type ExtractedCount = Int

object ExtractedCount:
  private[install] def apply(value: Int): ExtractedCount = value

  extension (count: ExtractedCount)
    /** The number of font entries written, same-base-name overwrites included. */
    def value: Int = count

/**
 * Why an archive could not be extracted. Every case except `Entry` carries the archive path even though the
 * caller's `extract <zip> to <staging>: ` prefix already repeats it; that doubling is intentional and is part
 * of the message this program emits. The `font file <entry>` wording of `EntryTooLarge` also covers a
 * non-font member, which is drained under the same caps.
 */
enum ArchiveError:
  case Open(zip: os.Path, cause: String)
  case NoFontFiles(zip: os.Path)
  case EntryTooLarge(zip: os.Path, entry: String, declared: Long, limit: ByteLimit)
  case ArchiveTooLarge(zip: os.Path, limit: ByteLimit)
  case Entry(entry: String, cause: ArchiveEntryError)

  /**
   * The message after the caller's `extract <zip> to <staging>: ` prefix, sanitised with `TerminalSafe` here
   * and on `Cli`'s final line: a raw entry name from the untrusted zip, or an I/O cause echoing it, may be
   * printed directly by a library caller (ARCHITECTURE invariant 18, defence in depth).
   */
  def render: String = TerminalSafe.sanitize(message)

  private def message: String = this match
    case Open(zip, cause)                           => s"open font zip $zip: $cause"
    case NoFontFiles(zip)                           => s"extract $zip: no font files found"
    case EntryTooLarge(zip, entry, declared, limit) =>
      s"extract $zip: font file $entry declares $declared bytes, exceeds ${limit.render} byte limit"
    case ArchiveTooLarge(zip, limit)                =>
      s"extract $zip: total uncompressed size exceeds ${limit.render} byte limit"
    case Entry(entry, cause)                        => s"extract $entry: ${cause.render}"

/**
 * Why one font entry could not be written, in the order the steps happen. `Oversize` also reports a non-font
 * member that ran past the per-entry cap while being drained, keeping the `font file <entry>` wording.
 */
enum ArchiveEntryError:
  case InvalidName(entry: String, cause: String)
  case Create(target: os.Path, cause: String)
  case Copy(entry: String, target: os.Path, cause: String)
  case Oversize(entry: String, limit: ByteLimit)
  case Flush(target: os.Path, cause: String)
  case Finalize(target: os.Path, cause: String)

  /**
   * The message after `ArchiveError.Entry`'s `extract <entry>: ` prefix, sanitised with `TerminalSafe` here
   * and on `Cli`'s final line: the target ends in the raw entry base name, which `cause` repeats, and a
   * library caller may print it directly (ARCHITECTURE invariant 18, defence in depth).
   */
  def render: String = TerminalSafe.sanitize(message)

  private def message: String = this match
    case InvalidName(entry, cause)  => s"invalid font file name $entry: $cause"
    case Create(target, cause)      => s"create font file $target: $cause"
    case Copy(entry, target, cause) => s"copy font file $entry to $target: $cause"
    case Oversize(entry, limit)     => s"font file $entry exceeds ${limit.render} byte limit"
    case Flush(target, cause)       => s"flush font file $target: $cause"
    case Finalize(target, cause)    => s"finalize font file $target: $cause"
