#!/bin/bash
# Exercise the same signed Rust and llama.cpp libraries as a Lynx helper. No live UI,
# credentials, external endpoints or changes to the standalone application.
set -euo pipefail
cd "$(dirname "$0")/../.."
python3 native/distribution/review.py generate
host="${1:-build/PHub Desktop.app}/Contents"
root=$(mktemp -d build/game-agent.XXXXXX)
trap 'rm -rf "$root"' EXIT
app="$root/GameAgent.app"
base="$app/Contents"
mkdir -p "$base/MacOS" "$base/Helpers" "$base/Resources"
mkdir -p "$base/Frameworks"
cp "$host/Frameworks/"libggml*.dylib "$host/Frameworks/"libllama*.dylib \
  "$host/Frameworks/"{libPHubRig,libPHubLlama}.dylib "$base/Frameworks/"
for library in "$host/Frameworks/"libmtmd*.dylib; do
  if [[ -f "$library" ]]; then cp "$library" "$base/Frameworks/"; fi
done
cp -c "$host/Resources/rig-qw08.gguf" "$base/Resources/" ||
  cp "$host/Resources/rig-qw08.gguf" "$base/Resources/"
# Derive the offline test cases from the real game's rules. Advance its
# deterministic fixture path independently of the model's choices.
game="${PHUB_SILENT_SEVEN_DIR:-$PWD/../../../miniapps/silent-seven}"
(
  cd "$game"
  bun -e '
    import { radioRules as rules } from "./src/game/rules";
    const cases = [];
    let state = rules.reset(90573);
    while (!rules.status(state).finished) {
      const picks = {};
      for (const id of rules.status(state).actors) {
        const observation = rules.observe(state, id);
        const actions = rules.legalActions(state, id);
        const input = { observation, actions, expression: rules.expression(state, id) };
        const persona = "你是" + observation.seat.name + "，职业是" + observation.seat.role + "。";
        cases.push({ id, input, persona });
        const action = actions[0];
        picks[id] = { actionId: action.id, ...(action.lineIds ? { lineId: action.lineIds[0] } : {}) };
      }
      state = rules.step(state, picks).state;
    }
    process.stdout.write(JSON.stringify(cases));'
) > "$base/Resources/seats.json"
cat > "$base/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<plist version="1.0"><dict>
  <key>CFBundleIdentifier</key><string>com.mydeepdesign.phub.test.gameagent</string>
  <key>CFBundleExecutable</key><string>GameAgent</string>
  <key>CFBundlePackageType</key><string>APPL</string>
</dict></plist>
PLIST
xcrun clang++ -std=c++17 -O2 -fobjc-arc -Wall -Wextra -Werror -framework Foundation -framework AVFoundation \
  native/lynx/PHGameAgent.mm native/tests/GameAgent.mm -o "$base/MacOS/GameAgent"
codesign --force --sign - --entitlements macos/Runner/Release.entitlements "$app"
codesign --verify --deep --strict "$app"
"$base/MacOS/GameAgent"
