package io.worxbend.nerdfonts

import scala.concurrent.duration.FiniteDuration

/** The one wording every deadline uses, so an HTTP timeout and a family-install timeout read the same. */
private[nerdfonts] object Deadline:
  /** `timed out after <after>`, with `after` in `FiniteDuration`'s own rendering (e.g. `30 seconds`). */
  def timedOutAfter(after: FiniteDuration): String = s"timed out after $after"
