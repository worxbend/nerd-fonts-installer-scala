package io.worxbend.nerdfonts.install

import zio.Task
import zio.ZIO
import zio.test.TestResult

/**
 * A throwaway temp directory for one test: created before `test` runs, removed after it, whatever happens.
 *
 * The `TestResult` is forced through [[EagerAssertion.eagerly]] inside the resource's `use`, so an assertion that
 * reads the directory back is evaluated before the directory is removed.
 */
private[install] object Workspace:
  def use(prefix: String)(test: os.Path => Task[TestResult]): Task[TestResult] = ZIO.acquireReleaseWith(
    ZIO.attemptBlockingIO(os.temp.dir(prefix = prefix)),
  )(dir => ZIO.attemptBlockingIO(os.remove.all(dir)).orDie)(dir => test(dir).map(EagerAssertion.eagerly))
