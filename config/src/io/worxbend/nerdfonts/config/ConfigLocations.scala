package io.worxbend.nerdfonts.config

import io.worxbend.nerdfonts.PosixPath
import io.worxbend.nerdfonts.environment.Environment

import java.nio.file.Path

import zio.IO
import zio.UIO
import zio.ZIO

/**
 * The ordered, de-duplicated list of places a config file is looked for (§4): the working directory first, then
 * the user's config home (`$XDG_CONFIG_HOME` when absolute, else `~/.config`), each with the flat
 * `nerd-fonts-installer.<ext>` files before the `nerd-fonts-installer/config.<ext>` directory shape.
 *
 * The same list feeds discovery and the "no config found" hint, so the hint never names a place discovery does
 * not search. A missing home directory silently drops the config-home half rather than failing discovery;
 * a missing working directory is an error, because the first half cannot be built without it.
 */
object ConfigLocations:
  /** The base name every candidate is derived from; also the directory name of the second shape. */
  val appName: String = "nerd-fonts-installer"

  /**
   * Extensions in probe order (`yaml`, `yml`, `json`, `conf`, `hocon`); `.conf` and `.hocon` are decoded as
   * HOCON. Derived from the loader's format table, so discovery never probes an extension the loader cannot
   * read.
   */
  val extensions: Vector[String] = ConfigFormat.values.toVector.flatMap(_.extensions)

  /** The variable that names an explicit config file, checked by the CLI between `--config` and discovery. */
  val configVariable: String = "NERD_FONTS_INSTALLER_CONFIG"

  private val xdgConfigHomeVariable = "XDG_CONFIG_HOME"

  /**
   * The candidate list for `env`. Fails only with [[ConfigError.NoWorkingDirectory]]; a missing or invalid home
   * directory (with no absolute `$XDG_CONFIG_HOME`) silently omits the config-home candidates (SPEC §4).
   */
  def candidates(env: Environment): IO[ConfigError, Vector[os.Path]] =
    for
      cwd  <- env.workingDirectory.mapError(ConfigError.NoWorkingDirectory(_))
      home <- configHome(env)
    yield (shapes(cwd) ++ home.toVector.flatMap(shapes)).distinct

  /**
   * Resolves an explicit (`--config` or `$NERD_FONTS_INSTALLER_CONFIG`) path to the absolute path the loader
   * needs, against the working directory when it is relative; the caller keeps the raw text for its message.
   *
   * An absolute path needs no working directory, so its absence only fails a relative one. `Path.of` can still
   * throw `InvalidPathException`: under a non-UTF-8 `sun.jnu.encoding` (`LANG=C`) a non-ASCII argument decodes
   * to unmappable text, and that surfaces as a defect in the returned effect. An empty `raw` would resolve to the
   * working directory itself, which must not be opened as a file: reporting `NotFound(cwd)` directly gives the
   * expected `no such file or directory` instead of a different error shape (`Is a directory`).
   */
  def resolveExplicit(raw: String, env: Environment): IO[ConfigError, os.Path] = ZIO.suspendSucceed:
    val path = Path.of(raw)
    if path.isAbsolute then ZIO.succeed(PosixPath.lexicallyAbsolute(path))
    else
      env.workingDirectory
        .mapError(ConfigError.NoWorkingDirectory(_))
        .flatMap: cwd =>
          if raw.isEmpty then ZIO.fail(ConfigError.NotFound(cwd))
          else ZIO.succeed(PosixPath.lexicallyAbsolute(cwd.toNIO.resolve(path)))

  private def shapes(base: os.Path): Vector[os.Path] =
    extensions.map(extension => base / s"$appName.$extension") ++
      extensions.map(extension => base / appName / s"config.$extension")

  private def configHome(env: Environment): UIO[Option[os.Path]] = absoluteXdgConfigHome(env).flatMap:
    case some @ Some(_) => ZIO.succeed(some)
    // Discovery omits an unresolvable home (SPEC §4). A rejected `$HOME` is that omission, not a
    // discovery failure; path expansion still reports `PathError.Invalid`.
    case None           => env.homeDirectory.orElseSucceed(None).map(_.map(_ / ".config"))

  // `$XDG_CONFIG_HOME` is honoured only when it is absolute; a relative or unset value is ignored and falls
  // back to `~/.config` rather than being resolved against the working directory.
  private def absoluteXdgConfigHome(env: Environment): UIO[Option[os.Path]] = env
    .variable(xdgConfigHomeVariable)
    .map(_.flatMap(PosixPath.absolute))
