"""Refresh static word lists with pypinyin==0.55.0 and misaki==0.9.4. Not needed for builds."""
from pathlib import Path
from importlib.resources import files
from importlib.metadata import version
from functools import lru_cache
import json
from pypinyin.constants import PINYIN_DICT, PHRASES_DICT
from pypinyin.contrib.tone_convert import to_tone3

out = Path(__file__).resolve().parents[1] / "app/src/main/assets/tinymix"
assert version("pypinyin") == "0.55.0" and version("misaki") == "0.9.4"

@lru_cache(None)
def tone(s):
    return to_tone3(s, neutral_tone_with_five=True, v_to_u=False)

def write(name, entries):
    with (out / name).open("w", encoding="utf-8") as f:
        for word, value in sorted(entries.items()):
            print(word, value, sep="\t", file=f)

chinese = {chr(cp): tone(v.split(",")[0]) for cp, v in PINYIN_DICT.items() if 0x3400 <= cp <= 0x9fff}
for word, readings in PHRASES_DICT.items():
    if len(readings) == len(word) and all(0x3400 <= ord(c) <= 0x9fff for c in word):
        chinese[word] = " ".join(tone(p[0]) for p in readings)
write("zh.dict", chinese)
english = {}
for name in ("us_silver", "us_gold"):
    data = json.loads((files("misaki") / "data" / (name + ".json")).read_text())
    for word, ipa in data.items():
        if isinstance(ipa, dict):
            ipa = ipa.get("DEFAULT") or next(iter(ipa.values()), None)
        if word.isascii() and word.replace("'", "").isalpha() and isinstance(ipa, str) and ipa:
            english[word] = ipa
write("en.dict", english)
