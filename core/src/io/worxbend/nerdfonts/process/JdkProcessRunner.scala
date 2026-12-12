package io.worxbend.nerdfonts.process

import io.worxbend.nerdfonts.Diagnostics
import io.worxbend.nerdfonts.PosixPath
import io.worxbend.nerdfonts.environment.Environment

import java.io.File
import java.io.IOException
import java.lang.ProcessBuilder.Redirect
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.TimeUnit

import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.Using

import zio.IO
import zio.UIO
import zio.ZIO

/**
 * The production `ProcessRunner` over `java.lang.ProcessBuilder`.
 *
 * `PATH` is read through the `Environment` port rather than `sys.env` so lookups are testable and so the
 * "not installed" case is decided before the JDK turns it into an opaque `IOException`. On interruption the
 * child and the descendants still attached to it are destroyed and the child is reaped, with a bounded wait,
 * before the interruption completes (see the limit below).
 *
 * Limit: only descendants still attached to a live child at interrupt time are killed. A pipe holder the
 * child detached before exiting is out of reach; with `Stdout.Capture` the stdout drain, and so the fiber
 * that forked it, waits until that holder closes the pipe. Production runs `fc-cache` with
 * `Stdout.Inherit`, so it is unaffected.
 */
final class JdkProcessRunner(env: Environment) extends ProcessRunner:
  // The resolved path is used as argv[0] (`builder`) rather than the bare program name, so `ProcessBuilder`
  // never performs its own PATH search and cannot disagree with `lookPath` about which binary runs.
  def run(spec: ProcessSpec): IO[ProcessError, ProcessResult] = spec.command match
    case program +: args => lookPath(program).flatMap:
        case None           => ZIO.fail(ProcessError.NotFound(program))
        case Some(resolved) =>
          ZIO.acquireReleaseWith(start(spec, resolved, args))(destroyAndReap)(await(_, spec))
    case _               => ZIO.fail(ProcessError.Failed("", "empty command"))

  def lookPath(name: String): UIO[Option[os.Path]] =
    candidates(name).flatMap(paths => ZIO.attemptBlockingIO(paths.find(isExecutableFile)).orDie)

  // The paths `lookPath` checks, in order: the named path itself for a name with a slash, otherwise a
  // single-segment name under each absolute `PATH` entry. Empty, `.`, and `..` cannot name a command on
  // `PATH` and return before reading `PATH`; `dir / name` also rejects relative-normalisation segments
  // instead of letting `os.RelPath` collapse them onto an executable file or its parent. As in
  // `resolveDirect`, a name that cannot form a path (a NUL byte, say) names no file, so it yields no
  // candidate rather than an `InvalidPathException` defect.
  private def candidates(name: String): UIO[Vector[os.Path]] =
    if name.contains('/') then resolveDirect(name).map(_.toVector)
    else if name.isEmpty || name == "." || name == ".." then ZIO.succeed(Vector.empty)
    else searchPath.map(_.flatMap(dir => PosixPath.building(dir / name).toOption))

  private def start(spec: ProcessSpec, resolved: os.Path, args: Vector[String]): IO[ProcessError, Process] =
    ZIO
      .attemptBlockingIO(builder(spec, resolved, args).start())
      .mapError(failed(spec))

  // The one mapping of a launch or drain `IOException` to the typed error, so both report the same shape.
  private def failed(spec: ProcessSpec)(error: IOException): ProcessError =
    ProcessError.Failed(spec.program, Diagnostics.describe(error))

  private def builder(spec: ProcessSpec, resolved: os.Path, args: Vector[String]): ProcessBuilder =
    ProcessBuilder((resolved.toString +: args).asJava)
      .redirectInput(redirectInput(spec.stdin))
      .redirectOutput(redirectOutput(spec.stdout))
      .redirectError(redirectError(spec.stderr))

  private def redirectInput(stdin: Stdin): Redirect = stdin match
    case Stdin.Inherit        => Redirect.INHERIT
    case Stdin.FromFile(path) => Redirect.from(path.toIO)

  private def redirectOutput(stdout: Stdout): Redirect = stdout match
    case Stdout.Inherit => Redirect.INHERIT
    case Stdout.Capture => Redirect.PIPE

  private def redirectError(stderr: Stderr): Redirect = stderr match
    case Stderr.Inherit => Redirect.INHERIT
    case Stderr.Discard => Redirect.DISCARD

  // Stdout is drained before waiting so a chatty child can never fill the pipe and deadlock against us. The
  // drain is a classic pipe read, which ignores fiber/thread interruption (a child blocked on its terminal is
  // the case that matters), so it runs on a forked fiber and only the join, a pure ZIO await, is interrupted.
  // `waitFor` does honour `Thread.interrupt()`, so `attemptBlockingInterrupt` (unlike plain
  // `attemptBlockingIO`) makes it return promptly on fiber interruption. Cleaning up the child after an
  // interrupt is `destroyAndReap`'s job, the `acquireReleaseWith` release in `run`.
  private def await(process: Process, spec: ProcessSpec): IO[ProcessError, ProcessResult] =
    drain(process, spec)
      .flatMap(captured =>
        ZIO.attemptBlockingInterrupt(ExitStatus.of(process.waitFor())).orDie.map(ProcessResult(_, captured)),
      )

  private def drain(process: Process, spec: ProcessSpec): IO[ProcessError, String] = spec.stdout match
    case Stdout.Capture => ZIO.uninterruptibleMask: restore =>
        restore(
          ZIO
            .attemptBlockingIO:
              Using.resource(process.getInputStream)(in => String(in.readAllBytes(), StandardCharsets.UTF_8))
            .mapError(failed(spec)),
        ).fork
          .flatMap(fiber => restore(fiber.join).onInterrupt(_ => fiber.interruptFork))
    case Stdout.Inherit => ZIO.succeed("")

  // SIGKILLs a still-running child and its descendants (SIGTERM alone can be ignored) and waits, bounded, for
  // the child to exit before the interruption that triggered this completes. It runs as the
  // `acquireReleaseWith` release, so it is already uninterruptible. Descendants matter because a grandchild
  // (`sh -c 'sleep 60 & …'`) inherits the stdout pipe: left alive it would keep the drain blocked and outlive
  // the interrupt. They are snapshotted before the child dies, since a dead child's children are reparented
  // and vanish from `descendants()`. A bare `destroy()` returns immediately, so the caller (and the process it
  // exits to) could otherwise observe "interrupted" while the child is still alive, sharing the terminal or
  // racing a caller that inspects the destination right after `run` returns. A child that already exited
  // returns at once; see the limit in the class doc.
  private def destroyAndReap(process: Process): UIO[Unit] = ZIO
    .succeed(process.isAlive)
    .flatMap: alive =>
      if !alive then ZIO.unit
      else
        destroyDescendants(process) *>
          ZIO.attemptBlocking(process.destroyForcibly()).ignore *>
          // Best-effort reap: a failed wait must not turn an interrupted run into a defect.
          ZIO.attemptBlocking(process.waitFor(JdkProcessRunner.destroyReapSeconds, TimeUnit.SECONDS)).ignore

  // Best effort: `descendants()` and `destroyForcibly()` may throw `SecurityException` or
  // `UnsupportedOperationException`, and an unkillable descendant must not turn an interrupt into a defect or
  // prevent killing its siblings.
  private def destroyDescendants(process: Process): UIO[Unit] = ZIO
    .attemptBlocking:
      Using.resource(process.descendants()): handles =>
        handles
          .iterator()
          .asScala
          .toVector
          .foreach: handle =>
            val _ = Try(handle.destroyForcibly())
    .ignore

  // A `PATH` search must never resolve a binary relative to the current directory: the resolved binary
  // would then depend on the working directory and be trivially hijackable. An empty entry is exactly that
  // case (`.` to a shell), and so is a bare relative entry (`sub/dir`). Only absolute entries are searched,
  // so a leading/trailing `:` or a `.` on `PATH` can never make this resolve `fc-cache` or any other program to a
  // binary the user did not put there.
  private def searchPath: UIO[Vector[os.Path]] = env
    .variable("PATH")
    .map(
      _.toVector
        .flatMap(_.split(File.pathSeparatorChar).toVector)
        .flatMap(PosixPath.absolute),
    )

  // A name containing a slash is used directly: no `PATH` search, so the relative-resolution guard above
  // does not apply, and a relative name resolves against the working directory because the caller named
  // that path explicitly rather than PATH resolving into it by surprise.
  private def resolveDirect(name: String): UIO[Option[os.Path]] =
    if name.startsWith("/") then ZIO.succeed(PosixPath.absolute(name))
    else env.workingDirectory.option.map(_.flatMap(cwd => PosixPath.building(os.Path(name, cwd)).toOption))

  private def isExecutableFile(path: os.Path): Boolean =
    Files.isRegularFile(path.toNIO) && Files.isExecutable(path.toNIO)

object JdkProcessRunner:
  /** How long `destroyAndReap` waits for a forcibly-destroyed child to exit before giving up on the reap. */
  private val destroyReapSeconds: Long = 2L
