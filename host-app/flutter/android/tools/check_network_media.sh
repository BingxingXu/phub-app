#!/usr/bin/env bash
# Run on an explicitly selected physical Android device with the debug APK and test APK installed.
# Keep the scanner, account data and playback URLs out of diagnostics.
set -euo pipefail
: "${ANDROID_SERIAL:?Set ANDROID_SERIAL to the connected Pad}"
root="$(cd -P "$(dirname "$0")/../../../.." && pwd -P)"
sample="${BILILITE_DIR:-$root/../miniapps/bililite}"
pkg=com.mydeepdesign.phub.community.minigametest
if [[ "${VIDEO_QUALITY_SANDBOX:-false}" == true ]]; then pkg=com.mydeepdesign.phub.community.quality.minigametest; fi
device() { adb -s "$ANDROID_SERIAL" "$@"; }
[[ "$(device shell getprop ro.kernel.qemu | tr -d '\r')" != 1 ]] || exit 1
if [[ -n "$(device reverse --list | tr -d '[:space:]')" ]]; then
    echo "Direct tests require a device without reverse port mappings." >&2
    exit 1
fi
upload() {
    local file=$1 name=$2 hash actual
    [[ -s "$file" ]]
    hash=$(shasum -a 256 "$file" | cut -d' ' -f1)
    device shell -T run-as "$pkg" tee "cache/network-media/$name" < "$file" >/dev/null
    actual=$(device shell run-as "$pkg" sha256sum "cache/network-media/$name" | cut -d' ' -f1)
    [[ "$hash" = "$actual" ]]
    echo "$hash  $name"
}
# Explicit guest-only opt-in. The test also checks the sample's declared CDN scope.
case "${DYNAMIC_CDN:-false}" in
    true|false) ;;
    *) echo 'DYNAMIC_CDN must be true or false.' >&2; exit 2;;
esac
if [[ $# = 0 ]]; then set -- isolation guest; fi
for mode in "$@"; do
    method=directPlayback
    extra=()
    case "$mode" in
        upload)
            device shell run-as "$pkg" mkdir -p cache/network-media
            upload "$sample/dist/main.lynx.bundle" main.lynx.bundle
            upload "$sample/src/app.json" app.json
            continue;;
        guest|proxy|socks|browse|quality|qualityMp4|qualityFallback) extra=(-e dynamicCdn "${DYNAMIC_CDN:-false}");;
        restore|logout) ;;
        isolation) method=cookieIsolationAndRevocation;;
        cleanup) method=clearTestPreview;;
        login)
            echo "请本人在 Pad 上确认授权、扫码。要测试重启恢复，请在扫码前勾选记住登录。"
            extra=(-e loginSetupMs 120000);;
        *) echo 'Expected upload, isolation, guest, proxy, socks, browse, quality, qualityMp4, qualityFallback, login, restore, logout or cleanup.' >&2; exit 2;;
    esac
    device shell am instrument -w -r -e class "com.mydeepdesign.phub.NetworkMediaDeviceTest#$method" \
        -e mode "$mode" ${extra[@]+"${extra[@]}"} "$pkg.test/androidx.test.runner.AndroidJUnitRunner" |
        awk '/^INSTRUMENTATION_STATUS: stream=NetworkMedia / {print; fflush()}
             /^OK \(1 test\)/ {print; ok=1}
             /^FAILURES!!!/ {print; failed=1}
             END {if (!ok || failed) exit 1}'
done
