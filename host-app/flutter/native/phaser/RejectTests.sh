#!/bin/bash
set -eu
cd "$(dirname "$0")/../.."
# Re-sign a disposable copy so macOS can start it and the host itself must
# reject a bad cache, changed index or missing runner. Preserve the original.
out=../../../artifacts/phaser-native
dir=$(mktemp -d build/rejection.XXXXXX)
trap 'rm -rf "$dir"' EXIT
app="$dir/PHub Desktop.app"
ditto "build/PHub Desktop.app" "$app"
helper="$app/Contents/Helpers/PHub Phaser.app"
probe() {
  local label=$1 expected=$2
  if [[ -d $helper ]]; then
    codesign --force --sign - --entitlements native/inherit.plist "$helper"
  fi
  codesign --force --sign - --entitlements macos/Runner/Release.entitlements "$app"
  codesign --verify --deep --strict "$app"
  if PHUB_SMOKE=games "$app/Contents/MacOS/PHub Desktop" >"$out/$label.log" 2>&1; then
    echo "Unexpected pass $label" >&2
    exit 1
  else
    status=$?
    echo "$label exited $status"
    [[ $status == 1 ]]
  fi
  grep -F "phaser-stars firstScreen=false bridge=false storageRead=false error=Phaser $expected" "$out/$label.log"
}
res="$helper/Contents/Resources"
printf 'X' >>"$res/games/phaser-stars/assets/star.png"
probe corrupt-cache invalid-package
cp "$out"/stars/assets/star.png "$res/games/phaser-stars/assets/star.png"
printf 'X' >>"$res/games/phaser-stars.index.json"
probe corrupt-digest invalid-package
mv "$helper" "$dir/missing.app"
probe missing-helper '启动失败'
