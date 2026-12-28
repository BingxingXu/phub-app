"""Stage the verified Sherpa runtime for the Android host."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile


def artifact(name, url, digest):
    path = cache / name
    if not path.exists():
        with tempfile.TemporaryDirectory(dir=cache) as temp:
            download = Path(temp) / name
            subprocess.run(["curl", "-fsSL", "--retry", "3", "-o", str(download), url], check=True)
            verify(download, digest)
            download.replace(path)
    else:
        verify(path, digest)
    return path


def verify(path, expected):
    sha = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            sha.update(block)
    if sha.hexdigest() != expected:
        raise SystemExit(f"Invalid SHA-256 for {path}")


app = Path(sys.argv[1])
cache = Path(os.environ.get("PHUB_KOKORO_CACHE", Path.home() / ".cache/phub/kokoro-2.0.3"))
cache.mkdir(parents=True, exist_ok=True)
runtime = artifact("sherpa.aar",
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-2.0.3.aar",
    "4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50")
(app / "libs").mkdir(exist_ok=True)
shutil.copyfile(runtime, app / "libs/sherpa.aar")
