#!/bin/bash
# Foundation-only test with in-memory frames, no audio, network or GUI.
set -euo pipefail
cd "$(dirname "$0")/../.."
mkdir -p build
out=$(mktemp -d build/coach-pipe.XXXXXX)
trap 'rm -rf "$out"' EXIT
xcrun clang++ -std=c++17 -O2 -fobjc-arc -Wall -Wextra -Werror -framework Foundation \
  native/lynx/PHCoachPipe.mm native/tests/CoachPipe.mm -o "$out/CoachPipe"
"$out/CoachPipe"
