package io.worxbend.nerdfonts.http

import zio.test.Assertion.throwsA
import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assert
import zio.test.assertTrue

object ByteLimitSuite extends ZIOSpecDefault:
  override def spec: Spec[TestEnvironment, Any] = suite("ByteLimit")(
    test("binary units scale to bytes"):
      assertTrue(
        ByteLimit.mebibytes(768).value == 805306368L,
        ByteLimit.gibibytes(1).value == 1073741824L,
        ByteLimit.gibibytes(2).value == 2147483648L,
      )
    ,
    test("a unit product that overflows Long fails loudly instead of wrapping"):
      assert(ByteLimit.gibibytes(1L << 34))(throwsA[ArithmeticException]) &&
      assert(ByteLimit.mebibytes(Long.MaxValue))(throwsA[ArithmeticException])
    ,
    test("a byte limit knows when a count breaks it"):
      assertTrue(ByteLimit.bytes(4).exceededBy(5), !ByteLimit.bytes(4).exceededBy(4))
    ,
    test("a negative byte limit is a programming error"):
      assert(ByteLimit.bytes(-1))(throwsA[IllegalArgumentException]),
  )
