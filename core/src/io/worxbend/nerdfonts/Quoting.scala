package io.worxbend.nerdfonts

import java.util.HexFormat

/**
 * Double-quoting with escapes, for values named in user-facing messages.
 *
 * Every rejected value reaching an error message is untrusted input, so a name containing a NUL byte, an
 * escape sequence or a backslash must appear escaped rather than raw: this is what keeps control characters
 * out of the terminal, where they could otherwise reposition the cursor or inject colour. C1 (U+0080-U+009F,
 * including NEL and CSI) is escaped as `\x80`-`\x9f` for the same reason. Non-ASCII printable text is left
 * as is, since it is not a terminal hazard and mangling it would make real names unreadable.
 */
private[nerdfonts] object Quoting:
  private val lowerHex: HexFormat = HexFormat.of()

  private val escapes: Map[Char, String] = Map(
    '"'      -> "\\\"",
    '\\'     -> "\\\\",
    '\n'     -> "\\n",
    '\r'     -> "\\r",
    '\t'     -> "\\t",
    '\u0007' -> "\\a",
    '\b'     -> "\\b",
    '\f'     -> "\\f",
    '\u000b' -> "\\v",
  )

  def quote(value: String): String =
    val out = StringBuilder(value.length + 2)
    val _   = out.append('"')
    value.foreach(appendEscaped(out, _))
    out.append('"').result()

  private def appendEscaped(out: StringBuilder, char: Char): Unit =
    val _ = escapes.get(char) match
      case Some(escaped)                        => out.append(escaped)
      case None if TerminalSafe.isControl(char) => out.append("\\x").append(lowerHex.toHexDigits(char.toByte))
      case None                                 => out.append(char)
