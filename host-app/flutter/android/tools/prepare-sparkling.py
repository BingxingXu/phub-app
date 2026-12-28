"""Adapt the npm-pinned Sparkling Android module to Kotlin 2.5 after npm ci."""
from pathlib import Path

build = Path(__file__).resolve().parents[1] / "node_modules/sparkling-navigation/android/build.gradle.kts"
source = build.read_text()
for old, new in [
    ("compileSdk = 34", "compileSdk { version = release(37) { minorApiLevel = 2 } }"),
    ("JavaVersion.VERSION_11", "JavaVersion.VERSION_17"),
    ('    kotlinOptions {\n        jvmTarget = "11"\n    }\n', ""),
]:
    if old in source:
        source = source.replace(old, new)
    elif (new and new not in source) or (not new and "kotlinOptions" in source):
        raise SystemExit("Unexpected Sparkling build script. Review the Android toolchain patch.")
if source != build.read_text():
    build.write_text(source)
