#!/bin/bash
# Run only against the isolated community debug app. No APK installation.
set -euo pipefail
serial=${1:?device serial}
bundle=${2:?compiled main.lynx.bundle}
manifest=${3:?corresponding app.json}
mode=${4:-smoke}
[[ $mode == smoke || $mode == full ]] || exit 64
[[ -s $bundle && -s $manifest ]] || exit 66
package=com.mydeepdesign.phub.community.videotest
device() { adb -s "$serial" "$@"; }
[[ $(device shell getprop ro.kernel.qemu | tr -d '\r') != 1 ]] || exit 64
digest() { shasum -a 256 "$1" | cut -d' ' -f1; }
script_hash=$(digest "$bundle")
manifest_hash=$(digest "$manifest")
work=$(mktemp -d)
trap 'rm -f "$work/result"; rmdir "$work"' EXIT
device shell -T "run-as $package sh -c 'cat >cache/video-app.bundle'" < "$bundle"
device shell -T "run-as $package sh -c 'cat >cache/video-app.json'" < "$manifest"
smoke=false
if [[ $mode == smoke ]]; then smoke=true; fi
device shell am instrument -w -r -e class com.mydeepdesign.phub.WatchLaunchTest#videoApp \
  -e videoSmokeOnly "$smoke" -e videoBundleSha "$script_hash" -e videoManifestSha "$manifest_hash" \
  "$package.test/androidx.test.runner.AndroidJUnitRunner" | tee "$work/result"
grep -q '^OK (1 test)' "$work/result"
grep -q '^INSTRUMENTATION_STATUS_CODE: 0' "$work/result"
