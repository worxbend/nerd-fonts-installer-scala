package io.worxbend.nerdfonts.fonts

import io.worxbend.nerdfonts.TestValues.tag

import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object ReleaseSelectorSuite extends ZIOSpecDefault:
  override def spec: Spec[TestEnvironment, Any] = suite("ReleaseSelector")(
    test("a blank value selects the latest release"):
      assertTrue(ReleaseSelector.parse("   ") == ReleaseSelector.Latest)
    ,
    test("the latest keyword selects the latest release even when padded"):
      assertTrue(ReleaseSelector.parse(" latest ") == ReleaseSelector.Latest)
    ,
    test("the keyword is case-sensitive"):
      assertTrue(ReleaseSelector.parse("Latest").render == "Latest")
    ,
    test("anything else is a trimmed tag"):
      assertTrue(ReleaseSelector.parse(" v3.4.0 ").render == "v3.4.0")
    ,
    test("Latest renders as the keyword"):
      assertTrue(ReleaseSelector.Latest.render == "latest", ReleaseSelector.latestKeyword == "latest")
    ,
    test("of classifies an already-validated tag without re-parsing it"):
      assertTrue(
        ReleaseSelector.of(tag("latest")) == ReleaseSelector.Latest,
        ReleaseSelector.of(tag("v3.4.0")) ==
          ReleaseSelector.Tagged(tag("v3.4.0")),
      )
    ,
    test("parse delegates to of once the text is trimmed and validated"):
      assertTrue(ReleaseSelector.parse(" v3.4.0 ") == ReleaseSelector.of(tag("v3.4.0"))),
  )
