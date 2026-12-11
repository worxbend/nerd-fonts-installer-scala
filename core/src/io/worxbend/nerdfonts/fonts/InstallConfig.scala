package io.worxbend.nerdfonts.fonts

import io.worxbend.nerdfonts.Quoting

/**
 * A validated install configuration: what to install, where, and whether to refresh the font cache.
 *
 * Each field is a validated domain value. The collection rules (at least one family, no duplicates) are
 * guaranteed only for values produced by [[InstallConfig.validated]]: `apply` and `copy` stay public for
 * compatibility and do not re-check them. Raw input should enter through [[InstallConfig.validated]].
 */
final case class InstallConfig(
    selector: ReleaseSelector,
    destination: DestinationPath,
    refreshFontCache: RefreshFontCache,
    families: Vector[FamilyName],
)

object InstallConfig:
  /**
   * Validates and normalises raw (already defaulted) input in a fixed order: release, destination, empty
   * family list, then each family in turn (unsafe before duplicate). The first failure wins, so exactly
   * one error is reported at a time.
   */
  def validated(
      release: String,
      destination: String,
      refreshFontCache: RefreshFontCache,
      families: Vector[String],
  ): Either[ConfigValidationError, InstallConfig] =
    for
      tag   <- ReleaseTag.parse(release).toRight(ConfigValidationError.ReleaseRequired)
      root  <- DestinationPath.parse(destination).toRight(ConfigValidationError.DestinationRequired)
      names <- validatedFamilies(families)
    yield InstallConfig(ReleaseSelector.of(tag), root, refreshFontCache, names)

  /** Families accepted so far: `names` keeps input order, `seen` makes the duplicate check O(1). */
  final private case class Accepted(names: Vector[FamilyName], seen: Set[FamilyName])

  private def validatedFamilies(raw: Vector[String]): Either[ConfigValidationError, Vector[FamilyName]] =
    if raw.isEmpty then Left(ConfigValidationError.NoFamilies)
    else
      raw
        .map(_.trim)
        .foldLeft[Either[ConfigValidationError, Accepted]](Right(Accepted(Vector.empty, Set.empty))):
          (accepted, candidate) => accepted.flatMap(appendFamily(_, candidate))
        .map(_.names)

  private def appendFamily(
      accepted: Accepted,
      candidate: String,
  ): Either[ConfigValidationError, Accepted] = FamilyName
    .parse(candidate)
    .left
    .map(ConfigValidationError.InvalidFamily(_))
    .flatMap: name =>
      if accepted.seen.contains(name) then Left(ConfigValidationError.DuplicateFamily(name))
      else Right(Accepted(accepted.names :+ name, accepted.seen + name))

/** Why raw configuration input was rejected; each case renders its user-facing message verbatim. */
enum ConfigValidationError:
  case ReleaseRequired
  case DestinationRequired
  case NoFamilies
  case InvalidFamily(cause: FamilyNameError)
  case DuplicateFamily(name: FamilyName)

  /** The message alone, with no prefix; not `TerminalSafe`-sanitised, but a family is `Quoting`-escaped. */
  def render: String = this match
    case ReleaseRequired       => "release is required"
    case DestinationRequired   => "destination is required"
    case NoFamilies            => "at least one font family is required"
    case InvalidFamily(cause)  => cause.render
    case DuplicateFamily(name) => s"duplicate font family ${Quoting.quote(name.value)}"
