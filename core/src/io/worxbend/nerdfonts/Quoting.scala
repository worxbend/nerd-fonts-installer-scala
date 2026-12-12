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

  def quote(value: String): String =
    val out = StringBuilder(value.length + 2)
    val _   = out.append('"')
    value.foreach(appendEscaped(out, _))
    out.append('"').result()

  private def appendEscaped(out: StringBuilder, char: Char): Unit =
    val _ = char match
      case '"'                            => out.append("\\\"")
      case '\\'                           => out.append("\\\\")
      case '\n'                           => out.append("\\n")
      case '\r'                           => out.append("\\r")
      case '\t'                           => out.append("\\t")
      case '\u0007'                       => out.append("\\a")
      case '\b'                           => out.append("\\b")
      case '\f'                           => out.append("\\f")
      case '\u000b'                       => out.append("\\v")
      case c if TerminalSafe.isControl(c) => out.append("\\x").append(lowerHex.toHexDigits(c.toByte))
      case c                              => out.append(c)
