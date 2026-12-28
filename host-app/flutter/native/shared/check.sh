#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
python3 native/distribution/review.py generate
python3 native/phaser/fixture.py --embed
xcrun clang++ -std=c++17 -Wall -Werror -I../native/phaser-runtime/include -Ibuild/native \
  native/shared/{phub_stars,StarsTest}.cpp ../native/phaser-runtime/out/macos-arm64/libphub_phaser.a \
  -framework Cocoa -framework IOSurface -framework CoreText -framework CoreGraphics \
  -framework CoreServices -framework Metal -framework QuartzCore -framework OpenGL \
  -o build/native/StarsTest
build/native/StarsTest phaser-stars
