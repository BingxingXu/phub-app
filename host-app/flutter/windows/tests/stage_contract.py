"""Pin the optional reviewed policies used in addition to synthetic contract tests."""
from pathlib import Path
import runpy
import sys

WINDOWS = Path(__file__).resolve().parents[1]


def stage(packages, output):
    rows = runpy.run_path(str(WINDOWS / "helpers/review.py"))["load"]()
    read = runpy.run_path(str(WINDOWS / "helpers/lynx/stage_media.py"))["read"]
    policies = []
    for record in rows:
        if record.get("role") != "media":
            continue
        policy, source = read(packages / record["id"] / "resources/windows.json", record["windowsPolicy"])
        if policy.get("app") != record["id"]:
            raise SystemExit("Reviewed media policy belongs to another package")
        policies.append(source)
    if not policies:
        raise SystemExit("Missing reviewed media policy in PHUB_DISTRIBUTION_DIR")
    output.write_text(",\n".join(policies) + "\n", encoding="utf-8")


if __name__ == "__main__":
    stage(Path(sys.argv[1]), Path(sys.argv[2]))
