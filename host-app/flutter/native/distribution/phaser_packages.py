"""Resolve only locally approved packages and verify the exact indexed tree."""
from hashlib import sha256
import json
import os
from pathlib import Path
from review import default_review, load


def index(directory):
    entries = []
    if not directory.is_dir() or directory.is_symlink():
        raise ValueError(f"Missing or invalid directory: {directory}")
    for path in directory.rglob("*"):
        if path.is_symlink() or not (path.is_file() or path.is_dir()):
            raise ValueError(f"Unexpected package entry: {path}")
        if path.is_file():
            data = path.read_bytes()
            entries.append([path.relative_to(directory).as_posix(), len(data), sha256(data).hexdigest()])
    return json.dumps(sorted(entries), ensure_ascii=False, separators=(",", ":")).encode()


def packages(catalog, root, override=None, staged=False):
    rows = [r for r in catalog if r['engine'] == 'Phaser']
    if override and len(rows) != 1:
        raise ValueError('PHUB_STARS_DIR requires one approved package')
    result = []
    for row in rows:
        base = override or root/row['id']
        game = index(base)
        if (sha256(game).hexdigest() != row['bundle'] or base.with_suffix('.index.json').read_bytes() != game
                or (not staged and base.with_suffix('.sha256').read_text().strip() != row['bundle'])):
            raise ValueError('Untrusted Phaser package: ' + row['id'])
        result.append((row, base, game))
    return result


def configured(flutter, fallback=False):
    catalog = load(default_review())
    rows = [r for r in catalog if r['engine']=='Phaser']
    root = flutter/os.getenv('PHUB_PHASER_PACKAGES','../../../artifacts/phaser-native')
    override = os.getenv('PHUB_STARS_DIR')
    if override:
        return packages(rows, root, flutter/override)
    if 'PHUB_PHASER_PACKAGES' not in os.environ:
        if len(rows)==1 and not (root/rows[0]['id']).exists() and (root/'stars').exists():
            return packages(rows, root, root/'stars')
        if fallback and all(not (root/r['id']).exists() for r in rows):
            return packages(rows, flutter/'build/phaser-resources/games', staged=True)
    return packages(rows, root)
