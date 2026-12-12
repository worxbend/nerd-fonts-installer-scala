package io.worxbend.nerdfonts.cli

import io.worxbend.nerdfonts.TerminalSafe
import io.worxbend.nerdfonts.environment.ColourMode
import io.worxbend.nerdfonts.fonts.FamilyName
import io.worxbend.nerdfonts.install.InstallEvent
import io.worxbend.nerdfonts.install.InstallEventSink
import io.worxbend.nerdfonts.releases.DownloadUrl

import java.io.PrintWriter

/**
 * The only place install events become text: the message wording, the glyph prefixes, and the stdout/stderr
 * split (the dry-run plan is machine-readable and goes to stdout; progress and warnings go to stderr).
 *
 * The `match` is exhaustive without a wildcard so a new event cannot ship unrendered. There is no locking:
 * the `InstallEventSink` contract promises one caller at a time, and `FontInstaller` keeps that promise
 * through a per-run semaphore. Glyphs are part of the wording and survive `Plain` mode; only colour is dropped.
 */
final class ConsoleEventRenderer(out: PrintWriter, err: PrintWriter, colours: ColourMode)
    extends InstallEventSink:
  import ConsoleEventRenderer.*

  private val planBullet: String    = paint("•", spinner)
  private val planRefresh: String   = paint("↻", spinner)
  private val inProgress: String    = paint("⠋", spinner)
  private val done: String          = paint("✅", success)
  private val warningBullet: String = paint("•", warning)

  def emit(event: InstallEvent): Unit = event match
    case InstallEvent.WouldInstall(family, url, target)  => out.println(
        s"$planBullet Would install ${familyText(family)} from ${linkText(url)} " +
          s"into ${pathText(target)}",
      )
    case InstallEvent.WouldRefreshCache(root)            =>
      out.println(s"$planRefresh Would refresh font cache for ${pathText(root)}")
    case InstallEvent.Started(family, url)               =>
      err.println(s"$inProgress Installing Nerd Font ${familyText(family)} from ${linkText(url)}")
    case InstallEvent.Installed(family, target)          =>
      err.println(s"$done Installed ${familyText(family)} into ${pathText(target)}")
    case InstallEvent.ChecksumManifestUnavailable(cause) => err.println(
        s"$warningBullet Checksum manifest unavailable (${TerminalSafe.sanitize(cause)}); " +
          "installing without integrity verification.",
      )
    case InstallEvent.FontCacheUnavailable               =>
      err.println(s"$warningBullet fc-cache is not available; skipping font cache refresh.")
    case InstallEvent.RefreshingFontCache(root)          =>
      err.println(s"$inProgress Refreshing font cache for ${pathText(root)}")
    case InstallEvent.FontCacheRefreshed                 => err.println(s"$done Font cache refreshed")

  private def familyText(family: FamilyName): String = paint(family.value, font)
  private def linkText(url: DownloadUrl): String     = paint(url.value, link)
  private def pathText(value: os.Path): String       = paint(value.toString, path)

  // `TerminalSafe` first: a family name (`FamilyName.parse` allows control characters) or a zip entry name
  // from a hostile release can carry a raw escape character, and `Plain` mode — `NO_COLOR`, `TERM=dumb`, or
  // stdin/stdout not both terminals with no colour override (SPEC §3.3; a redirected stderr alone keeps
  // `Ansi`) — has no other defence between upstream data and a real terminal. `Sanitize`, not
  // the throwing default, on top of that in `Ansi` mode: the now-control-free value may still contain bytes
  // fansi's own parser would otherwise refuse, and a warning line must never turn into a crash.
  private def paint(value: String, style: fansi.Attrs): String =
    val safe = TerminalSafe.sanitize(value)
    colours match
      case ColourMode.Ansi  => style(fansi.Str(safe, fansi.ErrorMode.Sanitize)).render
      case ColourMode.Plain => safe

object ConsoleEventRenderer:
  /** The 256-colour numbers, one attribute set per role. */
  private val spinner: fansi.Attrs = fansi.Color.Full(63)
  private val success: fansi.Attrs = fansi.Bold.On ++ fansi.Color.Full(42)
  private val warning: fansi.Attrs = fansi.Color.Full(214)
  private val font: fansi.Attrs    = fansi.Bold.On ++ fansi.Color.Full(81)
  private val link: fansi.Attrs    = fansi.Underlined.On ++ fansi.Color.Full(39)
  private val path: fansi.Attrs    = fansi.Color.Full(219)
