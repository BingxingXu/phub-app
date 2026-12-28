"""Validate the exact two reviewed JSON files before embedding them as data."""
from hashlib import sha256
import json
from pathlib import Path
import sys


def unique(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError("duplicate key in media metadata")
    return obj


def read(path, digest):
    if path.is_symlink() or not path.is_file() or path.stat().st_size > 1048576:
        raise ValueError("invalid media metadata")
    data = path.read_bytes()
    if sha256(data).hexdigest() != digest:
        raise ValueError("unreviewed media metadata")
    text = data.decode("utf-8")
    obj = json.loads(text, object_pairs_hook=unique)
    # Escape source delimiters, including newlines, without changing JSON bytes.
    return obj, json.dumps(text, ensure_ascii=False)


def stage(app, manifest, policy, manifest_digest, policy_digest):
    doc, source = read(manifest, manifest_digest)
    rules, ceiling = read(policy, policy_digest)
    if rules.get("app") != app or doc.get("storage") is not True:
        raise ValueError("media review belongs to another package or lacks storage")
    caps = doc.get("hostCapabilities", {})
    for items in [doc["networkHosts"], doc["mediaDomains"], caps["required"], caps["optional"]]:
        if not isinstance(items, list) or not all(isinstance(v, str) and v for v in items):
            raise ValueError("invalid consent list")
    return '{' + json.dumps(app) + ',' + source + ',' + ceiling + '},\n'


if __name__ == "__main__":
    _, app, manifest, policy, md, pd, output = sys.argv
    Path(output).write_bytes(stage(app, Path(manifest), Path(policy), md, pd).encode())
