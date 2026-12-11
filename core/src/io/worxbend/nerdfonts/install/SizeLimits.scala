package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.http.ByteLimit
import io.worxbend.nerdfonts.releases.GitHubReleaseCatalogue

/**
 * The byte caps that bound resource use against an oversized or hostile archive (a decompression bomb, a
 * dishonest `Content-Length`). Injectable so tests can lower them without building multi-megabyte fixtures;
 * the defaults leave room for the largest known archive (`Noto.zip`, ~600 MiB).
 *
 * @param download
 *   the most compressed bytes accepted for one family's zip, refused on a larger `Content-Length` or while
 *   streaming; exceeding it is `FamilyInstallError.Download(url, HttpError.TooLarge(...))`.
 * @param fontFile
 *   the most uncompressed bytes of one archive entry, checked against the entry's declared size
 *   (`ArchiveError.EntryTooLarge`) and again while streaming (`ArchiveEntryError.Oversize`).
 * @param archive
 *   the most uncompressed bytes across all entries of one archive, not the zip file's size
 *   (`ArchiveError.ArchiveTooLarge`).
 * @param manifest
 *   the most bytes read from `SHA-256.txt`: a longer body without a declared size is truncated, while a larger
 *   declared `Content-Length` makes the manifest unavailable, which is a warning rather than a failure.
 * @param apiPage
 *   the cap on one page of the GitHub releases API. `FontInstaller` does not read it: the composition root
 *   passes it to `GitHubReleaseCatalogue(pageLimit = ...)`, and its default is the catalogue's own
 *   `GitHubReleaseCatalogue.defaultPageLimit`, so both name one value.
 */
final case class SizeLimits(
    download: ByteLimit = ByteLimit.mebibytes(768),
    fontFile: ByteLimit = ByteLimit.mebibytes(128),
    archive: ByteLimit = ByteLimit.gibibytes(2),
    manifest: ByteLimit = ByteLimit.mebibytes(1),
    apiPage: ByteLimit = GitHubReleaseCatalogue.defaultPageLimit,
)

object SizeLimits:
  /** Every cap at its default value. */
  val default: SizeLimits = SizeLimits()
