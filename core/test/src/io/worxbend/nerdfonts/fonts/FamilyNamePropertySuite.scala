package io.worxbend.nerdfonts.fonts

import io.worxbend.nerdfonts.PosixPath

import zio.test.Gen
import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue
import zio.test.check

/**
 * A property: anything `FamilyName` accepts is a benign single path component. This is the invariant the
 * filesystem and URL code rely on.
 */
object FamilyNamePropertySuite extends ZIOSpecDefault:
  // Arbitrary strings rarely contain the interesting bytes, so half the inputs are drawn from a hazardous
  // alphabet where separators, dots, NUL and lone surrogates are common.
  private val hazardousChar: Gen[Any, Char] =
    Gen.elements('a', 'Z', '0', '/', '\\', '.', '\u0000', ' ', '~', '-', '_', 'é', '\uD800', '\uDC00')

  private val candidate: Gen[Any, String] = Gen.oneOf(
    Gen.string,
    Gen.listOf(hazardousChar).map(_.mkString),
    Gen.elements("Hack", "", ".", "..", "../x", "..\\x", "/abs", "a/b", "x\u0000y", "Symbols Nerd Font"),
  )

  override def spec: Spec[TestEnvironment, Any] = suite("FamilyNameProperty")(
    test("every accepted family name is a benign single path component"):
      check(candidate)(raw => assertTrue(FamilyName.parse(raw).forall(name => isBenign(name.value))))
    ,
    test("an accepted family name round-trips unchanged"):
      check(candidate)(raw => assertTrue(FamilyName.parse(raw).forall(_.value == raw)))
    ,
    test("ordinary family names are accepted, so the properties above are not vacuous"):
      check(Gen.elements("Hack", "Symbols Nerd Font"))(raw => assertTrue(FamilyName.parse(raw).isRight)),
  )

  private def isBenign(value: String): Boolean = value.nonEmpty &&
    value != "." && value != ".." &&
    !value.contains('/') && !value.contains('\\') && !value.contains('\u0000') &&
    PosixPath.baseName(value) == value &&
    !value.codePoints.anyMatch(cp => cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE) &&
    PosixPath.building(os.root / value).isRight
