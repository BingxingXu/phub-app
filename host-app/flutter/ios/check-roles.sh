#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
python3 ../native/distribution/review.py generate
out=.generated/roles
mkdir -p "$out"
xcrun --sdk macosx swiftc -parse-as-library -warnings-as-errors -module-cache-path "$out/cache" \
  ../native/distribution/{ReviewedApp,generated/Catalog}.swift ../macos/Runner/MacConversations.swift Runner/DeviceBusiness.swift RunnerTests/GuestRolesSmoke.swift \
  -o "$out/GuestRolesSmoke"
"$out/GuestRolesSmoke"
