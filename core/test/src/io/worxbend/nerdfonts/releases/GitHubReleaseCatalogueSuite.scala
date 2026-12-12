package io.worxbend.nerdfonts.releases

import io.worxbend.nerdfonts.TestValues.tag
import io.worxbend.nerdfonts.http.ByteLimit
import io.worxbend.nerdfonts.http.HttpClient
import io.worxbend.nerdfonts.http.HttpError
import io.worxbend.nerdfonts.http.HttpRequest
import io.worxbend.nerdfonts.http.HttpResponse
import io.worxbend.nerdfonts.http.InMemoryHttpClient
import io.worxbend.nerdfonts.http.InMemoryHttpClient.Body
import io.worxbend.nerdfonts.http.InMemoryHttpClient.Response
import io.worxbend.nerdfonts.http.Overflow
import io.worxbend.nerdfonts.http.StallingResponse
import io.worxbend.nerdfonts.http.Url

import scala.concurrent.duration.DurationInt

import zio.Chunk
import zio.Promise
import zio.Ref
import zio.Scope
import zio.ZIO
import zio.json.*
import zio.json.ast.Json
import zio.test.Spec
import zio.test.TestAspect
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/** The release-listing scenarios, including the request deadline and the page cap. */
object GitHubReleaseCatalogueSuite extends ZIOSpecDefault:
  private val base = Url("https://api.test/releases")

  private def page(number: Int): Url = Url(s"https://api.test/releases?page=$number&per_page=100")

  private def release(name: String, tag: String, assets: Vector[String], draft: Boolean = false): Json.Obj =
    Json.Obj(
      Chunk(
        "name"     -> Json.Str(name),
        "tag_name" -> Json.Str(tag),
        "draft"    -> Json.Bool(draft),
        "assets"   -> Json.Arr(Chunk.from(assets.map(asset => Json.Obj(Chunk("name" -> Json.Str(asset)))))),
      ),
    )

  private def json(entries: Json.Obj*): Response = Response.ok(Json.Arr(Chunk.from(entries)).toJson)

  private val emptyPage = json()

  // Well under the 8 MiB page cap, yet deep enough to overflow a recursive JSON decoder; zio-json
  // catches that overflow itself and reports "Unexpected structure", which these tests pin.
  private val tooDeep = "[" * 200000

  private def catalogue(http: InMemoryHttpClient, maxPages: Int): GitHubReleaseCatalogue =
    GitHubReleaseCatalogue(http, baseUrl = base, maxPages = maxPages)

  /** Serves every request with a [[StallingResponse]]. */
  final private class StallingHttpClient(started: Promise[Nothing, Unit], log: Ref[Vector[String]])
      extends HttpClient:
    def get(request: HttpRequest, limit: ByteLimit, overflow: Overflow): ZIO[Scope, HttpError, HttpResponse] =
      StallingResponse(started, log)

  override def spec: Spec[TestEnvironment, Any] = suite("GitHubReleaseCatalogue")(
    test(
      "fetches and filters pages: blank names fall back to the tag, drafts and asset-less releases are dropped",
    ):
      val http     = InMemoryHttpClient(
        Map(
          page(1) -> json(
            release("", "v3.4.0", Vector("Hack.zip", "README.md")),
            release("draft", "v3.5.0", Vector("Ignored.zip"), draft = true),
          ),
          page(2) -> json(
            release("No assets", "v3.3.0", Vector.empty),
            release("v3.2.0", "v3.2.0", Vector("JetBrainsMono.zip")),
          ),
          page(3) -> emptyPage,
        ),
      )
      val expected = Vector(
        Release("v3.4.0", tag("v3.4.0"), Vector("Hack")),
        Release("v3.2.0", tag("v3.2.0"), Vector("JetBrainsMono")),
      )
      catalogue(http, maxPages = 3).releases().either.map { result =>
        assertTrue(result == Right(expected), http.requests.map(_.url) == Vector(page(1), page(2), page(3)))
      }
    ,
    test("sends the GitHub Accept header and the User-Agent on every page"):
      val http = InMemoryHttpClient(Map(page(1) -> emptyPage))
      catalogue(http, maxPages = 1).releases().either.map { result =>
        assertTrue(
          result == Left(ReleaseError.NoReleases),
          http.requests.map(_.headers) ==
            Vector(Map("Accept" -> "application/vnd.github+json", "User-Agent" -> "nerd-fonts-installer")),
        )
      }
    ,
    test("continues past a page that filters to nothing"):
      val http     = InMemoryHttpClient(
        Map(
          page(1) -> json(release("draft", "v9.9.9", Vector("Hack.zip"), draft = true)),
          page(2) -> json(release("v3.4.0", "v3.4.0", Vector("Hack.zip"))),
          page(3) -> emptyPage,
        ),
      )
      val expected = Vector(Release("v3.4.0", tag("v3.4.0"), Vector("Hack")))
      catalogue(http, maxPages = 5).releases().either.map { result =>
        assertTrue(result == Right(expected), http.requests.size == 3)
      }
    ,
    test("stops at the maximum page count even when pages keep coming"):
      val full = json(release("v3.4.0", "v3.4.0", Vector("Hack.zip")))
      val http = InMemoryHttpClient(Map(page(1) -> full, page(2) -> full, page(3) -> full))
      catalogue(http, maxPages = 2).releases().either.map { result =>
        assertTrue(result.map(_.size) == Right(2), http.requests.size == 2)
      }
    ,
    test("a failure on page 2 aborts without returning partial releases from page 1"):
      val page1    = json(release("v3.4.0", "v3.4.0", Vector("Hack.zip")))
      val failures = Vector(
        ("403", Response.status(403), ReleaseError.Http(HttpError.Status(403))),
        (
          "transport",
          Response.transport("dial tcp: connection refused"),
          ReleaseError.Http(HttpError.Transport("dial tcp: connection refused")),
        ),
        ("decode", Response.ok("["), ReleaseError.Decode("Unexpected end of input")),
      )
      ZIO
        .foreach(failures) { (label, response, _) =>
          val http = InMemoryHttpClient(Map(page(1) -> page1, page(2) -> response))
          catalogue(http, maxPages = 3)
            .releases()
            .either
            .map(result => (label, result, http.requests.map(_.url)))
        }
        .map { outcomes =>
          assertTrue(
            outcomes == failures
              .map((label, _, expected) => (label, Left(expected), Vector(page(1), page(2)))),
          )
        }
    ,
    test("a page cap below one sends no request and is NoReleases"):
      ZIO
        .foreach(Vector(0, -1)) { maxPages =>
          val http = InMemoryHttpClient(Map.empty)
          catalogue(http, maxPages).releases().either.map(result => (result, http.requests))
        }
        .map { outcomes =>
          assertTrue(outcomes.forall(_ == (Left(ReleaseError.NoReleases), Vector.empty[HttpRequest])))
        }
    ,
    test("a non-2xx page is an Http error rendered with the status line"):
      val http = InMemoryHttpClient(Map(page(1) -> Response.status(403, """{"message":"rate limited"}""")))
      catalogue(http, maxPages = 1).releases().either.map { result =>
        assertTrue(
          result == Left(ReleaseError.Http(HttpError.Status(403))),
          result.left.map(_.render) == Left("list Nerd Fonts releases: 403 Forbidden"),
        )
      }
    ,
    test("malformed JSON is a Decode error carrying the decoder's message"):
      val http = InMemoryHttpClient(Map(page(1) -> Response.ok("[")))
      catalogue(http, maxPages = 1).releases().either.map { result =>
        assertTrue(
          result == Left(ReleaseError.Decode("Unexpected end of input")),
          result.left.map(_.render) == Left("decode Nerd Fonts releases: Unexpected end of input"),
        )
      }
    ,
    test("a JSON document that is not an array is a Decode error"):
      val http = InMemoryHttpClient(Map(page(1) -> Response.ok("""{"message":"unexpected"}""")))
      catalogue(http, maxPages = 1).releases().either.map { result =>
        assertTrue(result == Left(ReleaseError.Decode("expected a JSON array of releases")))
      }
    ,
    test("a page nested too deeply is a Decode error, not a fatal stack overflow"):
      val http = InMemoryHttpClient(Map(page(1) -> Response.ok(tooDeep)))
      catalogue(http, maxPages = 1).releases().either.map { result =>
        assertTrue(result == Left(ReleaseError.Decode("Unexpected structure")))
      }
    ,
    test("a field of the wrong type is a Decode error under strict decoding"):
      val http = InMemoryHttpClient(Map(page(1) -> Response.ok("""[{"tag_name": 42}]""")))
      catalogue(http, maxPages = 1).releases().either.map { result =>
        assertTrue(result == Left(ReleaseError.Decode("field tag_name: expected a string")))
      }
    ,
    test("an empty first page is NoReleases"):
      val http = InMemoryHttpClient(Map(page(1) -> emptyPage))
      catalogue(http, maxPages = 1)
        .releases()
        .either
        .map(result => assertTrue(result == Left(ReleaseError.NoReleases)))
    ,
    test("pages that all filter to nothing are NoReleases"):
      val drafts = json(release("draft", "v9.9.9", Vector("Hack.zip"), draft = true))
      val http   = InMemoryHttpClient(Map(page(1) -> drafts, page(2) -> drafts, page(3) -> emptyPage))
      catalogue(http, maxPages = 2)
        .releases()
        .either
        .map(result => assertTrue(result == Left(ReleaseError.NoReleases)))
    ,
    test("a transport failure is an Http error rendered with its cause"):
      val http = InMemoryHttpClient(Map(page(1) -> Response.transport("dial tcp: connection refused")))
      catalogue(http, maxPages = 1).releases().either.map { result =>
        assertTrue(
          result == Left(ReleaseError.Http(HttpError.Transport("dial tcp: connection refused"))),
          result.left.map(_.render) == Left("list Nerd Fonts releases: dial tcp: connection refused"),
        )
      }
    ,
    test("a page larger than the page limit is an Http error"):
      val http = InMemoryHttpClient(Map(page(1) -> json(release("v3.4.0", "v3.4.0", Vector("Hack.zip")))))
      GitHubReleaseCatalogue(http, base, maxPages = 1, pageLimit = ByteLimit.bytes(8)).releases().either.map {
        result => assertTrue(result == Left(ReleaseError.Http(HttpError.TooLarge(ByteLimit.bytes(8), None))))
      }
    ,
    test("a page reset mid-stream is an Http error carrying the reset, not an escaping exception"):
      val resetPartway = Body.failingAfter(2, "Connection reset", okByte = '['.toInt)
      val http         = InMemoryHttpClient(Map(page(1) -> Response.Served(200, Map.empty, resetPartway)))
      catalogue(http, maxPages = 1).releases().either.map { result =>
        assertTrue(result == Left(ReleaseError.Http(HttpError.Transport("Connection reset"))))
      }
    ,
    test("a page that never answers hits the per-page deadline"):
      val http =
        InMemoryHttpClient(Map(page(1) -> Response.Served(200, Map.empty, Body.blockingUntilInterrupted)))
      GitHubReleaseCatalogue(http, base, maxPages = 1, pageTimeout = 100.millis).releases().either.map {
        result =>
          assertTrue(
            result == Left(ReleaseError.Http(HttpError.Transport("timed out after 100 milliseconds"))),
          )
      }
    @@ TestAspect.withLiveClock,
    test("an interrupted page fetch ends its read before the response scope closes"):
      for
        started <- Promise.make[Nothing, Unit]
        log     <- Ref.make(Vector.empty[String])
        fiber   <- GitHubReleaseCatalogue(StallingHttpClient(started, log), base, maxPages = 1).releases().fork
        _       <- started.await
        _       <- fiber.interrupt
        entries <- log.get
      yield assertTrue(entries == Vector("read-ended", "closed"))
    @@ TestAspect.withLiveClock,
    test("a blank tag drops the release and a missing draft field means not a draft"):
      val http = InMemoryHttpClient(
        Map(
          page(1) -> Response.ok(
            """[{"name":"x","tag_name":"  ","assets":[{"name":"A.zip"}]},{"tag_name":"v1","assets":[{"name":"B.zip"}]}]""",
          ),
          page(2) -> emptyPage,
        ),
      )
      catalogue(http, maxPages = 2).releases().either.map { result =>
        assertTrue(result == Right(Vector(Release("v1", tag("v1"), Vector("B")))))
      }
    ,
    test("the decoder's null fields take their defaults and each malformed shape names its fault"):
      val oneRelease = (name: String) => Right(ReleasePage(1, Vector(Release(name, tag("v1"), Vector("A")))))
      val rows       = Vector(
        (
          "null name falls back to the tag",
          """[{"name":null,"tag_name":"v1","assets":[{"name":"A.zip"}]}]""",
          oneRelease("v1"),
        ),
        (
          "null draft means not a draft",
          """[{"draft":null,"tag_name":"v1","assets":[{"name":"A.zip"}]}]""",
          oneRelease("v1"),
        ),
        (
          "null assets drop the release",
          """[{"tag_name":"v1","assets":null}]""",
          Right(ReleasePage(1, Vector.empty)),
        ),
        ("a non-object entry", "[1]", Left(ReleaseError.Decode("release entry is not an object"))),
        (
          "assets not an array",
          """[{"assets":{}}]""",
          Left(ReleaseError.Decode("field assets: expected an array")),
        ),
        (
          "a non-object asset",
          """[{"assets":[1]}]""",
          Left(ReleaseError.Decode("asset entry is not an object")),
        ),
        (
          "draft not a boolean",
          """[{"draft":"no"}]""",
          Left(ReleaseError.Decode("field draft: expected a boolean")),
        ),
      )
      val decoded    = rows.map((label, body, _) => label -> ReleasePageDecoder.decode(body))
      val expected   = rows.map((label, _, outcome) => label -> outcome)
      assertTrue(decoded == expected)
    ,
    test("the decoder handles missing or null tag_name, assets, and asset.name and rejects non-string names"):
      val oneRelease = Right(ReleasePage(1, Vector(Release("v1", tag("v1"), Vector("A")))))
      val emptyPage1 = Right(ReleasePage(1, Vector.empty))
      val rows       = Vector(
        (
          "non-string name",
          """[{"name":123,"tag_name":"v1","assets":[{"name":"A.zip"}]}]""",
          Left(ReleaseError.Decode("field name: expected a string")),
        ),
        (
          "non-string asset name",
          """[{"tag_name":"v1","assets":[{"name":123}]}]""",
          Left(ReleaseError.Decode("field name: expected a string")),
        ),
        (
          "missing tag_name drops the release",
          """[{"name":"v1","assets":[{"name":"A.zip"}]}]""",
          emptyPage1,
        ),
        (
          "null tag_name drops the release",
          """[{"name":"v1","tag_name":null,"assets":[{"name":"A.zip"}]}]""",
          emptyPage1,
        ),
        (
          "missing assets drop the release",
          """[{"name":"v1","tag_name":"v1"}]""",
          emptyPage1,
        ),
        (
          "missing asset name is ignored when another zip asset exists",
          """[{"tag_name":"v1","assets":[{},{"name":"A.zip"}]}]""",
          oneRelease,
        ),
        (
          "null asset name is ignored when another zip asset exists",
          """[{"tag_name":"v1","assets":[{"name":null},{"name":"A.zip"}]}]""",
          oneRelease,
        ),
        (
          "only missing or null asset names drop the release",
          """[{"tag_name":"v1","assets":[{},{"name":null}]}]""",
          emptyPage1,
        ),
      )
      val decoded    = rows.map((label, body, _) => label -> ReleasePageDecoder.decode(body))
      val expected   = rows.map((label, _, outcome) => label -> outcome)
      assertTrue(decoded == expected)
    ,
    test("unsafe and control-character asset stems survive decoding verbatim in Release.families"):
      val body =
        s"""[{"tag_name":"v1","assets":[{"name":"../Evil.zip"},{"name":"Bad${'\\'}u001b[2J.zip"}]}]"""
      assertTrue(
        ReleasePageDecoder.decode(body) ==
          Right(ReleasePage(1, Vector(Release("v1", tag("v1"), Vector("../Evil", "Bad\u001b[2J"))))),
      )
    ,
    test("the decoder turns a body nested too deeply into a Decode error, not a fatal stack overflow"):
      assertTrue(ReleasePageDecoder.decode(tooDeep) == Left(ReleaseError.Decode("Unexpected structure")))
    ,
    test("families are the sorted unique zip stems, case-insensitively on the extension"):
      val assets = Vector(
        "JetBrainsMono.zip",
        "README.md",
        "Hack.ZIP",
        "JetBrainsMono.zip",
        "SymbolsOnly.tar.xz",
        ".zip",
        ".ZIP",
      )
      assertTrue(ReleasePageDecoder.familiesFromAssets(assets) == Vector("Hack", "JetBrainsMono"))
    ,
    // Locale independence (a Turkish default locale must not break `.ZIP`) is enforced statically by the
    // `defaultLocaleCaseFolding` scalafix rule rather than by mutating the JVM-global default locale here,
    // which raced every other suite under the parallel runner.
    test("page URLs append to an existing query string"):
      val url = GitHubReleaseCatalogue.pageUrl(Url("https://example.test/releases?existing=1"), 3)
      assertTrue(url == Url("https://example.test/releases?existing=1&page=3&per_page=100"))
    ,
    test("the defaults are the GitHub API, five pages, 8 MiB and 30 seconds"):
      assertTrue(
        GitHubReleaseCatalogue.defaultBaseUrl == Url(
          "https://api.github.com/repos/ryanoasis/nerd-fonts/releases",
        ),
        GitHubReleaseCatalogue.defaultMaxPages == 5,
        GitHubReleaseCatalogue.defaultPageLimit == ByteLimit.mebibytes(8),
        GitHubReleaseCatalogue.defaultPageTimeout == 30.seconds,
      ),
  ) @@ TestAspect.timeout(zio.Duration.fromScala(60.seconds))
