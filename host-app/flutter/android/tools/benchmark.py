"""Collect comparable launcher timings and frame metrics on an unlocked test device."""
import argparse
import json
import re
import statistics
import time

import smoke


def measure(runs):
    times = []
    for _ in range(runs):
        # Force stop our app only. This leaves persistent data and system caches intact.
        output = smoke.adb(
            "shell", "am", "start", "-S", "-W", "-a", "android.intent.action.MAIN",
            "-c", "android.intent.category.LAUNCHER", "-f", "0x10200000",
            "-n", smoke.PACKAGE + "/.SplashActivity",
        ).decode()
        elapsed = re.search(r"TotalTime:\s*(\d+)", output)
        if "Status: ok" not in output or not elapsed or "LaunchState: COLD" not in output:
            raise RuntimeError(output)
        time.sleep(2)
        smoke.tabs(smoke.hierarchy())
        times.append(int(elapsed[1]))

    smoke.adb("shell", "dumpsys", "gfxinfo", smoke.PACKAGE, "reset")
    items = smoke.tabs(smoke.hierarchy())
    for name in ("应用", "设备", "我的", "聊天") * 2:
        smoke.tap(items[name])
        items = smoke.tabs(smoke.hierarchy())
        if items[name]["selected"] != "true":
            raise RuntimeError(f"Navigation failed for {name}")
    frames = smoke.adb("shell", "dumpsys", "gfxinfo", smoke.PACKAGE).decode()
    return {
        "model": smoke.adb("shell", "getprop", "ro.product.model").decode().strip(),
        "cold_start_ms": times,
        "median_ms": statistics.median(times),
        "navigation_gfxinfo": [line.strip() for line in frames.splitlines()
                               if line.strip().startswith(("Total frames rendered:", "Janky frames:", "95th percentile:"))],
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--runs", type=int, choices=range(1, 21), default=5)
    print(json.dumps(measure(parser.parse_args().runs), indent=2))
