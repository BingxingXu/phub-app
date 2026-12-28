"""Verify the reviewer-selected Canvas index, then prepare or attach a detached signature."""
import hashlib
import json
from pathlib import Path
import re
import sys

import approval
from review import unique


def require(ok):
    if not ok:
        raise ValueError("Invalid Canvas decision, package or review catalog")


def read(path):
    return json.loads(path.read_bytes(), object_pairs_hook=unique)


def message(catalog, decision, folder):
    grant = read(decision)
    require(set(grant) == {'appId','releaseId','buildId','index','validFrom','expires'})
    ids = [grant[k] for k in ('appId','releaseId','buildId')]
    for uid in ids:
        require(re.fullmatch(r'[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}', uid))
    start, end = grant['validFrom'], grant['expires']
    require(ids[1] != ids[2] and type(start) is int and type(end) is int and
            0 < start < end < 2**63 and end-start <= 90*86400)
    pins = read(catalog).get(ids[0])
    require(grant['index'] in (pins if isinstance(pins,list) else [pins]))
    require(folder.is_dir() and not folder.is_symlink())
    files = []
    total = 0
    for path in folder.rglob('*'):
        require(not path.is_symlink())
        if path.is_dir():
            continue
        name = path.relative_to(folder).as_posix()
        parts = name.split('/')
        require(path.is_file() and len(name) <= 240 and len(files) < 256 and
                all(re.fullmatch(r'[A-Za-z0-9_@-][A-Za-z0-9_@.-]{0,199}', part) for part in parts) and
                (len(parts)==1 or parts[0] in ('assets','src','libs')))
        size = path.stat().st_size
        total += size
        require(total <= 32 << 20)
        files.append([name,size,hashlib.sha256(path.read_bytes()).hexdigest()])
    index = hashlib.sha256(json.dumps(sorted(files),separators=(',',':')).encode()).hexdigest()
    require(index == grant['index'])
    spec = read(folder/'phub-game.json')
    game = spec['miniGame']
    config = read(folder/'game.json')
    require(config.get('mediaHosts',[]) == [])
    require(spec['entrypoint'] == 'game.js' and (folder/'game.js').stat().st_size > 0 and
            game['engine'] == 'phaser' and game['engineVersion'] == '3.90.0' and game['protocol'] == 1 and
            game['mode'] == 'game' and game['renderer'] == 'canvas2d' and game['webOnly'] is False and
            len(game['requires']) == 5 and set(game['requires']) == {'canvas2d','image','touch','audio','phaser-native-v1'} and
            game['deviceOrientation'] == config['deviceOrientation'] == 'landscape')
    return '|'.join(['phub-canvas-v1',*ids,index,str(start),str(end)]).encode('ascii')


if __name__ == '__main__':
    if len(sys.argv) not in (4,6):
        sys.exit('canvas_approval.py public-phaser.json decision.json directory [canvas-review-key.txt signature.der]')
    data = message(*map(Path,sys.argv[1:4]))
    if len(sys.argv) == 6:
        key = Path(sys.argv[4]).read_text().strip()
        require(re.fullmatch('3059301306072a8648ce3d020106082a8648ce3d03010703420004[a-f0-9]{128}',key))
        signature = Path(sys.argv[5]).read_bytes()
        approval.attach(data,bytes.fromhex(key[-130:]),signature)
        data += b'|' + signature.hex().encode('ascii')
    sys.stdout.buffer.write(data)
