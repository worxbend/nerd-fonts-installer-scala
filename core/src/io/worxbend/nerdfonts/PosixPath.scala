package io.worxbend.nerdfonts

import java.util.Locale

/**
 * POSIX path-element helpers for untrusted names (a family name, a zip entry name) where only `/` separates
 * path elements and a backslash is an ordinary character, together with checked `os.Path` construction.
 */
private[nerdfonts] object PosixPath:
  /** The last `/`-separated element, or `""` when the name is empty or ends with `/`. */
  def baseName(name: String): String = name.substring(name.lastIndexOf('/') + 1)

  /**
   * The text after the last `.` of `name`, folded with `Locale.ROOT`; a leading dot counts (`.ttf` is `ttf`),
   * a trailing dot gives `""`, and a name without a dot has no extension.
   */
  def extension(name: String): Option[String] = name.lastIndexOf('.') match
    case -1    => None
    case index => Some(name.substring(index + 1).toLowerCase(Locale.ROOT))

  /**
   * `raw` as a path only when it is absolute and the platform accepts it; a relative value is `None`, never
   * resolved against the working directory, so an environment-supplied path cannot silently depend on (and be
   * hijacked through) the current directory.
   */
  def absolute(raw: String): Option[os.Path] =
    if raw.startsWith("/") then building(os.Path(raw)).toOption else None

  /**
   * The absolute `path` as an `os.Path`, normalised lexically first: os-lib counts `..` segments before it
   * normalises and throws on one that climbs past the root, while lexical normalisation clamps it to `/`
   * (`/tmp/../..` is `/`). The caller must pass an absolute path.
   */
  def lexicallyAbsolute(path: java.nio.file.Path): os.Path = os.Path(path.normalize())

  /**
   * Builds a path value: os-lib and `java.nio` report an unbuildable path as `IllegalArgumentException`, so only
   * that is caught; anything else is a bug and stays a defect.
   */
  def building[A](build: => A): Either[IllegalArgumentException, A] =
    Catching.catching[IllegalArgumentException](build)
