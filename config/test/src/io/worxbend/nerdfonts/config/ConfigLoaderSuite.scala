package io.worxbend.nerdfonts.config

import io.worxbend.nerdfonts.Workspace
import io.worxbend.nerdfonts.fonts.ConfigValidationError
import io.worxbend.nerdfonts.fonts.FamilyNameError
import io.worxbend.nerdfonts.fonts.InstallConfig
import io.worxbend.nerdfonts.fonts.RefreshFontCache
import io.worxbend.nerdfonts.fonts.ReleaseSelector

import zio.Cause
import zio.Chunk
import zio.Config
import zio.ConfigProvider
import zio.IO
import zio.UIO
import zio.ZIO
import zio.test.SmartAssertionOps
import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.TestLensAnyOps
import zio.test.TestLensEitherOps
import zio.test.TestResult
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/** The §4 load rules over the three zio-config providers: defaults, validation, format mapping and parsing. */
object ConfigLoaderSuite extends ZIOSpecDefault:
  private def load(dir: os.Path, name: String, text: String): IO[ConfigError, InstallConfig] =
    ZIO.attemptBlockingIO(ConfigFiles.write(dir, name, text)).orDie.flatMap(ConfigLoader.load)

  // Writes `name` into a fresh directory (after `setup` has prepared it) and hands the load result to `check`.
  private def loadedIn[A](name: String, text: os.Path => String, setup: os.Path => Unit = _ => ())(
      check: (os.Path, Either[ConfigError, InstallConfig]) => A,
  ): UIO[A] = ZIO.scoped(
    Workspace
      .scoped("config-loader")
      .flatMap(dir =>
        ZIO.attemptBlockingIO(setup(dir)).orDie *> load(dir, name, text(dir)).either.map(check(dir, _)),
      ),
  )

  private def loaded(name: String, text: String): UIO[Either[ConfigError, InstallConfig]] =
    loadedIn(name, _ => text)((_, result) => result)

  private def families(result: Either[ConfigError, InstallConfig]): Either[String, Vector[String]] =
    result.map(_.families.map(_.value)).left.map(_.render)

  override def spec: Spec[TestEnvironment, Any] = suite("ConfigLoader")(
    test("applies the defaults when release and destination are absent"):
      loaded("fonts.yaml", "families: [JetBrainsMono]\n").map(config =>
        assertTrue(
          config.map(_.selector) == Right(ReleaseSelector.Latest),
          config.map(_.destination.value) == Right("~/.local/share/fonts/NerdFonts"),
          config.map(_.refreshFontCache) == Right(RefreshFontCache.Disabled),
        ),
      )
    ,
    test("an explicit empty string also takes the default"):
      loaded("fonts.yaml", "release: ''\ndestination: \"\"\nfamilies: [Hack]\n").map(config =>
        assertTrue(
          config.map(_.selector) == Right(ReleaseSelector.Latest),
          config.map(_.destination.value) == Right("~/.local/share/fonts/NerdFonts"),
        ),
      )
    ,
    test("trims release, destination and every family"):
      val text = "release: ' v3.4.0 '\ndestination: ' /tmp/fonts '\nfamilies: [' Hack ', ' JetBrainsMono ']\n"
      loaded("fonts.yaml", text).map(config =>
        assertTrue(
          config.map(_.selector.render) == Right("v3.4.0"),
          config.map(_.destination.value) == Right("/tmp/fonts"),
          families(config) == Right(Vector("Hack", "JetBrainsMono")),
        ),
      )
    ,
    test("reads the literal refresh_font_cache key from a YAML boolean"):
      loaded("fonts.yaml", "refresh_font_cache: true\nfamilies: [Hack]\n").map(config =>
        assertTrue(config.map(_.refreshFontCache) == Right(RefreshFontCache.Enabled)),
      )
    ,
    test("does not read a camelCase refreshFontCache key, proving the snake_case binding is what works"):
      loaded("fonts.yaml", "refreshFontCache: true\nfamilies: [Hack]\n").map(config =>
        assertTrue(config.map(_.refreshFontCache) == Right(RefreshFontCache.Disabled)),
      )
    ,
    test("decodes a complete YAML config"):
      val text = "release: v3.4.0\ndestination: /tmp/fonts\nrefresh_font_cache: true\nfamilies: [Hack]\n"
      loaded("fonts.yaml", text).map(config =>
        assertTrue(
          config.map(_.selector.render) == Right("v3.4.0"),
          config.map(_.destination.value) == Right("/tmp/fonts"),
          config.map(_.refreshFontCache) == Right(RefreshFontCache.Enabled),
          families(config) == Right(Vector("Hack")),
        ),
      )
    ,
    test("decodes a complete JSON config leniently through Typesafe Config"):
      val text =
        """{"release":"v3.4.0","destination":"/tmp/fonts","refresh_font_cache":true,"families":["Hack"]}"""
      loaded("fonts.json", text).map(config =>
        assertTrue(
          config.map(_.selector.render) == Right("v3.4.0"),
          config.map(_.destination.value) == Right("/tmp/fonts"),
          config.map(_.refreshFontCache) == Right(RefreshFontCache.Enabled),
          families(config) == Right(Vector("Hack")),
        ),
      )
    ,
    test("decodes a complete HOCON config"):
      val text = "release = v3.4.0\ndestination = /tmp/fonts\nrefresh_font_cache = true\nfamilies = [Hack]\n"
      loaded("fonts.hocon", text).map(config =>
        assertTrue(
          config.map(_.selector.render) == Right("v3.4.0"),
          config.map(_.destination.value) == Right("/tmp/fonts"),
          config.map(_.refreshFontCache) == Right(RefreshFontCache.Enabled),
          families(config) == Right(Vector("Hack")),
        ),
      )
    ,
    test("decodes a .conf file as HOCON, not YAML"):
      loaded("fonts.conf", "families = [Hack, JetBrainsMono]\n").map(config =>
        assertTrue(families(config) == Right(Vector("Hack", "JetBrainsMono"))),
      )
    ,
    test("decodes a .yml file as YAML"):
      loaded("fonts.yml", "families:\n  - Hack\n  - Inter\n").map(config =>
        assertTrue(families(config) == Right(Vector("Hack", "Inter"))),
      )
    ,
    test("decodes an uppercase .JSON extension case-insensitively"):
      loaded("fonts.JSON", """{"families":["Hack"]}""").map(config =>
        assertTrue(families(config) == Right(Vector("Hack"))),
      )
    ,
    test("decodes a leading-dot .yaml filename as YAML"):
      loaded(".yaml", "families: [Hack]\n").map(config =>
        assertTrue(families(config) == Right(Vector("Hack"))),
      )
    ,
    test("decodes a leading-dot .json filename as JSON"):
      loaded(".json", """{"families":["Hack"]}""").map(config =>
        assertTrue(families(config) == Right(Vector("Hack"))),
      )
    ,
    test("coerces a bare scalar where a family list is expected into a one-element list"):
      loaded("fonts.yaml", "families: FiraCode\n").map(config =>
        assertTrue(families(config) == Right(Vector("FiraCode"))),
      )
    ,
    test("coerces a bare HOCON scalar where a family list is expected into a one-element list"):
      loaded("fonts.conf", "families = FiraCode\n").map(config =>
        assertTrue(families(config) == Right(Vector("FiraCode"))),
      )
    ,
    test("coerces a bare JSON scalar where a family list is expected into a one-element list"):
      loaded("fonts.json", """{"families":"FiraCode"}""").map(config =>
        assertTrue(families(config) == Right(Vector("FiraCode"))),
      )
    ,
    test("coerces a numeric family entry to a string"):
      loaded("fonts.yaml", "families: [3270]\n").map(config =>
        assertTrue(families(config) == Right(Vector("3270"))),
      )
    ,
    test("accepts an unknown key rather than rejecting it"):
      loaded("fonts.yaml", "families: [Hack]\nfont_family: Hack\n").map(config =>
        assertTrue(families(config) == Right(Vector("Hack"))),
      )
    ,
    test("rejects a release that is blank after trimming"):
      loaded("fonts.yaml", "release: '   '\ndestination: /tmp/fonts\nfamilies: [Hack]\n").map(result =>
        assertTrue(result.left.map(_.render) == Left("release is required")),
      )
    ,
    test("rejects a destination that is blank after trimming"):
      loaded("fonts.yaml", "release: latest\ndestination: '   '\nfamilies: [Hack]\n").map(result =>
        assertTrue(result.left.map(_.render) == Left("destination is required")),
      )
    ,
    test("rejects a family that is blank after trimming"):
      loaded("fonts.yaml", "release: latest\ndestination: /tmp/fonts\nfamilies: ['   ']\n").map(result =>
        assertTrue(result.left.map(_.render) == Left("font family names cannot be empty")),
      )
    ,
    test("an empty family list reaches the app's own at-least-one validation"):
      loaded("fonts.yaml", "families: []\n").map(result =>
        assertTrue(result.left.map(_.render) == Left("at least one font family is required")),
      )
    ,
    test("rejects duplicate families"):
      loaded("fonts.yaml", "families: [Hack, Hack]\n").map(result =>
        assertTrue(result.left.map(_.render) == Left("duplicate font family \"Hack\"")),
      )
    ,
    test("rejects duplicate families that only differ by surrounding whitespace"):
      loaded("fonts.yaml", "families: [Hack, ' Hack ']\n").map(result =>
        assertTrue(result.left.map(_.render) == Left("duplicate font family \"Hack\"")),
      )
    ,
    test("rejects an unsafe family name with the family-name message"):
      loadedIn("fonts.yaml", _ => "families: ['Hack/Regular']\n"): (dir, result) =>
        val unsafe = ConfigValidationError.InvalidFamily(FamilyNameError.Unsafe("Hack/Regular"))
        assertTrue(
          result == Left(ConfigError.Invalid(dir / "fonts.yaml", unsafe)),
          result.left.map(_.render) == Left("unsafe font family name \"Hack/Regular\""),
        )
    ,
    test("rejects a JSON family name holding an unpaired surrogate as unsafe"):
      val text = "{\"release\":\"v3.4.0\",\"destination\":\"/tmp/fonts\",\"families\":[\"Foo\\uD800\"]}"
      loadedIn("fonts.json", _ => text): (dir, result) =>
        val unsafe = ConfigValidationError.InvalidFamily(FamilyNameError.Unsafe("Foo\uD800"))
        assertTrue(result == Left(ConfigError.Invalid(dir / "fonts.json", unsafe)))
    ,
    test("an empty file is a document with every key absent"):
      loaded("fonts.yaml", "").map(result =>
        assertTrue(result.left.map(_.render) == Left("at least one font family is required")),
      )
    ,
    test("a comment-only YAML file is a document with every key absent"):
      loaded("fonts.yaml", "# comment only\n").map(result =>
        assertTrue(result.left.map(_.render) == Left("at least one font family is required")),
      )
    ,
    test("a null YAML document leaves every key absent"):
      loaded("fonts.yaml", "null\n").map(result =>
        assertTrue(result.left.map(_.render) == Left("at least one font family is required")),
      )
    ,
    test("a null release field leaves the release selector at its default"):
      loaded("fonts.yaml", "release: null\nfamilies: [Hack]\n").map(config =>
        assertTrue(
          config.map(_.selector) == Right(ReleaseSelector.Latest),
          families(config) == Right(Vector("Hack")),
        ),
      )
    ,
    test("an empty JSON object leaves every key absent"):
      loaded("fonts.json", "{}").map(result =>
        assertTrue(result.left.map(_.render) == Left("at least one font family is required")),
      )
    ,
    test("an empty HOCON file leaves every key absent"):
      loaded("fonts.conf", "").map(result =>
        assertTrue(result.left.map(_.render) == Left("at least one font family is required")),
      )
    ,
    test("accepts a UTF-8 BOM at the start of a YAML file"):
      loaded("fonts.yaml", "\uFEFFfamilies: [Hack]\n").map(config =>
        assertTrue(families(config) == Right(Vector("Hack"))),
      )
    ,
    test("accepts a UTF-8 BOM at the start of a JSON file"):
      loaded("fonts.json", "\uFEFF{\"families\":[\"Hack\"]}").map(config =>
        assertTrue(families(config) == Right(Vector("Hack"))),
      )
    ,
    test("accepts a UTF-8 BOM at the start of a HOCON file"):
      loaded("fonts.conf", "\uFEFFfamilies = [Hack]\n").map(config =>
        assertTrue(families(config) == Right(Vector("Hack"))),
      )
    ,
    test("a validation failure carries the path but renders only the message"):
      loadedIn("fonts.yaml", _ => "families: []\n"): (dir, result) =>
        assertTrue(
          result.left.map(_.render) == Left("at least one font family is required"),
          result == Left(ConfigError.Invalid(dir / "fonts.yaml", ConfigValidationError.NoFamilies)),
        )
    ,
    test("a missing file is NotFound and renders the open error"):
      Workspace.use("config-loader") { dir =>
        val path = dir / "missing.yaml"
        ConfigLoader
          .load(path)
          .either
          .map(result =>
            assertTrue(
              result == Left(ConfigError.NotFound(path)),
              result.left.map(_.render) == Left(s"open $path: no such file or directory"),
            ),
          )
      }
    ,
    test("a missing file with an unsupported extension is UnsupportedFormat rather than NotFound"):
      Workspace.use("config-loader") { dir =>
        val path = dir / "missing.toml"
        ConfigLoader
          .load(path)
          .either
          .map(result =>
            assertTrue(
              result == Left(ConfigError.UnsupportedFormat(path, ".toml")),
              result.left.map(_.render) == Left(s"$path: unsupported config extension \".toml\""),
            ),
          )
      }
    ,
    test("a path that exists but cannot be read as a file is Unreadable, not NotFound"):
      Workspace.use("config-loader") { dir =>
        val directory = dir / "fonts.yaml"
        ZIO.attemptBlockingIO(os.makeDir(directory)).orDie *> ConfigLoader
          .load(directory)
          .either
          .map(result => assertTrue(result.is(_.left.subtype[ConfigError.Unreadable]).path == directory))
      }
    ,
    test("an unknown extension is a hard error, not a silent YAML guess"):
      loadedIn("fonts.txt", _ => "families: [Hack]\n"): (dir, result) =>
        assertTrue(result == Left(ConfigError.UnsupportedFormat(dir / "fonts.txt", ".txt")))
    ,
    test("a missing extension is a hard error"):
      loadedIn("fonts", _ => "families: [Hack]\n"): (dir, result) =>
        assertTrue(result == Left(ConfigError.UnsupportedFormat(dir / "fonts", "")))
    ,
    test("the root path has no file name, so it is a missing-extension error rather than a defect"):
      ConfigLoader
        .load(os.root)
        .either
        .map(result => assertTrue(result == Left(ConfigError.UnsupportedFormat(os.root, ""))))
    ,
    test("a malformed YAML file is a one-line Parse error"):
      parseFailure("fonts.yaml", "release: [\n")
    ,
    test("a malformed JSON file is a one-line Parse error"):
      parseFailure("fonts.json", """{"families": [""")
    ,
    test("a malformed HOCON file is a one-line Parse error"):
      parseFailure("fonts.conf", "families = [\n")
    ,
    test("a bare HOCON include of a sibling file is rejected"):
      includeRejected("fonts.conf", _ => "include \"extra.conf\"")
    ,
    test("a HOCON include file(...) of a sibling file is rejected"):
      includeRejected("fonts.conf", dir => s"include file(\"${dir / "extra.conf"}\")")
    ,
    test("a HOCON include url(...) of a sibling file is rejected, so it never bypasses the HTTP client"):
      includeRejected("fonts.conf", dir => s"include url(\"file:${dir / "extra.conf"}\")")
    ,
    test("a HOCON include classpath(...) is rejected"):
      includeRejected("fonts.conf", _ => "include classpath(\"reference.conf\")")
    ,
    test("a .json file goes through the same HOCON parser, so an include there is rejected too"):
      includeRejected("fonts.json", _ => "include \"extra.conf\"")
    ,
    test("a HOCON environment substitution is rejected as a Parse error, not resolved"):
      parseFailure("fonts.conf", "release = ${HOME}\nfamilies = [Hack]\n")
    ,
    test(
      "optional HOCON environment substitutions leave fields unset rather than reading the process environment",
    ):
      for
        releaseUnset  <- loaded("fonts.conf", "release = ${?PATH}\nfamilies = [Hack]\n")
        familiesUnset <-
          loadedIn("fonts.conf", _ => "families = [${?PATH}]\n")((dir, result) => (dir, result))
      yield
        val (dir, invalidResult) = familiesUnset
        assertTrue(
          releaseUnset.map(_.selector) == Right(ReleaseSelector.Latest),
          families(releaseUnset) == Right(Vector("Hack")),
          invalidResult == Left(ConfigError.Invalid(dir / "fonts.conf", ConfigValidationError.NoFamilies)),
        )
    ,
    test("a YAML environment substitution is rejected as a Parse error, not resolved"):
      environmentRejected("release: ${HOME}\nfamilies: [Hack]\n")
    ,
    test("a YAML environment substitution in a list item is rejected as a Parse error, not resolved"):
      environmentRejected("families:\n  - ${USER}\n")
    ,
    test("a YAML anchor and alias in the same file still resolve"):
      loaded("fonts.yaml", "base: &base Hack\nfamilies: [*base]\n").map(config =>
        assertTrue(families(config) == Right(Vector("Hack"))),
      )
    ,
    test("a YAML file exceeding the 50 collection-alias cap is a one-line Parse error"):
      val aliases = List.fill(51)("*base").mkString(", ")
      val text    = s"base: &base [Hack]\nextra: [$aliases]\nfamilies: [Hack]\n"
      loadedIn("fonts.yaml", _ => text): (dir, result) =>
        assertTrue(
          result.is(_.left.subtype[ConfigError.Parse]).path == dir / "fonts.yaml",
          result.is(_.left.subtype[ConfigError.Parse]).message.contains("aliases"),
          result.is(_.left.subtype[ConfigError.Parse]).message.contains("50"),
          !result.is(_.left.subtype[ConfigError.Parse]).message.contains("\n"),
          result.left.map(_.render).left.exists(_.startsWith(s"parse ${dir / "fonts.yaml"}: ")),
        )
    ,
    test("a deeply nested YAML file is a Parse error, not a fatal stack overflow"):
      tooDeep("fonts.yaml")
    ,
    test("a deeply nested HOCON file is a Parse error, not a fatal stack overflow"):
      tooDeep("fonts.conf")
    ,
    test("a deeply nested JSON file is a Parse error, not a fatal stack overflow"):
      tooDeep("fonts.json")
    ,
    test("a stack overflow while building a provider becomes the nested-too-deeply failure"):
      ZIO
        .attempt(ConfigLoader.boundedByResources(throw StackOverflowError("synthetic")))
        .flip
        .map(error => assertTrue(error.getMessage == "configuration is nested too deeply"))
    ,
    test("running out of memory while building a provider is a failure, not a fatal error"):
      ZIO
        .attempt(ConfigLoader.boundedByResources(throw OutOfMemoryError("synthetic")))
        .flip
        .map(error => assertTrue(error.getMessage == "configuration expands too large"))
    ,
    test("a value of the wrong type is a one-line Parse error naming the key"):
      wrongType("fonts.yaml", "refresh_font_cache: maybe\nfamilies: [Hack]\n")
    ,
    test("a HOCON value of the wrong type is a one-line Parse error naming the key"):
      wrongType("fonts.conf", "refresh_font_cache = maybe\nfamilies = [Hack]\n")
    ,
    test("a JSON value of the wrong type is a one-line Parse error naming the key"):
      wrongType("fonts.json", """{"refresh_font_cache":"maybe","families":["Hack"]}""")
    ,
    test("a HOCON substitution of a key in the same file still resolves"):
      loaded("fonts.conf", "base = Hack\nfamilies = [${base}]\n").map(config =>
        assertTrue(families(config) == Right(Vector("Hack"))),
      )
    ,
    test("a multi-line schema error in YAML is folded to a single line"):
      loadedIn("fonts.yaml", _ => "refresh_font_cache: |\n  line1\n  line2\nfamilies:\n  - Hack\n"):
        (dir, result) =>
          assertTrue(
            result.is(_.left.subtype[ConfigError.Parse]).path == dir / "fonts.yaml",
            !result.is(_.left.subtype[ConfigError.Parse]).message.contains("\n"),
          )
    ,
    test(
      "ConfigLoader.load ignores a nested mapping on optional release while reporting bad refresh_font_cache in YAML",
    ):
      val text = "release:\n  tag: v3.4.0\nrefresh_font_cache: maybe\nfamilies: [Hack]\n"
      loadedIn("fonts.yaml", _ => text): (dir, result) =>
        // `release` is `Option[String]`, so a nested mapping yields `MissingData` which `Config.Optional` turns into `None`.
        assertTrue(
          result == Left(
            ConfigError.Parse(
              dir / "fonts.yaml",
              "Expected a boolean value, but found maybe at 'refresh_font_cache'",
            ),
          ),
        )
    ,
    test(
      "ConfigLoader.load ignores a sequence on optional release while reporting bad refresh_font_cache in HOCON",
    ):
      val text = "release = [v3.4.0]\nrefresh_font_cache = maybe\nfamilies = [Hack]\n"
      loadedIn("fonts.conf", _ => text): (dir, result) =>
        assertTrue(
          result == Left(
            ConfigError.Parse(
              dir / "fonts.conf",
              "Expected a boolean value, but found maybe at 'refresh_font_cache'",
            ),
          ),
        )
    ,
    test("renderError joins simultaneous multi-field errors from the YAML provider with '; '"):
      multiFieldProviderError(HardenedYaml.provider("first: maybe\nsecond: nope\n"))
    ,
    test("renderError joins simultaneous multi-field errors from the HOCON provider with '; '"):
      multiFieldProviderError(HardenedHocon.provider("first = maybe\nsecond = nope\n"))
    ,
    test("renderError formats MissingData, InvalidData, SourceUnavailable and Unsupported with dotted paths"):
      val cause = Cause.fail(RuntimeException("disk offline"))
      assertTrue(
        ConfigLoader.renderError(Config.Error.MissingData(Chunk("a", "b"), "missing value")) ==
          "missing value at 'a.b'",
        ConfigLoader.renderError(Config.Error.InvalidData(Chunk("release"), "bad tag")) ==
          "bad tag at 'release'",
        ConfigLoader.renderError(
          Config.Error.SourceUnavailable(Chunk("source", "path"), "unreadable", cause),
        ) ==
          "unreadable at 'source.path'",
        ConfigLoader.renderError(Config.Error.Unsupported(Chunk("x", "y"), "not supported")) ==
          "not supported at 'x.y'",
      )
    ,
    test("renderError omits the path suffix when the path is empty"):
      val cause = Cause.fail(RuntimeException("boom"))
      assertTrue(
        ConfigLoader.renderError(Config.Error.MissingData(Chunk.empty, "missing root")) == "missing root",
        ConfigLoader.renderError(Config.Error.InvalidData(Chunk.empty, "invalid root")) == "invalid root",
        ConfigLoader.renderError(Config.Error.SourceUnavailable(Chunk.empty, "source down", cause)) ==
          "source down",
        ConfigLoader.renderError(Config.Error.Unsupported(Chunk.empty, "unsupported root")) ==
          "unsupported root",
      )
    ,
    test("renderError folds multi-line leaf messages to the first non-empty trimmed line"):
      assertTrue(
        ConfigLoader.renderError(
          Config.Error.InvalidData(Chunk("k"), "\n   \n  first line  \nsecond line"),
        ) ==
          "first line at 'k'",
      )
    ,
    test("renderError flattens And and Or trees in left-to-right order joined by '; '"):
      val tree = Config.Error.And(
        Config.Error.Or(
          Config.Error.MissingData(Chunk("first"), "m1"),
          Config.Error.InvalidData(Chunk("second"), "m2"),
        ),
        Config.Error.And(
          Config.Error.SourceUnavailable(Chunk("third"), "m3", Cause.empty),
          Config.Error.Unsupported(Chunk("fourth"), "m4"),
        ),
      )
      assertTrue(
        ConfigLoader.renderError(tree) ==
          "m1 at 'first'; m2 at 'second'; m3 at 'third'; m4 at 'fourth'",
      )
    ,
    test("renderError deduplicates repeated error messages while keeping first-seen order"):
      val repeated = Config.Error.MissingData(Chunk("release"), "missing value")
      val second   = Config.Error.InvalidData(Chunk("refresh_font_cache"), "expected boolean")
      val third    = Config.Error.Unsupported(Chunk("extra"), "unsupported")
      val sameText = Config.Error.InvalidData(Chunk("release"), "missing value")
      val tree     = Config.Error.And(
        Config.Error.And(repeated, second),
        Config.Error.Or(sameText, third),
      )
      assertTrue(
        ConfigLoader.renderError(tree) ==
          "missing value at 'release'; expected boolean at 'refresh_font_cache'; unsupported at 'extra'",
      )
    ,
    test("renderError handles a deeply nested Config.Error.And tree without overflowing the stack"):
      val depth              = 20000
      val seed: Config.Error = Config.Error.MissingData(Chunk("leaf", "0"), "error 0")
      val deepTree           = (1 to depth).foldLeft(seed): (acc, index) =>
        Config.Error.And(acc, Config.Error.InvalidData(Chunk("leaf", index.toString), s"error $index"))
      val rendered           = ConfigLoader.renderError(deepTree)
      val parts              = rendered.split("; ")
      assertTrue(
        !rendered.contains("\n"),
        parts.length == depth + 1,
        parts.head == "error 0 at 'leaf.0'",
        parts.last == s"error $depth at 'leaf.$depth'",
      )
    ,
    test("a config file larger than the byte cap is Unreadable rather than exhausting the heap"):
      loadedIn("fonts.yaml", _ => "a" * (4 * 1024 * 1024 + 1)): (dir, result) =>
        assertTrue(
          result == Left(ConfigError.Unreadable(dir / "fonts.yaml", "exceeds 4194304 byte limit")),
        )
    ,
    test("the shipped config.example.yaml loads with the values it documents"):
      val example = sys.props
        .get("nerdfonts.repoRoot")
        .map(os.Path(_) / "config.example.yaml")
        .getOrElse(throw new AssertionError("nerdfonts.repoRoot is not set"))
      ConfigLoader
        .load(example)
        .either
        .map(config =>
          assertTrue(
            config.map(_.selector) == Right(ReleaseSelector.Latest),
            config.map(_.destination.value) == Right("~/.local/share/fonts/NerdFonts"),
            config.map(_.refreshFontCache) == Right(RefreshFontCache.Enabled),
            families(config) == Right(Vector("JetBrainsMono", "Hack", "FiraCode", "Meslo")),
          ),
        ),
  )

  // A sibling `extra.conf` that would load cleanly on its own, so the only failure left is the include itself.
  private def includeRejected(name: String, include: os.Path => String): UIO[TestResult] = loadedIn(
    name,
    dir => s"${include(dir)}\n",
    setup = dir => ConfigFiles.write(dir, "extra.conf", "families = [Hack]\n"): Unit,
  ): (dir, result) =>
    assertTrue(
      result.is(_.left.subtype[ConfigError.Parse]).path == dir / name,
      result.is(_.left.subtype[ConfigError.Parse]).message.contains("include is not supported"),
      !result.is(_.left.subtype[ConfigError.Parse]).message.contains("\n"),
      result.left.map(_.render).left.exists(_.startsWith(s"parse ${dir / name}: ")),
    )

  // The message is the rejection itself, so no environment value can leak into the diagnostic.
  private def environmentRejected(text: String): UIO[TestResult] = loadedIn("fonts.yaml", _ => text):
    (dir, result) =>
      assertTrue(
        result == Left(ConfigError.Parse(dir / "fonts.yaml", "environment substitution is not supported")),
      )

  // Deep enough to overflow the parser's recursion on a default JVM stack, small enough to stay fast.
  private val NestingDepth = 200000

  private def tooDeep(name: String): UIO[TestResult] = loadedIn(name, _ => "[" * NestingDepth):
    (dir, result) =>
      assertTrue(result == Left(ConfigError.Parse(dir / name, "configuration is nested too deeply")))

  // zio-config's own wording, folded to one line with the offending key appended by `renderError`.
  private def wrongType(name: String, text: String): UIO[TestResult] =
    loadedIn(name, _ => text): (dir, result) =>
      val message = "Expected a boolean value, but found maybe at 'refresh_font_cache'"
      assertTrue(result == Left(ConfigError.Parse(dir / name, message)))

  private def parseFailure(name: String, text: String): UIO[TestResult] = loadedIn(name, _ => text):
    (dir, result) =>
      assertTrue(
        result.is(_.left.subtype[ConfigError.Parse]).path == dir / name,
        !result.is(_.left.subtype[ConfigError.Parse]).message.contains("\n"),
        result.left.map(_.render).left.exists(_.startsWith(s"parse ${dir / name}: ")),
      )

  private def multiFieldProviderError(provider: ConfigProvider): UIO[TestResult] =
    val schema = Config.boolean("first").optional ++ Config.boolean("second").optional
    provider
      .load(schema)
      .either
      .map: result =>
        assertTrue(
          result.left.map(ConfigLoader.renderError) == Left(
            "Expected a boolean value, but found maybe at 'first'; Expected a boolean value, but found nope at 'second'",
          ),
        )
