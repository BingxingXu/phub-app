"""Exercise phub main tabs on a connected device without changing user data."""
import argparse
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "com.mydeepdesign.phub"


def adb(*args):
    return subprocess.check_output(["adb", *args], timeout=25)


def hierarchy():
    for _ in range(3):
        dump = adb("exec-out", "uiautomator", "dump", "/dev/tty")
        if b"</hierarchy>" in dump:
            break
        time.sleep(0.5)
    else:
        raise RuntimeError("No complete UI hierarchy returned")
    tree = ET.fromstring(dump[:dump.rindex(b"</hierarchy>") + len(b"</hierarchy>")])
    return tree


def tabs(tree):
    items = {}
    for node in tree.iter("node"):
        attr = node.attrib
        if attr["package"] != PACKAGE or (attr["clickable"] != "true" and attr["selected"] != "true"):
            continue
        # Compose exposes the selection on the parent and its label on a child.
        label = next((value.split("，")[0] for child in node.iter("node")
                      for value in (child.get("content-desc"), child.get("text")) if value), "")
        label = {"Chats": "聊天", "Apps": "应用", "Devices": "设备", "Me": "我的"}.get(label, label)
        if label in ("聊天", "应用", "设备", "我的"):
            items[label] = {**attr, "title": next((child.get("text") for child in node.iter("node") if child.get("text")), label)}
    if len(items) != 4:
        raise RuntimeError("Main navigation is not visible")
    return items


def launch():
    adb("shell", "am", "start", "-W", "-a", "android.intent.action.MAIN",
        "-c", "android.intent.category.LAUNCHER", "-f", "0x10200000",
        "-n", PACKAGE + "/.SplashActivity")
    time.sleep(2)


def tap(item):
    left, top, right, bottom = map(int, re.findall(r"\d+", item["bounds"]))
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))
    time.sleep(1)


def history():
    # A short tap opens a chat. A long press would request deletion.
    row = next((n for n in hierarchy().iter("node") if n.get("package") == PACKAGE
                and n.get("clickable") == "true" and "。" in n.get("content-desc", "")
                and n.get("long-clickable") == "true"), None)
    if row is None:
        raise RuntimeError("This test requires a visible saved conversation")
    tap(row.attrib)
    for resume in (False, True):
        if resume:
            adb("shell", "input", "keyevent", "KEYCODE_HOME")
            time.sleep(1)
            launch()
        tree = hierarchy()
        back = next((n for n in tree.iter("node") if n.get("content-desc") in ("返回聊天列表", "Back to chats")), None)
        bubble = next((n for n in tree.iter("node") if n.get("package") == PACKAGE
                       and n.get("clickable") == "true" and "：" in n.get("content-desc", "")), None)
        if back is None or bubble is None:
            raise RuntimeError("Expected a loaded transcript with actionable bubbles")
        tap(bubble.attrib)
        if not any(value in ("复制", "Copy") for n in hierarchy().iter("node")
                   for value in (n.get("content-desc"), n.get("text"))):
            raise RuntimeError("Missing copy action in the message menu")
        adb("shell", "input", "keyevent", "KEYCODE_BACK")
        time.sleep(0.6)
    tap(back.attrib)
    tabs(hierarchy())
    print("PASS saved conversation, resume and back")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--history", action="store_true", help="Open an existing local conversation")
    args = parser.parse_args()
    launch()
    items = tabs(hierarchy())
    for name in ("应用", "设备", "我的", "聊天"):
        tap(items[name])
        tree = hierarchy()
        items = tabs(tree)
        selected = [key for key, item in items.items() if item["selected"] == "true"]
        if selected != [name]:
            raise RuntimeError(f"Expected {name}, got {selected}")
        # The tab can highlight correctly while the pager is still on another feed.
        tab_top = int(re.findall(r"\d+", items[name]["bounds"])[1])
        if not any(n.get("text") == items[name]["title"] and int(re.findall(r"\d+", n.get("bounds"))[3]) < tab_top
                   for n in tree.iter("node")):
            raise RuntimeError(f"Selected {name} but its page title is missing")
        print(f"PASS {name}", flush=True)
    if args.history:
        history()


if __name__ == "__main__":
    main()
