#!/bin/bash
# Builds a temporary guest runner against the same signed, bundled helpers.
set -euo pipefail
cd "$(dirname "$0")/../.."
host="$PWD/build/PHub Desktop.app"
codesign --verify --deep --strict "$host"
scratch=$(mktemp -d "$PWD/build/runtime-shell.XXXXXX")
trap 'rm -rf "$scratch"' EXIT
stage="$scratch/phub-app/host-app/flutter"
mkdir -p "$stage" "$scratch/tools"
cp -R assets lib macos pubspec.yaml pubspec.lock "$stage/"
mkdir -p "$stage/native"
cp -R native/distribution "$stage/native/"
cp -R ../../../tools/distribution "$scratch/tools/"
export PHUB_DISTRIBUTION_DIR="$scratch/tools/distribution"
cp native/tests/runtime_shell.dart "$stage/lib/main.dart"
window="$stage/macos/Runner/MainFlutterWindow.swift"
sed -i '' '/business = MacBusiness/a\
    attachRuntimeTest(controller.engine.binaryMessenger)
' "$window"
cat native/tests/RuntimeShell.swift >> "$window"
sed -i '' 's/^PRODUCT_BUNDLE_IDENTIFIER = .*/PRODUCT_BUNDLE_IDENTIFIER = com.mydeepdesign.phub.test.runtimeshell/' "$stage/macos/Runner/Configs/AppInfo.xcconfig"
cd "$stage"
flutter pub get --offline
flutter build macos --release --no-pub
app="build/macos/Build/Products/Release/PHub Desktop.app"
base="$app/Contents"
test "$(plutil -extract CFBundleIdentifier raw "$base/Info.plist")" = com.mydeepdesign.phub.test.runtimeshell
unset WORKBENCH_AUTH_ORIGIN WORKBENCH_RELEASE_ORIGIN WORKBENCH_AUTH_KEY
for field in WORKBENCH_AUTH_ORIGIN WORKBENCH_RELEASE_ORIGIN WORKBENCH_AUTH_KEY; do
  plutil -remove "$field" "$base/Info.plist"
done
ditto "$host/Contents/Helpers" "$base/Helpers"
codesign --force --sign - --entitlements macos/Runner/Release.entitlements "$app"
codesign --verify --deep --strict "$app"
"$base/MacOS/PHub Desktop" | tee events.log
read -r -a pids <<< "$(awk '/^QUIT_PIDS / { $1=""; print }' events.log)"
test "${#pids[@]}" -eq 7
for pid in "${pids[@]}"; do
  if kill -0 "$pid" 2>/dev/null; then echo "Runner survived host shutdown" >&2; exit 1; fi
done
echo "PASS explicit quit reaped all seven helpers"
