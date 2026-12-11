package io.worxbend.nerdfonts.cli

import io.worxbend.nerdfonts.config.ConfigError
import io.worxbend.nerdfonts.config.ConfigLocations
import io.worxbend.nerdfonts.environment.ColourMode
import io.worxbend.nerdfonts.environment.Environment
import io.worxbend.nerdfonts.environment.PathExpander
import io.worxbend.nerdfonts.fonts.DestinationPath
import io.worxbend.nerdfonts.fonts.DryRun
import io.worxbend.nerdfonts.fonts.FamilyName
import io.worxbend.nerdfonts.fonts.InstallConfig
import io.worxbend.nerdfonts.fonts.RefreshFontCache
import io.worxbend.nerdfonts.fonts.ReleaseSelector
import io.worxbend.nerdfonts.fonts.ReleaseTag
import io.worxbend.nerdfonts.http.HttpError
import io.worxbend.nerdfonts.install.FamilyInstallError
import io.worxbend.nerdfonts.install.InstallError
import io.worxbend.nerdfonts.install.InstallRequest
import io.worxbend.nerdfonts.releases.Release
import io.worxbend.nerdfonts.releases.ReleaseUrls

import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.atomic.AtomicReference

import zio.UIO
import zio.ZIO

/**
 * Pure stand-ins for every seam in `AppDependencies`, plus a runner that captures both streams. The defaults
 * describe a machine with no config anywhere, a catalogue of two releases and no terminal, so each test
 * overrides only the seam it is about. Every effectful seam is a `ZIO` value, so the fakes never touch the
 * network or the disk and interruption is expressed as `ZIO.interrupt`.
 */
private[cli] object Fakes:
  val cwd: os.Path  = os.Path("/workspace")
  val home: os.Path = os.Path("/home/test")

  def tag(value: String): ReleaseTag = ReleaseTag.parse(value).getOrElse(sys.error(s"blank tag $value"))

  def family(value: String): FamilyName = FamilyName.parse(value).getOrElse(sys.error(s"unsafe $value"))

  val latest: Release           = Release("v3.4.0", tag("v3.4.0"), Vector("Hack", "JetBrainsMono"))
  val previous: Release         = Release("v3.3.0", tag("v3.3.0"), Vector("FiraCode", "Meslo"))
  val releases: Vector[Release] = Vector(latest, previous)

  val hackConfig: InstallConfig = config(ReleaseSelector.Latest, "/tmp/fonts", "Hack")

  /** The install request `hackConfig` produces under `selector` and `dryRun`. */
  def hackRequest(
      selector: ReleaseSelector = ReleaseSelector.Latest,
      dryRun: DryRun = DryRun.Disabled,
  ): InstallRequest =
    InstallRequest(selector, os.Path("/tmp/fonts"), Vector(family("Hack")), RefreshFontCache.Enabled, dryRun)

  def config(selector: ReleaseSelector, destination: String, families: String*): InstallConfig =
    InstallConfig(
      selector,
      DestinationPath.parse(destination).getOrElse(sys.error("blank destination")),
      RefreshFontCache.Enabled,
      families.toVector.map(family),
    )

  def tagged(value: String): ReleaseSelector = ReleaseSelector.Tagged(tag(value))

  def environment(
      variables: Map[String, String] = Map.empty,
      properties: Map[String, String] = Map.empty,
  ): Environment = Environment.fixed(
    variables,
    homeDirectory = Some(home),
    workingDirectory = Right(cwd),
    properties = properties,
  )

  /** The candidate list discovery would search on the fake machine. */
  def candidates(env: Environment): UIO[Vector[os.Path]] =
    ConfigLocations.candidates(env).orElseSucceed(Vector.empty)

  def deps(env: Environment = environment()): AppDependencies = AppDependencies(
    environment = env,
    colours = ColourMode.Plain,
    loadConfig = path => ZIO.fail(ConfigError.NotFound(path)),
    discoverConfig = () => ZIO.succeed(None),
    configCandidates = () => candidates(env),
    listReleases = () => ZIO.succeed(releases),
    installFonts = (_, _) => ZIO.unit,
    expandDestination = PathExpander.expand(_, env),
  )

  /** The default dependencies with a config loader that always yields `hackConfig` under `selector`. */
  def withConfig(selector: ReleaseSelector = ReleaseSelector.Latest): AppDependencies =
    deps().copy(loadConfig = _ => ZIO.succeed(hackConfig.copy(selector = selector)))

  /** `base` with a config loader that records the path it was asked for and yields `loaded`. */
  def recordingLoad(
      base: AppDependencies,
      loaded: InstallConfig = hackConfig,
  ): (AppDependencies, AtomicReference[Option[os.Path]]) =
    val seen = AtomicReference(Option.empty[os.Path])
    val d    = base.copy(loadConfig = path => ZIO.succeed(seen.set(Some(path))).as(loaded))
    (d, seen)

  /** `base` with an installer that records the request it was handed and succeeds. */
  def recordingInstall(
      base: AppDependencies,
  ): (AppDependencies, AtomicReference[Option[InstallRequest]]) =
    val seen = AtomicReference(Option.empty[InstallRequest])
    val d    = base.copy(installFonts = (request, _) => ZIO.succeed(seen.set(Some(request))))
    (d, seen)

  /** The engine failure for family `name` whose latest-release download answered 404. */
  def download404(name: FamilyName): InstallError = InstallError.Family(
    name,
    FamilyInstallError.Download(
      ReleaseUrls.github.download(ReleaseSelector.Latest, name),
      HttpError.Status(404),
    ),
  )

  /** The engine failure for family `Inter` whose latest-release download answered 404. */
  val interDownload404: InstallError = download404(family("Inter"))

  /** What one `Cli.run` produced. */
  final case class Run(code: Int, out: String, err: String)

  def runCli(deps: AppDependencies, args: String*): UIO[Run] =
    val out = StringWriter()
    val err = StringWriter()
    Cli
      .run(args.toArray, PrintWriter(out, true), PrintWriter(err, true), deps)
      .map(code => Run(code, out.toString, err.toString))

  /** The bare `Cli.run` effect with stdout discarded and stderr captured in `err`, for tests that fork or inspect the exit. */
  def cliEffect(deps: AppDependencies, err: StringWriter, args: String*): UIO[Int] =
    Cli.run(args.toArray, PrintWriter(StringWriter(), true), PrintWriter(err, true), deps)

  def options(
      explicitConfig: Option[String] = None,
      mode: CliMode = CliMode.Install,
      dryRun: DryRun = DryRun.Disabled,
  ): CliOptions = CliOptions(explicitConfig, mode, dryRun)

  /** `Application.run` against throwaway writers, for tests that only care about the returned value. */
  def application(options: CliOptions, deps: AppDependencies): UIO[Either[AppFailure, AppOutcome]] =
    Application.run(options, deps, PrintWriter(StringWriter(), true), PrintWriter(StringWriter(), true))
