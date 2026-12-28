#!/bin/bash
set -euo pipefail
archive=${1:?Rig archive required}
output=${2:?Rig library path required}
xcrun clang++ -arch arm64 -dynamiclib -framework Foundation -framework Security \
  -Wl,-dead_strip,-u,_phub_rig_coach,-exported_symbol,_phub_rig_coach,-u,_phub_rig_run,-exported_symbol,_phub_rig_run \
  -install_name @rpath/libPHubRig.dylib "$archive" -o "$output"
codesign --force --sign "${PHUB_SIGN_IDENTITY:--}" "$output"
