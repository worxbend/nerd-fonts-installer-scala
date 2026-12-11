package io.worxbend.nerdfonts

import zio.Task
import zio.ZIO
import zio.test.TestAspect
import zio.test.TestResult

/** Directory-permission fixtures for tests that need a write to fail. */
private[nerdfonts] object Permissions:

  /** Root ignores directory write bits, so a test relying on a read-only directory cannot fail as root. */
  val skipAsRoot: TestAspect[Nothing, Any, Nothing, Any] = TestAspect.ifProp("user.name")(_ != "root")

  /** Runs `test` with `dir` read-only (0555), restoring 0755 afterwards so `Workspace` can remove it. */
  def readOnly(dir: os.Path)(test: Task[TestResult]): Task[TestResult] = ZIO.acquireReleaseWith(
    ZIO.attemptBlockingIO(os.perms.set(dir, "r-xr-xr-x")),
  )(_ => ZIO.attemptBlockingIO(os.perms.set(dir, "rwxr-xr-x")).orDie)(_ => test)
