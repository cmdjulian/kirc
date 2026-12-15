#!/bin/sh
set -eu

REPO="cmdjulian/kirc"
INSTALL_DIR="${KIRC_INSTALL_DIR:-}"
VERSION="${KIRC_VERSION:-}"
INCLUDE_PRE="${KIRC_PRE:-0}"
SKIP_VERIFY="${KIRC_INSECURE_SKIP_VERIFY:-0}"

usage() {
  cat <<'EOF'
Install the kirc CLI binary: as root (sudo) or when /usr/local/bin is writable into /usr/local/bin/kirc, otherwise
into ~/.local/bin/kirc (no sudo needed).

The download is checked against its .sha256 (the install fails when that cannot be done) and, when the GitHub CLI (gh) is installed and logged in, against its
signed build provenance (releases from v2.1.5 on).

Usage:
  curl -fsSL https://raw.githubusercontent.com/cmdjulian/kirc/main/scripts/install.sh | sh
  curl -fsSL https://raw.githubusercontent.com/cmdjulian/kirc/main/scripts/install.sh | sudo sh   # system-wide

Options (pass via `sh -s -- ...`):
  -v, --version <tag>   Install a specific release tag (e.g. v2.0.0 or v2.0.0-RC3)
  -p, --pre             Include pre-release versions
  -d, --dir <path>      Target directory (default: /usr/local/bin, or ~/.local/bin if that is not writable)
      --insecure-skip-verify
                        Install even when the .sha256 cannot be downloaded or no sha256sum/shasum exists
  -h, --help            Show this help

Environment variables:
  KIRC_VERSION          Same as --version
  KIRC_PRE=1            Same as --pre
  KIRC_INSTALL_DIR      Same as --dir
  KIRC_INSECURE_SKIP_VERIFY=1  Same as --insecure-skip-verify
EOF
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    -v|--version)
      VERSION="${2:?missing value for $1}"
      shift 2
      ;;
    -p|--pre)
      INCLUDE_PRE=1
      shift
      ;;
    -d|--dir)
      INSTALL_DIR="${2:?missing value for $1}"
      shift 2
      ;;
    --insecure-skip-verify)
      SKIP_VERIFY=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "kirc install: unknown option: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

need_cmd() {
  if ! command -v "$1" >/dev/null 2>&1; then
    echo "kirc install: required command not found: $1" >&2
    exit 1
  fi
}

need_cmd curl
need_cmd mktemp
need_cmd chmod
need_cmd mv

OS_RAW="$(uname -s)"
ARCH_RAW="$(uname -m)"

case "$OS_RAW" in
  Linux) OS="linux" ;;
  Darwin) OS="darwin" ;;
  *)
    echo "kirc install: unsupported OS '$OS_RAW' (download kirc.jar from https://github.com/$REPO/releases instead)" >&2
    exit 1
    ;;
esac

case "$ARCH_RAW" in
  x86_64|amd64) ARCH="amd64" ;;
  aarch64|arm64) ARCH="arm64" ;;
  *)
    echo "kirc install: unsupported architecture '$ARCH_RAW' (download kirc.jar from https://github.com/$REPO/releases instead)" >&2
    exit 1
    ;;
esac

ASSET="kirc-${OS}-${ARCH}"
if [ "$ASSET" = "kirc-darwin-amd64" ]; then
  echo "kirc install: prebuilt native binary is not available for darwin-amd64; use kirc.jar (Java 25+) from https://github.com/$REPO/releases" >&2
  exit 1
fi

# GraalVM builds musl binaries for amd64 only: kirc-linux-arm64 needs glibc (2.34+) and cannot start on Alpine & co.
# The system's libc decides: Debian's musl package (musl-tools) puts the musl loader on glibc systems too, so the
# loader file counts only when neither getconf nor ldd tell the libc. KIRC_MUSL_LOADER: its path (tests set it).
MUSL_LOADER="${KIRC_MUSL_LOADER:-/lib/ld-musl-aarch64.so.1}"
is_musl() {
  command -v getconf >/dev/null 2>&1 && getconf GNU_LIBC_VERSION >/dev/null 2>&1 && return 1
  if command -v ldd >/dev/null 2>&1; then
    ldd_version="$(ldd --version 2>&1 || true)"
    case "$ldd_version" in
      *[Mm][Uu][Ss][Ll]*) return 0 ;;
      *GLIBC*|*[Gg][Nn][Uu]\ [Ll]ibc*|*glibc*) return 1 ;;
    esac
  fi
  [ -e "$MUSL_LOADER" ]
}

if [ "$ASSET" = "kirc-linux-arm64" ] && is_musl; then
  echo "kirc install: the linux-arm64 native binary needs glibc and does not run on musl (e.g. Alpine); use kirc.jar (Java 25+) from https://github.com/$REPO/releases" >&2
  exit 1
fi

# root and writable /usr/local/bin (Intel Homebrew Macs, for example): system-wide; otherwise the per-user bin directory
if [ -z "$INSTALL_DIR" ]; then
  if [ "$(id -u)" = "0" ] || [ -w /usr/local/bin ]; then
    INSTALL_DIR="/usr/local/bin"
  else
    INSTALL_DIR="${HOME:?HOME is not set; pass --dir}/.local/bin"
  fi
fi

if [ ! -d "$INSTALL_DIR" ]; then
  if ! mkdir -p "$INSTALL_DIR" 2>/dev/null; then
    echo "kirc install: cannot create $INSTALL_DIR; pick another directory with --dir or re-run with sudo" >&2
    exit 1
  fi
fi

if [ ! -w "$INSTALL_DIR" ]; then
  echo "kirc install: $INSTALL_DIR is not writable; pick another directory with --dir or re-run with sudo" >&2
  exit 1
fi

# releases from v2.1.5 on carry a signed build provenance; older ones have none to verify
has_provenance() {
  v="${1#v}"
  v="${v%%-*}"
  major="${v%%.*}"
  rest="${v#*.}"
  minor="${rest%%.*}"
  patch="${rest#*.}"
  case "$major$minor$patch" in
    ''|*[!0-9]*) return 1 ;;
  esac
  [ "$major" -gt 2 ] && return 0
  [ "$major" -lt 2 ] && return 1
  [ "$minor" -gt 1 ] && return 0
  [ "$minor" -lt 1 ] && return 1
  [ "$patch" -ge 5 ]
}

TMP_DIR="$(mktemp -d)"
NEW_BIN=""
trap 'rm -rf "$TMP_DIR"; [ -z "$NEW_BIN" ] || rm -f "$NEW_BIN"' EXIT INT TERM

resolve_download_url() {
  if [ -n "$VERSION" ]; then
    echo "https://github.com/$REPO/releases/download/$VERSION/$ASSET"
    return
  fi

  if [ "$INCLUDE_PRE" != "1" ]; then
    latest_tag="$(curl -fsSL "https://api.github.com/repos/$REPO/releases/latest" \
      | sed -n 's/.*"tag_name"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n 1 || true)"
    if [ -n "$latest_tag" ]; then
      candidate="https://github.com/$REPO/releases/download/$latest_tag/$ASSET"
      if curl -fsIL "$candidate" >/dev/null 2>&1; then
        echo "$candidate"
        return
      fi
    fi
  fi

  # Fall back to the newest release (including pre-releases) that ships this native asset.
  tags="$(curl -fsSL "https://api.github.com/repos/$REPO/releases?per_page=20" \
    | sed -n 's/.*"tag_name"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')"
  for tag in $tags; do
    candidate="https://github.com/$REPO/releases/download/$tag/$ASSET"
    if curl -fsIL "$candidate" >/dev/null 2>&1; then
      echo "$candidate"
      return
    fi
  done

  echo "kirc install: could not find a release containing $ASSET" >&2
  exit 1
}

URL="$(resolve_download_url)"
SHA_URL="${URL}.sha256"
BIN_TMP="$TMP_DIR/$ASSET"
SHA_TMP="$TMP_DIR/$ASSET.sha256"
DEST="$INSTALL_DIR/kirc"

echo "Downloading $URL..."
curl -fL --progress-bar "$URL" -o "$BIN_TMP"

# every release asset has a .sha256 (config/jreleaser/jreleaser.yml): one that cannot be checked is not installed
unverified() {
  if [ "$SKIP_VERIFY" = "1" ]; then
    echo "kirc install: warning: $1, the download is not checked against its SHA-256 (KIRC_INSECURE_SKIP_VERIFY)" >&2
    return
  fi
  echo "kirc install: $1, so the download cannot be verified; set KIRC_INSECURE_SKIP_VERIFY=1 (or pass --insecure-skip-verify) to install it anyway" >&2
  exit 1
}

if command -v sha256sum >/dev/null 2>&1; then
  SHA_CMD="sha256sum"
elif command -v shasum >/dev/null 2>&1; then
  SHA_CMD="shasum -a 256"
else
  SHA_CMD=""
fi

if [ -z "$SHA_CMD" ]; then
  unverified "neither sha256sum nor shasum found"
elif ! curl -fsSL "$SHA_URL" -o "$SHA_TMP" 2>/dev/null; then
  unverified "$SHA_URL could not be downloaded"
else
  expected="$(awk '{print $1}' "$SHA_TMP" | tr '[:upper:]' '[:lower:]')"
  # shellcheck disable=SC2086 # SHA_CMD is a command with its arguments
  actual="$($SHA_CMD "$BIN_TMP" | awk '{print $1}')"
  if [ "$expected" != "$actual" ]; then
    echo "kirc install: SHA-256 mismatch (expected $expected, got $actual)" >&2
    exit 1
  fi
fi

TAG="${URL%/*}"
TAG="${TAG##*/}"
if command -v gh >/dev/null 2>&1 && has_provenance "$TAG"; then
  if gh auth status >/dev/null 2>&1; then
    echo "Verifying build provenance..."
    # signed by the release workflow of this repository, nothing else
    if ! gh attestation verify "$BIN_TMP" --repo "$REPO" \
      --signer-workflow "$REPO/.github/workflows/release.yml" >/dev/null; then
      echo "kirc install: build provenance of $ASSET could not be verified" >&2
      exit 1
    fi
    echo "Build provenance verified"
  else
    # under sudo, gh runs as root and usually has no login
    echo "kirc install: gh is not logged in, skipping the build provenance check" >&2
  fi
fi

# try the new binary next to its destination (not in TMP_DIR, which may be mounted noexec) before it replaces the
# installed kirc: one that cannot start on this system leaves the old kirc in place
NEW_BIN="$INSTALL_DIR/.kirc.new.$$"
mv -f "$BIN_TMP" "$NEW_BIN"
chmod 0755 "$NEW_BIN"
if ! "$NEW_BIN" version; then
  echo "kirc install: $ASSET does not run on this system (see the error above), $DEST is left unchanged; use kirc.jar (Java 25+) from https://github.com/$REPO/releases" >&2
  exit 1
fi
mv -f "$NEW_BIN" "$DEST"
NEW_BIN=""

echo "Installed kirc to $DEST"

case ":${PATH:-}:" in
  *":$INSTALL_DIR:"*) ;;
  *)
    echo
    echo "$INSTALL_DIR is not on your PATH; add it, e.g. in ~/.profile, ~/.bashrc or ~/.zshrc:"
    echo "  export PATH=\"$INSTALL_DIR:\$PATH\""
    ;;
esac
