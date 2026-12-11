package io.worxbend.nerdfonts

import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object QuotingSuite extends ZIOSpecDefault:
  private val namedEscapes = Vector(
    '"'      -> "\\\"",
    '\\'     -> "\\\\",
    '\n'     -> "\\n",
    '\r'     -> "\\r",
    '\t'     -> "\\t",
    '\u0007' -> "\\a",
    '\b'     -> "\\b",
    '\f'     -> "\\f",
    '\u000b' -> "\\v",
    '\u0000' -> "\\x00",
  )

  override def spec: Spec[TestEnvironment, Any] = suite("Quoting")(
    test("escapes every character in the escape table inside double quotes"):
      val quoted   = namedEscapes.map((char, _) => char -> Quoting.quote(char.toString))
      val expected = namedEscapes.map((char, escape) => char -> s"\"$escape\"")
      assertTrue(quoted == expected)
    ,
    test("quotes every C1 control as hex and leaves every other character unchanged"):
      assertTrue(
        Quoting.quote("a\u0080b\u0085c\u009bd\u009fe") == "\"a\\x80b\\x85c\\x9bd\\x9fe\"",
        Quoting.quote(" \u007fé\u00a0") == "\" \\x7fé\u00a0\"",
      ),
  )
