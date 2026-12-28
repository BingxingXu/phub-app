"""Build the Windows x64 Phaser DLL from a VS x64 developer prompt."""
import ctypes
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
FLUTTER = ROOT.parent.parent / "flutter"
TARGET = "x86_64-pc-windows-msvc"
OUTPUT = ROOT / "out/windows-x64"
QUICKJS = ROOT / "deps/quickjs"

# The upstream source expects POSIX wall time even on Windows. Use UCRT C11
# time for JS Date and random seed. Runtime deadlines use QPC separately.
WALL_TIME = """#include <malloc.h>
#include <time.h>
struct ph_timeval { time_t tv_sec; long tv_usec; };
static void ph_gettimeofday(struct ph_timeval *tv, void *unused) {
    struct timespec ts = {0};
    timespec_get(&ts, TIME_UTC);
    tv->tv_sec = ts.tv_sec;
    tv->tv_usec = ts.tv_nsec / 1000;
}
"""


def windows_sources(destination):
    # Only adapt the verified C sources in the build directory. This runtime
    # has one VM thread and exposes no worker or shared memory API. Keep
    # CONFIG_STACK_CHECK and the VM interrupt handler intact.
    for name in ("quickjs.c", "dtoa.c"):
        source = (QUICKJS / name).read_text(encoding="utf-8")
        if name == "quickjs.c":
            source = (source.replace("#define CONFIG_ATOMICS", "")
                      .replace("struct timeval", "struct ph_timeval")
                      .replace("gettimeofday(", "ph_gettimeofday("))
        source = source.replace("#include <sys/time.h>", WALL_TIME if name == "quickjs.c" else "")
        (destination / name).write_text(source, encoding="utf-8", newline="\n")


def smoke_test(row):
    # Exercise the installed ABI, engine and embedded package before Flutter
    # packaging. No HWND or display is needed.
    class Frame(ctypes.Structure):
        _fields_ = [("pixels", ctypes.c_void_p), ("width", ctypes.c_uint32),
                    ("height", ctypes.c_uint32), ("stride", ctypes.c_uint32),
                    ("format", ctypes.c_uint32), ("capacity", ctypes.c_uint64),
                    ("sequence", ctypes.c_uint64)]

    dll = ctypes.CDLL(str(OUTPUT / "phub_phaser.dll"))
    dll.ph_package_open.argtypes = [ctypes.c_char_p, ctypes.c_char_p, ctypes.c_void_p, ctypes.c_void_p]
    dll.ph_package_open.restype = ctypes.c_void_p
    dll.ph_step.argtypes = [ctypes.c_void_p, ctypes.c_int64, ctypes.c_void_p,
                            ctypes.c_size_t, ctypes.POINTER(Frame)]
    dll.ph_close.argtypes = [ctypes.c_void_p]
    dll.ph_close.restype = None
    class Error(ctypes.Structure):
        _fields_ = [("code", ctypes.c_int32), ("message", ctypes.c_char * 1024)]

    error = Error()
    game = dll.ph_package_open(row["id"].encode(),row["bundle"].encode(),None,ctypes.byref(error))
    if not game:
        sys.exit(f"Windows Phaser startup failed: {error.code} {error.message!r}")
    try:
        width, height = row["viewport"]["width"], row["viewport"]["height"]
        pixels = ctypes.create_string_buffer(width * height * 4)
        frame = Frame(ctypes.addressof(pixels), width, height, width*4, 2, len(pixels), 0)
        for tick in range(120):
            status = dll.ph_step(game, tick * 16667, None, 0, ctypes.byref(frame))
            if status < 0:
                sys.exit(f"Windows Phaser step failed: {status}")
            if status == 0 and frame.sequence and any(pixels.raw[::4]):
                print(f"Windows Phaser BGRA frame {frame.sequence} OK")
                return
        sys.exit("No Windows Phaser frame within 120 steps")
    finally:
        dll.ph_close(game)


def build():
    if (sys.platform != "win32" or os.environ.get("VSCMD_ARG_TGT_ARCH") != "x64"
            or ctypes.sizeof(ctypes.c_void_p) != 8):
        sys.exit("Run from an x64 Native Tools Command Prompt for VS 2022.")
    for tool in ("clang-cl", "cargo", "git", "npm", "bash", "link.exe", "lib.exe"):
        if not shutil.which(tool):
            sys.exit(f"{tool} not found. See tools/windows.md.")
    os.chdir(ROOT)
    OUTPUT.mkdir(exist_ok=True, parents=True)
    # Clone the pinned Canvas checkout with LF without changing global git configuration.
    count = int(os.environ.get("GIT_CONFIG_COUNT", "0"))
    os.environ.update({"GIT_CONFIG_COUNT": str(count + 1),
                       f"GIT_CONFIG_KEY_{count}": "core.autocrlf",
                       f"GIT_CONFIG_VALUE_{count}": "false"})
    subprocess.run([sys.executable, "tools/prepare.py"], check=True)
    phaser = runpy.run_path(str(FLUTTER / "windows/helpers/phaser_assets.py"))
    games = phaser["build"](ROOT, OUTPUT)
    windows_sources(OUTPUT)

    # Ask the locked Rust toolchain/dependencies for the complete set of
    # system import libraries (including Skia and the Rust standard library).
    cargo = subprocess.run(
        ["cargo", "rustc", "--locked", "--release", "--lib", "--target", TARGET,
         "--color=never", "--message-format=json-render-diagnostics",
         "--target-dir", "target", "--", "--print=native-static-libs"],
        capture_output=True, encoding="utf-8", errors="replace")
    print(cargo.stderr, flush=True)
    cargo.check_returncode()
    libs = re.search(r"native-static-libs:\s+([^\r\n]+)", cargo.stderr)
    paths = [p.removeprefix("native=") for event in map(json.loads, cargo.stdout.splitlines())
             if event["reason"] == "build-script-executed" for p in event["linked_paths"]]
    if not libs or not any((Path(p) / "skia.lib").exists() for p in paths):
        sys.exit("Missing Cargo native libraries or Skia search path.")
    rust_lib = ROOT / "target" / TARGET / "release/phub_phaser.lib"

    # clang-cl supports QuickJS's GNU C extensions with the MSVC ABI. Select
    # the supported 32-bit bigint limbs to avoid compiler-rt's __udivti3.
    common = ["clang-cl", "/nologo", "/MD", "/O2", "/c", "/DNDEBUG", "/utf-8",
              "/Iinclude", "/D_CRT_SECURE_NO_WARNINGS"]
    sources = [OUTPUT / "quickjs.c", OUTPUT / "dtoa.c", QUICKJS / "libregexp.c",
               QUICKJS / "libunicode.c", QUICKJS / "cutils.c", ROOT / "src/runtime.c"]
    objects = []
    for src in sources:
        obj = OUTPUT / (src.stem + ".obj")
        subprocess.run([*common, "/std:c11", "/clang:-fwrapv", "/clang:-fno-strict-aliasing",
                        "/U__SIZEOF_INT128__", "/Ideps/quickjs", '/DCONFIG_VERSION="2026-06-04"',
                        f"/Fo{obj}", src], check=True)
        objects.append(obj)

    # Link a separate, UI-free library. No Phaser runtime or resource hooks.
    if runpy.run_path(str(FLUTTER / "windows/helpers/services.py"))["build"](OUTPUT):
        score = OUTPUT / "score_js.obj"
        subprocess.run([*common, "/std:c11", "/U__SIZEOF_INT128__", "/Ideps/quickjs", f"/I{OUTPUT}", f"/Fo{score}",
                        FLUTTER / "windows/helpers/business/score_js.c"], check=True)
        subprocess.run(["lib.exe", "/NOLOGO", f"/OUT:{OUTPUT / 'phub_score.lib'}", score,
                        *(obj for obj in objects if obj.stem != "runtime")], check=True)

        (OUTPUT / "counter.lib.sha256").write_text(hashlib.sha256((OUTPUT / "phub_score.lib").read_bytes()).hexdigest())

        (OUTPUT / "counter.lib.review").write_bytes((OUTPUT / "worker.sha256").read_bytes())

    # Compile the resource callbacks into the same DLL as QuickJS. Memory
    # allocated by readResource must always use the runtime's own CRT.
    packages = OUTPUT / "phaser_package.obj"
    subprocess.run([*common, "/std:c++17", "/EHsc", f"/I{OUTPUT}",
                    f"/Fo{packages}", FLUTTER / "windows/helpers/phaser_package.cpp"], check=True)
    exports = ["ph_stars_open", "ph_package_open", "ph_package_open_events", "ph_open", "ph_step", "ph_post", "ph_error",
               "ph_visible", "ph_interrupt", "ph_close"]
    subprocess.run(["link.exe", "/NOLOGO", "/DLL", "/MACHINE:X64", "/INCREMENTAL:NO",
                    f"/OUT:{OUTPUT / 'phub_phaser.dll'}", f"/IMPLIB:{OUTPUT / 'phub_phaser.lib'}",
                    *[f"/EXPORT:{name}" for name in exports], *objects, packages,
                    *[f"/LIBPATH:{path}" for path in paths], rust_lib, *libs.group(1).split()],
                   check=True)
    for game in games:
        smoke_test(game)
    digest = hashlib.sha256((OUTPUT / "phub_phaser.dll").read_bytes()).hexdigest()
    review = phaser["REVIEW"]["phaser_review"](games)
    (OUTPUT / "phaser.dll.review").write_text(review + ":" + digest, encoding="ascii")


if __name__ == "__main__":
    build()
