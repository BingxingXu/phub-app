"""Check production sources and optionally a preview-free ZIP/APK/IPA."""
from pathlib import Path
import re
import sys
import zipfile

HOST = Path(__file__).resolve().parents[1] / 'host-app'
TARGETS = ('native/phaser-runtime/src','native/phaser-runtime/android','native/phaser-runtime/include',
           'native/phaser-runtime/js','native/service-runtime','flutter/ios/GodotNative','plugins','native/rig-runtime','debug-verifier-overlay','flutter/lib','flutter/ios/Runner','flutter/ios/LynxHost',
           'flutter/macos/Runner','flutter/windows/helpers','flutter/windows/runner','flutter/native',
           'flutter/android/app/src/main','flutter/android/app/src/community','flutter/android/app/src/flutterHost',
           'flutter/android/app/src/communityDebug','flutter/android/app/src/communityRelease',
           'flutter/android/app/src/official','flutter/android/app/src/officialRelease','flutter/android/app/src/release')
CODE = {'.js','.mjs','.html','.c','.rs','.kt','.java','.m','.mm','.swift','.cpp','.h','.hpp','.dart','.xml','.kts'}
LITERAL = re.compile(
    r'(?<![a-z0-9])[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}|'
    r'"/score"|radio-v1|silent-seven|ice-x\b|bililite|libretv|meow-html|orbit-tap|phaser-stars|videoforge|'
    r'res://main\.tscn|'
    r'SKG_SERVICE_DIR|SKG-BLEK52|\bSkg(?:DeviceProfile|Frame(?:Stream)?)?\b|phubSnapshot\??\.phase|#tools button|dialog a\.button|成功解锁|损失一条生命|闯关成功|静音七秒|侦探席|剩余调档|初始调档|已公开证据|remainingInspections|黑猫换牌|接星星|点亮星环|aliyuncs\.com|cloudflarestorage\.com|'
    r'miniapps[/\\]service-demo[/\\]|src/(?:androidTest|test)/assets/|[/\\]minigames[/\\]',re.I)
# Only pre-existing storage migrations, Bluetooth SIG identifiers and the
# platform avatar service and the exact R2 download validator. Never exempt a whole file.
COMPAT = {
    # Storage provider suffix only, never an application bucket or tenant.
    'native/rig-runtime/src/tasks/media.rs': (
        'host.strip_suffix(".r2.cloudflarestorage.com")',
        'const LINK: &str = "https://0123456789abcdef0123456789abcdef.r2.cloudflarestorage.com/file?X-Amz-Signature=a%2Bb";',
    ),
    'flutter/windows/helpers/business/task_download.h': ('host.substr(32)!=".r2.cloudflarestorage.com"',),
    # Sentinel for malformed worker requests, never an installed identity.
    'native/service-runtime/quickjs-jni.c': ('00000000-0000-0000-0000-000000000000',),
    # Old environment alias selects all reviewed media previews.
    'flutter/native/distribution/review.py': ("os.getenv('PHUB_IOS_BILILITE')",),
    'flutter/android/app/build.gradle.kts': ('exclude("skg/**")',),
    'flutter/native/distribution/ReviewedApp.swift': ('static let legacyWireCommand = "/score"',),
}
for path in ('debug-verifier-overlay/AvatarServiceContract.kt','flutter/lib/host/services/business.dart',
             'flutter/lib/host/services/service_catalog.dart'):
    COMPAT[path] = ('74e207ce-cac6-4e55-b582-c8648abc5cc9',)


# The native counter protocol remains active on Apple and Windows. Only the
# Android instrumentation lab should bind that protocol to its sample service.
ANDROID_FIXTURE = re.compile(r'\b(?:score_get|score_set|ScoreboardHost)\b', re.I)


def violations(path, line):
    if path.endswith(('.kt', '.java')) and ANDROID_FIXTURE.search(line):
        return ANDROID_FIXTURE.findall(line)
    for allowed in COMPAT.get(path, ()):
        line = line.replace(allowed,'')
    return [s for s in LITERAL.findall(line) if not s.lower().endswith('-0000-1000-8000-00805f9b34fb')]


PREVIEW = re.compile(
    r'(^|/)(assets/(?:apps|skg|example-miniapp|example-service)/|device-(?:service|defines)\.json$|preview-catalog\.json$|service-demo\.enabled$|'
    r'PHubApps/(?:[^/]+/[^/]+|[^/]+\.png)$|PHubOrbit/[^/]+$|'
    r'(?:assets|Resources|[^/]+\.app)/[^/]+/(?:api\.json|service\.js)$|'
    r'Resources/(?:games/.+|game\.pck|[^/]+/(?:app|capabilities)\.json)$|'
    r'PHub Web\.app/Contents/Resources/[^/]+/(?:index\.html|minigame\.js)$|'
    r'godot/[^/]+/(?:game\.pck|override\.cfg)$|'
    r'PHubServiceDemo\.exe$|(?:data|Resources|PHubApps)/service-dependencies\.json$|'
    r'(ice-x|star|phaser-stars)\.png$|(?:vf|media-session|main)\.lynx\.bundle$)', re.I)
BUILD_INPUT = re.compile(
    r'(^|/)(?:\.env(?:\.[^/]*)?|[^/]+\.env|[^/]+\.(?:p12|pfx|jks|keystore|key|pem|symbols|idsig)|'
    r'key\.properties|local\.properties|output-metadata\.json|mapping\.txt|app\.[^/]+\.map\.json)$',
    re.I)
REGISTRY = re.compile(r'(^|/)(?:data|Resources|PHubApps)/services\.json$', re.I)


def embeds_demo(archive, entry, payloads):
    # Rust include_bytes! leaves the page or service inside the executable.
    # Keep enough overlap for a payload split across decompression buffers.
    candidates = [data for data in payloads if len(data) <= entry.file_size]
    if not candidates:
        return False
    overlap = max(map(len, candidates)) - 1
    tail = b""
    with archive.open(entry) as stream:
        while chunk := stream.read(1024 * 1024):
            block = tail + chunk
            if any(data in block for data in candidates):
                return True
            tail = block[-overlap:] if overlap else b""
    return False


def inspect_package(package):
    blocked = []
    fixtures = HOST.parent/'shared/fixtures/android'
    payloads = [(fixtures/name).read_bytes() for name in (
        'example-miniapp/main.lynx.bundle', 'example-service/service.js')]
    if not all(payloads):
        raise ValueError("empty demo fixture")
    with zipfile.ZipFile(package) as archive:
        for entry in archive.infolist():
            name = entry.filename.replace('\\', '/')
            if PREVIEW.search(name) or BUILD_INPUT.search(name):
                blocked.append(entry.filename)
            elif REGISTRY.search(name):
                # Check each member, including duplicate names. A clean build
                # may contain an empty array with JSON whitespace only.
                if entry.file_size > 65536 or not re.fullmatch(
                        rb'[ \t\r\n]*\[[ \t\r\n]*\][ \t\r\n]*', archive.read(entry)):
                    blocked.append(entry.filename)
            elif embeds_demo(archive, entry, payloads):
                blocked.append(entry.filename)
    return blocked


SKIP_DIRS = {'build', 'generated', 'test', 'tests', 'androidTest', '.quickjs', 'target'}


def sources():
    for target in TARGETS:
        for path in (HOST/target).rglob('*'):
            if path.suffix not in CODE or SKIP_DIRS.intersection(path.relative_to(HOST).parts):
                continue
            if path.stem.lower().endswith(('_test','tests')) or path.name.startswith('GeneratedPluginRegistrant'):
                continue
            yield path
    for entry in ('flutter/native/godot/PhubGame.gd','flutter/ios/GodotNative/Orbit.gd',
                  'flutter/android/app/build.gradle.kts','flutter/native/tables.sh',
                  'flutter/native/seven.sh','flutter/native/services/device_package.py','flutter/demo.sh','flutter/native/compile.sh',
                  'flutter/native/distribution/review.py','flutter/windows/helpers/lynx/CMakeLists.txt'):
        yield HOST/entry


if __name__ == '__main__':
    errors = []
    for source in sources():
        relative = source.relative_to(HOST).as_posix()
        for number,line in enumerate(source.read_text().splitlines(),1):
            if violations(relative,line):
                errors.append(f'{relative}:{number} application-specific literal or fixture')
    for arg in sys.argv[1:]:
        errors.extend(f'{arg}: unexpected preview or build input {name}' for name in inspect_package(arg))
    if errors:
        sys.exit('\n'.join(errors))
    print('Host boundary checks passed')
