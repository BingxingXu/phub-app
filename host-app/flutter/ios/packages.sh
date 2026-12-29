#!/bin/bash
# Staging takes only project fixtures and previously verified device frameworks.
set -euo pipefail
cd "$(dirname "$0")"
bundle=${1:?app bundle directory required}
export PATH="$PATH:$HOME/.bun/bin:/opt/homebrew/bin:/usr/local/bin"
python3 -B ../native/distribution/review.py package-ios "$bundle"
# Remove legacy device files from reused build products.
rm -f "$bundle/device-service.json" "$bundle/device-defines.json"
if [[ -f .generated/Lynx.xcconfig ]]; then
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
