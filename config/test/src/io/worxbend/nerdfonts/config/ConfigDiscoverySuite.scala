package io.worxbend.nerdfonts.config

import io.worxbend.nerdfonts.Permissions.skipAsRoot
import io.worxbend.nerdfonts.Workspace
import io.worxbend.nerdfonts.environment.Environment as Env
import io.worxbend.nerdfonts.environment.EnvironmentError
import io.worxbend.nerdfonts.fonts.ConfigValidationError

import zio.IO
import zio.Ref
import zio.ZIO
import zio.test.SmartAssertionOps
import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.TestLensAnyOps
import zio.test.TestLensEitherOps
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/** Discovery skips only `NotFound`; every other outcome from a candidate that exists is fatal (§4). */
object ConfigDiscoverySuite extends ZIOSpecDefault:
  private def discover(env: Env): IO[ConfigError, Option[DiscoveredConfig]] =
    ConfigDiscovery.discover(env, ConfigLoader.load)

  private def write(dir: os.Path, name: String, text: String): ZIO[Any, Nothing, os.Path] =
    ZIO.attemptBlockingIO(ConfigFiles.write(dir, name, text)).orDie

  private def families(found: DiscoveredConfig): Vector[String] = found.config.families.map(_.value)

  // No home directory, so the working directory's candidates are the only ones.
  private def cwdOnly(dir: os.Path): Env = Env.fixed(homeDirectory = None, workingDirectory = Right(dir))

  override def spec: Spec[TestEnvironment, Any] = suite("ConfigDiscovery")(
    test("loads the first candidate that exists and skips the ones that do not"):
      Workspace.use("config-discovery") { dir =>
        for
          _     <- write(dir, "nerd-fonts-installer.yml", "families: [Hack]\n")
          _     <- write(dir, "nerd-fonts-installer.json", """{"families": ["JetBrainsMono"]}""")
          found <- discover(cwdOnly(dir)).either
        yield assertTrue(
          found.map(_.map(_.path)) == Right(Some(dir / "nerd-fonts-installer.yml")),
          found.map(_.map(families)) == Right(Some(Vector("Hack"))),
        )
      }
    ,
    test("returns None when no candidate exists"):
      Workspace.use("config-discovery") { dir =>
        discover(cwdOnly(dir)).either
          .map(result => assertTrue(result == Right(None)))
      }
    ,
    test("falls through to the config home when the working directory has nothing"):
      Workspace.use("config-discovery") { dir =>
        val cwd  = dir / "cwd"
        val home = dir / "home"
        for
          _     <- ZIO.attemptBlockingIO(os.makeDir.all(cwd)).orDie
          path  <- write(home / ".config", "nerd-fonts-installer/config.conf", "families = [Hack]\n")
          found <- discover(Env.fixed(homeDirectory = Some(home), workingDirectory = Right(cwd))).either
        yield assertTrue(found.map(_.map(_.path)) == Right(Some(path)))
      }
    ,
    test("a candidate under a regular file in place of its directory counts as not existing"):
      Workspace.use("config-discovery") { dir =>
        val cwd  = dir / "cwd"
        val home = dir / "home"
        for
          _     <- write(cwd, "nerd-fonts-installer", "not a directory\n")
          path  <- write(home / ".config", "nerd-fonts-installer/config.yaml", "families: [Hack]\n")
          found <- discover(Env.fixed(homeDirectory = Some(home), workingDirectory = Right(cwd))).either
        yield assertTrue(found.map(_.map(_.path)) == Right(Some(path)))
      }
    ,
    test("an existing candidate that fails validation is fatal rather than skipped"):
      Workspace.use("config-discovery") { dir =>
        for
          _      <- write(dir, "nerd-fonts-installer.yaml", "families: []\n")
          _      <- write(dir, "nerd-fonts-installer.yml", "families: [Hack]\n")
          result <- discover(cwdOnly(dir)).either
        yield assertTrue(
          result.left.map(_.render) == Left("at least one font family is required"),
          result == Left(
            ConfigError.Invalid(dir / "nerd-fonts-installer.yaml", ConfigValidationError.NoFamilies),
          ),
        )
      }
    ,
    test("an existing candidate that fails to parse is fatal"):
      Workspace.use("config-discovery") { dir =>
        for
          _      <- write(dir, "nerd-fonts-installer.json", """{"families": [""")
          result <- discover(cwdOnly(dir)).either
        yield assertTrue(
          result.is(_.left.subtype[ConfigError.Parse]).path == dir / "nerd-fonts-installer.json",
          !result.is(_.left.subtype[ConfigError.Parse]).message.contains("\n"),
        )
      }
    ,
    test("a candidate that exists but is not a readable file is fatal"):
      Workspace.use("config-discovery") { dir =>
        for
          _      <- ZIO.attemptBlockingIO(os.makeDir(dir / "nerd-fonts-installer.yaml")).orDie
          result <- discover(cwdOnly(dir)).either
        yield assertTrue(
          result.is(_.left.subtype[ConfigError.Unreadable]).path == dir / "nerd-fonts-installer.yaml",
        )
      }
    ,
    test("an existing candidate file with mode 000 is Unreadable and fatal rather than skipped")(
      Workspace.use("config-discovery"): dir =>
        for
          locked <- write(dir, "nerd-fonts-installer.yaml", "families: [Hack]\n")
          _      <- write(dir, "nerd-fonts-installer.yml", "families: [JetBrainsMono]\n")
          result <- ZIO.acquireReleaseWith(
                      ZIO.attemptBlockingIO(os.perms.set(locked, "---------")).orDie,
                    )(_ => ZIO.attemptBlockingIO(os.perms.set(locked, "rw-r--r--")).orDie)(_ =>
                      discover(cwdOnly(dir)).either,
                    )
        yield assertTrue(result.is(_.left.subtype[ConfigError.Unreadable]).path == locked),
    ) @@ skipAsRoot,
    test("a nerd-fonts-installer subdirectory with mode 000 makes its candidate Unreadable and fatal")(
      Workspace.use("config-discovery"): dir =>
        val cwd    = dir / "cwd"
        val home   = dir / "home"
        val subdir = cwd / "nerd-fonts-installer"
        for
          _      <- write(subdir, "config.yaml", "families: [Hack]\n")
          _      <- write(home / ".config", "nerd-fonts-installer.yaml", "families: [JetBrainsMono]\n")
          env     = Env.fixed(homeDirectory = Some(home), workingDirectory = Right(cwd))
          result <-
            ZIO.acquireReleaseWith(
              ZIO.attemptBlockingIO(os.perms.set(subdir, "---------")).orDie,
            )(_ => ZIO.attemptBlockingIO(os.perms.set(subdir, "rwxr-xr-x")).orDie)(_ => discover(env).either)
        yield assertTrue(result.is(_.left.subtype[ConfigError.Unreadable]).path == subdir / "config.yaml"),
    ) @@ skipAsRoot,
    test("fails before touching the filesystem when the working directory is unknown"):
      val gone = EnvironmentError.NoWorkingDirectory("gone")
      val env  = Env.fixed(workingDirectory = Left(gone))
      ConfigDiscovery
        .discover(env, path => ZIO.dieMessage(s"unexpected load of $path"))
        .either
        .map(result => assertTrue(result == Left(ConfigError.NoWorkingDirectory(gone))))
    ,
    test("uses the supplied loader for every candidate it tries"):
      Workspace.use("config-discovery") { dir =>
        val env = cwdOnly(dir)
        for
          tried    <- Ref.make(Vector.empty[os.Path])
          loader    =
            (path: os.Path) => tried.update(_ :+ path) *> ZIO.fail[ConfigError](ConfigError.NotFound(path))
          result   <- ConfigDiscovery.discover(env, loader).either
          paths    <- tried.get
          expected <- ConfigLocations.candidates(env).either
        yield assertTrue(result == Right(None), expected == Right(paths))
      },
  )
