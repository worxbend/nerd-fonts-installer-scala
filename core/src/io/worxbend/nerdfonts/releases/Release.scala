package io.worxbend.nerdfonts.releases

import io.worxbend.nerdfonts.fonts.ReleaseTag

import zio.IO

/**
 * One usable Nerd Fonts release: a display name, its tag and the font families it ships.
 *
 * `families` are raw asset stems, deliberately not `FamilyName`: `--font-names` prints them verbatim and
 * the catalogue never drops or rejects a stem. Configured installs cross the `FamilyName` trust boundary
 * through the config loader.
 */
final case class Release(name: String, tag: ReleaseTag, families: Vector[String])

/** Where releases come from; the production adapter is [[GitHubReleaseCatalogue]]. */
trait ReleaseCatalogue:
  /**
   * The usable releases, newest first; the listing may be empty. Callers select with
   * [[ReleaseSelection.fromListing]], which turns an empty listing into [[ReleaseError.NoReleases]].
   */
  def releases(): IO[ReleaseError, Vector[Release]]
