package io.worxbend.nerdfonts.releases

import io.worxbend.nerdfonts.fonts.ReleaseSelector

/** Picks the release a selector refers to out of a catalogue listing (newest first, as GitHub returns them). */
object ReleaseSelection:
  /** Selects from a whole catalogue listing: an empty listing is `NoReleases` whatever the selector asked for. */
  def fromListing(releases: Vector[Release], selector: ReleaseSelector): Either[ReleaseError, Release] =
    if releases.isEmpty then Left(ReleaseError.NoReleases) else select(releases, selector)

  /**
   * Picks the release `selector` names. Does not apply the empty-listing rule (an unknown tag in an empty
   * listing is `NotFound`); use [[fromListing]] for a whole catalogue listing.
   */
  def select(releases: Vector[Release], selector: ReleaseSelector): Either[ReleaseError, Release] =
    selector match
      case ReleaseSelector.Latest      => releases.headOption.toRight(ReleaseError.NoReleases)
      case ReleaseSelector.Tagged(tag) => releases.find(_.tag == tag).toRight(ReleaseError.NotFound(tag))
