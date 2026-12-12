package io.worxbend.nerdfonts.releases

import io.worxbend.nerdfonts.Deadline
import io.worxbend.nerdfonts.fonts.ReleaseTag
import io.worxbend.nerdfonts.http.ByteLimit
import io.worxbend.nerdfonts.http.HttpClient
import io.worxbend.nerdfonts.http.HttpError
import io.worxbend.nerdfonts.http.HttpRequest
import io.worxbend.nerdfonts.http.Url

import scala.annotation.tailrec
import scala.concurrent.duration.DurationInt
import scala.concurrent.duration.FiniteDuration

import zio.IO
import zio.Scope
import zio.ZIO
import zio.json.*
import zio.json.ast.Json

/**
 * The GitHub releases API as a [[ReleaseCatalogue]], fetched one page at a time.
 *
 * Pagination stops when a raw page is empty, not when filtering emptied it: a page of only drafts or
 * asset-less releases must not hide usable releases further on. Each page has one overall deadline
 * covering connect, headers, body and decode. The HTTP port bounds only the connect attempt, so this
 * per-page deadline is the only bound on headers, body and decode. The page body is capped so a hostile
 * or broken API cannot make the process buffer without bound.
 */
final class GitHubReleaseCatalogue private (
    http: HttpClient,
    baseUrl: Url,
    pageBudget: GitHubReleaseCatalogue.PageBudget,
) extends ReleaseCatalogue:

  /**
   * @param maxPages
   *   the most pages fetched; a value below 1 sends no request and yields [[ReleaseError.NoReleases]]
   */
  def this(
      http: HttpClient,
      baseUrl: Url = GitHubReleaseCatalogue.defaultBaseUrl,
      maxPages: Int = GitHubReleaseCatalogue.defaultMaxPages,
      pageLimit: ByteLimit = GitHubReleaseCatalogue.defaultPageLimit,
      pageTimeout: FiniteDuration = GitHubReleaseCatalogue.defaultPageTimeout,
  ) = this(http, baseUrl, GitHubReleaseCatalogue.PageBudget(maxPages, pageLimit, pageTimeout))

  /**
   * Fails with [[ReleaseError.NoReleases]] early on an empty listing. The port allows this: it gives the
   * same result as [[ReleaseSelection.fromListing]] on an empty listing.
   */
  def releases(): IO[ReleaseError, Vector[Release]] = collect(1, Vector.empty).flatMap: all =>
    if all.isEmpty then ZIO.fail(ReleaseError.NoReleases) else ZIO.succeed(all)

  private def collect(page: Int, collected: Vector[Release]): IO[ReleaseError, Vector[Release]] =
    if page > pageBudget.maxPages then ZIO.succeed(collected)
    else
      fetchPage(page).flatMap: fetched =>
        val all = collected ++ fetched.releases
        if fetched.rawCount == 0 || page >= pageBudget.maxPages then ZIO.succeed(all)
        else collect(page + 1, all)

  private def fetchPage(page: Int): IO[ReleaseError, ReleasePage] =
    ZIO.scoped(Deadline.awaited(pageBudget.pageTimeout, timedOut)(fetchPageNow(page)))

  // The response `Scope` stays open until `fetchPage`'s `ZIO.scoped`, outside the deadline race;
  // `Deadline.awaited` awaits this read before that `Scope` closes.
  private def fetchPageNow(page: Int): ZIO[Scope, ReleaseError, ReleasePage] =
    for
      body    <- http.readString(request(page), pageBudget.pageLimit).mapError(ReleaseError.Http(_))
      decoded <- ZIO.fromEither(ReleasePageDecoder.decode(body))
    yield decoded

  private def request(page: Int): HttpRequest = HttpRequest(
    GitHubReleaseCatalogue.pageUrl(baseUrl, page),
    Map("Accept" -> "application/vnd.github+json", "User-Agent" -> HttpRequest.userAgent),
  )

  private def timedOut: ReleaseError = ReleaseError.Http(HttpError.timedOut(pageBudget.pageTimeout))

object GitHubReleaseCatalogue:
  /** The GitHub REST releases endpoint for `ryanoasis/nerd-fonts` (SPEC §5). */
  val defaultBaseUrl: Url = Url("https://api.github.com/repos/ryanoasis/nerd-fonts/releases")

  /** How many API pages are fetched before giving up on finding enough releases. */
  val defaultMaxPages: Int = 5

  /** The byte cap on one API page body; `SizeLimits.apiPage` defaults to it. */
  val defaultPageLimit: ByteLimit = ByteLimit.mebibytes(8)

  /** The deadline for one API page: connect, headers, body and decode. */
  val defaultPageTimeout: FiniteDuration = 30.seconds

  /** The `per_page` value every request sends; GitHub's maximum. */
  val perPage: Int = 100

  /** One fetch budget, so a page count cannot be passed where a byte cap belongs. */
  final private case class PageBudget(maxPages: Int, pageLimit: ByteLimit, pageTimeout: FiniteDuration)

  /** Appends `page` and `per_page` to whatever query the base already carries. */
  private[releases] def pageUrl(base: Url, page: Int): Url =
    val separator = if base.value.contains('?') then "&" else "?"
    Url(s"${base.value}${separator}page=$page&per_page=$perPage")

/** One decoded API page: how many entries the API returned, and the usable releases among them. */
final private[releases] case class ReleasePage(rawCount: Int, releases: Vector[Release])

/**
 * Decodes one page of the releases API with a fixed set of filtering rules: drop drafts and blank tags,
 * keep only `.zip` assets as families (sorted, unique, extension stripped), drop releases with no
 * families, and fall back to the tag when the name is blank. Field type mismatches are decode errors:
 * decoding is strict.
 */
private[releases] object ReleasePageDecoder:
  def decode(body: String): Either[ReleaseError, ReleasePage] =
    for
      json   <- parse(body)
      items  <- json.asArray.map(_.toVector).toRight(malformed("expected a JSON array of releases"))
      usable <- traverse(items)(decodeRelease).map(_.flatten)
    yield ReleasePage(items.size, usable)

  private[releases] def familiesFromAssets(assets: Vector[String]): Vector[String] =
    assets.flatMap(FamilyAsset.stem).distinct.sorted

  private def parse(body: String): Either[ReleaseError, Json] = body
    .fromJson[Json]
    .left
    .map(message => malformed(if message.isEmpty then "invalid JSON" else message))

  private def decodeRelease(item: Json): Either[ReleaseError, Option[Release]] =
    for
      fields <- item.asObject.toRight(malformed("release entry is not an object"))
      draft  <- optionalBool(fields, "draft")
      tag    <- optionalString(fields, "tag_name")
      name   <- optionalString(fields, "name")
      assets <- assetNames(fields)
    yield if draft then None else ReleaseTag.parse(tag).flatMap(usableRelease(_, name, assets))

  private def usableRelease(tag: ReleaseTag, name: String, assets: Vector[String]): Option[Release] =
    val families = familiesFromAssets(assets)
    val trimmed  = name.trim
    Option.when(families.nonEmpty)(Release(if trimmed.isEmpty then tag.value else trimmed, tag, families))

  private def assetNames(fields: Json.Obj): Either[ReleaseError, Vector[String]] =
    present(fields, "assets") match
      case None         => Right(Vector.empty)
      case Some(assets) => assets.asArray
          .toRight(malformed("field assets: expected an array"))
          .flatMap(entries => traverse(entries.toVector)(assetName))

  private def assetName(asset: Json): Either[ReleaseError, String] =
    asset.asObject.toRight(malformed("asset entry is not an object")).flatMap(optionalString(_, "name"))

  private def optionalString(fields: Json.Obj, key: String): Either[ReleaseError, String] =
    optional(fields, key, "", "a string")(_.asString)

  private def optionalBool(fields: Json.Obj, key: String): Either[ReleaseError, Boolean] =
    optional(fields, key, false, "a boolean")(_.asBoolean)

  // A field that is absent or `null` is not present: callers then take their default.
  private def present(fields: Json.Obj, key: String): Option[Json] = fields.get(key).filterNot(_ == Json.Null)

  // A non-present field takes `default`; a present one must project to `A` or it is a decode error.
  private def optional[A](fields: Json.Obj, key: String, default: A, kind: String)(
      project: Json => Option[A],
  ): Either[ReleaseError, A] = present(fields, key) match
    case None        => Right(default)
    case Some(value) => project(value).toRight(malformed(s"field $key: expected $kind"))

  /** Applies `f` in order, stopping at the first error. */
  private def traverse[A, B](items: Vector[A])(
      f: A => Either[ReleaseError, B],
  ): Either[ReleaseError, Vector[B]] =
    val out                                               = Vector.newBuilder[B]
    @tailrec
    def loop(index: Int): Either[ReleaseError, Vector[B]] =
      if index >= items.length then Right(out.result())
      else
        f(items(index)) match
          case Left(error)  => Left(error)
          case Right(value) =>
            val _ = out.addOne(value)
            loop(index + 1)
    loop(0)

  private def malformed(message: String): ReleaseError = ReleaseError.Decode(message)
