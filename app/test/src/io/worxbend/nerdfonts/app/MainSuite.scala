package io.worxbend.nerdfonts.app

import io.worxbend.nerdfonts.cli.ExitCode as CliExitCode

import zio.Cause
import zio.Exit
import zio.FiberId
import zio.ZIO
import zio.test.Assertion.dies
import zio.test.Assertion.equalTo
import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assert
import zio.test.assertTrue

/**
 * Guards the entry point: how the application fiber's exit maps to a process exit code, and the native-image
 * contract. The hand-rolled parser uses no reflection (that is why picocli is gone), so the reflection config
 * the shipped binary reads must stay empty: a stray entry would compile and pass every JVM test yet quietly
 * re-introduce a reflective dependency the image cannot satisfy without configuration.
 */
object MainSuite extends ZIOSpecDefault:
  private val reflectConfig =
    os.RelPath("app/resources/META-INF/native-image/io.worxbend/nerd-fonts-installer/reflect-config.json")

  override def spec: Spec[TestEnvironment, Any] = suite("Main")(
    test("a successful exit yields its own code"):
      Main.codeOf(Exit.succeed(2)).map(code => assertTrue(code == 2))
    ,
    test("an interrupted-only exit maps to the CLI failure code"):
      Main.codeOf(Exit.interrupt(FiberId.None)).map(code => assertTrue(code == CliExitCode.failure))
    ,
    test("a defect is propagated as a die, not mapped to a code"):
      val defect = RuntimeException("boom")
      Main.codeOf(Exit.die(defect)).exit.map(exit => assert(exit)(dies(equalTo(defect))))
    ,
    test("a defect beside an interrupt is propagated as a die, not mapped to the interrupt code"):
      val defect = RuntimeException("boom")
      Main
        .codeOf(Exit.failCause(Cause.interrupt(FiberId.None) ++ Cause.die(defect)))
        .exit
        .map(exit => assert(exit)(dies(equalTo(defect))))
    ,
    test("the native reflection config is empty, proving the parser needs no reflection"):
      ZIO
        .attemptBlockingIO {
          val raw  =
            sys.props.getOrElse("nerdfonts.repoRoot", sys.error("nerdfonts.repoRoot property not set"))
          val root = os.Path(raw)
          os.read(root / reflectConfig).replaceAll("\\s", "")
        }
        .map(content => assertTrue(content == "[]")),
  )
