package io.worxbend.nerdfonts

import java.util.concurrent.atomic.AtomicInteger

import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object AwaitConditionSuite extends ZIOSpecDefault:
  override def spec: Spec[TestEnvironment, Any] = suite("AwaitCondition")(
    test("returns once a condition that starts false becomes true"):
      val seen = AtomicInteger(0)
      AwaitCondition
        .awaitCondition("the condition")(seen.incrementAndGet() >= 2)
        .as(assertTrue(seen.get() == 2)),
  )
