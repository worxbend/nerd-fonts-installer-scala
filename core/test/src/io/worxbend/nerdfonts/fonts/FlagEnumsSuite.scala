package io.worxbend.nerdfonts.fonts

import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/** The boolean-to-enum conversions applied at the configuration boundary. */
object FlagEnumsSuite extends ZIOSpecDefault:
  override def spec: Spec[TestEnvironment, Any] = suite("fonts flag enums")(
    test("RefreshFontCache.fromBoolean maps true to Enabled and false to Disabled"):
      assertTrue(
        RefreshFontCache.fromBoolean(true) == RefreshFontCache.Enabled,
        RefreshFontCache.fromBoolean(false) == RefreshFontCache.Disabled,
      )
    ,
    test("DryRun.fromBoolean maps true to Enabled and false to Disabled"):
      assertTrue(
        DryRun.fromBoolean(true) == DryRun.Enabled,
        DryRun.fromBoolean(false) == DryRun.Disabled,
      ),
  )
