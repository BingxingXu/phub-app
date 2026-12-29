#!/bin/sh
# Local test patterns only. These public test values are not credentials.
set -eu
mkdir -p "$1"
ffmpeg -nostdin -loglevel error -y -f lavfi -i testsrc2=size=160x96:rate=10 \
  -f lavfi -i sine=frequency=732:sample_rate=48000 -t 2 -c:v libx264 -g 10 -bf 0 \
  -pix_fmt yuv420p -c:a aac -movflags +faststart "$1/plain.mp4"
ffmpeg -nostdin -loglevel error -y -i "$1/plain.mp4" -c copy \
  -encryption_scheme cenc-aes-ctr -encryption_kid 00112233445566778899aabbccddeeff \
  -encryption_key 0123456789abcdef0123456789abcdef "$1/licensed.mp4"
