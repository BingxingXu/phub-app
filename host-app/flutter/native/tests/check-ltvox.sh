#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
root=android/app/src/main/cpp/ltvox
mkdir -p build/voice
"${CXX:-c++}" -std=c++17 -O3 -fwrapv -fno-strict-aliasing -fno-delete-null-pointer-checks \
  -DCH8_C3_TILES -DCH8_RING -DCH8_MAX_PHONES=256 -DCH8_DMA_FRAMES=1 -DCH16_MORE \
  native/tests/LtVoxTest.cpp native/voice/speech.cpp "$root"/engine/{live8,stream8,text8}.cpp \
  -o build/voice/LtVoxTest
build/voice/LtVoxTest "$root/models"
