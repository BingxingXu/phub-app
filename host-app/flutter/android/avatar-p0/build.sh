#!/bin/bash
# Run on the Android build host from host-app/flutter/android, after preparing community assets.
set -euo pipefail
bash avatar/prepare.sh
./gradlew --offline --max-workers=1 --no-daemon -Pkotlin.compiler.execution.strategy=in-process -PavatarP0=true \
  :app:assembleCommunityDebug :app:assembleCommunityDebugAndroidTest
