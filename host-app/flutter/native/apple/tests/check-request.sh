#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
out="$(mktemp -d "${TMPDIR:-/tmp}/phub-apple-request.XXXXXXXX")"
trap 'rm -rf "$out"' EXIT
# Only example.com is used. No real resolver, transfer library or account.
printf 'com\n' > "$out/public_suffix.txt"
flags=(-std=c++17 -fobjc-arc -Wall -Wextra -Werror -DPHUB_APPLE_DIRECT_PREVIEW=1)
xcrun clang++ -target arm64-apple-macos12 "${flags[@]}" -DPHUB_MAC_PINNED_HTTP=1 \
  PHDirect.mm PHPolicy.mm tests/RequestFixture.mm -framework Foundation -framework Security -o "$out/request"
CFFIXED_USER_HOME="$out" "$out/request"
xcrun --sdk iphoneos clang++ -isysroot "$(xcrun --sdk iphoneos --show-sdk-path)" \
  -target arm64-apple-ios15 "${flags[@]}" -c PHDirect.mm -o "$out/ios.o"
echo "PASS iPhoneOS PHDirect arm64 compilation"
