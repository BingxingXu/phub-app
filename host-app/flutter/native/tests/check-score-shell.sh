#!/bin/bash
# Requires an unlocked Mac and a locally built PHub Desktop with a bundled GGUF.
# Build in a separate directory. No test channel or automation in the shipping app.
set -euo pipefail
cd "$(dirname "$0")/../.."
host="$PWD/build/PHub Desktop.app/Contents"
test -s "$host/Resources/rig-qw08.gguf"
mkdir -p build
scratch=$(mktemp -d "$PWD/build/score-shell.XXXXXX")
trap 'rm -rf "$scratch"' EXIT
stage="$scratch/phub-app/host-app/flutter"
mkdir -p "$stage" "$scratch/tools"
cp -R assets lib macos pubspec.yaml pubspec.lock "$stage/"
mkdir -p "$stage/native"
cp -R native/distribution "$stage/native/"
cp -R ../../../tools/distribution "$scratch/tools/"
export PHUB_DISTRIBUTION_DIR="$scratch/tools/distribution"
cp native/tests/score_shell.dart "$stage/lib/main.dart"
window="$stage/macos/Runner/MainFlutterWindow.swift"
sed -i '' '/business = MacBusiness/a\
    attachScoreTest(controller.engine.binaryMessenger)
' "$window"
cat native/tests/ScoreShell.swift >> "$window"
# An interrupted test can leave an identical arithmetic conversation behind.
# Keep one persistent store per run, shared by every rebuilt Flutter page.
sed -i '' 's/MacConversations(account: account)/MacConversations(account: account, base: MainFlutterWindow.testHistory)/g' "$stage/macos/Runner/MacBusiness.swift"
sed -i '' 's/^PRODUCT_BUNDLE_IDENTIFIER = .*/PRODUCT_BUNDLE_IDENTIFIER = com.mydeepdesign.phub.test.scoreshell/' "$stage/macos/Runner/Configs/AppInfo.xcconfig"
cd "$stage"
flutter pub get --offline
flutter build macos --release --no-pub
app="build/macos/Build/Products/Release/PHub Desktop.app"
base="$app/Contents"
test "$(plutil -extract CFBundleIdentifier raw "$base/Info.plist")" = com.mydeepdesign.phub.test.scoreshell
for field in WORKBENCH_AUTH_ORIGIN WORKBENCH_RELEASE_ORIGIN WORKBENCH_AUTH_KEY; do
  plutil -remove "$field" "$base/Info.plist"
done
mkdir -p "$base/Helpers"
cp "$host/Helpers/"{PHubService,PHubRig} "$base/Helpers/"
cp "$host/Frameworks/"libggml*.dylib "$host/Frameworks/"libllama*.dylib \
  "$host/Frameworks/"{libPHubRig,libPHubLlama}.dylib "$base/Frameworks/"
for library in "$host/Frameworks/"libmtmd*.dylib; do
  if [[ -f "$library" ]]; then cp "$library" "$base/Frameworks/"; fi
done
cp -R "$host/Resources/scoreboard" "$base/Resources/"
cp -c "$host/Resources/rig-qw08.gguf" "$base/Resources/" ||
  cp "$host/Resources/rig-qw08.gguf" "$base/Resources/"
codesign --force --sign - --entitlements macos/Runner/Release.entitlements "$app"
codesign --verify --deep --strict "$app"
mkdir -p ../page-qa
"$base/MacOS/PHub Desktop" | python3 -c '
import sys, pathlib, base64
for line in sys.stdin:
    if line.startswith("PHUB_IMAGE "):
        _, name, encoded = line.split()
        assert name in ("chat","apps","devices","profile","downloads","market","score","thread","roles")
        pathlib.Path("../page-qa", name+".png").write_bytes(base64.b64decode(encoded, validate=True))
        print("Captured", name, flush=True)
    else:
        print(line, end="", flush=True)
'
