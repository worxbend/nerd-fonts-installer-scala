package io.worxbend.nerdfonts.cli

import io.worxbend.nerdfonts.releases.ReleaseError

/**
 * The one place an application result becomes a POSIX exit status.
 *
 * The classification rule: only the user-correctable failures (no config, an unknown release tag, no
 * releases at all) are 2; everything else that went wrong, including a config file that exists but cannot be
 * loaded, is 1. A malformed or unknown flag is a `2` produced by the hand-rolled parser (SPEC §7), and
 * `--help`/`--version` are a `0` produced there too. At the process edge `app.Main.codeOf` maps an externally
 * interrupted fiber to [[failure]], and a second SIGINT halts with 130; ARCHITECTURE invariant 20 lists every
 * source.
 */
object ExitCode:
  /** A completed run, `--help` or `--version`. */
  val success: Int = 0

  /** Any failure that is not user-correctable, including an interrupted run. */
  val failure: Int = 1

  /** A user-correctable failure or a malformed command line. */
  val usage: Int = 2

  /**
   * The exit status for an application result, by the classification rule above.
   *
   * Every failure case is listed, so a new `AppFailure` or `ReleaseError` case is a non-exhaustive-match
   * error under -Werror rather than a silent exit 1.
   */
  def of(result: Either[AppFailure, AppOutcome]): Int = result match
    case Right(_)                                                                            => success
    case Left(AppFailure.NoConfig(_))                                                        => usage
    case Left(AppFailure.Release(ReleaseError.NotFound(_) | ReleaseError.NoReleases))        => usage
    case Left(AppFailure.Config(_, _) | AppFailure.DiscoveredConfig(_))                      => failure
    case Left(AppFailure.Release(ReleaseError.Http(_) | ReleaseError.Decode(_)))             => failure
    case Left(AppFailure.Destination(_) | AppFailure.Install(_) | AppFailure.Interrupted(_)) => failure
