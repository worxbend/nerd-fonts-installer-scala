package io.worxbend.nerdfonts

import io.worxbend.nerdfonts.fonts.FamilyName
import io.worxbend.nerdfonts.fonts.ReleaseTag
import io.worxbend.nerdfonts.releases.Sha256Digest

/** Domain values for test fixtures. A literal that fails to parse is a broken test, so it throws. */
private[nerdfonts] object TestValues:
  def family(name: String): FamilyName = FamilyName.parse(name) match
    case Right(value) => value
    case Left(error)  => throw AssertionError(s"unsafe family $name: ${error.render}")

  def tag(value: String): ReleaseTag =
    ReleaseTag.parse(value).getOrElse(throw AssertionError(s"blank tag $value"))

  def digest(hex: String): Sha256Digest =
    Sha256Digest.parse(hex).getOrElse(throw AssertionError(s"bad digest $hex"))
