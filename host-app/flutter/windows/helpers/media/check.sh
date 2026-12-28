#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
: "${JSON_INCLUDE:?Set JSON_INCLUDE to the parent directory of nlohmann/json.hpp (3.11+)}"
out="$PWD/.cache/media"
mkdir -p "$out"
python3 -B helpers/review.py "$out"
flags=(-I"$out" -std=c++17 -Wall -Wextra -Werror -isystem "$JSON_INCLUDE")
"${CXX:-c++}" "${flags[@]}" helpers/media/{policy,bridge,contract_test}.cpp -o "$out/contract"
"$out/contract" ../../../shared/fixtures/host/network-media.json
if [[ -n "${ZIG:-}" ]]; then
  export ZIG_LOCAL_CACHE_DIR="$PWD/.cache/local" ZIG_GLOBAL_CACHE_DIR="$PWD/.cache/global"
  win=(-target x86_64-windows-gnu -U_WIN32_WINNT -D_WIN32_WINNT=0x0A00 -DNOMINMAX -DUNICODE -D_UNICODE)
  for source in policy bridge http player registration native_smoke; do
    "$ZIG" c++ "${win[@]}" "${flags[@]}" -Wno-unused-parameter -c "helpers/media/$source.cpp" -o "$out/$source.obj"
  done
  "$ZIG" c++ "${win[@]}" "$out"/{native_smoke,registration,player,bridge,http,policy}.obj \
    -lwinhttp -lcrypt32 -lbcrypt -lws2_32 -ladvapi32 -luser32 -lole32 -luuid \
    -lmf -levr -lcomctl32 -lmfplat -lmfplay -lmfuuid -o "$out/media_native_smoke.exe"
fi
