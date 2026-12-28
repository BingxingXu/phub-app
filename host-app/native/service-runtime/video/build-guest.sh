#!/usr/bin/env bash
# Build once on a machine with Emscripten, then use the same guest for all targets.
set -euo pipefail
cd "$(dirname "$0")"
bash ../fetch-quickjs.sh
src=../.quickjs/quickjs-2026-06-04
python3 bootstrap.py > bootstrap.inc
emcc -O2 -fno-strict-aliasing -fwrapv -I"$src" -D_GNU_SOURCE -DCONFIG_VERSION='"2026-06-04"' \
  guest.c "$src"/{quickjs,cutils,dtoa,libregexp,libunicode}.c \
  --no-entry -sSTANDALONE_WASM=1 -sFILESYSTEM=0 -sALLOW_MEMORY_GROWTH=0 \
  -sSTACK_SIZE=524288 -sINITIAL_MEMORY=20971520 -sMALLOC=emmalloc \
  -sEXPORTED_FUNCTIONS='["_hook_buffer","_hook_load","_hook_sample","_service_load","_service_step"]' -o guest.wasm
