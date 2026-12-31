#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
: "${JSON_INCLUDE:?Set JSON_INCLUDE to the parent directory of nlohmann/json.hpp (3.11+)}"
out="$PWD/.cache/media"
mkdir -p "$out"
python3 -B helpers/review.py "$out"
flags=(-I"$out" -std=c++17 -Wall -Wextra -Werror -isystem "$JSON_INCLUDE")
contract=("${flags[@]}")
if [[ -n "${PHUB_DISTRIBUTION_DIR:-}" || -n "${PHUB_MEDIA_PACKAGES_DIR:-}" ]]; then
  python3 -B tests/stage_contract.py "${PHUB_MEDIA_PACKAGES_DIR:-../../../../miniapps}" "$out/contract_policy.inc"
  contract+=(-DPHUB_TEST_REVIEWED_MEDIA=1)
fi
"${CXX:-c++}" "${contract[@]}" helpers/media/{policy,bridge,contract_test}.cpp -o "$out/contract"
"$out/contract" ../../../shared/fixtures/host/network-media.json
"${CXX:-c++}" "${flags[@]}" tests/media_routes.cpp -o "$out/media_routes"
"$out/media_routes"
"${CXX:-c++}" "${flags[@]}" tests/media_danmaku.cpp -o "$out/media_danmaku"
"$out/media_danmaku"
"${CXX:-c++}" "${flags[@]}" ../native/hls/stream_test.cpp -o "$out/media_hls"
"$out/media_hls" ../android/app/src/androidTest/assets/video-test "$out"
source ../native/tests/role-runtime.sh
watch=(tests/media_watch.cpp helpers/business/roles.cpp)
if [[ -n "${PHUB_TEST_RIG_LIB:-}" ]]; then
  watch+=(-DPHUB_TEST_RIG=1 -I../../native/rig-runtime)
fi
"${CXX:-c++}" "${flags[@]}" -pthread "${watch[@]}" "${role_libs[@]}" -o "$out/media_watch"
"$out/media_watch"
timeline=(tests/media_timeline.cpp)
if [[ -n "${PHUB_TEST_VIDEO_HOOKS_LIB:-}" ]]; then
  timeline+=(-DPHUB_VIDEO_HOOKS=1 -I../../native/service-runtime/video "$PHUB_TEST_VIDEO_HOOKS_LIB")
fi
"${CXX:-c++}" "${flags[@]}" "${timeline[@]}" "${role_libs[@]}" -o "$out/media_timeline"
"$out/media_timeline"
wrapper="${FLUTTER_ROOT:-}/engine/src/flutter/shell/platform/common/client_wrapper"
codec=("${flags[@]}")
if [[ -n "${FLUTTER_ROOT:-}" && -f "$wrapper/standard_codec.cc" ]]; then
  codec+=(-DPHUB_MEDIA_FLUTTER_CODEC=1 -isystem "$wrapper/include" -isystem "$wrapper/include/flutter"
          "$wrapper/standard_codec.cc")
fi
"${CXX:-c++}" "${codec[@]}" tests/media_authorized.cpp helpers/media/policy.cpp "${role_libs[@]}" -o "$out/media_authorized"
"$out/media_authorized"
if [[ "${PHUB_MEDIA_BENCHMARK:-}" == 1 ]]; then
  : "${PHUB_TEST_VIDEO_HOOKS_LIB:?Use a native release build of the Rust video hooks library}"
  "${CXX:-c++}" "${codec[@]}" -O2 -pthread -I../../native/service-runtime/video \
    tests/media_benchmark.cpp "$PHUB_TEST_VIDEO_HOOKS_LIB" "${role_libs[@]}" -o "$out/media_benchmark"
  "$out/media_benchmark"
fi
if [[ -n "${ZIG:-}" ]]; then
  export ZIG_LOCAL_CACHE_DIR="$PWD/.cache/local" ZIG_GLOBAL_CACHE_DIR="$PWD/.cache/global"
  win=(-target x86_64-windows-gnu -U_WIN32_WINNT -D_WIN32_WINNT=0x0A00 -DNOMINMAX -DUNICODE -D_UNICODE)
  for source in policy bridge http player registration native_smoke; do
    "$ZIG" c++ "${win[@]}" "${flags[@]}" -Wno-unused-parameter -c "helpers/media/$source.cpp" -o "$out/$source.obj"
  done
  if [[ -n "${FLUTTER_ROOT:-}" && -n "${LLAMA_SRC:-}" ]]; then
    platform="$FLUTTER_ROOT/engine/src/flutter/shell/platform"
    business=("${win[@]}" "${flags[@]}" -DPHUB_VIDEO_LIBRARY=1 -DPHUB_VISION=1 -Wno-unused-parameter
      -I../../native/rig-runtime -I../../native/service-runtime/video
      -isystem "$LLAMA_SRC/include" -isystem "$LLAMA_SRC/ggml/include" -isystem "$LLAMA_SRC/tools/mtmd"
      -isystem "$platform/windows/client_wrapper/include" -isystem "$platform/common/client_wrapper/include"
      -isystem "$platform/common/client_wrapper/include/flutter"
      -isystem "$platform/windows/public" -isystem "$platform/common/public")
    # The offline account build must work without any staged preview bundles.
    "$ZIG" c++ "${business[@]}" -c helpers/business/account.cpp -o "$out/account-media.obj"
    "$ZIG" c++ "${business[@]}" -c helpers/business/business.cpp -o "$out/business-media-0.obj"
    "$ZIG" c++ "${business[@]}" -DPHUB_VIDEO_HOOKS=1 -c helpers/business/business.cpp -o "$out/business-media-1.obj"
  fi
  "$ZIG" c++ "${win[@]}" "$out"/{native_smoke,registration,player,bridge,http,policy}.obj \
    -lwinhttp -lcrypt32 -lbcrypt -lws2_32 -ladvapi32 -luser32 -lole32 -luuid \
    -lgdi32 -lmf -levr -lcomctl32 -lmfplat -lmfplay -lmfuuid -o "$out/media_native_smoke.exe"
  test -s tests/fixtures/media_clock.mp4
  "$ZIG" c++ "${win[@]}" "${flags[@]}" -Wno-unused-parameter -municode helpers/media/native_decode.cpp \
    "$out/policy.obj" -lmfreadwrite -lmfplat -lmfuuid -lole32 -luuid -lwindowscodecs -lcrypt32 \
    -o "$out/media_native_decode.exe"
fi
