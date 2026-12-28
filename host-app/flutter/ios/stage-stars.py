"""Package the exact pinned game data as a signed, non-executable offline resource."""
from hashlib import sha256
import json
from pathlib import Path
import plistlib
import sys

sys.path.insert(0,str(Path(__file__).resolve().parent.parent/'native/distribution'))
from phaser_packages import configured

for row, base, index in configured(Path('..'), fallback=True):
    entries = {}
    for name, count, digest in json.loads(index):
        file = base / name
        if not file.is_file() or file.is_symlink() or base.resolve() not in file.resolve().parents:
            sys.exit("Invalid Stars resource")
        data = file.read_bytes()
        if count != len(data) or sha256(data).hexdigest() != digest:
            sys.exit("Changed Stars resource")
        entries[name] = data
    destination = Path(sys.argv[1])/row['id']
    destination.mkdir(parents=True, exist_ok=True)
    (destination / "stars.plist").write_bytes(plistlib.dumps(entries, fmt=plistlib.FMT_BINARY))
