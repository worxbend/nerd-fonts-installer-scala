package io.worxbend.nerdfonts.config

import io.worxbend.nerdfonts.PosixPath

/**
 * Which reader a file gets, decided by its last extension alone, compared case-insensitively. Each case owns
 * the extensions it reads (`.yaml`/`.yml` -> YAML, `.json` -> JSON, `.conf`/`.hocon` -> HOCON), so this enum is
 * the single extension table: [[ConfigLocations.extensions]] is derived from it, and declaration order is probe
 * order. Any other extension — or none — is a hard [[ConfigError.UnsupportedFormat]] rather than a silent guess
 * (§4).
 *
 * JSON is read leniently through Typesafe Config (HOCON is a superset of JSON), so [[Json]] and [[Hocon]]
 * share a provider today. They stay distinct so the extension table reads as written, one case per documented
 * format, and a JSON-specific reader can replace the shared one without touching the table.
 */
private[config] enum ConfigFormat(val extensions: Vector[String]):
  case Yaml  extends ConfigFormat(Vector("yaml", "yml"))
  case Json  extends ConfigFormat(Vector("json"))
  case Hocon extends ConfigFormat(Vector("conf", "hocon"))

private[config] object ConfigFormat:
  // The root has no file name, so it takes the no-extension route instead of `path.last` throwing. A leading
  // dot counts as an extension (`.json` is JSON), unlike `os.Path.ext`; the dot is added only for the error
  // payload.
  def of(path: os.Path): Either[ConfigError, ConfigFormat] =
    val extension = PosixPath.extension(path.lastOpt.getOrElse(""))
    values
      .find(format => extension.exists(format.extensions.contains))
      .toRight(ConfigError.UnsupportedFormat(path, extension.fold("")("." + _)))
