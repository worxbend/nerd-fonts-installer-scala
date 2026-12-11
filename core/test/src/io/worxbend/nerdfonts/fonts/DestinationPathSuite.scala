package io.worxbend.nerdfonts.fonts

import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object DestinationPathSuite extends ZIOSpecDefault:
  override def spec: Spec[TestEnvironment, Any] = suite("DestinationPath")(
    test("a destination path is trimmed and never blank"):
      assertTrue(
        DestinationPath.parse(" ~/x ").map(_.value) == Some("~/x"),
        DestinationPath.parse("").isEmpty,
        DestinationPath.default.value == "~/.local/share/fonts/NerdFonts",
      ),
  )
