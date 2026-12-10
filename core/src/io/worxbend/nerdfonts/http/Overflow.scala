package io.worxbend.nerdfonts.http

/**
 * What happens when a body runs past its `ByteLimit`.
 *
 * `Reject` is the safe default: it fails the returned body stream with `HttpError.TooLarge` once the bytes
 * read pass the limit. `Truncate` exists for exactly one caller, the checksum manifest, which reads through
 * a byte cap and silently keeps the first megabyte.
 */
enum Overflow:
  case Reject, Truncate
