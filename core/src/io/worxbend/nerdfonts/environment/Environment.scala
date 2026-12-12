package io.worxbend.nerdfonts.environment

import io.worxbend.nerdfonts.Diagnostics
import io.worxbend.nerdfonts.TerminalSafe

import java.nio.file.Path

import zio.IO
import zio.UIO
import zio.ZIO

/**
 * The ambient process environment: variables plus the two directories that path expansion and config
 * discovery depend on.
 *
 * Nothing below the composition root reads `sys.env` or `sys.props` directly. Those are global mutable
 * state: code that reads them cannot be tested without mutating the whole JVM, and two such tests cannot run
 * in parallel. Everything that needs the environment receives one of these instead.
 *
 * Every read is a `ZIO` effect, not because a variable lookup itself is slow, but because it is a read of
 * mutable process-wide state (an effect in the same sense a clock read is), and because resolving the
 * working directory is a blocking filesystem query that must run on the blocking pool.
 */
trait Environment:
  /** The value of an environment variable, or `None` when it is not set. */
  def variable(name: String): UIO[Option[String]]

  /** The value of a JVM system property, or `None` when it is not set (e.g. the `java.io.tmpdir` fallback). */
  def property(name: String): UIO[Option[String]]

  /**
   * The current user's home directory. `None` only when `$HOME` is unset or empty. A non-empty value the
   * platform rejects (a whitespace-only `$HOME` included) fails with `PathError.Invalid`, so that cause is
   * not reported as an undefined home.
   */
  def homeDirectory: IO[PathError, Option[os.Path]]

  /** The directory the process was started in; a failure means the working directory cannot be determined. */
  def workingDirectory: IO[EnvironmentError, os.Path]

object Environment:
  /**
   * The real environment of the running process; the only place in the codebase that reads `sys.env` or
   * `sys.props`. `homeDirectory` reads only `$HOME` on Unix, deliberately with no fallback to the JVM's
   * passwd-derived `user.home`, so a process started with `$HOME` unset or empty has no home here either,
   * and `PathExpander`'s `PathError.NoHome` (`$HOME is not defined`) can fire in production instead of being
   * masked by a home derived from the passwd database. A whitespace-only `$HOME` fails as `PathError.Invalid`.
   */
  object System extends Environment:
    def variable(name: String): UIO[Option[String]] = ZIO.succeed(sys.env.get(name))

    def property(name: String): UIO[Option[String]] = ZIO.succeed(sys.props.get(name))

    def homeDirectory: IO[PathError, Option[os.Path]] =
      variable("HOME").flatMap(raw => ZIO.fromEither(homeFrom(raw)))

    def workingDirectory: IO[EnvironmentError, os.Path] = Environment.workingDirectoryFrom(Path.of("."))

  // `toRealPath` throws `IOException` when the directory cannot be resolved. Success still returns
  // `os.pwd`: os-lib captured that path at startup and it does not touch the filesystem. The path is a
  // parameter so a test can fail resolution without unlinking the process working directory.
  private[environment] def workingDirectoryFrom(directory: Path): IO[EnvironmentError, os.Path] = ZIO
    .attemptBlockingIO(directory.toRealPath())
    .mapError(error => EnvironmentError.NoWorkingDirectory(Diagnostics.describe(error)))
    .as(os.pwd)

  // A pure projection of the `$HOME` rule, kept apart from `sys.env` so a test can drive it without
  // mutating global process state. `None` is only unset or empty; `os.Path` rejection keeps its cause.
  private[environment] def homeFrom(home: Option[String]): Either[PathError, Option[os.Path]] =
    home.filter(_.nonEmpty) match
      case None      => Right(None)
      case Some(raw) => PathError.building(raw)(os.Path(raw)).map(Some(_))

  /**
   * A fixed environment, for tests and for any caller that needs expansion to be reproducible. Unless
   * overridden, the home directory is `/home/test`, the working directory is `/workspace`, and no variables
   * or properties are set.
   */
  def fixed(
      variables: Map[String, String] = Map.empty,
      homeDirectory: Option[os.Path] = Some(os.Path("/home/test")),
      workingDirectory: Either[EnvironmentError, os.Path] = Right(os.Path("/workspace")),
      properties: Map[String, String] = Map.empty,
  ): Environment =
    val home    = homeDirectory
    val working = workingDirectory
    new Environment:
      def variable(name: String): UIO[Option[String]]     = ZIO.succeed(variables.get(name))
      def property(name: String): UIO[Option[String]]     = ZIO.succeed(properties.get(name))
      def homeDirectory: IO[PathError, Option[os.Path]]   = ZIO.succeed(home)
      def workingDirectory: IO[EnvironmentError, os.Path] = ZIO.fromEither(working)

  extension (env: Environment)
    /**
     * Returns an environment that answers `homeDirectory` with `result` while forwarding every other read to
     * `env`. Exists because `Environment.fixed` keeps a plain `Option[os.Path]` for compatibility and cannot
     * represent a failing `$HOME` lookup (`PathError`).
     */
    def withHomeDirectory(result: Either[PathError, Option[os.Path]]): Environment = new Environment:
      def variable(name: String): UIO[Option[String]]     = env.variable(name)
      def property(name: String): UIO[Option[String]]     = env.property(name)
      def homeDirectory: IO[PathError, Option[os.Path]]   = ZIO.fromEither(result)
      def workingDirectory: IO[EnvironmentError, os.Path] = env.workingDirectory

/** Why the environment could not answer; the text is the platform's own wording, not a parity target. */
enum EnvironmentError:
  case NoWorkingDirectory(cause: String)

  /**
   * The message form, the platform's message alone with no prefix; `TerminalSafe`-sanitised, like every public
   * error ADT's render (ARCHITECTURE invariant 18).
   */
  def render: String = TerminalSafe.sanitize(message)

  private def message: String = this match
    case NoWorkingDirectory(cause) => cause

  /** [[render]] as the failed `locate current directory: ` step, shared by every error that wraps this one. */
  private[nerdfonts] def renderAsStep: String = s"locate current directory: $render"
