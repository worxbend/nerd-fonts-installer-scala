package io.worxbend.nerdfonts.environment

import io.worxbend.nerdfonts.Diagnostics
import io.worxbend.nerdfonts.fonts.DestinationPath

import java.nio.file.Path

import scala.util.Try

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
    else if raw.startsWith("/") then ZIO.fromEither(absolute(raw))
    else
      env.workingDirectory
        .mapError(PathError.NoWorkingDirectory(_))
        .flatMap(cwd => ZIO.fromEither(resolved(raw, cwd)))

  private def home(env: Environment): IO[PathError, os.Path] = env.homeDirectory.someOrFail(PathError.NoHome)

  // `Path.of(home, rest)` joins and normalises, collapsing `..` segments and doubled separators, so `~//x`
  // and `~/a/../b` resolve to the same places as their already-normalised spellings.
  private def joined(home: os.Path, rest: String, raw: String): Either[PathError, os.Path] =
    Try(os.Path(Path.of(home.toString, rest))).toEither.left.map(invalid(raw, _))

  private def absolute(raw: String): Either[PathError, os.Path] =
    Try(os.Path(raw)).toEither.left.map(invalid(raw, _))

  private def resolved(raw: String, cwd: os.Path): Either[PathError, os.Path] =
    Try(os.Path(raw, cwd)).toEither.left.map(invalid(raw, _))

  private def invalid(raw: String, error: Throwable): PathError =
    PathError.Invalid(raw, Diagnostics.describe(error))

/** Why a destination could not be turned into an absolute path. */
enum PathError:
  /** No home directory could be determined: `$HOME` is unset or empty (a whitespace-only one is `Invalid`). */
  case NoHome
  case NoWorkingDirectory(cause: EnvironmentError)
  case Invalid(path: String, cause: String)

  def render: String = this match
    case NoHome                    => "$HOME is not defined"
    case NoWorkingDirectory(cause) => s"locate current directory: ${cause.render}"
    case Invalid(path, cause)      => s"invalid destination $path: $cause"
