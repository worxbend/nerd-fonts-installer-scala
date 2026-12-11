package io.worxbend.nerdfonts.config

import io.worxbend.nerdfonts.Diagnostics
import io.worxbend.nerdfonts.fonts.InstallConfig

import java.nio.file.NoSuchFileException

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
  // `ParserException`, HOCON/JSON -> Typesafe `ConfigException.Parse`, deep nesting -> `NestedTooDeeply`,
  // expansion -> `ExpandsTooLarge`), before `load` runs, so provider construction is wrapped in
  // `ZIO.attempt`; or a value will not fit the schema, which `load` reports as a `Config.Error`. Both collapse
  // to a single `Parse` line.
  private def decode(path: os.Path, format: ConfigFormat, text: String): IO[ConfigError, ConfigDocument] =
    provider(format, text)
      .mapError(throwable => ConfigError.Parse(path, firstLine(throwable.getMessage)))
      .flatMap(_.load(ConfigDto.config).mapError(error => ConfigError.Parse(path, renderError(error))))
      .map(_.toDocument)

  private def provider(format: ConfigFormat, text: String): IO[Throwable, ConfigProvider] = ZIO.attempt(
    boundedByResources(
      format match
        case ConfigFormat.Yaml                      => YamlConfigProvider.fromYamlString(text)
        case ConfigFormat.Json | ConfigFormat.Hocon =>
          TypesafeConfigProvider.fromTypesafeConfig(HardenedHocon.parse(text)),
    ),
  )

  // Neither snakeyaml-engine nor Typesafe Config bounds nesting depth (both recurse once per level) or
  // expansion size (HOCON resolves every substitution eagerly, YAML flattens every alias). ZIO treats
  // `StackOverflowError` and `OutOfMemoryError` as fatal, so a small hostile file discovered in an untrusted
  // working directory would crash the process. The failing allocation belongs to this thunk and is
  // unreachable once it unwinds, so translating either error here is safe; everything else propagates
  // unchanged.
  private[config] def boundedByResources(build: => ConfigProvider): ConfigProvider =
    try build
    catch
      case _: StackOverflowError => throw NestedTooDeeply()
      case _: OutOfMemoryError   => throw ExpandsTooLarge()

  final private class NestedTooDeeply extends RuntimeException("configuration is nested too deeply")

  final private class ExpandsTooLarge extends RuntimeException("configuration expands too large")

  private def firstLine(message: String): String = Option(message)
    .map(_.linesIterator)
    .filter(_.hasNext)
    .map(_.next().trim)
    .filter(_.nonEmpty)
    .getOrElse("invalid configuration")

  // A raw `Config.Error.toString` embeds a ZIO fiber stack trace, so the ADT is folded by hand into one line,
  // dropping the ` at '...'` suffix when the path is empty.
  private def renderError(error: Config.Error): String =
    def at(path: Chunk[String], message: String): String =
      if path.isEmpty then message else s"$message at '${path.mkString(".")}'"
    def lines(error: Config.Error): List[String]         = error match
      case Config.Error.MissingData(path, message)          => List(at(path, message))
      case Config.Error.InvalidData(path, message)          => List(at(path, message))
      case Config.Error.SourceUnavailable(path, message, _) => List(at(path, message))
      case Config.Error.Unsupported(path, message)          => List(at(path, message))
      case Config.Error.And(left, right)                    => lines(left) ++ lines(right)
      case Config.Error.Or(left, right)                     => lines(left) ++ lines(right)
    lines(error).distinct.mkString("; ")
