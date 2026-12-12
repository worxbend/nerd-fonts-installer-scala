package io.worxbend.nerdfonts.config

import io.worxbend.nerdfonts.environment.Environment as Env
import io.worxbend.nerdfonts.environment.EnvironmentError
import io.worxbend.nerdfonts.environment.PathError
import io.worxbend.nerdfonts.environment.TestEnvironments

import java.nio.file.InvalidPathException

import zio.ZIO
import zio.test.Assertion.anything
import zio.test.Assertion.dies
import zio.test.Assertion.isSubtype
import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue
import zio.test.assertZIO

/** The ordered, de-duplicated candidate list (§4); five extensions in two shapes across two locations. */
object ConfigLocationsSuite extends ZIOSpecDefault:
  private val cwd  = os.Path("/work/cwd")
  private val home = os.Path("/home/test")
  private val xdg  = os.Path("/work/xdg")

  private def shapes(base: os.Path): Vector[os.Path] = Vector(
    base / "nerd-fonts-installer.yaml",
    base / "nerd-fonts-installer.yml",
    base / "nerd-fonts-installer.json",
    base / "nerd-fonts-installer.conf",
    base / "nerd-fonts-installer.hocon",
    base / "nerd-fonts-installer" / "config.yaml",
    base / "nerd-fonts-installer" / "config.yml",
    base / "nerd-fonts-installer" / "config.json",
    base / "nerd-fonts-installer" / "config.conf",
    base / "nerd-fonts-installer" / "config.hocon",
  )

  private def env(
      variables: Map[String, String] = Map.empty,
      home: Option[os.Path] = Some(home),
      cwd: Either[EnvironmentError, os.Path] = Right(cwd),
  ): Env = Env.fixed(variables, home, cwd)

  // `Env.fixed` cannot fail `homeDirectory`, so a rejected `$HOME` uses the shared test double.
  private val invalidHome    = PathError.Invalid(" ", "Illegal char < > at index 0")
  private val invalidHomeEnv = TestEnvironments.failingHome(invalidHome, cwd)

  override def spec: Spec[TestEnvironment, Any] = suite("ConfigLocations")(
    test("searches the working directory before the config home, flat files before the directory shape"):
      ConfigLocations
        .candidates(env(Map("XDG_CONFIG_HOME" -> xdg.toString)))
        .map(candidates => assertTrue(candidates == shapes(cwd) ++ shapes(xdg)))
    ,
    test("falls back to ~/.config when XDG_CONFIG_HOME is unset"):
      ConfigLocations
        .candidates(env())
        .map(candidates => assertTrue(candidates == shapes(cwd) ++ shapes(home / ".config")))
    ,
    test("falls back to ~/.config when XDG_CONFIG_HOME is empty"):
      ConfigLocations
        .candidates(env(Map("XDG_CONFIG_HOME" -> "")))
        .map(candidates => assertTrue(candidates == shapes(cwd) ++ shapes(home / ".config")))
    ,
    test("ignores a relative XDG_CONFIG_HOME"):
      ConfigLocations
        .candidates(env(Map("XDG_CONFIG_HOME" -> "relative")))
        .map(candidates => assertTrue(candidates == shapes(cwd) ++ shapes(home / ".config")))
    ,
    test("uses an absolute XDG_CONFIG_HOME even without a home directory"):
      ConfigLocations
        .candidates(env(Map("XDG_CONFIG_HOME" -> xdg.toString), home = None))
        .map(candidates => assertTrue(candidates == shapes(cwd) ++ shapes(xdg)))
    ,
    test("uses an absolute XDG_CONFIG_HOME even when the home directory fails with PathError"):
      val failingWithXdg = Env
        .fixed(variables = Map("XDG_CONFIG_HOME" -> xdg.toString), workingDirectory = Right(cwd))
        .withHomeDirectory(Left(invalidHome))
      ConfigLocations
        .candidates(failingWithXdg)
        .map(candidates => assertTrue(candidates == shapes(cwd) ++ shapes(xdg)))
    ,
    test("omits the config-home candidates when the home directory is unknown"):
      ConfigLocations.candidates(env(home = None)).map(candidates => assertTrue(candidates == shapes(cwd)))
    ,
    test("omits the config-home candidates when the home directory is rejected and XDG is unset"):
      ConfigLocations.candidates(invalidHomeEnv).map(candidates => assertTrue(candidates == shapes(cwd)))
    ,
    test("extensions are the format table in probe order, each one readable by the loader"):
      val extensions = ConfigLocations.extensions
      assertTrue(
        extensions == Vector("yaml", "yml", "json", "conf", "hocon"),
        extensions.map(extension => ConfigFormat.of(cwd / s"config.$extension")) == Vector(
          Right(ConfigFormat.Yaml),
          Right(ConfigFormat.Yaml),
          Right(ConfigFormat.Json),
          Right(ConfigFormat.Hocon),
          Right(ConfigFormat.Hocon),
        ),
      )
    ,
    test("de-duplicates to twenty down to ten when the working directory is the config home"):
      ConfigLocations
        .candidates(env(Map("XDG_CONFIG_HOME" -> cwd.toString)))
        .map(candidates => assertTrue(candidates == shapes(cwd), candidates.size == 10))
    ,
    test("fails with the locate-directory prefix when the working directory cannot be determined"):
      val gone = EnvironmentError.NoWorkingDirectory("getwd: no such file or directory")
      ConfigLocations
        .candidates(env(cwd = Left(gone)))
        .either
        .map(result =>
          assertTrue(
            result.left.map(_.render) == Left("locate current directory: getwd: no such file or directory"),
          ),
        )
    ,
    test("an absolute explicit path is normalised"):
      ConfigLocations
        .resolveExplicit("/etc/./fonts/../fonts.yaml", env())
        .map(path => assertTrue(path == os.Path("/etc/fonts.yaml")))
    ,
    test("an absolute explicit path climbing past the root clamps to the root"):
      ConfigLocations
        .resolveExplicit("/tmp/../..", env())
        .map(path => assertTrue(path == os.root))
    ,
    test("a relative explicit path resolves against the working directory"):
      ConfigLocations
        .resolveExplicit("conf/../fonts.yaml", env())
        .map(path => assertTrue(path == cwd / "fonts.yaml"))
    ,
    test("a relative explicit path climbing to the root clamps to the root"):
      ConfigLocations
        .resolveExplicit("../..", env())
        .map(path => assertTrue(path == os.root))
    ,
    test("a relative explicit path climbing past the root clamps to the root"):
      ConfigLocations
        .resolveExplicit("../..", env(cwd = Right(os.root / "work")))
        .map(path => assertTrue(path == os.root))
    ,
    test("an empty explicit path is NotFound at the working directory rather than opening it"):
      ConfigLocations
        .resolveExplicit("", env())
        .either
        .map(result => assertTrue(result == Left(ConfigError.NotFound(cwd))))
    ,
    test("a relative explicit path without a working directory is NoWorkingDirectory"):
      val gone = EnvironmentError.NoWorkingDirectory("getwd: no such file or directory")
      ConfigLocations
        .resolveExplicit("fonts.yaml", env(cwd = Left(gone)))
        .either
        .map(result => assertTrue(result == Left(ConfigError.NoWorkingDirectory(gone))))
    ,
    test("an absolute explicit path needs no working directory"):
      val gone = EnvironmentError.NoWorkingDirectory("getwd: no such file or directory")
      ConfigLocations
        .resolveExplicit("/etc/fonts.yaml", env(cwd = Left(gone)))
        .map(path => assertTrue(path == os.Path("/etc/fonts.yaml")))
    ,
    test("an unparsable explicit path is a defect inside the returned effect, not at construction"):
      // A NUL byte makes `Path.of` throw on every platform; building the effect must not throw it.
      val effect = ConfigLocations.resolveExplicit("a\u0000b", env())
      assertZIO(effect.exit)(dies(isSubtype[InvalidPathException](anything))),
  )
