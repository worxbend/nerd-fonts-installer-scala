package io.worxbend.nerdfonts.cli

import io.worxbend.nerdfonts.TerminalSafe
import io.worxbend.nerdfonts.TestValues.family
import io.worxbend.nerdfonts.TestValues.tag
import io.worxbend.nerdfonts.cli.Fakes.*
import io.worxbend.nerdfonts.config.ConfigError
import io.worxbend.nerdfonts.config.ConfigLocations
import io.worxbend.nerdfonts.config.DiscoveredConfig
import io.worxbend.nerdfonts.environment.Environment
import io.worxbend.nerdfonts.environment.EnvironmentError
import io.worxbend.nerdfonts.environment.PathError
import io.worxbend.nerdfonts.fonts.ConfigValidationError
import io.worxbend.nerdfonts.fonts.DryRun
import io.worxbend.nerdfonts.fonts.ReleaseSelector
import io.worxbend.nerdfonts.http.HttpError
import io.worxbend.nerdfonts.install.InstallEvent
import io.worxbend.nerdfonts.releases.Release
import io.worxbend.nerdfonts.releases.ReleaseError
import io.worxbend.nerdfonts.releases.ReleaseUrls

import java.io.PrintWriter
import java.io.StringWriter

import zio.Cause
import zio.FiberId
import zio.Promise
import zio.UIO
import zio.ZIO
import zio.durationInt
import zio.test.Assertion.dies
import zio.test.Assertion.equalTo
import zio.test.Assertion.hasMessage
import zio.test.Spec
import zio.test.TestAspect
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assert
import zio.test.assertTrue

/**
 * The `Cli.run` boundary of SPEC §7, driven with fake dependencies: every exit-code path, stdout/stderr routing,
 * help and version output, the usage text appended after a usage error, config resolution and its messages,
 * interrupt reporting, and the download temp directory. The pure flag-folding rules live in
 * `ArgumentParserSuite`.
 */
object CliSuite extends ZIOSpecDefault:
  private val envVariable = ConfigLocations.configVariable

  private def failingPaddedEnvDeps: AppDependencies =
    deps(environment(Map(envVariable -> "  missing.yaml  "))).copy(
      loadConfig = path =>
        if path == cwd / "missing.yaml" then ZIO.fail(ConfigError.NotFound(path))
        else ZIO.dieMessage(s"unexpected config path: $path"),
      discoverConfig = () => ZIO.dieMessage("discovery must not run when the override is set"),
    )

  private def runProductionCli(args: String*): UIO[Run] =
    val out = StringWriter()
    val err = StringWriter()
    ZIO
      .scoped(Cli.run(args.toArray, PrintWriter(out, true), PrintWriter(err, true)))
      .map(code => Run(code, out.toString, err.toString))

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
      yield assertTrue(h == help, long == help)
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
    test("--font-names prints raw release tags and family stems verbatim without sanitising stdout"):
      val raw = Release(
        "raw",
        tag("v3.4.0\u001b[2J beta"),
        Vector("Hack Nerd Font", "Bad\u001b[2JStem", "../Evil"),
      )
      val d   = deps().copy(listReleases = () => ZIO.succeed(Vector(raw)))
      runCli(d, "--font-names").map(result =>
        assertTrue(
          result.code == 0,
          result.out == "# v3.4.0\u001b[2J beta\nfamilies:\n  - Hack Nerd Font\n  - Bad\u001b[2JStem\n  - ../Evil\n",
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
    test("--font-names with a failing padded environment override exits 1 and skips discovery"):
      runCli(failingPaddedEnvDeps, "--font-names").map(result =>
        assertTrue(
          result.code == 1,
          result.err == "load config missing.yaml: open missing.yaml: no such file or directory\n",
          result.out == "",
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
          result.err == s"flag provided but not defined: --bogus\n${Cli.usageText}",
          result.out == "",
        ),
      )
    ,
    test("an unknown flag carrying an escape character is sanitised on stderr"):
      runCli(deps(), "--\u001b[2J").map(result =>
        assertTrue(
          result.code == 2,
          !result.err.contains("\u001b"),
          result.err.startsWith("flag provided but not defined: --?[2J\n"),
        ),
      )
    ,
    test("a single-dash long flag is a usage error, so a mistyped -dry-run never installs"):
      runCli(withConfig(), "-dry-run", "--config", "fonts.yaml").map(result =>
        assertTrue(
          result.code == 2,
          result.err == s"flag provided but not defined: -dry-run\n${Cli.usageText}",
          result.out == "",
        ),
      )
    ,
    test("a single-dash -config is a usage error rather than an accepted spelling"):
      runCli(withConfig(), "-config", "fonts.yaml").map(result =>
        assertTrue(
          result.code == 2,
          result.err == s"flag provided but not defined: -config\n${Cli.usageText}",
          result.out == "",
        ),
      )
    ,
    test("--config with --dry-run builds the install request from the config"):
      val (d, seen) = recordingInstall(withConfig(tagged("v3.4.0")))
      runCli(d, "--config", "fonts.yaml", "--dry-run").map(result =>
        assertTrue(
          result.code == 0,
          seen.get() == Some(hackRequest(tagged("v3.4.0"), DryRun.Enabled)),
        ),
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
    test("a run with no config found and no explicit config exits 2"):
      val env = environment()
      AppDependencies
        .configCandidates(env)
        .flatMap(cands =>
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
    test("an explicit config path with control characters is echoed as typed, then sanitised"):
      val d = deps().copy(loadConfig = path => ZIO.fail(ConfigError.NotFound(path)))
      runCli(d, "--config", "evil\u001b[2J.yaml").map(result =>
        assertTrue(
          result.code == 1,
          result.err == "load config evil?[2J.yaml: open evil?[2J.yaml: no such file or directory\n",
        ),
      )
    ,
    test("--config \"\" reports not found without reading the working directory"):
      runCli(deps(), "--config", "").map(result =>
        assertTrue(result.code == 1, result.err == "load config : open : no such file or directory\n"),
      )
    ,
    test("an explicit root config path / is echoed as typed when it fails"):
      val d = deps().copy(loadConfig = path => ZIO.fail(ConfigError.UnsupportedFormat(path, "")))
      runCli(d, "--config", "/").map(result =>
        assertTrue(
          result.code == 1,
          result.err == "load config /: /: config file has no extension\n",
        ),
      )
    ,
    test("an explicit /tmp/../.. config path resolving to root is echoed as typed when it fails"):
      val d = deps().copy(loadConfig = path => ZIO.fail(ConfigError.UnsupportedFormat(path, "")))
      runCli(d, "--config", "/tmp/../..").map(result =>
        assertTrue(
          result.code == 1,
          result.err == "load config /tmp/../..: /tmp/../..: config file has no extension\n",
        ),
      )
    ,
    test("an explicit config path with $ and \\ is echoed verbatim for both relative and root paths"):
      val notFound    = deps().copy(loadConfig = path => ZIO.fail(ConfigError.NotFound(path)))
      val unsupported = deps().copy(loadConfig = path => ZIO.fail(ConfigError.UnsupportedFormat(path, "")))
      for
        rel  <- runCli(notFound, "--config", "./$1\\fonts.yaml")
        root <- runCli(unsupported, "--config", "/$1\\x/..")
      yield assertTrue(
        rel.code == 1,
        rel.err == "load config ./$1\\fonts.yaml: open ./$1\\fonts.yaml: no such file or directory\n",
        root.code == 1,
        root.err == "load config /$1\\x/..: /$1\\x/..: config file has no extension\n",
      )
    ,
    test("an explicit config failing validation omits the path from the inner message"):
      val d = deps()
        .copy(loadConfig = path => ZIO.fail(ConfigError.Invalid(path, ConfigValidationError.NoFamilies)))
      runCli(d, "--config", "fonts.yaml").map(result =>
        assertTrue(
          result.code == 1,
          result.err == "load config fonts.yaml: at least one font family is required\n",
        ),
      )
    ,
    test("a relative explicit config without a working directory prints the locate-directory error"):
      val env = Environment.fixed(workingDirectory = Left(EnvironmentError.NoWorkingDirectory("gone")))
      runCli(deps(env), "--config", "fonts.yaml").map(result =>
        assertTrue(
          result.code == 1,
          result.err == "load config fonts.yaml: locate current directory: gone\n",
        ),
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
          seen.get() == Some(hackRequest()),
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
        assertTrue(
          result.code == 0,
          seen.get() == Some(os.Path("/env/fonts.yaml")),
          done.get() == Some(hackRequest()),
        ),
      )
    ,
    test("a failing padded environment override exits 1 and skips discovery"):
      runCli(failingPaddedEnvDeps).map(result =>
        assertTrue(
          result.code == 1,
          result.err == "load config missing.yaml: open missing.yaml: no such file or directory\n",
          result.out == "",
        ),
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
      cliEffect(d, err, "--config", "fonts.yaml").exit.map(exit =>
        assert(exit)(dies(hasMessage(equalTo("boom")))) && assertTrue(err.toString == ""),
      )
    ,
    test("a failing family whose name carries an escape character is reported with it neutralised"):
      val hostile = family("Hack\u001b[2J")
      val url     = TerminalSafe.sanitize(ReleaseUrls.github.download(ReleaseSelector.Latest, hostile).value)
      runCli(
        withConfig().copy(installFonts = (_, _) => ZIO.fail(download404(hostile))),
        "--config",
        "fonts.yaml",
      )
        .map(result =>
          assertTrue(
            result.code == 1,
            result.err == s"install fonts: install Nerd Font family Hack?[2J: download $url: 404 Not Found\n",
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
    test(
      "an external interrupt during the install prints install fonts: interrupted and the fiber ends interrupted (Main maps it to 1)",
    ):
      // `ZIO.interrupt` above is self-interruption; a SIGINT is a real `Fiber.interrupt` from outside, which is
      // sticky and would skip the report if reporting ran interruptibly (see `Cli.runApplication`). The line is
      // printed inside the mask, then the sticky interrupt re-fires as the mask closes, so the fiber itself ends
      // interrupted rather than with `Success(1)`; `Main` maps the interrupted exit to 1 explicitly
      // (SPEC §6.8, checked end to end by `scripts/ci/interrupt-smoke.sh`).
      for
        started <- Promise.make[Nothing, Unit]
        err      = StringWriter()
        d        = withConfig().copy(installFonts = (_, _) => started.succeed(()) *> ZIO.never)
        fiber   <- cliEffect(d, err, "--config", "fonts.yaml").fork
        _       <- started.await
        exit    <- fiber.interrupt
      yield assertTrue(
        err.toString == "install fonts: interrupted\n",
        exit.causeOption.exists(_.isInterruptedOnly),
      )
    ,
    test(
      "an external interrupt while the config loads prints interrupted and the fiber ends interrupted (Main maps it to 1)",
    ):
      for
        started <- Promise.make[Nothing, Unit]
        err      = StringWriter()
        d        = deps().copy(loadConfig = _ => started.succeed(()) *> ZIO.never)
        fiber   <- cliEffect(d, err, "--config", "fonts.yaml").fork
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
    suite("tempDir")(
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
      test("a relative $TMPDIR without a readable working directory falls back to the JVM's own resolution"):
        val env = Environment.fixed(
          variables = Map("TMPDIR" -> "rel/tmp"),
          workingDirectory = Left(EnvironmentError.NoWorkingDirectory("gone")),
        )
        Cli
          .tempDir(env)
          .map(dir => assertTrue(dir == os.Path(System.getProperty("user.dir")) / "rel" / "tmp"))
      ,
      test("a whitespace-only $TMPDIR is not a fallback: it is non-empty, so it is used (SPEC §6.3)"):
        val env = environment(Map("TMPDIR" -> "  "), properties = Map("java.io.tmpdir" -> "/var/tmp"))
        Cli
          .tempDir(env)
          .map(dir => assertTrue(dir == os.Path("/workspace") / "  "))
      ,
      test("the download temp directory falls back to /tmp when neither is set"):
        Cli.tempDir(environment(Map("TMPDIR" -> ""))).map(dir => assertTrue(dir == os.Path("/tmp")))
      ,
      test("an empty java.io.tmpdir property also falls back to /tmp"):
        val env = environment(Map("TMPDIR" -> ""), properties = Map("java.io.tmpdir" -> ""))
        Cli.tempDir(env).map(dir => assertTrue(dir == os.Path("/tmp")))
      ,
      test("a $TMPDIR climbing past the root is normalised to the root rather than dying"):
        Cli.tempDir(environment(Map("TMPDIR" -> "/tmp/../.."))).map(dir => assertTrue(dir == os.root))
      ,
      test("a relative $TMPDIR climbing past the root from the working directory is normalised to the root"):
        Cli.tempDir(environment(Map("TMPDIR" -> "../.."))).map(dir => assertTrue(dir == os.root)),
    ),
    suite("production terminal dispatch")(
      test("the 3-arg Cli.run prints the version line on stdout and exits 0 for --version"):
        runProductionCli("--version").map(result =>
          assertTrue(
            result.code == 0,
            result.out == s"nerd-fonts-installer ${BuildInfo.version} (${BuildInfo.commit}, ${BuildInfo.buildDate})\n",
            result.err == "",
          ),
        )
      ,
      test("the 3-arg Cli.run prints usage on stdout and exits 0 for --help"):
        runProductionCli("--help").map(result =>
          assertTrue(
            result.code == 0,
            result.out == Cli.usageText,
            result.err == "",
          ),
        )
      ,
      test("the 3-arg Cli.run prints the usage error and usage on stderr and exits 2 for --bogus"):
        runProductionCli("--bogus").map(result =>
          assertTrue(
            result.code == 2,
            result.out == "",
            result.err == s"flag provided but not defined: --bogus\n${Cli.usageText}",
          ),
        ),
    ),
  ) @@ TestAspect.timeout(60.seconds)
