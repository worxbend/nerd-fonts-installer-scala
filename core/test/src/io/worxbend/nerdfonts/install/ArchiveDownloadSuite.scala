package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.TestValues.family
import io.worxbend.nerdfonts.Workspace
import io.worxbend.nerdfonts.fonts.ReleaseSelector
import io.worxbend.nerdfonts.http.ByteLimit
import io.worxbend.nerdfonts.http.InMemoryHttpClient
import io.worxbend.nerdfonts.releases.ReleaseUrls

import zio.ZIO
import zio.test.SmartAssertionOps
import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.TestLensAnyOps
import zio.test.TestLensEitherOps
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object ArchiveDownloadSuite extends ZIOSpecDefault:
  private val url = ReleaseUrls.github.download(ReleaseSelector.Latest, family("Hack"))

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
      Workspace.use("archive-download") { dir =>
        val zip = dir / "nerd-font-x.zip"
        ZIO.attemptBlockingIO(os.write(zip, Array.emptyByteArray)) *>
          ZIO
            .scoped(
              ArchiveDownload
                .open(url, zip)
                .flatMap(ArchiveDownload.fetchHashed(http, url, ByteLimit.bytes(bytes.length.toLong + 1), _)),
            )
            .either
            .map(result =>
              assertTrue(
                result == Right(FontZips.digest(bytes)),
                os.read.bytes(zip).toVector == bytes.toVector,
              ),
            )
      },
  )
