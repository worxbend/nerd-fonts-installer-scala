package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.AwaitCondition.awaitCondition
import io.worxbend.nerdfonts.Permissions.readOnly
import io.worxbend.nerdfonts.Permissions.skipAsRoot
import io.worxbend.nerdfonts.TestValues.digest
import io.worxbend.nerdfonts.TestValues.family
import io.worxbend.nerdfonts.TestValues.tag
import io.worxbend.nerdfonts.Workspace
import io.worxbend.nerdfonts.fonts.DryRun
import io.worxbend.nerdfonts.fonts.FamilyName
import io.worxbend.nerdfonts.fonts.RefreshFontCache
import io.worxbend.nerdfonts.fonts.ReleaseSelector
import io.worxbend.nerdfonts.http.ByteLimit
import io.worxbend.nerdfonts.http.HttpClient
import io.worxbend.nerdfonts.http.HttpError
import io.worxbend.nerdfonts.http.InMemoryHttpClient
import io.worxbend.nerdfonts.http.InMemoryHttpClient.Body
import io.worxbend.nerdfonts.http.InMemoryHttpClient.Response
import io.worxbend.nerdfonts.http.StallingResponse
import io.worxbend.nerdfonts.http.Url
import io.worxbend.nerdfonts.process.ExitStatus
import io.worxbend.nerdfonts.process.FakeProcessRunner
import io.worxbend.nerdfonts.process.FakeProcessRunner.Script
import io.worxbend.nerdfonts.process.ProcessError
import io.worxbend.nerdfonts.process.ProcessSpec
import io.worxbend.nerdfonts.releases.DownloadUrl
import io.worxbend.nerdfonts.releases.ReleaseUrls

import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.duration.DurationInt
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.IterableHasAsScala

import zio.Chunk
import zio.Clock
import zio.Duration
import zio.Fiber
import zio.Promise
import zio.Ref
import zio.Task
import zio.UIO
import zio.ZIO
import zio.ZLayer
import zio.stream.ZStream
import zio.test.Annotations
import zio.test.Live
import zio.test.SmartAssertionOps
import zio.test.Spec
import zio.test.TestAspect
import zio.test.TestClock
import zio.test.TestEnvironment
import zio.test.TestLensAnyOps
import zio.test.TestLensEitherOps
import zio.test.TestResult
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/** Every `core/install` scenario of SPEC §6, through the real engine with in-memory ports. */
object FontInstallerSuite extends ZIOSpecDefault:
  private val hack        = family("Hack")
  private val manifestUrl = ReleaseUrls.github.checksums(ReleaseSelector.Latest)
  private val noManifest  = Response.status(404)

  private def latestDownload(name: FamilyName): DownloadUrl =
    ReleaseUrls.github.download(ReleaseSelector.Latest, name)

  private def downloadUrl(name: String): Url = latestDownload(family(name)).url

  private def download404(name: FamilyName): InstallError = InstallError.Family(
    name,
    FamilyInstallError.Download(latestDownload(name), HttpError.Status(404)),
  )

  private def started(name: FamilyName): InstallEvent = InstallEvent.Started(name, latestDownload(name))

  private def request(
      root: os.Path,
      families: Vector[FamilyName],
      refresh: RefreshFontCache = RefreshFontCache.Disabled,
      dryRun: DryRun = DryRun.Disabled,
      selector: ReleaseSelector = ReleaseSelector.Latest,
  ): InstallRequest = InstallRequest(selector, root, families, refresh, dryRun)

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
      urls: ReleaseUrls = ReleaseUrls.github,
  ): FontInstaller =
    val tmp = ws / "tmp"
    os.makeDir.all(tmp)
    FontInstaller(http, tmp, refresher, limits, familyDeadline, manifestTimeout, urls = urls)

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

  private def inWorkspace(test: (os.Path, os.Path) => Task[TestResult]): Task[TestResult] =
    Workspace.use("font-installer")(ws => test(ws, ws / "fonts"))

  private def fcCacheAnswering(script: Script): FakeProcessRunner =
    FakeProcessRunner(Vector(script), Map("fc-cache" -> os.Path("/usr/bin/fc-cache")))

  /**
   * Advances `clock` through sleeps strictly before `ceiling` until `fiber` completes, yielding on the live
   * clock whenever `fiber` is still transitioning between a wake-up and its next sleep or completion.
   */
  private def advanceSleepsBefore(
      clock: TestClock,
      live: Live,
      ceiling: Instant,
      fiber: Fiber[Any, Any],
  ): UIO[Unit] = fiber.poll.flatMap:
    case Some(_) => ZIO.unit
    case None    =>
      for
        sleeps <- clock.sleeps
        _      <- sleeps.filter(_.isBefore(ceiling)).minOption match
                    case Some(target) =>
                      for
                        now  <- clock.instant
                        delta = java.time.Duration.between(now, target)
                        _    <- clock.adjust(if delta.isNegative then java.time.Duration.ZERO else delta)
                      yield ()
                    case None         => ZIO.yieldNow *> live.provide(ZIO.sleep(zio.Duration.fromScala(1.millis)))
        _      <- advanceSleepsBefore(clock, live, ceiling, fiber)
      yield ()

  /**
   * Serves `body` as Hack's download and checks the run fails with a copy error naming the temp zip, that
   * the temp zip is gone, and that no family directory was created.
   */
  private def copyFailure(body: Body): Task[TestResult] = inWorkspace { (ws, root) =>
    val http = InMemoryHttpClient(
      Map(manifestUrl -> noManifest, downloadUrl("Hack") -> Response.Served(200, Map.empty, body)),
    )
    installer(ws, http).install(request(root, Vector(hack)), RecordingSink()).either.map { result =>
      val renderedResult = rendered(result)
      assertTrue(
        renderedResult.isLeft,
        renderedResult.left.exists(message =>
          message.startsWith(
            s"install Nerd Font family Hack: copy download ${downloadUrl("Hack").value} to ${ws / "tmp"}/nerd-font-",
          ) && message.endsWith(".zip: simulated network failure"),
        ),
        tempZips(ws).isEmpty,
        !os.exists(root / "Hack"),
      )
    }
  }

  override def spec: Spec[TestEnvironment, Any] = suite("FontInstaller")(
    test("a dry run emits the plan and touches neither the network nor the disk"):
      inWorkspace { (ws, root) =>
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
                  latestDownload(hack),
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
      inWorkspace { (ws, root) =>
        val http          = InMemoryHttpClient(routes(noManifest, "Hack"))
        // The 0755 request is masked by the host umask, so compare against a directory created the same way.
        val makeReference = ZIO.attemptBlockingIO(
          os.temp.dir(
            dir = ws,
            prefix = "reference-",
            deleteOnExit = false,
            perms = os.PermSet.fromString("rwxr-xr-x"),
          ),
        )
        makeReference.flatMap { reference =>
          installer(ws, http).install(request(root, Vector(hack)), RecordingSink()).either.map { result =>
            assertTrue(
              result == Right(()),
              os.perms(root / "Hack") == os.perms(reference),
            )
          }
        }
      }
    ,
    test("a dry run with font-cache refresh disabled does not plan a refresh"):
      inWorkspace { (ws, root) =>
        val http = InMemoryHttpClient(routes(noManifest, "Hack"))
        val sink = RecordingSink()
        val req  = request(root, Vector(hack), refresh = RefreshFontCache.Disabled, dryRun = DryRun.Enabled)
        installer(ws, http).install(req, sink).either.map { result =>
          assertTrue(
            result == Right(()),
            sink.events == Vector(
              InstallEvent
                .WouldInstall(hack, latestDownload(hack), root / "Hack"),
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
                result.is(_.left.subtype[InstallError.Destination]).root == blocker / "fonts",
                rendered(result).left.exists(_.startsWith(s"create destination ${blocker / "fonts"}: ")),
                http.requests == Vector.empty,
              )
          }
        }
      }
    ,
    test("installs a single family into <root>/<Family> and reports Started then Installed"):
      inWorkspace { (ws, root) =>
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
      inWorkspace { (ws, root) =>
        val canned = InMemoryHttpClient(routes(noManifest, "Hack"))
        val http   = TappedHttpClient(canned): (request, answer) =>
          if request.url == downloadUrl("Hack") then
            answer.map(response =>
              response.copy(body =
                response.body ++ ZStream
                  .fromZIO(replaceTempZip(ws / "tmp").orDie.as(Chunk.empty[Byte]))
                  .flatMap(ZStream.fromChunk),
              ),
            )
          else answer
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
      inWorkspace { (ws, root) =>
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
    test("installs many families concurrently with every line intact and each Started before its Installed")(
      inWorkspace { (ws, root) =>
        val names     = Vector("Hack", "JetBrainsMono", "FiraCode", "Inter", "Noto")
        val families  = names.map(family)
        val sink      = RecordingSink()
        val downloads = names.map(downloadUrl).toSet
        val canned    = InMemoryHttpClient(routes(noManifest, names*))
        val inFlight  = AtomicInteger(0)
        val release   = CountDownLatch(1)
        // Bodies elsewhere in this suite are four-byte zips that complete in microseconds, so the workers
        // rarely overlap and the "unsynchronised RecordingSink shows corruption" invariant is barely
        // exercised. Gating every download behind one latch, opened only once all four workers have reached
        // it, forces them to finish together instead.
        val gated     = TappedHttpClient(canned): (request, answer) =>
          if downloads.contains(request.url) then
            ZIO.succeed(inFlight.incrementAndGet()) *>
              ZIO.attemptBlockingInterrupt(release.await()).orDie *>
              answer
          else answer
        for
          fiber   <- installer(ws, gated).install(request(root, families), sink).fork
          _       <- awaitCondition("four downloads to be in flight"):
                       inFlight.get() >= math.min(FontInstaller.maxConcurrentInstalls, names.size)
          // The grace period gives a fifth worker time to enter if the cap were missing; no permit frees
          // before the release, so a correct engine stays at exactly four.
          _       <- ZIO.sleep(zio.Duration.fromMillis(200))
          peak    <- ZIO.succeed(inFlight.get())
          _       <- ZIO.succeed(release.countDown())
          outcome <- fiber.join.either.timeout(zio.Duration.fromScala(5.seconds))
        yield
          val perFamily = names.map { name =>
            val startedAt   = sink.events.indexOf(started(family(name)))
            val installedAt = sink.events.indexOf(InstallEvent.Installed(family(name), root / name))
            val fontFile    = root / name / s"$name.ttf"
            val font        = Option.when(os.exists(fontFile))(os.read(fontFile))
            name -> (startedAt >= 0, installedAt > startedAt, font)
          }.toMap
          assertTrue(
            outcome == Some(Right(())),
            peak == FontInstaller.maxConcurrentInstalls,
            perFamily == names.map(_ -> (true, true, Some("font"))).toMap,
            sink.events.size == 1 + 2 * names.size,
            sink.events.distinct.size == sink.events.size,
          )
      },
    ) @@ TestAspect.withLiveClock,
    test("one failing family fails the run, names the family, and leaves the finished family installed"):
      inWorkspace { (ws, root) =>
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
    test("a failing sibling interrupts a still-downloading family, which cleans up and is not installed")(
      inWorkspace { (ws, root) =>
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
      },
    ) @@ TestAspect.withLiveClock,
    test("an interrupted family's response scope is closed by the time install returns")(
      inWorkspace { (ws, root) =>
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
        val tracking    = TappedHttpClient(canned): (request, answer) =>
          if request.url == downloadUrl("Hack") then ZIO.addFinalizer(ZIO.succeed(closed.set(true))) *> answer
          else answer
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
      },
    ) @@ TestAspect.withLiveClock,
    test("an interrupted family's response scope closes only after its uninterruptible step has finished"):
      inWorkspace { (ws, root) =>
        val inter       = family("Inter")
        val hackBlocked = CountDownLatch(1)
        val stamps      = ConcurrentLinkedQueue[String]()
        val canned      =
          InMemoryHttpClient(routes(noManifest, "Hack") + (downloadUrl("Inter") -> Response.status(404)))
        // Hack's body ends in a masked step that waits until sibling cancellation delivers a pending
        // interrupt; the response finalizer must not run until that step is done, or the outer scope would
        // race in-flight work.
        val blockedStep = (
          ZIO.succeed(hackBlocked.countDown()) *>
            (ZIO.yieldNow *> ZIO.descriptorWith(d => ZIO.succeed(d.interrupters.nonEmpty)))
              .repeatUntil(identity) *>
            ZIO.succeed(stamps.add("blocked-step-done"))
        ).uninterruptible
        val tracking    = TappedHttpClient(canned): (request, answer) =>
          if request.url == downloadUrl("Hack") then
            ZIO.addFinalizer(ZIO.succeed(stamps.add("response-finalizer"))) *>
              answer.map(response =>
                response.copy(body =
                  response.body ++ ZStream
                    .fromZIO(blockedStep.as(Chunk.empty[Byte]))
                    .flatMap(ZStream.fromChunk),
                ),
              )
          else answer
        val http        = GatedHttpClient(tracking, Map(downloadUrl("Inter") -> hackBlocked))
        installer(ws, http)
          .install(request(root, Vector(hack, inter)), RecordingSink())
          .either
          .map { result =>
            assertTrue(
              result == Left(download404(inter)),
              stamps.asScala.toList == List("blocked-step-done", "response-finalizer"),
              tempZips(ws).isEmpty,
              stagingDirs(root).isEmpty,
            )
          }
      }
    ,
    test("a root where the staging directory cannot be created fails with Staging and removes the temp zip")(
      inWorkspace { (ws, root) =>
        ZIO.attemptBlockingIO(os.makeDir.all(root)) *>
          readOnly(root) {
            val http = InMemoryHttpClient(routes(noManifest, "Hack"))
            installer(ws, http).install(request(root, Vector(hack)), RecordingSink()).either.map { result =>
              assertTrue(
                result
                  .is(_.left.subtype[InstallError.Family])
                  .cause
                  .is(_.subtype[FamilyInstallError.Staging])
                  .root == root,
                tempZips(ws).isEmpty,
                os.list(root).isEmpty,
              )
            }
          }
      },
    ) @@ skipAsRoot,
    test("keeps the existing family directory when extraction fails"):
      inWorkspace { (ws, root) =>
        ZIO.attemptBlockingIO(os.write(root / "Hack" / "old.ttf", "old", createFolders = true)) *> {
          val http = InMemoryHttpClient(
            Map(manifestUrl -> noManifest, downloadUrl("Hack") -> Response.ok(FontZips.noFonts)),
          )
          installer(ws, http).install(request(root, Vector(hack)), RecordingSink()).either.map { result =>
            assertTrue(
              result.is(_.left.subtype[InstallError.Family]).name == hack,
              result
                .is(_.left.subtype[InstallError.Family])
                .cause
                .is(_.subtype[FamilyInstallError.Extraction])
                .cause
                .is(_.subtype[ArchiveError.NoFontFiles].anything),
              os.read(root / "Hack" / "old.ttf") == "old",
              stagingDirs(root).isEmpty,
              tempZips(ws).isEmpty,
            )
          }
        }
      }
    ,
    test("an extraction failure after staging has extracted files removes staging and the temp zip"):
      inWorkspace { (ws, root) =>
        val limits = SizeLimits(fontFile = ByteLimit.bytes(8))
        val zip    = FontZips.deflated("Ok.ttf" -> "font", "TooBig.ttf" -> "this font exceeds eight bytes")
        val http   = InMemoryHttpClient(Map(manifestUrl -> noManifest, downloadUrl("Hack") -> Response.ok(zip)))
        ZIO.attemptBlockingIO(os.write(root / "Hack" / "old.ttf", "old", createFolders = true)) *>
          installer(ws, http, limits).install(request(root, Vector(hack)), RecordingSink()).either.map {
            result =>
              assertTrue(
                result.is(_.left.subtype[InstallError.Family]).name == hack,
                result
                  .is(_.left.subtype[InstallError.Family])
                  .cause
                  .is(_.subtype[FamilyInstallError.Extraction])
                  .cause == ArchiveError.Entry(
                  "TooBig.ttf",
                  ArchiveEntryError.Oversize("TooBig.ttf", ByteLimit.bytes(8)),
                ),
                os.read(root / "Hack" / "old.ttf") == "old",
                stagingDirs(root).isEmpty,
                tempZips(ws).isEmpty,
              )
          }
      }
    ,
    test("a swap failure after extraction removes the populated staging directory and the temp zip")(
      inWorkspace { (ws, root) =>
        val staleBackup = root / "Hack.old"
        ZIO.attemptBlockingIO {
          os.write(root / "Hack" / "old.ttf", "old", createFolders = true)
          os.write(staleBackup / "stale.ttf", "stale", createFolders = true)
        } *>
          readOnly(staleBackup) {
            val http = InMemoryHttpClient(routes(noManifest, "Hack"))
            installer(ws, http).install(request(root, Vector(hack)), RecordingSink()).either.map { result =>
              assertTrue(
                result.is(_.left.subtype[InstallError.Family]).name == hack,
                result
                  .is(_.left.subtype[InstallError.Family])
                  .cause
                  .is(_.subtype[FamilyInstallError.Swap])
                  .cause
                  .is(_.subtype[SwapError.RemoveBackup])
                  .backup == staleBackup,
                os.read(root / "Hack" / "old.ttf") == "old",
                stagingDirs(root).isEmpty,
                tempZips(ws).isEmpty,
              )
            }
          }
      },
    ) @@ skipAsRoot,
    test("replaces an existing family directory after a successful extraction"):
      inWorkspace { (ws, root) =>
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
      inWorkspace { (ws, root) =>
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
      inWorkspace { (ws, root) =>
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
    test("a checksum mismatch leaves a pre-existing family directory untouched"):
      inWorkspace { (ws, root) =>
        val zip      = FontZips.family("Hack")
        val manifest = Response.ok(s"${"a" * 64}  Hack.zip\n")
        val http     = InMemoryHttpClient(Map(manifestUrl -> manifest, downloadUrl("Hack") -> Response.ok(zip)))
        ZIO.attemptBlockingIO(os.write(root / "Hack" / "old.ttf", "old", createFolders = true)) *>
          installer(ws, http).install(request(root, Vector(hack)), RecordingSink()).either.map { result =>
            assertTrue(
              result == Left(
                InstallError.Family(
                  hack,
                  FamilyInstallError.ChecksumMismatch(FontZips.digest(zip), digest("a" * 64)),
                ),
              ),
              os.read(root / "Hack" / "old.ttf") == "old",
              !os.exists(root / "Hack" / "Hack.ttf"),
              stagingDirs(root).isEmpty,
              tempZips(ws).isEmpty,
            )
          }
      }
    ,
    test("installing an empty family list creates the root, fetches the manifest, and succeeds"):
      inWorkspace { (ws, root) =>
        val sink = RecordingSink()
        val http = InMemoryHttpClient(Map(manifestUrl -> Response.ok("")))
        installer(ws, http).install(request(root, Vector.empty), sink).either.map { result =>
          assertTrue(
            result == Right(()),
            os.isDir(root),
            os.list(root).isEmpty,
            sink.events.isEmpty,
            http.requests.map(_.url) == Vector(manifestUrl),
            tempZips(ws).isEmpty,
          )
        }
      }
    ,
    test("a manifest without an entry for the family installs it unverified and without a warning"):
      inWorkspace { (ws, root) =>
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
      inWorkspace { (ws, root) =>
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
      inWorkspace { (ws, root) =>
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
      inWorkspace { (ws, root) =>
        val sink = RecordingSink()
        val http = InMemoryHttpClient(routes(Response.transport("dial tcp: connection refused"), "Hack"))
        installer(ws, http).install(request(root, Vector(hack)), sink).either.map { result =>
          assertTrue(
            result == Right(()),
            sink.events.headOption == Some(
              InstallEvent.ChecksumManifestUnavailable("dial tcp: connection refused"),
            ),
          )
        }
      }
    ,
    test("a tagged install verifies against the tagged release's manifest"):
      inWorkspace { (ws, root) =>
        val tagged   = ReleaseSelector.Tagged(tag("v3.4.0"))
        val manifest = ReleaseUrls.github.checksums(tagged)
        val download = ReleaseUrls.github.download(tagged, hack).url
        val zip      = FontZips.family("Hack")
        val http     = InMemoryHttpClient(
          Map(
            manifest -> Response.ok(s"${"a" * 64}  Hack.zip\n"),
            download -> Response.ok(zip),
          ),
        )
        installer(ws, http)
          .install(request(root, Vector(hack), selector = tagged), RecordingSink())
          .either
          .map { result =>
            assertTrue(
              result == Left(
                InstallError.Family(
                  hack,
                  FamilyInstallError.ChecksumMismatch(FontZips.digest(zip), digest("a" * 64)),
                ),
              ),
              http.requests.map(_.url) == Vector(manifest, download),
            )
          }
      }
    ,
    test("an injected ReleaseUrls base serves both the manifest and the zip"):
      inWorkspace { (ws, root) =>
        val mirror   = ReleaseUrls(Url("http://mirror.test/"))
        val manifest = mirror.checksums(ReleaseSelector.Latest)
        val download = mirror.download(ReleaseSelector.Latest, hack).url
        val http     = InMemoryHttpClient(
          Map(manifest -> noManifest, download -> Response.ok(FontZips.family("Hack"))),
        )
        installer(ws, http, urls = mirror).install(request(root, Vector(hack)), RecordingSink()).either.map {
          result =>
            assertTrue(
              result == Right(()),
              http.requests.map(_.url) == Vector(manifest, download),
            )
        }
      }
    ,
    test("plan names exactly the URLs and targets a real install fetches and writes, under an injected base"):
      inWorkspace { (ws, root) =>
        val mirror   = ReleaseUrls(Url("http://mirror.test/"))
        val manifest = mirror.checksums(ReleaseSelector.Latest)
        val download = mirror.download(ReleaseSelector.Latest, hack)
        val http     = InMemoryHttpClient(
          Map(manifest -> noManifest, download.url -> Response.ok(FontZips.family("Hack"))),
        )
        val engine   = installer(ws, http, urls = mirror)
        val plan     = engine.plan(request(root, Vector(hack)))
        engine.install(request(root, Vector(hack)), RecordingSink()).either.map { result =>
          assertTrue(
            plan.families == Vector(PlannedFamily(hack, download, root / "Hack")),
            result == Right(()),
            http.requests.map(_.url).filterNot(_ == manifest) == plan.families.map(_.url.url),
            plan.families.forall(planned => os.isFile(planned.targetDir / "Hack.ttf")),
          )
        }
      }
    ,
    test("a truncated manifest keeps the digests parsed before the cut"):
      inWorkspace { (ws, root) =>
        val firstLine = s"${"a" * 64}  Hack.zip\n"
        val manifest  = Response.ok(firstLine + s"${"b" * 64}  JetBrainsMono.zip\n")
        val limits    = SizeLimits(manifest = ByteLimit.bytes(firstLine.length.toLong + 20))
        val sink      = RecordingSink()
        val zip       = FontZips.family("Hack")
        val http      = InMemoryHttpClient(
          Map(manifestUrl -> manifest, downloadUrl("Hack") -> Response.ok(zip)),
        )
        installer(ws, http, limits).install(request(root, Vector(hack)), sink).either.map { result =>
          assertTrue(
            result == Left(
              InstallError.Family(
                hack,
                FamilyInstallError.ChecksumMismatch(FontZips.digest(zip), digest("a" * 64)),
              ),
            ),
            sink.events.collectFirst { case e: InstallEvent.ChecksumManifestUnavailable => e }.isEmpty,
          )
        }
      }
    ,
    test("a manifest declaring more than the 1 MiB limit warns with its size and installs unverified"):
      inWorkspace { (ws, root) =>
        val sink     = RecordingSink()
        val body     = s"${"a" * 64}  Hack.zip\n".getBytes(StandardCharsets.UTF_8)
        val manifest = Response.okDeclaring(2L * 1024L * 1024L, body)
        installer(ws, InMemoryHttpClient(routes(manifest, "Hack")))
          .install(request(root, Vector(hack)), sink)
          .either
          .map { result =>
            assertTrue(
              result == Right(()),
              os.read(root / "Hack" / "Hack.ttf") == "font",
              sink.events == Vector(
                InstallEvent.ChecksumManifestUnavailable("size 2097152 bytes exceeds 1048576 byte limit"),
                started(hack),
                InstallEvent.Installed(hack, root / "Hack"),
              ),
            )
          }
      }
    ,
    test("an oversize Content-Length is rejected with the declared size"):
      inWorkspace { (ws, root) =>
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
      inWorkspace { (ws, root) =>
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
      inWorkspace { (ws, root) =>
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
      copyFailure(Body.failingAfter(64, "simulated network failure"))
    ,
    test("a body that fails on its first read is a copy failure naming the temp zip"):
      copyFailure(Body.failingAfter(0, "simulated network failure"))
    ,
    test("a temp directory that does not exist fails with create temporary zip file"):
      inWorkspace { (ws, root) =>
        val http   = InMemoryHttpClient(routes(noManifest, "Hack"))
        val engine = FontInstaller(http, ws / "missing-tmp", noFcCache)
        engine.install(request(root, Vector(hack)), RecordingSink()).either.map { result =>
          assertTrue(
            rendered(result).left
              .exists(_.startsWith("install Nerd Font family Hack: create temporary zip file: ")),
          )
        }
      }
    ,
    test("duplicate families collapse into one download"):
      inWorkspace { (ws, root) =>
        val http = InMemoryHttpClient(routes(noManifest, "Hack"))
        installer(ws, http)
          .install(request(root, Vector(hack, hack, hack)), RecordingSink())
          .either
          .map { result =>
            assertTrue(result == Right(()), http.requests.map(_.url).count(_ == downloadUrl("Hack")) == 1)
          }
      }
    ,
    test("a missing fc-cache warns and succeeds without running anything"):
      inWorkspace { (ws, root) =>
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
      inWorkspace { (ws, root) =>
        val runner = fcCacheAnswering(Script.succeeding(Vector("fc-cache")))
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
      inWorkspace { (ws, root) =>
        val runner = fcCacheAnswering(Script.succeeding(Vector("fc-cache")))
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
      inWorkspace { (ws, root) =>
        val runner = fcCacheAnswering(Script.exiting(Vector("fc-cache"), 1))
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
    test("a failed fc-cache launch fails the run with FontCache"):
      inWorkspace { (ws, root) =>
        val error  = ProcessError.Failed("fc-cache", "permission denied")
        val runner = fcCacheAnswering(Script.failing(Vector("fc-cache"), error))
        val sink   = RecordingSink()
        val req    = request(root, Vector(hack), refresh = RefreshFontCache.Enabled)
        installer(ws, InMemoryHttpClient(routes(noManifest, "Hack")), refresher = FcCacheRefresher(runner))
          .install(req, sink)
          .either
          .map { result =>
            assertTrue(
              result == Left(InstallError.FontCache(root, FontCacheError.Launch(error))),
              rendered(result) == Left(s"run fc-cache for $root: fc-cache: permission denied"),
              sink.events.takeRight(1) == Vector(InstallEvent.RefreshingFontCache(root)),
            )
          }
      }
    ,
    test(
      "interrupting the installing thread mid-download cleans up, keeps the old fonts, and does not deadlock",
    ):
      inWorkspace { (ws, root) =>
        ZIO.attemptBlockingIO(os.write(root / "Hack" / "old.ttf", "old", createFolders = true)) *> {
          val started = CountDownLatch(1)
          val http    = InMemoryHttpClient(
            Map(
              manifestUrl         -> noManifest,
              downloadUrl("Hack") -> Response.Served(200, Map.empty, signallingThenBlocking(started)),
            ),
          )
          val engine  = installer(ws, http)
          for
            fiber <- engine.install(request(root, Vector(hack)), RecordingSink()).fork
            _     <- ZIO.attemptBlockingInterrupt(started.await()).orDie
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
    test("interrupting the install while the staging directory exists removes it and the temp zip"):
      inWorkspace { (ws, root) =>
        val http = InMemoryHttpClient(routes(noManifest, "Hack"))
        for
          stagingCreated <- Promise.make[Nothing, Unit]
          fiber          <- installer(ws, http)
                              .install(
                                request(root, Vector(hack)),
                                RecordingSink(),
                                onStaging = stagingCreated.succeed(()) *> ZIO.never,
                              )
                              .fork
          _              <- stagingCreated.await
          stagingExists   = stagingDirs(root).nonEmpty
          exit           <- fiber.interrupt
        yield assertTrue(
          stagingExists,
          exit.isInterrupted,
          stagingDirs(root).isEmpty,
          tempZips(ws).isEmpty,
          !os.exists(root / "Hack"),
        )
      }
    ,
    test("the per-family deadline yields TimedOut with the temp zip removed")(
      inWorkspace { (ws, root) =>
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
      },
    ) @@ TestAspect.withLiveClock,
    test("a per-family deadline on a stalling download ends its read before the response scope closes")(
      inWorkspace { (ws, root) =>
        for
          started <- Promise.make[Nothing, Unit]
          log     <- Ref.make(Vector.empty[String])
          canned   = InMemoryHttpClient(Map(manifestUrl -> noManifest))
          http     = TappedHttpClient(canned): (request, answer) =>
                       if request.url == downloadUrl("Hack") then StallingResponse(started, log) else answer
          result  <- installer(ws, http, familyDeadline = 200.millis)
                       .install(request(root, Vector(hack)), RecordingSink())
                       .either
          entries <- log.get
        yield assertTrue(
          result == Left(InstallError.Family(hack, FamilyInstallError.TimedOut(200.millis))),
          entries == Vector("read-ended", "closed"),
          tempZips(ws).isEmpty,
          stagingDirs(root).isEmpty,
          !os.exists(root / "Hack"),
        )
      },
    ) @@ TestAspect.withLiveClock,
    test("a per-family deadline on a stalling download cancels an in-flight sibling and cleans up"):
      ZIO.serviceWithZIO[Live] { live =>
        inWorkspace { (ws, root) =>
          val inter         = family("Inter")
          val firstFamily   = AtomicReference[Option[FamilyName]](None)
          val releaseSecond = CountDownLatch(1)
          val sink          = RecordingSink:
            case InstallEvent.Started(name, _) =>
              if !firstFamily.compareAndSet(None, Some(name)) then releaseSecond.await()
            case _                             => ()
          // Use an isolated `TestClock` with empty `Annotations` so `adjust` does not block waiting for the
          // `ZIO.blocking` sink latch (`releaseSecond.await()`) to suspend before the stagger is adjusted.
          ZIO
            .scoped {
              ((Annotations.live ++ ZLayer.succeed(live)) >>> TestClock.default).build.flatMap { env =>
                val clock = env.get[TestClock]
                ZIO.withClock(clock):
                  for
                    hackStarted    <- Promise.make[Nothing, Unit]
                    hackLog        <- Ref.make(Vector.empty[String])
                    interStarted   <- Promise.make[Nothing, Unit]
                    interLog       <- Ref.make(Vector.empty[String])
                    canned          = InMemoryHttpClient(Map(manifestUrl -> noManifest))
                    http            = TappedHttpClient(canned): (request, answer) =>
                                        if request.url == downloadUrl("Hack") then StallingResponse(hackStarted, hackLog)
                                        else if request.url == downloadUrl("Inter") then
                                          StallingResponse(interStarted, interLog)
                                        else answer
                    start          <- clock.instant
                    installFiber   <- installer(ws, http, familyDeadline = 450.millis)
                                        .install(request(root, Vector(hack, inter)), sink)
                                        .either
                                        .fork
                    _              <- hackStarted.await.raceFirst(interStarted.await)
                    _              <- clock.sleeps.repeatUntil(
                                        _.exists(t => t.isAfter(start) && !t.isAfter(start.plusMillis(450))),
                                      )
                    _              <- clock.adjust(zio.Duration.fromScala(300.millis))
                    _              <- ZIO.succeed(releaseSecond.countDown())
                    _              <- hackStarted.await *> interStarted.await
                    deadlineSleeps <-
                      clock.sleeps
                        .map(
                          _.filter(t => t.isAfter(start) && !t.isAfter(start.plusSeconds(1))).distinct,
                        )
                        .repeatUntil(_.size == 2)
                    secondExpiry    = deadlineSleeps.max
                    _              <- advanceSleepsBefore(clock, live, secondExpiry, installFiber)
                    result         <- installFiber.join
                    hackRunning    <- hackStarted.isDone
                    interRunning   <- interStarted.isDone
                    hackEntries    <- hackLog.get
                    interEntries   <- interLog.get
                  yield
                    val started = sink.events.collect { case InstallEvent.Started(name, _) => name }
                    assertTrue(
                      started.size == 2,
                      firstFamily
                        .get()
                        .exists(name =>
                          result == Left(InstallError.Family(name, FamilyInstallError.TimedOut(450.millis))),
                        ),
                      hackRunning,
                      interRunning,
                      hackEntries == Vector("read-ended", "closed"),
                      interEntries == Vector("read-ended", "closed"),
                      tempZips(ws).isEmpty,
                      stagingDirs(root).isEmpty,
                      !os.exists(root / "Hack"),
                      !os.exists(root / "Inter"),
                    )
              }
            }
            .ensuring(ZIO.succeed(releaseSecond.countDown()))
        }
      }
    ,
    test("a stalled manifest fetch warns with the timeout and proceeds")(
      inWorkspace { (ws, root) =>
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
    ) @@ TestAspect.withLiveClock,
    test("an interrupted manifest fetch ends its read before the response scope closes")(
      inWorkspace { (ws, root) =>
        for
          started <- Promise.make[Nothing, Unit]
          log     <- Ref.make(Vector.empty[String])
          canned   = InMemoryHttpClient(routes(noManifest, "Hack"))
          http     = TappedHttpClient(canned): (request, answer) =>
                       if request.url == manifestUrl then StallingResponse(started, log) else answer
          fiber   <- installer(ws, http).install(request(root, Vector(hack)), RecordingSink()).fork
          _       <- started.await
          _       <- fiber.interrupt
          entries <- log.get
        yield assertTrue(entries == Vector("read-ended", "closed"))
      },
    ) @@ TestAspect.withLiveClock,
    test("a per-family deadline expiring after staging exists removes staging and the temp zip"):
      inWorkspace { (ws, root) =>
        val http = InMemoryHttpClient(routes(noManifest, "Hack"))
        ZIO.attemptBlockingIO(os.write(root / "Hack" / "old.ttf", "old", createFolders = true)) *> {
          for
            stagingCreated <- Promise.make[Nothing, Unit]
            start          <- Clock.instant
            fiber          <- installer(ws, http, familyDeadline = 400.millis)
                                .install(
                                  request(root, Vector(hack)),
                                  RecordingSink(),
                                  onStaging = stagingCreated.succeed(()) *> ZIO.never,
                                )
                                .either
                                .fork
            _              <- stagingCreated.await
            stagingExists   = stagingDirs(root).nonEmpty
            _              <- TestClock.sleeps.repeatUntil(
                                _.exists(t => t.isAfter(start) && !t.isAfter(start.plusMillis(400))),
                              )
            _              <- TestClock.adjust(zio.Duration.fromScala(400.millis + 1.milli))
            result         <- fiber.join
          yield assertTrue(
            stagingExists,
            result == Left(InstallError.Family(hack, FamilyInstallError.TimedOut(400.millis))),
            stagingDirs(root).isEmpty,
            tempZips(ws).isEmpty,
            os.read(root / "Hack" / "old.ttf") == "old",
          )
        }
      },
  ) @@ TestAspect.timeout(Duration.fromSeconds(60))
