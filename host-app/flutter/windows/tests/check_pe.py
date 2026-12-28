"""Check x64 helper import descriptors and subsystem with no extra packages."""
from pathlib import Path
from struct import unpack_from
import sys


def inspect(path):
    data = path.read_bytes()
    offset, = unpack_from('<I', data, 0x3c)
    signature, machine, count, _, _, _, size, _ = unpack_from('<4sHHIIIHH', data, offset)
    assert signature == b'PE\x00\x00' and machine == 0x8664, path
    header = offset + 24
    assert unpack_from('<H', data, header)[0] == 0x20b
    subsystem, = unpack_from('<H', data, header + 68)
    assert subsystem == (3 if path.stem in ('PHubSmoke', 'PHubWebStoreTest') else 2), (path, subsystem)
    sections = [unpack_from('<IIII', data, header + size + index * 40 + 8)
                for index in range(count)]

    def raw(rva):
        for _, start, length, position in sections:
            if start <= rva < start + length:
                return position + rva - start
        raise ValueError(f'RVA not found: {rva}')

    imports = set()
    offset = raw(unpack_from('<I', data, header + 120)[0])
    while name := unpack_from('<I', data, offset + 12)[0]:
        imports.add(data[raw(name):].split(b'\0', 1)[0].decode().lower())
        offset += 20
    assert imports and not any('flutter' in name for name in imports), imports
    assert ('phub_phaser.dll' in imports) == (path.stem == 'PHubPhaser')
    if path.stem == 'PHubWeb':
        from hashlib import sha256
        import runpy
        review = runpy.run_path(str(Path(__file__).resolve().parents[1] / 'helpers/review.py'))
        games = [row for row in review['load']() if row['engine'] == 'Web']
        sdk = path.with_name('minigame.js').read_bytes()
        assert games and sdk in data and b'phubGamePort' in sdk
        for index, game in enumerate(games):
            document = path.with_name(f'entry-{101 if not index else 102 + index}.html').read_bytes()
            assert sha256(document).hexdigest() == game['bundle'] and document in data
    print(path.name, *sorted(imports))


if __name__ == '__main__':
    for item in sys.argv[1:]:
        inspect(Path(item))
