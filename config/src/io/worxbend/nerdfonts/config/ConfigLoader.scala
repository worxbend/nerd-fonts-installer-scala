package io.worxbend.nerdfonts.config

import io.worxbend.nerdfonts.Diagnostics
import io.worxbend.nerdfonts.fonts.InstallConfig

import java.io.File
import java.net.URL
import java.nio.file.NoSuchFileException

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigException
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigIncludeContext
import com.typesafe.config.ConfigIncluder
import com.typesafe.config.ConfigIncluderClasspath
import com.typesafe.config.ConfigIncluderFile
import com.typesafe.config.ConfigIncluderURL
import com.typesafe.config.ConfigObject
import com.typesafe.config.ConfigParseOptions
import com.typesafe.config.ConfigResolveOptions
import zio.Chunk
import zio.Config
import zio.ConfigProvider
import zio.IO
import zio.ZIO
import zio.config.typesafe.TypesafeConfigProvider
import zio.config.yaml.YamlConfigProvider

/**
 * Turns a config file path into a validated `InstallConfig`: pick the format by extension, read the bytes,
 * hand them to the matching zio-config provider, apply the defaults and validate.
 *
 * This is the only place the steps meet, so the explicit `--config`, the environment variable and every
 * discovered candidate load by the same rules; discovery relies on `NotFound` staying distinguishable from
 * every other failure.
 */
object ConfigLoader:
  /**
   * Loads and validates the config file at `path`. The steps run in order and the first failure wins:
   *   - `UnsupportedFormat` when the extension is not a supported one; checked before the file is opened,
   *     so a missing file with an unsupported extension reports this, not `NotFound`;
   *   - `NotFound` when the file does not exist;
   *   - `Unreadable` for any other I/O failure while reading it;
   *   - `Parse` when the text is malformed or a value does not fit the schema;
   *   - `Invalid` when the decoded document breaks a validation rule (§4).
   *
   * Which of these discovery may skip is decided by `ConfigDiscovery` (`NotFound`, and an `Unreadable` under a
   * regular-file parent); every case stays distinguishable so it can.
   */
  def load(path: os.Path): IO[ConfigError, InstallConfig] =
    for
      format   <- ZIO.fromEither(ConfigFormat.of(path))
      text     <- read(path)
      document <- decode(path, format, text)
      config   <- ZIO.fromEither(document.validated.left.map(ConfigError.Invalid(path, _)))
    yield config

  private def read(path: os.Path): IO[ConfigError, String] = ZIO
    .attemptBlockingIO(os.read(path))
    .mapError:
      case _: NoSuchFileException => ConfigError.NotFound(path)
      case error                  => ConfigError.Unreadable(path, Diagnostics.describe(error))

  // A malformed file fails one of two ways: the provider throws while parsing (YAML -> snakeyaml's
  // `ParserException`, HOCON/JSON -> Typesafe `ConfigException.Parse`), before `load` runs, so provider
  // construction is wrapped in `ZIO.attempt`; or a value will not fit the schema, which `load` reports as a
  // `Config.Error`. Both collapse to a single `Parse` line.
  private def decode(path: os.Path, format: ConfigFormat, text: String): IO[ConfigError, ConfigDocument] =
    provider(format, text)
      .mapError(throwable => ConfigError.Parse(path, firstLine(throwable.getMessage)))
      .flatMap(_.load(ConfigDto.config).mapError(error => ConfigError.Parse(path, renderError(error))))
      .map(_.toDocument)

  private def provider(format: ConfigFormat, text: String): IO[Throwable, ConfigProvider] = ZIO.attempt(
    format match
      case ConfigFormat.Yaml                      => YamlConfigProvider.fromYamlString(text)
      case ConfigFormat.Json | ConfigFormat.Hocon =>
        TypesafeConfigProvider.fromTypesafeConfig(parseHocon(text)),
  )

  // A discovered file may come from an untrusted working directory, so it must not reach beyond its own text:
  // every include form is rejected (an `include url(...)` would bypass the hardened HTTP client) and
  // substitutions resolve against the file only, never the process environment.
  private def parseHocon(text: String): TypesafeConfig = ConfigFactory
    .parseString(text, ConfigParseOptions.defaults().setIncluder(RejectingIncluder))
    .resolve(ConfigResolveOptions.defaults().setUseSystemEnvironment(false))

  // Typesafe Config falls back to its default includer for any `file(...)`/`url(...)`/`classpath(...)` form the
  // includer does not implement itself, so all three are implemented here and every one throws.
  private object RejectingIncluder
      extends ConfigIncluder,
        ConfigIncluderFile,
        ConfigIncluderURL,
        ConfigIncluderClasspath:
    override def withFallback(fallback: ConfigIncluder): ConfigIncluder                      = this
    override def include(context: ConfigIncludeContext, what: String): ConfigObject          = reject()
    override def includeFile(context: ConfigIncludeContext, what: File): ConfigObject        = reject()
    override def includeURL(context: ConfigIncludeContext, what: URL): ConfigObject          = reject()
    override def includeResources(context: ConfigIncludeContext, what: String): ConfigObject = reject()

    private def reject(): Nothing = throw ConfigException.BadValue("include", "include is not supported")

  private def firstLine(message: String): String = Option(message)
    .map(_.linesIterator)
    .filter(_.hasNext)
    .map(_.next().trim)
    .filter(_.nonEmpty)
    .getOrElse("invalid configuration")

  // A raw `Config.Error.toString` embeds a ZIO fiber stack trace, so the ADT is folded by hand into one line,
  // dropping the ` at '...'` suffix when the path is empty.
  private def renderError(err: Config.Error): String =
    def at(path: Chunk[String], message: String): String =
      if path.isEmpty then message else s"$message at '${path.mkString(".")}'"
    def render(e: Config.Error): List[String]            = e match
      case Config.Error.MissingData(p, m)          => List(at(p, m))
      case Config.Error.InvalidData(p, m)          => List(at(p, m))
      case Config.Error.SourceUnavailable(p, m, _) => List(at(p, m))
      case Config.Error.Unsupported(p, m)          => List(at(p, m))
      case Config.Error.And(l, r)                  => render(l) ++ render(r)
      case Config.Error.Or(l, r)                   => render(l) ++ render(r)
    render(err).distinct.mkString("; ")
