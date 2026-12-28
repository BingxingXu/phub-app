"""Embed the Android lifecycle implementation without building JNI for other targets."""
import json
from pathlib import Path

root = Path(__file__).resolve().parent
jni = (root.parent / 'quickjs-jni.c').read_text()
body = jni.split('static const char PHUB_BOOTSTRAP_SOURCE[] =', 1)[1]
lines = []
for line in body.strip().splitlines():
    lines.append(json.loads(line.strip().removesuffix(';')))
    if line.endswith(';'):
        break
bootstrap = ''.join(lines)
assert bootstrap.endswith('})();\n') and 'if (restricted)' in bootstrap
driver = (root / 'service.js').read_text()
assert driver.count('// ANDROID_BOOTSTRAP') == 1
source = driver.replace('// ANDROID_BOOTSTRAP', bootstrap)
print('static const char service_driver[] =')
for line in source.splitlines(keepends=True):
    print(json.dumps(line))
print(';')
