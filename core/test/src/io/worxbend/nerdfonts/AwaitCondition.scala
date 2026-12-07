package io.worxbend.nerdfonts

import scala.annotation.tailrec

import zio.UIO
import zio.ZIO

private[nerdfonts] object AwaitCondition:
  private val pollBudgetNanos: Long    = 5_000_000_000L
  private val pollIntervalMillis: Long = 10L

  def awaitCondition(what: String)(condition: => Boolean): UIO[Unit] =
    ZIO.attemptBlocking(pollUntil(what, System.nanoTime() + pollBudgetNanos)(condition)).orDie

  @tailrec
  private def pollUntil(what: String, deadlineNanos: Long)(condition: => Boolean): Unit =
    if condition then ()
    else if System.nanoTime() > deadlineNanos then throw AssertionError(s"timed out waiting for $what")
    else
      Thread.sleep(pollIntervalMillis)
      pollUntil(what, deadlineNanos)(condition)
