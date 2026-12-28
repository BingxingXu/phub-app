#!/usr/bin/env bash
#
# Fetch, verify and extract the pinned QuickJS source used by the phub
# MiniService native runtime.
#
# The engine version, download URL, SHA-256 and byte size below are mirrored
# from runtime-lock.json. Do not change them without updating the lock file
# and re-verifying against the upstream release page:
#   https://bellard.org/quickjs/
#
# Usage:
#   ./fetch-quickjs.sh [--dest DIR] [--keep-archive]
#
# Default destination: <this script's directory>/.quickjs
# The extracted source ends up at:
#   <dest>/quickjs-2026-06-04/
# and the absolute path is printed as:
#   QUICKJS_SRC=/abs/path
#
# The vendored source is intentionally not committed; pass the printed path
# to CMake via -DQUICKJS_SRC=...

set -euo pipefail

VERSION="2026-06-04"
URL="https://bellard.org/quickjs/quickjs-${VERSION}.tar.xz"
EXPECTED_SHA256="b376e839b322978313d929fd20663b11ba58b75df5a46c126dd19ea2fa70ad2a"
EXPECTED_SIZE="621500"
TOP_DIR="quickjs-${VERSION}"
ARCHIVE_NAME="quickjs-${VERSION}.tar.xz"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEST="${SCRIPT_DIR}/.quickjs"
KEEP_ARCHIVE=0

usage() {
  sed -n '2,30p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --dest)
      shift
      [ "$#" -gt 0 ] || { echo "error: --dest requires a directory" >&2; exit 2; }
      DEST="$1"
      ;;
    --keep-archive)
      KEEP_ARCHIVE=1
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "error: unknown argument: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
  shift
done

mkdir -p "$DEST"
DEST="$(cd "$DEST" && pwd)"
ARCHIVE="${DEST}/${ARCHIVE_NAME}"
SRC="${DEST}/${TOP_DIR}"
MARKER="${DEST}/.quickjs-${VERSION}.verified"

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | cut -d' ' -f1
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | cut -d' ' -f1
  elif command -v openssl >/dev/null 2>&1; then
    openssl dgst -sha256 "$1" | sed 's/^.*= //'
  else
    echo "error: no SHA-256 tool found (sha256sum, shasum or openssl)" >&2
    exit 1
  fi
}

verify_archive() {
  local actual_size actual_sha
  actual_size="$(wc -c < "$ARCHIVE" | tr -d '[:space:]')"
  if [ "$actual_size" != "$EXPECTED_SIZE" ]; then
    echo "error: archive size mismatch: expected ${EXPECTED_SIZE}, got ${actual_size}" >&2
    return 1
  fi
  actual_sha="$(sha256_of "$ARCHIVE")"
  if [ "$actual_sha" != "$EXPECTED_SHA256" ]; then
    echo "error: archive SHA-256 mismatch" >&2
    echo "  expected: ${EXPECTED_SHA256}" >&2
    echo "  actual:   ${actual_sha}" >&2
    return 1
  fi
  echo "verified ${ARCHIVE_NAME}: ${actual_sha} (${actual_size} bytes)"
}

download_archive() {
  echo "downloading ${URL}"
  rm -f "$ARCHIVE"
  if command -v curl >/dev/null 2>&1; then
    curl -fL --retry 3 --retry-delay 2 --connect-timeout 20 -o "$ARCHIVE" "$URL"
  elif command -v wget >/dev/null 2>&1; then
    wget -O "$ARCHIVE" "$URL"
  else
    echo "error: neither curl nor wget is available" >&2
    exit 1
  fi
}

extract_archive() {
  echo "extracting into ${DEST}"
  rm -rf "$SRC"
  tar -xJf "$ARCHIVE" -C "$DEST"
  for required in quickjs.c quickjs.h libregexp.c libunicode.c dtoa.c cutils.c; do
    if [ ! -f "${SRC}/${required}" ]; then
      echo "error: extracted source is missing ${required}" >&2
      exit 1
    fi
  done
  if [ -f "${SRC}/quickjs-libc.c" ]; then
    echo "note: quickjs-libc.c is present in the source tree but is not compiled (os/std disabled)"
  fi
}

if [ -f "$MARKER" ] && [ -d "$SRC" ] && [ -f "${SRC}/quickjs.c" ]; then
  recorded="$(cat "$MARKER" | tr -d '[:space:]')"
  if [ "$recorded" = "${EXPECTED_SHA256}" ]; then
    echo "QuickJS ${VERSION} already present and verified at ${SRC}"
    echo "QUICKJS_SRC=${SRC}"
    exit 0
  fi
  echo "warning: verification marker does not match the pinned digest; re-verifying" >&2
  rm -f "$MARKER"
fi

if [ -f "$ARCHIVE" ] && verify_archive; then
  :
else
  download_archive
  verify_archive
fi

extract_archive
printf '%s\n' "$EXPECTED_SHA256" > "$MARKER"

if [ "$KEEP_ARCHIVE" -eq 0 ]; then
  rm -f "$ARCHIVE"
fi

echo "QuickJS ${VERSION} ready"
echo "QUICKJS_SRC=${SRC}"
