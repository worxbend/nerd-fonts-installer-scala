package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.Diagnostics
import io.worxbend.nerdfonts.Permissions.readOnly
import io.worxbend.nerdfonts.Permissions.skipAsRoot
import io.worxbend.nerdfonts.Workspace

import java.io.IOException

import zio.ZIO
import zio.test.SmartAssertionOps
import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.TestLensAnyOps
import zio.test.TestLensEitherOps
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
        val staging = staged(dir, "new")
        ZIO.attemptBlockingIO(os.write(dir / "Hack.old" / "stale.ttf", "stale", createFolders = true)) *>
          DirectorySwap.replace(staging, dir / "Hack").either.map { result =>
            assertTrue(
              result == Right(()),
              os.read(dir / "Hack" / "new.ttf") == "new",
              !os.exists(staging),
              !os.exists(dir / "Hack.old"),
            )
          }
      }
    ,
    test("rolls the previous install back when the final rename fails"):
      Workspace.use("directory-swap") { dir =>
        val target = dir / "Hack"
        ZIO.attemptBlockingIO(os.write(target / "keep.ttf", "original", createFolders = true)) *>
          DirectorySwap.replace(dir / "does-not-exist", target).either.map { result =>
            val staging = dir / "does-not-exist"
            assertTrue(
              result.is(_.left.subtype[SwapError.MoveInto]).staging == staging,
              result.is(_.left.subtype[SwapError.MoveInto]).target == target,
              os.read(target / "keep.ttf") == "original",
              !os.exists(dir / "Hack.old"),
            )
          }
      }
    ,
    test("a failed rename without a previous install leaves nothing behind"):
      Workspace.use("directory-swap") { dir =>
        val staging = dir / "does-not-exist"
        val target  = dir / "Hack"
        DirectorySwap.replace(staging, target).either.map { result =>
          assertTrue(
            result.is(_.left.subtype[SwapError.MoveInto]).staging == staging,
            result.is(_.left.subtype[SwapError.MoveInto]).target == target,
            !result.is(_.left.subtype[SwapError.MoveInto]).cause.contains("restore previous fonts"),
            os.list(dir).isEmpty,
          )
        }
      }
    ,
    test("a target that cannot be moved aside fails with MoveAside and stays in place")(
      Workspace.use("directory-swap") { dir =>
        val target  = dir / "Hack"
        val backup  = dir / "Hack.old"
        val staging = staged(dir, "new")
        ZIO.attemptBlockingIO(os.write(target / "keep.ttf", "original", createFolders = true)) *>
          readOnly(dir)(DirectorySwap.replace(staging, target).either.map { result =>
            assertTrue(
              result.is(_.left.subtype[SwapError.MoveAside]).target == target,
              result.is(_.left.subtype[SwapError.MoveAside]).backup == backup,
              os.read(target / "keep.ttf") == "original",
              !os.exists(backup, followLinks = false),
            )
          })
      },
    ) @@ skipAsRoot,
    test("a stale backup that cannot be removed fails with RemoveBackup")(
      Workspace.use("directory-swap") { dir =>
        val target  = dir / "Hack"
        val backup  = dir / "Hack.old"
        val staging = staged(dir, "new")
        ZIO.attemptBlockingIO {
          os.write(target / "keep.ttf", "original", createFolders = true)
          os.write(backup / "stale.ttf", "stale", createFolders = true)
        } *>
          readOnly(dir)(DirectorySwap.replace(staging, target).either.map { result =>
            assertTrue(
              result.is(_.left.subtype[SwapError.RemoveBackup]).backup == backup,
              os.read(target / "keep.ttf") == "original",
            )
          })
      },
    ) @@ skipAsRoot,
    test("a backup that cannot be deleted after the commit leaves the swap successful and the .old in place")(
      Workspace.use("directory-swap") { dir =>
        val target  = dir / "Hack"
        val backup  = dir / "Hack.old"
        val staging = staged(dir, "new")
        // Not `readOnly`: its release restores the pre-swap path, but the locked directory moves to `.old`.
        val lock    = ZIO.attemptBlockingIO {
          os.write(target / "locked" / "old.ttf", "old", createFolders = true)
          os.perms.set(target / "locked", "r-xr-xr-x")
        }
        val unlock  = ZIO.attemptBlockingIO {
          Seq(backup / "locked", target / "locked")
            .filter(os.isDir(_, followLinks = false))
            .foreach(os.perms.set(_, "rwxr-xr-x"))
        }.orDie
        ZIO.acquireReleaseWith(lock)(_ => unlock) { _ =>
          DirectorySwap.replace(staging, target).either.map { result =>
            assertTrue(
              result == Right(()),
              os.read(target / "new.ttf") == "new",
              os.exists(backup / "locked" / "old.ttf"),
            )
          }
        }
      },
    ) @@ skipAsRoot,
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
    test("a symlinked live directory is moved aside and its target is never emptied"):
      Workspace.use("directory-swap") { dir =>
        val outside = dir / "outside"
        ZIO.attemptBlockingIO {
          os.write(outside / "keep.ttf", "original", createFolders = true)
          os.symlink(dir / "Hack", outside)
        } *>
          DirectorySwap.replace(staged(dir, "new"), dir / "Hack").either.map { result =>
            assertTrue(
              result == Right(()),
              os.read(outside / "keep.ttf") == "original",
              !os.exists(dir / "Hack.old", followLinks = false),
            )
          }
      }
    ,
    test("a symlinked stale backup is unlinked and its target is never emptied"):
      Workspace.use("directory-swap") { dir =>
        val outside = dir / "outside"
        ZIO.attemptBlockingIO {
          os.write(outside / "keep.ttf", "original", createFolders = true)
          os.symlink(dir / "Hack.old", outside)
          os.write(dir / "Hack" / "old.ttf", "old", createFolders = true)
        } *>
          DirectorySwap.replace(staged(dir, "new"), dir / "Hack").either.map { result =>
            assertTrue(
              result == Right(()),
              os.read(outside / "keep.ttf") == "original",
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
      )
    ,
    test("render sanitises control characters in a family-derived path"):
      val staging  = os.root / "fonts" / ".Ev-staging"
      val rendered = SwapError.MoveInto(staging, os.root / "fonts" / "Ev\u001bil", "boom").render
      assertTrue(rendered.contains("Ev?il"), !rendered.contains("\u001b")),
  )
