#!/bin/sh
# Install nerd-fonts-installer from GitHub Releases.
#
# Usage:
#   curl --proto '=https' --tlsv1.2 -sSfL \
#     https://github.com/worxbend/nerd-fonts-installer-scala/releases/download/latest/install.sh | sh
#
# Environment variables:
#   NERD_FONTS_INSTALLER_VERSION      Release tag to install, e.g. v1.0.0 (default: latest, the moving
#                                      pre-release CI refreshes on every push; stable asset names, never a
#                                      redirect). Pin a real tag (e.g. v1.0.0) for reproducible installs.
#   NERD_FONTS_INSTALLER_INSTALL_DIR  Directory to install the binary into (default: $HOME/.local/bin)

info() { printf '%s\n' "$*"; }
die() { printf 'error: %s\n' "$*" >&2; exit 1; }
require() { command -v "$1" >/dev/null 2>&1 || die "required command not found: $1"; }

# The whole body is one function so a truncated download is a syntax error and nothing runs.
main() {
  set -eu

  REPO="worxbend/nerd-fonts-installer-scala"
  VERSION="${NERD_FONTS_INSTALLER_VERSION:-latest}"
  INSTALL_DIR="${NERD_FONTS_INSTALLER_INSTALL_DIR:-${HOME}/.local/bin}"

  case "${VERSION}" in
    "" | *[!A-Za-z0-9._-]* | *..*) die "invalid version: ${VERSION}" ;;
  esac

  require curl
  require tar
  require uname
  require mktemp
  require awk
  require install
  if command -v sha256sum >/dev/null 2>&1; then
    hasher=sha256sum
  elif command -v shasum >/dev/null 2>&1; then
    hasher=shasum
  else
    die 'required command not found: sha256sum or shasum'
  fi

  os="$(uname -s)"
  case "${os}" in
    Linux) os=linux ;;
    *) die "unsupported OS: ${os} (only Linux binaries are published; build from source for others)" ;;
  esac

  arch="$(uname -m)"
  case "${arch}" in
    x86_64 | amd64) arch=amd64 ;;
    aarch64 | arm64) arch=arm64 ;;
    *) die "unsupported architecture: ${arch}" ;;
  esac

  target="${os}-${arch}"

  # `VERSION` is already a valid tag name at this point — either a real `vX.Y.Z` or the literal `latest`, the
  # CI-refreshed moving tag whose assets `release.yml` republishes under stable names on every relevant push
  # (release.yml's job comment: "Asset names are stable; prefer a tagged release for pinning."). Both resolve
  # directly via `releases/download/<tag>/<asset>`; no lookup is needed, and none is attempted. Do NOT resolve
  # through the `releases/latest` GitHub alias: that alias is defined to skip pre-releases, and this project's
  # moving `latest` tag is deliberately published as one (matching how it is documented in `release.yml`), so
  # the alias would 404 until the very first stable `vX.Y.Z` tag exists — and even then it would silently
  # install that tag instead of the newest build, contradicting the "always current" contract of `latest`.
  archive="nerd-fonts-installer_${VERSION}_${target}.tar.gz"
  base="https://github.com/${REPO}/releases/download/${VERSION}"

  tmp="$(mktemp -d)"
  trap 'rm -rf "${tmp}"' EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM

  info "downloading ${archive}"
  curl --proto '=https' --tlsv1.2 -fsSL -o "${tmp}/${archive}" "${base}/${archive}"
  curl --proto '=https' --tlsv1.2 -fsSL -o "${tmp}/checksums.txt" "${base}/checksums.txt"

  info "verifying checksum"
  expected="$(awk -v a="${archive}" '$2 == a || $2 == "*" a {print $1; exit}' "${tmp}/checksums.txt")"
  [ -n "${expected}" ] || die "no checksum entry for ${archive}"
  case "${hasher}" in
    sha256sum) actual="$(sha256sum "${tmp}/${archive}" | awk '{print $1}')" ;;
    *) actual="$(shasum -a 256 "${tmp}/${archive}" | awk '{print $1}')" ;;
  esac
  [ -n "${actual}" ] || die "could not hash ${archive}"
  [ "${expected}" = "${actual}" ] || die "checksum mismatch for ${archive}"

  tar -xzf "${tmp}/${archive}" -C "${tmp}"
  mkdir -p "${INSTALL_DIR}"
  install -m 0755 "${tmp}/${archive%.tar.gz}/nerd-fonts-installer" "${INSTALL_DIR}/nerd-fonts-installer"

  info "installed ${INSTALL_DIR}/nerd-fonts-installer"
  case ":${PATH}:" in
    *":${INSTALL_DIR}:"*) ;;
    *) info "add ${INSTALL_DIR} to your PATH, for example: export PATH=\"${INSTALL_DIR}:\$PATH\"" ;;
  esac
  "${INSTALL_DIR}/nerd-fonts-installer" --version
}

main "$@"
