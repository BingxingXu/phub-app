#!/usr/bin/env bash
set -euo pipefail
# Arguments: absolute Godot editor path, existing flappy-bird checkout, output asset root.
editor=$1
src=$2
mkdir -p "$3/godot"
dest=$(cd "$3/godot" && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cp -R "$src/." "$tmp/"
cp "$(dirname "$0")"/{phub,flappy_acceptance}.gd "$tmp/"
cd "$tmp"
awk '{ print }
 /^GlobalVarGd=/ { print "Phub=\"*res://phub.gd\"\nAcceptance=\"*res://flappy_acceptance.gd\"" }
 /^\[display\]/ { print "window/stretch/mode=\"canvas_items\"\nwindow/stretch/aspect=\"keep\"\nwindow/handheld/orientation=1" }
' project.godot > project.tmp
mv project.tmp project.godot
cat > export_presets.cfg <<'PRESET'
[preset.0]
name="Android"
platform="Android"
runnable=true
export_filter="all_resources"
include_filter=""
exclude_filter=""
[preset.0.options]
architectures/arm64-v8a=true
PRESET
"$editor" --headless --import
"$editor" --headless --export-pack Android "$dest/flappy-bird.pck"
digest=$(shasum -a 256 "$dest/flappy-bird.pck" | cut -d ' ' -f 1)
cat > "$dest/flappy-bird.json" <<JSON
{"name":"Flappy Bird","description":"轻触屏幕向上飞，松开后自然下落。穿过障碍得分，碰到障碍或地面时本局结束。","buildId":"$digest","version":"${digest:0:8}"}
JSON
