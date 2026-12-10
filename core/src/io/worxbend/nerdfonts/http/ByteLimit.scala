package io.worxbend.nerdfonts.http

/**
 * An upper bound on how many bytes a download, a page or an archive entry may contain.
 *
 * Every cap in the application is one of these so the arithmetic (`limit + 1` detection, declared-size
 * checks) lives next to the type and every error message renders the number the same way.
 */
opaque type ByteLimit = Long

object ByteLimit:
  private val BytesPerMebibyte: Long = 1024L * 1024L
  private val BytesPerGibibyte: Long = BytesPerMebibyte * 1024L

  /** A cap in bytes; a negative value is a programming error, not input, so it is rejected loudly. */
  def bytes(value: Long): ByteLimit =
    require(value >= 0, s"byte limit must not be negative: $value")
    value

  /** A cap in MiB; a product that overflows `Long` is a programming error and throws `ArithmeticException`. */
  def mebibytes(value: Long): ByteLimit = bytes(Math.multiplyExact(value, BytesPerMebibyte))

  /** A cap in GiB; a product that overflows `Long` is a programming error and throws `ArithmeticException`. */
  def gibibytes(value: Long): ByteLimit = bytes(Math.multiplyExact(value, BytesPerGibibyte))

  extension (limit: ByteLimit)
    /** The cap in bytes. */
    def value: Long = limit

    /** Whether a byte count (a `Content-Length`, a declared entry size, a running total) breaks the cap. */
    def exceededBy(count: Long): Boolean = count > limit

    /** The plain number, as it appears in messages (`exceeds 805306368 byte limit`). */
    def render: String = limit.toString
