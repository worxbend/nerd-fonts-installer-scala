package io.worxbend.nerdfonts

/**
 * Marks a non-`Unit` value as deliberately unused, so `-Wvalue-discard` does not flag a statement kept only
 * for its side effect.
 *
 * Deprecated: it was never meant as public surface, and nothing in this codebase calls it any more. Bind the
 * value to `_` instead (`val _ = counter.incrementAndGet()`).
 */
extension (value: Any)
  @deprecated("internal helper; use a val _ = binding", "1.0.2")
  def discard: Unit = ()
