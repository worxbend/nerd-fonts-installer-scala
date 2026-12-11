package io.worxbend.nerdfonts.fonts

/**
 * A Nerd Fonts release tag such as `v3.4.0`, trimmed and never blank.
 *
 * Tags come from two untrusted places, the config file and the GitHub API, and both treat a blank tag as
 * "no tag" rather than as an error, which is why the constructor yields an `Option`.
 */
opaque type ReleaseTag = String

object ReleaseTag:
  /** Trims the input and rejects a blank result; a tag is never normalised beyond that. */
  def parse(raw: String): Option[ReleaseTag] =
    val trimmed = raw.trim
    Option.when(trimmed.nonEmpty)(trimmed)

  /**
   * Text order of the tag (UTF-16 code-unit order, as `String.compareTo`), not version order: `v3.10.0`
   * sorts before `v3.9.0`. To find the newest release, select from the catalogue's newest-first listing
   * with `ReleaseSelection.fromListing(_, ReleaseSelector.Latest)`.
   */
  given Ordering[ReleaseTag] = Ordering.String

  extension (tag: ReleaseTag)
    /** The tag text exactly as GitHub knows it. */
    def value: String = tag
