package io.worxbend.nerdfonts.cli

import io.worxbend.nerdfonts.cli.Fakes.*
import io.worxbend.nerdfonts.config.ConfigError
import io.worxbend.nerdfonts.config.ConfigLocations
import io.worxbend.nerdfonts.config.DiscoveredConfig
import io.worxbend.nerdfonts.environment.EnvironmentError
import io.worxbend.nerdfonts.environment.PathError
import io.worxbend.nerdfonts.fonts.ConfigValidationError
import io.worxbend.nerdfonts.fonts.DryRun
import io.worxbend.nerdfonts.fonts.RefreshFontCache
import io.worxbend.nerdfonts.fonts.ReleaseSelector
import io.worxbend.nerdfonts.http.HttpError
import io.worxbend.nerdfonts.install.FamilyInstallError
import io.worxbend.nerdfonts.install.InstallError
import io.worxbend.nerdfonts.install.InstallEvent
import io.worxbend.nerdfonts.install.InstallRequest
import io.worxbend.nerdfonts.releases.ReleaseError
import io.worxbend.nerdfonts.releases.ReleaseUrls

import java.io.PrintWriter
import java.io.StringWriter

import zio.Cause
import zio.FiberId
import zio.Promise
import zio.ZIO
import zio.test.Assertion.dies
import zio.test.Assertion.equalTo
import zio.test.Assertion.hasMessage
import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assert
import zio.test.assertTrue

/** Every exit-code path of SPEC §7 `cli`, driven through `Cli.run` with fake dependencies. */
object CliSuite extends ZIOSpecDefault:
  private val envVariable = ConfigLocations.configVariable

  override def spec: Spec[TestEnvironment, Any] = suite("Cli")(
    test("--version prints the version line on stdout and exits 0"):
      runCli(deps(), "--version").map(result =>
        assertTrue(
          result.code == 0,
          result.out == s"nerd-fonts-installer ${BuildInfo.version} (${BuildInfo.commit}, ${BuildInfo.buildDate})\n",
          result.err == "",
        ),
      )
    ,
    test("--help prints usage with the header on stdout and exits 0"):
      runCli(deps(), "--help").map(result =>
        assertTrue(
          result.code == 0,
          result.out.startsWith("Nerd Fonts, installed the boring way.\nUsage: nerd-fonts-installer "),
          result.out.contains("--config <path>"),
          result.err == "",
        ),
      )
    ,
    test("--help lists the options in alphabetical order with help last"):
      runCli(deps(), "--help").map { result =>
        val out     = result.out
        val flags   = Vector("--config", "--dry-run", "--font-names", "--version", "--help")
        val offsets = flags.map(flag => out.indexOf(flag))
        assertTrue(offsets.forall(_ >= 0), offsets == offsets.sorted)
      }
    ,
    test("-h and -help are the same as --help"):
      for
        h    <- runCli(deps(), "-h")
        help <- runCli(deps(), "--help")
        long <- runCli(deps(), "-help")
      yield assertTrue(h.out == help.out, long.code == 0)
    ,
    test("--font-names prints the latest release in YAML shape and never installs"):
      val d = deps().copy(installFonts = (_, _) => ZIO.dieMessage("install must not run"))
      runCli(d, "--font-names").map(result =>
        assertTrue(
          result.code == 0,
          result.out == "# v3.4.0\nfamilies:\n  - Hack\n  - JetBrainsMono\n",
          result.err == "",
        ),
      )
    ,
    test("--font-names uses the release of an explicit config, resolved against the working directory"):
      val (d, seen) = recordingLoad(deps(), config(tagged("v3.3.0"), "/tmp/fonts", "Hack"))
      runCli(d, "--font-names", "--config", "fonts.yaml").map(result =>
        assertTrue(
          result.code == 0,
          result.out == "# v3.3.0\nfamilies:\n  - FiraCode\n  - Meslo\n",
          seen.get() == Some(cwd / "fonts.yaml"),
        ),
      )
    ,
    test("--font-names honours the environment override and skips discovery"):
      val (d, seen) = recordingLoad(
        deps(environment(Map(envVariable -> " /env/fonts.yaml "))).copy(
          discoverConfig = () => ZIO.dieMessage("discovery must not run when the override is set"),
        ),
        config(tagged("v3.3.0"), "/tmp/fonts", "Hack"),
      )
      runCli(d, "--font-names").map(result =>
        assertTrue(
          result.code == 0,
          result.out.startsWith("# v3.3.0\n"),
          seen.get() == Some(os.Path("/env/fonts.yaml")),
        ),
      )
    ,
    test("--font-names borrows a discovered config's release without announcing it"):
      val found = DiscoveredConfig(cwd / "found.yaml", config(tagged("v3.3.0"), "/tmp/fonts", "Hack"))
      runCli(deps().copy(discoverConfig = () => ZIO.succeed(Some(found))), "--font-names").map(result =>
        assertTrue(result.code == 0, result.out.startsWith("# v3.3.0\n"), result.err == ""),
      )
    ,
    test("--font-names with an unknown release exits 2"):
      runCli(withConfig(tagged("v1.0.0")), "--font-names", "--config", "fonts.yaml").map(result =>
        assertTrue(result.code == 2, result.err == "nerd fonts release \"v1.0.0\" was not found\n"),
      )
    ,
    test("--font-names with no releases exits 2"):
      runCli(deps().copy(listReleases = () => ZIO.fail(ReleaseError.NoReleases)), "--font-names").map(
        result => assertTrue(result.code == 2, result.err == "no Nerd Fonts releases found\n"),
      )
    ,
    test("--font-names with a listing failure exits 1"):
      val failing = deps().copy(listReleases = () => ZIO.fail(ReleaseError.Http(HttpError.Status(403))))
      runCli(failing, "--font-names").map(result =>
        assertTrue(result.code == 1, result.err == "list Nerd Fonts releases: 403 Forbidden\n"),
      )
    ,
    test("--font-names with a broken explicit config exits 1 with the load config prefix"):
      val broken = deps().copy(loadConfig = path => ZIO.fail(ConfigError.Parse(path, "yaml: boom")))
      runCli(broken, "--font-names", "--config", "fonts.yaml").map(result =>
        assertTrue(result.code == 1, result.err == "load config fonts.yaml: parse fonts.yaml: yaml: boom\n"),
      )
    ,
    test("--font-names with a broken discovered config exits 1 with the load discovered config prefix"):
      val broken = ConfigError.Invalid(cwd / "nerd-fonts-installer.yaml", ConfigValidationError.NoFamilies)
      runCli(deps().copy(discoverConfig = () => ZIO.fail(broken)), "--font-names").map(result =>
        assertTrue(
          result.code == 1,
          result.err == "load discovered config /workspace/nerd-fonts-installer.yaml: at least one font family is required\n",
          result.out == "",
        ),
      )
    ,
    test("--font-names with no working directory during discovery exits 1 without a path"):
      val cause = ConfigError.NoWorkingDirectory(EnvironmentError.NoWorkingDirectory("gone"))
      runCli(deps().copy(discoverConfig = () => ZIO.fail(cause)), "--font-names").map(result =>
        assertTrue(result.code == 1, result.err == "locate current directory: gone\n", result.out == ""),
      )
    ,
    test("a flag missing its value is a usage error"):
      runCli(deps(), "--config").map(result =>
        assertTrue(
          result.code == 2,
          result.err == s"flag needs an argument: --config\n${Cli.usageText}",
          result.out == "",
        ),
      )
    ,
    test("an unknown option is a usage error on stderr"):
      runCli(deps(), "--bogus").map(result =>
        assertTrue(
          result.code == 2,
          result.err.startsWith("flag provided but not defined: --bogus\n"),
          result.out == "",
        ),
      )
    ,
    test("a single-dash long flag is a usage error, so a mistyped -dry-run never installs"):
      runCli(withConfig(), "-dry-run", "--config", "fonts.yaml").map(result =>
        assertTrue(
          result.code == 2,
          result.err.startsWith("flag provided but not defined: -dry-run\n"),
          result.out == "",
        ),
      )
    ,
    test("a single-dash -config is a usage error rather than an accepted spelling"):
      runCli(withConfig(), "-config", "fonts.yaml").map(result =>
        assertTrue(result.code == 2, result.err.startsWith("flag provided but not defined: -config\n")),
      )
    ,
    test("--dry-run=false leaves dry run off"):
      val (d, seen) = recordingInstall(withConfig())
      runCli(d, "--config", "fonts.yaml", "--dry-run=false").map(result =>
        assertTrue(result.code == 0, seen.get().map(_.dryRun) == Some(DryRun.Disabled)),
      )
    ,
    test("--config with --dry-run builds the install request from the config"):
      val (d, seen) = recordingInstall(withConfig(tagged("v3.4.0")))
      runCli(d, "--config", "fonts.yaml", "--dry-run").map(result =>
        assertTrue(
          result.code == 0,
          seen.get() == Some(
            InstallRequest(
              tagged("v3.4.0"),
              os.Path("/tmp/fonts"),
              Vector(family("Hack")),
              RefreshFontCache.Enabled,
              DryRun.Enabled,
            ),
          ),
        ),
      )
    ,
    test("a repeated --config keeps the last value"):
      val (d, seen) = recordingLoad(deps())
      runCli(d, "--config", "a.yaml", "--config", "b.yaml").map(result =>
        assertTrue(result.code == 0, seen.get() == Some(cwd / "b.yaml")),
      )
    ,
    test("a repeated --dry-run stays a dry run and exits 0"):
      val (d, seen) = recordingInstall(withConfig())
      runCli(d, "--config", "fonts.yaml", "--dry-run", "--dry-run").map(result =>
        assertTrue(result.code == 0, seen.get().map(_.dryRun) == Some(DryRun.Enabled)),
      )
    ,
    test("positionals are ignored and stop option parsing, so a later --dry-run has no effect"):
      val (d, seen) = recordingInstall(withConfig())
      runCli(d, "--config", "fonts.yaml", "extra", "--dry-run").map(result =>
        assertTrue(result.code == 0, seen.get().map(_.dryRun) == Some(DryRun.Disabled)),
      )
    ,
    test("-- terminates option parsing, so a later --dry-run has no effect"):
      val (d, seen) = recordingInstall(withConfig())
      runCli(d, "--config", "fonts.yaml", "--", "--dry-run").map(result =>
        assertTrue(result.code == 0, seen.get().map(_.dryRun) == Some(DryRun.Disabled)),
      )
    ,
    test("--config=fonts.yaml takes the inline value and resolves it against the working directory"):
      val (d, seen) = recordingLoad(deps())
      runCli(d, "--config=fonts.yaml").map(result =>
        assertTrue(result.code == 0, seen.get() == Some(cwd / "fonts.yaml")),
      )
    ,
    test("--config takes a following flag-like token verbatim as its value"):
      val (d, seen) = recordingLoad(deps())
      runCli(d, "--config", "--dry-run").map(result =>
        assertTrue(result.code == 0, seen.get() == Some(cwd / "--dry-run")),
      )
    ,
    test("an inline boolean outside the accepted set is a usage error followed by the usage text"):
      runCli(withConfig(), "--config", "fonts.yaml", "--dry-run=yes").map(result =>
        assertTrue(
          result.code == 2,
          result.err == s"invalid boolean value \"yes\" for --dry-run\n${Cli.usageText}",
          result.out == "",
        ),
      )
    ,
    test("a rejected inline boolean is quoted with its quote and control characters escaped"):
      runCli(withConfig(), "--config", "fonts.yaml", "--dry-run=a\"b\u001b[31m").map(result =>
        assertTrue(
          result.code == 2,
          result.err == s"invalid boolean value \"a\\\"b\\x1b[31m\" for --dry-run\n${Cli.usageText}",
          result.out == "",
        ),
      )
    ,
    test("--dry-run=t enables dry run"):
      val (d, seen) = recordingInstall(withConfig())
      runCli(d, "--config", "fonts.yaml", "--dry-run=t").map(result =>
        assertTrue(result.code == 0, seen.get().map(_.dryRun) == Some(DryRun.Enabled)),
      )
    ,
    test("--dry-run=0 leaves dry run off"):
      val (d, seen) = recordingInstall(withConfig())
      runCli(d, "--config", "fonts.yaml", "--dry-run=0").map(result =>
        assertTrue(result.code == 0, seen.get().map(_.dryRun) == Some(DryRun.Disabled)),
      )
    ,
    test("--font-names=false runs the install instead of listing names"):
      val (d, seen) = recordingInstall(withConfig())
      runCli(d, "--config", "fonts.yaml", "--font-names=false").map(result =>
        assertTrue(result.code == 0, result.out == "", seen.get().isDefined),
      )
    ,
    test("a bare - is a positional, so it stops option parsing and a later --dry-run has no effect"):
      val (d, seen) = recordingInstall(withConfig())
      runCli(d, "--config", "fonts.yaml", "-", "--dry-run").map(result =>
        assertTrue(result.code == 0, seen.get().map(_.dryRun) == Some(DryRun.Disabled)),
      )
    ,
    test("a run with no config found and no explicit config exits 2"):
      val env = environment()
      candidates(env).flatMap(cands =>
        runCli(deps(env)).map(result =>
          assertTrue(
            result.code == 2,
            result.err == s"no config found; pass --config, set $envVariable, or create one of: ${cands.mkString(", ")}\n",
          ),
        ),
      )
    ,
    test("the hint degrades when no candidate can be computed"):
      runCli(deps().copy(configCandidates = () => ZIO.succeed(Vector.empty))).map(result =>
        assertTrue(
          result.code == 2,
          result.err == s"no config found; pass --config or set $envVariable\n",
        ),
      )
    ,
    test("an explicit config that fails to load exits 1 with the load config prefix"):
      val d = deps().copy(loadConfig = path => ZIO.fail(ConfigError.Unreadable(path, "permission denied")))
      runCli(d, "--config", "missing.yaml").map(result =>
        assertTrue(
          result.code == 1,
          result.err == "load config missing.yaml: read missing.yaml: permission denied\n",
        ),
      )
    ,
    test("--config \"\" reports not found without reading the working directory"):
      runCli(deps(), "--config", "").map(result =>
        assertTrue(result.code == 1, result.err == "load config : open : no such file or directory\n"),
      )
    ,
    test("a discovered config that fails to load exits 1 with the load discovered config prefix"):
      val broken = ConfigError.Invalid(cwd / "nerd-fonts-installer.yaml", ConfigValidationError.NoFamilies)
      runCli(deps().copy(discoverConfig = () => ZIO.fail(broken))).map(result =>
        assertTrue(
          result.code == 1,
          result.err == "load discovered config /workspace/nerd-fonts-installer.yaml: at least one font family is required\n",
        ),
      )
    ,
    test("a discovered config is announced on stderr and installed"):
      val found     = DiscoveredConfig(cwd / "discovered.yaml", hackConfig)
      val (d, seen) = recordingInstall(deps().copy(discoverConfig = () => ZIO.succeed(Some(found))))
      runCli(d).map(result =>
        assertTrue(
          result.code == 0,
          result.err == "Using config /workspace/discovered.yaml\n",
          seen.get().isDefined,
        ),
      )
    ,
    test("an explicit config is not announced"):
      runCli(withConfig(), "--config", "fonts.yaml").map(result =>
        assertTrue(result.code == 0, result.err == ""),
      )
    ,
    test("the environment override is loaded like --config and installs"):
      val (base, seen) = recordingLoad(
        deps(environment(Map(envVariable -> "/env/fonts.yaml"))).copy(
          discoverConfig = () => ZIO.dieMessage("discovery must not run when the override is set"),
        ),
      )
      val (d, done)    = recordingInstall(base)
      runCli(d).map(result =>
        assertTrue(result.code == 0, seen.get() == Some(os.Path("/env/fonts.yaml")), done.get().isDefined),
      )
    ,
    test("--config wins over the environment override when both are set"):
      val (base, seen) = recordingLoad(
        deps(environment(Map(envVariable -> "/env/fonts.yaml"))).copy(
          discoverConfig =
            () => ZIO.dieMessage("discovery must not run when either the flag or the override is set"),
        ),
      )
      runCli(base, "--config", "flag.yaml").map(result =>
        assertTrue(result.code == 0, seen.get() == Some(cwd / "flag.yaml")),
      )
    ,
    test("a --config failure alongside a set environment variable echoes the flag path"):
      val broken = deps(environment(Map(envVariable -> "/env/fonts.yaml")))
        .copy(loadConfig = path => ZIO.fail(ConfigError.NotFound(path)))
      runCli(broken, "--config", "flag.yaml").map(result =>
        assertTrue(
          result.code == 1,
          result.err == "load config flag.yaml: open flag.yaml: no such file or directory\n",
        ),
      )
    ,
    test("one failing family prints the single install fonts line and exits 1"):
      runCli(withConfig().copy(installFonts = (_, _) => ZIO.fail(interDownload404)), "--config", "fonts.yaml")
        .map(result =>
          assertTrue(
            result.code == 1,
            result.err == "install fonts: install Nerd Font family Inter: download https://github.com/ryanoasis/nerd-fonts/releases/latest/download/Inter.zip: 404 Not Found\n",
          ),
        )
    ,
    test("a family that fails while a sibling is still running still reports the real error"):
      // `ZIO.foreachPar` interrupts the surviving siblings the moment one family fails, so the cause is
      // `Both(Fail(real), Interrupt(sibling))`. `Cause#isInterrupted` is true for that shape, so checking it
      // before the typed failure reported every multi-family failure as "install fonts: interrupted" and
      // destroyed the only diagnostic the user gets. A single-family install was unaffected, because
      // `foreachPar` runs one element inline without forking -- which is why the test above passed.
      val parallelCause = Cause.Both(Cause.fail(interDownload404), Cause.interrupt(FiberId.None))
      runCli(
        withConfig().copy(installFonts = (_, _) => ZIO.failCause(parallelCause)),
        "--config",
        "fonts.yaml",
      ).map(result =>
        assertTrue(
          result.code == 1,
          result.err == "install fonts: install Nerd Font family Inter: download https://github.com/ryanoasis/nerd-fonts/releases/latest/download/Inter.zip: 404 Not Found\n",
        ),
      )
    ,
    test("a defect while a sibling is interrupted propagates as the defect, not as interrupted"):
      // The same `foreachPar` shape as above, but with a defect instead of a typed failure: `isInterrupted`
      // is true for `Both(Die(defect), Interrupt(sibling))`, so only `isInterruptedOnly` keeps the defect.
      val err           = StringWriter()
      val parallelCause = Cause.Both(Cause.die(RuntimeException("boom")), Cause.interrupt(FiberId.None))
      val d             = withConfig().copy(installFonts = (_, _) => ZIO.failCause(parallelCause))
      Cli
        .run(Array("--config", "fonts.yaml"), PrintWriter(StringWriter(), true), PrintWriter(err, true), d)
        .exit
        .map(exit =>
          assert(exit)(dies(hasMessage(equalTo("boom")))) &&
            assertTrue(!err.toString.contains("install fonts: interrupted")),
        )
    ,
    test("a failing family whose name carries an escape character is reported with it neutralised"):
      val hostile = family("Hack\u001b[2J")
      val failure = InstallError.Family(
        hostile,
        FamilyInstallError.Download(
          ReleaseUrls.github.download(ReleaseSelector.Latest, hostile),
          HttpError.Status(404),
        ),
      )
      runCli(withConfig().copy(installFonts = (_, _) => ZIO.fail(failure)), "--config", "fonts.yaml").map(
        result =>
          assertTrue(
            result.code == 1,
            !result.err.contains("\u001b"),
            result.err.contains("family Hack?[2J"),
          ),
      )
    ,
    test("a discovered config path carrying an escape character is announced with it neutralised"):
      val found = DiscoveredConfig(cwd / "evil\u001b[2J.yaml", hackConfig)
      runCli(deps().copy(discoverConfig = () => ZIO.succeed(Some(found)))).map(result =>
        assertTrue(result.code == 0, result.err == "Using config /workspace/evil?[2J.yaml\n"),
      )
    ,
    test("a destination that cannot be expanded exits 1"):
      val d = withConfig().copy(expandDestination = _ => ZIO.fail(PathError.NoHome))
      runCli(d, "--config", "fonts.yaml").map(result =>
        assertTrue(result.code == 1, result.err == "install fonts: $HOME is not defined\n"),
      )
    ,
    test("an interrupt during the install exits 1 with install fonts: interrupted"):
      val d = withConfig().copy(installFonts = (_, _) => ZIO.interrupt)
      runCli(d, "--config", "fonts.yaml").map(result =>
        assertTrue(result.code == 1, result.err == "install fonts: interrupted\n"),
      )
    ,
    test("an external interrupt during the install prints install fonts: interrupted and exits 1"):
      // `ZIO.interrupt` above is self-interruption; a SIGINT is a real `Fiber.interrupt` from outside, which is
      // sticky and would skip the report if reporting ran interruptibly (see `Cli.runApplication`). The line is
      // printed inside the mask, then the sticky interrupt re-fires as the mask closes, so the fiber itself ends
      // interrupted rather than with `Success(1)`; `Main` maps the interrupted exit to 1 explicitly
      // (SPEC §6.8, checked end to end by `scripts/ci/interrupt-smoke.sh`).
      for
        started <- Promise.make[Nothing, Unit]
        err      = StringWriter()
        d        = withConfig().copy(installFonts = (_, _) => started.succeed(()) *> ZIO.never)
        fiber   <- Cli
                     .run(
                       Array("--config", "fonts.yaml"),
                       PrintWriter(StringWriter(), true),
                       PrintWriter(err, true),
                       d,
                     )
                     .fork
        _       <- started.await
        exit    <- fiber.interrupt
      yield assertTrue(
        err.toString == "install fonts: interrupted\n",
        exit.causeOption.exists(_.isInterruptedOnly),
      )
    ,
    test("an external interrupt while the config loads prints interrupted and exits 1"):
      for
        started <- Promise.make[Nothing, Unit]
        err      = StringWriter()
        d        = deps().copy(loadConfig = _ => started.succeed(()) *> ZIO.never)
        fiber   <- Cli
                     .run(
                       Array("--config", "fonts.yaml"),
                       PrintWriter(StringWriter(), true),
                       PrintWriter(err, true),
                       d,
                     )
                     .fork
        _       <- started.await
        exit    <- fiber.interrupt
      yield assertTrue(err.toString == "interrupted\n", exit.causeOption.exists(_.isInterruptedOnly))
    ,
    test("an interrupt before the install exits 1 with interrupted"):
      val d = deps().copy(listReleases = () => ZIO.interrupt)
      runCli(d, "--font-names").map(result => assertTrue(result.code == 1, result.err == "interrupted\n"))
    ,
    test("dry-run plan events reach stdout and progress events reach stderr"):
      val d = withConfig().copy(installFonts =
        (request, sink) =>
          ZIO.succeed {
            request.families.foreach(name =>
              sink.emit(
                InstallEvent.WouldInstall(
                  name,
                  ReleaseUrls.github.download(request.selector, name),
                  request.root / name.value,
                ),
              ),
            )
            sink.emit(InstallEvent.FontCacheUnavailable)
          },
      )
      runCli(d, "--config", "fonts.yaml", "--dry-run").map(result =>
        assertTrue(
          result.code == 0,
          result.out == "• Would install Hack from https://github.com/ryanoasis/nerd-fonts/releases/latest/download/Hack.zip into /tmp/fonts/Hack\n",
          result.err == "• fc-cache is not available; skipping font cache refresh.\n",
        ),
      )
    ,
    test("the download temp directory is $TMPDIR when it is set"):
      Cli
        .tempDir(environment(Map("TMPDIR" -> "/scratch/downloads")))
        .map(dir => assertTrue(dir == os.Path("/scratch/downloads")))
    ,
    test("the download temp directory falls back to the java.io.tmpdir property when $TMPDIR is empty"):
      val env = environment(Map("TMPDIR" -> ""), properties = Map("java.io.tmpdir" -> "/var/tmp"))
      Cli.tempDir(env).map(dir => assertTrue(dir == os.Path("/var/tmp")))
    ,
    test("a relative $TMPDIR is resolved against the working directory"):
      Cli
        .tempDir(environment(Map("TMPDIR" -> "rel/tmp")))
        .map(dir => assertTrue(dir == os.Path("/workspace/rel/tmp")))
    ,
    test("a whitespace-only $TMPDIR is not a fallback: it is non-empty, so it is used (SPEC §6.3)"):
      val env = environment(Map("TMPDIR" -> "  "), properties = Map("java.io.tmpdir" -> "/var/tmp"))
      Cli
        .tempDir(env)
        .map(dir => assertTrue(dir != os.Path("/var/tmp"), dir.startsWith(os.Path("/workspace"))))
    ,
    test("the download temp directory falls back to /tmp when neither is set"):
      Cli.tempDir(environment(Map("TMPDIR" -> ""))).map(dir => assertTrue(dir == os.Path("/tmp"))),
  )
