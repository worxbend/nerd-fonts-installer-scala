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
  private val maxSplitFields: Int = 3

  /**
   * Family to digest for every well-formed `.zip` line (rules above); empty when nothing parses, in which
   * case every family installs unverified.
   */
  def parse(text: String): Map[FamilyName, Sha256Digest] = text.linesIterator.flatMap(entry).toMap

  private def entry(line: String): Option[(FamilyName, Sha256Digest)] =
    val parts = whitespace.split(line.trim, maxSplitFields)
    if parts.length == 2 then
      for
        stem   <- FamilyAsset.stem(parts(1))
        family <- FamilyName.parse(stem).toOption
        sha    <- Sha256Digest.parse(parts(0))
      yield family -> sha
    else None
