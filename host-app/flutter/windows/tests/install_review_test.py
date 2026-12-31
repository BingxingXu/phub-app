"""Run the production Windows install check without the native toolchain."""
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory
import unittest


WINDOWS = Path(__file__).resolve().parents[1]


@unittest.skipUnless(shutil.which('cmake'), 'CMake required')
class InstallReview(unittest.TestCase):
    def test_reused_installation(self):
        with TemporaryDirectory() as temp:
            root = Path(temp)
            product = root/'Host App'
            review = root/'review'
            review.mkdir()
            source = root/'CMakeLists.txt'
            self.assertIn('include(helpers/install_review.cmake)', (WINDOWS/'CMakeLists.txt').read_text())
            source.write_text(f'''cmake_minimum_required(VERSION 3.14)
project(InstallReview NONE)
set(INSTALL_BUNDLE_LIB_DIR "${{CMAKE_INSTALL_PREFIX}}")
set(review_dir "${{CMAKE_SOURCE_DIR}}/review")
if(enabled)
  set(PHUB_GODOT_TEMPLATE yes)
  set(godot_bridge "${{review_dir}}/PhubGame.gd")
  set(godot_extension "${{review_dir}}/PhubRig.gdextension")
  set(PHUB_GODOT_DLL "${{review_dir}}/phub_rig_runtime.dll")
  install(FILES "${{godot_bridge}}" "${{godot_extension}}" "${{PHUB_GODOT_DLL}}" DESTINATION godot COMPONENT Runtime)
  set(REVIEW_GODOT_IDS example)
  file(SHA256 "${{review_dir}}/game.pck" REVIEW_DIGEST_example)
  set(PHUB_COUNTER_INSTALLED TRUE)
  install(FILES "${{review_dir}}/services.json" DESTINATION data COMPONENT Runtime)
  install(FILES "${{review_dir}}/game.pck" DESTINATION godot/example COMPONENT Runtime)
  install(FILES "${{review_dir}}/example.cfg" DESTINATION godot/example RENAME override.cfg COMPONENT Runtime)
endif()
include("{(WINDOWS/'helpers/install_review.cmake').as_posix()}")
''')
            (review/'services.json').write_text('[{"slug":"test"}]')
            for name in ['PhubGame.gd','PhubRig.gdextension','phub_rig_runtime.dll']:
                (review/name).write_bytes(b'godot')
            (review/'game.pck').write_bytes(b'sample')
            (review/'example.cfg').write_text('example')
            build = root/'build'
            def configure(enabled):
                subprocess.run(['cmake','-S',str(root),'-B',str(build),
                                '-DCMAKE_INSTALL_PREFIX='+str(product),'-Denabled='+enabled],
                               check=True,stdout=subprocess.PIPE)
            def install(reason=None):
                result = subprocess.run(['cmake','--install',str(build),'--component','Runtime'],
                                        capture_output=True,text=True)
                if reason:
                    self.assertNotEqual(result.returncode,0)
                    self.assertIn(reason,result.stderr)
                else:
                    self.assertEqual(result.returncode,0,result.stderr)
            configure('ON')
            install()
            install()
            configure('OFF')
            install('services.json')
            registry = product/'data/services.json'
            self.assertEqual(registry.read_bytes(), (review/'services.json').read_bytes())
            registry.unlink()
            install('godot/example')
            game = product/'godot/example/game.pck'
            self.assertEqual(game.read_bytes(), b'sample')
            game.unlink()
            install('godot/example')
            game.with_name('override.cfg').unlink()
            for asset in ['PhubRig.gdextension','phub_rig_runtime.dll']:
                install('godot/'+asset)
                (product/'godot'/asset).unlink()
            install()
            configure('ON')
            install()
            for name in ['PhubGame.gd','PhubRig.gdextension','phub_rig_runtime.dll']:
                (review/name).write_bytes(b'changed')
                (product/'godot'/name).write_bytes(b'changed')
                install('godot/'+name)
                (review/name).write_bytes(b'godot')
                (product/'godot'/name).write_bytes(b'godot')
            # Reusing the same path must not bless a file changed since configuration.
            (review/'game.pck').write_bytes(b'replaced')
            game.write_bytes(b'replaced')
            install('godot/example/game.pck')
            (review/'game.pck').write_bytes(b'sample')
            game.write_bytes(b'sample')
            extra = product/'godot/retired'
            extra.mkdir()
            (extra/'game.pck').write_bytes(b'extra')
            install('godot/retired')
