#!/usr/bin/env bash
# Keep the Android runtime on the same GDScript bytecode version as imported PCKs.
set -euo pipefail
cd "$(dirname "$0")"
root="$PWD/.gradle/phub-godot"
ndk="${ANDROID_HOME:?Set ANDROID_HOME}/ndk/27.0.12077973"
toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64"
test -x "$toolchain/bin/clang"
mkdir -p "$root"
cd "$root"
archive=godot-4.4.1-stable.tar.gz
if [[ ! -f "$archive" ]]; then
  curl -fLSs --retry 3 https://codeload.github.com/godotengine/godot/tar.gz/refs/tags/4.4.1-stable -o "$archive.part"
  mv "$archive.part" "$archive"
fi
echo "a486c523494e155b6912a607b5813577f8f39285f8ad43ac76cb9141edad9888  $archive" | sha256sum -c -
tar xzf "$archive"
cd godot-4.4.1-stable
sed -i 's/23.2.8568313/27.0.12077973/g' platform/android/detect.py
python3 -m SCons -j"${JOBS:-4}" platform=android arch=arm64 target=template_release \
  swappy=no optimize=size debug_symbols=no ndk_platform=android-24 linkflags="-Wl,-z,max-page-size=16384" platform/android/java/lib/libs/release/arm64-v8a/libgodot_android.so
dest="$root/jniLibs/arm64-v8a"
mkdir -p "$dest"
cp platform/android/java/lib/libs/release/arm64-v8a/libgodot_android.so "$dest/"
cp "$toolchain/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" "$dest/"
