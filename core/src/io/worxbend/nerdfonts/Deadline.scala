package io.worxbend.nerdfonts

import scala.concurrent.duration.FiniteDuration

import zio.Duration
import zio.Scope
import zio.ZIO

/** The one wording and the one race every deadline uses, so every bounded fetch behaves and reads the same. */
private[nerdfonts] object Deadline:
  /** `timed out after <after>`, with `after` in `FiniteDuration`'s own rendering (e.g. `30 seconds`). */
  def timedOutAfter(after: FiniteDuration): String = s"timed out after $after"

  /**
   * Runs `work` on a fiber that inherits the caller's `Scope`, so its finalizers stay registered there, and
   * fails with `onTimeout` once `limit` passes. Interrupting a parent only signals its children without
   * awaiting them, so a bare `timeoutFail` would let the caller's `Scope` close a response, remove staging or
   * close a channel while the work is still reading or inside a masked swap or entry write. The fork and the
   * `onExit` are registered under one mask, so no interrupt lands between them; `onExit` then runs
   * uninterruptibly and `fiber.interrupt` waits for the work to finish, so the `Scope` closes only after it.
   */
  def awaited[E, A](limit: FiniteDuration, onTimeout: => E)(work: ZIO[Scope, E, A]): ZIO[Scope, E, A] = ZIO
    .uninterruptibleMask(restore =>
      restore(work).fork.flatMap(fiber =>
        restore(fiber.join.timeoutFail(onTimeout)(Duration.fromScala(limit))).onExit(_ => fiber.interrupt),
      ),
    )
