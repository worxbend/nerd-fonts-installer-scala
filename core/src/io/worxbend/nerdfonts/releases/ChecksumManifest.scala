package io.worxbend.nerdfonts.releases

import io.worxbend.nerdfonts.fonts.FamilyName

import java.util.regex.Pattern

/**
 * Parses the `SHA-256.txt` a release publishes: one `<hex>  <file>` line per asset.
 *
 * Only `.zip` entries matter, and only those whose stem is a valid `FamilyName`: a stem that fails to parse
 * could never match a validated family, so skipping it loses nothing. Malformed lines, including a last line
 * cut by the caller's read limit (`SizeLimits.manifest`, 1 MiB by default), are skipped the same way. A later
 * line for the same family wins, the last assignment into the map taking precedence.
 */
object ChecksumManifest:
  private val whitespace: Pattern = Pattern.compile("\\s+")

  /**
   * Family to digest for every well-formed `.zip` line (rules above); empty when nothing parses, in which
   * case every family installs unverified.
   */
  def parse(text: String): Map[FamilyName, Sha256Digest] = text.linesIterator.flatMap(entry).toMap

  private def entry(line: String): Option[(FamilyName, Sha256Digest)] =
    whitespace.split(line.trim, 3).toList match
      case digest :: file :: Nil =>
        for
          stem   <- FamilyAsset.stem(file)
          family <- FamilyName.parse(stem).toOption
          sha    <- Sha256Digest.parse(digest)
        yield family -> sha
      case _                     => None
