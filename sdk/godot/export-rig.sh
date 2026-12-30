#!/usr/bin/env bash
set -euo pipefail
# Build a development-only PCK. Pass the editor path and a temporary asset root.
editor=$1
mkdir -p "$2/godot"
output=$(cd "$2/godot" && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cp "$(dirname "$0")"/{phub,rig_acceptance}.gd "$tmp"
cd "$tmp"
cat >project.godot <<'PROJECT'
config_version=5
[application]
config/name="Rig SDK"
run/main_scene="res://main.tscn"
[autoload]
Phub="*res://phub.gd"
[display]
window/size/viewport_width=720
window/size/viewport_height=720
window/stretch/mode="canvas_items"
window/stretch/aspect="expand"
window/handheld/orientation=6
[rendering]
renderer/rendering_method="gl_compatibility"
renderer/rendering_method.mobile="gl_compatibility"
PROJECT
cat >main.tscn <<'SCENE'
[gd_scene load_steps=2 format=3]
[ext_resource path="res://rig_acceptance.gd" type="Script" id="1"]
[node name="Probe" type="CenterContainer"]
anchors_preset = 15
anchor_right = 1.0
anchor_bottom = 1.0
script = ExtResource("1")
SCENE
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
"$editor" --headless --export-pack Android "$output/rig-probe.pck"
