package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.http.ByteLimit
import io.worxbend.nerdfonts.releases.GitHubReleaseCatalogue

/**
 * The byte caps that bound resource use against an oversized or hostile archive (a decompression bomb, a
 * dishonest `Content-Length`). Injectable so tests can lower them without building multi-megabyte fixtures;
 * the defaults leave room for the largest known archive (`Noto.zip`, ~600 MiB).
 *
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
  val default: SizeLimits = SizeLimits()
