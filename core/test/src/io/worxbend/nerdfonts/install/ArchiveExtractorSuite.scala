package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.AwaitCondition.awaitCondition
import io.worxbend.nerdfonts.Workspace
import io.worxbend.nerdfonts.http.ByteLimit

import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.StandardOpenOption
import java.util.Arrays
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

import scala.util.Using

import zio.Task
import zio.ZIO
import zio.durationInt
import zio.test.SmartAssertionOps
import zio.test.Spec
import zio.test.TestAspect
import zio.test.TestEnvironment
import zio.test.TestLensAnyOps
import zio.test.TestLensEitherOps
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/** The font-zip extraction scenarios, including the streaming cases the `ZipInputStream` reader adds. */
object ArchiveExtractorSuite extends ZIOSpecDefault:
  private def extract(
      dir: os.Path,
      bytes: Array[Byte],
      limits: SizeLimits = SizeLimits.default,
  ): Task[(os.Path, os.Path, Either[ArchiveError, ExtractedCount])] = ZIO
    .attemptBlockingIO:
      val zip = FontZips.write(dir, "font.zip", bytes)
      val out = dir / "out"
      os.makeDir(out)
      (zip, out)
    .flatMap((zip, out) =>
      ArchiveExtractor.extract(zip, out, limits).either.map(result => (zip, out, result)),
    )

  /** Where the second local file header starts, i.e. just past the first entry's data in a `stored` zip. */
  private def secondLocalHeader(zip: Array[Byte]): Int =
    val signature = "PK\u0003\u0004".getBytes(StandardCharsets.ISO_8859_1)
    zip.indices.filter(zip.startsWith(signature, _))(1)

  private def deflatedBytes(entries: (String, Array[Byte])*): Array[Byte] =
    val buffer = ByteArrayOutputStream()
    Using.resource(ZipOutputStream(buffer)): zip =>
      entries.foreach: (name, bytes) =>
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    buffer.toByteArray

  private def patternBytes(size: Int, step: Int, offset: Int): Array[Byte] =
    Array.tabulate(size)(i => (i * step + offset).toByte)

  private def storedWithEmptyNonFonts(nonFontCount: Int, fontEntry: (String, String)): Array[Byte] =
    val buffer = ByteArrayOutputStream()
    Using.resource(ZipOutputStream(buffer)): zip =>
      zip.setMethod(ZipEntry.STORED)
      (0 until nonFontCount).foreach: index =>
        val entry = ZipEntry(Integer.toString(index, 36))
        entry.setMethod(ZipEntry.STORED)
        entry.setSize(0L)
        entry.setCompressedSize(0L)
        entry.setCrc(0L)
        zip.putNextEntry(entry)
        zip.closeEntry()
      val (fontName, fontContent) = fontEntry
      val fontBytes               = fontContent.getBytes(StandardCharsets.UTF_8)
      val crc                     = CRC32()
      crc.update(fontBytes)
      val entry                   = ZipEntry(fontName)
      entry.setMethod(ZipEntry.STORED)
      entry.setSize(fontBytes.length.toLong)
      entry.setCompressedSize(fontBytes.length.toLong)
      entry.setCrc(crc.getValue)
      zip.putNextEntry(entry)
      zip.write(fontBytes)
      zip.closeEntry()
    buffer.toByteArray

  private def truncatedDeflatedEntry(name: String): Array[Byte] =
    val payload      = patternBytes(1024, step = 31, offset = 7)
    val full         = deflatedBytes(name -> payload)
    val nameLength   = (full(26) & 0xff) | ((full(27) & 0xff) << 8)
    val extraLength  = (full(28) & 0xff) | ((full(29) & 0xff) << 8)
    val payloadStart = 30 + nameLength + extraLength
    full.take(payloadStart + 16)

  override def spec: Spec[TestEnvironment, Any] = suite("ArchiveExtractor")(
    test("extracts only font files, flattened to their base name"):
      Workspace.use("archive-extractor") { dir =>
        extract(
          dir,
          FontZips.deflated("Font.ttf" -> "font", "nested/Font.otf" -> "font", "README.md" -> "docs"),
        )
          .map { case (_, out, result) =>
            assertTrue(
              result.map(_.value) == Right(2),
              os.list(out).map(_.last).sorted == Seq("Font.otf", "Font.ttf"),
              os.read(out / "Font.otf") == "font",
            )
          }
      }
    ,
    test("an upper-case .TTF extension is a font file"):
      Workspace.use("archive-extractor") { dir =>
        extract(dir, FontZips.deflated("Hack.TTF" -> "font")).map { case (_, out, result) =>
          assertTrue(result.map(_.value) == Right(1), os.exists(out / "Hack.TTF"))
        }
      }
    ,
    test("directory entries are skipped even when their name ends like a font"):
      Workspace.use("archive-extractor") { dir =>
        extract(dir, FontZips.deflated("fonts.ttf/" -> "", "fonts.ttf/A.ttc" -> "font")).map {
          case (_, out, result) =>
            assertTrue(result.map(_.value) == Right(1), os.list(out).map(_.last) == Seq("A.ttc"))
        }
      }
    ,
    test("an archive without font files is NoFontFiles"):
      Workspace.use("archive-extractor") { dir =>
        extract(dir, FontZips.noFonts).map { case (zip, _, result) =>
          assertTrue(
            result == Left(ArchiveError.NoFontFiles(zip)),
            result.left.map(_.render) == Left(s"extract $zip: no font files found"),
          )
        }
      }
    ,
    test("a symlink in place of the archive is refused rather than followed"):
      Workspace.use("archive-extractor") { dir =>
        ZIO
          .attemptBlockingIO {
            val target = FontZips.write(dir, "real.zip", FontZips.family("Hack"))
            val link   = dir / "font.zip"
            os.symlink(link, target)
            val out    = dir / "out"
            os.makeDir(out)
            (link, out)
          }
          .flatMap { (link, out) =>
            ArchiveExtractor.extract(link, out, SizeLimits.default).either.map { result =>
              assertTrue(
                result.is(_.left.subtype[ArchiveError.Open]).zip == link,
                os.list(out).isEmpty,
              )
            }
          }
      }
    ,
    test("a symlink planted at a font's output path is refused rather than followed"):
      Workspace.use("archive-extractor") { dir =>
        ZIO
          .attemptBlockingIO {
            val zip     = FontZips.write(dir, "font.zip", FontZips.deflated("Hack.ttf" -> "font"))
            val outside = dir / "outside.txt"
            os.write(outside, "untouched")
            val out     = dir / "out"
            os.makeDir(out)
            os.symlink(out / "Hack.ttf", outside)
            (zip, out, outside)
          }
          .flatMap { (zip, out, outside) =>
            ArchiveExtractor.extract(zip, out, SizeLimits.default).either.map { result =>
              assertTrue(
                result.is(_.left.subtype[ArchiveError.Entry]).entry == "Hack.ttf",
                result
                  .is(_.left.subtype[ArchiveError.Entry])
                  .cause
                  .is(_.subtype[ArchiveEntryError.Create])
                  .target ==
                  out / "Hack.ttf",
                os.read(outside) == "untouched",
              )
            }
          }
      }
    ,
    test("a missing archive is an Open error"):
      Workspace.use("archive-extractor") { dir =>
        val missing = dir / "absent.zip"
        ArchiveExtractor.extract(missing, dir, SizeLimits.default).either.map { result =>
          assertTrue(
            result.is(_.left.subtype[ArchiveError.Open]).zip == missing,
            result.left.map(_.render).left.exists(_.startsWith(s"open font zip $missing: ")),
          )
        }
      }
    ,
    test("a file that is not a zip has no entries and therefore no font files"):
      Workspace.use("archive-extractor") { dir =>
        ZIO
          .attemptBlockingIO {
            val zip = dir / "font.zip"
            os.write(zip, "not a zip")
            zip
          }
          .flatMap(zip =>
            ArchiveExtractor.extract(zip, dir, SizeLimits.default).either.map(result => (zip, result)),
          )
          .map { case (zip, result) => assertTrue(result == Left(ArchiveError.NoFontFiles(zip))) }
      }
    ,
    test("an entry that declares more than the font file cap is refused before extraction"):
      Workspace.use("archive-extractor") { dir =>
        val limits = SizeLimits(fontFile = ByteLimit.bytes(8))
        extract(dir, FontZips.stored("Big.ttf" -> "this font is larger than the cap"), limits).map {
          case (zip, out, result) => assertTrue(
              result == Left(ArchiveError.EntryTooLarge(zip, "Big.ttf", 32L, ByteLimit.bytes(8))),
              os.list(out).isEmpty,
            )
        }
      }
    ,
    test("an entry whose stream runs past the cap is refused even without a declared size"):
      Workspace.use("archive-extractor") { dir =>
        val limits = SizeLimits(fontFile = ByteLimit.bytes(8))
        extract(dir, FontZips.deflated("Big.ttf" -> "this font is larger than the cap"), limits).map {
          case (_, _, result) => assertTrue(
              result == Left(
                ArchiveError.Entry("Big.ttf", ArchiveEntryError.Oversize("Big.ttf", ByteLimit.bytes(8))),
              ),
              result.left.map(_.render) == Left("extract Big.ttf: font file Big.ttf exceeds 8 byte limit"),
            )
        }
      }
    ,
    test("a non-font entry past the font file cap fails the extract"):
      Workspace.use("archive-extractor") { dir =>
        val limits = SizeLimits(fontFile = ByteLimit.bytes(8))
        extract(
          dir,
          FontZips.deflated("README.md" -> "this readme is larger than the cap", "Ok.ttf" -> "font"),
          limits,
        ).map { case (_, out, result) =>
          assertTrue(
            result == Left(
              ArchiveError.Entry("README.md", ArchiveEntryError.Oversize("README.md", ByteLimit.bytes(8))),
            ),
            os.list(out).isEmpty,
          )
        }
      }
    ,
    test("an entry name carrying a raw escape sequence is neutralised in the rendered error"):
      Workspace.use("archive-extractor") { dir =>
        val hostile = "Big\u001b[2J.ttf"
        val limits  = SizeLimits(fontFile = ByteLimit.bytes(8))
        extract(dir, FontZips.stored(hostile -> "this font is larger than the cap"), limits).map {
          case (zip, _, result) =>
            val rendered = result.left.toOption.map(_.render).getOrElse("")
            assertTrue(
              result == Left(ArchiveError.EntryTooLarge(zip, hostile, 32L, ByteLimit.bytes(8))),
              !rendered.contains("\u001b"),
              rendered.contains("Big?[2J.ttf"),
            )
        }
      }
    ,
    test(
      "a font entry whose name contains an escape and exceeds the file name limit is neutralised in the rendered error",
    ):
      Workspace.use("archive-extractor") { dir =>
        val hostile = s"A\u001b${"n" * 255}.ttf"
        extract(dir, FontZips.deflated(hostile -> "font")).map { case (_, _, result) =>
          val rendered = result.left.toOption.map(_.render).getOrElse("")
          assertTrue(
            result
              .is(_.left.subtype[ArchiveError.Entry])
              .cause
              .is(_.subtype[ArchiveEntryError.Create].anything),
            !rendered.contains('\u001b'),
            rendered.contains("create font file"),
            rendered.contains("A?"),
          )
        }
      }
    ,
    test("an Open cause carrying a raw escape is neutralised in the rendered error"):
      val zip = os.root / "tmp" / "font.zip"
      assertTrue(ArchiveError.Open(zip, "bad\u001bcause").render == "open font zip /tmp/font.zip: bad?cause")
    ,
    test("traversal and absolute entry names land as their base name inside the output directory"):
      Workspace.use("archive-extractor") { dir =>
        extract(dir, FontZips.deflated("../../evil.ttf" -> "one", "/abs/evil2.ttf" -> "two")).map {
          case (zip, out, result) => assertTrue(
              result.map(_.value) == Right(2),
              os.read(out / "evil.ttf") == "one",
              os.read(out / "evil2.ttf") == "two",
              os.walk(dir).toSet == Set(zip, out, out / "evil.ttf", out / "evil2.ttf"),
            )
        }
      }
    ,
    test("a backslash is an ordinary file-name character, so a Windows-style traversal stays literal"):
      Workspace.use("archive-extractor") { dir =>
        extract(dir, FontZips.deflated("..\\evil.ttf" -> "font")).map { case (_, out, result) =>
          assertTrue(result.map(_.value) == Right(1), os.list(out).map(_.last) == Seq("..\\evil.ttf"))
        }
      }
    ,
    test("entries sharing a base name collapse to one file, the last entry winning, and both are counted"):
      Workspace.use("archive-extractor") { dir =>
        extract(dir, FontZips.deflated("a/Hack.ttf" -> "first", "b/Hack.ttf" -> "second")).map {
          case (_, out, result) => assertTrue(
              result.map(_.value) == Right(2),
              os.list(out).map(_.last) == Seq("Hack.ttf"),
              os.read(out / "Hack.ttf") == "second",
            )
        }
      }
    ,
    test("an entry of exactly the cap is accepted"):
      Workspace.use("archive-extractor") { dir =>
        val limits = SizeLimits(fontFile = ByteLimit.bytes(4))
        extract(dir, FontZips.deflated("Ok.ttf" -> "font"), limits).map { case (_, _, result) =>
          assertTrue(result.map(_.value) == Right(1))
        }
      }
    ,
    test("declared sizes that add up past the archive cap are refused"):
      Workspace.use("archive-extractor") { dir =>
        val limits = SizeLimits(fontFile = ByteLimit.mebibytes(1), archive = ByteLimit.bytes(12))
        extract(dir, FontZips.stored("A.ttf" -> "ten bytes!", "B.ttf" -> "ten bytes!"), limits).map {
          case (zip, _, result) =>
            assertTrue(result == Left(ArchiveError.ArchiveTooLarge(zip, ByteLimit.bytes(12))))
        }
      }
    ,
    test("streamed sizes that add up past the archive cap are refused when nothing is declared"):
      Workspace.use("archive-extractor") { dir =>
        val limits = SizeLimits(fontFile = ByteLimit.mebibytes(1), archive = ByteLimit.bytes(12))
        extract(dir, FontZips.deflated("A.ttf" -> "ten bytes!", "B.ttf" -> "ten bytes!"), limits).map {
          case (zip, _, result) =>
            assertTrue(result == Left(ArchiveError.ArchiveTooLarge(zip, ByteLimit.bytes(12))))
        }
      }
    ,
    test("a font whose base name cannot be a file name (a NUL byte) is an entry error"):
      Workspace.use("archive-extractor") { dir =>
        extract(dir, FontZips.deflated("bad/nul\u0000.ttf" -> "font")).map { case (_, _, result) =>
          assertTrue(
            result.is(_.left.subtype[ArchiveError.Entry]).entry == "bad/nul\u0000.ttf",
            result
              .is(_.left.subtype[ArchiveError.Entry])
              .cause
              .is(_.subtype[ArchiveEntryError.InvalidName])
              .entry ==
              "bad/nul\u0000.ttf",
          )
        }
      }
    ,
    test("an interrupt is honoured between entries: the finished entry stays, the next is never written") {
      Workspace.use("archive-extractor") { dir =>
        val first = "first font"
        val bytes = FontZips.stored("A.ttf" -> first, "B.ttf" -> "second font")
        val split = secondLocalHeader(bytes)
        ZIO.scoped:
          for
            paths      <- ZIO.attemptBlockingIO:
                            val fifo = dir / "font.zip"
                            val _    = os.proc("mkfifo", fifo).call()
                            val out  = dir / "out"
                            os.makeDir(out)
                            (fifo, out)
            (fifo, out) = paths
            fiber      <- ArchiveExtractor.extract(fifo, out, SizeLimits.default).fork
            writer     <- ZIO.acquireRelease(
                            ZIO.attemptBlockingIO:
                              val writer = FileOutputStream(fifo.toIO)
                              writer.write(bytes, 0, split)
                              writer.flush()
                              writer,
                          )(writer => ZIO.attemptBlockingIO(writer.close()).orDie)
            _          <- awaitCondition("A.ttf to be written in full"):
                            os.exists(out / "A.ttf") && os.read(out / "A.ttf") == first
            _          <- fiber.interruptFork
            // Unblocks the header read. If the extractor already closed the pipe, EPIPE is expected and harmless.
            _          <- ZIO.attemptBlockingIO(writer.write(bytes, split, bytes.length - split)).orElseSucceed(())
            exit       <- fiber.await
          yield assertTrue(exit.isInterrupted, os.read(out / "A.ttf") == first, !os.exists(out / "B.ttf"))
      }
    } @@ TestAspect.timeout(60.seconds),
    test("a zip entry with invalid UTF-8 bytes in its name is an Open error, not a defect"):
      Workspace.use("archive-extractor") { dir =>
        val bytes = FontZips.deflated("A.ttf" -> "font").clone()
        // Corrupt the first byte of the filename ("A.ttf") in the local file header (offset 30) to 0xFF.
        bytes(30) = 0xff.toByte
        ZIO
          .attemptBlockingIO {
            val zip = dir / "bad-utf8.zip"
            os.write(zip, bytes)
            val out = dir / "out"
            os.makeDir(out)
            (zip, out)
          }
          .flatMap((zip, out) =>
            ArchiveExtractor
              .extract(zip, out, SizeLimits.default)
              .either
              .map(result => assertTrue(result.is(_.left.subtype[ArchiveError.Open]).zip == zip)),
          )
      }
    ,
    test("a channel that cannot be rewound is an Open error"):
      Workspace.use("archive-extractor") { dir =>
        ZIO
          .attemptBlockingIO {
            val zip     = FontZips.write(dir, "font.zip", FontZips.deflated("A.ttf" -> "font"))
            val channel = FileChannel.open(zip.toNIO, StandardOpenOption.READ)
            channel.close()
            (zip, channel)
          }
          .flatMap((zip, channel) =>
            ArchiveExtractor
              .extract(TempArchive(zip, channel), dir, SizeLimits.default)
              .either
              .map(result => (zip, result)),
          )
          .map { case (zip, result) => assertTrue(result.is(_.left.subtype[ArchiveError.Open]).zip == zip) }
      }
    ,
    test(
      "extracts multi-64 KiB font entries alongside directory entries across buffer boundaries at exact caps",
    ):
      Workspace.use("archive-extractor") { dir =>
        val firstFont     = patternBytes(2 * 64 * 1024 + 123, step = 31, offset = 7)
        val skippedReadme = patternBytes(64 * 1024 + 37, step = 7, offset = 1)
        val secondFont    = patternBytes(64 * 1024 + 1, step = 17, offset = 3)
        val thirdFont     = patternBytes(64 * 1024, step = 13, offset = 11)
        val totalBytes    =
          firstFont.length.toLong + skippedReadme.length.toLong + secondFont.length.toLong + thirdFont.length.toLong
        val limits        = SizeLimits(
          fontFile = ByteLimit.bytes(firstFont.length.toLong),
          archive = ByteLimit.bytes(totalBytes),
        )
        val zipBytes      = deflatedBytes(
          "fonts/"            -> Array.emptyByteArray,
          "fonts/A.ttf"       -> firstFont,
          "fonts/nested.ttf/" -> Array.emptyByteArray,
          "README.md"         -> skippedReadme,
          "fonts/sub/B.otf"   -> secondFont,
          "C.ttc"             -> thirdFont,
        )
        extract(dir, zipBytes, limits).map { case (_, out, result) =>
          assertTrue(
            result.map(_.value) == Right(3),
            os.list(out).map(_.last).sorted == Seq("A.ttf", "B.otf", "C.ttc"),
            Arrays.equals(os.read.bytes(out / "A.ttf"), firstFont),
            Arrays.equals(os.read.bytes(out / "B.otf"), secondFont),
            Arrays.equals(os.read.bytes(out / "C.ttc"), thirdFont),
          )
        }
      }
    ,
    test("refuses a multi-64 KiB font entry one byte past the per-entry cap across a buffer boundary"):
      Workspace.use("archive-extractor") { dir =>
        val overLimit = patternBytes(64 * 1024 + 1, step = 19, offset = 5)
        val limits    = SizeLimits(fontFile = ByteLimit.bytes(64 * 1024L))
        extract(dir, deflatedBytes("dir/" -> Array.emptyByteArray, "Big.ttf" -> overLimit), limits).map {
          case (_, out, result) => assertTrue(
              result == Left(
                ArchiveError
                  .Entry("Big.ttf", ArchiveEntryError.Oversize("Big.ttf", ByteLimit.bytes(64 * 1024L))),
              ),
              result.left.map(_.render) == Left(
                "extract Big.ttf: font file Big.ttf exceeds 65536 byte limit",
              ),
              os.size(out / "Big.ttf") <= 64 * 1024L,
            )
        }
      }
    ,
    test("refuses multi-64 KiB entries one byte past the total-archive cap across buffer boundaries"):
      Workspace.use("archive-extractor") { dir =>
        val skipped      = patternBytes(64 * 1024 + 10, step = 23, offset = 1)
        val font         = patternBytes(64 * 1024 + 11, step = 29, offset = 2)
        val archiveLimit = ByteLimit.bytes(skipped.length.toLong + font.length.toLong - 1L)
        val limits       = SizeLimits(fontFile = ByteLimit.mebibytes(1), archive = archiveLimit)
        extract(
          dir,
          deflatedBytes("dir/" -> Array.emptyByteArray, "README.md" -> skipped, "B.otf" -> font),
          limits,
        ).map { case (zip, out, result) =>
          assertTrue(
            result == Left(ArchiveError.ArchiveTooLarge(zip, archiveLimit)),
            os.size(out / "B.otf") <= font.length.toLong - 1L,
          )
        }
      }
    ,
    test("extracts an archive at the 65535 entry ceiling without writing non-font entries to disk"):
      Workspace.use("archive-extractor") { dir =>
        extract(dir, storedWithEmptyNonFonts(nonFontCount = 65_534, fontEntry = "A.ttf" -> "font")).map {
          case (_, out, result) => assertTrue(
              result.map(_.value) == Right(1),
              os.list(out).map(_.last) == Seq("A.ttf"),
              os.read(out / "A.ttf") == "font",
            )
        }
      }
    ,
    test("refuses an archive exceeding the 65535 entry ceiling as Open"):
      Workspace.use("archive-extractor") { dir =>
        extract(dir, storedWithEmptyNonFonts(nonFontCount = 65_535, fontEntry = "A.ttf" -> "font")).map {
          case (zip, out, result) => assertTrue(
              result == Left(ArchiveError.Open(zip, "archive exceeds 65535 entry limit")),
              os.list(out).isEmpty,
            )
        }
      }
    ,
    test(
      "a skipped non-font entry whose declared size pushes cumulative bytes past the archive cap returns ArchiveTooLarge",
    ):
      Workspace.use("archive-extractor") { dir =>
        val limits = SizeLimits(fontFile = ByteLimit.mebibytes(1), archive = ByteLimit.bytes(12))
        extract(dir, FontZips.stored("A.ttf" -> "ten bytes!", "README.md" -> "ten bytes!"), limits).map {
          case (zip, _, result) =>
            assertTrue(result == Left(ArchiveError.ArchiveTooLarge(zip, ByteLimit.bytes(12))))
        }
      }
    ,
    test(
      "a skipped non-font entry whose streamed size pushes cumulative bytes past the archive cap returns ArchiveTooLarge",
    ):
      Workspace.use("archive-extractor") { dir =>
        val limits = SizeLimits(fontFile = ByteLimit.mebibytes(1), archive = ByteLimit.bytes(12))
        extract(dir, FontZips.deflated("A.ttf" -> "ten bytes!", "README.md" -> "ten bytes!"), limits).map {
          case (zip, _, result) =>
            assertTrue(result == Left(ArchiveError.ArchiveTooLarge(zip, ByteLimit.bytes(12))))
        }
      }
    ,
    test("a truncated compressed payload inside a font entry returns an Entry Copy error"):
      Workspace.use("archive-extractor") { dir =>
        extract(dir, truncatedDeflatedEntry("Hack.ttf")).map { case (_, out, result) =>
          assertTrue(
            result.is(_.left.subtype[ArchiveError.Entry]).entry == "Hack.ttf",
            result
              .is(_.left.subtype[ArchiveError.Entry])
              .cause
              .is(_.subtype[ArchiveEntryError.Copy])
              .entry == "Hack.ttf",
            result
              .is(_.left.subtype[ArchiveError.Entry])
              .cause
              .is(_.subtype[ArchiveEntryError.Copy])
              .target == out / "Hack.ttf",
            result
              .is(_.left.subtype[ArchiveError.Entry])
              .cause
              .is(_.subtype[ArchiveEntryError.Copy])
              .cause != "",
          )
        }
      }
    ,
    test("a truncated compressed payload inside a skipped non-font entry returns an Open error"):
      Workspace.use("archive-extractor") { dir =>
        extract(dir, truncatedDeflatedEntry("README.md")).map { case (zip, out, result) =>
          assertTrue(
            result.is(_.left.subtype[ArchiveError.Open]).zip == zip,
            result.is(_.left.subtype[ArchiveError.Open]).cause != "",
            os.list(out).isEmpty,
          )
        }
      },
  )
