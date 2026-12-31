#!/bin/bash
# Only read the four reviewed sources. No project plugins, addons or cached imports.
set -euo pipefail
cd "$(dirname "$0")"
editor="${1:?Pass the path to the official 4.4.1 Godot editor}"
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT
cache="$PWD/.generated/libgodot"
mkdir -p "$cache"
export HOME="$temp"
tag=v4.7.3-rc-swiftgodotkit.1
repo=https://github.com/migueldeicaza/godot/releases/download/$tag
fetch_verified() {
  local file="$cache/$1"
  if [[ ! -f "$file" ]]; then
    curl -fLsS --retry 2 "$2" -o "$temp/asset"
    python3 -B stage-orbit.py --verify "$1" "$temp/asset"
    mv "$temp/asset" "$file"
  fi
  python3 -B stage-orbit.py --verify "$1" "$file"
}
fetch_verified runtime.zip "$repo/libgodot-ios.xcframework.zip"
fetch_verified COPYRIGHT.txt "https://raw.githubusercontent.com/migueldeicaza/godot/$tag/COPYRIGHT.txt"
if [[ ${PHUB_GODOT_DESKTOP_TEST:-0} == 1 ]]; then
  fetch_verified desktop.zip "$repo/libgodot-macos.xcframework.zip"
fi
[[ "$("$editor" --headless --version)" == "4.4.1.stable.official.49a5bc7b6" ]]
mkdir "$temp/game"
cp ../../../../tools/godot-poc/task-sample/{main.gd,main.tscn,project.godot} ../../../sdk/godot/phub.gd "$temp/game/"
printf 'list=[]\n' >"$temp/game/cache.cfg"
"$editor" --headless --path "$temp/game" --script "$PWD/GodotNative/Pack.gd" -- "$temp/game.pck"
shasum -a 256 "$temp/game.pck"
python3 -B stage-orbit.py --verify game.pck "$temp/game.pck"
cp "$temp/game.pck" "$cache/game.pck"
