"""Pin approved local Phaser packages and bind the built engine to this helper."""
from hashlib import sha256
import json
from pathlib import Path
import sys
import shutil

# This is a trust decision in the host source, not in a downloadable manifest.
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'distribution'))
from phaser_packages import configured, index
games = configured(Path('.'))
if not games:
    sys.exit("No reviewed Phaser packages")
if "--engine" in sys.argv:
    # Capture exactly the tree whose digest we embed. Another platform may
    # rebuild the shared runtime while the macOS linker runs.
    staged = Path("build/phaser-resources")
    if staged.exists():
        shutil.rmtree(staged)
    staged.mkdir()
    for row, base, game in games:
        directory = staged / 'games' / row['id']
        shutil.copytree(base, directory, symlinks=True)
        if index(directory) != game:
            sys.exit("Package changed during build")
        directory.with_suffix('.index.json').write_bytes(game)
    shutil.copytree("../native/phaser-runtime/out/engine", staged / "engine", symlinks=True)
    engine = index(staged / "engine")
    (staged / "engine.index.json").write_bytes(engine)
    Path("build/Trusted.h").write_text(
        f'#define ENGINE_DIGEST @"{sha256(engine).hexdigest()}"\n'
    )

if "--embed" in sys.argv:
    # Compile the checked package into the iOS binary.
    # No runtime filesystem or remote script loader is exposed.
    runtime = Path("../native/phaser-runtime")
    output = Path("build/native/stars_resources.inc")
    output.parent.mkdir(parents=True, exist_ok=True)
    records = []
    for row, base, game in games:
        for name, size, digest in json.loads(game):
            data = (base / name).read_bytes()
            if len(data) != size or sha256(data).hexdigest() != digest:
                sys.exit(f"Changed Stars resource: {name}")
            records.append((row['bundle'], name, data))
    for name in ["environment.js", "phaser.min.js", "adapter.js", "host.js"]:
        data = (runtime / "out/engine" / name).read_bytes()
        if name == "phaser.min.js":
            if sha256(data).hexdigest() != "e92ddef111ba42e92d316979c732311757093688ea1810591cb7aa2858eba7a7":
                sys.exit("Expected trusted Phaser 3.90.0")
        elif data != (runtime / "js" / name).read_bytes():
            sys.exit(f"Rebuild the engine before embedding {name}")
        records.append(("", name, data))
    with output.with_suffix(".tmp").open("w", encoding="ascii", newline="\n") as stream:
        entries = []
        for n, (owner, name, data) in enumerate(records):
            stream.write(f"static const uint8_t bytes{n}[] = {{\n")
            for start in range(0, len(data), 64):
                stream.write(",".join(map(str, data[start:start+64])) + ",\n")
            stream.write("};\n")
            entries.append(f"  {{{json.dumps(owner)}, {json.dumps(name)}, bytes{n}, sizeof(bytes{n})}},\n")
        stream.write("static const Resource resources[] = {\n" + "".join(entries) + "};\n")
    output.with_suffix(".tmp").replace(output)
