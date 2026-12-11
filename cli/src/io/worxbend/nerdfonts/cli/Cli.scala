package io.worxbend.nerdfonts.cli

import io.worxbend.nerdfonts.TerminalSafe
import io.worxbend.nerdfonts.environment.Environment

import java.io.PrintWriter
import java.nio.file.Path

import zio.Scope
import zio.UIO
import zio.ZIO

/**
 * The process boundary: hand-rolled parsing, `--help`/`--version`, and the exit code.
 *
 * `--help` prints usage to **stdout** and exits 0 because it is a *requested, successful* output; a usage
 * error is different and goes to **stderr** with exit 2. `--version` also prints to stdout and exits 0; an
 * unknown flag or a single-dash long flag prints a message plus the usage to stderr and exits 2 (SPEC §7).
 * Only the install and font-names paths build the production dependencies, so `--help`/`--version`/a usage
 * error never start a Netty event loop.
 *
 * The whole boundary is a `ZIO` value that `app.Main` (`ZIOAppDefault`) executes. Nothing here returns an
 * `ExitCode` value to the runtime: the exit code is computed and `Main` calls `exit`, because returning an
 * `ExitCode` from `run` leaves the process exiting 0.
 */
object Cli:
  /** The production entry: real environment, the system temp directory for downloads, the hardened HTTP client. */
  def run(args: Array[String], out: PrintWriter, err: PrintWriter): ZIO[Scope, Nothing, Int] =
    dispatch(args, out, err)(options => runProduction(options, out, err))

  /** The test/direct entry: dependencies are supplied, so no HTTP client is built and no network is touched. */
  def run(args: Array[String], out: PrintWriter, err: PrintWriter, deps: AppDependencies): UIO[Int] =
    dispatch(args, out, err)(options =>
      ZIO.uninterruptibleMask(restore => runApplication(options, deps, out, err, restore)),
    )

  // Only a parse that yields options reaches the application; help, version and usage errors end here.
  private def dispatch[R](args: Array[String], out: PrintWriter, err: PrintWriter)(
      onOptions: CliOptions => ZIO[R, Nothing, Int],
  ): ZIO[R, Nothing, Int] = ArgumentParser.parse(args.toList) match
    case ParseResult.Options(options)  => onOptions(options)
    case ParseResult.Terminal(outcome) => ZIO.succeed(reportTerminal(outcome, out, err))

  // The mask opens before the production dependencies are built, so a SIGINT while the temp directory is read or
  // the HTTP client starts is absorbed and reported as `interrupted` with exit code 1 (SPEC §6.8) instead of
  // escaping as a bare interrupt. A defect in the construction still surfaces unchanged.
  private def runProduction(
      options: CliOptions,
      out: PrintWriter,
      err: PrintWriter,
  ): ZIO[Scope, Nothing, Int] = ZIO.uninterruptibleMask: restore =>
    restore(tempDir(Environment.System).flatMap(AppDependencies.production(Environment.System, _).orDie))
      .foldCauseZIO(
        cause =>
          Application.recover(cause, ZIO.succeed(InterruptPhase.BeforeInstall)).map(reportResult(_, err)),
        deps => runApplication(options, deps, out, err, restore),
      )

  // The interrupt-to-value conversion and this reporting must share one uninterruptible region: an external
  // SIGINT (real `Fiber.interrupt`) is sticky, so if reporting ran interruptibly the re-fired interrupt would
  // skip the `err.println` and the process would exit with no message. The caller opens the mask;
  // `Application.run` re-enables interruption only for the work via `restore`, absorbs the interrupt into a
  // plain `Left`, and the `map` below then prints and computes the code while still uninterruptible.
  private def runApplication(
      options: CliOptions,
      deps: AppDependencies,
      out: PrintWriter,
      err: PrintWriter,
      restore: ZIO.InterruptibilityRestorer,
  ): UIO[Int] = Application.run(options, deps, out, err, restore).map(reportResult(_, err))

  // Every `AppFailure` renders one line; `TerminalSafe` keeps a hostile family name or path inert (invariant 18).
  private def reportResult(result: Either[AppFailure, AppOutcome], err: PrintWriter): Int =
    result.left.foreach(failure => err.println(TerminalSafe.sanitize(failure.render)))
    ExitCode.of(result)

  // `--help`/`--version` go to stdout with exit 0; a usage error prints the message and the usage to stderr
  // with exit 2.
  private def reportTerminal(outcome: TerminalOutcome, out: PrintWriter, err: PrintWriter): Int =
    outcome match
      case TerminalOutcome.ShowHelp       =>
        out.print(usageText)
        ExitCode.success
      case TerminalOutcome.ShowVersion    =>
        out.println(VersionProvider.line)
        ExitCode.success
      case TerminalOutcome.Usage(message) =>
        err.println(message)
        err.print(usageText)
        ExitCode.usage

  // Downloads honour `$TMPDIR`, falling back to `/tmp` on Unix when it is unset; the JDK's `java.io.tmpdir`
  // is the same `/tmp` on Linux, so it is consulted next and the hard-coded `/tmp` is only a
  // last resort for a JVM that somehow has neither. Both are read through the `Environment` port (invariant
  // 7): nothing below the composition root reads `sys.env`/`sys.props`, and this is the composition root
  // itself. A relative value is resolved against the port's working directory, falling back to the JVM's own
  // resolution if that cannot be read. The path is normalised before `os.Path` sees it: os-lib counts `..`
  // segments before normalising and throws on one that climbs past the root (`TMPDIR=/tmp/../..`), whereas
  // lexical normalisation clamps it to `/` -- so the lookup has no failure mode of its own.
  private[cli] def tempDir(env: Environment): UIO[os.Path] =
    for
      variable <- env.variable(tempDirVariable)
      property <- env.property(tempDirProperty)
      // SPEC §6.3 says non-empty, not non-blank: unlike `EnvironmentValues.nonBlankVariable`, no trim here.
      raw       = variable.filter(_.nonEmpty).orElse(property).getOrElse("/tmp")
      absolute <- absolutise(Path.of(raw), env)
    yield os.Path(absolute.normalize())

  private def absolutise(path: Path, env: Environment): UIO[Path] =
    if path.isAbsolute then ZIO.succeed(path)
    else env.workingDirectory.fold(_ => path.toAbsolutePath, _.toNIO.resolve(path))

  private val tempDirVariable = "TMPDIR"
  private val tempDirProperty = "java.io.tmpdir"

  /**
   * The usage text, printed for `--help` and appended after a usage-error message. The options are listed
   * alphabetically (`config, dry-run, font-names, version`) with `--help` last. Only the double-dash spelling
   * of each is shown; `-h` and `-help` remain accepted as help aliases, so both appear on the help line.
   */
  private[cli] val usageText: String = Vector(
    "Nerd Fonts, installed the boring way.",
    "Usage: nerd-fonts-installer [flags]",
    "",
    "Install Nerd Fonts from a config file.",
    "",
    "Flags:",
    "      --config <path>   config file; when omitted, discover an app-named config in the working directory or the user config directory",
    "      --dry-run         print planned downloads without installing fonts",
    "      --font-names      print YAML-ready Nerd Font family names and exit",
    "      --version         print version information and exit",
    "  -h, -help, --help     print this help and exit",
    "",
  ).mkString("\n")
