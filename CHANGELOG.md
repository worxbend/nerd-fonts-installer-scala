# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses
[Semantic Versioning](https://semver.org/spec/v2.0.0.html). The version is `Versions.project` in
`build.mill`; releases are Git tags `vX.Y.Z` built by `.github/workflows/release.yml`.

## [Unreleased]

### Added

- `HttpClient.readBytes` and `HttpClient.readString`, the unscoped forms of `getBytes` and `getString`, are
  now public: the caller owns the response `Scope`, so a deadline can sit inside it.
- `ConfigDiscovery.discover` now defaults its `load` parameter to `ConfigLoader.load`.
- `ConfigLocations.resolveExplicit`, which resolves a raw `--config` / `$NERD_FONTS_INSTALLER_CONFIG` path.
- `ReleaseSelection.fromListing`, which picks a release from an already-fetched listing.
- `HttpError.timedOut`, the shared constructor for a deadline-expiry transport error.
- `ConfigError.configPath`, the config file an error is about (`None` only for `NoWorkingDirectory`).
- `Environment.withHomeDirectory`, an extension that overrides `homeDirectory` with an
  `Either[PathError, Option[os.Path]]` while forwarding all other reads (`Environment.fixed` keeps
  `Option[os.Path]` for compatibility).
- `InstallConfig.fromValidated`, which builds an `InstallConfig` from already-validated domain values while
  still enforcing the non-empty and duplicate-free family invariants.
- `InstallRequest.fromConfig`, which builds an `InstallRequest` from a validated `InstallConfig` and an
  expanded `os.Path` destination.
- `ReleaseUrls.base` (exposing the normalised releases base `Url`) and value-based equality (`equals`,
  `hashCode`, `toString`) on `ReleaseUrls`.
- `AppDependencies.fromPorts`, which wires `AppDependencies` from caller-supplied `HttpClient` and
  `ProcessRunner` ports and explicit terminal state without starting Netty, probing `System.console()`, or
  reading `NERD_FONTS_INSTALLER_BASE_URL`.

### Changed

- `AppFailure.render` now returns terminal-safe text: control characters become `?`, as in every other
  public error ADT's `render`. The CLI's stderr output is unchanged.
- `ProcessError.render` and `EnvironmentError.render` (and so `FontCacheError.render`, through its parts) now
  return terminal-safe text: control characters become `?`. The CLI's output is unchanged.
- HOCON and JSON config files can no longer use `include` or substitute system environment variables, and
  YAML config files can no longer substitute them either: a `${NAME}` plain scalar is now a parse error, as
  SPEC §4 already said.
- An installed family directory is created with mode 0755 before umask (it was owner-only 0700 in 1.0.1),
  so installed fonts are readable by other users.
- Config discovery skips a candidate whose parent is a regular file instead of failing the run.
- **Source-incompatible for library callers:** `Environment.homeDirectory` is now
  `IO[PathError, Option[os.Path]]` (it was `UIO[Option[os.Path]]` in 1.0.1). The change is binary-compatible.
  A non-empty `$HOME` that is not a valid absolute path, such as a whitespace-only one, now fails with
  `PathError.Invalid` instead of reading as no home directory. A caller that wants the old type and
  behaviour can use `env.homeDirectory.orElseSucceed(None)`.

### Deprecated

- The root-package `discard` extension. Bind the value to `_` instead (`val _ = ...`).

### Security

- `Cookie` and `Proxy-Authorization` are now stripped together with `Authorization` on a cross-origin
  redirect.
- Control characters in error and status lines are replaced with `?` before they reach the terminal.
- Config file reads are capped at 4 MiB, and zip archive extraction caps total entries at 65,535 and enforces
  the remaining archive byte budget during inflation.
- Deeply nested or expanding config files and release JSON are bounded and fail as parse or decode errors
  instead of exhausting the stack or heap.
- `ZioHttpClient` refuses an HTTPS redirect to plain `http` (or any non-`https` scheme, regardless of scheme
  casing) as `HttpError.Transport` without contacting the target, and rejects relative or non-HTTP(S)
  initial request URLs as `HttpError.Transport`.
- Cross-origin redirects strip `Host` (case-insensitively) alongside `Authorization`, `Proxy-Authorization`,
  and `Cookie` so Netty populates the redirect target's `host:port`, and compare origins by normalised scheme,
  case-folded host, and effective port.
- `JdkProcessRunner.lookPath` rejects bare `.` and `..` command names before searching `PATH` (in addition to
  ignoring empty and relative `PATH` entries), preventing relative-segment normalisation from resolving an
  unintended executable or parent directory.
- Excluded `io.netty:netty-pkitesting` (and its BouncyCastle test-certificate transitive dependencies) from
  the `zio-http` dependency; TLS verification uses the JDK trust store via `ClientSSLConfig.FromJavaxNetSsl()`.

### Fixed

- `--config /` and a `$TMPDIR` containing `..` no longer crash with a defect.
- A family name with an unpaired UTF-16 surrogate is now refused as `unsafe font family name` instead of
  crashing with a defect.
- An interrupt (SIGINT) is reported as interrupted, with exit 1, in every phase, including dependency
  construction and while a sibling fails with a defect.
- `ZioHttpClient` normalises uppercase and mixed-case `http`/`https` schemes on initial URLs and redirect
  targets (avoiding zio-http's `Scheme.Custom` fallback, which lacks a default port in `NettyConnectionPool`),
  resolves protocol-relative `Location` headers (`//host/path`) against the request scheme while rejecting
  empty or hostless authorities (`///path`, `//`), and resolves relative `Location` references per RFC 3986
  §5.2 (dot segments, trailing slashes, and empty-path `?query`/`#frag` references).
- `ZioHttpClient` uses a bounded dynamic connection pool (0–8 connections, 30 s idle TTL) and
  `NettyConfig.defaultWithFastShutdown` instead of zio-http's default fixed 10-connection pool and 2-second
  shutdown quiet period when a `Scope` closes.
- `Main.runApp` forks `Cli.run` inside `ZIO.uninterruptibleMask` and interrupts and awaits the child fiber on
  outer interruption (such as SIGTERM) before flushing `stdout`/`stderr` and unwinding the outer `Scope`.

## [1.0.1] - 2026-10-13

### Changed

- Updated Scala to 3.10.0, Mill to 1.3.0, GraalVM Community to 25 Innovation 4
  (Graal 25.4.4.1.1 / JDK 25.0.4.1.1), zio-http to 3.11.6 and Scalafix to 0.14.9.
- Refreshed the Mill launcher's pinned SHA-256 digests and GitHub Actions patch versions.
- Documented the dependency audit and upstream releases whose Maven artifacts are not yet published.

## [1.0.0] - 2026-09-12

First stable release. The tool no longer describes itself as a reimplementation of anything: the CLI
surface, the config contract and the exit codes documented in `docs/SPEC.md` are now the versioned
contract, and the breaking changes listed below are absorbed at this 1.0 boundary rather than deferred.

### Added

- `docs/SECURITY.md` (threat model, controls, reporting), `CONTRIBUTING.md`, GitHub issue forms and a pull
  request template.
- HOCON configuration support, including the `.hocon` extension, which joins `yaml`, `yml`, `json` and
  `conf` in the discovery order.

### Changed

- **Breaking:** `.conf` files are now parsed as HOCON rather than YAML. `.conf` is HOCON's conventional
  extension, and the previous mapping was a wart. A flat `key: value` file parses identically under both,
  but a YAML block sequence (`- JetBrainsMono`) is not valid HOCON and must be rewritten as
  `families = ["JetBrainsMono"]` or given a `.yaml` extension.
- **Breaking:** A config file whose extension is missing or unrecognised is now a hard error (exit 1, the
  same as every other config-load failure) instead of being decoded as YAML. Silently guessing the format
  hid typos such as `config.yam`.
- `.json` files are decoded by Typesafe Config rather than a strict JSON parser. HOCON is a superset of
  JSON, so every valid JSON document still parses; the practical difference is that JSON-with-comments and
  unquoted keys are now accepted instead of rejected.
- **Breaking:** Unrecognised keys in a config file are now ignored instead of rejected. Previously an extra
  key failed the load with `unknown field "bogus"`; zio-config accepts it and decodes the keys it knows.
  A consequence worth knowing: a misspelled key is silently ignored, so `familes:` no longer fails the run —
  it falls back to the default for `families` and the mistake surfaces as "at least one font family is
  required" rather than as a spelling error.
- **Breaking:** A scalar where a list is expected is now accepted. `families: FiraCode` decodes as
  `["FiraCode"]` instead of failing with `field "families" must be a list`.
- Rebuilt on ZIO 2: effects, concurrency and resource safety now go through `ZIO`, HTTP through zio-http
  and configuration decoding through zio-config. Toolchain moved to Scala 3.9, GraalVM for JDK 25.0.2 and
  Mill 1.1.9.

### Removed

- **Breaking:** macOS binaries are no longer built or published. The project now ships `linux-amd64` and
  `linux-arm64` only; macOS users should build from source. Both Darwin release targets were unbuildable —
  GraalVM Community 25.0.2 was never published for `darwin/amd64` and the `macos-arm64` build kept failing on
  GitHub API rate limiting — so support has been narrowed to Linux rather than carrying broken platforms.
- **Breaking:** Removed the terminal selection mode and icon-set flag; installs are now config-file-driven only, and
  a run with no discoverable config exits 2 with the existing no-config hint.
- **Breaking:** Single-dash long flags (`-config`, `-dry-run`) are no longer accepted; use the double-dash
  forms (`--config`, `--dry-run`). A single-dash long flag is now rejected
  with exit 2 rather than being silently ignored, which previously risked `-dry-run` performing a real
  installation.

## [0.1.0] - 2026-09-11

Initial development version. It was never tagged as a release; its binaries were distributed only through
the rolling `latest` pre-release, so there is no `v0.1.0` tag to compare against.

Initial release: a Scala 3 CLI that installs Nerd Fonts from a declarative config, shipped as GraalVM
native binaries that need no JVM.

### Added

- Declarative installs from a YAML, JSON or `.conf` config (`release`, `destination`, `refresh_font_cache`,
  `families`), with defaults, strict keys and validation messages, and the discovery
  order: `--config`, `$NERD_FONTS_INSTALLER_CONFIG`, app-named files in the working directory, then under
  `$XDG_CONFIG_HOME` or `~/.config`.
- `--dry-run` prints the plan (URL and target per family, the font-cache line) without touching the network
  or the disk; `--font-names` prints YAML-ready family names for the configured or latest release.
- The install engine: up to four families at once, each downloaded to a temp file while its SHA-256 is
  computed, verified against the release's `SHA-256.txt` (a missing manifest warns, a mismatch is fatal),
  extracted (only `.ttf`/`.otf`/`.ttc`, flattened, byte-capped) into a staging directory and renamed
  atomically over `<destination>/<Family>` with the previous directory kept as `.old` until the swap
  commits. First failure cancels the in-flight siblings; finished families stay installed.
- Optional `fc-cache -f <destination>` afterwards, skipped with a warning when `fc-cache` is not on `PATH`.
- Byte caps against oversized or hostile archives: 768 MiB per download, 128 MiB per font file, 2 GiB per
  archive, 1 MiB manifest, 8 MiB per API page.
- SIGINT handling that unwinds cleanly: in-flight downloads abort, temp files and staging directories are
  removed, the terminal is restored, exit 1 with `install fonts: interrupted`; a second SIGINT halts with 130.
- Exit codes: 0 success; 2 for user-correctable input
  (malformed flags, no config, unknown release, no releases); 1 for everything else.
- Every flag accepted with a single dash as well (`-config`, `-dry-run`, …); `--version` prints
  `nerd-fonts-installer <version> (<commit>, <date>)`.
- Colour handling through `NO_COLOR`, `TERM=dumb`, `CLICOLOR_FORCE` and `FORCE_COLOR`.
- Native binaries for linux-amd64, linux-arm64, macos-amd64 and macos-arm64, each in a `tar.gz` with a
  SHA-256 entry in `checksums.txt`; `scripts/install.sh` downloads, verifies and installs the right one into
  `~/.local/bin`; a moving `latest` pre-release tracks `main`.
- CI: format, scalafix, compile with `-Werror` and tests on Ubuntu and macOS; a native-image smoke job on
  linux-amd64 including the interrupt test against a local stub server; actionlint.

### Changed

- `--help` prints usage to stdout and exits 0. This is recorded in `docs/SPEC.md`.

[Unreleased]: https://github.com/worxbend/nerd-fonts-installer-scala/compare/v1.0.1...HEAD
[1.0.1]: https://github.com/worxbend/nerd-fonts-installer-scala/releases/tag/v1.0.1
[1.0.0]: https://github.com/worxbend/nerd-fonts-installer-scala/releases/tag/v1.0.0
