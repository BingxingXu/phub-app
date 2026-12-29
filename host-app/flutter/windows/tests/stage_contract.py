"""Pin the optional reviewed policy used in addition to synthetic contract tests."""
from pathlib import Path
import runpy
import sys

WINDOWS = Path(__file__).resolve().parents[1]


def stage(packages, output):
    rows = runpy.run_path(str(WINDOWS / "helpers/review.py"))["load"]()
    record = next((r for r in rows if r.get("role") == "media" and r["id"] == "bililite"), None)
    if record is None:
        raise SystemExit("Missing reviewed bililite policy in PHUB_DISTRIBUTION_DIR")
    read = runpy.run_path(str(WINDOWS / "helpers/lynx/stage_media.py"))["read"]
    policy, source = read(packages / "bililite/resources/windows.json", record["windowsPolicy"])
    if policy.get("app") != record["id"]:
        raise SystemExit("Reviewed media policy belongs to another package")
    output.write_text(source + "\n", encoding="utf-8")


if __name__ == "__main__":
    stage(Path(sys.argv[1]), Path(sys.argv[2]))
