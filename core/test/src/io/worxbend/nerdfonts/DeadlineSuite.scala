package io.worxbend.nerdfonts

import scala.concurrent.duration.DurationInt

import zio.Promise
import zio.Ref
import zio.UIO
import zio.ZIO
import zio.test.Spec
import zio.test.TestAspect
import zio.test.TestClock
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object DeadlineSuite extends ZIOSpecDefault:
  private val limit = 1.second

  private def appendTo(log: Ref[Vector[String]])(entry: String): UIO[Unit] = log.update(_ :+ entry)

  private def observePendingInterrupt(observed: Promise[Nothing, Unit]): UIO[Unit] =
    (ZIO.yieldNow *> ZIO.descriptorWith(d => ZIO.succeed(d.interrupters.nonEmpty)))
      .repeatUntil(identity) *>
      observed.succeed(()).unit

  override def spec: Spec[TestEnvironment, Any] = suite("Deadline.awaited")(
    test("a successful run keeps the work's finalizer in the caller's Scope until that Scope closes"):
      for
        log         <- Ref.make(Vector.empty[String])
        insideScope <-
          ZIO.scoped(
            Deadline.awaited(limit, "late")(ZIO.addFinalizer(appendTo(log)("released")).as(1)) *> log.get,
          )
        afterScope  <- log.get
      yield assertTrue(insideScope == Vector.empty, afterScope == Vector("released"))
    ,
    test("a timeout fails with onTimeout only after the work's interrupt finalizer has run"):
      for
        log     <- Ref.make(Vector.empty[String])
        fiber   <-
          ZIO.scoped(Deadline.awaited(limit, "late")(ZIO.never.onInterrupt(appendTo(log)("work-ended")))).fork
        _       <- TestClock.sleeps.repeatUntil(_.nonEmpty)
        _       <- TestClock.adjust(zio.Duration.fromScala(limit + 1.milli))
        outcome <- fiber.join.either
        entries <- log.get
      yield assertTrue(outcome == Left("late"), entries == Vector("work-ended"))
    ,
    test("an external interrupt waits for the work's uninterruptible step"):
      for
        log               <- Ref.make(Vector.empty[String])
        started           <- Promise.make[Nothing, Unit]
        interruptObserved <- Promise.make[Nothing, Unit]
        gate              <- Promise.make[Nothing, Unit]
        step               = (
                               started.succeed(()) *>
                                 observePendingInterrupt(interruptObserved) *>
                                 gate.await *>
                                 appendTo(log)("step-done")
                             ).uninterruptible
        fiber             <-
          ZIO
            .scoped(ZIO.addFinalizer(appendTo(log)("scope-closed")) *> Deadline.awaited(limit, "late")(step))
            .fork
        _                 <- started.await
        interruptor       <- (fiber.interrupt *> appendTo(log)("interrupt-returned")).fork
        _                 <- interruptObserved.await
        early             <- log.get
        _                 <- gate.succeed(())
        _                 <- interruptor.join
        entries           <- log.get
      // The caller's Scope closes as part of the fiber's interruption, so before `interrupt` returns.
      yield assertTrue(
        early == Vector.empty,
        entries == Vector("step-done", "scope-closed", "interrupt-returned"),
      )
    ,
    test("a timeout waits for the work's uninterruptible step before failing and closing Scope"):
      for
        log               <- Ref.make(Vector.empty[String])
        started           <- Promise.make[Nothing, Unit]
        // Hold the work fiber suspended while TestClock.adjust runs, since TestClock waits for supervised
        // fibers to suspend before advancing the clock.
        ready             <- Promise.make[Nothing, Unit]
        interruptObserved <- Promise.make[Nothing, Unit]
        gate              <- Promise.make[Nothing, Unit]
        step               = (
                               started.succeed(()) *>
                                 ready.await *>
                                 observePendingInterrupt(interruptObserved) *>
                                 gate.await *>
                                 appendTo(log)("step-done")
                             ).uninterruptible
        fiber             <-
          ZIO
            .scoped(ZIO.addFinalizer(appendTo(log)("scope-closed")) *> Deadline.awaited(limit, "late")(step))
            .fork
        _                 <- started.await
        _                 <- TestClock.sleeps.repeatUntil(_.nonEmpty)
        _                 <- TestClock.adjust(zio.Duration.fromScala(limit + 1.milli))
        _                 <- ready.succeed(())
        _                 <- interruptObserved.await
        early             <- log.get
        polled            <- fiber.poll
        _                 <- gate.succeed(())
        outcome           <- fiber.join.either
        entries           <- log.get
      yield assertTrue(
        early == Vector.empty,
        polled == None,
        outcome == Left("late"),
        entries == Vector("step-done", "scope-closed"),
      ),
  ) @@ TestAspect.timeout(zio.Duration.fromSeconds(60))
