#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
python3 native/distribution/review.py generate
out=build/apple-direct
mkdir -p "$out"
python3 native/apple/suffixes.py "${JAVA_HOME:?Point JAVA_HOME at OpenJDK}/lib/security/public_suffix_list.dat" "$out/public_suffix.txt"
flags=(-std=c++17 -fblocks -fobjc-arc -Wall -Wextra -Werror)
MACOSX_DEPLOYMENT_TARGET=${MACOSX_DEPLOYMENT_TARGET:-13.0} xcrun clang++ "${flags[@]}" -DPHUB_APPLE_DIRECT_PREVIEW=1 native/apple/*.mm native/tests/PHDirectTests.mm \
  -framework Foundation -framework CoreGraphics -framework AVFoundation -framework Network -framework CFNetwork -framework Security -framework CoreMedia -o "$out/PHDirectTests"
"$out/PHDirectTests"
sdk=$(xcrun --sdk iphoneos --show-sdk-path)
includes=()
if [[ -n ${PHUB_LYNX_IOS_HEADERS:-} ]]; then
  test -f "$PHUB_LYNX_IOS_HEADERS/Lynx/LynxView.h"
  includes=(-DPHUB_APPLE_DIRECT_PREVIEW=1 -isystem "$PHUB_LYNX_IOS_HEADERS")
fi
for src in native/apple/*.mm native/lynx/{PHGameAgent,PHGameSession,PHCoachPipe}.mm ios/LynxHost/PHLynxController.mm; do
  xcrun --sdk iphoneos clang++ -isysroot "$sdk" -target "arm64-apple-ios${PHUB_TEST_IOS_TARGET:-13.0}" \
    "${flags[@]}" ${includes[@]+"${includes[@]}"} -c "$src" -o "$out/$(basename "$src" .mm).o"
done
echo "Compiled iPhoneOS arm64 objects; Lynx headers: ${PHUB_LYNX_IOS_HEADERS:-unavailable (gate closed)}"
