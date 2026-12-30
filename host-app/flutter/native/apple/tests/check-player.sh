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
for size in low:320x180 high:640x360; do
  ffmpeg -nostdin -hide_banner -loglevel error -y -f lavfi -i "testsrc2=s=${size#*:}:r=24:d=4" \
    -c:v libx264 -preset ultrafast -g 48 -pix_fmt yuv420p -hls_time 2 -hls_segment_type fmp4 \
    -hls_fmp4_init_filename "${size%:*}-init.mp4" "$out/${size%:*}.m3u8"
done
ffmpeg -nostdin -loglevel error -y -f lavfi -i sine=frequency=550:sample_rate=48000:duration=4 \
  -c:a aac -hls_time 2 -hls_segment_type fmp4 -hls_fmp4_init_filename sound-init.mp4 "$out/sound.m3u8"
cat >"$out/pair.m3u8" <<'PLAYLIST'
#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="lang",NAME="Other",URI="missing.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="lang",NAME="Main",DEFAULT=YES,URI="sound.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=320x180,AUDIO="lang"
low.m3u8
PLAYLIST
media=()
if [[ -n ${PHUB_MEDIA_FFMPEG_ROOT:-} ]]; then
  ffmpeg -nostdin -loglevel error -y -f lavfi -i sine=frequency=330:sample_rate=48000:duration=4 \
    -c:a aac -f segment -segment_format adts -segment_time 2 -segment_list "$out/adts.m3u8" "$out/tone%d.aac"
  sed 's/sound.m3u8/adts.m3u8/g; s/low.m3u8/encrypted.m3u8/g' "$out/pair.m3u8" >"$out/combined.m3u8"
  for i in 0 1; do
    key=$(openssl rand -hex 16)
    printf '%s' "$key" | xxd -r -p >"$out/key$i"
    openssl enc -aes-128-cbc -K "$key" -iv "$(printf '%032x' $((i+5)))" \
      -in "$out/low$i.m4s" -out "$out/frag$i"
  done
  cat "$out/frag0" "$out/frag1" >"$out/packed"
  cat >"$out/encrypted.m3u8" <<PLAYLIST
#EXTM3U
#EXT-X-MEDIA-SEQUENCE:5
#EXT-X-MAP:URI="low-init.mp4"
#EXT-X-KEY:METHOD=AES-128,URI="key0"
#EXTINF:2,
#EXT-X-BYTERANGE:$(stat -f%z "$out/frag0")@0
packed
#EXT-X-KEY:METHOD=AES-128,URI="key1",IV=0x6
#EXTINF:2,
#EXT-X-BYTERANGE:$(stat -f%z "$out/frag1")
packed
#EXT-X-ENDLIST
PLAYLIST
  root="$PHUB_MEDIA_FFMPEG_ROOT"
  media=(-DPHUB_MEDIA_CLEARKEY=1 -isystem "$root/include" "$root"/lib/lib{avformat,avcodec,avutil}.a)
  ffmpeg -nostdin -hide_banner -loglevel error -y -f lavfi -i testsrc2=s=640x360:r=24:d=4 \
    -f lavfi -i sine=frequency=440:sample_rate=48000:duration=4 -c:v libx264 -preset ultrafast \
    -c:a aac -g 48 -pix_fmt yuv420p -hls_time 2 -hls_segment_type mpegts "$out/high.m3u8"
fi
# Use different sequence numbers for each leg of one live presentation.
for track in low:40 high:100 sound:87; do
  sed -e '/^#EXT-X-ENDLIST/d' -e "s/^#EXT-X-MEDIA-SEQUENCE:.*/#EXT-X-MEDIA-SEQUENCE:${track#*:}/" \
    "$out/${track%:*}.m3u8" >"$out/live-${track%:*}.m3u8"
done
cat >"$out/multilive.m3u8" <<'PLAYLIST'
#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="lang",NAME="Main",DEFAULT=YES,URI="live-sound.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=320x180,AUDIO="lang"
live-low.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=640x360,AUDIO="lang"
live-high.m3u8
PLAYLIST
MACOSX_DEPLOYMENT_TARGET=${MACOSX_DEPLOYMENT_TARGET:-13.0} xcrun clang++ -std=c++17 -fobjc-arc -Wall -Wextra -Werror -DPHUB_APPLE_DIRECT_PREVIEW=1 \
  -DPHUB_MAC_PINNED_HTTP=1 native/apple/*.mm native/apple/tests/PlayerFixture.mm ${media[@]+"${media[@]}"} \
  -framework Cocoa -framework AVKit -framework CoreGraphics -framework AVFoundation -framework QuartzCore -framework Network -framework CFNetwork -framework Security -framework CoreMedia -lcurl -o "$out/PlayerFixture"
"$out/PlayerFixture" "$out/fixture.mp4" "$out/fixture.m4a" "$out/mixed.mp4"
# Separate self-contained fragmented files, each with its own initialization
# and segment index. This does not exercise a DASH manifest or playlist.
ffmpeg -nostdin -hide_banner -loglevel error -y -i "$out/fixture.mp4" -c copy \
  -movflags +dash+frag_keyframe+global_sidx "$out/picture-fragmented.mp4"
ffmpeg -nostdin -hide_banner -loglevel error -y -i "$out/fixture.m4a" -c copy \
  -movflags +dash+frag_keyframe+global_sidx "$out/sound-fragmented.m4a"
"$out/PlayerFixture" "$out/picture-fragmented.mp4" "$out/sound-fragmented.m4a" "$out/mixed.mp4"
