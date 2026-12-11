package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.http.HttpClient
import io.worxbend.nerdfonts.http.Url

import java.util.concurrent.CountDownLatch

import zio.ZIO

/**
 * Wraps a delegate `HttpClient`, holding any request whose URL has a gate until that gate's latch counts
 * down, so a test can force one family's download to start after another's without a real race. The wait
 * is a `CountDownLatch.await()`, which responds to fiber interruption exactly like the delegate's own
 * blocking reads, so an interrupted family still unblocks its gate rather than leaking a fiber. Built on
 * `TappedHttpClient`, the suite's one decorator mechanism.
 */
private[install] object GatedHttpClient:
  def apply(delegate: HttpClient, gates: Map[Url, CountDownLatch]): HttpClient = TappedHttpClient(delegate)(
    (request, answer) =>
      gates
        .get(request.url)
        .fold(answer)(latch => ZIO.attemptBlockingInterrupt(latch.await()).orDie *> answer),
  )
