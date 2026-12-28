"""Fetch only pinned build inputs. No Python runtime is shipped."""
from pathlib import Path
import hashlib
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile

android = Path(__file__).resolve().parents[1]
out = android / "build/tinymix"
cache = Path(os.environ.get("PHUB_TINYMIX_CACHE", Path.home() / ".cache/phub/tinymix"))
for folder in (out, cache):
    folder.mkdir(parents=True, exist_ok=True)

def get(url, sha):
    file = cache / url.rsplit("/", 1)[-1]
    if not file.exists():
        with tempfile.TemporaryDirectory(dir=cache) as tmp:
            part = Path(tmp) / file.name
            subprocess.run(["curl", "-fsSL", "--retry", "3", url, "-o", part], check=True)
            if hashlib.sha256(part.read_bytes()).hexdigest() != sha:
                raise ValueError(url)
            part.replace(file)
    if hashlib.sha256(file.read_bytes()).hexdigest() != sha:
        raise ValueError(file)
    return file

pcre = get("https://codeload.github.com/PCRE2Project/pcre2/tar.gz/refs/tags/pcre2-10.45",
           "35ce7d21f511c4a81d7079164077d25fbc41af00f19e1b547801df905c5f0fab")
subprocess.run(["tar", "xzf", pcre, "-C", out], check=True)
header = get("https://raw.githubusercontent.com/microsoft/onnxruntime/v1.22.0/include/onnxruntime/core/session/onnxruntime_c_api.h",
             "d683537d0fdc29e977b5520f7f15d87a0ac212ae6d94fa9be8893a52655621ae")
shutil.copyfile(header, out / header.name)
base = "https://raw.githubusercontent.com/festvox/flite/6c9f20dc915b17f5619340069889db0aa007fcdc/lang/cmulex/"
for name, sha in [
    ("cmu_lts_model.h", "bf65916623ea4dbcc40ae2782657e265d1d582e19ec513ec8a3ae75700633f1b"),
    ("cmu_lts_model.c", "a211a7b28d37041edeae5dd4be983431ef6d3b4c6e2adc84ee05c26f227f8fc9"),
    ("cmu_lts_rules.c", "148777abbaeff9c566ee4fd18886f829d0d56c8a751800467aa7e6e0c0fef8bd"),
]:
    path = get(base + name, sha)
    if name.endswith(".h"):
        shutil.copyfile(path, out / name)
    else:
        text = "".join(line for line in path.read_text().splitlines(True) if not line.startswith('#include "cst'))
        text = text.replace("const cst_lts_model", "const unsigned char").replace("const cst_lts_addr", "const unsigned short")
        (out / ("lts.inc" if "rules" in name else "model.inc")).write_text(text)

# Gradle packages the original JNI library from Sherpa. This copy is only for linking.
if "--portable" not in sys.argv:
    with zipfile.ZipFile(android / "app/libs/sherpa.aar") as aar:
        for name in aar.namelist():
            if name.startswith("jni/") and name.endswith("/libonnxruntime.so"):
                aar.extract(name, out)

for name, sha in [
    ("onnxruntime_cxx_api.h", "28b21dfc371fb53d1ba67356adeb124f36643ee5ab6f1ad2e9afbf09eb4bf305"),
    ("onnxruntime_cxx_inline.h", "c41b9a11aac46851f68f4bd888bb2444a0e1eb6b37eadb41bf15f5154b48ea31"),
    ("onnxruntime_float16.h", "6c4db3d1954b266c4febe413351af86cac922e3448538e7e452e51d646e56a4a"),
]:
    shutil.copyfile(get("https://raw.githubusercontent.com/microsoft/onnxruntime/v1.22.0/include/onnxruntime/core/session/" + name, sha), out / name)
