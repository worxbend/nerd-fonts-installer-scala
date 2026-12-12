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
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

import zio.IO
import zio.ZIO

/**
 * Extracts the font files of a downloaded archive into a staging directory.
 *
 * Only `.ttf`, `.otf` and `.ttc` entries are written, flattened to their base name: the archive is untrusted
 * upstream data, so an entry's path never decides where a byte lands, and directories, licences and readmes
 * never reach the font directory. Two caps bound a decompression bomb: an entry's declared size is refused
 * before a byte is inflated, the stream is then capped at `fontFile + 1` so a lying header is caught as well,
 * and a running total enforces `archive`. Every written file is fsynced and closed explicitly, because a
 * silently dropped flush error (ENOSPC, EIO, quota) would promote a truncated font as a successful install.
 */
object ArchiveExtractor:
  private val fontExtensions = Set("ttf", "otf", "ttc")

  // `ZipInputStream` refills through a 512-byte buffer; reading the source in larger blocks avoids a
  // syscall per refill. The bytes inflated are the same.
  private val readBufferSize: Int = 64 * 1024

  /**
   * Extracts on the blocking pool, one entry per blocking step. An interrupt (SIGINT, a failing sibling, the
   * family deadline) is honoured between entries; a single entry's inflate, write and fsync run to completion,
   * because `attemptBlockingIO` never interrupts its thread. The per-entry writer turns its own I/O failures
   * into typed errors; any other exception that escapes, such as a failure to close the archive, is a defect.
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
    extractFrom(blockingStep(open(zip)), zip, into, limits)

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
    extractFrom(rewound.as(zipStream(Channels.newInputStream(archive.channel))), archive.path, into, limits)

  private def extractFrom(
      acquire: IO[ArchiveError, ZipInputStream],
      zip: os.Path,
      into: os.Path,
      limits: SizeLimits,
  ): IO[ArchiveError, ExtractedCount] = ZIO.acquireReleaseWith(acquire)(entries =>
    ZIO.attemptBlockingIO(entries.close()).orDie,
  )(entries => extractEntries(Session(zip, into, limits, entries), Progress.start))

  private def extractEntries(session: Session, progress: Progress): IO[ArchiveError, ExtractedCount] =
    blockingStep(nextEntry(session)).flatMap:
      case None        => ZIO.fromEither(finished(session.zip, progress))
      case Some(entry) =>
        blockingStep(extractEntry(session, entry, progress)).flatMap(extractEntries(session, _))

  /** One bounded synchronous step on the blocking pool; an escaping exception is a defect. */
  private def blockingStep[A](step: => Either[ArchiveError, A]): IO[ArchiveError, A] =
    ZIO.attemptBlockingIO(step).orDie.absolve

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

  // A header that cannot be read is reported as an unopenable archive: a corrupt file is surfaced as a
  // single "cannot open" failure rather than a mid-stream read error.
  private def nextEntry(session: Session): Either[ArchiveError, Option[ZipEntry]] =
    describingIO(ArchiveError.Open(session.zip, _))(Option(session.entries.getNextEntry))

  private def extractEntry(
      session: Session,
      entry: ZipEntry,
      progress: Progress,
  ): Either[ArchiveError, Progress] =
    val base = PosixPath.baseName(entry.getName)
    if entry.isDirectory || !isFontFile(base) then skipCapped(session, entry, progress)
    else capped(session, entry, progress)(writeFont(session, entry.getName, base, _))(_.addFont(_))

  // The next `getNextEntry` inflates any unread tail via `closeEntry`, so a skipped member is drained
  // under the same caps as a font.
  private def skipCapped(
      session: Session,
      entry: ZipEntry,
      progress: Progress,
  ): Either[ArchiveError, Progress] =
    capped(session, entry, progress)(drainCapped(session, entry.getName, _))(_.addBytes(_))

  /**
   * Refuses a declared size over the caps, runs `move` under the tighter of the per-entry and remaining-archive
   * caps, and records its byte count.
   */
  private def capped(session: Session, entry: ZipEntry, progress: Progress)(
      move: EntryCap => Either[ArchiveError, Long],
  )(record: (Progress, Long) => Progress): Either[ArchiveError, Progress] =
    for
      _     <- refuseDeclared(session, entry, progress)
      moved <- move(entryCap(session, progress))
    yield record(progress, moved)

  private def entryCap(session: Session, progress: Progress): EntryCap =
    val remaining = session.limits.archive.value - progress.totalBytes
    if remaining < session.limits.fontFile.value then
      EntryCap(ByteLimit.bytes(remaining), archiveBound = true)
    else EntryCap(session.limits.fontFile, archiveBound = false)

  private def exceededError(session: Session, name: String, cap: EntryCap): ArchiveError =
    if cap.archiveBound then ArchiveError.ArchiveTooLarge(session.zip, session.limits.archive)
    else ArchiveError.Entry(name, ArchiveEntryError.Oversize(name, session.limits.fontFile))

  // A read failure on a member that is not being written (a header, or a skipped member's data) is reported
  // as one `ArchiveError.Open`; only a failure while writing a font file is an entry-level `Copy` error.
  private def drainCapped(session: Session, name: String, cap: EntryCap): Either[ArchiveError, Long] =
    transferCapped(session, OutputStream.nullOutputStream(), cap.limit) match
      case Left(error)                 => Left(ArchiveError.Open(session.zip, Diagnostics.describe(error)))
      case Right(Transfer.Exceeded)    => Left(exceededError(session, name, cap))
      case Right(Transfer.Moved(read)) => Right(read)

  // Copies the current entry into `sink` capped at `limit + 1`, so an entry that runs past the cap is
  // detected without buffering or writing past the remaining archive budget.
  private def transferCapped(
      session: Session,
      sink: OutputStream,
      limit: ByteLimit,
  ): Either[IOException, Transfer] =
    val capped = BoundedInputStream(session.entries, limit, Overflow.Reject)
    catching[IOException](capped.transferTo(sink)).map: moved =>
      if capped.exceeded then Transfer.Exceeded else Transfer.Moved(moved)

  private def finished(zip: os.Path, progress: Progress): Either[ArchiveError, ExtractedCount] =
    if progress.extracted == 0 then Left(ArchiveError.NoFontFiles(zip))
    else Right(ExtractedCount(progress.extracted))

  // A streaming reader only knows the size when the local header carries it; `-1` means "in the trailing
  // data descriptor", in which case the stream cap enforces both the per-entry and archive bounds.
  private def declaredSize(entry: ZipEntry): Option[Long] =
    val size = entry.getSize
    Option.when(size >= 0)(size)

  private def refuseDeclared(
      session: Session,
      entry: ZipEntry,
      progress: Progress,
  ): Either[ArchiveError, Unit] = declaredSize(entry) match
    case Some(size) if session.limits.fontFile.exceededBy(size) =>
      Left(ArchiveError.EntryTooLarge(session.zip, entry.getName, size, session.limits.fontFile))
    case Some(size)                                             =>
      val remaining = session.limits.archive.value - progress.totalBytes
      if size > remaining then Left(ArchiveError.ArchiveTooLarge(session.zip, session.limits.archive))
      else Right(())
    case None                                                   => Right(())

  // The safety-net close in `finally` covers the early exits; the explicit `close` above it is the one whose
  // error matters.
  private def writeFont(
      session: Session,
      name: String,
      base: String,
      cap: EntryCap,
  ): Either[ArchiveError, Long] = targetOf(session.into, base).left
    .map(cause => ArchiveError.Entry(name, ArchiveEntryError.InvalidName(name, cause)))
    .flatMap: target =>
      openOutput(target).left
        .map(ArchiveError.Entry(name, _))
        .flatMap: channel =>
          try
            for
              written <- copyCapped(session, Channels.newOutputStream(channel), target, name, cap)
              _       <- sync(channel, target).left.map(ArchiveError.Entry(name, _))
              _       <- close(channel, target).left.map(ArchiveError.Entry(name, _))
            yield written
          finally
            val _ = catching[IOException](channel.close())

  private def targetOf(into: os.Path, base: String): Either[String, os.Path] =
    PosixPath.building(into / base).left.map(Diagnostics.describe)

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

  private def copyCapped(
      session: Session,
      out: OutputStream,
      target: os.Path,
      name: String,
      cap: EntryCap,
  ): Either[ArchiveError, Long] = transferCapped(session, out, cap.limit) match
    case Left(error)                    =>
      Left(ArchiveError.Entry(name, ArchiveEntryError.Copy(name, target, Diagnostics.describe(error))))
    case Right(Transfer.Exceeded)       => Left(exceededError(session, name, cap))
    case Right(Transfer.Moved(written)) => Right(written)

  private def sync(channel: FileChannel, target: os.Path): Either[ArchiveEntryError, Unit] =
    describingIO(ArchiveEntryError.Flush(target, _))(channel.force(true))

  private def close(channel: FileChannel, target: os.Path): Either[ArchiveEntryError, Unit] =
    describingIO(ArchiveEntryError.Finalize(target, _))(channel.close())

  /** The extension is whatever follows the last dot of the POSIX base name (see `PosixPath`). */
  private def isFontFile(base: String): Boolean = PosixPath.extension(base).exists(fontExtensions.contains)

  /** How one capped transfer of the current entry ended. */
  private enum Transfer:
    case Moved(bytes: Long)
    case Exceeded

  /** The byte cap for one entry: the tighter of `limits.fontFile` and the remaining archive budget. */
  final private case class EntryCap(limit: ByteLimit, archiveBound: Boolean)

  /** One extraction pass: the archive being read and where its fonts go. */
  final private case class Session(zip: os.Path, into: os.Path, limits: SizeLimits, entries: ZipInputStream)

  /** The immutable running state threaded through the entry loop. */
  final private case class Progress(extracted: Int, totalBytes: Long):
    def addFont(written: Long): Progress = Progress(extracted + 1, totalBytes + written)

    def addBytes(bytes: Long): Progress = Progress(extracted, totalBytes + bytes)

  private object Progress:
    val start: Progress = Progress(0, 0L)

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
