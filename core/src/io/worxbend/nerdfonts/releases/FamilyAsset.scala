package io.worxbend.nerdfonts.releases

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
    val length = fileName.length
    if length > suffix.length && hasZipSuffix(fileName, length) then
      Some(fileName.substring(0, length - suffix.length))
    else None

  /** The asset file name for a stem. */
  def fileName(stem: String): String = stem + suffix

  private def hasZipSuffix(fileName: String, length: Int): Boolean =
    val z = fileName.charAt(length - 3)
    val i = fileName.charAt(length - 2)
    val p = fileName.charAt(length - 1)
    fileName.charAt(length - 4) == '.' &&
    (z == 'z' || z == 'Z') &&
    (i == 'i' || i == 'I') &&
    (p == 'p' || p == 'P')
