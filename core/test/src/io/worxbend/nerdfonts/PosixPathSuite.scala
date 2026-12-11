package io.worxbend.nerdfonts

import zio.test.ZIOSpecDefault
import zio.test.assertTrue
import zio.test.Spec
import zio.test.TestEnvironment

object PosixPathSuite extends ZIOSpecDefault:
  override def spec: Spec[TestEnvironment, Any] = suite("PosixPath")(
    test("baseName is the last slash-separated element"):
      assertTrue(PosixPath.baseName("a/b") == "b")
    ,
    test("baseName is empty when the name ends with a slash"):
      assertTrue(PosixPath.baseName("a/") == "", PosixPath.baseName("/") == "")
    ,
    test("baseName of an empty name is empty"):
      assertTrue(PosixPath.baseName("") == "")
    ,
    test("baseName treats a backslash as an ordinary character"):
      assertTrue(PosixPath.baseName("a\\b") == "a\\b")
    ,
    test("absolute accepts a value starting with a slash"):
      assertTrue(PosixPath.absolute("/x") == Some(os.root / "x"))
    ,
    test("absolute rejects a relative or empty value instead of resolving it"):
      assertTrue(PosixPath.absolute("x").isEmpty, PosixPath.absolute("").isEmpty),
  )
