package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.fonts.FamilyName
import io.worxbend.nerdfonts.releases.DownloadUrl

/**
 * Everything the engine says to the user. The engine never writes to a stream and no message of its own
 * wording crosses the sink, so the CLI owns wording, colour and stdout/stderr routing in one place and the
 * engine stays testable against values. The one exception is `ChecksumManifestUnavailable.cause`, which
 * carries the already-rendered `HttpError` text of the failed manifest fetch. The enum is closed: a renderer
 * matches exhaustively without a wildcard.
 */
enum InstallEvent:
  case WouldInstall(family: FamilyName, url: DownloadUrl, target: os.Path)
  case WouldRefreshCache(root: os.Path)
  case Started(family: FamilyName, url: DownloadUrl)
  case Installed(family: FamilyName, target: os.Path)
  case ChecksumManifestUnavailable(cause: String)
  case FontCacheUnavailable
  case RefreshingFontCache(root: os.Path)
  case FontCacheRefreshed

/**
 * Where the engine's progress goes.
 *
 * Contract: `FontInstaller` serialises every `emit` through a run-scoped single-permit `Semaphore`, so `emit`
 * is called from one fiber at a time, in submission order; an implementation is a plain writer and must not
 * add locking of its own.
 *
 * `emit` runs synchronously inside the engine's effect, so it must not throw: an exception is a defect that
 * aborts the run outside the typed `InstallError` channel. It should not block for long either, because every
 * family's progress waits on the same permit.
 */
trait InstallEventSink:
  def emit(event: InstallEvent): Unit
