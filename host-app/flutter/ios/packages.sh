#!/bin/bash
# Staging takes only project fixtures and previously verified device frameworks.
set -euo pipefail
cd "$(dirname "$0")"
bundle=${1:?app bundle directory required}
export PATH="$PATH:$HOME/.bun/bin:/opt/homebrew/bin:/usr/local/bin"
if [[ ${PHUB_MEDIA_CLEARKEY:-1} == 1 ]]; then
  root=${PHUB_MEDIA_FFMPEG_ROOT:-"$PWD/../build/mp4-ios"}
  if [[ "$root" == "$PWD/../build/mp4-ios" || "$root" == "$(cd .. && pwd)/build/mp4-ios" ]]; then
    bash ../../plugins/phub_media/native/prepare.sh ios "$root"
  fi
  if [[ -f "$root/FFmpeg-LGPL-2.1.txt" ]]; then cp "$root/FFmpeg-LGPL-2.1.txt" "$bundle/"; fi
fi
python3 -B ../native/distribution/review.py package-ios "$bundle"
runtime="$bundle/Frameworks/PHubGodot.framework"
if [[ ${PHUB_IOS_GODOT_NATIVE:-0} == 1 && -f "$bundle/PHubOrbit/version" ]]; then
  bash build-godot.sh "$bundle/Frameworks"
elif [[ -d "$runtime" ]]; then
  # Remove only this build phase’s outputs from a previously enabled product.
  [[ ! -L "$bundle/Frameworks" && ! -L "$runtime" && ! -L "$runtime/_CodeSignature" ]]
  rm -f "$runtime/PHubGodot" "$runtime/Info.plist" "$runtime/_CodeSignature/CodeResources"
  if [[ -d "$runtime/_CodeSignature" ]]; then rmdir "$runtime/_CodeSignature"; fi
  rmdir "$runtime"
fi
# Remove legacy device files from reused build products.
rm -f "$bundle/device-service.json" "$bundle/device-defines.json"
if [[ -f .generated/Lynx.xcconfig ]]; then
  if [[ ! -s ../build/apple-direct/public_suffix.txt ]]; then
    mkdir -p ../build/apple-direct
    java_home=${JAVA_HOME:-$(/usr/libexec/java_home)}
    python3 ../native/apple/suffixes.py "$java_home/lib/security/public_suffix_list.dat" ../build/apple-direct/public_suffix.txt
  fi
  cp ../build/apple-direct/public_suffix.txt "$bundle/"
  mkdir -p "$bundle/LynxResources.bundle"
  cp .generated/LynxResources.bundle/* "$bundle/LynxResources.bundle/"
  for name in Lynx LynxBase LynxServiceAPI PrimJS; do
    src=".generated/Frameworks/$name.framework"
    test -s "$src/$name"
    if file "$src/$name" | grep -q 'dynamically linked'; then
      target="$bundle/Frameworks/$name.framework"
      mkdir -p "$target"
      rsync -a --exclude Headers --exclude Modules "$src/" "$target/"
      if [[ -n "${EXPANDED_CODE_SIGN_IDENTITY:-}" && "${CODE_SIGNING_ALLOWED:-YES}" == YES ]]; then
        codesign --force --sign "$EXPANDED_CODE_SIGN_IDENTITY" "$target"
      fi
    fi
  done
fi

if [[ ${PHUB_SHERPA:-NO} == YES ]]; then
  src="${PHUB_SHERPA_ROOT:?set PHUB_SHERPA_ROOT}/ios-arm64/SherpaOnnxC.framework"
  target="$bundle/Frameworks/SherpaOnnxC.framework"
  mkdir -p "$target"
  rsync -a --exclude Headers --exclude Modules --exclude _CodeSignature "$src/" "$target/"
  cp "$PHUB_SHERPA_ROOT/Sherpa-ONNX-LICENSE.txt" "$bundle/"
  if [[ -n ${EXPANDED_CODE_SIGN_IDENTITY:-} && ${CODE_SIGNING_ALLOWED:-YES} == YES ]]; then
    codesign --force --sign "$EXPANDED_CODE_SIGN_IDENTITY" "$target"
  fi
fi
