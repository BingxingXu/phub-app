#!/usr/bin/env bash
# Run on any C++17 host with nlohmann/json. No Flutter SDK, Rig model or GPU required.
set -euo pipefail
cd "$(dirname "$0")/.."
out="$PWD/.cache/session-tests"
mkdir -p "$out"
python3 tests/review_test.py
python3 tests/phaser_test.py
if [[ -f ../../../../tools/distribution/services.json ]]; then
  export PHUB_DISTRIBUTION_DIR="$PWD/../../../../tools/distribution"
  python3 tests/service_review_test.py
  bun tests/counter_test.mjs
fi
python3 -B helpers/review.py "$out"
inc="${JSON_INCLUDE:-$PWD/.cache/include}"
flags=(-std=c++17 -Wall -Wextra -Werror -isystem "$inc" -I"$out")
"${CXX:-c++}" "${flags[@]}" tests/storage_schema.cpp -o "$out/schema"
"$out/schema"
rig_libs=("${PHUB_RIG_LIB:-../../native/rig-runtime/out/libphub_rig_runtime.a}")
if [[ $(uname -s) == Darwin ]]; then
  rig_libs+=(-framework CoreFoundation -framework Security -Wl,-dead_strip)
else
  rig_libs+=(-ldl -lpthread -lm)
fi
echo 'PASS storage schema isolation'
"${CXX:-c++}" "${flags[@]}" tests/owner_market.cpp "${rig_libs[@]}" -o "$out/owner"
"$out/owner"
"${CXX:-c++}" "${flags[@]}" tests/installed_icons.cpp -o "$out/icons"
"$out/icons"
"${CXX:-c++}" "${flags[@]}" helpers/business/{roles,roles_test}.cpp "${rig_libs[@]}" -o "$out/roles"
"$out/roles"
"${CXX:-c++}" "${flags[@]}" helpers/lynx/game_session_test.cpp -o "$out/game"
"$out/game"
"${CXX:-c++}" "${flags[@]}" tests/game_protocol.cpp "${rig_libs[@]}" -o "$out/protocol"
"$out/protocol"
echo 'PASS game sessions, replay projection and Godot status'
"${CXX:-c++}" "${flags[@]}" tests/task_host.cpp "${rig_libs[@]}" -o "$out/tasks"
"$out/tasks" "$(mktemp -d "$out/tasks.XXXXXX")"
