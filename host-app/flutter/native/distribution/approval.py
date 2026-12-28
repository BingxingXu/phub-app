"""Prepare the exact bytes for offline signing, or verify and attach a detached signature.
No key generation, implicit selection of a new digest, or publishing.
"""
import base64
import hashlib
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import json
import review


def message(catalog, decision, folder):
    grant = json.loads(decision.read_text(encoding='utf8'), object_pairs_hook=review.unique)
    review.require(set(grant) == {'appId','releaseId','buildId','policy','sha256','bytes','validFrom','expires'})
    ids = [grant[k] for k in ('appId','releaseId','buildId')]
    for uid in ids:
        review.require(re.fullmatch(r'[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}', uid))
    row, = [r for r in review.load(catalog) if r.get('marketId') == ids[0] and 'updateKey' in r]
    review.require(grant['policy'] == review.update_policy(row))
    size, start, end = (grant[k] for k in ('bytes','validFrom','expires'))
    review.require(all(type(n) is int for n in (size,start,end)) and 0 < size <= 4 << 20
                   and 0 < start < end < 2**63 and end - start <= 90*86400)
    web = row['engine'] == 'Web'
    entries = [('index.html', grant['sha256'])] if web else [
        ('app.json', row['manifest']), ('main.lynx.bundle', grant['sha256'])]
    for name, expected in entries:
        path = folder/name
        review.require(not path.is_symlink() and path.is_file() and path.stat().st_size <= 4 << 20)
        data = path.read_bytes()
        review.require(hashlib.sha256(data).hexdigest() == expected)
        if name != 'app.json':
            review.require(len(data) == size)
    text = '|'.join(['phub-web-v1' if web else 'phub-lynx-v1', *ids, grant['policy'], grant['sha256'], str(size), str(start), str(end)])
    return text.encode('ascii'), bytes.fromhex(row['updateKey'])


def attach(data, point, signature):
    review.require(8 <= len(signature) <= 72)
    with tempfile.TemporaryDirectory() as folder:
        public, sig = Path(folder)/'key.der', Path(folder)/'signature'
        # DER SubjectPublicKeyInfo for id-ecPublicKey, prime256v1 and uncompressed point.
        public.write_bytes(bytes.fromhex('3059301306072a8648ce3d020106082a8648ce3d030107034200') + point)
        sig.write_bytes(signature)
        subprocess.run(['openssl','dgst','-sha256','-keyform','DER','-verify',str(public),
                        '-signature',str(sig)],input=data,stdout=subprocess.DEVNULL,check=True)
    return data + b'|' + base64.b64encode(signature)


if __name__ == '__main__':
    if len(sys.argv) not in (4,5):
        sys.exit('approval.py desktop.json approval.json package-directory [signature.der]')
    data, key = message(*map(Path,sys.argv[1:4]))
    if len(sys.argv) == 5:
        data = attach(data, key, Path(sys.argv[4]).read_bytes())
    sys.stdout.buffer.write(data)
