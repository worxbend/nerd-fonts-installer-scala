package io.worxbend.nerdfonts.process

import io.worxbend.nerdfonts.AwaitCondition.awaitCondition
import io.worxbend.nerdfonts.Workspace
import io.worxbend.nerdfonts.environment.Environment
import io.worxbend.nerdfonts.environment.EnvironmentError
import io.worxbend.nerdfonts.environment.PathError

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

import zio.IO
import zio.Ref
import zio.UIO
import zio.ZIO
import zio.durationInt
import zio.test.SmartAssertionOps
import zio.test.Spec
import zio.test.TestAspect
import zio.test.TestEnvironment
import zio.test.TestLensAnyOps
import zio.test.TestLensEitherOps
import zio.test.TestResult
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/** Real subprocesses, but only POSIX-standard ones (`echo`, `printf`, `cat`, `false`, `sleep`, `sh`). */
object JdkProcessRunnerSuite extends ZIOSpecDefault:
  private val systemPath =
    Environment.fixed(variables = Map("PATH" -> sys.env.getOrElse("PATH", "/usr/bin:/bin")))
  private val runner     = JdkProcessRunner(systemPath)

  private def writeExecutable(path: os.Path, script: String): UIO[Unit] = ZIO.attemptBlocking {
    os.write(path, script)
    os.perms.set(path, Set(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE).asJava)
  }.orDie

  private def makeExecutableDir(path: os.Path): UIO[Unit] = ZIO.attemptBlocking {
    os.makeDir.all(path)
    os.perms.set(
      path,
      Set(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE,
      ).asJava,
    )
  }.orDie

  override def spec: Spec[TestEnvironment, Any] = suite("JdkProcessRunner")(
    test("captures stdout as UTF-8 when asked"):
      runner
        .run(ProcessSpec(Vector("printf", "h\\303\\251llo\\n"), stdout = Stdout.Capture))
        .either
        .map(result => assertTrue(result == Right(ProcessResult(ExitStatus.success, "héllo\n"))))
    ,
    test("leaves stdout empty when it is inherited"):
      runner
        .run(ProcessSpec(Vector("true")))
        .map(_.stdout)
        .either
        .map(result => assertTrue(result == Right("")))
    ,
    test("reports a non-zero exit as a result, not an error"):
      runner
        .run(ProcessSpec(Vector("false")))
        .either
        .map(result =>
          assertTrue(
            result.map(_.exit.code) == Right(1),
            result.map(_.exit.isSuccess) == Right(false),
            result.map(_.exit.render) == Right("exit status 1"),
          ),
        )
    ,
    test("a program that is not on PATH is NotFound"):
      runner
        .run(ProcessSpec(Vector("definitely-not-installed-xyz")))
        .either
        .map(result => assertTrue(result == Left(ProcessError.NotFound("definitely-not-installed-xyz"))))
    ,
    test("an empty command is Failed"):
      runner
        .run(ProcessSpec(Vector.empty))
        .either
        .map(result =>
          assertTrue(
            result == Left(ProcessError.Failed("", "empty command")),
            result.left.map(_.render) == Left("empty command"),
          ),
        )
    ,
    test("an empty program name is NotFound and renders without a leading colon"):
      runner
        .run(ProcessSpec(Vector("")))
        .either
        .map(result =>
          assertTrue(
            result == Left(ProcessError.NotFound("")),
            result.left.map(_.render) == Left("executable file not found in PATH"),
          ),
        )
    ,
    test("feeds stdin from a file"):
      Workspace.use("process-runner"): dir =>
        val input = dir / "input.txt"
        for
          _      <- ZIO.attemptBlocking(os.write(input, "from file")).orDie
          spec    = ProcessSpec(Vector("cat"), stdin = Stdin.FromFile(input), stdout = Stdout.Capture)
          result <- runner.run(spec).map(_.stdout).either
        yield assertTrue(result == Right("from file"))
    ,
    test("discards stderr when asked and still captures stdout and the exit status"):
      Workspace.use("process-runner"): dir =>
        val script = dir / "noisy"
        val spec   = ProcessSpec(Vector(script.toString), stderr = Stderr.Discard, stdout = Stdout.Capture)
        for
          _      <- writeExecutable(script, "#!/bin/sh\necho out\necho err >&2\nexit 3\n")
          result <- runner.run(spec).either
        yield assertTrue(result == Right(ProcessResult(ExitStatus.of(3), "out\n")))
    ,
    test("a program name that cannot form a path is not found rather than a defect"):
      for
        found  <- runner.lookPath("a\u0000b")
        result <- runner.run(ProcessSpec(Vector("a\u0000b"))).either
      yield assertTrue(found == None, result == Left(ProcessError.NotFound("a\u0000b")))
    ,
    test("lookPath finds an executable file on PATH and ignores a plain file"):
      Workspace.use("process-runner"): dir =>
        val tool  = dir / "mytool"
        val plain = dir / "notes"
        for
          _          <- writeExecutable(tool, "#!/bin/sh\n")
          _          <- ZIO.attemptBlocking(os.write(plain, "text")).orDie
          env         = Environment.fixed(variables = Map("PATH" -> dir.toString))
          foundTool  <- JdkProcessRunner(env).lookPath("mytool")
          foundNotes <- JdkProcessRunner(env).lookPath("notes")
        yield assertTrue(foundTool == Some(tool), foundNotes == None)
    ,
    test("lookPath skips an executable directory on PATH when no regular executable follows"):
      Workspace.use("process-runner"): dir =>
        val execDir = dir / "mytool"
        for
          _     <- makeExecutableDir(execDir)
          env    = Environment.fixed(variables = Map("PATH" -> dir.toString))
          found <- JdkProcessRunner(env).lookPath("mytool")
        yield assertTrue(Files.isDirectory(execDir.toNIO), Files.isExecutable(execDir.toNIO), found == None)
    ,
    test("lookPath skips an executable directory on PATH and resolves a subsequent regular executable file"):
      Workspace.use("process-runner"): dir =>
        val firstDir  = dir / "first"
        val secondDir = dir / "second"
        val execDir   = firstDir / "mytool"
        val tool      = secondDir / "mytool"
        for
          _     <- makeExecutableDir(firstDir)
          _     <- makeExecutableDir(execDir)
          _     <- makeExecutableDir(secondDir)
          _     <- writeExecutable(tool, "#!/bin/sh\n")
          env    = Environment.fixed(variables = Map("PATH" -> s"$firstDir${File.pathSeparator}$secondDir"))
          found <- JdkProcessRunner(env).lookPath("mytool")
        yield assertTrue(
          Files.isDirectory(execDir.toNIO),
          Files.isExecutable(execDir.toNIO),
          found == Some(tool),
        )
    ,
    test("lookPath checks a name with a slash directly instead of searching PATH"):
      Workspace.use("process-runner"): dir =>
        val tool = dir / "direct"
        for
          _           <- writeExecutable(tool, "#!/bin/sh\n")
          env          = Environment.fixed(variables = Map.empty)
          foundDirect <- JdkProcessRunner(env).lookPath(tool.toString)
          foundAbsent <- JdkProcessRunner(env).lookPath((dir / "absent").toString)
        yield assertTrue(foundDirect == Some(tool), foundAbsent == None)
    ,
    test("lookPath resolves a relative name with a slash against the port's working directory"):
      Workspace.use("process-runner"): dir =>
        val tool  = dir / "bin" / "tool"
        val noCwd = Left(EnvironmentError.NoWorkingDirectory("gone"))
        for
          _          <- ZIO.attemptBlocking(os.makeDir(dir / "bin")).orDie
          _          <- writeExecutable(tool, "#!/bin/sh\n")
          found      <- JdkProcessRunner(Environment.fixed(workingDirectory = Right(dir))).lookPath("bin/tool")
          withoutCwd <- JdkProcessRunner(Environment.fixed(workingDirectory = noCwd)).lookPath("bin/tool")
        yield assertTrue(found == Some(tool), withoutCwd == None)
    ,
    test("a child that cannot be started is Failed naming the program"):
      // A missing stdin file makes `ProcessBuilder.start` throw; the platform text is not asserted.
      Workspace.use("process-runner"): dir =>
        runner
          .run(ProcessSpec(Vector("cat"), stdin = Stdin.FromFile(dir / "absent")))
          .either
          .map(result => assertTrue(result.is(_.left.subtype[ProcessError.Failed]).command == "cat"))
    ,
    test("lookPath without a PATH variable finds nothing"):
      JdkProcessRunner(Environment.fixed()).lookPath("echo").map(found => assertTrue(found == None))
    ,
    test("process errors render the program name"):
      assertTrue(
        ProcessError.NotFound("fc-cache").render == "fc-cache: executable file not found in PATH",
        ProcessError.Failed("fc-cache", "permission denied").render == "fc-cache: permission denied",
      )
    ,
    test("process errors render terminal-safe text"):
      assertTrue(
        ProcessError.NotFound("fc\u001bcache").render == "fc?cache: executable file not found in PATH",
        ProcessError.Failed("fc\u001bcache", "bad\u0007").render == "fc?cache: bad?",
      )
    ,
    test("a relative or empty PATH entry is never searched, so a cwd binary cannot shadow the real one"):
      Workspace.use("process-runner"): dir =>
        val impostor = dir / "fc-cache"
        for
          _      <- writeExecutable(impostor, "#!/bin/sh\necho pwned\n")
          env     = Environment.fixed(variables = Map("PATH" -> ":/nonexistent"), workingDirectory = Right(dir))
          found  <- JdkProcessRunner(env).lookPath("fc-cache")
          result <- JdkProcessRunner(env).run(ProcessSpec(Vector("fc-cache"))).either
        yield assertTrue(found == None, result == Left(ProcessError.NotFound("fc-cache")))
    ,
    test(
      "lookPath and run ignore a '.' PATH entry even when a matching executable exists in workingDirectory",
    ):
      assertRelativePathEntryIgnored(".", os.rel)
    ,
    test(
      "lookPath and run ignore a relative 'sub' PATH entry even when a matching executable exists under workingDirectory",
    ):
      assertRelativePathEntryIgnored("sub", os.rel / "sub")
    ,
    test("non-empty relative PATH entries do not shadow a subsequent regular executable on PATH"):
      Workspace.use("process-runner"): dir =>
        val cwdImpostor = dir / "mytool"
        val subDir      = dir / "sub"
        val subImpostor = subDir / "mytool"
        val binDir      = dir / "bin"
        val realTool    = binDir / "mytool"
        val marker      = dir / "impostor-executed"
        val path        = s".${File.pathSeparator}sub${File.pathSeparator}$binDir"
        val env         = Environment.fixed(variables = Map("PATH" -> path), workingDirectory = Right(dir))
        val pathRunner  = JdkProcessRunner(env)
        for
          _        <- makeExecutableDir(subDir)
          _        <- makeExecutableDir(binDir)
          _        <- writeExecutable(cwdImpostor, s"#!/bin/sh\n: > '$marker'\necho impostor\n")
          _        <- writeExecutable(subImpostor, s"#!/bin/sh\n: > '$marker'\necho impostor\n")
          _        <- writeExecutable(realTool, "#!/bin/sh\necho real\n")
          found    <- pathRunner.lookPath("mytool")
          result   <- pathRunner.run(ProcessSpec(Vector("mytool"), stdout = Stdout.Capture)).either
          executed <- ZIO.attemptBlocking(os.exists(marker)).orDie
        yield assertTrue(
          found == Some(realTool),
          result == Right(ProcessResult(ExitStatus.success, "real\n")),
          !executed,
        )
    ,
    test("lookPath and run reject an empty name when an executable file and sub-entry are on PATH"):
      assertRejectedPathLookup("")
    ,
    test("lookPath and run reject '.' when an executable file and sub-entry are on PATH"):
      assertRejectedPathLookup(".")
    ,
    test("lookPath and run reject '..' when an executable file and sub-entry are on PATH"):
      assertRejectedPathLookup("..")
    ,
    test("lookPath ignores empty, '.', and '..' without reading PATH"):
      for
        reads     <- Ref.make(Vector.empty[String])
        env        = new io.worxbend.nerdfonts.environment.Environment:
                       def variable(name: String): UIO[Option[String]]     = reads.update(_ :+ name).as(None)
                       def property(name: String): UIO[Option[String]]     = ZIO.none
                       def homeDirectory: IO[PathError, Option[os.Path]]   = ZIO.none
                       def workingDirectory: IO[EnvironmentError, os.Path] =
                         ZIO.fail(EnvironmentError.NoWorkingDirectory("unused"))
        pathRunner = JdkProcessRunner(env)
        empty     <- pathRunner.lookPath("")
        dot       <- pathRunner.lookPath(".")
        up        <- pathRunner.lookPath("..")
        seen      <- reads.get
      yield assertTrue(empty == None, dot == None, up == None, seen.isEmpty)
    ,
    test("passes spaces and shell metacharacters literally as arguments without invoking a shell"):
      Workspace.use("process-runner"): dir =>
        val marker  = dir / "shell-executed"
        val payload = s"with spaces $$HOME; touch '$marker'; `touch '$marker'`; $$(touch '$marker')"
        for
          result   <- runner.run(ProcessSpec(Vector("printf", "%s", payload), stdout = Stdout.Capture)).either
          executed <- ZIO.attemptBlocking(os.exists(marker)).orDie
        yield assertTrue(
          result == Right(ProcessResult(ExitStatus.success, payload)),
          !executed,
        )
    ,
    test(
      "interrupting a captured read of a long-running child's stdout pipe returns promptly and destroys it",
    ):
      // `sleep` never writes to or closes stdout until it exits, so `readAllBytes` blocks in exactly the
      // non-interruptible pipe read the fix targets, until the process is destroyed and the pipe is EOFed.
      runInterruptedAndAssertReaped(
        ProcessSpec(Vector("sleep", "31"), stdout = Stdout.Capture),
        "sleep 31",
      )
    ,
    test("interrupting a waitFor on a long-running inherited-stream child destroys and reaps it"):
      runInterruptedAndAssertReaped(ProcessSpec(Vector("sleep", "32")), "sleep 32")
    ,
    test("interrupting right after the fork never leaves a started child behind"):
      // Staggered delays of 0 to 95 ms on the live clock move the interrupt from before the PATH lookup
      // (0 ms) to after `start` (the late iterations); the child must be reaped whichever it is, so no
      // `sleep 33` may outlive the interrupt (it would otherwise run for 33s). Counting the iterations that saw
      // a started child keeps the after-`start` end of the window from going silently untested.
      ZIO
        .foreach(0 until 20)(i =>
          runner
            .run(ProcessSpec(Vector("sleep", "33")))
            .fork
            .flatMap(fiber =>
              ZIO.sleep((i * 5).millis) *> ZIO
                .succeed(hasDescendant("sleep 33"))
                .flatMap(started => fiber.interrupt.as(started)),
            ),
        )
        // awaitCondition dies on timeout, so its returning is the assertion that every child was reaped.
        .zipLeft(awaitCondition("sleep 33 to be reaped")(!hasDescendant("sleep 33")))
        .map(observedStarted => assertTrue(observedStarted.count(identity) > 0))
    ,
    test("interrupting a captured read returns promptly and kills a grandchild that still holds the pipe"):
      // The backgrounded `sleep 34` inherits the stdout pipe; killing only the direct child would leave it
      // reparented and holding the pipe, so the drain (and the interrupt) would wait out its lifetime. Once
      // reparented it is no longer our descendant, so its absence is checked across every process.
      val grandchild = "sleep 34"
      for
        fiber <-
          runner.run(ProcessSpec(Vector("sh", "-c", s"$grandchild & sleep 35"), stdout = Stdout.Capture)).fork
        _     <- awaitCondition(s"$grandchild to start")(hasDescendantEndingWith(grandchild))
        exit  <- fiber.interrupt.timeout(10.seconds)
        _     <- awaitCondition(s"$grandchild to be killed")(!anyProcessEndingWith(grandchild))
      yield assertTrue(exit.exists(_.isInterrupted)),
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(60.seconds)

  private def assertRelativePathEntryIgnored(pathEntry: String, relativeDir: os.RelPath): UIO[TestResult] =
    Workspace.use("process-runner"): dir =>
      val targetDir  = dir / relativeDir
      val command    = "mytool"
      val executable = targetDir / command
      val marker     = dir / "executed"
      val env        = Environment.fixed(variables = Map("PATH" -> pathEntry), workingDirectory = Right(dir))
      val pathRunner = JdkProcessRunner(env)
      for
        _        <- makeExecutableDir(targetDir)
        _        <- writeExecutable(executable, s"#!/bin/sh\n: > '$marker'\n")
        found    <- pathRunner.lookPath(command)
        result   <- pathRunner.run(ProcessSpec(Vector(command))).either
        executed <- ZIO.attemptBlocking(os.exists(marker)).orDie
      yield assertTrue(found == None, result == Left(ProcessError.NotFound(command)), !executed)

  private def assertRejectedPathLookup(name: String): UIO[TestResult] =
    Workspace.use("process-runner"): dir =>
      val executable = dir / "f"
      val marker     = dir / "executed"
      val env        =
        Environment.fixed(variables = Map("PATH" -> s"$executable${File.pathSeparator}${executable / "sub"}"))
      val pathRunner = JdkProcessRunner(env)
      for
        _        <- writeExecutable(executable, s"#!/bin/sh\n: > '$marker'\n")
        found    <- pathRunner.lookPath(name)
        result   <- pathRunner.run(ProcessSpec(Vector(name))).either
        executed <- ZIO.attemptBlocking(os.exists(marker)).orDie
      yield assertTrue(found == None, result == Left(ProcessError.NotFound(name)), !executed)

  // The fiber is interrupted (ZIO's fiber-level analogue of `Thread.interrupt()` on the raw thread the old
  // munit version used), and `Fiber#interrupt` itself only returns once the interruption has fully taken
  // hold — including `JdkProcessRunner`'s own `destroyAndReap` — so there is nothing left to await afterwards
  // beyond the descendant actually leaving the process table.
  private def runInterruptedAndAssertReaped(spec: ProcessSpec, descendantHint: String): UIO[TestResult] =
    for
      fiber <- runner.run(spec).fork
      _     <- awaitCondition(s"$descendantHint to start")(hasDescendant(descendantHint))
      exit  <- fiber.interrupt
      _     <- awaitCondition(s"$descendantHint to be reaped")(!hasDescendant(descendantHint))
    yield assertTrue(exit.isInterrupted)

  private def hasDescendant(commandHint: String): Boolean = java.lang.ProcessHandle
    .current()
    .descendants()
    .anyMatch(handle => handle.info().commandLine().toScala.exists(_.contains(commandHint)))

  // Suffix matches, unlike `hasDescendant`, so the `sh -c '<cmd> & …'` parent never matches its own child.
  private def hasDescendantEndingWith(commandLine: String): Boolean =
    java.lang.ProcessHandle.current().descendants().anyMatch(endsWith(commandLine, _))

  private def anyProcessEndingWith(commandLine: String): Boolean =
    java.lang.ProcessHandle.allProcesses().anyMatch(endsWith(commandLine, _))

  private def endsWith(commandLine: String, handle: java.lang.ProcessHandle): Boolean =
    handle.info().commandLine().toScala.exists(_.endsWith(commandLine))
