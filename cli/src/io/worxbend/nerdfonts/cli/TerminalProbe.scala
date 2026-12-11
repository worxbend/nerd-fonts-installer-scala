package io.worxbend.nerdfonts.cli

/**
 * Whether the process is talking to a person: the default for colour.
 *
 * A terminal requires both stdin and stdout to be character devices. On the JDK 25 toolchain the default
 * console provider returns a `Console` only under the same condition, and `isTerminal` confirms it, so one
 * JDK call answers the same question without a subprocess and without native code.
 */
object TerminalProbe:
  /** Whether stdin and stdout are both terminals. Reads JVM console state, so suspend it in an effect. */
  def isTerminal(): Boolean = Option(System.console()).exists(_.isTerminal)
