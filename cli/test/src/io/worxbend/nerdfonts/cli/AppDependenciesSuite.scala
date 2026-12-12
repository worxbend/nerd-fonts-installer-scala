package io.worxbend.nerdfonts.cli

import io.worxbend.nerdfonts.TestValues.family
import io.worxbend.nerdfonts.TestValues.tag
import io.worxbend.nerdfonts.Workspace
import io.worxbend.nerdfonts.cli.Fakes.*
import io.worxbend.nerdfonts.config.DiscoveredConfig
import io.worxbend.nerdfonts.environment.ColourMode
import io.worxbend.nerdfonts.environment.Environment
import io.worxbend.nerdfonts.environment.EnvironmentError
import io.worxbend.nerdfonts.fonts.DestinationPath
import io.worxbend.nerdfonts.fonts.DryRun
import io.worxbend.nerdfonts.fonts.RefreshFontCache
import io.worxbend.nerdfonts.fonts.ReleaseSelector
import io.worxbend.nerdfonts.http.ByteLimit
import io.worxbend.nerdfonts.http.HttpError
import io.worxbend.nerdfonts.http.InMemoryHttpClient
import io.worxbend.nerdfonts.http.InMemoryHttpClient.Response
import io.worxbend.nerdfonts.http.Url
import io.worxbend.nerdfonts.install.FamilyInstallError
import io.worxbend.nerdfonts.install.InstallError
import io.worxbend.nerdfonts.install.InstallEvent
import io.worxbend.nerdfonts.install.InstallEventSink
import io.worxbend.nerdfonts.install.InstallRequest
import io.worxbend.nerdfonts.install.SizeLimits
import io.worxbend.nerdfonts.process.FakeProcessRunner
import io.worxbend.nerdfonts.process.FakeProcessRunner.Script
import io.worxbend.nerdfonts.process.ProcessSpec
import io.worxbend.nerdfonts.releases.GitHubReleaseCatalogue
import io.worxbend.nerdfonts.releases.Release
import io.worxbend.nerdfonts.releases.ReleaseError
import io.worxbend.nerdfonts.releases.ReleaseUrls
import io.worxbend.nerdfonts.releases.Sha256Digest

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

import scala.util.Using

import zio.ZIO
import zio.durationInt
import zio.test.Spec
import zio.test.TestAspect
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/**
 * The composition root wiring: `production` URL-hook dry-run checks plus deterministic `fromPorts` tests
 * against in-memory HTTP and process ports without starting Netty or probing `System.console()`.
 */
object AppDependenciesSuite extends ZIOSpecDefault:
  private val tempDir = os.Path("/tmp")

  private val request = InstallRequest(
    ReleaseSelector.Latest,
    os.Path("/fonts"),
    Vector(family("Hack")),
    RefreshFontCache.Disabled,
    DryRun.Enabled,
  )

  private val singleReleaseJson =
    """[{"name":"v3.4.0","tag_name":"v3.4.0","draft":false,"assets":[{"name":"Hack.zip"}]}]"""

  private def releasePageUrl(page: Int): Url = Url(
    s"${GitHubReleaseCatalogue.defaultBaseUrl.value}?page=$page&per_page=${GitHubReleaseCatalogue.perPage}",
  )

  private def familyZip(name: String): Array[Byte] =
    val buffer = ByteArrayOutputStream()
    Using.resource(ZipOutputStream(buffer)): zip =>
      zip.putNextEntry(ZipEntry(s"$name.ttf"))
      zip.write("font".getBytes(StandardCharsets.UTF_8))
      zip.closeEntry()
    buffer.toByteArray

  private def sha256Hex(bytes: Array[Byte]): String =
    Sha256Digest.fromBytes(MessageDigest.getInstance("SHA-256").digest(bytes)).value

  private def plannedUrls(
      variables: Map[String, String],
  ): ZIO[Any, Throwable, (Either[InstallError, Unit], Vector[String])] = ZIO.scoped:
    for
      deps   <- AppDependencies.production(environment(variables), tempDir)
      seen    = AtomicReference(Vector.empty[String])
      sink    = new InstallEventSink:
                  def emit(event: InstallEvent): Unit = event match
                    case InstallEvent.WouldInstall(_, url, _) => val _ = seen.updateAndGet(_ :+ url.value)
                    case _                                    => ()
      result <- deps.installFonts(request, sink).either
    yield (result, seen.get)

  override def spec: Spec[TestEnvironment, Any] = suite("AppDependencies")(
    test("production builds release URLs against GitHub by default"):
      plannedUrls(Map.empty).map((result, urls) =>
        assertTrue(
          result == Right(()),
          urls == Vector("https://github.com/ryanoasis/nerd-fonts/releases/latest/download/Hack.zip"),
        ),
      )
    ,
    test("production honours the undocumented base URL test hook"):
      plannedUrls(Map(AppDependencies.baseUrlVariable -> "http://127.0.0.1:9/releases/")).map(
        (result, urls) =>
          assertTrue(
            result == Right(()),
            urls == Vector("http://127.0.0.1:9/releases/latest/download/Hack.zip"),
          ),
      )
    ,
    test("a blank base URL variable keeps the GitHub base"):
      plannedUrls(Map(AppDependencies.baseUrlVariable -> "  ")).map((result, urls) =>
        assertTrue(
          result == Right(()),
          urls == Vector("https://github.com/ryanoasis/nerd-fonts/releases/latest/download/Hack.zip"),
        ),
      )
    ,
    test("fromPorts enables ANSI colour when consoleAttached is true"):
      AppDependencies
        .fromPorts(
          environment(),
          tempDir,
          InMemoryHttpClient(Map.empty),
          FakeProcessRunner(),
          consoleAttached = true,
        )
        .map(deps => assertTrue(deps.colours == ColourMode.Ansi))
    ,
    test("fromPorts uses plain output when consoleAttached is false"):
      AppDependencies
        .fromPorts(
          environment(),
          tempDir,
          InMemoryHttpClient(Map.empty),
          FakeProcessRunner(),
          consoleAttached = false,
        )
        .map(deps => assertTrue(deps.colours == ColourMode.Plain))
    ,
    test("fromPorts suppresses ANSI colour when NO_COLOR is set even if consoleAttached is true"):
      AppDependencies
        .fromPorts(
          environment(Map("NO_COLOR" -> "1")),
          tempDir,
          InMemoryHttpClient(Map.empty),
          FakeProcessRunner(),
          consoleAttached = true,
        )
        .map(deps => assertTrue(deps.colours == ColourMode.Plain))
    ,
    test("fromPorts lists releases through the supplied HttpClient"):
      val page1 = releasePageUrl(1)
      val page2 = releasePageUrl(2)
      val http  = InMemoryHttpClient(Map(page1 -> Response.ok(singleReleaseJson), page2 -> Response.ok("[]")))
      for
        deps   <- AppDependencies.fromPorts(
                    environment(),
                    tempDir,
                    http,
                    FakeProcessRunner(),
                    consoleAttached = false,
                  )
        result <- deps.listReleases().either
      yield assertTrue(
        result == Right(Vector(Release("v3.4.0", tag("v3.4.0"), Vector("Hack")))),
        http.requests.map(_.url) == Vector(page1, page2),
      )
    ,
    test("fromPorts passes limits.apiPage to the release catalogue"):
      val page1        = releasePageUrl(1)
      val apiPageLimit = ByteLimit.bytes(16)
      val http         = InMemoryHttpClient(Map(page1 -> Response.ok(singleReleaseJson)))
      for
        deps   <- AppDependencies.fromPorts(
                    environment(),
                    tempDir,
                    http,
                    FakeProcessRunner(),
                    consoleAttached = false,
                    limits = SizeLimits(apiPage = apiPageLimit),
                  )
        result <- deps.listReleases().either
      yield assertTrue(result == Left(ReleaseError.Http(HttpError.TooLarge(apiPageLimit, None))))
    ,
    test("fromPorts installs fonts against the supplied urls and refreshes fc-cache via ProcessRunner"):
      Workspace.use("app-deps-install"): ws =>
        val stagingTemp = ws / "tmp"
        val dest        = ws / "fonts"
        os.makeDir.all(stagingTemp)
        val hack        = family("Hack")
        val customUrls  = ReleaseUrls(Url("https://mirror.example/releases"))
        val zipBytes    = familyZip("Hack")
        val manifestUrl = customUrls.checksums(ReleaseSelector.Latest)
        val downloadUrl = customUrls.download(ReleaseSelector.Latest, hack)
        val manifest    = s"${sha256Hex(zipBytes)}  Hack.zip\n"
        val http        = InMemoryHttpClient(
          Map(manifestUrl -> Response.ok(manifest), downloadUrl.url -> Response.ok(zipBytes)),
        )
        val processes   = FakeProcessRunner(
          Vector(Script.succeeding(Vector("fc-cache"))),
          Map("fc-cache" -> os.Path("/usr/bin/fc-cache")),
        )
        val events      = AtomicReference(Vector.empty[InstallEvent])
        val sink        = new InstallEventSink:
          def emit(event: InstallEvent): Unit =
            val _ = events.updateAndGet(_ :+ event)
        for
          deps   <- AppDependencies.fromPorts(
                      environment(),
                      stagingTemp,
                      http,
                      processes,
                      consoleAttached = false,
                      urls = customUrls,
                    )
          result <- deps
                      .installFonts(
                        InstallRequest(
                          ReleaseSelector.Latest,
                          dest,
                          Vector(hack),
                          RefreshFontCache.Enabled,
                          DryRun.Disabled,
                        ),
                        sink,
                      )
                      .either
        yield assertTrue(
          result == Right(()),
          os.exists(dest / "Hack" / "Hack.ttf"),
          http.requests.map(_.url) == Vector(manifestUrl, downloadUrl.url),
          processes.calls == Vector(ProcessSpec(Vector("fc-cache", "-f", dest.toString))),
          events.get == Vector(
            InstallEvent.Started(hack, downloadUrl),
            InstallEvent.Installed(hack, dest / "Hack"),
            InstallEvent.RefreshingFontCache(dest),
            InstallEvent.FontCacheRefreshed,
          ),
        )
    ,
    test("fromPorts forwards limits.download to the font installer"):
      Workspace.use("app-deps-limit"): ws =>
        val stagingTemp   = ws / "tmp"
        val dest          = ws / "fonts"
        os.makeDir.all(stagingTemp)
        val hack          = family("Hack")
        val customUrls    = ReleaseUrls(Url("https://mirror.example/releases"))
        val zipBytes      = familyZip("Hack")
        val downloadLimit = ByteLimit.bytes(4)
        val downloadUrl   = customUrls.download(ReleaseSelector.Latest, hack)
        val http          = InMemoryHttpClient(
          Map(
            customUrls.checksums(ReleaseSelector.Latest) -> Response.status(404),
            downloadUrl.url                              -> Response.ok(zipBytes),
          ),
        )
        val processes     = FakeProcessRunner(
          Vector(Script.succeeding(Vector("fc-cache"))),
          Map("fc-cache" -> os.Path("/usr/bin/fc-cache")),
        )
        val sink          = new InstallEventSink:
          def emit(event: InstallEvent): Unit = ()
        for
          deps   <- AppDependencies.fromPorts(
                      environment(),
                      stagingTemp,
                      http,
                      processes,
                      consoleAttached = false,
                      limits = SizeLimits(download = downloadLimit),
                      urls = customUrls,
                    )
          result <- deps
                      .installFonts(
                        InstallRequest(
                          ReleaseSelector.Latest,
                          dest,
                          Vector(hack),
                          RefreshFontCache.Enabled,
                          DryRun.Disabled,
                        ),
                        sink,
                      )
                      .either
        yield assertTrue(
          result == Left(
            InstallError.Family(
              hack,
              FamilyInstallError.Download(downloadUrl, HttpError.TooLarge(downloadLimit, None)),
            ),
          ),
          processes.calls.isEmpty,
        )
    ,
    test("fromPorts expands destination paths against the supplied Environment"):
      val tildePath    = DestinationPath.parse("~/fonts").getOrElse(throw AssertionError("bad dest"))
      val relativePath = DestinationPath.parse("local-fonts").getOrElse(throw AssertionError("bad dest"))
      for
        deps     <- AppDependencies.fromPorts(
                      environment(),
                      tempDir,
                      InMemoryHttpClient(Map.empty),
                      FakeProcessRunner(),
                      consoleAttached = false,
                    )
        tilde    <- deps.expandDestination(tildePath).either
        relative <- deps.expandDestination(relativePath).either
      yield assertTrue(tilde == Right(home / "fonts"), relative == Right(cwd / "local-fonts"))
    ,
    test("fromPorts wires configCandidates, discoverConfig and loadConfig against the supplied Environment"):
      Workspace.use("app-deps-config"): ws =>
        val workDir    = ws / "work"
        val homeDir    = ws / "home"
        os.makeDir.all(workDir)
        os.makeDir.all(homeDir)
        val configFile = workDir / "nerd-fonts-installer.yaml"
        os.write(
          configFile,
          "release: latest\ndestination: /tmp/fonts\nrefresh_font_cache: true\nfamilies:\n  - Hack\n",
        )
        val env        =
          Environment.fixed(Map.empty, homeDirectory = Some(homeDir), workingDirectory = Right(workDir))
        for
          deps       <- AppDependencies.fromPorts(
                          env,
                          tempDir,
                          InMemoryHttpClient(Map.empty),
                          FakeProcessRunner(),
                          consoleAttached = false,
                        )
          candidates <- deps.configCandidates()
          discovered <- deps.discoverConfig().either
          loaded     <- deps.loadConfig(configFile).either
        yield assertTrue(
          candidates.headOption.contains(configFile),
          discovered == Right(Some(DiscoveredConfig(configFile, hackConfig))),
          loaded == Right(hackConfig),
        )
    ,
    test("fromPorts and configCandidates return Vector.empty when workingDirectory fails"):
      val env =
        Environment.fixed(workingDirectory = Left(EnvironmentError.NoWorkingDirectory("cwd unavailable")))
      for
        direct <- AppDependencies.configCandidates(env)
        deps   <- AppDependencies.fromPorts(
                    env,
                    tempDir,
                    InMemoryHttpClient(Map.empty),
                    FakeProcessRunner(),
                    consoleAttached = false,
                  )
        wired  <- deps.configCandidates()
      yield assertTrue(direct == Vector.empty, wired == Vector.empty),
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)
