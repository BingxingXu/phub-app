"""Convert the OpenJDK distribution's Mozilla public suffix data to ASCII rules.
The source data is subject to the MPL 2.0 (https://mozilla.org/MPL/2.0/).
Only generated in the local build tree, never downloaded at runtime.
"""
import pathlib
import sys
import zipfile

rules = set()
with zipfile.ZipFile(sys.argv[1]) as archive:
    for item in archive.namelist():
        for line in archive.read(item).splitlines():
            assert line[0] in (0, 1)
            rule = line[1:].decode()
            prefix = "*." if rule.startswith("*.") else "!" if rule.startswith("!") else ""
            rules.add(prefix + rule[len(prefix):].encode("idna").decode())
assert {"com", "co.uk", "github.io", "*.ck", "!www.ck"} <= rules
pathlib.Path(sys.argv[2]).write_text("\n".join(sorted(rules)) + "\n")
