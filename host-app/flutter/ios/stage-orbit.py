"""Stage the approved iOS text-script pack and extract pinned libgodot slices."""
import hashlib
import io
import json
import os
from pathlib import Path
import sys
import zipfile

HERE = Path(__file__).resolve().parent
NATIVE = HERE / 'GodotNative'
CACHE = HERE / '.generated/libgodot'
sys.path.insert(0, str(HERE.parent / 'native/godot'))
from build import check_pack
from review import load, default_review

MANIFEST = (NATIVE / 'review.json').read_bytes()
REVIEW = json.loads(MANIFEST)
# SwiftGodotKit v4.7.3.1 Package.swift. No download occurs while building Runner.
DIGESTS = {
    'runtime.zip': '20610e7d5c52302481a51e9fc020fd68a6b113e9ad19e2c5e602ab5d1c330f37',
    'desktop.zip': 'dda4992c4c5abc8de7af49c3a1465e966aed74b3c0599c48544a333b9a94589e',
    'COPYRIGHT.txt': 'cb1980c88089573bcacd7221d777c689bb8bbd778799f24c27fca0fe5f774d6d',
    'game.pck': REVIEW['pack'],
    'Orbit.gd': REVIEW['script'],
}


def verified(name, path=None):
    source = path or CACHE / name
    if source.is_symlink() or not source.is_file():
        raise ValueError(f'Missing {source}. Run ios/prepare-godot.sh with the official editor.')
    data = source.read_bytes()
    if hashlib.sha256(data).hexdigest() != DIGESTS[name]:
        raise ValueError(f'Unexpected digest for {name}')
    if name == 'game.pck':
        check_pack(data, REVIEW['pack'])
    return data


def extract(dst, desktop=False):
    name = 'desktop.zip' if desktop else 'runtime.zip'
    arch = 'macos-arm64_x86_64' if desktop else 'ios-arm64'
    runtime = 'libgodotkit.dylib' if desktop else 'libgodotkit.a'
    with zipfile.ZipFile(io.BytesIO(verified(name))) as archive:
        def read(item):
            return archive.read(f'libgodot.xcframework/{arch}/{item}')
        (dst / 'core/extension').mkdir(parents=True, exist_ok=True)
        (dst / 'core/extension/gdextension_interface.gen.h').write_bytes(read('Headers/gdextension_interface.gen.h'))
        (dst / 'libgodot.h').write_bytes(read('Headers/libgodot.h'))
        (dst / runtime).write_bytes(read(runtime))


def stage(bundle):
    # review.py stages an empty candidate before atomically replacing the
    # previous resources, including any stale Web templates.
    if os.getenv('PHUB_IOS_GODOT_NATIVE') != '1':
        return
    rows = [r for r in load(default_review()) if r['engine'] == 'Godot' and r['bundle'] == REVIEW['catalog']]
    if len(rows) != 1:
        raise ValueError('The iOS text pack must be paired with one reviewed catalog entry')
    script = verified('Orbit.gd', NATIVE / 'Orbit.gd')
    pack = verified('game.pck')
    # The engine MIT notice is identical across versions. Vendor notices
    # come from the actual runtime tag, not the earlier export template.
    notice = (HERE.parent / 'android/app/src/main/assets/licenses/godot-4.4.1.txt').read_bytes()
    copyright_text = verified('COPYRIGHT.txt')
    engine = bundle / 'PHubOrbit'
    engine.mkdir()
    (engine / 'Orbit.gd').write_bytes(script)
    (engine / 'LICENSE-Godot.txt').write_bytes(notice.split(b'\n\nGodot Engine\n')[0] +
        b'\n\n' + copyright_text + b'\n\n' + (NATIVE / 'LICENSE-SwiftGodotKit.txt').read_bytes())
    slug = rows[0]['id']
    package = bundle / 'PHubApps' / slug
    package.mkdir(parents=True, exist_ok=True)
    (package / (slug + '.pck')).write_bytes(pack)
    (engine / 'version').write_bytes(MANIFEST)


if __name__ == '__main__':
    if sys.argv[1] == '--verify':
        verified(sys.argv[2], Path(sys.argv[3]))
    elif sys.argv[1] in ('--extract', '--desktop'):
        extract(Path(sys.argv[2]), sys.argv[1] == '--desktop')
    else:
        stage(Path(sys.argv[1]))
