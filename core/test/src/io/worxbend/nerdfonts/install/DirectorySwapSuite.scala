package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.Diagnostics

import java.io.IOException

import zio.ZIO
import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object DirectorySwapSuite extends ZIOSpecDefault:
  private def staged(dir: os.Path, font: String): os.Path =
    val staging = dir / ".Hack-staging"
    os.write(staging / "new.ttf", font, createFolders = true)
    staging

  override def spec: Spec[TestEnvironment, Any] = suite("DirectorySwap")(
    test("moves the staging directory into place when no target exists"):
      Workspace.use("directory-swap") { dir =>
        val staging = staged(dir, "new")
        DirectorySwap.replace(staging, dir / "Hack").either.map { result =>
          assertTrue(
            result == Right(()),
            os.read(dir / "Hack" / "new.ttf") == "new",
            !os.exists(staging),
          )
        }
      }
    ,
    test("replaces an existing target and removes the backup"):
      Workspace.use("directory-swap") { dir =>
        ZIO.attemptBlockingIO(os.write(dir / "Hack" / "old.ttf", "old", createFolders = true)) *>
          DirectorySwap.replace(staged(dir, "new"), dir / "Hack").either.map { result =>
            assertTrue(
              result == Right(()),
              os.list(dir / "Hack").map(_.last) == Seq("new.ttf"),
              !os.exists(dir / "Hack.old"),
            )
          }
      }
    ,
    test("removes a stale backup left by an earlier run before swapping"):
      Workspace.use("directory-swap") { dir =>
        ZIO.attemptBlockingIO(os.write(dir / "Hack.old" / "stale.ttf", "stale", createFolders = true)) *>
          DirectorySwap.replace(staged(dir, "new"), dir / "Hack").either.map { result =>
            assertTrue(result == Right(()), !os.exists(dir / "Hack.old"))
          }
      }
    ,
    test("rolls the previous install back when the final rename fails"):
      Workspace.use("directory-swap") { dir =>
        val target = dir / "Hack"
        ZIO.attemptBlockingIO(os.write(target / "keep.ttf", "original", createFolders = true)) *>
          DirectorySwap.replace(dir / "does-not-exist", target).either.map { result =>
            assertTrue(
              result.left.exists(_.isInstanceOf[SwapError.MoveInto]),
              os.read(target / "keep.ttf") == "original",
              !os.exists(dir / "Hack.old"),
            )
          }
      }
    ,
    test("a failed rename without a previous install leaves nothing behind"):
      Workspace.use("directory-swap") { dir =>
        DirectorySwap.replace(dir / "does-not-exist", dir / "Hack").either.map { result =>
          assertTrue(result.isLeft, os.list(dir).isEmpty)
        }
      }
    ,
    test("a dangling symlink at the target is moved aside, not mistaken for an absent target"):
      Workspace.use("directory-swap") { dir =>
        val target = dir / "Hack"
        ZIO.attemptBlockingIO(os.symlink(target, dir / "gone")) *>
          DirectorySwap.replace(staged(dir, "new"), target).either.map { result =>
            assertTrue(
              result == Right(()),
              os.isDir(target, followLinks = false),
              os.read(target / "new.ttf") == "new",
              !os.exists(dir / "Hack.old", followLinks = false),
            )
          }
      }
    ,
    test("a self-referencing symlink at the target is moved aside"):
      Workspace.use("directory-swap") { dir =>
        val target = dir / "Hack"
        ZIO.attemptBlockingIO(os.symlink(target, target)) *>
          DirectorySwap.replace(staged(dir, "new"), target).either.map { result =>
            assertTrue(
              result == Right(()),
              os.isDir(target, followLinks = false),
              !os.exists(dir / "Hack.old", followLinks = false),
            )
          }
      }
    ,
    test("a failed commit with nothing to restore reports the bare rename cause"):
      val error = IOException("EXDEV")
      val cause = DirectorySwap.moveIntoCause(error, os.root / "fonts" / "Hack.old", None)
      assertTrue(cause == Diagnostics.describe(error))
    ,
    test("a failed rollback is appended to the commit cause"):
      val error   = IOException("EXDEV")
      val backup  = os.root / "fonts" / "Hack.old"
      val cause   = DirectorySwap.moveIntoCause(error, backup, Some("EBUSY"))
      val staging = os.root / "fonts" / ".Hack-staging"
      val target  = os.root / "fonts" / "Hack"
      assertTrue(
        cause == s"${Diagnostics.describe(error)}; restore previous fonts from $backup failed: EBUSY",
        SwapError.MoveInto(staging, target, cause).render ==
          s"move extracted fonts $staging to $target: ${Diagnostics.describe(error)}; " +
          s"restore previous fonts from $backup failed: EBUSY",
      ),
  )
