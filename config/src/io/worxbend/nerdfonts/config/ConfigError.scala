package io.worxbend.nerdfonts.config

import io.worxbend.nerdfonts.Quoting
import io.worxbend.nerdfonts.TerminalSafe
import io.worxbend.nerdfonts.environment.EnvironmentError
import io.worxbend.nerdfonts.fonts.ConfigValidationError

import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * Why a configuration file could not become an `InstallConfig`.
 *
 * `render` yields the step wording, including its own `open/read/parse <path>: ` step prefix, and the CLI adds
 * the outer `load config <path>: ` or `load discovered config <path>: ` prefix depending on how the path was
 * chosen, so one error type serves both routes.
 *
 * `NotFound` is kept apart from `Unreadable` because discovery skips the former (and an `Unreadable` under a
 * non-directory parent, which cannot exist); a candidate that exists but cannot be read or parsed is fatal,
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

  /**
   * The failure with its own step prefix (`open <path>: `, `read <path>: `, `parse <path>: `,
   * `locate current directory: `, or `<path>: ` for an unsupported extension; none for `Invalid`) but without
   * the CLI's outer `load config <path>: ` or `load discovered config <path>: ` prefix.
   * The whole line is `TerminalSafe`-sanitised: a path, an I/O cause or a `Parse` message can carry file
   * bytes.
   */
  def render: String = TerminalSafe.sanitize(message)

  /**
   * `render` without sanitising and with the absolute path substituted back to the caller's raw spelling
   * (`--config` or `$NERD_FONTS_INSTALLER_CONFIG`). A provider message can embed the origin path, which
   * sanitising first would stop matching when the path holds control characters; the caller must sanitise the
   * final line itself. `Invalid` and `NoWorkingDirectory` carry no config path in their message, so they are
   * returned unchanged.
   */
  private[nerdfonts] def renderUnsanitisedAs(raw: String): String = this match
    case Invalid(_, _) | NoWorkingDirectory(_) => message
    case NotFound(path)                        => replacePath(path, raw)
    case Unreadable(path, _)                   => replacePath(path, raw)
    case Parse(path, _)                        => replacePath(path, raw)
    case UnsupportedFormat(path, _)            => replacePath(path, raw)

  private def replacePath(path: os.Path, raw: String): String =
    if path == os.root then message.replaceFirst(Pattern.quote("/"), Matcher.quoteReplacement(raw))
    else message.replace(path.toString, raw)

  private def message: String = this match
    case NotFound(path)               => s"open $path: no such file or directory"
    case Unreadable(path, cause)      => s"read $path: $cause"
    case Parse(path, detail)          => s"parse $path: $detail"
    case UnsupportedFormat(path, "")  => s"$path: config file has no extension"
    case UnsupportedFormat(path, ext) => s"$path: unsupported config extension ${Quoting.quote(ext)}"
    case Invalid(_, cause)            => cause.render
    case NoWorkingDirectory(cause)    => cause.renderAsStep
