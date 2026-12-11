package io.worxbend.nerdfonts.config

import io.worxbend.nerdfonts.Quoting
import io.worxbend.nerdfonts.TerminalSafe
import io.worxbend.nerdfonts.environment.EnvironmentError
import io.worxbend.nerdfonts.fonts.ConfigValidationError

/**
 * Why a configuration file could not become an `InstallConfig`.
 *
 * `render` yields the step wording, including its own `open/read/parse <path>: ` step prefix, and the CLI adds
 * the outer `load config <path>: ` or `load discovered config <path>: ` prefix depending on how the path was
 * chosen, so one error type serves both routes.
 * `NotFound` is kept apart from `Unreadable` because discovery skips the former (and an `Unreadable` under a
 * regular-file parent, which cannot exist); a candidate that exists but cannot be read or parsed is fatal,
 * since it is almost certainly the file the user meant.
 *
 * zio-config accepts unknown keys and coerces scalars, so `Parse` is either a provider syntax error or a value
 * that does not fit the schema, folded to one line.
 */
enum ConfigError:
  case NotFound(path: os.Path)
  case Unreadable(path: os.Path, cause: String)
  case Parse(path: os.Path, message: String)
  case UnsupportedFormat(path: os.Path, extension: String)
  case Invalid(path: os.Path, cause: ConfigValidationError)
  case NoWorkingDirectory(cause: EnvironmentError)

  /**
   * The config file this error is about; `None` only when no candidate could be built. Named apart from the
   * cases' own `path` field, which a member of the same name would clash with.
   */
  def configPath: Option[os.Path] = this match
    case NotFound(path)             => Some(path)
    case Unreadable(path, _)        => Some(path)
    case Parse(path, _)             => Some(path)
    case UnsupportedFormat(path, _) => Some(path)
    case Invalid(path, _)           => Some(path)
    case NoWorkingDirectory(_)      => None

  // A `Parse` provider message can echo config-file values verbatim. `ConfigError` is public and a library
  // caller may print `render` directly, so that message is sanitised here as well as on `Cli`'s final line
  // (ARCHITECTURE invariant 18, defence in depth). The path is left alone so `renderUnsanitised` callers can
  // still substitute it.
  def render: String = renderWith(TerminalSafe.sanitize)

  /**
   * `render` without sanitising the `Parse` message, for `AppFailure`'s path substitution: a provider message
   * can embed the origin path, which sanitising first would stop matching when the path holds control
   * characters. The caller must sanitise the final line itself.
   */
  private[nerdfonts] def renderUnsanitised: String = renderWith(identity)

  private def renderWith(parseMessage: String => String): String = this match
    case NotFound(path)               => s"open $path: no such file or directory"
    case Unreadable(path, cause)      => s"read $path: $cause"
    case Parse(path, message)         => s"parse $path: ${parseMessage(message)}"
    case UnsupportedFormat(path, "")  => s"$path: config file has no extension"
    case UnsupportedFormat(path, ext) => s"$path: unsupported config extension ${Quoting.quote(ext)}"
    case Invalid(_, cause)            => cause.render
    case NoWorkingDirectory(cause)    => cause.renderAsStep
