#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")/../.."
root="${PHUB_LLAMA_CACHE:-$PWD/.gradle/phub-llm}"
src="$root/llama.cpp"
"$ANDROID_HOME"/ndk/27.0.12077973/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android26-clang++ \
  -std=c++17 -static-libstdc++ -O3 -Wl,-z,max-page-size=16384 \
  -I"$src/include" -I"$src/ggml/include" -I"$src/tools/mtmd" tools/cpm5/replay.cpp \
  -Wl,--start-group "$root/build"/{tools/mtmd/libmtmd,src/libllama,ggml/src/libggml*,vendor/*/libvendor-*}.a \
  -Wl,--end-group -llog -ldl -o "$root/replay"
