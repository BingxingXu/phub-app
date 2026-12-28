#!/bin/bash
# Only synthetic audio, in-memory transport and a reserved .invalid origin.
set -euo pipefail
cd "$(dirname "$0")/../.."
mkdir -p build
bash ../native/rig-runtime/agent-dylib.sh "${PHUB_RIG_LIB:-../native/rig-runtime/out/libphub_rig_runtime.a}" build/libPHubRig.dylib
swiftc -D PHUB_COACH_TEST -swift-version 5 -module-cache-path build/ModuleCache \
  macos/Runner/MacAccount.swift macos/Runner/MacLiveCoach.swift \
  native/tests/MacLiveCoachTests.swift -o build/MacLiveCoachTests
build/MacLiveCoachTests
