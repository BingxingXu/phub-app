"""Publish an approved tag build. Never execute code from the artifact or tag."""
import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile
import zipfile
from pathlib import Path

REPO = "BingxingXu/phub-app"
TAG = re.compile(r"v[0-9]+\.[0-9]+\.[0-9]+")
CERT = "d4118dc00cfb3f61b1d81071330cbbfde62d7cdb07082cd654f5979d879a1e85"
PACKAGES = {
    "android-arm64": "phub-latest.apk",
    "ios-arm64": "PHub-ios-unsigned.ipa",
    "macos-arm64": "PHub-macos-arm64.zip",
    "windows-x64": "PHub-windows-x64.zip",
}


def output(*args):
    return subprocess.check_output(args, text=True).strip()


def api(path):
    return json.loads(output("gh", "api", f"repos/{REPO}/{path}"))


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def source(run):
    tag, sha = run["head_branch"], run["head_sha"]
    if (run["event"] != "push" or run["conclusion"] != "success"
            or run["path"] != ".github/workflows/host.yml"
            or run["head_repository"]["full_name"] != REPO
            or not TAG.fullmatch(tag) or not re.fullmatch("[a-f0-9]{40}", sha)):
        raise ValueError("Expected a successful Host packages tag build")
    return tag, sha


def artifact(items, name):
    matches = [it for it in items if it["name"] == name and not it["expired"]]
    if len(matches) != 1:
        raise ValueError(f"Missing or ambiguous artifact: {name}")
    return matches[0]


def unpack(archive, dest):
    if archive.namelist() != [dest.name]:
        raise ValueError(f"Unexpected package layout for {dest.name}")
    with archive.open(dest.name) as src, dest.open("xb") as target:
        shutil.copyfileobj(src, target)


def fetch(items, sha, folder):
    packages = []
    for platform, name in PACKAGES.items():
        item = artifact(items, f"PHub-{platform}-{sha}")
        dest = folder / name
        windows = platform == "windows-x64"
        archive = dest if windows else folder / "artifact.zip"
        with archive.open("wb") as stream:
            subprocess.run(["gh", "api", f"repos/{REPO}/actions/artifacts/{item['id']}/zip"],
                           stdout=stream, check=True)
        if "sha256:" + digest(archive) != item["digest"]:
            raise ValueError(f"Wrong artifact digest for {name}")
        with zipfile.ZipFile(archive) as z:
            if windows:
                if "phub_desktop.exe" not in z.namelist() or z.testzip() is not None:
                    raise ValueError("Invalid Windows bundle")
            else:
                unpack(z, dest)
        packages.append(dest)
    return packages


def version_code(data, tag):
    match = re.match(r"package: name='com\.mydeepdesign\.phub' versionCode='([0-9]+)' versionName='([^']+)'", data)
    if (not match or "v" + match[2] != tag or re.search("^application-debuggable", data, re.M)
            or not re.search("^native-code: 'arm64-v8a'$", data, re.M)):
        raise ValueError("Expected an official arm64 APK matching the release tag")
    return int(match[1])


def manifest(folder, tag):
    sdk = Path(os.environ["ANDROID_HOME"]) / "build-tools/37.0.0"
    apk = folder / PACKAGES["android-arm64"]
    certs = output(sdk / "apksigner", "verify", "--print-certs", apk)
    digests = re.findall(r"^.*certificate SHA-256 digest: (.*)$", certs, re.M)
    if digests != [CERT]:
        raise ValueError("Unexpected signing certificate")
    code = version_code(output(sdk / "aapt", "dump", "badging", apk), tag)
    data = dict(versionName=tag[1:], versionCode=code, size=apk.stat().st_size,
                sha256=digest(apk), downloadUrl="https://phub.mydeepdesign.com/downloads/phub-latest.apk",
                releaseNotes="", forceUpdate=False)
    path = folder / "latest.json"
    path.write_text(json.dumps(data) + "\n")
    return path


def existing(releases, tag):
    def version(value):
        return tuple(map(int, value[1:].split(".")))

    match = None
    for release in releases:
        other = release["tag_name"]
        if other == tag:
            match = release
        if (not release["draft"] and not release["prerelease"]
                and TAG.fullmatch(other) and version(other) > version(tag)):
            raise ValueError(f"Refusing to replace {other} with {tag}")
    return match


def publish(run_id):
    if not re.fullmatch("[0-9]+", run_id):
        raise ValueError("Invalid run ID")
    path = f"actions/runs/{run_id}"
    tag, sha = source(api(path))
    if output("git", "rev-parse", f"refs/tags/{tag}^{{commit}}") != sha:
        raise ValueError("Tag no longer points to the build")
    subprocess.run(["git", "merge-base", "--is-ancestor", sha, "origin/main"], check=True)
    release = existing(api("releases?per_page=100"), tag)
    if release and not release["draft"]:
        print(f"Already published {tag}, leaving assets unchanged")
        return
    with tempfile.TemporaryDirectory() as tmp:
        folder = Path(tmp)
        files = fetch(api(path + "/artifacts?per_page=100")["artifacts"], sha, folder)
        files.append(manifest(folder, tag))
        sums = folder / "SHA256SUMS"
        sums.write_text("".join(f"{digest(p)}  {p.name}\n" for p in files))
        files.append(sums)
        notes = (f"PHub {tag} · [构建记录](https://github.com/{REPO}/actions/runs/{run_id})\n\n"
                 "- Android ARM64 正式签名 APK\n- macOS Apple Silicon 测试版，未经 Apple 公证\n"
                 "- Windows x64 便携版，解压后运行 phub_desktop.exe\n"
                 "- iOS 未签名 IPA，需自行签名后安装\n\n校验文件见 SHA256SUMS。")
        if not release:
            subprocess.run(["gh", "release", "create", tag, "--repo", REPO, "--verify-tag",
                            "--draft", "--title", f"PHub {tag}", "--notes", notes], check=True)
        expected = {p.name: "sha256:" + digest(p) for p in files}
        uploaded = {}
        if release:
            if release["prerelease"] or f"/actions/runs/{run_id})" not in release["body"]:
                raise ValueError("Refusing to modify an unrelated draft")
            uploaded = {a["name"]: a["digest"] for a in release["assets"]}
            if not uploaded.items() <= expected.items():
                raise ValueError("Existing draft contains unexpected assets")
        missing = [p for p in files if p.name not in uploaded]
        if missing:
            subprocess.run(["gh", "release", "upload", tag, "--repo", REPO, *missing], check=True)
        draft = existing(api("releases?per_page=100"), tag)
        if (not draft or not draft["draft"] or draft["prerelease"]
                or {a["name"]: a["digest"] for a in draft["assets"]} != expected):
            raise ValueError("Draft assets do not match the verified packages")
        subprocess.run(["gh", "release", "edit", tag, "--repo", REPO, "--verify-tag",
                        "--draft=false", "--latest"], check=True)


if __name__ == "__main__":
    publish(os.environ["BUILD_RUN_ID"])
