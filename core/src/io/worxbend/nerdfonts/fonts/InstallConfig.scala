package io.worxbend.nerdfonts.fonts

import io.worxbend.nerdfonts.Quoting

import scala.annotation.tailrec

/**
 * A validated install configuration: what to install, where, and whether to refresh the font cache.
 *
 * Each field is a validated domain value. The collection rules (at least one family, no duplicates) are
 * guaranteed only for values produced by [[InstallConfig.validated]] or [[InstallConfig.fromValidated]]:
 * `apply` and `copy` stay public for compatibility and do not re-check them. Raw input should enter through
 * [[InstallConfig.validated]].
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

  /**
   * Enforces the non-empty and duplicate-free family invariants on already-validated domain values without
   * re-parsing `selector` (preserving `Tagged(ReleaseTag("latest"))`) or trimming padded `FamilyName`s.
   */
  def fromValidated(
      selector: ReleaseSelector,
      destination: DestinationPath,
      refreshFontCache: RefreshFontCache,
      families: Vector[FamilyName],
  ): Either[ConfigValidationError, InstallConfig] = collectUniqueFamilies(families)(Right(_)).map: unique =>
    InstallConfig(selector, destination, refreshFontCache, unique)

  private def validatedFamilies(raw: Vector[String]): Either[ConfigValidationError, Vector[FamilyName]] =
    collectUniqueFamilies(raw): candidate =>
      FamilyName.parse(candidate.trim).left.map(ConfigValidationError.InvalidFamily(_))

  // Validates each element and stops immediately on the first invalid or duplicate family so short-circuit
  // termination and error precedence match across `validated` and `fromValidated`.
  private def collectUniqueFamilies[A](items: Vector[A])(
      validate: A => Either[ConfigValidationError, FamilyName],
  ): Either[ConfigValidationError, Vector[FamilyName]] =
    if items.isEmpty then Left(ConfigValidationError.NoFamilies)
    else
      val out                                                                                        = Vector.newBuilder[FamilyName]
      @tailrec
      def loop(index: Int, seen: Set[FamilyName]): Either[ConfigValidationError, Vector[FamilyName]] =
        if index >= items.length then Right(out.result())
        else
          validate(items(index)) match
            case Left(error)                        => Left(error)
            case Right(name) if seen.contains(name) => Left(ConfigValidationError.DuplicateFamily(name))
            case Right(name)                        =>
              val _ = out.addOne(name)
              loop(index + 1, seen + name)
      loop(0, Set.empty)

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
