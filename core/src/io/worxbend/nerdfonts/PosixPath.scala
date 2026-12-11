package io.worxbend.nerdfonts

import scala.util.Try

/**
 * POSIX path-element semantics for untrusted names (a family name, a zip entry name): only `/` separates
 * path elements, and a backslash is an ordinary character.
 */
private[nerdfonts] object PosixPath:
  /** The last `/`-separated element, or `""` when the name is empty or ends with `/`. */
  def baseName(name: String): String = name.substring(name.lastIndexOf('/') + 1)

  /**
   * `raw` as a path only when it is absolute and the platform accepts it; a relative value is `None`, never
   * resolved against the working directory, so an environment-supplied path cannot silently depend on (and be
   * hijacked through) the current directory.
   */
  def absolute(raw: String): Option[os.Path] =
    if raw.startsWith("/") then Try(os.Path(raw)).toOption else None
