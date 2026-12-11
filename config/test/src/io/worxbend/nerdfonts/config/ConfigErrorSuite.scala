package io.worxbend.nerdfonts.config

import io.worxbend.nerdfonts.environment.EnvironmentError
import io.worxbend.nerdfonts.fonts.ConfigValidationError

import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/**
 * `ConfigError.configPath` names the file every case is about, and nothing for a missing working directory;
 * `render` yields each file-level case's step wording.
 */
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
    test("each file-level case renders its step wording"):
      assertTrue(
        ConfigError.NotFound(file).render == "open /tmp/fonts.yaml: no such file or directory",
        ConfigError.Unreadable(file, "denied").render == "read /tmp/fonts.yaml: denied",
        ConfigError.Parse(file, "bad").render == "parse /tmp/fonts.yaml: bad",
        ConfigError.Parse(file, "bad \u001b[2J value").render == "parse /tmp/fonts.yaml: bad ?[2J value",
        ConfigError.UnsupportedFormat(file, "").render == "/tmp/fonts.yaml: config file has no extension",
        ConfigError.UnsupportedFormat(file, ".t\u001bxt").render ==
          "/tmp/fonts.yaml: unsupported config extension \".t\\x1bxt\"",
      )
    ,
    test("render sanitises the whole line, including paths and causes"):
      val hostile = os.root / "tmp" / "x\u001b[2J.yaml"
      assertTrue(
        ConfigError.NotFound(hostile).render == "open /tmp/x?[2J.yaml: no such file or directory",
        ConfigError.Unreadable(file, "denied \u001b[2J").render == "read /tmp/fonts.yaml: denied ?[2J",
      )
    ,
    test("a missing working directory has no path"):
      val cause = EnvironmentError.NoWorkingDirectory("gone")
      assertTrue(ConfigError.NoWorkingDirectory(cause).configPath == None),
  )
