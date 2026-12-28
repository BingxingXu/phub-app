"""Build immutable Phaser resource tables. No filesystem access in the runtime."""
from hashlib import sha256
import json
import os
from pathlib import Path
import runpy

HERE = Path(__file__).resolve().parent
REVIEW = runpy.run_path(str(HERE/'review.py'))
require = REVIEW['require']


def read_game(row, folder):
    require(folder.is_dir() and not folder.is_symlink())
    records = {}
    total = 0
    for path in sorted(folder.rglob('*')):
        require(not path.is_symlink())
        if path.is_dir():
            continue
        name = path.relative_to(folder).as_posix()
        require(path.is_file() and len(records)<2048 and len(name)<=512 and '\\' not in name)
        total += path.stat().st_size
        require(total <= 128*1024*1024)
        records[name] = path.read_bytes()
    index = [[name,len(data),sha256(data).hexdigest()] for name,data in sorted(records.items())]
    encoded = json.dumps(index,ensure_ascii=False,separators=(',',':')).encode()
    require(sha256(encoded).hexdigest()==row['bundle'])
    require('game.js' in records and all(name in records for name in row['audio']))
    return records


def emit(out, engine, packages):
    require(len(packages)<=64)
    assets, entries, dispatch = [], [], []
    with (out/'phaser_resources.inc').open('w',encoding='ascii') as code:
        def asset(slot,name,data,audio):
            symbol = 'blob'+str(len(assets))
            code.write(f'static const uint8_t {symbol}[] = {{\n')
            for i in range(0,len(data),64):
                code.write(','.join(map(str,data[i:i+64]))+',\n')
            code.write('0};\n')
            assets.append(f'{{{slot},{json.dumps(name)},{symbol},{len(data)},{str(audio).lower()}}}')
        for name,data in engine.items():
            asset(-1,name,data,False)
        for i,(row,folder) in enumerate(packages):
            for name,data in read_game(row,folder).items():
                asset(i,name,data,name in row['audio'])
            view = row['viewport']
            entries.append(f'{{"{row["id"]}","{row["bundle"]}",{view["width"]},{view["height"]}}}')
            dispatch.append(f'if (!std::strcmp(id,entries[{i}].id) && !std::strcmp(digest,entries[{i}].digest)) return Open<{i}>(host,error,emit);')
        code.write('static const Asset assets[] = {\n'+',\n'.join(assets)+'};\n')
        code.write('static const Entry entries[] = {\n'+',\n'.join(entries or ['{"","",0,0}'])+'};\n')
    (out/'phaser_dispatch.inc').write_text('\n'.join(dispatch)+'\n',encoding='ascii')


def build(runtime,out):
    rows = [r for r in REVIEW['load']() if r['engine']=='Phaser']
    engine = {}
    for name in ('environment.js','phaser.min.js','adapter.js','host.js'):
        data = (runtime/'out/engine'/name).read_bytes()
        if name=='phaser.min.js':
            require(sha256(data).hexdigest()=='e92ddef111ba42e92d316979c732311757093688ea1810591cb7aa2858eba7a7')
        else:
            require(data==(runtime/'js'/name).read_bytes())
        engine[name]=data
    root = Path(os.getenv('PHUB_PHASER_PACKAGES', HERE.parents[4]/'artifacts/phaser-native'))
    packages = []
    for row in rows:
        folder = root/row['id']
        if not packages and not folder.exists():
            folder = Path(os.getenv('PHUB_STARS_DIR', root/'stars'))
        packages.append((row,folder))
    emit(out,engine,packages)
    return rows
