package io.worxbend.nerdfonts.process

import io.worxbend.nerdfonts.TerminalSafe

import zio.IO
import zio.UIO

/**
 * The one way this application starts a subprocess (such as `fc-cache`). Everything goes through an argv
 * vector, never a shell, so a destination path containing `$` or a space cannot become shell syntax.
 */
trait ProcessRunner:
  /**
   * Runs `spec.command` as an argv vector, never through a shell, with the program resolved through
   * [[lookPath]]. An unresolvable program is `ProcessError.NotFound(program)`; an empty command or a launch
   * failure is `ProcessError.Failed`. A non-zero exit is a successful [[ProcessResult]], not an error.
   * Interrupting `run` destroys the child and the descendants still attached to it, and reaps the child with a
   * bounded wait, before the interruption completes (SPEC §6.8).
   */
  def run(spec: ProcessSpec): IO[ProcessError, ProcessResult]

  /** Where `name` would resolve on `PATH`, or `None` when it is not installed. */
  def lookPath(name: String): UIO[Option[os.Path]]

/**
 * What to run and how its three streams are wired. The defaults inherit the parent's streams, which is
 * what lets `fc-cache` print straight to the user's terminal.
 */
final case class ProcessSpec(
    command: Vector[String],
    stdin: Stdin = Stdin.Inherit,
    stdout: Stdout = Stdout.Inherit,
    stderr: Stderr = Stderr.Inherit,
):
  /** The program name for messages; empty when the spec is (mis)constructed without one. */
  def program: String = command.headOption.getOrElse("")

/** Where a child's stdin comes from; `FromFile` redirects the child's stdin from a file (for example `/dev/tty`). */
enum Stdin:
  case Inherit
  case FromFile(path: os.Path)

/** Whether a child's stdout is shown to the user or captured into `ProcessResult.stdout`. */
enum Stdout:
  case Inherit, Capture

/** Whether a child's stderr is shown to the user or dropped. */
enum Stderr:
  case Inherit, Discard

/** How a finished child ended; `stdout` is empty unless the spec asked to capture it. */
final case class ProcessResult(exit: ExitStatus, stdout: String)

/** A child's exit code, rendered as `exit status N` in messages. */
opaque type ExitStatus = Int

object ExitStatus:
  /** The conventional success code, `0`. */
  val success: ExitStatus = 0

  /** Wraps a raw child exit code as reported by the OS; no range check. */
  def of(code: Int): ExitStatus = code

  extension (status: ExitStatus)
    /** The raw exit code. */
    def code: Int = status

    /** Whether the child exited with `0`. */
    def isSuccess: Boolean = status == success

    /** The message form, `exit status N`. */
    def render: String = s"exit status $status"

/** Why a child could not be run at all; a non-zero exit is a `ProcessResult`, not an error. */
enum ProcessError:
  case NotFound(command: String)
  case Failed(command: String, cause: String)

  /**
   * The message form, `<program>: <cause>`; `TerminalSafe`-sanitised, like every public error ADT's render
   * (ARCHITECTURE invariant 18): the program name and the platform cause are not trusted text.
   */
  def render: String = TerminalSafe.sanitize(message)

  private def message: String = this match
    case NotFound("")           => "executable file not found in PATH"
    case NotFound(command)      => s"$command: executable file not found in PATH"
    case Failed("", cause)      => cause
    case Failed(command, cause) => s"$command: $cause"
