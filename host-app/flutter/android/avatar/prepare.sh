#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p build/assets/licenses/ayatsuri
cd build
sdk=ayatsuri2d-sdk-0.6.6-android-arm64
if [[ ! -f sdk.tar.gz ]]; then
    curl -fsSL "https://github.com/Ayatsuri2D/ayatsuri_2d/releases/download/v0.6.6/$sdk.tar.gz" -o sdk.tar.gz.part
    mv sdk.tar.gz.part sdk.tar.gz
fi
echo '1f7feb404fc7c932b02e3191628ca400b647c1d683971f09bf25a4dcf6a257eb  sdk.tar.gz' | shasum -a 256 -c -
tar -xzf sdk.tar.gz
cp "$sdk"/{THIRD-PARTY.md,LICENSE,LICENSE-MIT} assets/licenses/ayatsuri/
mkdir -p jniLibs/arm64-v8a
cp "$sdk/lib/libayatsuri_capi.so" jniLibs/arm64-v8a/
