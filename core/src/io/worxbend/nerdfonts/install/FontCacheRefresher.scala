package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.process.ExitStatus
import io.worxbend.nerdfonts.process.ProcessError
import io.worxbend.nerdfonts.process.ProcessRunner
import io.worxbend.nerdfonts.process.ProcessSpec

import zio.IO
import zio.UIO
import zio.ZIO

/**
 * The font cache as a port, so the engine can be tested without `fc-cache` and so the "not installed" case
 * is a value the engine turns into a warning rather than a failure (availability is checked before running).
 */
trait FontCacheRefresher:
  /** Checked before [[refresh]]; the engine turns `Unavailable` into a warning, not a failure. */
  def availability: UIO[FontCacheAvailability]

  /**
   * Rebuilds the cache for `root`. A non-zero exit is `FontCacheError.Exit`, a launch failure is
   * `FontCacheError.Launch`; an interrupt must not leave the process running.
   */
  def refresh(root: os.Path): IO[FontCacheError, Unit]

/** Whether `fc-cache` can be run at all; a two-case enum so the engine cannot misread a bare flag. */
enum FontCacheAvailability:
  case Available, Unavailable

/** Why `fc-cache` did not refresh the cache; rendered after the engine's `run fc-cache for <root>: ` prefix. */
enum FontCacheError:
  case Launch(cause: ProcessError)
  case Exit(status: ExitStatus)

  /**
   * The message form after the `run fc-cache for <root>: ` prefix, which the engine adds, not this method;
   * `TerminalSafe`-sanitised through its parts (`ProcessError.render`, `ExitStatus.render`), like every public
   * error ADT's render (ARCHITECTURE invariant 18).
   */
  def render: String = this match
    case Launch(cause) => cause.render
    case Exit(status)  => status.render

/**
 * The production refresher: `fc-cache -f <root>` through the `ProcessRunner` port with every stream
 * inherited, so its output reaches the user's terminal directly.
 */
final class FcCacheRefresher(processes: ProcessRunner) extends FontCacheRefresher:
  def availability: UIO[FontCacheAvailability] = processes
    .lookPath(FcCacheRefresher.program)
    .map(resolved =>
      if resolved.isDefined then FontCacheAvailability.Available else FontCacheAvailability.Unavailable,
    )

  def refresh(root: os.Path): IO[FontCacheError, Unit] = processes
    .run(ProcessSpec(Vector(FcCacheRefresher.program, "-f", root.toString)))
    .mapError(FontCacheError.Launch(_))
    .flatMap(result => if result.exit.isSuccess then ZIO.unit else ZIO.fail(FontCacheError.Exit(result.exit)))

object FcCacheRefresher:
  /** The executable looked up on `PATH` and run as `fc-cache -f <root>`. */
  val program: String = "fc-cache"
