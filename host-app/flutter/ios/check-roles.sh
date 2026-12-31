#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
python3 ../native/distribution/review.py generate
out=.generated/roles
mkdir -p "$out"
source ../native/tests/role-runtime.sh
bash "$role_runtime/agent-dylib.sh" "$role_archive" "$out/libPHubRig.dylib"
xcrun --sdk macosx swiftc -D PHUB_TASK_TEST -parse-as-library -warnings-as-errors -module-cache-path "$out/cache" \
  ../native/distribution/{ReviewedApp,generated/Catalog}.swift ../macos/Runner/{MacAccount,MacConversations}.swift Runner/DeviceBusiness.swift RunnerTests/GuestRolesSmoke.swift \
  -o "$out/GuestRolesSmoke"
"$out/GuestRolesSmoke"
