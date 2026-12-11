package io.worxbend.nerdfonts.releases

import java.util.Locale

/**
 * The one owner of the release asset naming rule: a family is published as `<stem>.zip`.
 *
 * The checksum manifest key and the release decoder's family must agree, because a digest is looked up by
 * the stem the decoder produced; both therefore derive the stem here, and the download URL is built back
 * from it with [[fileName]].
 */
private[releases] object FamilyAsset:
  val suffix: String = ".zip"

  /** The non-empty stem of a `.zip` asset name (suffix matched case-insensitively), else `None`. */
  def stem(fileName: String): Option[String] =
    if fileName.toLowerCase(Locale.ROOT).endsWith(suffix) then
      Some(fileName.dropRight(suffix.length)).filter(_.nonEmpty)
    else None

  /** The asset file name for a stem. */
  def fileName(stem: String): String = stem + suffix
