package io.worxbend.nerdfonts.cli

import io.worxbend.nerdfonts.TerminalSafe
import io.worxbend.nerdfonts.config.ConfigLocations
import io.worxbend.nerdfonts.config.DiscoveredConfig
import io.worxbend.nerdfonts.environment.Environment
import io.worxbend.nerdfonts.fonts.DryRun
import io.worxbend.nerdfonts.fonts.InstallConfig
import io.worxbend.nerdfonts.fonts.ReleaseSelector
import io.worxbend.nerdfonts.install.InstallRequest
import io.worxbend.nerdfonts.releases.Release
import io.worxbend.nerdfonts.releases.ReleaseSelection

import java.io.PrintWriter

import zio.Cause
import zio.IO
import zio.Ref
import zio.UIO
import zio.ZIO

/**
 * The application entry after flag parsing: resolve a config (explicit → env → discovered), or print the font
 * names, then install. Sees only `CliOptions` and `AppDependencies`, never the argument array, so every path
 * is a test on the returned `Either` value.
 *
 * `--font-names` and the install path share one explicit/env/discovered lookup (`lookupConfig`) and differ
 * only in how they use its result: what they do when nothing is found (fall back to `latest` versus fail)
 * and whether a discovered file is announced with `Using config`.
 *
 * Interruption (SIGINT, §6.8) is turned into a typed `AppFailure.Interrupted` here, with the phase — tracked
 * in a `Ref` that flips to `Install` the instant the engine takes over — distinguishing `install fonts:
 * interrupted` from a bare `interrupted`. The conversion is deliberately co-located with reporting: an
 * external `Fiber.interrupt` (the real SIGINT path) is *sticky*, so once the work is interrupted every later
 * interruptible step would re-interrupt and swallow both the typed failure and its stderr line. `run` therefore
 * absorbs the interrupt into a plain value while still uninterruptible (via a caller-supplied `restore`) and
 * hands that value back so the boundary can report it in the same uninterruptible region. A self-`ZIO.interrupt`
 * (the test fakes) never sets that sticky flag, so the four-argument `run`, which opens its own mask, is
 * enough for the unit tests.
 */
object Application:
  /**
   * Runs the post-parse application inside its own uninterruptible mask and returns the outcome or failure as
   * a value. Sufficient for tests and callers that do not need external-SIGINT reporting inside an outer mask.
   */
  def run(
      options: CliOptions,
      deps: AppDependencies,
      out: PrintWriter,
      err: PrintWriter,
  ): UIO[Either[AppFailure, AppOutcome]] =
    ZIO.uninterruptibleMask(restore => run(options, deps, out, err, restore))

  /**
   * As [[run]], but the mask is opened by the caller so the same uninterruptible region also covers reporting
   * (the process boundary passes its own `restore`). `restore` re-enables interruption only for the work, so a
   * SIGINT still tears down the download's finalizers; the fold that follows runs uninterruptibly, which is
   * what makes the absorbed interrupt survive as a value rather than re-firing.
   */
  def run(
      options: CliOptions,
      deps: AppDependencies,
      out: PrintWriter,
      err: PrintWriter,
      restore: ZIO.InterruptibilityRestorer,
  ): UIO[Either[AppFailure, AppOutcome]] = Ref
    .make(InterruptPhase.BeforeInstall)
    .flatMap: phase =>
      restore(program(options, RunContext(deps, out, err, phase)))
        .foldCauseZIO(recover(_, phase.get), outcome => ZIO.succeed(Right(outcome)))

  /**
   * Turns a failed run's cause into its reported value: the typed failure if there is one, else
   * `Interrupted(phase)` when the rest is made of interrupts alone, else the cause is rethrown unchanged.
   *
   * A typed failure is preferred over the interrupt, and the order matters. `Cause#isInterrupted` is true if
   * *any* node in the tree is an interrupt, and `ZIO.foreachPar` interrupts the surviving siblings as soon as one
   * family fails, producing `Both(Fail(real), Interrupt(...))`. Checking the interrupt first therefore replaced
   * the real diagnostic with "interrupted" for every multi-family install -- while a single-family install,
   * which `foreachPar` runs inline without forking, reported correctly. `failureOrCause` reads the typed failure
   * if there is one and only yields the raw cause when there is not, so a genuine interrupt still lands below.
   * For the same reason a defect beside a sibling interrupt, `Both(Die(defect), Interrupt(...))`, must propagate
   * as the defect: only a cause made of interrupts alone is reported as "interrupted". A defect beside a typed
   * failure, `Both(Fail(e), Die(t))`, is dropped in favour of the typed failure, because the user-facing line
   * must be the real diagnostic.
   */
  private[cli] def recover(
      cause: Cause[AppFailure],
      phase: UIO[InterruptPhase],
  ): UIO[Left[AppFailure, Nothing]] = cause.failureOrCause match
    case Left(failure) => ZIO.succeed(Left(failure))
    case Right(rest)   =>
      if rest.isInterruptedOnly then phase.map(p => Left(AppFailure.Interrupted(p)))
      else ZIO.failCause(rest)

  private def program(options: CliOptions, ctx: RunContext): IO[AppFailure, AppOutcome] = options.mode match
    case CliMode.FontNames => printFontNames(options, ctx.deps, ctx.out)
    case CliMode.Install   => resolveConfig(options, ctx.deps, ctx.err).flatMap(install(_, options.dryRun, ctx))

  private def printFontNames(
      options: CliOptions,
      deps: AppDependencies,
      out: PrintWriter,
  ): IO[AppFailure, AppOutcome] =
    for
      selector <- configuredSelector(options, deps)
      releases <- deps.listReleases().mapError(AppFailure.Release(_))
      // An empty listing is `NoReleases` whatever the selector asked for; the rule lives in `ReleaseSelection`.
      release  <-
        ZIO.fromEither(ReleaseSelection.fromListing(releases, selector)).mapError(AppFailure.Release(_))
      _        <- ZIO.blocking(ZIO.succeed(writeFontNames(release, out)))
    yield AppOutcome.FontNamesPrinted

  // `--font-names` borrows a discovered config's release but never announces the file with `Using config`.
  private def configuredSelector(
      options: CliOptions,
      deps: AppDependencies,
  ): IO[AppFailure, ReleaseSelector] = lookupConfig(options, deps).map:
    case ConfigSource.Explicit(config)  => config.selector
    case ConfigSource.Discovered(found) => found.config.selector
    case ConfigSource.Absent            => ReleaseSelector.Latest

  // The one sanctioned raw upstream-text path (ARCHITECTURE invariant 18): SPEC §5 requires the stems verbatim.
  private def writeFontNames(release: Release, out: PrintWriter): Unit =
    out.println(s"# ${release.tag.value}")
    out.println("families:")
    release.families.foreach(family => out.println(s"  - $family"))

  private def resolveConfig(
      options: CliOptions,
      deps: AppDependencies,
      err: PrintWriter,
  ): IO[AppFailure, InstallConfig] = lookupConfig(options, deps).flatMap:
    case ConfigSource.Explicit(config)  => ZIO.succeed(config)
    case ConfigSource.Discovered(found) => ZIO
        .blocking(ZIO.succeed(err.println(s"Using config ${TerminalSafe.sanitize(found.path.toString)}")))
        .as(found.config)
    case ConfigSource.Absent            => deps.configCandidates().flatMap(c => ZIO.fail(AppFailure.NoConfig(c)))

  // The single explicit-then-discovered lookup both modes share; an explicit path never falls back to discovery.
  private def lookupConfig(options: CliOptions, deps: AppDependencies): IO[AppFailure, ConfigSource] =
    explicitPath(options, deps.environment).flatMap:
      case Some(raw) => loadExplicit(raw, deps).map(ConfigSource.Explicit(_))
      case None      => discover(deps).map(_.fold(ConfigSource.Absent)(ConfigSource.Discovered(_)))

  // The flag wins over the variable; a blank variable falls through to discovery.
  private def explicitPath(options: CliOptions, env: Environment): UIO[Option[String]] =
    options.explicitConfig match
      case some @ Some(_) => ZIO.succeed(some)
      case None           => EnvironmentValues.nonBlankVariable(env, ConfigLocations.configVariable)

  private def loadExplicit(raw: String, deps: AppDependencies): IO[AppFailure, InstallConfig] =
    ConfigLocations
      .resolveExplicit(raw, deps.environment)
      .flatMap(deps.loadConfig)
      .mapError(AppFailure.Config(_, raw))

  private def discover(deps: AppDependencies): IO[AppFailure, Option[DiscoveredConfig]] =
    deps.discoverConfig().mapError(AppFailure.DiscoveredConfig(_))

  private def install(
      config: InstallConfig,
      dryRun: DryRun,
      ctx: RunContext,
  ): IO[AppFailure, AppOutcome] =
    for
      root   <- ctx.deps.expandDestination(config.destination).mapError(AppFailure.Destination(_))
      request = InstallRequest(config.selector, root, config.families, config.refreshFontCache, dryRun)
      // From here on a SIGINT is reported under the `install fonts: ` prefix; the phase flip is what
      // `Application.run` reads to add the prefix. Destination expansion above is instantaneous and still
      // counts as "before install", so only the engine call itself is treated as the install phase.
      _      <- ctx.phase.set(InterruptPhase.Install)
      _      <- ctx.deps
                  .installFonts(request, ConsoleEventRenderer(ctx.out, ctx.err, ctx.deps.colours))
                  .mapError(AppFailure.Install(_))
    yield dryRun match
      case DryRun.Enabled  => AppOutcome.DryRunPrinted
      case DryRun.Disabled => AppOutcome.Installed

  /** Where the run's config came from, as found by the one lookup both `--font-names` and install share. */
  private enum ConfigSource:
    case Explicit(config: InstallConfig)
    case Discovered(found: DiscoveredConfig)
    case Absent

  /**
   * What one application run threads through its steps: the seams, both output streams, and the phase an
   * interrupt is reported under. Built once per run, after the phase `Ref` exists. Only the install step, which
   * needs `phase`, takes the whole context; the others take only what they use.
   */
  final private case class RunContext(
      deps: AppDependencies,
      out: PrintWriter,
      err: PrintWriter,
      phase: Ref[InterruptPhase],
  )
