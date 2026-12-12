package io.worxbend.nerdfonts.environment

import zio.UIO
import zio.ZIO
import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.TestResult
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object EnvironmentSuite extends ZIOSpecDefault:
  private def assertOverriddenHome(overrideResult: Either[PathError, Option[os.Path]]): UIO[TestResult] =
    val base = Environment.fixed(
      variables = Map("NO_COLOR" -> "1"),
      homeDirectory = Some(os.Path("/h")),
      workingDirectory = Right(os.Path("/w")),
      properties = Map("java.io.tmpdir" -> "/scratch"),
    )
    val env  = base.withHomeDirectory(overrideResult)
    for
      home     <- env.homeDirectory.either
      noColor  <- env.variable("NO_COLOR")
      term     <- env.variable("TERM")
      tmpdir   <- env.property("java.io.tmpdir")
      userHome <- env.property("user.home")
      working  <- env.workingDirectory.either
    yield assertTrue(
      home == overrideResult,
      noColor == Some("1"),
      term == None,
      tmpdir == Some("/scratch"),
      userHome == None,
      working == Right(os.Path("/w")),
    )

  override def spec: Spec[TestEnvironment, Any] = suite("Environment")(
    test("a fixed environment answers exactly what it was given"):
      val env = Environment.fixed(
        variables = Map("NO_COLOR" -> "1"),
        homeDirectory = Some(os.Path("/h")),
        workingDirectory = Right(os.Path("/w")),
        properties = Map("java.io.tmpdir" -> "/scratch"),
      )
      for
        noColor  <- env.variable("NO_COLOR")
        term     <- env.variable("TERM")
        home     <- env.homeDirectory
        working  <- env.workingDirectory.either
        tmpdir   <- env.property("java.io.tmpdir")
        userHome <- env.property("user.home")
      yield assertTrue(
        noColor == Some("1"),
        term == None,
        home == Some(os.Path("/h")),
        working == Right(os.Path("/w")),
        tmpdir == Some("/scratch"),
        userHome == None,
      )
    ,
    test("the system environment reports the process working directory"):
      Environment.System.workingDirectory.either.map(working => assertTrue(working == Right(os.pwd)))
    ,
    test("an unresolvable working directory reports the platform cause"):
      for
        missing  <- ZIO.attemptBlockingIO {
                      val created = os.temp.dir(prefix = "missing-cwd")
                      val _       = os.remove(created)
                      created
                    }
        resolved <- Environment.workingDirectoryFrom(missing.toNIO).either
      yield assertTrue(
        resolved == Left(EnvironmentError.NoWorkingDirectory("no such file or directory")),
      )
    ,
    test("the system environment reads its home directory from $HOME"):
      Environment.System.homeDirectory.either
        .map(home => assertTrue(home == Environment.homeFrom(sys.env.get("HOME"))))
    ,
    test("the system environment reads real variables"):
      Environment.System.variable("PATH").map(value => assertTrue(value == sys.env.get("PATH")))
    ,
    test("the system environment reads real properties"):
      Environment.System
        .property("java.io.tmpdir")
        .map(value => assertTrue(value == sys.props.get("java.io.tmpdir")))
    ,
    test("$HOME unset means no home, with no fallback to the JVM's user.home"):
      assertTrue(Environment.homeFrom(None) == Right(None))
    ,
    test("a blank $HOME means no home"):
      assertTrue(Environment.homeFrom(Some("")) == Right(None))
    ,
    test("a non-blank $HOME resolves to that path"):
      assertTrue(Environment.homeFrom(Some("/home/nerd")) == Right(Some(os.Path("/home/nerd"))))
    ,
    test("a non-blank $HOME the platform rejects is Invalid rather than no home"):
      val result = Environment.homeFrom(Some("relative-home"))
      assertTrue(
        result == Left(
          PathError.Invalid("relative-home", "requirement failed: relative-home is not an absolute path"),
        ),
        result.left.map(_.render) == Left(
          "invalid destination relative-home: requirement failed: relative-home is not an absolute path",
        ),
      )
    ,
    test("withHomeDirectory overrides the home directory with an error while preserving other reads"):
      val error = PathError.Invalid(" ", "Illegal char < > at index 0")
      assertOverriddenHome(Left(error))
    ,
    test("withHomeDirectory overrides the home directory with None while preserving other reads"):
      assertOverriddenHome(Right(None))
    ,
    test("an environment error renders its cause"):
      assertTrue(EnvironmentError.NoWorkingDirectory("boom").render == "boom")
    ,
    test("an environment error renders terminal-safe text"):
      assertTrue(EnvironmentError.NoWorkingDirectory("x\u001by").render == "x?y"),
  )
