#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")"
ndk="${ANDROID_NDK_HOME:?}"
target=aarch64-linux-android
# Preserve caller flags and paths containing spaces. The last matching remap wins.
sep=$'\x1f'
plain="${RUSTFLAGS:-${CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS:-}}"
flags="${CARGO_ENCODED_RUSTFLAGS:-${plain// /$sep}}"
for mapping in "$HOME=home" "${CARGO_HOME:-$HOME/.cargo}=cargo" "$PWD=rig-runtime"; do
  flags="${flags:+$flags$sep}--remap-path-prefix=$mapping"
done
export CARGO_ENCODED_RUSTFLAGS="$flags"
cargo build --offline --locked -j1 --target "$target"
mkdir -p out/jniLibs/arm64-v8a
"$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang++" \
  -std=c++17 -O2 -fPIC -shared -static-libstdc++ -Wl,--gc-sections,--exclude-libs,ALL,-z,max-page-size=16384,-z,defs -s \
  jni.cpp "${CARGO_TARGET_DIR:-target}/$target/debug/libphub_rig_runtime.a" -ldl -llog -lm -o out/jniLibs/arm64-v8a/libphub_rig.so
