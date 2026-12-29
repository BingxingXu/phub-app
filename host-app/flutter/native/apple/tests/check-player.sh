#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../../.."
out=build/apple-direct
mkdir -p "$out"
python3 native/apple/suffixes.py "${JAVA_HOME:?Point JAVA_HOME at OpenJDK}/lib/security/public_suffix_list.dat" "$out/public_suffix.txt"
ffmpeg -nostdin -hide_banner -loglevel error -y -f lavfi -i testsrc2=s=960x540:r=24:d=3 \
  -c:v libx264 -preset ultrafast -crf 14 -g 24 -pix_fmt yuv420p -movflags +faststart "$out/fixture.mp4"
ffmpeg -nostdin -hide_banner -loglevel error -y -f lavfi -i sine=frequency=440:sample_rate=48000:duration=3 \
  -c:a aac -movflags +faststart "$out/fixture.m4a"
ffmpeg -nostdin -hide_banner -loglevel error -y -i "$out/fixture.mp4" -i "$out/fixture.m4a" \
  -c copy -movflags +faststart "$out/mixed.mp4"
MACOSX_DEPLOYMENT_TARGET=${MACOSX_DEPLOYMENT_TARGET:-13.0} xcrun clang++ -std=c++17 -fobjc-arc -Wall -Wextra -Werror -DPHUB_APPLE_DIRECT_PREVIEW=1 \
  -DPHUB_MAC_PINNED_HTTP=1 native/apple/*.mm native/apple/tests/PlayerFixture.mm \
  -framework Cocoa -framework AVKit -framework CoreGraphics -framework AVFoundation -framework QuartzCore -framework Network -framework CFNetwork -framework Security -framework CoreMedia -lcurl -o "$out/PlayerFixture"
"$out/PlayerFixture" "$out/fixture.mp4" "$out/fixture.m4a" "$out/mixed.mp4"
# Separate self-contained fragmented files, each with its own initialization
# and segment index. This does not exercise a DASH manifest or playlist.
ffmpeg -nostdin -hide_banner -loglevel error -y -i "$out/fixture.mp4" -c copy \
  -movflags +dash+frag_keyframe+global_sidx "$out/picture-fragmented.mp4"
ffmpeg -nostdin -hide_banner -loglevel error -y -i "$out/fixture.m4a" -c copy \
  -movflags +dash+frag_keyframe+global_sidx "$out/sound-fragmented.m4a"
"$out/PlayerFixture" "$out/picture-fragmented.mp4" "$out/sound-fragmented.m4a" "$out/mixed.mp4"
