#!/usr/bin/env bash
# Run on Linux from the Flutter workspace with the normal Android SDK environment.
set -eu
game=$(realpath "${1:?Supply the trusted Pearl Trail game.pck}")
case "${2:-aot}" in
  debug) task=assembleCommunityDebug ;;
  aot|integrated) task=assembleCommunityRelease ;;
  *) exit 2 ;;
esac
cd "$(dirname "$0")/../../../.."
test -f native/avatar/bridge.cpp
out="$PWD/android/app/build/probe-input"
sdk=android/avatar/build/ayatsuri2d-sdk-0.6.6-android-arm64
compiler="${ANDROID_HOME:?}/ndk/27.0.12077973/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang++"
mkdir -p "$out/assets/godot" "$out/lib/arm64-v8a"
cp "$game" "$out/assets/godot/pearl.pck"
if [[ ${2:-aot} = integrated ]]; then
  cd android
  exec ./gradlew --max-workers=4 -Ptarget=lib/main.dart -PoverlayIntegrated "-PoverlayProbe=$out" ":app:$task"
fi
"$compiler" -std=c++17 -fPIC -shared -O2 -static-libstdc++ -DPHUB_AYATSURI \
  -I"$sdk/include" native/avatar/bridge.cpp -L"$sdk/lib" -layatsuri_capi \
  -o "$out/lib/arm64-v8a/libphub_probe.so"
cd android
./gradlew --max-workers=4 -Ptarget=lib/overlay_probe.dart \
  "-Pdart-defines=$(printf overlay.avatar=true | base64)" \
  "-PoverlayProbe=$out" ":app:$task"
