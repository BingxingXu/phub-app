#!/bin/bash
set -eu
cd "$(dirname "$0")/.."
# Stage from a fresh app so a normal build cannot retain a previous game helper.
stage=$(mktemp -d build/embed.XXXXXX)
trap 'rm -rf "$stage"' EXIT
app="$stage/PHub Desktop.app"
profile=Release
lynx=build/PHubLynx
if [[ ${PHUB_SERVICE_DEMO:-0} == 1 ]]; then
  profile=Debug
  lynx=build/PHubLynxDemo
fi
ditto "build/macos/Build/Products/$profile/PHub Desktop.app" "$app"
# Remove legacy device files from reused build products.
rm -f "$app/Contents/Resources/device-service.json" "$app/Contents/Resources/device-defines.json"
helper="$app/Contents/Helpers/PHub Lynx.app"
contents="$helper/Contents"
mkdir -p "$contents/MacOS" "$contents/Frameworks" "$contents/Resources"
cp native/Info.plist "$contents/"
res="$contents/Resources"
cp "$lynx" "$contents/MacOS/PHubLynx"
cp .sdk/lib/libLynx.dylib "$contents/Frameworks/"
cp -R .sdk/bundles/LynxResources.bundle "$res/"
cp .sdk/data/icudtl.dat "$res/"
entitlements=macos/Runner/Release.entitlements
if [[ $profile == Debug ]]; then entitlements=macos/Runner/DebugProfile.entitlements; fi
if [[ ${PHUB_APPLE_DIRECT_PREVIEW:-0} == 1 ]]; then
  cp build/public_suffix.txt "$res/"
  cp "$entitlements" "$stage/preview.plist"
  entitlements="$stage/preview.plist"
fi
CONFIGURATION="$profile" python3 native/distribution/review.py macos "$res" "${1:-false}"
codesign --force --sign - "$contents/Frameworks/libLynx.dylib"
codesign --force --sign - --entitlements native/inherit.plist "$helper"
if [[ ${1:-false} == true ]]; then
  helper="$app/Contents/Helpers/PHub Phaser.app"
  contents="$helper/Contents"
  res="$contents/Resources"
  mkdir -p "$contents/MacOS" "$res"
  cp native/phaser/Info.plist "$contents/"
  cp build/PHubPhaser "$contents/MacOS/"
  ditto build/phaser-resources "$res"
  codesign --force --sign - --entitlements native/inherit.plist "$helper"
fi
if [[ ${PHUB_WEB:-0} == 1 ]]; then bash native/web/embed.sh "$app"; fi
python3 native/distribution/review.py services "$app/Contents/Resources"
service="$app/Contents/Helpers/PHubService"
xcrun swiftc -O -module-cache-path build/native/swift-modules -target arm64-apple-macos12.0 -framework JavaScriptCore \
  native/distribution/{ReviewedApp,generated/Catalog}.swift native/services/Scoreboard.swift native/services/main.swift -o "$service"
codesign --force --sign - --entitlements native/inherit.plist "$service"
if [[ -n ${PHUB_CLIENT_PLIST:-} ]]; then
  # Only the client fields belong in the signed app.
  for field in WORKBENCH_AUTH_ORIGIN WORKBENCH_RELEASE_ORIGIN WORKBENCH_AUTH_KEY; do
    value=$(plutil -extract "$field" raw "$PHUB_CLIENT_PLIST")
    case "$field:$value" in
      WORKBENCH_AUTH_KEY:sb_publishable_*|*_ORIGIN:https://*) ;;
      *) echo "Expected a public client configuration" >&2; exit 1 ;;
    esac
    plutil -replace "$field" -string "$value" "$app/Contents/Info.plist"
  done
fi
if [[ ${PHUB_RIG:-0} == 1 ]]; then
  bash ../native/rig-runtime/macos.sh "$app"
elif [[ -n ${PHUB_CLIENT_PLIST:-} || ${PHUB_VIDEO_PREP:-} == YES ]]; then
  # The standalone helper must run on the same macOS versions as Runner.
  MACOSX_DEPLOYMENT_TARGET=${MACOSX_DEPLOYMENT_TARGET:-12.0} PHUB_RIG_CLOUD_ONLY=1 \
    bash ../native/rig-runtime/macos.sh "$app"
fi
if [[ ${PHUB_GODOT:-0} == 1 ]]; then bash native/godot/embed.sh "$app"; fi
codesign --force --sign - --entitlements "$entitlements" "$app"
codesign --verify --deep --strict "$app"
if [[ -d "build/PHub Desktop.app" ]]; then mv "build/PHub Desktop.app" "$stage/previous.app"; fi
mv "$app" build/
