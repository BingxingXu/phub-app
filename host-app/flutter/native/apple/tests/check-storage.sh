#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
python3 ../distribution/review.py generate
out="$(mktemp -d "${TMPDIR:-/tmp}/phub-lynx-storage.XXXXXX")"
trap 'rm -rf "$out"' EXIT
xcrun clang++ -std=c++17 -fobjc-arc -Wall -Wextra -Werror -framework Foundation \
  PHLynxStorage.mm tests/StorageFixture.mm -o "$out/storage"
"$out/storage"
