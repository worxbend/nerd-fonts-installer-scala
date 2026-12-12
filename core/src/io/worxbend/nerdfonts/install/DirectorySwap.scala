package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.Diagnostics
import io.worxbend.nerdfonts.TerminalSafe

import java.io.IOException
import java.nio.file.NoSuchFileException

import zio.IO
import zio.UIO
import zio.ZIO

/**
 * Atomically replaces a family directory with a freshly extracted one.
 *
 * The sequence is: remove a stale `<target>.old`, rename the existing target to `.old`, rename the staging
 * directory into place, then best-effort delete `.old`. The second rename is the commit point: before it the
 * previous fonts are restored on failure, after it a cleanup failure is never reported, because the new fonts
 * are already live and a leftover `.old` is harmless (the next run removes it first).
 *
 * Every filesystem call runs through `ZIO.attemptBlockingIO` on the blocking pool. Only an `IOException`
 * becomes a `SwapError`; anything else is a defect and crashes the fiber.
 */
object DirectorySwap:
  private val backupSuffix = ".old"

  /**
   * Replaces `target` with `staging`. Precondition: `staging` exists on `target`'s filesystem (in practice a
   * sibling under the same root), because both moves are atomic renames. On success `staging` is consumed.
   *
   * Each step's failure: removing a stale `<target>.old` is `SwapError.RemoveBackup`; moving an existing target
   * aside is `SwapError.MoveAside`; the commit rename of `staging` into place is `SwapError.MoveInto`, after the
   * previous fonts are moved back (a failed restore is appended to its cause). The final `.old` delete runs
   * after the commit point and never fails the swap.
   */
  def replace(staging: os.Path, target: os.Path): IO[SwapError, Unit] =
    val backup = backupOf(target)
    for
      _        <- removeStale(backup)
      // `moveAside` and `commit` must not be separated by an interruption checkpoint. Between them the
      // user's existing fonts live only at `<target>.old`, and the caller's scoped `acquireRelease`
      // finalizer deletes the staging directory once the work ends, so an interrupt landing in that window
      // would leave no `<target>` at all -- and the next run's `removeStale` would then delete the backup.
      // The masked region holds only bounded `rename(2)` calls, so it never becomes an unbounded
      // uninterruptible region.
      // The trigger is not only SIGINT: a failing sibling family and the per-family deadline both
      // interrupt this fiber at exactly these checkpoints.
      previous <- ZIO.uninterruptible(
                    moveAside(target, backup).flatMap(previous =>
                      commit(staging, target, backup, previous).as(previous),
                    ),
                  )
      // After the commit point. The delete is kept outside the mask so an interrupt arriving before it
      // starts skips it, and the next run's `removeStale` clears the `.old`. Once started, the blocking
      // delete runs to completion, because `attemptBlockingIO` does not interrupt its thread.
      _        <- ZIO.when(previous == Previous.MovedAside)(Cleanup.removeTree(backup))
    yield ()

  private def backupOf(target: os.Path): os.Path = target / os.up / s"${target.last}$backupSuffix"

  private def removeStale(backup: os.Path): IO[SwapError, Unit] = ZIO
    .attemptBlockingIO(Cleanup.deleteTree(backup))
    .mapError(error => SwapError.RemoveBackup(backup, Diagnostics.describe(error)))

  // Single atomic `rename(2)` with no pre-check: avoids a TOCTOU window, never follows a symlink at `target`
  // (so a dangling or looping link is moved aside rather than blocking the commit rename), and surfaces an
  // unsearchable parent as `MoveAside` instead of silently reporting absent.
  private def moveAside(target: os.Path, backup: os.Path): IO[SwapError, Previous] = ZIO
    .attemptBlockingIO(os.move(target, backup, atomicMove = true))
    .as(Previous.MovedAside)
    .catchAll:
      case _: NoSuchFileException => ZIO.succeed(Previous.Absent)
      case error                  => ZIO.fail(SwapError.MoveAside(target, backup, Diagnostics.describe(error)))

  private def commit(
      staging: os.Path,
      target: os.Path,
      backup: os.Path,
      previous: Previous,
  ): IO[SwapError, Unit] = ZIO
    .attemptBlockingIO(os.move(staging, target, atomicMove = true))
    .catchAll(error =>
      restore(previous, backup, target).flatMap(restoreFailure =>
        ZIO.fail(SwapError.MoveInto(staging, target, moveIntoCause(error, backup, restoreFailure))),
      ),
    )

  private[install] def moveIntoCause(
      error: IOException,
      backup: os.Path,
      restoreFailure: Option[String],
  ): String =
    val cause = Diagnostics.describe(error)
    restoreFailure.fold(cause)(restoreCause =>
      s"$cause; restore previous fonts from $backup failed: $restoreCause",
    )

  /** Puts the previous install back; `Some(cause)` when that rollback rename itself failed. */
  private def restore(previous: Previous, backup: os.Path, target: os.Path): UIO[Option[String]] =
    previous match
      case Previous.MovedAside => ZIO
          .attemptBlockingIO(os.move(backup, target, atomicMove = true))
          .fold(error => Some(Diagnostics.describe(error)), _ => None)
      case Previous.Absent     => ZIO.none

  /** Whether a previous install was moved to the backup, which decides if a failed commit has anything to restore. */
  private enum Previous:
    case MovedAside, Absent

/** Why the swap failed; each case names the paths its step touched. */
enum SwapError:
  case RemoveBackup(backup: os.Path, cause: String)
  case MoveAside(target: os.Path, backup: os.Path, cause: String)
  case MoveInto(staging: os.Path, target: os.Path, cause: String)

  /**
   * The failed swap step, without a prefix: `FamilyInstallError.Swap` embeds it verbatim. The whole message
   * is `TerminalSafe`-sanitised, since the paths derive from a family name that may carry control characters.
   */
  def render: String = TerminalSafe.sanitize(message)

  private def message: String = this match
    case RemoveBackup(backup, cause)      => s"remove old backup $backup: $cause"
    case MoveAside(target, backup, cause) => s"move existing destination $target to $backup: $cause"
    case MoveInto(staging, target, cause) => s"move extracted fonts $staging to $target: $cause"
