package io.worxbend.nerdfonts.http

import io.worxbend.nerdfonts.Deadline
import io.worxbend.nerdfonts.TerminalSafe

import scala.concurrent.duration.FiniteDuration

/**
 * Why a GET did not deliver its body.
 *
 * `TooLarge` carries the declared `Content-Length` when the adapter rejected the response on the header
 * alone, so that the message can print that number when it is known and only the bare limit otherwise.
 */
enum HttpError:
  case Transport(cause: String)
  case Status(code: Int)
  case TooLarge(limit: ByteLimit, contentLength: Option[Long])

  /**
   * The failure text without any operation prefix; callers add `download <url>: ` and friends.
   *
   * A transport cause can echo remote bytes (a redirect target, a server-supplied message). `HttpError` is
   * public and a library caller may print `render` directly, so the whole message is `TerminalSafe`-sanitised
   * here as well as on `Cli`'s final line (ARCHITECTURE invariant 18, defence in depth).
   */
  def render: String = TerminalSafe.sanitize(message)

  private def message: String = this match
    case Transport(cause)                => cause
    case status: Status                  => status.statusLine
    case TooLarge(limit, Some(declared)) => s"size $declared bytes exceeds ${limit.render} byte limit"
    case TooLarge(limit, None)           => s"exceeds ${limit.render} byte limit"

object HttpError:
  /** A request that did not finish within `after`, worded by the shared `Deadline.timedOutAfter`. */
  def timedOut(after: FiniteDuration): HttpError = Transport(Deadline.timedOutAfter(after))

  extension (status: Status)
    /**
     * `"<code> <reason>"`, or just `"<code>"` for an unregistered code. The port carries only the numeric
     * status (zio-http exposes only the code), so the reason phrase is looked up here via
     * `HttpStatus.reasonPhrase`, and every user-facing rendering of a non-2xx response must go through here
     * to keep the wording identical.
     */
    def statusLine: String =
      HttpStatus.reasonPhrase(status.code).fold(status.code.toString)(reason => s"${status.code} $reason")
