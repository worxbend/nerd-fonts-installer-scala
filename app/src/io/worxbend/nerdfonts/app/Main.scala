package io.worxbend.nerdfonts.app

import io.worxbend.nerdfonts.cli.Cli
import io.worxbend.nerdfonts.cli.ExitCode as CliExitCode

import java.io.PrintWriter
import java.util.concurrent.atomic.AtomicBoolean

import sun.misc.Signal
import sun.misc.SignalHandler
import zio.Exit
import zio.ExitCode
import zio.Fiber
import zio.Promise
import zio.Runtime
import zio.Scope
import zio.Trace
import zio.UIO
import zio.Unsafe
import zio.ZIO
import zio.ZIOAppArgs
import zio.ZIOAppDefault

/**
 * JVM and native-image entry point; all behaviour lives in the CLI module.
 *
 * SIGINT is turned into an interrupt of the fiber running the application rather than the JVM's default
 * exit-130, because that default does not unwind finalizers (and native-image is simply killed): a
 * half-downloaded `nerd-font-*.zip` and a `<root>/.<Family>-*` staging directory would be left behind. ZIO
 * fiber interruption ends every `.ensuring`/`ZIO.acquireRelease` finalizer first, then `Cli.run` reports the
 * interrupt on stderr. The application fiber itself still ends interrupted, so `Main` maps that interrupted
 * exit to 1 explicitly, then flushes both writers and calls `exit`. A second SIGINT while that is in progress
 * halts the process outright with 130, the one escape hatch for a hung finalizer (SPEC §6.8).
 *
 * The exit code is produced by calling `exit`, not by returning an `ExitCode` value: a returned value leaves
 * the process exiting 0. `exit` bypasses the application scope's finalizers, so nothing that must run may be
 * attached to that `Scope`; cleanup that matters lives inside `Cli.run`'s own finalizers.
 */
object Main extends ZIOAppDefault:
  /** The conventional 128 + SIGINT status, used only for the forced second-signal halt. */
  private val secondInterruptExitCode = 130

  def run: ZIO[ZIOAppArgs & Scope, Any, Unit] =
    for
      args    <- getArgs
      out      = PrintWriter(System.out, true)
      err      = PrintWriter(System.err, true)
      runtime <- ZIO.runtime[Any]
      started <- Promise.make[Nothing, Fiber.Runtime[Nothing, Int]]
      _       <- installInterruptHandler(runtime, started)
      code    <- runApp(Cli.run(args.toArray, out, err), out, err, started)
      _       <- exit(ExitCode(code))
    yield ()

  // Forks `app` inside one mask with `started` and `fiber.await` so an outer interruption (such as SIGTERM)
  // interrupts and awaits the child fiber before flushing the writers and before `ZIOAppDefault`'s `Scope`
  // closes `ZioHttpClient.live`.
  private[app] def runApp(
      app: ZIO[Scope, Nothing, Int],
      out: PrintWriter,
      err: PrintWriter,
      started: Promise[Nothing, Fiber.Runtime[Nothing, Int]],
  ): ZIO[Scope, Nothing, Int] = ZIO.uninterruptibleMask: restore =>
    restore(app).fork.flatMap: fiber =>
      started.succeed(fiber) *>
        restore(fiber.await)
          .onInterrupt(_ => fiber.interrupt)
          .flatMap(codeOf)
          .ensuring(ZIO.blocking(ZIO.succeed:
            out.flush()
            err.flush()))

  private[app] def codeOf(outcome: Exit[Nothing, Int]): UIO[Int] = outcome match
    case Exit.Success(code)                             => ZIO.succeed(code)
    // `Cli` already printed its one stderr line inside its mask; this only maps the interrupted exit to 1.
    case Exit.Failure(cause) if cause.isInterruptedOnly => ZIO.succeed(CliExitCode.failure)
    case Exit.Failure(cause)                            => ZIO.failCause(cause)

  // The signal handler runs on a bare OS thread and cannot run a ZIO effect directly, so it schedules the
  // interrupt on the runtime. Registered before `Cli.run` is forked (via `started`) so a SIGINT arriving
  // during startup still interrupts the fiber rather than hitting the JVM's default exit-130. The first SIGINT
  // interrupts the application fiber (unwinding its finalizers); a second, delivered while the first is still
  // unwinding, halts the JVM immediately.
  private def installInterruptHandler(
      runtime: Runtime[Any],
      started: Promise[Nothing, Fiber.Runtime[Nothing, Int]],
  ): UIO[Unit] = ZIO.succeed:
    val alreadyInterrupted     = AtomicBoolean(false)
    val handler: SignalHandler = _ =>
      if alreadyInterrupted.getAndSet(true) then java.lang.Runtime.getRuntime.halt(secondInterruptExitCode)
      else
        Unsafe.unsafe: unsafe =>
          val _ = runtime.unsafe.fork(started.await.flatMap(_.interrupt))(using Trace.empty, unsafe)
    val _                      = Signal.handle(Signal("INT"), handler)
