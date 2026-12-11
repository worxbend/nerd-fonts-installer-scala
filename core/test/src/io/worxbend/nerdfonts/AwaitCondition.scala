package io.worxbend.nerdfonts

import scala.annotation.tailrec

import zio.Duration
import zio.UIO
import zio.ZIO
import zio.durationInt

private[nerdfonts] object AwaitCondition:
  private val pollBudget: Duration     = 5.seconds
  private val pollIntervalMillis: Long = 10L

  /** Polls `condition` until it holds; dies with `timed out waiting for <what>` after the default budget. */
  def awaitCondition(what: String)(condition: => Boolean): UIO[Unit] =
    awaitCondition(what, pollBudget)(condition)

  /**
   * As above with an explicit `budget`. The poll runs as `attemptBlockingInterrupt`, so interrupting the fiber
   * ends the sleep instead of riding out the budget.
   */
  def awaitCondition(what: String, budget: Duration)(condition: => Boolean): UIO[Unit] =
    ZIO.attemptBlockingInterrupt(pollUntil(what, System.nanoTime() + budget.toNanos)(condition)).orDie

  @tailrec
  private def pollUntil(what: String, deadlineNanos: Long)(condition: => Boolean): Unit =
    if condition then ()
    else if System.nanoTime() > deadlineNanos then throw AssertionError(s"timed out waiting for $what")
    else
      Thread.sleep(pollIntervalMillis)
      pollUntil(what, deadlineNanos)(condition)
