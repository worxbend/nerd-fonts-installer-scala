package io.worxbend.nerdfonts

/**
 * POSIX path-element semantics for untrusted names (a family name, a zip entry name): only `/` separates
 * path elements, and a backslash is an ordinary character.
 */
private[nerdfonts] object PosixPath:
  /** The last `/`-separated element, or `""` when the name is empty or ends with `/`. */
  def baseName(name: String): String = name.split('/').lastOption.getOrElse("")
