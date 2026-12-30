#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
sdk=${PHUB_MAC_LYNX_SDK:-.sdk}
if [[ -z "${PHUB_MAC_LYNX_SDK:-}" && ! -s "$sdk/include/lynx_view.h" ]]; then
  mkdir -p build "$sdk"
  zip="$PWD/build/lynx-mac-arm64.zip"
  curl -fsSL --retry 3 https://github.com/lynx-family/lynx/releases/download/4.3.0/lynx_sdk_macos_arm64.zip -o "$zip"
  echo "827dcf088f785ac987737ecbff35bce8c37315d4011c25073d01f04f37cfc79d  $zip" | shasum -a 256 -c -
  unzip -qo "$zip" -d "$sdk"
fi
helper="${1:?staged app required}/Contents/Helpers/PHub Local.app"
contents="$helper/Contents"
mkdir -p "$contents"/{MacOS,Frameworks,Resources}
sed -e 's/PHubLynx/PHubLocal/g' -e 's/desktopdemo.lynx/desktopdemo.local/g' -e 's/PHub Lynx/PHub Local/g' native/Info.plist > "$contents/Info.plist"
python3 -B native/distribution/review.py generate
source native/apple/mp4.sh
if [[ -f "${media_root:-}/FFmpeg-LGPL-2.1.txt" ]]; then
  cp "$media_root/FFmpeg-LGPL-2.1.txt" "$contents/Resources/"
fi
java_home=${JAVA_HOME:-$(/usr/libexec/java_home)}
python3 native/apple/suffixes.py "$java_home/lib/security/public_suffix_list.dat" "$contents/Resources/public_suffix.txt"
xcrun clang++ -arch arm64 -mmacosx-version-min=12.0 -std=c++17 -O2 -fobjc-arc -DUSE_WEAK_SUFFIX_NAPI \
  -isystem "$sdk/include" -framework Cocoa -L"$sdk/lib" -lLynx -Wl,-rpath,@executable_path/../Frameworks \
  -DPHUB_MAC_PINNED_HTTP=1 -DPHUB_APPLE_DIRECT_PREVIEW=1 -lcurl -framework ImageIO \
  -framework Network -framework CFNetwork -framework Security -framework AVFoundation -framework QuartzCore \
  -framework CoreGraphics -framework AVKit -framework CoreMedia \
  native/apple/*.mm native/lynx/PHMacPage.mm native/lynx/PHGameAgent.mm \
  native/local/Local.mm ${movie_flags[@]+"${movie_flags[@]}"} -o "$contents/MacOS/PHubLocal"
cp "$sdk/lib/libLynx.dylib" "$contents/Frameworks/"
cp -R "$sdk/bundles/LynxResources.bundle" "$contents/Resources/"
cp "$sdk/data/icudtl.dat" "$contents/Resources/"
codesign --force --sign - "$contents/Frameworks/libLynx.dylib"
codesign --force --sign - --entitlements native/inherit.plist "$helper"
