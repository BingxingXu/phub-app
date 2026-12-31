from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
import zipfile

from host_boundary import HOST, inspect_package, sources, violations


class Boundary(unittest.TestCase):
    def test_android_scoreboard_transport_is_test_only(self):
        path = 'flutter/android/app/src/main/java/com/mydeepdesign/phub/RigTurn.kt'
        for line in ('session.client.call("score_get", args)', 'register("score_set")',
                     'ScoreboardHost(activity)'):
            self.assertTrue(violations(path, line))
        self.assertFalse(violations(path, 'client.call(tool.name, args)'))
        self.assertFalse(any(violations(path, line) for line in (HOST/path).read_text().splitlines()))

    def test_android_variants_are_scanned_for_fixed_service_ids(self):
        production = set(sources())
        for name in ('communityDebug/java/com/mydeepdesign/phub/ExampleActivity.kt',
                     'release/java/com/mydeepdesign/phub/SparklingVariantHooksImpl.kt'):
            path = HOST/'flutter/android/app/src'/name
            self.assertIn(path, production, name)
            self.assertFalse(any(violations(path.as_posix(), line) for line in path.read_text().splitlines()))

    def test_worker_error_ids_are_not_application_ids(self):
        worker = 'native/service-runtime/quickjs-jni.c'
        zero = '00000000-0000-0000-0000-000000000000'
        self.assertFalse(violations(worker, zero))
        self.assertTrue(violations(worker, zero + ' 11111111-1111-4111-8111-111111111111'))
        self.assertTrue(violations('native/service-runtime/video/src/demo.rs', zero))

    def test_runtime_loaders_are_scanned(self):
        production = set(sources())
        for name in ('native/phaser-runtime/js/host.js', 'native/phaser-runtime/src/runtime.c',
                     'native/phaser-runtime/src/android_gl.rs', 'native/service-runtime/quickjs-jni.c',
                     'native/service-runtime/video/service.js', 'flutter/ios/GodotNative/Runtime.mm',
                     'flutter/ios/GodotNative/Instance.h', 'flutter/android/app/src/main/assets/video-hooks/brightness.js'):
            self.assertIn(HOST/name, production, name)
            self.assertTrue(violations(name, 'if (app === "bililite") return'))
        self.assertNotIn(HOST/'native/phaser-runtime/tests/host.js', production)

    def test_platform_staging_drops_legacy_device_files(self):
        for script in ("native/embed.sh", "ios/packages.sh", "windows/CMakeLists.txt"):
            source = (HOST / "flutter" / script).read_text()
            self.assertNotIn("PHUB_DEVICE_PACKAGE_DIR", source)
            for name in ("device-service.json", "device-defines.json"):
                self.assertRegex(source, r"(?:rm -f|file\(REMOVE).*" + name.replace(".", r"\."))


    def test_product_guards_are_line_specific(self):
        for sample in ("assert.equal(spec.rulesVersion, 'radio-v1');", '[prompt isEqual:@"/score"]', 'when (id) { "6abcb3f1-d357-4755-93e8-8b8940afac78" -> run() }',
                       'window.phubSnapshot?.phase', '#tools button', 'dialog a.button', '成功解锁', '损失一条生命', '闯关成功', 'event.remainingInspections', '已公开证据', '初始调档', '剩余调档',
                       'if (name == "ice-x")', 'https://a.oss-us-west-1.aliyuncs.com',
                       'from("src/androidTest/assets/game")'):
            self.assertTrue(violations('flutter/windows/helpers/business/roles.cpp',sample))
        self.assertFalse(violations('debug-verifier-overlay/HostBleBroker.kt',
                                    'UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")'))

    def test_device_review_is_data_only(self):
        build = (HOST/'flutter/android/app/build.gradle.kts').read_text()
        self.assertNotIn('getByName("official").java.srcDir', build)
        self.assertIn('PHUB_DEVICE_PROFILE_DIGESTS', build)
        self.assertFalse(any(path.name == 'DeviceProtocol.kt' for path in sources()))
        self.assertFalse((HOST / "package-service.ts").exists())
        for token in ('SKG_SERVICE_DIR', 'SKG-BLEK52', 'SkgDeviceProfile.identify(snapshot)', 'SkgFrame.build(cmd, data)', 'SkgFrameStream()'):
            self.assertTrue(violations('debug-verifier-overlay/HostBleBroker.kt', token))
        self.assertFalse(violations('debug-verifier-overlay/HostBleBroker.kt', 'spec.identify(snapshot)'))

    def test_godot_bootstraps_use_the_project_scene(self):
        production = set(sources())
        for name in ("flutter/ios/GodotNative/Orbit.gd", "flutter/native/godot/PhubGame.gd"):
            self.assertIn(HOST/name, production)
            self.assertTrue(violations(name,'change_scene_to_file("res://main.tscn")'))
            self.assertFalse(violations(name,'ProjectSettings.get_setting("application/run/main_scene")'))

    def test_driver_packages_and_local_defines_stay_out_of_archives(self):
        with TemporaryDirectory() as directory:
            package = Path(directory)/'sample.zip'
            blocked = ['Payload/Host.app/device-service.json', 'data/device-defines.json',
                       'assets/skg/service.js', 'My.app/Contents/Resources/DEVICE-SERVICE.JSON']
            with zipfile.ZipFile(package,'w') as archive:
                for path in blocked + ['data/services.json', 'library/art.json']:
                    archive.writestr(path, '[]' if path.endswith('/services.json') else '{}')
            self.assertEqual(inspect_package(package),blocked)

    def test_demo_staging_is_independent_of_app_checkout(self):
        for relative in ('native/distribution/review.py', 'windows/helpers/lynx/CMakeLists.txt'):
            path = HOST / 'flutter' / relative
            self.assertIn(path, set(sources()))
            self.assertNotIn('miniapps/service-demo', path.read_text())
            self.assertTrue(violations(str(path), 'miniapps/service-demo/src/service-dependencies.json'))
        with TemporaryDirectory() as directory:
            package = Path(directory) / 'host.zip'
            demo = ['data/service-dependencies.json','PHubServiceDemo.exe',
                    'App.app/PHubApps/service-dependencies.json',
                    'Helper.app/Contents/Resources/service-dependencies.json']
            with zipfile.ZipFile(package,'w') as archive:
                for entry in demo + ['other/service-dependencies.json']:
                    archive.writestr(entry, '')
            self.assertEqual(inspect_package(package), demo)

    def test_private_build_inputs_stay_out_of_archives(self):
        blocked = ['assets/.env', r'assets\dev\.ENV.production', 'assets/client.env',
                   'Payload/Host.app/team.p12', 'bin/private.pfx', 'data/debug.KEYSTORE',
                   'assets/backup.jks', 'assets/signing.key', 'config/key.properties',
                   'local.properties', 'assets/output-metadata.json', 'assets/mapping.txt',
                   'res/raw/upload.pem', 'data/app.android-arm64.symbols', 'assets/app.1.map.json']
        allowed = ['assets/licenses/NOTICE', 'data/hotkeys.json', 'data/mapping.txt.bak.example',
                   'Resources/user.env.example', 'META-INF/CERT.RSA', 'assets/keyboard.txt']
        with TemporaryDirectory() as directory:
            package = Path(directory)/'build.zip'
            with zipfile.ZipFile(package,'w') as archive:
                for name in blocked + allowed:
                    archive.writestr(name, 'data')
            self.assertEqual(inspect_package(package), blocked)

    def test_embedded_demo_is_rejected_even_without_a_resource_name(self):
        root = HOST.parent/'shared/fixtures/android'
        page = (root/'example-miniapp/main.lynx.bundle').read_bytes()
        code = (root/'example-service/service.js').read_bytes()
        blocked = ['Payload/Host.app/Host', 'bin/runner.dll', 'lib/arm64-v8a/libhost.so']
        with TemporaryDirectory() as directory:
            package = Path(directory)/'build.zip'
            with zipfile.ZipFile(package,'w',compression=zipfile.ZIP_DEFLATED) as archive:
                archive.writestr(blocked[0], b'MZ' + page)
                archive.writestr(blocked[1], b'x' * (1024 * 1024 - 120) + code + b'end')
                archive.writestr(blocked[2], b'x' * (1024 * 1024 - 31) + page)
                archive.writestr('bin/common.dll', b'phub_demo_template' + page[:64])
                archive.writestr('bin/empty', b'')
            self.assertEqual(inspect_package(package), blocked)

    def test_catalog_inputs_do_not_select_a_specific_project(self):
        for name in ('native/distribution/review.py','android/tools/prepare_flutter_samples.ts'):
            path = HOST/'flutter'/name
            self.assertNotIn('miniapps/arcade', path.read_text())
            self.assertIn('preview-catalog.json', path.read_text())

    def test_clean_apple_build_rejects_orphaned_packages_without_catalog(self):
        with TemporaryDirectory() as directory:
            package = Path(directory)/'Host.ipa'
            blocked = ['Payload/Host.app/PHubApps/removed/main.lynx.bundle',
                       'Payload/Host.app/PHubApps/web/index.html',
                       'Payload/Host.app/PHubApps/scene/scene.pck',
                       'Payload/Host.app/PHubApps/game/stars.plist',
                       'Payload/Host.app/PHubApps/removed.png',
                       'Payload/Host.app/PHubOrbit/godot.wasm']
            with zipfile.ZipFile(package,'w') as archive:
                for entry in blocked + ['Payload/Host.app/PHubApps/services.json', 'Help/index.html']:
                    archive.writestr(entry, '[]' if entry.endswith('/services.json') else '')
            self.assertEqual(inspect_package(package), blocked)

    def test_archives_reject_service_payloads_and_game_assets_without_catalog(self):
        blocked = ['assets/example-miniapp/service-dependencies.json',
                   'base/assets/example-service/manifest.json',
                   'assets/media-session.lynx.bundle', 'assets/sample/service.js',
                   'base/assets/vendor/api.json', 'Payload/App.app/example/service.js',
                   'Host.app/Contents/Resources/counter/api.json',
                   'PHub Lynx.app/Contents/Resources/demo/main.lynx.bundle',
                   'PHub Web.app/Contents/Resources/site/index.html',
                   'PHub Phaser.app/Contents/Resources/games/sample/game.js',
                   'example.app/Contents/Resources/game.pck',
                   r'win\godot\sample\game.pck', 'godot/site/override.cfg',
                   'Host.app/Contents/Resources/counter/app.json']
        allowed = ['assets/phaser-runtime/host.js', 'Help/index.html',
                   'Host.app/Contents/Resources/LynxResources.bundle/index.html',
                   'godot/PhubGame.gd', 'assets/companion.lex']
        with TemporaryDirectory() as directory:
            package = Path(directory)/'build.zip'
            with zipfile.ZipFile(package,'w') as archive:
                for name in blocked + allowed:
                    archive.writestr(name, 'demo')
            self.assertEqual(inspect_package(package), blocked)

    def test_only_empty_service_registries_can_ship_in_clean_archives(self):
        with TemporaryDirectory() as directory:
            package = Path(directory)/'build.zip'
            for data in ['[]\n', '[{"slug":"removed"}]', '{}', '', '[', ' '*65536+'[]']:
                with self.subTest(data=data[:20]), zipfile.ZipFile(package,'w') as archive:
                    names = ['Payload/App.app/PHubApps/services.json',
                             'Helper.app/Contents/Resources/services.json',
                             'data/services.json', r'Win\Data\SERVICES.JSON']
                    for name in names + ['docs/services.json']:
                        archive.writestr(name, data)
                self.assertEqual(inspect_package(package), [] if data=='[]\n' else names)

    def test_clean_distribution_does_not_embed_previews(self):
        with TemporaryDirectory() as directory:
            package = Path(directory) / 'base.apk'
            with zipfile.ZipFile(package,'w') as archive:
                archive.writestr('assets/companion.lex','test')
            self.assertFalse(inspect_package(package))
            with zipfile.ZipFile(package,'a') as archive:
                archive.writestr('assets/flutter_assets/assets/ice-x.png','')
                archive.writestr('assets/apps/catalog.json','')
            self.assertEqual(len(inspect_package(package)),2)
