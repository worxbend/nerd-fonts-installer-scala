package io.worxbend.nerdfonts.cli

import io.worxbend.nerdfonts.cli.Fakes.*
import io.worxbend.nerdfonts.config.ConfigError
import io.worxbend.nerdfonts.environment.EnvironmentError
import io.worxbend.nerdfonts.environment.PathError
import io.worxbend.nerdfonts.fonts.ConfigValidationError
import io.worxbend.nerdfonts.fonts.FamilyNameError
import io.worxbend.nerdfonts.install.InstallError
import io.worxbend.nerdfonts.releases.ReleaseError

import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/** The message shapes of §4–§7 that only the CLI adds. */
object AppFailureSuite extends ZIOSpecDefault:
  private val path = cwd / "nerd-fonts-installer.yaml"

  override def spec: Spec[TestEnvironment, Any] = suite("AppFailure")(
    test("an explicit config failure echoes the path as typed"):
      assertTrue(
        AppFailure.Config(ConfigError.NotFound(path), "./nerd-fonts-installer.yaml").render ==
          "load config ./nerd-fonts-installer.yaml: open ./nerd-fonts-installer.yaml: no such file or directory",
      )
    ,
    test("a blank explicit config echoes as typed, not the working directory it resolved to"):
      assertTrue(
        AppFailure.Config(ConfigError.NotFound(cwd), "").render ==
          "load config : open : no such file or directory",
      )
    ,
    test("an explicit config Parse message that echoes the absolute path is rewritten to the typed spelling"):
      val absolute = cwd / "fonts.yaml"
      assertTrue(
        AppFailure.Config(ConfigError.Parse(absolute, s"String: $absolute: 1: bad"), "fonts.yaml").render ==
          "load config fonts.yaml: parse fonts.yaml: String: fonts.yaml: 1: bad",
      )
    ,
    test("an Invalid family name that spells the absolute config path is quoted as written, not rewritten"):
      val absolute = cwd / "cfg.yaml"
      val unsafe   = ConfigValidationError.InvalidFamily(FamilyNameError.Unsafe(absolute.toString))
      assertTrue(
        AppFailure.Config(ConfigError.Invalid(absolute, unsafe), "cfg.yaml").render ==
          "load config cfg.yaml: unsafe font family name \"/workspace/cfg.yaml\"",
      )
    ,
    test("an explicit config path with control characters is sanitised after the raw-path substitution"):
      assertTrue(
        AppFailure.Config(ConfigError.NotFound(cwd / "evil\u001b[2J.yaml"), "evil\u001b[2J.yaml").render ==
          "load config evil?[2J.yaml: open evil?[2J.yaml: no such file or directory",
      )
    ,
    test("an explicit Invalid config omits the path from the wrapped validation message"):
      assertTrue(
        AppFailure.Config(ConfigError.Invalid(path, ConfigValidationError.NoFamilies), "cfg.yaml").render ==
          "load config cfg.yaml: at least one font family is required",
      )
    ,
    test("an explicit NoWorkingDirectory failure renders under load config"):
      val cause = ConfigError.NoWorkingDirectory(EnvironmentError.NoWorkingDirectory("gone"))
      assertTrue(
        AppFailure.Config(cause, "cfg.yaml").render ==
          "load config cfg.yaml: locate current directory: gone",
      )
    ,
    test("an explicit root config substitutes / and /tmp/../.. without touching later slashes"):
      assertTrue(
        AppFailure.Config(ConfigError.UnsupportedFormat(os.root, ""), "/").render ==
          "load config /: /: config file has no extension",
        AppFailure.Config(ConfigError.UnsupportedFormat(os.root, ""), "/tmp/../..").render ==
          "load config /tmp/../..: /tmp/../..: config file has no extension",
        AppFailure.Config(ConfigError.Unreadable(os.root, "read /etc/x"), "/tmp/../..").render ==
          "load config /tmp/../..: read /tmp/../..: read /etc/x",
      )
    ,
    test("an explicit config path preserves $ and \\ in both root and non-root raw paths"):
      assertTrue(
        AppFailure.Config(ConfigError.NotFound(cwd / "$1\\x.yaml"), "./$1\\x.yaml").render ==
          "load config ./$1\\x.yaml: open ./$1\\x.yaml: no such file or directory",
        AppFailure.Config(ConfigError.UnsupportedFormat(os.root, ""), "/$1\\x/..").render ==
          "load config /$1\\x/..: /$1\\x/..: config file has no extension",
      )
    ,
    test("a discovered config failure names the candidate"):
      assertTrue(
        AppFailure.DiscoveredConfig(ConfigError.Parse(path, "unknown field \"colour\"")).render ==
          "load discovered config /workspace/nerd-fonts-installer.yaml: parse /workspace/nerd-fonts-installer.yaml: unknown field \"colour\"",
      )
    ,
    test("an unsupported config extension carries the discovered prefix"):
      assertTrue(
        AppFailure.DiscoveredConfig(ConfigError.UnsupportedFormat(path, ".toml")).render ==
          "load discovered config /workspace/nerd-fonts-installer.yaml: /workspace/nerd-fonts-installer.yaml: unsupported config extension \".toml\"",
      )
    ,
    test("a missing working directory during discovery renders without a prefix"):
      val cause = ConfigError.NoWorkingDirectory(EnvironmentError.NoWorkingDirectory("gone"))
      assertTrue(AppFailure.DiscoveredConfig(cause).render == "locate current directory: gone")
    ,
    test("no config lists the candidates"):
      assertTrue(
        AppFailure.NoConfig(Vector(path, cwd / "nerd-fonts-installer.yml")).render ==
          "no config found; pass --config, set NERD_FONTS_INSTALLER_CONFIG, or create one of: /workspace/nerd-fonts-installer.yaml, /workspace/nerd-fonts-installer.yml",
      )
    ,
    test("no config sanitises a candidate path with control characters"):
      assertTrue(
        AppFailure.NoConfig(Vector(cwd / "evil\u001b[2J.yaml")).render ==
          "no config found; pass --config, set NERD_FONTS_INSTALLER_CONFIG, or create one of: /workspace/evil?[2J.yaml",
      )
    ,
    test("no config without candidates degrades to the short hint"):
      assertTrue(
        AppFailure.NoConfig(Vector.empty).render ==
          "no config found; pass --config or set NERD_FONTS_INSTALLER_CONFIG",
      )
    ,
    test("release errors render bare"):
      assertTrue(AppFailure.Release(ReleaseError.NoReleases).render == "no Nerd Fonts releases found")
    ,
    test("a destination failure carries the install prefix"):
      assertTrue(AppFailure.Destination(PathError.NoHome).render == "install fonts: $HOME is not defined")
    ,
    test("an install failure carries the install prefix"):
      assertTrue(
        AppFailure.Install(InstallError.Destination(os.Path("/fonts"), "permission denied")).render ==
          "install fonts: create destination /fonts: permission denied",
      )
    ,
    test("an interrupt during the install renders with the install prefix"):
      assertTrue(AppFailure.Interrupted(InterruptPhase.Install).render == "install fonts: interrupted")
    ,
    test("an interrupt before the install renders bare"):
      assertTrue(AppFailure.Interrupted(InterruptPhase.BeforeInstall).render == "interrupted"),
  )
