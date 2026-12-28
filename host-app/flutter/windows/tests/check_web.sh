#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out="$PWD/.cache/web-tests"
mkdir -p "$out"
inc="${JSON_INCLUDE:-${LLAMA_SRC:-$PWD/.cache}/vendor}"
if [[ ! -f "$inc/nlohmann/json.hpp" ]]; then inc="$PWD/.cache/deps"; fi
[[ -f "$inc/nlohmann/json.hpp" ]] || { echo 'Set JSON_INCLUDE or LLAMA_SRC for nlohmann/json.hpp' >&2; exit 1; }
flags=(-std=c++17 -Wall -Wextra -Werror)
if [[ "$inc" != /usr/include ]]; then flags+=(-isystem "$inc"); fi
"${CXX:-c++}" "${flags[@]}" helpers/web_session.cpp tests/web_contract.cpp -o "$out/contract"
"$out/contract"
bun build ../../../sdk/minigame/src/android-adapter.ts --target=browser --format=iife --outfile "$out/adapter.js"
node tests/web_sdk.mjs "$out/contract" "$out/adapter.js"
