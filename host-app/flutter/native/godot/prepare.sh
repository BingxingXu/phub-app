#!/usr/bin/env bash
# Fetch once. Subsequent builds only consume the pinned macos.zip.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p out
cd out
file=Godot_v4.4.1-stable_export_templates.tpz
sum=8f461c7d6e91a0fbabfc95b1e4ca70ff1732c6f2920956a16b086ec2a85b5f7e238baf4dbce60dcc5630fae3bcb9a1fa2ae2027b92cb495c02d082705715e441
if [[ ! -f "$file" ]]; then
    curl --proto '=https' --proto-redir '=https' -fLsS --retry 2 \
       "https://github.com/godotengine/godot-builds/releases/download/4.4.1-stable/$file" -o "$file.part"
    echo "$sum  $file.part" | shasum -a 512 -c -
    mv "$file.part" "$file"
else
    echo "$sum  $file" | shasum -a 512 -c -
fi
unzip -p "$file" templates/macos.zip > macos.zip
