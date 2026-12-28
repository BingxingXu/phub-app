#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
sdk=${PHUB_MAC_LYNX_SDK:-.sdk}
helper="${1:?staged app required}/Contents/Helpers/PHub Local.app"
contents="$helper/Contents"
mkdir -p "$contents"/{MacOS,Frameworks,Resources}
sed -e 's/PHubLynx/PHubLocal/g' -e 's/desktopdemo.lynx/desktopdemo.local/g' -e 's/PHub Lynx/PHub Local/g' native/Info.plist > "$contents/Info.plist"
xcrun clang++ -arch arm64 -mmacosx-version-min=12.0 -std=c++17 -O2 -fobjc-arc -DUSE_WEAK_SUFFIX_NAPI \
  -isystem "$sdk/include" -framework Cocoa -L"$sdk/lib" -lLynx -Wl,-rpath,@executable_path/../Frameworks \
  native/local/Local.mm -o "$contents/MacOS/PHubLocal"
cp "$sdk/lib/libLynx.dylib" "$contents/Frameworks/"
cp -R "$sdk/bundles/LynxResources.bundle" "$contents/Resources/"
cp "$sdk/data/icudtl.dat" "$contents/Resources/"
codesign --force --sign - "$contents/Frameworks/libLynx.dylib"
codesign --force --sign - --entitlements native/inherit.plist "$helper"
