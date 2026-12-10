package io.worxbend.nerdfonts.http

import scala.util.Try

import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object ByteLimitSuite extends ZIOSpecDefault:
  override def spec: Spec[TestEnvironment, Any] = suite("ByteLimit")(
    test("binary units scale to bytes"):
      assertTrue(
        ByteLimit.mebibytes(768).value == 805306368L,
        ByteLimit.gibibytes(1).value == 1073741824L,
      )
    ,
    test("a unit product that overflows Long fails loudly instead of wrapping"):
      assertTrue(
        Try(ByteLimit.gibibytes(1L << 34)).failed.toOption.exists(_.isInstanceOf[ArithmeticException]),
        Try(ByteLimit.mebibytes(Long.MaxValue)).failed.toOption.exists(_.isInstanceOf[ArithmeticException]),
      ),
  )
