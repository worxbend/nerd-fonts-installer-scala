package io.worxbend.nerdfonts.cli

import io.worxbend.nerdfonts.TerminalSafe
import io.worxbend.nerdfonts.config.ConfigError
import io.worxbend.nerdfonts.config.ConfigLocations
import io.worxbend.nerdfonts.environment.PathError
import io.worxbend.nerdfonts.install.InstallError
import io.worxbend.nerdfonts.releases.ReleaseError

import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * Why a run did not reach a successful outcome. Every case renders exactly one stderr line, and this is the
 * only place the top-level prefixes (`load config <path>: `, `load discovered config <path>: `,
 * `install fonts: `) are added. The nested error ADTs render the wording for their own step and may carry that
 * step's prefix (`open <path>: `, `list Nerd Fonts releases: `), so the same `ConfigError` reads differently
 * depending on how the file was chosen.
 */
enum AppFailure:
  /** An explicit `--config` or `$NERD_FONTS_INSTALLER_CONFIG` file failed; `path` is the text as given. */
  case Config(cause: ConfigError, path: String)
  case DiscoveredConfig(cause: ConfigError)

  /** No config anywhere; `candidates` is what discovery searched, possibly empty. */
  case NoConfig(candidates: Vector[os.Path])
  case Release(cause: ReleaseError)
  case Destination(cause: PathError)
  case Install(cause: InstallError)
  case Interrupted(phase: InterruptPhase)

  /**
   * One stderr line. The whole message is `TerminalSafe`-sanitised (control characters become `?`) because a
   * library caller of `Application.run` may print it; `Cli`'s final-line sanitise stays as defence in depth.
   */
  def render: String = TerminalSafe.sanitize(message)

  private def message: String = this match
    case Config(cause, path)                       => s"load config $path: ${AppFailure.renderAsTyped(cause, path)}"
    case DiscoveredConfig(cause)                   => AppFailure.renderDiscovered(cause)
    case NoConfig(candidates)                      => AppFailure.renderNoConfig(candidates)
    case Release(cause)                            => cause.render
    case Destination(cause)                        => s"${AppFailure.installPrefix}${cause.render}"
    case Install(cause)                            => s"${AppFailure.installPrefix}${cause.render}"
    case Interrupted(InterruptPhase.Install)       => s"${AppFailure.installPrefix}interrupted"
    case Interrupted(InterruptPhase.BeforeInstall) => "interrupted"

object AppFailure:
  /**
   * The fixed opening of both no-config messages (`renderNoConfig`). The exit code comes from the `NoConfig`
   * case in `ExitCode.of`, not from this text.
   */
  val noConfigFound: String = "no config found"

  /** Everything that fails inside the install step is reported under the `install fonts: ` prefix. */
  val installPrefix: String = "install fonts: "

  private def renderNoConfig(candidates: Vector[os.Path]): String =
    val variable = ConfigLocations.configVariable
    if candidates.isEmpty then s"$noConfigFound; pass --config or set $variable"
    else s"$noConfigFound; pass --config, set $variable, or create one of: ${candidates.mkString(", ")}"

  // A missing working directory has no candidate path to name, so that error is returned unwrapped.
  private def renderDiscovered(cause: ConfigError): String = cause.configPath match
    case Some(path) => s"load discovered config $path: ${cause.render}"
    case None       => cause.render

  // Serves only the explicit `--config`/`$NERD_FONTS_INSTALLER_CONFIG` case. `ConfigError` always spells
  // the path as the absolute `os.Path` the loader had to read the file with; an explicit value is echoed as
  // typed everywhere else in the message, so the same absolute spelling is substituted back to `raw` here (the
  // loader absolutises the path, so the inner error would otherwise disagree with the raw spelling the outer
  // wrap shows). It reads `renderUnsanitised` so a `Parse` message that echoes a path with control characters
  // still matches; `render` sanitises the message after the substitution. `Invalid` carries no path in its
  // message (only the validation error), so nothing is substituted there.
  private def renderAsTyped(cause: ConfigError, raw: String): String = cause match
    case ConfigError.Invalid(_, _) => cause.render
    case _                         => cause.configPath.fold(cause.render): path =>
        val rendered = cause.renderUnsanitised
        if path == os.root then rendered.replaceFirst(Pattern.quote("/"), Matcher.quoteReplacement(raw))
        else rendered.replace(path.toString, raw)

/**
 * Where an interrupt landed. A SIGINT during the install is reported with the `install fonts: ` prefix, and
 * anywhere else without the prefix; the exit code is 1 either way.
 */
enum InterruptPhase:
  case Install, BeforeInstall
