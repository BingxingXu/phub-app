#!/usr/bin/env bash
# Cross-link the Windows x64 native smoke test with a reviewed local FFmpeg
# source tree. No downloads, runtime deployment, Flutter or Lynx SDK required.
# On macOS from host-app/flutter/windows, with Zig 0.13.0 and Xcode:
#   export JSON_INCLUDE="$PWD/.cache/include" PHUB_DISTRIBUTION_DIR=/path/to/review
#   bash helpers/media/tests/cross-ffmpeg.sh /path/to/ffmpeg-8.1.1 "$(mktemp -d)"
# The portable C path disables FFmpeg's CPU-specific assembly. Inspect actual
# COFF members to verify the target rather than assuming the host architecture.
set -euo pipefail
windows=$(cd "$(dirname "$0")/../../.." && pwd -P)
src=$(cd "${1:?Supply a reviewed FFmpeg 8.1.1 source directory}" && pwd -P)
mkdir -p "${2:?Supply a separate scratch directory}"
out=$(cd "$2" && pwd -P)
case "$out/" in "$src/"*) echo "Use an out-of-tree build directory" >&2; exit 2;; esac
[[ $(cat "$src/RELEASE") == 8.1.1 ]]
: "${JSON_INCLUDE:?Set JSON_INCLUDE to the local nlohmann JSON include directory}"
: "${PHUB_DISTRIBUTION_DIR:?Provide an absolute local reviewed distribution directory}"
export ZIG="${ZIG:-$windows/.cache/zig/ziglang/zig}"
export ZIG_LOCAL_CACHE_DIR="${ZIG_LOCAL_CACHE_DIR:-$out/zig-local}"
export ZIG_GLOBAL_CACHE_DIR="${ZIG_GLOBAL_CACHE_DIR:-$out/zig-global}"
export LC_ALL=C
nm=${LLVM_NM:-$(xcrun -f llvm-nm)}
objdump=${LLVM_OBJDUMP:-$(xcrun -f llvm-objdump)}
sdk="$out/sdk"
mkdir -p "$out/build" "$out/tools" "$out/smoke"
cat > "$out/tools/win-cc" <<'EOF'
#!/usr/bin/env bash
# configure unconditionally adds GNU ld entry point and image base options
# to MinGW executable probes. Zig uses its own PE linker defaults.
args=()
for arg; do
  case "$arg" in
    -Wl,--pic-executable,-e,mainCRTStartup|-Wl,--image-base,0x140000000) continue;;
  esac
  args+=("$arg")
done
exec "$ZIG" cc -target x86_64-windows-gnu "${args[@]}"
EOF
for tool in ar ranlib; do
  printf '#!/bin/sh\nexec "$ZIG" %s "$@"\n' "$tool" > "$out/tools/win-$tool"
done
chmod +x "$out/tools"/win-{cc,ar,ranlib}
export PATH="$out/tools:$PATH"
cd "$out/build"
"$src/configure" --prefix="$sdk" --enable-cross-compile --arch=x86_64 --target-os=mingw32 \
  --cc=win-cc --ar=win-ar --ranlib=win-ranlib --nm="$nm" --disable-stripping \
  --disable-everything --disable-autodetect --disable-doc --disable-network --disable-programs \
  --disable-shared --enable-static --disable-avfilter --disable-avdevice --disable-swscale \
  --disable-swresample --disable-debug --disable-iconv --disable-asm --enable-small \
  --enable-muxer=mp4 --enable-demuxer=mov --disable-protocols
grep -qx '#define CONFIG_NETWORK 0' config.h
grep -qx '#define CONFIG_SHARED 0' config.h
grep -qx '#define CONFIG_STATIC 1' config.h
grep -qx '#define CONFIG_MOV_DEMUXER 1' config_components.h
grep -qx '#define CONFIG_MP4_MUXER 1' config_components.h
if grep -E '^#define CONFIG_.*_(PROTOCOL|ENCODER|DECODER) 1$' config_components.h; then
  echo "Unexpected protocol or codec component" >&2
  exit 1
fi
make -j "${JOBS:-4}" install-libs install-headers
for library in avformat avcodec avutil; do
  "$objdump" -f "$sdk/lib/lib$library.a" > "$out/smoke/$library.txt"
  awk '/file format/ { if ($NF!="coff-x86-64") exit 1; ++n }
       END { if (!n) exit 1; print n, "x64 COFF objects", FILENAME }' "$out/smoke/$library.txt"
done
cd "$windows"
python3 -B helpers/review.py "$out/smoke"
win=(-target x86_64-windows-gnu -U_WIN32_WINNT -D_WIN32_WINNT=0x0A00 -DNOMINMAX -DUNICODE -D_UNICODE)
objects=()
for source in policy bridge http player registration native_smoke; do
  object="$out/smoke/$source.obj"
  "$ZIG" c++ "${win[@]}" -std=c++17 -Wall -Wextra -Werror -Wno-unused-parameter \
    -DPHUB_MEDIA_CLEARKEY=1 -I"$out/smoke" -isystem "$JSON_INCLUDE" -isystem "$sdk/include" \
    -c "helpers/media/$source.cpp" -o "$object"
  objects+=("$object")
done
"$nm" --undefined-only "$out/smoke/registration.obj" > "$out/smoke/registration.txt"
grep -q ' U avformat_open_input$' "$out/smoke/registration.txt"
grep -q ' U avformat_write_header$' "$out/smoke/registration.txt"
exe="$out/smoke/media_native_clearkey.exe"
"$ZIG" c++ "${win[@]}" "${objects[@]}" "$sdk/lib"/lib{avformat,avcodec,avutil}.a \
  -lwinhttp -lcrypt32 -lbcrypt -lws2_32 -ladvapi32 -luser32 -lole32 -luuid \
  -lgdi32 -lmf -levr -lcomctl32 -lmfplat -lmfplay -lmfuuid -o "$exe"
"$objdump" -p "$exe" > "$out/smoke/imports.txt"
grep 'file format coff-x86-64' "$out/smoke/imports.txt"
grep -q 'PE32+' "$out/smoke/imports.txt"
grep -qi 'DLL Name: MFPlay.dll' "$out/smoke/imports.txt"
grep -aq 'clearKey' "$exe"
grep -aq 'decryption_keys' "$exe"
if grep -Ei 'DLL Name:.*(avformat|avutil|avcodec)' "$out/smoke/imports.txt"; then
  echo "Unexpected dynamic FFmpeg dependency" >&2
  exit 1
fi
echo "Windows x64 ClearKey smoke linked (not executed): $exe"
