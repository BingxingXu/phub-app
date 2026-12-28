"""Collect or replay SurfaceFlinger present times for a foreground Phaser game."""
import argparse
import gzip
import json
from pathlib import Path
import shlex
import statistics
import subprocess


def capture(adb, samples, package):
    layers = subprocess.check_output([*adb, "shell", "dumpsys SurfaceFlinger --list"], text=True)
    targets = [line.removeprefix("RequestedLayerState{").split(" parentId=")[0]
               for line in layers.splitlines()
               if f"SurfaceView[{package}/" in line and "(BLAST)" in line]
    if len(targets) != 1:
        raise SystemExit(f"Expected one active game SurfaceView, got {targets}")
    # Keep one shell session and poll before the ~127-entry history rolls over at 60 Hz.
    command = (f"for i in $(seq 1 {samples}); do sleep 1; "
               f"dumpsys SurfaceFlinger --latency {shlex.quote(targets[0])}; done")
    return subprocess.check_output([*adb, "shell", command], text=True)


def summarize(raw):
    # The middle column is actual present time. Ignore missing and pending fences.
    previous = set()
    all_times = set()
    for block in raw.strip().split("\n\n"):
        stamps = {int(fields[1]) for fields in map(str.split, block.splitlines())
                  if len(fields) == 3 and fields[1].isdigit() and 0 < int(fields[1]) < 2**62}
        if not stamps or (previous and stamps.isdisjoint(previous)):
            raise ValueError("Empty or non-overlapping history. Keep the same layer foreground.")
        previous = stamps
        all_times.update(stamps)
    times = sorted(all_times)
    if len(times) < 3:
        raise ValueError("Too few valid presentations")
    ms = [(b - a) / 1e6 for a, b in zip(times, times[1:])]
    pct = statistics.quantiles(ms, n=100, method="inclusive")
    return dict(presentations=len(times), durationSec=round(sum(ms) / 1000, 3),
                fps=round(1000 / statistics.mean(ms), 3),
                p50Ms=round(pct[49], 3), p95Ms=round(pct[94], 3),
                p99Ms=round(pct[98], 3), maxMs=round(max(ms), 3),
                over25Ms=sum(x > 25 for x in ms))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file", type=Path, help="raw dumps or .gz")
    parser.add_argument("--capture", type=int, metavar="SAMPLES", help="capture to a new file")
    parser.add_argument("--serial", help="adb device serial")
    parser.add_argument("--package", default="com.mydeepdesign.phub.community.minigametest")
    args = parser.parse_args()
    open_file = gzip.open if args.file.suffix == ".gz" else open
    if args.capture is None:
        with open_file(args.file, "rt") as f:
            data = f.read()
    else:
        if args.capture <= 0 or args.file.exists():
            parser.error("Provide a positive sample count and an unused output path")
        adb_command = ["adb", "-s", args.serial] if args.serial else ["adb"]
        data = capture(adb_command, args.capture, args.package)
        with open_file(args.file, "xt") as f:
            f.write(data)
    print(json.dumps(summarize(data)))
