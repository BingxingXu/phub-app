#!/bin/bash
set -euo pipefail
app=${1:?expected a staged macOS .app}
contents="$(cd "$app" && pwd)/Contents/Helpers/PHub Web.app/Contents"
cd "$(dirname "$0")"
python3 ../distribution/review.py generate
mkdir -p "$contents/MacOS" "$contents/Resources"
cp Info.plist "$contents/"
python3 fixture.py "$contents/Resources"
xcrun clang++ -std=c++17 -fobjc-arc -O2 -framework Cocoa -framework WebKit -framework Security \
  MacWebMain.mm PHWebSession.mm -o "$contents/MacOS/PHubWeb"
if otool -L "$contents/MacOS/PHubWeb" | tail -n +2 | grep -Ei 'Lynx|Flutter|Godot'; then
  echo "Unexpected runtime dependency" >&2
  exit 1
fi
codesign --force --sign - --entitlements ../inherit.plist "${contents%/Contents}"
