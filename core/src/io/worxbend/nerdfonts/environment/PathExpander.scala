package io.worxbend.nerdfonts.environment

import io.worxbend.nerdfonts.Diagnostics
import io.worxbend.nerdfonts.PosixPath
import io.worxbend.nerdfonts.TerminalSafe
import io.worxbend.nerdfonts.fonts.DestinationPath

import java.nio.file.Path

import zio.IO
import zio.ZIO

/**
 * Turns the configured destination into an absolute path with a small, fixed set of expansion rules.
 *
 * Only a bare `~` and a leading `~/` are expanded. `~user`, an embedded `~` and everything else are taken
 * literally, because guessing at other users' homes would make the same config file mean different things
 * on different machines. Relative paths resolve against the working directory, which is what the operating
 * system would do with them anyway.
 */
object PathExpander:
  private val tildePrefix = "~/"

  /**
   * The absolute path `path` names under `env`:
   *   - a bare `~` is the home directory; `~/rest` is `rest` joined to it and normalised (`..` and doubled
   *     separators collapse). Either fails with `PathError.NoHome` when `env` has no home, or with whatever
   *     `PathError` its `homeDirectory` reports;
   *   - a path starting with `/` is taken as it is;
   *   - anything else, `~user` and an embedded `~` included, resolves against the working directory, failing
   *     with `PathError.NoWorkingDirectory` when that cannot be determined.
   *
   * A result the platform rejects as a path fails with `PathError.Invalid`, carrying the raw text.
   */
  def expand(path: DestinationPath, env: Environment): IO[PathError, os.Path] =
    val raw = path.value
    if raw == "~" then home(env)
    else if raw.startsWith(tildePrefix) then
      home(env).flatMap(h => ZIO.fromEither(joined(h, raw.drop(tildePrefix.length), raw)))
    else if raw.startsWith("/") then ZIO.fromEither(PathError.building(raw)(os.Path(raw)))
    else
      env.workingDirectory
        .mapError(PathError.NoWorkingDirectory(_))
        .flatMap(cwd => ZIO.fromEither(PathError.building(raw)(os.Path(raw, cwd))))

  private def home(env: Environment): IO[PathError, os.Path] = env.homeDirectory.someOrFail(PathError.NoHome)

  // `Path.of(home, rest)` joins and collapses doubled separators; `os.Path` then normalises `..` segments,
  // so `~//x` and `~/a/../b` resolve to the same places as their normalised spellings. A rest whose `..`
  // segments would climb above the root is rejected by os-lib's outside-root check, as `PathError.Invalid`.
  private def joined(home: os.Path, rest: String, raw: String): Either[PathError, os.Path] =
    PathError.building(raw)(os.Path(Path.of(home.toString, rest)))

/** Why a destination could not be turned into an absolute path. */
enum PathError:
  /** No home directory could be determined: `$HOME` is unset or empty (a whitespace-only one is `Invalid`). */
  case NoHome
  case NoWorkingDirectory(cause: EnvironmentError)

  /**
   * A path the platform rejects, carrying the raw text. Besides a destination, it carries a rejected
   * non-empty `$HOME` from `Environment.homeDirectory`, and then renders
   * `invalid destination <$HOME value>: <cause>`.
   */
  case Invalid(path: String, cause: String)

  /**
   * The failure, without a prefix: the CLI adds `install fonts: `. The whole message is
   * `TerminalSafe`-sanitised: `Invalid` echoes the raw destination and `NoWorkingDirectory` a platform message.
   * `PathError` is public and a library caller may print `render` directly, so this holds as well as on `Cli`'s
   * final line (ARCHITECTURE invariant 18, defence in depth).
   */
  def render: String = TerminalSafe.sanitize(message)

  private def message: String = this match
    case NoHome                    => "$HOME is not defined"
    case NoWorkingDirectory(cause) => cause.renderAsStep
    case Invalid(path, cause)      => s"invalid destination $path: $cause"

object PathError:
  /** Builds a path, mapping a platform rejection to `PathError.Invalid` carrying the raw text. */
  private[environment] def building(raw: String)(build: => os.Path): Either[PathError, os.Path] =
    PosixPath.building(build).left.map(error => PathError.Invalid(raw, Diagnostics.describe(error)))
