package io.worxbend.nerdfonts.config

import java.util.Optional

import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.env.EnvConfig
import org.snakeyaml.engine.v2.exceptions.YamlEngineException
import zio.ConfigProvider
import zio.config.yaml.YamlConfigProvider

/**
 * The one place YAML text becomes a zio-config provider, and the owner of its hardening.
 *
 * A discovered file may come from an untrusted working directory, so it must not read the process environment.
 * zio-config's loader resolves a plain `${NAME}` scalar against it and offers no public way to swap its
 * snakeyaml-engine settings, so the text is first loaded with settings that reject every substitution. That
 * pass uses the same resolver and constructors as zio-config's, so text it accepts holds no substitution for
 * the second pass to resolve. Every other snakeyaml-engine default stays as it is: the alias cap for
 * collections, the code-point limit, and recursive keys disallowed. snakeyaml-engine has no nesting-depth
 * limit; `ConfigLoader.boundedByResources` turns a stack overflow into `ConfigError.Parse`.
 */
private[config] object HardenedYaml:
  // `LoadSettings` is immutable and shared; `Load` is not thread-safe, so each call builds its own.
  private val settings: LoadSettings = LoadSettings.builder().setEnvConfig(Optional.of(RejectingEnv)).build()

  /**
   * Builds the provider for `text`. Throws on malformed text or an environment substitution; the caller maps
   * that to `ConfigError.Parse`.
   */
  def provider(text: String): ConfigProvider =
    val _ = Load(settings).loadFromString(text)
    YamlConfigProvider.fromYamlString(text)

  // snakeyaml-engine treats `${NAME}` as a substitution only when an `EnvConfig` is set (without one it stays a
  // plain string), so this one must be set. It throws snakeyaml-engine's own exception, which the constructor
  // passes through unwrapped: every substitution becomes an error and the value looked up is never used.
  private object RejectingEnv extends EnvConfig:
    override def getValueFor(
        name: String,
        separator: String,
        value: String,
        environment: String,
    ): Optional[String] = throw YamlEngineException("environment substitution is not supported")
