"""Score a complete GameBenchmarkTest run (compare=hui and compare=matched)."""
import argparse
import csv
import re
from pathlib import Path
from statistics import median

ANSWERS = {
    "active": "避开右边。", "stunned": "往右拿锁。",
    "unfinished": "又开了一把！", "finished": "全部过关啦！",
    "hearsay": "位置待核实。", "evidence": "位置已证实。",
    "fuel5": "不能放干扰。", "fuel6": "可放干扰。",
    "left": "向左走。", "right": "向右走。",
    "spent": "次数用完。", "remain": "还能调档。",
    "newUp": "向上走。", "newDown": "向下走。",
}
FREE = ["loss", "unlock", "win", "danger", "safe", "opt_danger", "opt_safe",
        "investigate", "vote", "testimony"]
MODELS = ["Q4_K_M", "MR-Q4_K_M", "Huihui-Q4_K_M"]
LINE = re.compile(r"GameBench: (\S+) case=(\w+) first=(\d+) audio=(\d+) gen=(\d+) end=(\d+) tokens=(\d+) reply=(.*)")


def normalized(text):
    return text.strip().rstrip("。！？.!?")


def score(logs, output):
    rows = {name: {} for name in MODELS}
    for path in logs:
        for line in path.read_text().splitlines():
            match = LINE.search(line)
            if not match:
                continue
            model, case, *fields, reply = match.groups()
            if case == "warmup":
                continue
            if case in rows[model]:
                raise ValueError(f"Duplicate {model} {case}")
            expected = ANSWERS.get(case.removeprefix("rev_"), "")
            rows[model][case] = [*map(int, fields), reply, expected,
                                 int(reply == expected) if expected else "",
                                 int(normalized(reply) == normalized(expected)) if expected else ""]
    keys = [*ANSWERS, *("rev_" + key for key in ANSWERS)]
    for model, data in rows.items():
        missing = set(keys + FREE) - data.keys()
        if missing:
            raise ValueError(f"{model} missing {sorted(missing)}")
        strict = sum(data[key][-2] for key in keys)
        correct = sum(data[key][-1] for key in keys)
        stable = sum(data[k][-1] and data["rev_" + k][-1] for k in ANSWERS)
        flipped = sum(normalized(data[k][5]) != normalized(data["rev_" + k][5]) for k in ANSWERS)
        print(model, f"exact={strict}/28 normalized={correct}/28 both={stable}/14 changed={flipped}/14")
        for group, cases in [("choice", keys), ("full", FREE[:5]), ("route", FREE[5:7]), ("detective", FREE[7:])]:
            print(group, "first/audio/gen/end ms", *(median(data[k][i] for k in cases) for i in range(4)))
    with output.open("w", encoding="utf-8-sig", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(["模型", "场景", "首字ms", "首声ms", "生成结束ms", "播完ms", "输出tokens", "原回答", "标准答案", "原文命中", "忽略末尾标点命中"])
        for model, data in rows.items():
            for key in keys + FREE:
                writer.writerow([model, key, *data[key]])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logs", nargs="+", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    score(args.logs, args.output)
