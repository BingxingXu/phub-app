"""Prepare only the verified, arm64 offline sample and 4.4.1 release template."""
import hashlib
import os
import plistlib
import shutil
import struct
import subprocess
import tempfile
import sys
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
ZIP_DIGEST = '1e955db74f0d012f379efaf1b526be3b32ae5be675868dc4ead86b807212474d'
sys.path.insert(0,str(HERE.parent/'distribution'))
from review import load, default_review


def reviewed_packs(catalog, directory, override=None):
    rows = [row for row in catalog if row['engine'] == 'Godot']
    if override and len(rows) != 1:
        raise ValueError("PHUB_GODOT_PACK requires exactly one reviewed pack")
    result = []
    for row in rows:
        path = Path(override) if override else directory / (row['id'] + '.pck')
        data = path.read_bytes()
        check_pack(data, row['bundle'])
        result.append((row, data))
    return result


def configured_packs(override=None):
    directory = Path(os.getenv('PHUB_GODOT_PACKS', HERE.parents[4] / 'artifacts/flutter-host/bundled/godot'))
    return reviewed_packs(load(default_review()), directory, override or os.getenv('PHUB_GODOT_PACK'))


def check_pack(data, expected):
    if not 24 <= len(data) <= 4*1024*1024 or struct.unpack_from('<4s5I', data) != (b'GDPC', 2, 4, 4, 1, 0):
        raise ValueError('Expected Godot 4.4.1 GDPC v2 pack')
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError('Only a reviewed game pack is allowed')


def info(folder, name, executable, bundle_id, agent):
    (folder / 'MacOS').mkdir(exist_ok=True, parents=True)
    (folder / 'Resources').mkdir(exist_ok=True)
    meta = dict(CFBundleName=name, CFBundleExecutable=executable, CFBundlePackageType='APPL',
                CFBundleIdentifier='com.mydeepdesign.phub.desktopdemo.' + bundle_id, CFBundleVersion='1',
                CFBundleShortVersionString='4.4.1', LSUIElement=agent, NSHighResolutionCapable=True)
    (folder / 'Info.plist').write_bytes(plistlib.dumps(meta))


def prepare(helper, archive, pck=None):
    packs = configured_packs(pck)
    if not packs:
        raise ValueError("No reviewed Godot packs")
    if hashlib.sha256(archive.read_bytes()).hexdigest() != ZIP_DIGEST:
        raise ValueError('Expected official macos.zip from 4.4.1-stable export templates')
    target = helper / 'Contents'
    info(target, 'PHub Godot', 'PHubGodot', 'godot', True)
    for entry, data in packs:
        engine = target / 'Helpers' / (entry['id'] + '.app') / 'Contents'
        prepare_engine(engine, archive, entry, data, helper.parent.parent / "Frameworks")


def prepare_resources(engine, entry, data, frameworks):
    info(engine, entry['title'], 'PHubEngine', 'godot.' + entry['id'], False)
    res = engine / 'Resources'
    (res / 'game.pck').write_bytes(data)
    # Resolve from each inner game's Resources to the shared signing unit.
    library = os.path.relpath(frameworks / 'libPHubRig.dylib', res)
    (res / 'PhubRig.gdextension').write_text((HERE / 'PhubRig.gdextension').read_text().replace(
        '"libPHubRig.dylib"', f'"{library}"'))
    shutil.copyfile(HERE / 'PhubGame.gd', res / 'PhubGame.gd')
    shutil.copyfile(HERE.parents[1] / 'android/app/src/main/assets/licenses/godot-4.4.1.txt', res / 'LICENSE-Godot.txt')
    (res / 'override.cfg').write_text('[application]\nrun/flush_stdout_on_print=true\n'
                                       'config/use_custom_user_dir=true\n'
                                       'config/custom_user_dir_name="PHub/Godot/' + entry["id"] + '"\n\n'
                                       '[debug]\nfile_logging/enable_file_logging=false\n'
                                       'file_logging/enable_file_logging.pc=false\n')
    link = engine / 'MacOS/override.cfg'
    if not link.is_symlink():
        link.symlink_to('../Resources/override.cfg')


def prepare_engine(engine, archive, entry, data, frameworks):
    prepare_resources(engine, entry, data, frameworks)
    runtime = engine / 'MacOS/PHubEngine'
    with tempfile.TemporaryDirectory(dir=engine) as workspace:
        fat = Path(workspace) / 'godot_macos_release.universal'
        with zipfile.ZipFile(archive) as source, fat.open('wb') as stream:
            with source.open('macos_template.app/Contents/MacOS/godot_macos_release.universal') as binary:
                shutil.copyfileobj(binary, stream)
        subprocess.run(['xcrun', 'lipo', '-thin', 'arm64', str(fat), '-output', str(runtime)], check=True)
    runtime.chmod(0o755)


if __name__ == '__main__':
    prepare(*map(Path, sys.argv[1:]))
