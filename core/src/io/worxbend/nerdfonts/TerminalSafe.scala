package io.worxbend.nerdfonts

/**
 * Neutralises terminal escape injection in upstream-controlled text — a release tag, a family stem from the
 * GitHub API, a zip entry name — before it reaches a real terminal.
 *
 * `FamilyName.parse` deliberately allows control characters (it refuses only path-shaping input, see
 * `FamilyName.parse` and SPEC §4, so a name can still round-trip through `%q`-style quoting in an error
 * message), and a release asset stem is untrusted GitHub API data. Without this, a spoofed release or a
 * hostile zip entry can carry a raw escape character (title-setting `OSC`, screen-clearing `CSI`, …) straight
 * into a progress line.
 *
 * Every C0 control character (code points 0–31, most importantly the escape character at 27), `DEL` (127) and
 * the C1 range (128–159, reachable once UTF-8 is decoded to `Char`) is replaced one-for-one with `?`.
 * Substitution rather than removal keeps the string the same length for callers that track display positions.
 * Nothing else is touched: this is a terminal-safety transform, not a display-width or validation one.
 */
private[nerdfonts] object TerminalSafe:
  private val placeholder = '?'

  def sanitize(value: String): String = if !value.exists(isControl) then value else value.map(safeChar)

  private def safeChar(ch: Char): Char = if isControl(ch) then placeholder else ch

  /**
   * True for the JDK's ISO-control set (C0 0–31, `DEL` 127, C1 128–159): the characters [[sanitize]] replaces.
   */
  def isControl(ch: Char): Boolean = Character.isISOControl(ch)
