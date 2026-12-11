package io.worxbend.nerdfonts.http

import zio.Duration
import zio.Promise
import zio.Ref
import zio.Scope
import zio.ZIO
import zio.stream.ZStream

/**
 * A response that logs `closed` when its `Scope` closes; its body completes `started`, then blocks until
 * interrupted and logs `read-ended` only after a short pause, so a `Scope` that closes before the read has
 * ended logs `closed` first.
 */
private[nerdfonts] object StallingResponse:
  def apply(started: Promise[Nothing, Unit], log: Ref[Vector[String]]): ZIO[Scope, Nothing, HttpResponse] =
    val readEnded = ZIO.sleep(Duration.fromMillis(100)) *> log.update(_ :+ "read-ended")
    val stall     = (started.succeed(()) *> ZIO.never).onInterrupt(readEnded)
    ZIO.addFinalizer(log.update(_ :+ "closed")).as(HttpResponse(ZStream.fromZIO(stall)))
