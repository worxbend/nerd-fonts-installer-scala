package io.worxbend.nerdfonts.config

import io.worxbend.nerdfonts.environment.Environment
import io.worxbend.nerdfonts.fonts.InstallConfig

import java.nio.file.Files

import zio.IO
import zio.UIO
import zio.ZIO

/**
 * Walks the candidate list and loads the first file that exists.
 *
 * Only "does not exist" moves on to the next candidate. A candidate that exists but fails to read, parse or
 * validate is returned as the error, never skipped: silently falling through to a later file would hide the
 * broken file the user most likely meant to use. A candidate whose parent chain hits a non-directory entry
 * (the read fails with "Not a directory") cannot exist either, so it is skipped too; any other unreadable
 * candidate, such as one denied by permissions, stays fatal.
 */
object ConfigDiscovery:
  /**
   * Loads the first candidate of [[ConfigLocations.candidates]] that exists.
   *
   * `load` must report a missing file as [[ConfigError.NotFound]]. That case, and an [[ConfigError.Unreadable]]
   * under a non-directory parent (ENOTDIR), move on to the next candidate; any other error fails the effect.
   * The result is `None` when no candidate exists. Defaults to [[ConfigLoader.load]].
   */
  def discover(
      env: Environment,
      load: os.Path => IO[ConfigError, InstallConfig] = ConfigLoader.load,
  ): IO[ConfigError, Option[DiscoveredConfig]] =
    ConfigLocations.candidates(env).flatMap(firstExisting(_, load))

  private def firstExisting(
      candidates: Vector[os.Path],
      load: os.Path => IO[ConfigError, InstallConfig],
  ): IO[ConfigError, Option[DiscoveredConfig]] = candidates match
    case head +: tail => load(head).foldZIO(
        error =>
          skippable(error).flatMap(skip => if skip then firstExisting(tail, load) else ZIO.fail(error)),
        config => ZIO.succeed(Some(DiscoveredConfig(head, config))),
      )
    case _            => ZIO.succeed(None)

  // No wildcard: a new `ConfigError` case is meant to be a compile error here, so whether discovery may skip
  // it is decided on purpose rather than defaulting to fatal.
  private def skippable(error: ConfigError): UIO[Boolean] = error match
    case ConfigError.NotFound(_)         => ZIO.succeed(true)
    case ConfigError.Unreadable(path, _) => underNonDirectory(path)
    case ConfigError.Parse(_, _) | ConfigError.UnsupportedFormat(_, _) | ConfigError.Invalid(_, _) |
        ConfigError.NoWorkingDirectory(_) => ZIO.succeed(false)

  // ENOTDIR: some proper ancestor exists and is not a directory (links followed), so `path` cannot exist.
  // An I/O error (such as EACCES) makes `Files.exists` return false, keeping the original error fatal.
  private def underNonDirectory(path: os.Path): UIO[Boolean] = ZIO
    .attemptBlocking(ancestors(path).exists: ancestor =>
      val nio = ancestor.toNIO
      Files.exists(nio) && !Files.isDirectory(nio))
    .orElseSucceed(false)

  // The root is never a regular file, and stopping before it keeps `os.up` from ever being applied to it.
  private def ancestors(path: os.Path): Iterator[os.Path] =
    Iterator.iterate(path)(_ / os.up).takeWhile(_ != os.root).drop(1)
