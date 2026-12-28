"""Derive build pins for verified legacy installations without copying the driver."""
from hashlib import sha256
import json
from pathlib import Path
import re
import sys

SERVICE = r"[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}"
DIGEST = r"[0-9a-f]{64}"
FILES = {"service.js", "api.json", "device-profile.json"}


def read(path, limit):
    if path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= limit:
        raise ValueError(f"Invalid package file {path.name}")
    return path.read_bytes()


def stage(source, output):
    raw = read(source / "manifest.json", 65536)
    manifest = json.loads(raw)
    if (not re.fullmatch(SERVICE, manifest["serviceId"]) or manifest["entrypoint"] != "service.js"
            or manifest["apiFile"] != "api.json" or manifest["deviceProfileFile"] != "device-profile.json"
            or len(manifest["files"]) != len(FILES)
            or {item["path"] for item in manifest["files"]} != FILES):
        raise ValueError("Expected the reviewed Android device service")
    total = 0
    for item in manifest["files"]:
        name = item["path"]
        data = read(source / name, 2097152 if name == "service.js" else 65536)
        total += len(data)
        if total > 2097152 or item["bytes"] != len(data) or item["sha256"] != sha256(data).hexdigest():
            raise ValueError(f"Invalid digest or size for {name}")
    digest = next(f["sha256"] for f in manifest["files"] if f["path"] == "device-profile.json")
    pins = {"PHUB_RETIRED_DEVICE_ID": manifest["serviceId"], "PHUB_DEVICE_MANIFEST_SHA256": sha256(raw).hexdigest(),
            "PHUB_BLE_SERVICE_PROFILES": manifest["serviceId"] + ":" + digest}
    output.mkdir(parents=True, exist_ok=True)
    target = output / "device-defines.json"
    if target.is_symlink():
        raise ValueError("Refusing to overwrite a symlink")
    target.write_text(json.dumps(pins), encoding="utf-8")


def flags(path):
    pins = json.loads(read(path, 131072))
    allowed = {"PHUB_RETIRED_DEVICE_ID", "PHUB_BLE_SERVICE_PROFILES", "PHUB_BLE_PROFILE_SHA256", "PHUB_DEVICE_MANIFEST_SHA256"}
    if (not isinstance(pins, dict) or pins.keys() - allowed
            or not ({"PHUB_BLE_SERVICE_PROFILES", "PHUB_BLE_PROFILE_SHA256"} & pins.keys())):
        raise ValueError("Expected only device trust settings")
    for key, value in pins.items():
        if not isinstance(value, str):
            raise ValueError("Invalid device trust setting")
        if key == "PHUB_BLE_SERVICE_PROFILES":
            entries = value.split(",")
            if (len(value) > 65536 or len(entries) != len(set(entries))
                    or any(not re.fullmatch(SERVICE + ":" + DIGEST, item) for item in entries)):
                raise ValueError("Invalid service profiles")
        elif key == "PHUB_RETIRED_DEVICE_ID":
            if not re.fullmatch(SERVICE, value) or "PHUB_DEVICE_MANIFEST_SHA256" not in pins:
                raise ValueError("Invalid retired device identity")
        elif not re.fullmatch(DIGEST, value):
            raise ValueError("Invalid device digest")
    return [f"--dart-define={key}={value}" for key, value in pins.items()]


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit("Usage: device_package.py ANDROID_PACKAGE OUTPUT_DIR")
    if sys.argv[1] == "--flags":
        print(*flags(Path(sys.argv[2])), sep="\n")
    else:
        stage(Path(sys.argv[1]), Path(sys.argv[2]))
