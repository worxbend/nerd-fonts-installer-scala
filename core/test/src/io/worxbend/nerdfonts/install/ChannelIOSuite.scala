package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.Catching

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object ChannelIOSuite extends ZIOSpecDefault:
  private def bytes(text: String): Array[Byte] = text.getBytes(StandardCharsets.UTF_8)

  final private class StubFileChannel(onWrite: (StubFileChannel, ByteBuffer) => Int) extends FileChannel:
    private val captured = ByteArrayOutputStream()
    private val calls    = AtomicInteger(0)

    def write(src: ByteBuffer): Int =
      val _ = calls.incrementAndGet()
      onWrite(this, src)

    def acceptUpTo(src: ByteBuffer, maxBytes: Int): Int =
      val count = math.min(maxBytes, src.remaining())
      val chunk = new Array[Byte](count)
      src.get(chunk)
      captured.writeBytes(chunk)
      count

    def written: Vector[Byte] = captured.toByteArray.toVector

    def writeCalls: Int = calls.get()

    private def unsupported: Nothing = throw UnsupportedOperationException("unused in ChannelIOSuite")

    def read(dst: ByteBuffer): Int                                                   = unsupported
    def read(dsts: Array[ByteBuffer], offset: Int, length: Int): Long                = unsupported
    def write(srcs: Array[ByteBuffer], offset: Int, length: Int): Long               = unsupported
    def position(): Long                                                             = unsupported
    def position(newPosition: Long): FileChannel                                     = unsupported
    def size(): Long                                                                 = unsupported
    def truncate(size: Long): FileChannel                                            = unsupported
    def force(metaData: Boolean): Unit                                               = ()
    def transferTo(position: Long, count: Long, target: WritableByteChannel): Long   = unsupported
    def transferFrom(src: ReadableByteChannel, position: Long, count: Long): Long    = unsupported
    def read(dst: ByteBuffer, position: Long): Int                                   = unsupported
    def write(src: ByteBuffer, position: Long): Int                                  = unsupported
    def map(mode: FileChannel.MapMode, position: Long, size: Long): MappedByteBuffer = unsupported
    def lock(position: Long, size: Long, shared: Boolean): FileLock                  = unsupported
    def tryLock(position: Long, size: Long, shared: Boolean): FileLock               = unsupported
    protected def implCloseChannel(): Unit                                           = ()

  override def spec: Spec[TestEnvironment, Any] = suite("ChannelIO")(
    test("partial writes drain the entire buffer across multiple calls in order"):
      val payload = bytes("abcdefghij")
      val buffer  = ByteBuffer.wrap(payload)
      val channel = StubFileChannel((self, src) => self.acceptUpTo(src, 3))
      ChannelIO.writeFully(channel, buffer, "zip channel")
      assertTrue(
        !buffer.hasRemaining,
        channel.written == payload.toVector,
        channel.writeCalls == 4,
      )
    ,
    test("partial writes drain only the remaining slice of a positioned buffer"):
      val backing = bytes("xx-hello-yy")
      val buffer  = ByteBuffer.wrap(backing, 3, 5)
      val channel = StubFileChannel((self, src) => self.acceptUpTo(src, 2))
      ChannelIO.writeFully(channel, buffer, "font file channel")
      assertTrue(
        !buffer.hasRemaining,
        channel.written == bytes("hello").toVector,
        channel.writeCalls == 3,
      )
    ,
    test("an empty buffer succeeds without writing to the channel"):
      val buffer  = ByteBuffer.allocate(0)
      val channel = StubFileChannel((_, _) => 0)
      ChannelIO.writeFully(channel, buffer, "zip channel")
      assertTrue(channel.writeCalls == 0, channel.written.isEmpty)
    ,
    test("a write returning zero throws an IOException carrying the supplied label"):
      val buffer  = ByteBuffer.wrap(bytes("font"))
      val channel = StubFileChannel((_, _) => 0)
      val error   = Catching.catching[IOException](ChannelIO.writeFully(channel, buffer, "font file channel"))
      assertTrue(
        error.left.map(_.getMessage) == Left("font file channel write made no progress"),
        channel.writeCalls == 1,
      )
    ,
    test("a zero return after a partial write throws an IOException carrying the supplied label"):
      val buffer  = ByteBuffer.wrap(bytes("abcdef"))
      val channel =
        StubFileChannel((self, src) => if self.writeCalls == 1 then self.acceptUpTo(src, 2) else 0)
      val error   = Catching.catching[IOException](ChannelIO.writeFully(channel, buffer, "zip channel"))
      assertTrue(
        error.left.map(_.getMessage) == Left("zip channel write made no progress"),
        channel.written == bytes("ab").toVector,
        channel.writeCalls == 2,
      )
    ,
    test("a negative write count throws an IOException carrying the supplied label"):
      val buffer  = ByteBuffer.wrap(bytes("font"))
      val channel = StubFileChannel((_, _) => -1)
      val error   = Catching.catching[IOException](ChannelIO.writeFully(channel, buffer, "font file channel"))
      assertTrue(error.left.map(_.getMessage) == Left("font file channel write made no progress")),
  )
