package io.worxbend.nerdfonts.config

import java.io.File
import java.net.URL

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
import zio.ConfigProvider
import zio.config.typesafe.TypesafeConfigProvider

/**
 * The one place HOCON/JSON text becomes a Typesafe `ConfigProvider`, and the owner of its hardening.
 *
 * A discovered file may come from an untrusted working directory, so it must not reach beyond its own text:
 * every include form is rejected (an `include url(...)` would bypass the hardened HTTP client) and
 * substitutions resolve against the file only, never the process environment.
 */
private[config] object HardenedHocon:
  /**
   * Parses and resolves `text` into a zio-config `ConfigProvider`. Throws Typesafe's `ConfigException` on
   * malformed text, a rejected include or an unresolvable substitution; the caller maps that to
   * `ConfigError.Parse`.
   */
  def provider(text: String): ConfigProvider = TypesafeConfigProvider.fromTypesafeConfig(parse(text))

  private def parse(text: String): TypesafeConfig = ConfigFactory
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
