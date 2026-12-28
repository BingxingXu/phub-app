#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ $# == 0 ]]; then
  for role in standard companion table media web; do bash tests/check-approval.sh "$role"; done
  exit 0
fi
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
umask 077
python3 -B tests/approval_fixture.py "$out" "$1"
flags=()
if [[ $(uname -s) == Darwin ]]; then
  prefix="${OPENSSL_ROOT:-$(brew --prefix openssl@3)}"
  flags+=(-I"$prefix/include" -L"$prefix/lib")
fi
"${CXX:-c++}" -std=c++17 -Wall -Wextra -Werror -I"$out" "${flags[@]}" tests/approval.cpp -lcrypto -o "$out/check"
"$out/check" "$out/receipt" "$out/wrong-engine"
