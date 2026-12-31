#!/bin/bash
set -euo pipefail
archive=${1:?Rig archive required}
output=${2:?Rig library path required}
xcrun clang++ -arch arm64 -dynamiclib -framework Foundation -framework Security \
  -Wl,-dead_strip,-u,_phub_game_run,-exported_symbol,_phub_game_run,-u,_phub_rig_coach,-exported_symbol,_phub_rig_coach,-u,_phub_rig_run,-exported_symbol,_phub_rig_run \
  -Wl,-u,_phub_model_verify,-exported_symbol,_phub_model_verify,-u,_phub_video_output,-exported_symbol,_phub_video_output,-u,_phub_task_call,-exported_symbol,_phub_task_call,-u,_phub_task_free,-exported_symbol,_phub_task_free \
  -Wl,-u,_phub_provider,-exported_symbol,_phub_provider \
  -Wl,-u,_phub_godot_init,-exported_symbol,_phub_godot_init,-u,_phub_godot_read,-exported_symbol,_phub_godot_read,-u,_phub_godot_write,-exported_symbol,_phub_godot_write,-u,_phub_godot_free,-exported_symbol,_phub_godot_free,-u,_phub_godot_open,-exported_symbol,_phub_godot_open \
  -install_name @rpath/libPHubRig.dylib "$archive" -o "$output"
for symbol in phub_provider phub_task_call phub_task_free phub_model_verify phub_video_output; do
  xcrun nm -gU "$output" | grep -E " _$symbol$"
done
codesign --force --sign "${PHUB_SIGN_IDENTITY:--}" "$output"
