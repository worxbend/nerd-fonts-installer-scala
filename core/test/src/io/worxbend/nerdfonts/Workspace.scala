package io.worxbend.nerdfonts

import zio.IO
import zio.Scope
import zio.ZIO
import zio.test.TestResult

/**
 * A throwaway temp directory for one test: created before `test` runs, removed after it, whatever happens.
 *
 * The `TestResult` is forced through [[EagerAssertion.eagerly]] inside the resource's `use`, so an assertion that
 * reads the directory back is evaluated before the directory is removed.
 */
private[nerdfonts] object Workspace:
  def scoped(prefix: String): ZIO[Scope, Nothing, os.Path] = ZIO.acquireRelease(
    ZIO.attemptBlockingIO(os.temp.dir(prefix = prefix)).orDie,
  )(dir => ZIO.attemptBlockingIO(os.remove.all(dir)).orDie)

  def use[E](prefix: String)(test: os.Path => IO[E, TestResult]): IO[E, TestResult] =
    ZIO.scoped(scoped(prefix).flatMap(test).map(EagerAssertion.eagerly))
