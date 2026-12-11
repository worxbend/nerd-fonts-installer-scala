package io.worxbend.nerdfonts.cli

import io.worxbend.nerdfonts.cli.Fakes.options
import io.worxbend.nerdfonts.fonts.DryRun

import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/**
 * The SPEC §7 fold rules of `ArgumentParser.parse` as a pure function from an argument list to a `ParseResult`:
 * last-wins repeats, inline versus separate values, boolean spellings, where option parsing stops, and the exact
 * usage-error messages. Stream routing, exit codes and the usage text appended to an error are `CliSuite`'s.
 */
object ArgumentParserSuite extends ZIOSpecDefault:
  private def parsed(args: String*): ParseResult = ArgumentParser.parse(args.toList)

  private def accepted(opts: CliOptions): ParseResult = ParseResult.Options(opts)

  private def usage(message: String): ParseResult = ParseResult.Terminal(TerminalOutcome.Usage(message))

  private val dryRun   = options(dryRun = DryRun.Enabled)
  private val fontsCfg = options(explicitConfig = Some("fonts.yaml"))

  override def spec: Spec[TestEnvironment, Any] = suite("ArgumentParser")(
    suite("options")(
      test("no arguments are the install defaults"):
        assertTrue(parsed() == accepted(options()))
      ,
      test("a repeated --config keeps the last value"):
        assertTrue(parsed("--config", "a.yaml", "--config", "b.yaml") == accepted(options(Some("b.yaml"))))
      ,
      test("a repeated --dry-run stays a dry run"):
        assertTrue(parsed("--dry-run", "--dry-run") == accepted(dryRun))
      ,
      test("--config=x takes the inline value"):
        assertTrue(parsed("--config=fonts.yaml") == accepted(fontsCfg))
      ,
      test("--config=a=b.yaml splits at the first =, so the value keeps the rest"):
        assertTrue(parsed("--config=a=b.yaml") == accepted(options(Some("a=b.yaml"))))
      ,
      test("an empty inline --config= value is kept as given"):
        assertTrue(parsed("--config=") == accepted(options(Some(""))))
      ,
      test("--config takes a following flag-like token verbatim as its value"):
        assertTrue(parsed("--config", "--dry-run") == accepted(options(Some("--dry-run"))))
      ,
      test("an empty --config value is kept as given"):
        assertTrue(parsed("--config", "") == accepted(options(Some(""))))
      ,
      test("-- stops option parsing, so a later --dry-run has no effect"):
        assertTrue(parsed("--config", "fonts.yaml", "--", "--dry-run") == accepted(fontsCfg))
      ,
      test("a positional stops option parsing, so a later --dry-run has no effect"):
        assertTrue(parsed("--config", "fonts.yaml", "extra", "--dry-run") == accepted(fontsCfg))
      ,
      test("a bare - is a positional, so it stops option parsing"):
        assertTrue(parsed("--config", "fonts.yaml", "-", "--dry-run") == accepted(fontsCfg))
      ,
      test("a positional stops parsing before a later unknown flag"):
        assertTrue(parsed("extra", "--bogus") == accepted(options()))
      ,
      test("--dry-run=t enables dry run"):
        assertTrue(parsed("--dry-run=t") == accepted(dryRun))
      ,
      test("--dry-run=0 leaves dry run off"):
        assertTrue(parsed("--dry-run", "--dry-run=0") == accepted(options()))
      ,
      test("--dry-run=false leaves dry run off"):
        assertTrue(parsed("--dry-run", "--dry-run=false") == accepted(options()))
      ,
      test("every accepted boolean spelling parses"):
        val truthy = List("1", "t", "T", "TRUE", "true", "True")
        val falsy  = List("0", "f", "F", "FALSE", "false", "False")
        assertTrue(
          truthy.forall(raw => parsed(s"--dry-run=$raw") == accepted(dryRun)),
          falsy.forall(raw => parsed("--dry-run", s"--dry-run=$raw") == accepted(options())),
        )
      ,
      test("a boolean flag never consumes the next argument"):
        assertTrue(parsed("--dry-run", "false") == accepted(dryRun))
      ,
      test("--font-names selects the font-names mode"):
        assertTrue(parsed("--font-names") == accepted(options(mode = CliMode.FontNames)))
      ,
      test("--font-names=false keeps the install mode"):
        assertTrue(parsed("--font-names", "--font-names=false") == accepted(options())),
    ),
    suite("terminal outcomes")(
      test("-h, -help and --help all show help"):
        assertTrue(
          List("-h", "-help", "--help").forall(flag =>
            parsed(flag) == ParseResult.Terminal(TerminalOutcome.ShowHelp),
          ),
        )
      ,
      test("help wins over a later unknown flag"):
        assertTrue(parsed("--help", "--bogus") == ParseResult.Terminal(TerminalOutcome.ShowHelp))
      ,
      test("--version shows the version"):
        assertTrue(parsed("--version") == ParseResult.Terminal(TerminalOutcome.ShowVersion))
      ,
      test("--help=1 is not the help token, so it is an unknown flag"):
        assertTrue(parsed("--help=1") == usage("flag provided but not defined: --help"))
      ,
      test("--version=true is not the version token, so it is an unknown flag"):
        assertTrue(parsed("--version=true") == usage("flag provided but not defined: --version"))
      ,
      test("a valued flag missing its value is a usage error"):
        assertTrue(parsed("--config") == usage("flag needs an argument: --config"))
      ,
      test("an unknown flag is a usage error"):
        assertTrue(parsed("--bogus") == usage("flag provided but not defined: --bogus"))
      ,
      test("an unknown flag with an inline value is reported by its name only"):
        assertTrue(parsed("--bogus=1") == usage("flag provided but not defined: --bogus"))
      ,
      test("a single-dash -dry-run is a usage error, never a silent real install"):
        assertTrue(parsed("-dry-run") == usage("flag provided but not defined: -dry-run"))
      ,
      test("a single-dash -config is a usage error"):
        assertTrue(parsed("-config", "fonts.yaml") == usage("flag provided but not defined: -config"))
      ,
      test("an inline boolean outside the accepted set is a usage error"):
        assertTrue(parsed("--dry-run=yes") == usage("invalid boolean value \"yes\" for --dry-run"))
      ,
      test("an invalid --font-names value names that flag"):
        assertTrue(parsed("--font-names=no") == usage("invalid boolean value \"no\" for --font-names")),
    ),
  )
