#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")"
ndk="${ANDROID_NDK_HOME:?}"
# The Rust cdylib is built once by flutter/hook/build.dart. These JNI
# entry points also work from the Godot process without a Dart isolate.
mkdir -p out/jniLibs/arm64-v8a
"$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang++" \
  -std=c++17 -O2 -fPIC -shared -static-libstdc++ -Wl,--gc-sections,--exclude-libs,ALL,-z,max-page-size=16384,-z,defs -s \
  jni.cpp -ldl -llog -lm -o out/jniLibs/arm64-v8a/libphub_rig.so
