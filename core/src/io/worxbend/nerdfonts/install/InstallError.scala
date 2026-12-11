package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.Deadline
import io.worxbend.nerdfonts.TerminalSafe
import io.worxbend.nerdfonts.fonts.FamilyName
import io.worxbend.nerdfonts.http.HttpError
import io.worxbend.nerdfonts.releases.DownloadUrl
import io.worxbend.nerdfonts.releases.Sha256Digest

import scala.concurrent.duration.FiniteDuration

/**
 * Why a run failed. Exactly one of these is ever reported: the fan-out stops at the first failing family,
 * so the CLI prints a single `install fonts: <render>` line.
 */
enum InstallError:
  case Destination(root: os.Path, cause: String)
  case Family(name: FamilyName, cause: FamilyInstallError)
  case FontCache(root: os.Path, cause: FontCacheError)

  /**
   * The message text without the `install fonts: ` prefix, which the CLI adds.
   *
   * A family name may carry control characters, and the root and causes can repeat it. `InstallError` is
   * public and a library caller may print `render` directly, so the whole message is sanitised here as well
   * as on `Cli`'s final line (ARCHITECTURE invariant 18, defence in depth).
   */
  def render: String = TerminalSafe.sanitize(message)

  private def message: String = this match
    case Destination(root, cause) => s"create destination $root: $cause"
    case Family(name, cause)      => s"install Nerd Font family ${name.value}: ${cause.render(name)}"
    case FontCache(root, cause)   => s"run fc-cache for $root: ${cause.render}"

/**
 * Why one family could not be installed, one case per step of §6.3.
 *
 * `render` takes the family because the checksum wording names it and only the [[InstallError.Family]]
 * wrapper knows the name; carrying it in every case would duplicate a value the wrapper already holds.
 */
enum FamilyInstallError:
  case TempZip(cause: String)
  case Download(url: DownloadUrl, cause: HttpError)
  case Copy(url: DownloadUrl, zip: os.Path, cause: String)
  case ChecksumMismatch(actual: Sha256Digest, expected: Sha256Digest)
  case Staging(root: os.Path, cause: String)
  case Extraction(zip: os.Path, staging: os.Path, cause: ArchiveError)
  case Swap(cause: SwapError)
  case TimedOut(limit: FiniteDuration)

  /**
   * The step that failed, without a prefix: `InstallError.Family` adds `install Nerd Font family <name>: `.
   * The whole message is `TerminalSafe`-sanitised: the family and its paths may carry control characters.
   */
  def render(family: FamilyName): String = TerminalSafe.sanitize(message(family))

  private def message(family: FamilyName): String = this match
    case TempZip(cause)                   => s"create temporary zip file: $cause"
    case Download(url, cause)             => s"download ${url.value}: ${cause.render}"
    case Copy(url, zip, cause)            => s"copy download ${url.value} to $zip: $cause"
    case ChecksumMismatch(actual, wanted) =>
      s"checksum mismatch for ${family.value}: downloaded sha256 ${actual.value}, expected ${wanted.value}"
    case Staging(root, cause)             => s"create temporary family destination in $root: $cause"
    case Extraction(zip, staging, cause)  => s"extract $zip to $staging: ${cause.render}"
    case Swap(cause)                      => cause.render
    case TimedOut(limit)                  => Deadline.timedOutAfter(limit)
