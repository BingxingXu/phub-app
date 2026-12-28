"""Prepare a pinned subset of NativeScript Canvas and the trusted Phaser engine."""
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

root = Path(__file__).resolve().parents[1]
deps = root / "deps"
deps.mkdir(exist_ok=True)
assets = root / "out/engine"
assets.mkdir(exist_ok=True, parents=True)
ns = Path(os.environ.get("CANVAS_SOURCE", deps / "source")).resolve()
rev = "d058478e573cae5422fba6b6547ecb3ea6ad6e69"
modules = ["canvas-2d", "canvas-core", "canvas-utils", "gl-bindings"]

def write_source(path, text):
    # Source pins use UTF-8 and LF on all build hosts, including Windows.
    path.write_bytes(text.encode("utf-8"))


def verify_sources(entries, expected):
    digest = hashlib.sha256()
    paths = [deps / name for name in entries]
    for path in sorted((p for item in paths for p in ([item] if item.is_file() else item.rglob('*'))
                       if p.is_file() and not p.name.startswith(".")), key=lambda p: p.relative_to(deps).parts):
        digest.update(path.relative_to(deps).as_posix().encode() + b"\0" +
                      hashlib.sha256(path.read_bytes()).digest())
    if digest.hexdigest() != expected:
        sys.exit(f"Unexpected {entries} sources. Move deps aside to prepare a clean copy.")


if not all((deps / module / "Cargo.toml").exists() for module in modules):
    if not ns.exists():
        subprocess.run(
            ["git", "clone", "--filter=blob:none", "--no-checkout",
             "https://github.com/NativeScript/canvas.git", ns], check=True,
        )
        subprocess.run(["git", "sparse-checkout", "set", *["crates/" + x for x in modules]],
                       cwd=ns, check=True)
        subprocess.run(["git", "checkout", "--detach", rev], cwd=ns, check=True)
    if subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ns, text=True).strip() != rev:
        sys.exit(f"Expected NativeScript Canvas {rev}")
    for module in modules:
        shutil.copytree(ns / "crates" / module, deps / module, dirs_exist_ok=True)
    shutil.copy(ns / "LICENSE", deps / "LICENSE-Canvas")

    # Use published stb_image and skia-safe 0.93.1 instead of the two upstream forks.
    core = deps / "canvas-core/Cargo.toml"
    write_source(core, re.sub(r"^stb_image = .+$", 'stb_image = "0.3"', core.read_text(encoding="utf-8"), flags=re.M))
    context = deps / "canvas-2d/src/context"
    fonts = context / "drawing_text/global_fonts.rs"
    write_source(fonts, fonts.read_text(encoding="utf-8")
                     .replace("new_from_data(Data::new_copy(bytes.as_slice()),", "new_from_data(bytes.as_slice(),")
                     .replace("new_from_data(Data::new_copy(bytes),", "new_from_data(bytes,"))
    paths = context / "drawing_paths/mod.rs"
    write_source(paths, paths.read_text(encoding="utf-8")
                     .replace("let mut outline = skia_safe::PathBuilder::new();",
                              "let mut outline = skia_safe::Path::new();")
                     .replace("outline.detach().contains", "outline.contains"))


# Expose only a surface swap on Android. Keep custom code in this repository,
# and bind the include directive (also for existing caches) to the source pin.
context = deps / "canvas-2d/src/context/mod.rs"
hook = '\n#[cfg(target_os = "android")]\ninclude!("../../../../src/android_context.rs");\n'
if not context.read_text(encoding="utf-8").endswith(hook):
    write_source(context, context.read_text(encoding="utf-8") + hook)

# The pinned drawImage paths pass the raw quality enum to Skia, ignoring
# imageSmoothingEnabled. Use the effective filter (None selects nearest).
images = context.parent / "drawing_images/mod.rs"
source = images.read_text(encoding="utf-8")
patched = source.replace("let quality = self.state.image_smoothing_quality;",
                         "let quality = self.state.image_filter_quality();")
if source != patched:
    write_source(images, patched)

verify_sources([*modules, "LICENSE-Canvas"],
               "0230164135d8925de7bb7b548961e1eed8c2f17c1918226dbdba70dd224ec73a")
if not (deps / "quickjs/quickjs.c").exists():
    subprocess.run(["bash", root.parent / "service-runtime/fetch-quickjs.sh",
                    "--dest", deps], check=True)
    (deps / "quickjs-2026-06-04").rename(deps / "quickjs")
if (deps / "quickjs/VERSION").read_text().strip() != "2026-06-04":
    sys.exit("Expected QuickJS 2026-06-04")


verify_sources(["quickjs"], "e62844ac2fbc68d9da92466ba0aeb863016d3070c00e1665189cc8178f5748ea")
phaser = Path(os.environ.get("PHASER_SOURCE", deps / "phaser"))
if not phaser.exists():
    subprocess.run([shutil.which("npm") or "npm", "install", "--prefix", deps / "npm", "--ignore-scripts",
                    "--no-audit", "--no-fund", "phaser@3.90.0"], check=True)
    phaser = deps / "npm/node_modules/phaser"

for path, sha in [
    ("dist/phaser.min.js", "e92ddef111ba42e92d316979c732311757093688ea1810591cb7aa2858eba7a7"),
    ("LICENSE.md", "080f3d5539e766bb556df5b8e86c4f5d581ece35c692b80956ca352b84d29134"),
]:
    if hashlib.sha256((phaser / path).read_bytes()).hexdigest() != sha:
        sys.exit(f"Expected Phaser 3.90.0 {path}")
    shutil.copy(phaser / path, assets)
shutil.copy(deps / "LICENSE-Canvas", assets)
shutil.copy(deps / "quickjs/LICENSE", assets / "LICENSE-QuickJS")
for name in ["environment.js", "adapter.js", "host.js"]:
    shutil.copy(root / "js" / name, assets)
