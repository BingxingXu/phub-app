#!/usr/bin/env bash
# Requires the matching communityDebug APK, test APK, private debug model and miniapp dependencies.
set -euo pipefail
: "${ANDROID_SERIAL:?Select the connected USB device}"
[[ "$ANDROID_SERIAL" != emulator-* && "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" != 1 ]]
cd "$(dirname "$0")"
sdk="$(cd ../../../sdk/miniapp && pwd)"
probe="$(mktemp -d)"
trap 'rm -rf "$probe"' EXIT
cp -R "$sdk"/{lynx.config.ts,workbench-entry.tsx,workbench-base.css,package.json,src,tsconfig.json} "$probe/"
ln -s "$sdk/node_modules" "$probe/node_modules"
cp AvatarProbe.tsx "$probe/src/App.tsx"
(cd "$probe" && bun run build)
pkg=com.mydeepdesign.phub.community
adb shell run-as "$pkg" test -s files/avatar-p0/SlimeModel.moc3
adb shell -T "run-as $pkg sh -c 'cat > cache/avatar-probe.bundle'" < "$probe/dist/main.lynx.bundle"
adb shell am instrument -w -e avatarLynx true -e class com.mydeepdesign.phub.AvatarServiceTest \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "$probe/test.log"
grep -q 'OK (6 tests)' "$probe/test.log"
