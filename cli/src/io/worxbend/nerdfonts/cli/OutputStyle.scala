package io.worxbend.nerdfonts.cli

import io.worxbend.nerdfonts.environment.ColourMode
import io.worxbend.nerdfonts.environment.Environment

import zio.UIO

/**
 * Decides once per process whether renderers may emit ANSI colour.
 *
 * `NO_COLOR` (any value) and `TERM=dumb` always win, as the ecosystem conventions require. Otherwise colour is
 * on when a console is attached, or when the user forces it with `CLICOLOR_FORCE` / `FORCE_COLOR`: the console
 * check needs both stdin and stdout to be terminals, so a real output terminal with redirected stdin would
 * otherwise lose colour with no way back.
 */
object OutputStyle:
  private val noColour     = "NO_COLOR"
  private val term         = "TERM"
  private val dumbTerminal = "dumb"
  private val cliColour    = "CLICOLOR_FORCE"
  private val forceColour  = "FORCE_COLOR"

  /**
   * Decides the colour mode once per process; `consoleAttached` is `TerminalProbe.isTerminal()`, true when
   * stdin and stdout are both terminals.
   */
  def detect(env: Environment, consoleAttached: Boolean): UIO[ColourMode] =
    for
      noColourSet <- env.variable(noColour).map(_.isDefined)
      dumb        <- env.variable(term).map(_.contains(dumbTerminal))
      force       <- forced(env)
    yield
      if !(noColourSet || dumb) && (consoleAttached || force) then ColourMode.Ansi
      else ColourMode.Plain

  // Deliberately asymmetric: CLICOLOR_FORCE counts any value but `0` (empty included), while FORCE_COLOR
  // needs a non-empty value other than `0`.
  private def forced(env: Environment): UIO[Boolean] =
    for
      cli   <- env.variable(cliColour).map(_.exists(_ != "0"))
      force <- env.variable(forceColour).map(_.exists(value => value.nonEmpty && value != "0"))
    yield cli || force
