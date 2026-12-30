#!/usr/bin/env bash
# Sourced from the Flutter directory by both macOS runners.
movie_flags=()
if [[ ${PHUB_MEDIA_CLEARKEY:-1} == 1 ]]; then
  media_root="${PHUB_MEDIA_FFMPEG_ROOT:-$PWD/build/mp4-macos}"
  if [[ -z "${PHUB_MEDIA_FFMPEG_ROOT:-}" ]]; then
    bash ../plugins/phub_media/native/prepare.sh macos "$media_root"
  fi
  movie_flags=(-DPHUB_MEDIA_CLEARKEY=1 -isystem "$media_root/include" "$media_root/lib/libavformat.a"
               "$media_root/lib/libavcodec.a" "$media_root/lib/libavutil.a")
fi
