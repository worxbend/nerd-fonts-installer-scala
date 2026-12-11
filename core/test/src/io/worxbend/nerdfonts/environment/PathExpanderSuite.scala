package io.worxbend.nerdfonts.environment

import io.worxbend.nerdfonts.fonts.DestinationPath

import zio.IO
import zio.UIO
import zio.ZIO
import zio.test.SmartAssertionOps
import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.TestLensAnyOps
import zio.test.TestLensEitherOps
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object PathExpanderSuite extends ZIOSpecDefault:
  private val home = os.Path("/home/test")
  private val cwd  = os.Path("/workspace")
  private val env  = Environment.fixed(homeDirectory = Some(home), workingDirectory = Right(cwd))

  // `Environment.fixed` cannot fail `homeDirectory`, so a rejected `$HOME` needs its own test double.
  private val invalidHome = PathError.Invalid(" ", "Illegal char < > at index 0")

  private object InvalidHomeEnv extends io.worxbend.nerdfonts.environment.Environment:
    def variable(name: String): UIO[Option[String]]     = ZIO.none
    def property(name: String): UIO[Option[String]]     = ZIO.none
    def homeDirectory: IO[PathError, Option[os.Path]]   = ZIO.fail(invalidHome)
    def workingDirectory: IO[EnvironmentError, os.Path] = ZIO.succeed(cwd)

  private def expand(
      raw: String,
      environment: io.worxbend.nerdfonts.environment.Environment = env,
  ): IO[PathError, os.Path] = DestinationPath.parse(raw) match
    case Some(path) => PathExpander.expand(path, environment)
    case None       => ZIO.die(AssertionError(s"blank input $raw"))

  override def spec: Spec[TestEnvironment, Any] = suite("PathExpander")(
    test("a bare tilde is the home directory"):
      expand("~").either.map(result => assertTrue(result == Right(home)))
    ,
    test("a leading tilde-slash is joined onto the home directory"):
      expand("~/.local/share/fonts").either.map(result =>
        assertTrue(result == Right(home / ".local" / "share" / "fonts")),
      )
    ,
    test("a tilde-slash path is normalised: repeated slashes and `..` collapse"):
      expand("~//a/../b").either.map(result => assertTrue(result == Right(home / "b")))
    ,
    test("a tilde-slash path whose `..` segments climb above the root is Invalid"):
      val shallowHome =
        Environment.fixed(homeDirectory = Some(os.Path("/home/u")), workingDirectory = Right(cwd))
      expand("~/../../..", shallowHome).either.map(result =>
        assertTrue(result.is(_.left.subtype[PathError.Invalid]).path == "~/../../.."),
      )
    ,
    test("a tilde followed by a user name is not expanded"):
      expand("~alice/fonts").either.map(result => assertTrue(result == Right(cwd / "~alice" / "fonts")))
    ,
    test("an embedded tilde is not expanded"):
      expand("fonts/~/x").either.map(result => assertTrue(result == Right(cwd / "fonts" / "~" / "x")))
    ,
    test("an absolute path is returned as is"):
      expand("/usr/share/fonts").either.map(result =>
        assertTrue(result == Right(os.Path("/usr/share/fonts"))),
      )
    ,
    test("an absolute path does not need a working directory"):
      val noCwd = Environment.fixed(workingDirectory = Left(EnvironmentError.NoWorkingDirectory("gone")))
      expand("/usr/share/fonts", noCwd).either.map(result =>
        assertTrue(result == Right(os.Path("/usr/share/fonts"))),
      )
    ,
    test("a relative path resolves against the working directory"):
      expand("fonts").either.map(result => assertTrue(result == Right(cwd / "fonts")))
    ,
    test("a relative path without a working directory fails with the locate-directory prefix"):
      val noCwd = Environment.fixed(workingDirectory = Left(EnvironmentError.NoWorkingDirectory("gone")))
      expand("fonts", noCwd).either.map(result =>
        assertTrue(result.left.map(_.render) == Left("locate current directory: gone")),
      )
    ,
    test("a tilde without a home directory is NoHome"):
      val noHome = Environment.fixed(homeDirectory = None)
      expand("~/fonts", noHome).either.map(result =>
        assertTrue(result == Left(PathError.NoHome), PathError.NoHome.render == "$HOME is not defined"),
      )
    ,
    test("a tilde under a rejected home fails with the home's own PathError"):
      expand("~/x", InvalidHomeEnv).either.map(result => assertTrue(result == Left(invalidHome)))
    ,
    test("a path the platform rejects is Invalid rather than a thrown exception"):
      expand("fonts\u0000x").either.map(result =>
        assertTrue(result.is(_.left.subtype[PathError.Invalid]).path == "fonts\u0000x"),
      )
    ,
    test("an invalid destination renders its control characters as question marks (invariant 18)"):
      assertTrue(PathError.Invalid("a\u001bb", "c\u001bd").render == "invalid destination a?b: c?d")
    ,
    test("a working-directory cause renders its control characters as question marks (invariant 18)"):
      val error = PathError.NoWorkingDirectory(EnvironmentError.NoWorkingDirectory("gone\u001b[2J"))
      assertTrue(error.render == "locate current directory: gone?[2J"),
  )
