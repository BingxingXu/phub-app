#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
out="$(mktemp -d "${TMPDIR:-/tmp}/phub-apple-authorized.XXXXXXXX")"
trap 'rm -rf "$out"' EXIT
printf 'com\n' > "$out/public_suffix.txt"
base=(-std=c++17 -fobjc-arc -Wall -Wextra -Werror -DPHUB_APPLE_DIRECT_PREVIEW=1
  -framework Foundation -framework AVFoundation -framework CoreMedia -framework CoreGraphics
  -framework CFNetwork -framework Security -framework Network
  PHPolicy.mm PHProxy.mm PHDirect.mm PHDirectPlayer.mm tests/AuthorizedMovieFixture.mm)
xcrun clang++ -target arm64-apple-macos12 "${base[@]}" -o "$out/ordinary"
CFFIXED_USER_HOME="$out" "$out/ordinary"
if [[ ${PHUB_MEDIA_CLEARKEY:-0} == 1 ]]; then
  root="${PHUB_MEDIA_FFMPEG_ROOT:?Set the macOS static FFmpeg 8 root}"
  bash ../../../plugins/phub_media/native/tests/fixture.sh "$out"
  xcrun clang++ -target arm64-apple-macos12 "${base[@]}" -DPHUB_MEDIA_CLEARKEY=1 -isystem "$root/include" \
    "$root"/lib/lib{avformat,avcodec,avutil}.a -o "$out/authorized"
  CFFIXED_USER_HOME="$out" "$out/authorized" "$out/licensed.mp4" "$out/plain.mp4"
  if [[ -n ${PHUB_MEDIA_IOS_FFMPEG_ROOT:-} ]]; then
    root="$PHUB_MEDIA_IOS_FFMPEG_ROOT"
    xcrun --sdk iphoneos clang++ -target arm64-apple-ios15 -isysroot "$(xcrun --sdk iphoneos --show-sdk-path)" \
      "${base[@]}" -DPHUB_MEDIA_CLEARKEY=1 -isystem "$root/include" \
      "$root"/lib/lib{avformat,avcodec,avutil}.a -o "$out/device"
    xcrun nm "$out/device" | grep ' T _avformat_open_input$'
    echo 'PASS iPhoneOS arm64 static link (device execution not required)'
  fi
fi
