#!/usr/bin/env bash
# One isolated build per target. Keep SDK downloads out of source control.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
target=${1:?target required}
mkdir -p "${2:?output required}"
dest=$(cd "$2" && pwd)
cd "$dest"
version=8.1.1
sha=b6863adde98898f42602017462871b5f6333e65aec803fdd7a6308639c52edf3
stamp="$target-$sha-$(cksum < "$here/build-mp4.sh" | awk '{print $1}')"
ready() {
  test -s include/libavformat/avformat.h || return 1
  for name in avformat avcodec avutil; do
    if [[ $target == windows ]]; then
      test -s "lib/$name.lib" || return 1
    else
      test -s "lib/lib$name.a" || return 1
    fi
  done
}
if [[ -f .phub-sdk && $(cat .phub-sdk) == "$stamp" ]] && ready; then exit 0; fi
archive="ffmpeg-$version.tar.xz"
checksum() {
  if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | awk '{print $1}'
}
if [[ ! -f "$archive" || $(checksum "$archive") != "$sha" ]]; then
  curl --fail --location --retry 3 --proto '=https' "https://ffmpeg.org/releases/$archive" -o "$archive.part"
  [[ $(checksum "$archive.part") == "$sha" ]] || { echo "Invalid FFmpeg source digest" >&2; exit 1; }
  mv "$archive.part" "$archive"
fi
tar -xJf "$archive"
bash "$here/build-mp4.sh" "$dest/ffmpeg-$version" "$dest" "$target"
ready || { echo "FFmpeg static SDK incomplete" >&2; exit 1; }
cp "ffmpeg-$version/COPYING.LGPLv2.1" FFmpeg-LGPL-2.1.txt
printf '%s\n' "$stamp" > .phub-sdk
