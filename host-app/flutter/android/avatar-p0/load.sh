#!/bin/bash
# Use ONLY the author's original VTube Studio zip. Never stage the model in assets or source control.
set -euo pipefail
: "${ANDROID_SERIAL:?Select the USB phone first}"
test "$ANDROID_SERIAL" != "${ANDROID_SERIAL#emulator-}" && exit 1
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" != 1
cd "${1:?Path to SlimeModel_vts}"
pkg=com.mydeepdesign.phub.community
files=(SlimeModel.model3.json SlimeModel.moc3 SlimeModel.physics3.json ExclaimationMark.exp3.json Disgust.exp3.json ShowCheese.exp3.json Shadow.exp3.json SlimeModel.4096/texture_0{0,1,2}.png)
for f in "${files[@]}";do test -f "$f";done
echo "cc34dc3e5961c3e5b1e753726d12b7fb841bbc58eb8e121882b04313e259084e  SlimeModel.moc3" | shasum -a 256 -c -
adb shell run-as "$pkg" mkdir -p files/avatar-p0
COPYFILE_DISABLE=1 tar -cf - "${files[@]}" | adb shell -T run-as "$pkg" tar -xf - -C files/avatar-p0
adb shell run-as "$pkg" sha256sum files/avatar-p0/SlimeModel.moc3
