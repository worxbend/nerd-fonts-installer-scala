package io.worxbend.nerdfonts.releases

import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/** `ReleaseError.render` defence in depth: decoder text is sanitised even before the CLI sanitises the line. */
object ReleaseErrorSuite extends ZIOSpecDefault:
  override def spec: Spec[TestEnvironment, Any] = suite("ReleaseError")(
    test("a Decode message has its control characters replaced with ?"):
      assertTrue(ReleaseError.Decode("got '\u001b'").render == "decode Nerd Fonts releases: got '?'"),
  )
