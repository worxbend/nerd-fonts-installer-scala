package io.worxbend.nerdfonts.config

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
   * `TestResult` is forced before the directory goes, so an assertion that reads it back cannot race cleanup.
   */
  def use(prefix: String)(test: os.Path => UIO[TestResult]): UIO[TestResult] =
    ZIO.scoped(scoped(prefix).flatMap(test).map(eagerly))

  // `TestResult.result` is a lazy val that zio-test otherwise forces only after the whole spec has run.
  private def eagerly(result: TestResult): TestResult =
    val _ = result.result
    result
