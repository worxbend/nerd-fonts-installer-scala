package io.worxbend.nerdfonts.config

import io.worxbend.nerdfonts.environment.EnvironmentError
import io.worxbend.nerdfonts.fonts.ConfigValidationError
import io.worxbend.nerdfonts.fonts.FamilyNameError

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
        ConfigError.Invalid(file, ConfigValidationError.NoFamilies).render ==
          "at least one font family is required",
        ConfigError
          .Invalid(file, ConfigValidationError.InvalidFamily(FamilyNameError.Unsafe("Bad\u001b[2J/Name")))
          .render == "unsafe font family name \"Bad\\x1b[2J/Name\"",
      )
    ,
    test("render sanitises the whole line, including paths and causes"):
      val hostile = os.root / "tmp" / "x\u001b[2J.yaml"
      assertTrue(
        ConfigError.NotFound(hostile).render == "open /tmp/x?[2J.yaml: no such file or directory",
        ConfigError.Unreadable(file, "denied \u001b[2J").render == "read /tmp/fonts.yaml: denied ?[2J",
      )
    ,
    test("a missing working directory has no path and renders the locate-directory step"):
      val cause = EnvironmentError.NoWorkingDirectory("gone")
      val dirty = EnvironmentError.NoWorkingDirectory("gone\u001b[2J")
      assertTrue(
        ConfigError.NoWorkingDirectory(cause).configPath == None,
        ConfigError.NoWorkingDirectory(cause).render == "locate current directory: gone",
        ConfigError.NoWorkingDirectory(dirty).render == "locate current directory: gone?[2J",
      )
    ,
    test("renderUnsanitisedAs substitutes os.root with / or /tmp/../.. without touching later slashes"):
      assertTrue(
        ConfigError
          .UnsupportedFormat(os.root, "")
          .renderUnsanitisedAs("/") == "/: config file has no extension",
        ConfigError.UnsupportedFormat(os.root, "").renderUnsanitisedAs("/tmp/../..") ==
          "/tmp/../..: config file has no extension",
        ConfigError.Unreadable(os.root, "read /etc/x").renderUnsanitisedAs("/tmp/../..") ==
          "read /tmp/../..: read /etc/x",
        ConfigError.NotFound(os.root).renderUnsanitisedAs("/tmp/../..") ==
          "open /tmp/../..: no such file or directory",
      )
    ,
    test("renderUnsanitisedAs preserves $ and \\ in raw paths for both root and non-root paths"):
      val dollarFile = os.root / "work" / "$1\\fonts.yaml"
      assertTrue(
        ConfigError.UnsupportedFormat(os.root, "").renderUnsanitisedAs("/$1\\x/..") ==
          "/$1\\x/..: config file has no extension",
        ConfigError.NotFound(dollarFile).renderUnsanitisedAs("./$1\\fonts.yaml") ==
          "open ./$1\\fonts.yaml: no such file or directory",
        ConfigError.Parse(dollarFile, s"String: $dollarFile: bad").renderUnsanitisedAs("./$1\\fonts.yaml") ==
          "parse ./$1\\fonts.yaml: String: ./$1\\fonts.yaml: bad",
      )
    ,
    test("renderUnsanitisedAs leaves Invalid and NoWorkingDirectory unchanged"):
      val noCwd = ConfigError.NoWorkingDirectory(EnvironmentError.NoWorkingDirectory("gone"))
      assertTrue(
        ConfigError.Invalid(file, ConfigValidationError.NoFamilies).renderUnsanitisedAs("cfg.yaml") ==
          "at least one font family is required",
        noCwd.renderUnsanitisedAs("cfg.yaml") == "locate current directory: gone",
      ),
  )
