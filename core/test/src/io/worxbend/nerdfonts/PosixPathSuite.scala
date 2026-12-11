package io.worxbend.nerdfonts

import java.nio.file.Path

import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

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
      assertTrue(PosixPath.absolute("x").isEmpty, PosixPath.absolute("").isEmpty)
    ,
    test("lexicallyAbsolute clamps .. past the root to the root"):
      assertTrue(
        PosixPath.lexicallyAbsolute(Path.of("/tmp/../..")) == os.root,
        PosixPath.lexicallyAbsolute(Path.of("/a/./b/../c")) == os.root / "a" / "c",
      )
    ,
    test("extension is the text after the last dot, folded to lower case"):
      val cases = List(
        "a"        -> None,
        "a."       -> Some(""),
        ".ttf"     -> Some("ttf"),
        "A.TTF"    -> Some("ttf"),
        "a.b.Conf" -> Some("conf"),
      )
      assertTrue(cases.map((name, _) => PosixPath.extension(name)) == cases.map((_, expected) => expected)),
  )
