package io.worxbend.nerdfonts

import scala.reflect.TypeTest

/** Typed exception capture for synchronous blocks that sit below the ZIO layer. */
private[nerdfonts] object Catching:
  /** Runs `block`, turning only an exception of type `E` into a `Left`; anything else propagates. */
  def catching[E <: Throwable](using TypeTest[Throwable, E])[A](block: => A): Either[E, A] =
    try Right(block)
    catch case error: E => Left(error)
