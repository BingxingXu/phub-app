"""Stage the verified Lynx 4.3.0 iPhoneOS slice. Downloads are opt-in."""
from hashlib import sha256
from pathlib import Path
from zipfile import ZipFile
import argparse
import plistlib
import shutil
import subprocess

DIGESTS = {
    "PrimJS": "215e13a5acf47cd25a9c8482387e1dc720af197d2a09665c7e8b4e4d8f1aafb8",
    "LynxBase": "376ba5223aef6c30103ee3d447b4c3e5e8557736a43341f9d137167c24fca5fd",
    "LynxServiceAPI": "d7920f1a70ef6bff69122ff84e06fcd06e640c92fa6a1c2dab29569e48b7b6d5",
    "Lynx": "a005e813614bfbca76e5f74026b8f52ccebd7e87f1c597e3dea44b2a25c3a792",
}
URL = "https://github.com/lynx-family/lynx/releases/download/4.3.0/"
generated = Path(__file__).resolve().parent / ".generated"


def verify(path, digest):
    h = sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    if h.hexdigest() != digest:
        raise ValueError(f"{path.name}: checksum mismatch")


def fetch(path, digest, download):
    if download and not path.exists():
        temp = path.with_suffix(".part")
        subprocess.run(["curl", "-fsSL", "--proto", "=https", "--retry", "2",
                        "--max-time", "720", URL + path.name, "-o", str(temp)], check=True)
        verify(temp, digest)
        temp.replace(path)
    verify(path, digest)


def stage_resources(folder, download):
    # The iOS podspec distributes its release JS as a separate resource bundle.
    source = folder / "Lynx-4.3.0.zip"
    cached = generated.parent / "../build/apple-direct/Lynx.zip"
    if not source.exists() and cached.exists():
        source = cached
    fetch(source, "088f33a2c6679a776265d2f0ce44778a03b36d4488b89a90c9095e7c3021a228", download)
    with ZipFile(source) as z:
        bundle = generated / "LynxResources.bundle"
        bundle.mkdir(exist_ok=True)
        script = z.read("platform/darwin/ios/JSAssets/release/lynx_core.js")
        (bundle / "lynx_core.js").write_bytes(script)
        (bundle / "LICENSE").write_bytes(z.read("LICENSE"))
        (bundle / "Info.plist").write_bytes(plistlib.dumps({
            "CFBundleIdentifier": "com.mydeepdesign.phub.lynx-resources",
            "CFBundlePackageType": "BNDL", "CFBundleVersion": "4.3.0",
        }))


def stage(path, name):
    with ZipFile(path) as z:
        (plist,) = [p for p in z.namelist() if p.endswith(name + ".xcframework/Info.plist")
                    and not p.startswith("__MACOSX/")]
        info = plistlib.loads(z.read(plist))
        (slice_,) = [item for item in info["AvailableLibraries"]
                     if item["SupportedPlatform"] == "ios" and not item.get("SupportedPlatformVariant")
                     and "arm64" in item["SupportedArchitectures"]]
        if slice_["LibraryPath"] != name + ".framework":
            raise ValueError(f"{name}: unexpected library type")
        folder = Path(plist).parent / slice_["LibraryIdentifier"] / slice_["LibraryPath"]
        out = generated / "Frameworks" / folder.name
        for entry in z.infolist():
            if entry.is_dir() or not entry.filename.startswith(str(folder) + "/"):
                continue
            relative = Path(entry.filename).relative_to(folder)
            if ".." in relative.parts:
                raise ValueError("unsafe archive path")
            dst = out / relative
            dst.parent.mkdir(parents=True, exist_ok=True)
            with z.open(entry) as src, dst.open("wb") as dest:
                shutil.copyfileobj(src, dest)
        (out / name).chmod(0o755)
        subprocess.run(["xcrun", "lipo", str(out / name), "-verify_arch", "arm64"], check=True)
        print("Verified and extracted", name, folder, flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--download", action="store_true")
    parser.add_argument("--dir", type=Path, default=generated)
    args = parser.parse_args()
    generated.mkdir(exist_ok=True)
    for name, digest in DIGESTS.items():
        path = args.dir / f"{name}-4.3.0.xcframework.zip"
        fetch(path, digest, args.download)
        stage(path, name)
    stage_resources(args.dir, args.download)
    (generated / "Lynx.xcconfig").write_text(
        'GCC_PREPROCESSOR_DEFINITIONS = $(inherited) PHUB_APPLE_DIRECT_PREVIEW=1\n'
        'PHUB_LYNX_FRAMEWORKS = "$(SRCROOT)/.generated/Frameworks"\n'
        'PHUB_LYNX_LDFLAGS = -ObjC -framework Lynx -framework LynxBase '
        '-framework LynxServiceAPI -framework PrimJS -framework JavaScriptCore '
        '-framework AudioToolbox -framework NaturalLanguage -framework Accelerate '
        '-framework Network -framework CoreImage\n')
