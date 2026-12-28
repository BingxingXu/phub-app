#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p .generated
xcrun --sdk macosx clang++ -std=c++17 -Wall -Wextra -Werror -fobjc-arc -fblocks \
  -DPHUB_RIG_IOS=1 -framework Foundation -framework Security -framework SystemConfiguration \
  Runner/PHRig.mm RunnerTests/RigSmoke.mm ../../native/rig-runtime/out/libphub_rig_runtime.a -o .generated/RigSmoke
.generated/RigSmoke
echo "Rig native callback and cancellation passed on macOS"
