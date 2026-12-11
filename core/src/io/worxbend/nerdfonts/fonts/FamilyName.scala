package io.worxbend.nerdfonts.fonts

import io.worxbend.nerdfonts.PosixPath
import io.worxbend.nerdfonts.Quoting

/**
 * A Nerd Font family name that is safe to use as a single path component and as a URL path segment.
 *
 * This is the one path-traversal guard in the application: a family name is joined onto the destination
 * directory and onto the download URL, so every name must pass [[FamilyName.parse]] before it reaches the
 * filesystem or the network. The config loader validates through this type, so unsafe names cannot cross into
 * installation.
 */
opaque type FamilyName = String

object FamilyName:
  /**
   * Validates a raw name. The input is deliberately not trimmed: callers that accept whitespace-padded
   * input (the config loader) trim before parsing, so that trimming is a decision each caller makes
   * explicitly rather than one hidden in the validator.
   */
  def parse(raw: String): Either[FamilyNameError, FamilyName] =
    if raw.isEmpty then Left(FamilyNameError.Empty)
    else if isUnsafe(raw) then Left(FamilyNameError.Unsafe(raw))
    else Right(raw)

  // Absolute paths and names whose base name differs from themselves are implied by the separator check on
  // POSIX, but each rule is kept explicit so the guard reads as the security argument it is. A lone
  // surrogate cannot be encoded into any path, so it is refused too.
  private def isUnsafe(raw: String): Boolean = raw == "." || raw == ".." ||
    raw.exists(c => c == '/' || c == '\\' || c == '\u0000') ||
    raw.startsWith("/") ||
    PosixPath.baseName(raw) != raw ||
    hasUnpairedSurrogate(raw)

  // `codePoints` merges a valid pair into one supplementary code point, so only an unpaired half stays in range.
  private def hasUnpairedSurrogate(raw: String): Boolean =
    raw.codePoints.anyMatch(cp => cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE)

  /** Plain UTF-16 text order (`String.compareTo`). */
  given Ordering[FamilyName] = Ordering.String

  extension (name: FamilyName)
    /** The validated text, for building paths, URLs and messages. */
    def value: String = name

/** Why a raw family name was rejected; each case renders its user-facing message verbatim. */
enum FamilyNameError:
  case Empty
  case Unsafe(name: String)

  /** The message alone, with no prefix; not `TerminalSafe`-sanitised, but the name is `Quoting`-escaped. */
  def render: String = this match
    case Empty        => "font family names cannot be empty"
    case Unsafe(name) => s"unsafe font family name ${Quoting.quote(name)}"
