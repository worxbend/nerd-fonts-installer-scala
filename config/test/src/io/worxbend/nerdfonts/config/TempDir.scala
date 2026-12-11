package io.worxbend.nerdfonts.config

import io.worxbend.nerdfonts.EagerAssertion

import zio.Scope
import zio.UIO
import zio.ZIO
import zio.test.TestResult

/** A scoped temporary directory for the file-based config suites; removed however the test ends. */
private[config] object TempDir:
  def scoped(prefix: String): ZIO[Scope, Nothing, os.Path] = ZIO
    .acquireRelease(ZIO.attemptBlockingIO(os.temp.dir(prefix = prefix)).orDie)(dir =>
      ZIO.attemptBlockingIO(os.remove.all(dir)).orDie,
    )

  /**
   * Runs `test` against a fresh directory and removes it afterwards, mirroring core's `Workspace.use`. The
   * `TestResult` is forced before the directory goes (see `EagerAssertion` for why).
   */
  def use(prefix: String)(test: os.Path => UIO[TestResult]): UIO[TestResult] =
    ZIO.scoped(scoped(prefix).flatMap(test).map(EagerAssertion.eagerly))
