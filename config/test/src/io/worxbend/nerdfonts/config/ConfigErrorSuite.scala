package io.worxbend.nerdfonts.config

import io.worxbend.nerdfonts.environment.EnvironmentError
import io.worxbend.nerdfonts.fonts.ConfigValidationError

import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/** `ConfigError.configPath` names the file every case is about, and nothing for a missing working directory. */
object ConfigErrorSuite extends ZIOSpecDefault:
  private val file = os.root / "tmp" / "fonts.yaml"

  override def spec: Spec[TestEnvironment, Any] = suite("ConfigError")(
    test("every file-level case carries its path"):
      assertTrue(
        ConfigError.NotFound(file).configPath == Some(file),
        ConfigError.Unreadable(file, "denied").configPath == Some(file),
        ConfigError.Parse(file, "bad").configPath == Some(file),
        ConfigError.UnsupportedFormat(file, ".txt").configPath == Some(file),
        ConfigError.Invalid(file, ConfigValidationError.NoFamilies).configPath == Some(file),
      )
    ,
    test("a missing working directory has no path"):
      val cause = EnvironmentError.NoWorkingDirectory("gone")
      assertTrue(ConfigError.NoWorkingDirectory(cause).configPath == None),
  )
