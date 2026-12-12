package io.worxbend.nerdfonts.install

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

import scala.annotation.tailrec

/**
 * Shared channel-write helpers for the install engine so archive downloads and extracted font files enforce
 * the same full-drain and progress contract without coupling to each other.
 */
private[install] object ChannelIO:
  /**
   * Writes every remaining byte of `buffer` to `channel`, throwing an `IOException` labelled with `label` if
   * a write makes no progress.
   */
  @tailrec
  def writeFully(channel: FileChannel, buffer: ByteBuffer, label: String): Unit = if buffer.hasRemaining then
    val wrote = channel.write(buffer)
    if wrote <= 0 then throw IOException(s"$label write made no progress")
    writeFully(channel, buffer, label)
