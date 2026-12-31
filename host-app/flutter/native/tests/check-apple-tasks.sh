#!/bin/bash
# Offline Swift → signed Rust service and native Godot permission boundary.
set -euo pipefail
cd "$(dirname "$0")/../.."
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT
bash ../native/rig-runtime/agent-dylib.sh \
  "${PHUB_RIG_LIB:-../native/rig-runtime/target/debug/libphub_rig_runtime.a}" "$temp/libPHubRig.dylib"
xcrun clang++ -std=c++17 -fobjc-arc -Wall -Wextra -Werror -framework Foundation \
  native/godot/RigPageTests.mm -o "$temp/page"
"$temp/page"
python3 -B - "$temp" <<'PYTHON'
import runpy,sys
from pathlib import Path
review = runpy.run_path('native/distribution/review.py')
for file, text in review['generated'](review['load'](review['default_review']())):
    if file.name == 'Catalog.swift':
        (Path(sys.argv[1])/file.name).write_text(text)
PYTHON
xcrun swiftc -D PHUB_TASK_TEST -swift-version 5 -parse-as-library -module-cache-path "$temp/cache" \
  native/distribution/ReviewedApp.swift "$temp/Catalog.swift" native/tests/MacTaskTests.swift \
  macos/Runner/{MacAccount,MacDevices,MacCoachChannel,MacLiveCoach,MacRig,MacReplays,MacConversations,AppleVideos,VideoPreparation,PublicMarket,HostScanner,MacMarket}.swift \
  ../plugins/phub_media/apple/*.swift -o "$temp/test"
HOME="$temp" CFFIXED_USER_HOME="$temp" "$temp/test"
