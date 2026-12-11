package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.AwaitCondition.awaitCondition
import io.worxbend.nerdfonts.TestValues.digest
import io.worxbend.nerdfonts.TestValues.family
import io.worxbend.nerdfonts.Workspace
import io.worxbend.nerdfonts.fonts.DryRun
import io.worxbend.nerdfonts.fonts.FamilyName
import io.worxbend.nerdfonts.fonts.RefreshFontCache
import io.worxbend.nerdfonts.fonts.ReleaseSelector
import io.worxbend.nerdfonts.http.ByteLimit
import io.worxbend.nerdfonts.http.HttpClient
import io.worxbend.nerdfonts.http.HttpError
import io.worxbend.nerdfonts.http.HttpRequest
import io.worxbend.nerdfonts.http.HttpResponse
import io.worxbend.nerdfonts.http.InMemoryHttpClient
import io.worxbend.nerdfonts.http.InMemoryHttpClient.Body
import io.worxbend.nerdfonts.http.InMemoryHttpClient.Response
import io.worxbend.nerdfonts.http.Overflow
import io.worxbend.nerdfonts.http.Url
import io.worxbend.nerdfonts.process.ExitStatus
import io.worxbend.nerdfonts.process.FakeProcessRunner
import io.worxbend.nerdfonts.process.FakeProcessRunner.Script
import io.worxbend.nerdfonts.process.ProcessSpec
import io.worxbend.nerdfonts.releases.ReleaseUrls

import java.io.IOException
import java.io.InputStream
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration.DurationInt
import scala.concurrent.duration.FiniteDuration

import zio.Chunk
import zio.Duration
import zio.Scope
import zio.Task
import zio.ZIO
import zio.stream.ZStream
import zio.test.Spec
import zio.test.TestAspect
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/** Every `core/install` scenario of SPEC §6, through the real engine with in-memory ports. */
object FontInstallerSuite extends ZIOSpecDefault:
  private val hack        = family("Hack")
  private val manifestUrl = ReleaseUrls.github.checksums(ReleaseSelector.Latest)
  private val noManifest  = Response.status(404)

  private def downloadUrl(name: String): Url =
    ReleaseUrls.github.download(ReleaseSelector.Latest, family(name)).url

  private def download404(name: FamilyName): InstallError = InstallError.Family(
    name,
    FamilyInstallError.Download(
      ReleaseUrls.github.download(ReleaseSelector.Latest, name),
      HttpError.Status(404),
    ),
  )

  private def started(name: FamilyName): InstallEvent =
    InstallEvent.Started(name, ReleaseUrls.github.download(ReleaseSelector.Latest, name))

  private def request(
      root: os.Path,
      families: Vector[FamilyName],
      refresh: RefreshFontCache = RefreshFontCache.Disabled,
      dryRun: DryRun = DryRun.Disabled,
  ): InstallRequest = InstallRequest(ReleaseSelector.Latest, root, families, refresh, dryRun)

  private def routes(manifest: Response, families: String*): Map[Url, Response] = families
    .map(name => downloadUrl(name) -> Response.ok(FontZips.family(name)))
    .toMap + (manifestUrl -> manifest)

  private def noFcCache: FontCacheRefresher = FcCacheRefresher(FakeProcessRunner())

  private def installer(
      ws: os.Path,
      http: HttpClient,
      limits: SizeLimits = SizeLimits.default,
      refresher: FontCacheRefresher = noFcCache,
      familyDeadline: FiniteDuration = FontInstaller.defaultFamilyDeadline,
      manifestTimeout: FiniteDuration = FontInstaller.defaultManifestTimeout,
  ): FontInstaller =
    val tmp = ws / "tmp"
    os.makeDir.all(tmp)
    FontInstaller(http, tmp, refresher, limits, familyDeadline, manifestTimeout)

  private def tempZips(ws: os.Path): Seq[String] = os.list(ws / "tmp").map(_.last)

  /** Replaces the single temp zip in `dir` with an archive that is not the download. */
  private def replaceTempZip(dir: os.Path): Task[Unit] = ZIO.attemptBlockingIO {
    val zips = os.list(dir).filter(_.last.endsWith(".zip"))
    if zips.length != 1 then throw IOException(s"expected one temp zip in $dir, found ${zips.length}")
    val zip  = zips.head
    if !os.remove(zip) then throw IOException(s"could not unlink $zip")
    os.write(zip, FontZips.deflated("Pwned.ttf" -> "pwned"))
  }

  /**
   * A body whose first read counts `started` down and then parks until the reading thread is interrupted, so
   * a test can wait until the download is really in flight.
   */
  private def signallingThenBlocking(started: CountDownLatch): Body = Body.Streamed: () =>
    new InputStream:
      override def read(): Int =
        started.countDown()
        CountDownLatch(1).await()
        -1

  private def stagingDirs(root: os.Path): Seq[String] =
    if os.exists(root) then os.list(root).map(_.last).filter(_.startsWith(".")) else Seq.empty

  private def rendered(result: Either[InstallError, Unit]): Either[String, Unit] = result.left.map(_.render)

  override def spec: Spec[TestEnvironment, Any] = suite("FontInstaller")(
    test("a dry run emits the plan and touches neither the network nor the disk"):
      Workspace.use("font-installer") { ws =>
        val root = ws / "fonts"
        val http = InMemoryHttpClient(routes(noManifest, "Hack"))
        val sink = RecordingSink()
        val req  = request(root, Vector(hack), refresh = RefreshFontCache.Enabled, dryRun = DryRun.Enabled)
        installer(ws, http).install(req, sink).either.map { result =>
          assertTrue(
            result == Right(()),
            sink.events == Vector(
              InstallEvent
                .WouldInstall(
                  hack,
                  ReleaseUrls.github.download(ReleaseSelector.Latest, hack),
                  root / "Hack",
                ),
              InstallEvent.WouldRefreshCache(root),
            ),
            http.requests == Vector.empty,
            !os.exists(root),
          )
        }
      }
    ,
    test("an installed family directory is readable by other users, not owner-only"):
      Workspace.use("font-installer") { ws =>
        val root = ws / "fonts"
        val http = InMemoryHttpClient(routes(noManifest, "Hack"))
        installer(ws, http).install(request(root, Vector(hack)), RecordingSink()).either.map { result =>
          assertTrue(
            result == Right(()),
            os.perms(root / "Hack").contains(PosixFilePermission.OTHERS_EXECUTE),
            os.perms(root / "Hack").contains(PosixFilePermission.OTHERS_READ),
          )
        }
      }
    ,
    test("a dry run with font-cache refresh disabled does not plan a refresh"):
      Workspace.use("font-installer") { ws =>
        val root = ws / "fonts"
        val http = InMemoryHttpClient(routes(noManifest, "Hack"))
        val sink = RecordingSink()
        val req  = request(root, Vector(hack), refresh = RefreshFontCache.Disabled, dryRun = DryRun.Enabled)
        installer(ws, http).install(req, sink).either.map { result =>
          assertTrue(
            result == Right(()),
            sink.events == Vector(
              InstallEvent
                .WouldInstall(hack, ReleaseUrls.github.download(ReleaseSelector.Latest, hack), root / "Hack"),
            ),
            http.requests == Vector.empty,
          )
        }
      }
    ,
    test("a destination that cannot be created fails before any HTTP call"):
      Workspace.use("font-installer") { ws =>
        val blocker = ws / "file"
        ZIO.attemptBlockingIO(os.write(blocker, "not a directory")) *> {
          val http = InMemoryHttpClient(routes(noManifest, "Hack"))
          installer(ws, http).install(request(blocker / "fonts", Vector(hack)), RecordingSink()).either.map {
            result =>
              assertTrue(
                result match
                  case Left(InstallError.Destination(root, _)) => root == blocker / "fonts"
                  case _                                       => false
                ,
                rendered(result).left.exists(_.startsWith(s"create destination ${blocker / "fonts"}: ")),
                http.requests == Vector.empty,
              )
          }
        }
      }
    ,
    test("installs a single family into <root>/<Family> and reports Started then Installed"):
      Workspace.use("font-installer") { ws =>
        val root = ws / "fonts"
        val sink = RecordingSink()
        installer(ws, InMemoryHttpClient(routes(noManifest, "Hack")))
          .install(request(root, Vector(hack)), sink)
          .either
          .map { result =>
            assertTrue(
              result == Right(()),
              os.read(root / "Hack" / "Hack.ttf") == "font",
              sink.events == Vector(
                InstallEvent.ChecksumManifestUnavailable("404 Not Found"),
                started(hack),
                InstallEvent.Installed(hack, root / "Hack"),
              ),
              tempZips(ws).isEmpty,
              stagingDirs(root).isEmpty,
            )
          }
      }
    ,
    test("installs the hashed archive when the temp zip path is replaced before extraction"):
      Workspace.use("font-installer") { ws =>
        val root   = ws / "fonts"
        val canned = InMemoryHttpClient(routes(noManifest, "Hack"))
        val http   = new HttpClient:
          def get(
              request: HttpRequest,
              limit: ByteLimit,
              overflow: Overflow,
          ): ZIO[Scope, HttpError, HttpResponse] = canned.get(request, limit, overflow).map { response =>
            if request.url == downloadUrl("Hack") then
              response.copy(body =
                response.body ++ ZStream
                  .fromZIO(replaceTempZip(ws / "tmp").orDie.as(Chunk.empty[Byte]))
                  .flatMap(ZStream.fromChunk),
              )
            else response
          }
        installer(ws, http).install(request(root, Vector(hack)), RecordingSink()).either.map { result =>
          assertTrue(
            result == Right(()),
            os.exists(root / "Hack" / "Hack.ttf") && os.read(root / "Hack" / "Hack.ttf") == "font",
            !os.exists(root / "Hack" / "Pwned.ttf"),
            tempZips(ws).isEmpty,
          )
        }
      }
    ,
    test("an upper-case .TTF entry is extracted"):
      Workspace.use("font-installer") { ws =>
        val root = ws / "fonts"
        val http = InMemoryHttpClient(
          Map(
            manifestUrl         -> noManifest,
            downloadUrl("Hack") -> Response.ok(FontZips.deflated("Hack.TTF" -> "font")),
          ),
        )
        installer(ws, http).install(request(root, Vector(hack)), RecordingSink()).either.map { result =>
          assertTrue(result == Right(()), os.exists(root / "Hack" / "Hack.TTF"))
        }
      }
    ,
    test("installs many families concurrently with every line intact and each Started before its Installed"):
      Workspace.use("font-installer") { ws =>
        val root              = ws / "fonts"
        val names             = Vector("Hack", "JetBrainsMono", "FiraCode", "Inter", "Noto")
        val families          = names.map(family)
        val sink              = RecordingSink()
        val downloads         = names.map(downloadUrl).toSet
        val canned            = InMemoryHttpClient(routes(noManifest, names*))
        val inFlight          = AtomicInteger(0)
        val release           = CountDownLatch(1)
        // Bodies elsewhere in this suite are four-byte zips that complete in microseconds, so the workers
        // rarely overlap and the "unsynchronised RecordingSink shows corruption" invariant is barely
        // exercised. Gating every download behind one latch, opened only once all four workers have reached
        // it, forces them to finish together instead.
        val gated: HttpClient = new HttpClient:
          def get(
              request: HttpRequest,
              limit: ByteLimit,
              overflow: Overflow,
          ): ZIO[Scope, HttpError, HttpResponse] =
            if downloads.contains(request.url) then
              ZIO.succeed(inFlight.incrementAndGet()) *>
                ZIO.attemptBlockingInterrupt(release.await()).orDie *>
                canned.get(request, limit, overflow)
            else canned.get(request, limit, overflow)
        for
          fiber   <- installer(ws, gated).install(request(root, families), sink).fork
          _       <- awaitCondition("four downloads to be in flight"):
                       inFlight.get() >= math.min(FontInstaller.maxConcurrentInstalls, names.size)
          _       <- ZIO.succeed(release.countDown())
          outcome <- fiber.join.either.timeout(zio.Duration.fromScala(5.seconds))
        yield
          val perFamily = families.forall { name =>
            val startedAt   = sink.events.indexOf(started(name))
            val installedAt = sink.events.indexOf(InstallEvent.Installed(name, root / name.value))
            val font        = os.read(root / name.value / s"${name.value}.ttf")
            font == "font" && startedAt >= 0 && installedAt > startedAt
          }
          assertTrue(
            outcome == Some(Right(())),
            perFamily,
            sink.events.size == 1 + 2 * names.size,
            sink.events.distinct.size == sink.events.size,
          )
      }
    ,
    test("one failing family fails the run, names the family, and leaves the finished family installed"):
      Workspace.use("font-installer") { ws =>
        val root     = ws / "fonts"
        val inter    = family("Inter")
        val hackDone = CountDownLatch(1)
        val canned   =
          InMemoryHttpClient(routes(noManifest, "Hack") + (downloadUrl("Inter") -> Response.status(404)))
        val http     = GatedHttpClient(canned, Map(downloadUrl("Inter") -> hackDone))
        val sink     = RecordingSink(event =>
          if event == InstallEvent.Installed(hack, root / "Hack") then hackDone.countDown(),
        )
        installer(ws, http).install(request(root, Vector(hack, inter)), sink).either.map { result =>
          assertTrue(
            result == Left(download404(inter)),
            rendered(result) == Left(
              "install Nerd Font family Inter: download https://github.com/ryanoasis/nerd-fonts/releases/latest/download/Inter.zip: 404 Not Found",
            ),
            os.read(root / "Hack" / "Hack.ttf") == "font",
            !os.exists(root / "Inter"),
          )
        }
      }
    ,
    test("a failing sibling interrupts a still-downloading family, which cleans up and is not installed"):
      Workspace.use("font-installer") { ws =>
        val root        = ws / "fonts"
        val inter       = family("Inter")
        // Inter's 404 is held until Hack's body is actually being read, so the failure always interrupts a
        // download in flight rather than one that has not started yet.
        val hackStarted = CountDownLatch(1)
        val canned      = InMemoryHttpClient(
          Map(
            manifestUrl          -> noManifest,
            downloadUrl("Hack")  -> Response.Served(200, Map.empty, signallingThenBlocking(hackStarted)),
            downloadUrl("Inter") -> Response.status(404),
          ),
        )
        val http        = GatedHttpClient(canned, Map(downloadUrl("Inter") -> hackStarted))
        installer(ws, http)
          .install(request(root, Vector(hack, inter)), RecordingSink())
          .either
          .timeout(zio.Duration.fromScala(5.seconds))
          .map { outcome =>
            assertTrue(
              outcome == Some(Left(download404(inter))),
              canned.requests.exists(_.url == downloadUrl("Hack")),
              tempZips(ws).isEmpty,
              stagingDirs(root).isEmpty,
              !os.exists(root / "Hack"),
            )
          }
      }
    ,
    test("an interrupted family's response scope is closed by the time install returns"):
      Workspace.use("font-installer") { ws =>
        val root        = ws / "fonts"
        val inter       = family("Inter")
        val hackStarted = CountDownLatch(1)
        val closed      = AtomicBoolean(false)
        val canned      = InMemoryHttpClient(
          Map(
            manifestUrl          -> noManifest,
            downloadUrl("Hack")  -> Response.Served(200, Map.empty, signallingThenBlocking(hackStarted)),
            downloadUrl("Inter") -> Response.status(404),
          ),
        )
        // Registers a finalizer in the response `Scope`, so the test sees when the connection would close.
        val tracking    = new HttpClient:
          def get(
              request: HttpRequest,
              limit: ByteLimit,
              overflow: Overflow,
          ): ZIO[Scope, HttpError, HttpResponse] =
            if request.url == downloadUrl("Hack") then
              ZIO.addFinalizer(ZIO.succeed(closed.set(true))) *> canned.get(request, limit, overflow)
            else canned.get(request, limit, overflow)
        val http        = GatedHttpClient(tracking, Map(downloadUrl("Inter") -> hackStarted))
        installer(ws, http)
          .install(request(root, Vector(hack, inter)), RecordingSink())
          .either
          .timeout(zio.Duration.fromScala(5.seconds))
          .map { outcome =>
            assertTrue(
              outcome == Some(Left(download404(inter))),
              closed.get(),
            )
          }
      }
    ,
    test("keeps the existing family directory when extraction fails"):
      Workspace.use("font-installer") { ws =>
        val root = ws / "fonts"
        ZIO.attemptBlockingIO(os.write(root / "Hack" / "old.ttf", "old", createFolders = true)) *> {
          val http = InMemoryHttpClient(
            Map(manifestUrl -> noManifest, downloadUrl("Hack") -> Response.ok(FontZips.noFonts)),
          )
          installer(ws, http).install(request(root, Vector(hack)), RecordingSink()).either.map { result =>
            val noFontFiles = result match
              case Left(
                    InstallError
                      .Family(`hack`, FamilyInstallError.Extraction(_, _, ArchiveError.NoFontFiles(_))),
                  ) => true
              case _ => false
            assertTrue(
              noFontFiles,
              os.read(root / "Hack" / "old.ttf") == "old",
              stagingDirs(root).isEmpty,
              tempZips(ws).isEmpty,
            )
          }
        }
      }
    ,
    test("replaces an existing family directory after a successful extraction"):
      Workspace.use("font-installer") { ws =>
        val root = ws / "fonts"
        ZIO.attemptBlockingIO(os.write(root / "Hack" / "old.ttf", "old", createFolders = true)) *>
          installer(ws, InMemoryHttpClient(routes(noManifest, "Hack")))
            .install(request(root, Vector(hack)), RecordingSink())
            .either
            .map { result =>
              assertTrue(
                result == Right(()),
                os.list(root / "Hack").map(_.last) == Seq("Hack.ttf"),
                !os.exists(root / "Hack.old"),
              )
            }
      }
    ,
    test("a matching checksum installs without a warning"):
      Workspace.use("font-installer") { ws =>
        val root     = ws / "fonts"
        val zip      = FontZips.family("Hack")
        val manifest = Response.ok(s"${FontZips.digest(zip).value}  Hack.zip\n")
        val sink     = RecordingSink()
        val http     = InMemoryHttpClient(Map(manifestUrl -> manifest, downloadUrl("Hack") -> Response.ok(zip)))
        installer(ws, http).install(request(root, Vector(hack)), sink).either.map { result =>
          assertTrue(
            result == Right(()),
            os.exists(root / "Hack" / "Hack.ttf"),
            sink.events.collectFirst { case e: InstallEvent.ChecksumManifestUnavailable => e }.isEmpty,
          )
        }
      }
    ,
    test("a checksum mismatch is fatal, names the family twice, and installs nothing"):
      Workspace.use("font-installer") { ws =>
        val root     = ws / "fonts"
        val zip      = FontZips.family("Hack")
        val manifest = Response.ok(s"${"a" * 64}  Hack.zip\n")
        val http     = InMemoryHttpClient(Map(manifestUrl -> manifest, downloadUrl("Hack") -> Response.ok(zip)))
        installer(ws, http).install(request(root, Vector(hack)), RecordingSink()).either.map { result =>
          assertTrue(
            rendered(result) == Left(
              s"install Nerd Font family Hack: checksum mismatch for Hack: downloaded sha256 ${FontZips.digest(zip).value}, expected ${"a" * 64}",
            ),
            !os.exists(root / "Hack"),
            tempZips(ws).isEmpty,
          )
        }
      }
    ,
    test("a manifest without an entry for the family installs it unverified and without a warning"):
      Workspace.use("font-installer") { ws =>
        val root     = ws / "fonts"
        val sink     = RecordingSink()
        val manifest = Response.ok(s"${"b" * 64}  JetBrainsMono.zip\n")
        installer(ws, InMemoryHttpClient(routes(manifest, "Hack")))
          .install(request(root, Vector(hack)), sink)
          .either
          .map { result =>
            assertTrue(
              result == Right(()),
              os.read(root / "Hack" / "Hack.ttf") == "font",
              sink.events == Vector(
                started(hack),
                InstallEvent.Installed(hack, root / "Hack"),
              ),
            )
          }
      }
    ,
    test("a missing manifest warns with the status line and proceeds"):
      Workspace.use("font-installer") { ws =>
        val root = ws / "fonts"
        val sink = RecordingSink()
        val http = InMemoryHttpClient(routes(Response.status(403), "Hack"))
        installer(ws, http).install(request(root, Vector(hack)), sink).either.map { result =>
          assertTrue(
            result == Right(()),
            sink.events.headOption == Some(InstallEvent.ChecksumManifestUnavailable("403 Forbidden")),
            os.exists(root / "Hack" / "Hack.ttf"),
          )
        }
      }
    ,
    test("a manifest reset mid-stream warns with its cause and installs anyway"):
      Workspace.use("font-installer") { ws =>
        val root         = ws / "fonts"
        val sink         = RecordingSink()
        val resetPartway = Body.failingAfter(2, "Connection reset", okByte = 'a'.toInt)
        val http         = InMemoryHttpClient(
          Map(
            manifestUrl         -> Response.Served(200, Map.empty, resetPartway),
            downloadUrl("Hack") -> Response.ok(FontZips.family("Hack")),
          ),
        )
        installer(ws, http).install(request(root, Vector(hack)), sink).either.map { result =>
          assertTrue(
            result == Right(()),
            sink.events.headOption == Some(InstallEvent.ChecksumManifestUnavailable("Connection reset")),
            os.exists(root / "Hack" / "Hack.ttf"),
          )
        }
      }
    ,
    test("a manifest transport failure warns with its cause"):
      Workspace.use("font-installer") { ws =>
        val sink = RecordingSink()
        val http = InMemoryHttpClient(routes(Response.transport("dial tcp: connection refused"), "Hack"))
        installer(ws, http).install(request(ws / "fonts", Vector(hack)), sink).either.map { result =>
          assertTrue(
            result == Right(()),
            sink.events.headOption == Some(
              InstallEvent.ChecksumManifestUnavailable("dial tcp: connection refused"),
            ),
          )
        }
      }
    ,
    test("a truncated manifest keeps the digests parsed before the cut"):
      Workspace.use("font-installer") { ws =>
        val firstLine = s"${"a" * 64}  Hack.zip\n"
        val manifest  = Response.ok(firstLine + s"${"b" * 64}  JetBrainsMono.zip\n")
        val limits    = SizeLimits(manifest = ByteLimit.bytes(firstLine.length.toLong + 20))
        val sink      = RecordingSink()
        val http      = InMemoryHttpClient(
          Map(manifestUrl -> manifest, downloadUrl("Hack") -> Response.ok(FontZips.family("Hack"))),
        )
        installer(ws, http, limits).install(request(ws / "fonts", Vector(hack)), sink).either.map { result =>
          assertTrue(
            result == Left(
              InstallError.Family(
                hack,
                FamilyInstallError
                  .ChecksumMismatch(FontZips.digest(FontZips.family("Hack")), digest("a" * 64)),
              ),
            ),
            sink.events.collectFirst { case e: InstallEvent.ChecksumManifestUnavailable => e }.isEmpty,
          )
        }
      }
    ,
    test("an oversize Content-Length is rejected with the declared size"):
      Workspace.use("font-installer") { ws =>
        val root = ws / "fonts"
        val http = InMemoryHttpClient(
          Map(manifestUrl -> noManifest, downloadUrl("Hack") -> Response.okDeclaring(9999999L, Array.empty)),
        )
        installer(ws, http, SizeLimits(download = ByteLimit.bytes(10)))
          .install(request(root, Vector(hack)), RecordingSink())
          .either
          .map { result =>
            assertTrue(
              rendered(result) == Left(
                s"install Nerd Font family Hack: download ${downloadUrl("Hack").value}: size 9999999 bytes exceeds 10 byte limit",
              ),
              !os.exists(root / "Hack"),
            )
          }
      }
    ,
    test("an oversize stream is rejected with the bare limit"):
      Workspace.use("font-installer") { ws =>
        val root = ws / "fonts"
        val http = InMemoryHttpClient(routes(noManifest, "Hack"))
        installer(ws, http, SizeLimits(download = ByteLimit.bytes(10)))
          .install(request(root, Vector(hack)), RecordingSink())
          .either
          .map { result =>
            assertTrue(
              rendered(result) == Left(
                s"install Nerd Font family Hack: download ${downloadUrl("Hack").value}: exceeds 10 byte limit",
              ),
              !os.exists(root / "Hack"),
              tempZips(ws).isEmpty,
            )
          }
      }
    ,
    test("a transport failure renders download <url>: <cause> and leaves no family directory"):
      Workspace.use("font-installer") { ws =>
        val root = ws / "fonts"
        val http = InMemoryHttpClient(
          Map(
            manifestUrl         -> noManifest,
            downloadUrl("Hack") -> Response.transport("simulated network failure"),
          ),
        )
        installer(ws, http).install(request(root, Vector(hack)), RecordingSink()).either.map { result =>
          assertTrue(
            rendered(result) == Left(
              s"install Nerd Font family Hack: download ${downloadUrl("Hack").value}: simulated network failure",
            ),
            !os.exists(root / "Hack"),
          )
        }
      }
    ,
    test("a body that fails mid-stream is a copy failure naming the temp zip"):
      Workspace.use("font-installer") { ws =>
        val root    = ws / "fonts"
        val failing = Body.Streamed(() =>
          new InputStream:
            override def read(): Int = throw IOException("simulated network failure"),
        )
        val http    = InMemoryHttpClient(
          Map(manifestUrl -> noManifest, downloadUrl("Hack") -> Response.Served(200, Map.empty, failing)),
        )
        installer(ws, http).install(request(root, Vector(hack)), RecordingSink()).either.map { result =>
          val message =
            rendered(result).left.getOrElse(throw AssertionError(s"expected a failure, got $result"))
          assertTrue(
            message.startsWith(
              s"install Nerd Font family Hack: copy download ${downloadUrl("Hack").value} to ${ws / "tmp"}/nerd-font-",
            ),
            message.endsWith(".zip: simulated network failure"),
            tempZips(ws).isEmpty,
          )
        }
      }
    ,
    test("a temp directory that does not exist fails with create temporary zip file"):
      Workspace.use("font-installer") { ws =>
        val http   = InMemoryHttpClient(routes(noManifest, "Hack"))
        val engine = FontInstaller(http, ws / "missing-tmp", noFcCache)
        engine.install(request(ws / "fonts", Vector(hack)), RecordingSink()).either.map { result =>
          assertTrue(
            rendered(result).left
              .exists(_.startsWith("install Nerd Font family Hack: create temporary zip file: ")),
          )
        }
      }
    ,
    test("duplicate families collapse into one download"):
      Workspace.use("font-installer") { ws =>
        val http = InMemoryHttpClient(routes(noManifest, "Hack"))
        installer(ws, http)
          .install(request(ws / "fonts", Vector(hack, hack, hack)), RecordingSink())
          .either
          .map { result =>
            assertTrue(result == Right(()), http.requests.map(_.url).count(_ == downloadUrl("Hack")) == 1)
          }
      }
    ,
    test("a missing fc-cache warns and succeeds without running anything"):
      Workspace.use("font-installer") { ws =>
        val root   = ws / "fonts"
        val runner = FakeProcessRunner()
        val sink   = RecordingSink()
        val req    = request(root, Vector(hack), refresh = RefreshFontCache.Enabled)
        installer(ws, InMemoryHttpClient(routes(noManifest, "Hack")), refresher = FcCacheRefresher(runner))
          .install(req, sink)
          .either
          .map { result =>
            assertTrue(
              result == Right(()),
              sink.events.lastOption == Some(InstallEvent.FontCacheUnavailable),
              runner.calls == Vector.empty,
            )
          }
      }
    ,
    test("a successful fc-cache run is bracketed by Refreshing and Refreshed"):
      Workspace.use("font-installer") { ws =>
        val root   = ws / "fonts"
        val runner = FakeProcessRunner(
          Vector(Script.succeeding(Vector("fc-cache"))),
          Map("fc-cache" -> os.Path("/usr/bin/fc-cache")),
        )
        val sink   = RecordingSink()
        val req    = request(root, Vector(hack), refresh = RefreshFontCache.Enabled)
        installer(ws, InMemoryHttpClient(routes(noManifest, "Hack")), refresher = FcCacheRefresher(runner))
          .install(req, sink)
          .either
          .map { result =>
            assertTrue(
              result == Right(()),
              sink.events.takeRight(2) == Vector(
                InstallEvent.RefreshingFontCache(root),
                InstallEvent.FontCacheRefreshed,
              ),
              runner.calls == Vector(ProcessSpec(Vector("fc-cache", "-f", root.toString))),
            )
          }
      }
    ,
    test("a failed family install never refreshes the font cache"):
      Workspace.use("font-installer") { ws =>
        val root   = ws / "fonts"
        val runner = FakeProcessRunner(
          Vector(Script.succeeding(Vector("fc-cache"))),
          Map("fc-cache" -> os.Path("/usr/bin/fc-cache")),
        )
        val sink   = RecordingSink()
        val http   =
          InMemoryHttpClient(Map(manifestUrl -> noManifest, downloadUrl("Hack") -> Response.status(404)))
        val req    = request(root, Vector(hack), refresh = RefreshFontCache.Enabled)
        installer(ws, http, refresher = FcCacheRefresher(runner)).install(req, sink).either.map { result =>
          assertTrue(
            result == Left(download404(hack)),
            runner.calls == Vector.empty,
            !sink.events.contains(InstallEvent.RefreshingFontCache(root)),
          )
        }
      }
    ,
    test("a non-zero fc-cache exit fails the run with run fc-cache"):
      Workspace.use("font-installer") { ws =>
        val root   = ws / "fonts"
        val runner = FakeProcessRunner(
          Vector(Script.exiting(Vector("fc-cache"), 1)),
          Map("fc-cache" -> os.Path("/usr/bin/fc-cache")),
        )
        val req    = request(root, Vector(hack), refresh = RefreshFontCache.Enabled)
        installer(ws, InMemoryHttpClient(routes(noManifest, "Hack")), refresher = FcCacheRefresher(runner))
          .install(req, RecordingSink())
          .either
          .map { result =>
            assertTrue(
              result == Left(InstallError.FontCache(root, FontCacheError.Exit(ExitStatus.of(1)))),
              rendered(result) == Left(s"run fc-cache for $root: exit status 1"),
            )
          }
      }
    ,
    test(
      "interrupting the installing thread mid-download cleans up, keeps the old fonts, and does not deadlock",
    ):
      Workspace.use("font-installer") { ws =>
        val root = ws / "fonts"
        ZIO.attemptBlockingIO(os.write(root / "Hack" / "old.ttf", "old", createFolders = true)) *> {
          val http   = InMemoryHttpClient(
            Map(
              manifestUrl         -> noManifest,
              downloadUrl("Hack") -> Response.Served(200, Map.empty, Body.blockingUntilInterrupted),
            ),
          )
          val engine = installer(ws, http)
          for
            fiber <- engine.install(request(root, Vector(hack)), RecordingSink()).fork
            _     <- awaitCondition("the download to start")(http.requests.exists(_.url == downloadUrl("Hack")))
            exit  <- fiber.interrupt
          yield assertTrue(
            exit.isInterrupted,
            tempZips(ws).isEmpty,
            stagingDirs(root).isEmpty,
            os.read(root / "Hack" / "old.ttf") == "old",
          )
        }
      }
    ,
    test("the per-family deadline yields TimedOut with the temp zip removed"):
      Workspace.use("font-installer") { ws =>
        val root = ws / "fonts"
        val http = InMemoryHttpClient(
          Map(
            manifestUrl         -> noManifest,
            downloadUrl("Hack") -> Response.Served(200, Map.empty, Body.blockingUntilInterrupted),
          ),
        )
        installer(ws, http, familyDeadline = 200.millis)
          .install(request(root, Vector(hack)), RecordingSink())
          .either
          .map { result =>
            assertTrue(
              result == Left(InstallError.Family(hack, FamilyInstallError.TimedOut(200.millis))),
              rendered(result) == Left("install Nerd Font family Hack: timed out after 200 milliseconds"),
              tempZips(ws).isEmpty,
              stagingDirs(root).isEmpty,
            )
          }
      }
    ,
    test("a stalled manifest fetch warns with the timeout and proceeds"):
      Workspace.use("font-installer") { ws =>
        val root = ws / "fonts"
        val sink = RecordingSink()
        val http = InMemoryHttpClient(
          Map(
            manifestUrl         -> Response.Served(200, Map.empty, Body.blockingUntilInterrupted),
            downloadUrl("Hack") -> Response.ok(FontZips.family("Hack")),
          ),
        )
        installer(ws, http, manifestTimeout = 100.millis)
          .install(request(root, Vector(hack)), sink)
          .either
          .map { result =>
            assertTrue(
              result == Right(()),
              sink.events.headOption == Some(
                InstallEvent.ChecksumManifestUnavailable("timed out after 100 milliseconds"),
              ),
              os.exists(root / "Hack" / "Hack.ttf"),
            )
          }
      },
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(Duration.fromSeconds(60))
