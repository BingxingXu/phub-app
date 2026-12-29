#!/bin/bash
# Explicit staging only. The app never downloads executable code or fetches a model at build time.
set -euo pipefail
root=${1:?pass an empty absolute output directory}
[[ "$root" == /* && ! -e "$root" ]] || { echo 'Use a new, absolute directory' >&2; exit 1; }
mkdir -p "$(dirname "$root")"
stage=$(mktemp -d "$(dirname "$root")/sherpa-stage.XXXXXXXX")
trap 'rm -rf "$stage"' EXIT
cd "$stage"
archive=sherpa-onnx-v2.0.3-osx-arm64-static-lib.tar.bz2
curl --fail --silent --show-error --location --retry 2 "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/$archive" -o mac.tar.bz2
curl --fail --silent --show-error --location --retry 2 https://pub.dev/api/archives/sherpa_onnx_ios-2.0.3.tar.gz -o ios.tar.gz
shasum -a 256 -c <<'HASH'
c86468ad8f79b679550f0865cc1a67747f58b8cc8780623ed7d8367fd4b541a3  mac.tar.bz2
436eada1a4ecff5ab8b45f75379177106c4175eb422c96722ac9983a4504b823  ios.tar.gz
HASH
mkdir ios sdk
tar -xjf mac.tar.bz2 --strip-components 1 -C sdk
tar -xzf ios.tar.gz -C ios LICENSE ios/sherpa_onnx_ios/SherpaOnnxC.xcframework/ios-arm64
mv ios/ios/sherpa_onnx_ios/SherpaOnnxC.xcframework/ios-arm64 sdk/
cp -R sdk/ios-arm64/SherpaOnnxC.framework/Headers sdk/include
cp ios/LICENSE sdk/Sherpa-ONNX-LICENSE.txt
mv sdk "$root"
