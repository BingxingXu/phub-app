#!/usr/bin/env bash
# Usage: ANDROID_SERIAL=... bash measure.sh lynx|web|godot [native|flutter|avatar|native-only]
set -eu
: "${ANDROID_SERIAL:?Select the test device first}"
pkg=com.mydeepdesign.phub.community.overlay.minigametest
case "${1:-}" in
  lynx) activity=LynxSlot0; process=miniapp0 ;;
  web) activity=WebGameSlot0; process=miniapp0 ;;
  godot) activity=GodotGameActivity; process=godot ;;
  *) exit 2 ;;
esac
case "${2:-flutter}" in
  flutter) modes="base static avatar" ;;
  avatar) modes="avatar" ;;
  native-only) modes="native" ;;
  native) modes="base native hybrid" ;;
  *) exit 2 ;;
esac
check_focus() {
  adb shell dumpsys window | grep 'mCurrentFocus=' | grep -F "$pkg/com.mydeepdesign.phub.$activity" >/dev/null
}
command_probe() {
  check_focus || { echo 'Probe lost focus'; exit 1; }
  adb shell am broadcast -a dev.phub.overlay.TEST -p "$pkg" --es mode "$1" >/dev/null
}
adb shell am force-stop "$pkg"
adb shell am start -W -n "$pkg/com.mydeepdesign.phub.ProbeLauncher" --es runtime "$1"
sleep 5
check_focus
pid=$(adb shell pidof "$pkg:$process" | tr -d '\r')
test -n "$pid"
echo "$1 pid=$pid"
if [[ "$1" = godot ]]; then
  layer=$(adb shell dumpsys SurfaceFlinger --list | grep -F "$pkg/com.mydeepdesign.phub.GodotGameActivity](BLAST)" | grep SurfaceView | sed -E 's/^RequestedLayerState\{//;s/(#[0-9]+).*/\1/' | head -1)
fi
for mode in $modes; do
  echo "mode=$mode"
  if [[ "$mode" != base ]]; then command_probe "$mode"; fi
  sleep 4
  for sample in 1 2; do
    command_probe measure
    sleep 7
    if [[ -n "${layer:-}" ]]; then
      adb shell "dumpsys SurfaceFlinger --latency '$layer'" | awk '
        NF==3 && $2>0 && $2<9e18 {
          if(first==0) first=$2
          if(last && $2-last>25000000) slow++
          last=$2
          n++
        }
        END { if(n>1 && last>first) printf "surface n=%d fps=%.2f over25ms=%d\n",n,(n-1)*1e9/(last-first),slow }'
    fi
    adb shell dumpsys meminfo "$pid" | grep -E 'TOTAL PSS:|^ +Graphics:|^ +Private Other:|^ +Native Heap:|^ +Code:'
    adb shell logcat -d --pid="$pid" -s PHOverlay:I | awk '
      /nativeFrames=/ { native = $0 }
      /flutterFrames=/ { flutter = $0 }
      /meter ms=/ { meter = $0 }
      END { if (native) print native; if (flutter) print flutter; print meter }'
  done
  if [[ -n "${PROBE_RESULTS:-}" && "$mode" != base && "$mode" != static ]]; then
    check_focus
    adb exec-out screencap -p > "$PROBE_RESULTS/$1-$mode.png"
  fi
done
command_probe touch
sleep 1
adb shell logcat -d --pid="$pid" -s PHOverlay:I | grep -E 'target |touch |dart avatar|firstFrame|ready ms=|native='
