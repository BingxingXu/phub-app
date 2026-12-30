#!/bin/sh
# Supply a reviewed, unpacked FFmpeg 8.1 source tree, output dir and target.
# Builds only the three static libraries for in-process MP4 playback.
set -eu
src=$(cd "$1" && pwd)
mkdir -p "$2"
dst=$(cd "$2" && pwd)
mkdir -p "$dst/build"
cd "$dst/build"
target=$3
case "$target" in
    macos)
        # The macOS package targets Apple Silicon even on an Intel CI runner.
        set -- --arch=aarch64 --target-os=darwin --enable-cross-compile --cc=clang \
            --extra-cflags="-arch arm64 -mmacosx-version-min=12.0" \
            --extra-ldflags="-arch arm64 -mmacosx-version-min=12.0" ;;
    ios)
        set -- --arch=aarch64 --target-os=darwin --enable-cross-compile --cc="$(xcrun --sdk iphoneos -f clang)" \
            --sysroot="$(xcrun --sdk iphoneos --show-sdk-path)" --extra-cflags="-arch arm64 -miphoneos-version-min=15.0" \
            --extra-ldflags="-arch arm64 -miphoneos-version-min=15.0" ;;
    windows)
        set -- --arch=x86_64 --target-os=win64 --toolchain=msvc --disable-stripping ;;
    android)
        host=linux-x86_64
        if [ "$(uname -s)" = Darwin ]; then host=darwin-x86_64; fi
        tc="${ANDROID_NDK_HOME:?Set NDK root}/toolchains/llvm/prebuilt/$host/bin"
        set -- --arch=aarch64 --target-os=android --enable-cross-compile --cc="$tc/aarch64-linux-android24-clang" \
            --ar="$tc/llvm-ar" --ranlib="$tc/llvm-ranlib" --nm="$tc/llvm-nm" --strip="$tc/llvm-strip" ;;
    *) echo 'expected macos | ios | android | windows' >&2; exit 2 ;;
esac
# Android already uses Media3 for HLS. The other targets transmux each
# authorized transport segment in memory, with FFmpeg networking disabled.
if [ "$target" != android ]; then
    set -- --enable-demuxer=mpegts,aac --enable-parser=h264,aac --enable-decoder=aac --enable-bsf=aac_adtstoasc "$@"
fi
"$src/configure" --prefix="$dst" --disable-everything --disable-autodetect --disable-doc \
    --disable-network --disable-programs --disable-shared --enable-pic --enable-static \
    --disable-avfilter --disable-avdevice --disable-swscale --disable-swresample --disable-debug \
    --disable-iconv --disable-asm --enable-small --enable-muxer=mp4 --enable-demuxer=mov \
    --disable-videotoolbox --disable-audiotoolbox --disable-securetransport --disable-protocols "$@"
set -- -j "${JOBS:-4}" install-libs install-headers
if [ "$target" = windows ]; then
    # The MOV muxer already builds cbs_apv.o. Register it in the format
    # table: an empty cbs_type_table crashes MSVC 19.44 (C1001).
    set -- --eval='libavformat/cbs.o: CPPFLAGS += -DCBS_APV=1' "$@"
fi
make "$@"
