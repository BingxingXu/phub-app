#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
flags=(-std=c++17 -Wall -Wextra -Werror)
if [[ ${1:-} == apple ]]; then
  xcrun clang++ "${flags[@]}" -x objective-c++ -fobjc-arc -framework Foundation native/tests/GameHeadlines.cpp -o "$out/apple"
  "$out/apple"
else
  "${CXX:-c++}" "${flags[@]}" -isystem windows/.cache/include native/tests/GameHeadlines.cpp -o "$out/windows"
  "$out/windows"
fi
