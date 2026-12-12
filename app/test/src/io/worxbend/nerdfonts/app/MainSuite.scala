package io.worxbend.nerdfonts.app

import io.worxbend.nerdfonts.cli.ExitCode as CliExitCode

import java.io.BufferedWriter
import java.io.PrintWriter
import java.io.StringWriter

import zio.Cause
import zio.Exit
import zio.Fiber
import zio.FiberId
import zio.Promise
import zio.Ref
import zio.UIO
import zio.ZIO
import zio.test.Assertion.dies
import zio.test.Assertion.equalTo
import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assert
import zio.test.assertTrue

/**
 * Guards the entry point: how the application fiber's exit maps to a process exit code, and the native-image
 * contract. The hand-rolled parser uses no reflection (that is why picocli is gone), so the reflection config
 * the shipped binary reads must stay empty: a stray entry would compile and pass every JVM test yet quietly
 * re-introduce a reflective dependency the image cannot satisfy without configuration.
 */
object MainSuite extends ZIOSpecDefault:
  private val reflectConfig =
    os.RelPath("app/resources/META-INF/native-image/io.worxbend/nerd-fonts-installer/reflect-config.json")

  final private case class InterruptOutcome(
      exit: Exit[Nothing, Int],
      entries: Vector[String],
      outFlushedBeforeScope: Boolean,
      errFlushedBeforeScope: Boolean,
      out: String,
      err: String,
  )

  private def bufferedWriter(): (StringWriter, PrintWriter) =
    val buffer = StringWriter()
    (buffer, PrintWriter(BufferedWriter(buffer)))

  private def runWithInterrupt(
      triggerAndAwait: (
          Promise[Nothing, Fiber.Runtime[Nothing, Int]],
          Fiber.Runtime[Nothing, Int],
      ) => UIO[Exit[Nothing, Int]],
  ): UIO[InterruptOutcome] =
    for
      log                   <- Ref.make(Vector.empty[String])
      outFlushedBeforeScope <- Ref.make(false)
      errFlushedBeforeScope <- Ref.make(false)
      appStarted            <- Promise.make[Nothing, Fiber.Runtime[Nothing, Int]]
      childStarted          <- Promise.make[Nothing, Unit]
      halt                  <- Promise.make[Nothing, Unit]
      (outBuffer, out)       = bufferedWriter()
      (errBuffer, err)       = bufferedWriter()
      child                  = ZIO.uninterruptibleMask: restore =>
                                 (childStarted.succeed(()) *> restore(halt.await)).onInterrupt: _ =>
                                   ZIO.succeed(out.println("child out")) *>
                                     ZIO.succeed(err.println("child interrupted")) *>
                                     ZIO.yieldNow *>
                                     log.update(_ :+ "child-done")
      mainFiber             <- ZIO
                                 .scoped:
                                   ZIO.addFinalizer(
                                     outFlushedBeforeScope.set(outBuffer.toString.contains("child out")) *>
                                       errFlushedBeforeScope.set(
                                         errBuffer.toString.contains("child interrupted"),
                                       ) *>
                                       log.update(_ :+ "scope-closed"),
                                   ) *>
                                     Main.runApp(child.as(0), out, err, appStarted)
                                 .fork
      _                     <- childStarted.await
      exit                  <- triggerAndAwait(appStarted, mainFiber)
      entries               <- log.get
      outFlushed            <- outFlushedBeforeScope.get
      errFlushed            <- errFlushedBeforeScope.get
    yield InterruptOutcome(
      exit = exit,
      entries = entries,
      outFlushedBeforeScope = outFlushed,
      errFlushedBeforeScope = errFlushed,
      out = outBuffer.toString,
      err = errBuffer.toString,
    )

  override def spec: Spec[TestEnvironment, Any] = suite("Main")(
    test("a successful exit yields its own code"):
      Main.codeOf(Exit.succeed(2)).map(code => assertTrue(code == 2))
    ,
    test("an interrupted-only exit maps to the CLI failure code"):
      Main.codeOf(Exit.interrupt(FiberId.None)).map(code => assertTrue(code == CliExitCode.failure))
    ,
    test("a defect is propagated as a die, not mapped to a code"):
      val defect = RuntimeException("boom")
      Main.codeOf(Exit.die(defect)).exit.map(exit => assert(exit)(dies(equalTo(defect))))
    ,
    test("a defect beside an interrupt is propagated as a die, not mapped to the interrupt code"):
      val defect = RuntimeException("boom")
      Main
        .codeOf(Exit.failCause(Cause.interrupt(FiberId.None) ++ Cause.die(defect)))
        .exit
        .map(exit => assert(exit)(dies(equalTo(defect))))
    ,
    test("the native reflection config is empty, proving the parser needs no reflection"):
      ZIO
        .attemptBlockingIO {
          val raw  =
            sys.props.getOrElse("nerdfonts.repoRoot", sys.error("nerdfonts.repoRoot property not set"))
          val root = os.Path(raw)
          os.read(root / reflectConfig).replaceAll("\\s", "")
        }
        .map(content => assertTrue(content == "[]"))
    ,
    test(
      "an outer interrupt interrupts and awaits the child fiber before flushing writers and closing Scope",
    ):
      runWithInterrupt((appStarted, mainFiber) => appStarted.await *> mainFiber.interrupt).map: outcome =>
        assertTrue(
          outcome.exit.causeOption.exists(_.isInterruptedOnly),
          outcome.entries == Vector("child-done", "scope-closed"),
          outcome.outFlushedBeforeScope,
          outcome.errFlushedBeforeScope,
          outcome.out.contains("child out"),
          outcome.err.contains("child interrupted"),
        )
    ,
    test(
      "interrupting the child fiber directly awaits child cleanup, flushes both writers before Scope closes, and returns failure",
    ):
      runWithInterrupt((appStarted, mainFiber) => appStarted.await.flatMap(_.interrupt) *> mainFiber.await)
        .map: outcome =>
          assertTrue(
            outcome.exit == Exit.succeed(CliExitCode.failure),
            outcome.entries == Vector("child-done", "scope-closed"),
            outcome.outFlushedBeforeScope,
            outcome.errFlushedBeforeScope,
            outcome.out.contains("child out"),
            outcome.err.contains("child interrupted"),
          ),
  )
