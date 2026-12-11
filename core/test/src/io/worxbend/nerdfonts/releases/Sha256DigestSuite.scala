package io.worxbend.nerdfonts.releases

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

import zio.test.ZIOSpecDefault
import zio.test.assertTrue
import zio.test.Spec
import zio.test.TestEnvironment

object Sha256DigestSuite extends ZIOSpecDefault:
  private val hex = "0123456789abcdef" * 4

  override def spec: Spec[TestEnvironment, Any] = suite("Sha256Digest")(
    test("accepts 64 hex characters"):
      assertTrue(Sha256Digest.parse(hex).map(_.value) == Some(hex))
    ,
    test("lowercases and trims"):
      assertTrue(Sha256Digest.parse(s" ${hex.toUpperCase(Locale.ROOT)} ").map(_.value) == Some(hex))
    ,
    test("rejects the wrong length"):
      assertTrue(
        Sha256Digest.parse(hex.take(63)).isEmpty,
        Sha256Digest.parse(hex + "0").isEmpty,
      )
    ,
    test("rejects non-hex characters"):
      assertTrue(Sha256Digest.parse("g" * 64).isEmpty)
    ,
    test("renders 32 bytes as lowercase hex"):
      val bytes = Array.tabulate[Byte](32)(i => (i * 8).toByte)
      assertTrue(Sha256Digest.fromBytes(bytes).value == bytes.map(b => f"${b & 0xff}%02x").mkString)
    ,
    test("renders the published SHA-256 vector for \"abc\""):
      val bytes = MessageDigest.getInstance("SHA-256").digest("abc".getBytes(StandardCharsets.US_ASCII))
      assertTrue(
        Sha256Digest
          .fromBytes(bytes)
          .value == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
      )
    ,
    test("renders negative bytes as their unsigned value"):
      assertTrue(Sha256Digest.fromBytes(Array.fill[Byte](32)(-1)).value == "f" * 64)
    ,
    test("renders a leading zero byte as two digits"):
      val bytes = Array.tabulate[Byte](32)(i => if i == 0 then 0 else 0x11)
      assertTrue(Sha256Digest.fromBytes(bytes).value == "00" + "11" * 31)
    ,
    test("a digest of the wrong byte length is a programming error"):
      assertTrue(
        scala.util
          .Try(Sha256Digest.fromBytes(Array.ofDim[Byte](20)))
          .failed
          .toOption
          .exists(
            _.isInstanceOf[IllegalArgumentException],
          ),
      ),
  )
