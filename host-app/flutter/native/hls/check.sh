#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
sdk=${PHUB_FFMPEG_ROOT:-build/mp4-macos}
mkdir -p build
c++ -std=c++17 -Wall -Wextra -Werror -DPHUB_MEDIA_CLEARKEY=1 -isystem "$sdk/include" native/hls/stream_test.cpp \
  -L"$sdk/lib" -lavformat -lavcodec -lavutil -o build/hls-test
build/hls-test android/app/src/androidTest/assets/video-test build
for format in fmp4 mpegts; do
  ffmpeg -v error -xerror -i "build/$format-hls.mp4" -map 0:v -map 0:a -f null -
  ffmpeg -y -v error -xerror -ss 3 -i "build/$format-hls.mp4" -frames:v 1 -f rawvideo "build/$format-seek.raw"
  test -s "build/$format-seek.raw"
done
