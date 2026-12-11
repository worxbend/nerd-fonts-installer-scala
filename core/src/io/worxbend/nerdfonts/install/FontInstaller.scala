package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.Diagnostics
import io.worxbend.nerdfonts.fonts.DryRun
import io.worxbend.nerdfonts.fonts.FamilyName
import io.worxbend.nerdfonts.fonts.RefreshFontCache
import io.worxbend.nerdfonts.fonts.ReleaseSelector
import io.worxbend.nerdfonts.http.HttpClient
import io.worxbend.nerdfonts.http.HttpError
import io.worxbend.nerdfonts.http.HttpRequest
import io.worxbend.nerdfonts.http.Overflow
import io.worxbend.nerdfonts.releases.ChecksumManifest
import io.worxbend.nerdfonts.releases.ReleaseUrls
import io.worxbend.nerdfonts.releases.Sha256Digest

import scala.concurrent.duration.DurationInt
import scala.concurrent.duration.FiniteDuration

import zio.Duration
import zio.IO
import zio.Scope
import zio.Semaphore
import zio.UIO
import zio.ZIO

/**
 * The install engine: download, verify, extract and atomically install each family, up to four at a time.
 *
 * Depends only on ports and values (`HttpClient`, `FontCacheRefresher`, `SizeLimits`, a temp directory), never
 * on the environment, so a run is reproducible from its `InstallRequest`. Everything it says goes through the
 * caller's `InstallEventSink`; everything that can fail comes back as an `InstallError`. Per-family paths are
 * disjoint across distinct family names (`<root>/<Family>`, its own staging directory, its own `.old`), which
 * is what makes the fan-out safe. The one exception, a family literally named `<F>.old` colliding with
 * `<F>`'s backup, is documented in ARCHITECTURE invariant 13; upstream ships none.
 * The concurrency semantics — first failure cancels in-flight siblings, finished families stay installed —
 * come straight from `ZIO.foreachPar`, whose own first-failure-interrupts-the-rest behaviour needs no extra
 * signal of our own (§6.5).
 */
final class FontInstaller(
    http: HttpClient,
    tempDir: os.Path,
    refresher: FontCacheRefresher,
    limits: SizeLimits = SizeLimits.default,
    familyDeadline: FiniteDuration = FontInstaller.defaultFamilyDeadline,
    manifestTimeout: FiniteDuration = FontInstaller.defaultManifestTimeout,
    urls: ReleaseUrls = ReleaseUrls.github,
):

  /** The plan a run follows; pure, so a dry run and the real run cannot disagree. */
  def plan(request: InstallRequest): InstallPlan = InstallPlan.of(request, urls)

  /**
   * Runs `request` and reports progress through `sink`.
   *
   * A dry run emits only `WouldInstall` (one per family) and `WouldRefreshCache`, and touches neither the disk
   * nor the network. A real run fails with exactly one `InstallError`: the first failing family interrupts its
   * in-flight siblings (§6.5), while families that already finished stay installed. An interrupted family has
   * its temp zip and staging directory removed but leaves `<root>` and any existing `<root>/<Family>` in place
   * (§6.3, §6.8). `sink.emit` calls are serialised, so the sink sees one call at a time, in order.
   */
  def install(request: InstallRequest, sink: InstallEventSink): IO[InstallError, Unit] =
    val planned = plan(request)
    request.dryRun match
      case DryRun.Enabled  => describe(planned, request, sink)
      case DryRun.Disabled => execute(planned, request, sink)

  private def describe(plan: InstallPlan, request: InstallRequest, sink: InstallEventSink): UIO[Unit] =
    ZIO.foreachDiscard(plan.families)(family =>
      ZIO.succeed(sink.emit(InstallEvent.WouldInstall(family.name, family.url, family.targetDir))),
    ) *> describeCacheRefresh(request, sink)

  private def describeCacheRefresh(request: InstallRequest, sink: InstallEventSink): UIO[Unit] =
    request.refreshFontCache match
      case RefreshFontCache.Enabled  => ZIO.succeed(sink.emit(InstallEvent.WouldRefreshCache(request.root)))
      case RefreshFontCache.Disabled => ZIO.unit

  // One semaphore per run serialises every `sink.emit`; the family fan-out is the only place several fibers
  // could emit at once.
  private def execute(
      plan: InstallPlan,
      request: InstallRequest,
      sink: InstallEventSink,
  ): IO[InstallError, Unit] =
    for
      semaphore <- Semaphore.make(1)
      emit       = (event: InstallEvent) => semaphore.withPermit(ZIO.succeed(sink.emit(event)))
      _         <- createRoot(request.root)
      digests   <- fetchDigests(request.selector, emit)
      _         <- installAll(plan, request.root, digests, emit)
      _         <- refreshCache(request, emit)
    yield ()

  private def createRoot(root: os.Path): IO[InstallError, Unit] = ZIO
    .attemptBlockingIO(os.makeDir.all(root))
    .mapError(error => InstallError.Destination(root, Diagnostics.describe(error)))

  // Verification is best-effort: an unavailable manifest is a warning and every family installs unverified;
  // only a digest that is present and differs is fatal. `Truncate` keeps only the first `limits.manifest`
  // bytes (1 MiB by default) of a body without a declared size; a declared `Content-Length` above the cap is
  // still refused, and so becomes the warning.
  // The response `Scope` opens outside `timeoutFail`, so the connection never closes on the raced child fiber.
  private def fetchDigests(
      selector: ReleaseSelector,
      emit: FontInstaller.Emit,
  ): UIO[Map[FamilyName, Sha256Digest]] =
    val request = HttpRequest(urls.checksums(selector))
    ZIO
      .scoped(
        http
          .readString(request, limits.manifest, Overflow.Truncate)
          .timeoutFail(HttpError.timedOut(manifestTimeout))(Duration.fromScala(manifestTimeout)),
      )
      .foldZIO(
        error => emit(InstallEvent.ChecksumManifestUnavailable(error.render)).as(Map.empty),
        text => ZIO.succeed(ChecksumManifest.parse(text)),
      )

  private def installAll(
      plan: InstallPlan,
      root: os.Path,
      digests: Map[FamilyName, Sha256Digest],
      emit: FontInstaller.Emit,
  ): IO[InstallError, Unit] = ZIO
    .foreachPar(plan.families)(family =>
      installFamily(FontInstaller.FamilyJob(family, root, digests.get(family.name)), emit)
        .mapError(InstallError.Family(family.name, _)),
    )
    .withParallelism(parallelism(plan))
    .unit

  private def parallelism(plan: InstallPlan): Int =
    math.max(1, math.min(FontInstaller.maxConcurrentInstalls, plan.families.size))

  // `withTempZip` (an `acquireReleaseWith`) and the `ZIO.scoped` holding the response, temp-zip channel and
  // staging-directory `Scope` must stay outside the deadline race. A race runs the guarded effect on a forked
  // child fiber, so an external interrupt from `foreachPar` can return before a finalizer inside the timeout
  // has run. See the ARCHITECTURE decision-log entry on `timeoutFail` and stream interruption. `withinDeadline`
  // awaits the work fiber before any of those finalizers runs. The scope then runs them in reverse acquisition
  // order: staging directory, then response (registered in this `Scope` by `http.get`, after
  // `ArchiveDownload.open`), then channel; all before `withTempZip` removes the zip and before `Installed` is
  // emitted. Trade-off: the drained connection stays checked out through extraction and swap, at most
  // `maxConcurrentInstalls` at once.
  private def installFamily(
      job: FontInstaller.FamilyJob,
      emit: FontInstaller.Emit,
  ): IO[FamilyInstallError, Unit] =
    val planned = job.planned
    for
      _ <- emit(InstallEvent.Started(planned.name, planned.url))
      _ <- withTempZip(zip => ZIO.scoped(withinDeadline(fetchAndStage(job, zip))))
      _ <- emit(InstallEvent.Installed(planned.name, planned.targetDir))
    yield ()

  // Runs `work` on a fiber that inherits the caller's `Scope`, so its finalizers stay registered there, and
  // bounds it by `familyDeadline`. Interrupting a parent only signals its children without awaiting them, so a
  // bare `timeoutFail` would let the caller's `Scope` remove staging or close the channel while the work is
  // still inside a masked swap or entry write. The fork and the `onExit` are registered under one mask, so no
  // interrupt lands between them; `onExit` then runs uninterruptibly and `fiber.interrupt` waits for the work
  // to finish, so the `Scope` closes only after it.
  private def withinDeadline(
      work: ZIO[Scope, FamilyInstallError, Unit],
  ): ZIO[Scope, FamilyInstallError, Unit] = ZIO.uninterruptibleMask(restore =>
    restore(work).fork.flatMap(fiber =>
      restore(
        fiber.join.timeoutFail(FamilyInstallError.TimedOut(familyDeadline))(
          Duration.fromScala(familyDeadline),
        ),
      ).onExit(_ => fiber.interrupt),
    ),
  )

  private def fetchAndStage(
      job: FontInstaller.FamilyJob,
      zip: os.Path,
  ): ZIO[Scope, FamilyInstallError, Unit] =
    val planned = job.planned
    for
      archive <- ArchiveDownload.open(planned.url, zip)
      actual  <- ArchiveDownload.fetchHashed(http, planned.url, limits.download, archive)
      _       <- verify(actual, job.expected)
      staging <- ZIO.acquireRelease(createStaging(job.root, planned.name))(Cleanup.removeTree)
      _       <- extractAndSwap(archive, staging, planned.targetDir)
    yield ()

  private def extractAndSwap(
      archive: TempArchive,
      staging: os.Path,
      target: os.Path,
  ): IO[FamilyInstallError, Unit] = ArchiveExtractor
    .extract(archive, staging, limits)
    .mapError(FamilyInstallError.Extraction(archive.path, staging, _))
    *> DirectorySwap.replace(staging, target).mapError(FamilyInstallError.Swap(_))

  private def verify(actual: Sha256Digest, expected: Option[Sha256Digest]): IO[FamilyInstallError, Unit] =
    expected match
      case Some(wanted) if wanted != actual => ZIO.fail(FamilyInstallError.ChecksumMismatch(actual, wanted))
      case _                                => ZIO.unit

  // The temp zip is removed once `use` completes, fails, or is interrupted, and the staging directory when the
  // scope inside `use` closes, so a deadline (§6.8) or a failing sibling leaves nothing behind while an
  // existing `<root>/<Family>` stays untouched until the swap. `acquireReleaseWith` here, and `acquireRelease`
  // for the staging directory (rather than `flatMap` + `ensuring`), is load-bearing: it makes the acquire
  // uninterruptible and registers the finalizer atomically with its success. With `ensuring` the finalizer is
  // only installed once the continuation is entered, so an interrupt delivered while the blocking `os.temp`
  // call is in flight would leave the file or directory on disk with nothing registered to remove it.
  private def withTempZip(use: os.Path => IO[FamilyInstallError, Unit]): IO[FamilyInstallError, Unit] =
    ZIO.acquireReleaseWith(createTempZip())(Cleanup.removeFile)(use)

  private def createTempZip(): IO[FamilyInstallError, os.Path] = ZIO
    .attemptBlockingIO(
      os.temp(
        dir = tempDir,
        prefix = FontInstaller.tempZipPrefix,
        suffix = FontInstaller.tempZipSuffix,
        deleteOnExit = false,
      ),
    )
    .mapError(error => FamilyInstallError.TempZip(Diagnostics.describe(error)))

  // Staged inside `root` so the final rename is a same-filesystem `rename(2)`; the dot prefix hides it from
  // font tooling that scans the directory while an install is in flight. The swap renames this directory to
  // `<root>/<Family>`, so its mode is the installed mode: an ordinary 0755 (before umask), not the owner-only
  // mode `createTempDirectory` would pick. The caller's `Scope` releases it; after a successful swap the path is
  // gone, so that release is a no-op.
  private def createStaging(root: os.Path, family: FamilyName): IO[FamilyInstallError, os.Path] = ZIO
    .attemptBlockingIO(
      os.temp.dir(
        dir = root,
        prefix = s".${family.value}-",
        deleteOnExit = false,
        perms = FontInstaller.familyDirPerms,
      ),
    )
    .mapError(error => FamilyInstallError.Staging(root, Diagnostics.describe(error)))

  private def refreshCache(request: InstallRequest, emit: FontInstaller.Emit): IO[InstallError, Unit] =
    request.refreshFontCache match
      case RefreshFontCache.Disabled => ZIO.unit
      case RefreshFontCache.Enabled  => refresher.availability.flatMap:
          case FontCacheAvailability.Unavailable => emit(InstallEvent.FontCacheUnavailable)
          case FontCacheAvailability.Available   => runFontCache(request.root, emit)

  private def runFontCache(root: os.Path, emit: FontInstaller.Emit): IO[InstallError, Unit] =
    for
      _ <- emit(InstallEvent.RefreshingFontCache(root))
      _ <- refresher.refresh(root).mapError(InstallError.FontCache(root, _))
      _ <- emit(InstallEvent.FontCacheRefreshed)
    yield ()

object FontInstaller:
  /** One family's unit of work: what to fetch, the root it installs under, and the digest it must match. */
  final private case class FamilyJob(planned: PlannedFamily, root: os.Path, expected: Option[Sha256Digest])

  /** Emits one event through the run's serialising permit. */
  private type Emit = InstallEvent => UIO[Unit]

  /** Downloads all target one host and are bandwidth bound; a small fan-out captures most of the speedup. */
  val maxConcurrentInstalls: Int = 4

  /**
   * Bounds one family's download, verification, extraction and swap (SPEC §6.3 steps 2-5); composes with
   * sibling cancellation instead of a global clock. Extraction honours it between archive entries; a single
   * entry's inflate, write and fsync is not cut.
   */
  val defaultFamilyDeadline: FiniteDuration = 10.minutes

  /** A deliberately strict bound, acceptable because a manifest failure is only a warning. */
  val defaultManifestTimeout: FiniteDuration = 30.seconds

  /** The installed family directory's mode before umask; the fonts in it are public data. */
  private val familyDirPerms: os.PermSet = os.PermSet.fromString("rwxr-xr-x")

  /** Name prefix of each family's temp download, `nerd-font-<random>.zip` in `tempDir` (SPEC §6.3). */
  val tempZipPrefix: String = "nerd-font-"

  /** Name suffix of each family's temp download, `nerd-font-<random>.zip` in `tempDir` (SPEC §6.3). */
  val tempZipSuffix: String = ".zip"
