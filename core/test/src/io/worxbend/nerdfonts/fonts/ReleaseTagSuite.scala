package io.worxbend.nerdfonts.fonts

import io.worxbend.nerdfonts.TestValues.tag

import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object ReleaseTagSuite extends ZIOSpecDefault:
  override def spec: Spec[TestEnvironment, Any] = suite("ReleaseTag")(
    test("a release tag is trimmed and never blank"):
      assertTrue(
        ReleaseTag.parse(" v1 ").map(_.value) == Some("v1"),
        ReleaseTag.parse(" \t").isEmpty,
      )
    ,
    test("tags order by text, so v3.10.0 sorts before v3.9.0"):
      assertTrue(Vector(tag("v3.9.0"), tag("v3.10.0")).sorted == Vector(tag("v3.10.0"), tag("v3.9.0"))),
  )
