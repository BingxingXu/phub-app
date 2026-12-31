#!/usr/bin/env bash
# Portable inference smoke and optional cross-compilation. Neither substitutes
# for MSVC linking or a Windows device run.
set -euo pipefail
cd "$(dirname "$0")/../.."
: "${LLAMA_SRC:?path to the pinned llama.cpp checkout}"
base=(-I"$PWD/.cache/business" -std=c++17 -Wall -Wextra -Werror -isystem "$LLAMA_SRC/vendor"
      -isystem "$LLAMA_SRC/include" -isystem "$LLAMA_SRC/ggml/include" -I../../native/rig-runtime)
out=$PWD/.cache/business
mkdir -p "$out"
python3 -B helpers/review.py "$out"
coach_libs=("${PHUB_RIG_LIB:-../../native/rig-runtime/out/libphub_rig_runtime.a}")
if [[ $(uname -s) == Darwin ]]; then
  coach_libs+=(-framework CoreFoundation -framework Security -Wl,-dead_strip)
else
  coach_libs+=(-ldl -lpthread -lm)
fi
"${CXX:-c++}" "${base[@]}" helpers/business/{roles,roles_test}.cpp "${coach_libs[@]}" -o "$out/roles_test"
"$out/roles_test"
"${CXX:-c++}" "${base[@]}" helpers/lynx/game_session_test.cpp -o "$out/game_session_test"
"$out/game_session_test"
"${CXX:-c++}" "${base[@]}" helpers/lynx/coach_test.cpp "${coach_libs[@]}" -o "$out/coach_test"
"$out/coach_test"
"${CXX:-c++}" "${base[@]}" helpers/business/game_rig_test.cpp "${coach_libs[@]}" -o "$out/game_rig_test"
"$out/game_rig_test"
"${CXX:-c++}" "${base[@]}" tests/game_protocol.cpp "${coach_libs[@]}" -o "$out/game_protocol"
"$out/game_protocol"
if [[ -n "${PHUB_RIG_GGUF:-}" ]]; then
  : "${PHUB_RIG_LIB:?path to the macOS ARM64 Rig static library}"
  : "${LLAMA_LIB:?path to macOS llama.cpp dylibs}"
  "${CXX:-c++}" "${base[@]}" -Wno-error=deprecated-declarations helpers/business/{llama_api,turn,turn_test}.cpp "$PHUB_RIG_LIB" \
    -L"$LLAMA_LIB" -lllama -lggml -lggml-base "-Wl,-rpath,$LLAMA_LIB" -Wl,-dead_strip \
    -framework CoreFoundation -framework Security -o "$out/turn_test"
  "$out/turn_test" "$PHUB_RIG_GGUF"
fi
if [[ -n "${ZIG:-}" ]]; then
  platform="${FLUTTER_ROOT:?}/engine/src/flutter/shell/platform"
  export ZIG_LOCAL_CACHE_DIR="$out/local" ZIG_GLOBAL_CACHE_DIR="$out/global"
  for file in llama_api turn roles storage account avatar business; do
    # Pinned llama.cpp deprecates the batch APIs used by the shared adapter and benchmark.
    flags=(-Wno-unused-parameter)
    case "$file" in
      llama_api|turn|storage) flags+=(-Wno-error=deprecated-declarations) ;;
    esac
    "$ZIG" c++ -target x86_64-windows-gnu "${base[@]}" "${flags[@]}" \
      -DPHUB_GAME_SESSION=1 -DPHUB_VISION=1 -DPHUB_LLAMA_VISION=1 -isystem "$LLAMA_SRC/tools/mtmd" \
      -U_WIN32_WINNT -D_WIN32_WINNT=0x0A00 -DNOMINMAX -DUNICODE -D_UNICODE \
      -isystem "$platform/windows/client_wrapper/include" \
      -isystem "$platform/common/client_wrapper/include" \
      -isystem "$platform/common/client_wrapper/include/flutter" \
      -isystem "$platform/windows/public" -isystem "$platform/common/public" \
      -c "helpers/business/$file.cpp" -o "$out/$file.obj"
  done
fi
