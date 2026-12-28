"""Exercise the demo install rules with a stub helper and no external miniapps."""
from pathlib import Path
from tempfile import TemporaryDirectory
import os
import subprocess

windows = Path(__file__).resolve().parents[1]
relative = Path('shared/fixtures/android/example-miniapp/service-dependencies.json')
helper = (windows/'helpers/lynx/CMakeLists.txt').read_text()
cleanup = (windows/'CMakeLists.txt').read_text()
cleanup = cleanup[cleanup.index('# A reused installation'):cleanup.index('# Remove legacy device files')]

with TemporaryDirectory() as directory:
    root = Path(directory)
    project = root/'host-app/flutter/windows'
    sub = project/'helpers/lynx'
    sub.mkdir(parents=True)
    fixture = root/relative
    fixture.parent.mkdir(parents=True)
    expected = (windows.parents[2]/relative).read_bytes()
    fixture.write_bytes(expected)
    (project/'CMakeLists.txt').write_text("""
cmake_minimum_required(VERSION 3.14)
project(InstallDemo C)
set(INSTALL_BUNDLE_LIB_DIR "${CMAKE_INSTALL_PREFIX}")
set(INSTALL_BUNDLE_DATA_DIR "${CMAKE_INSTALL_PREFIX}/data")
set(lynx_dest "${CMAKE_INSTALL_PREFIX}")
add_subdirectory(helpers/lynx)
""" + cleanup)
    (sub/'main.c').write_text('int main(void) { return 0; }')
    (sub/'CMakeLists.txt').write_text("""
function(add_lynx_helper target)
  add_executable(${target} main.c)
  set_target_properties(${target} PROPERTIES SUFFIX ".exe")
endfunction()
""" + helper[helper.index('set(PHUB_DEMO_LIB'):].replace('target_link_libraries(PHubServiceDemo', '# stub('))
    dest = root/'installed'
    manifest = dest/'data/service-dependencies.json'
    exe = dest/'PHubServiceDemo.exe'
    def run(*args, failure=False):
        result = subprocess.run(['cmake', *args], capture_output=True, text=True)
        if failure:
            assert result.returncode and 'Unreviewed service dependencies' in result.stderr, result.stderr
        elif result.returncode:
            raise RuntimeError(result.stderr)
    for config, flag in [('Debug','stub'), ('Release','stub'), ('Profile','stub'), ('Debug','')]:
        build = root/(config+flag)
        run('-S',project,'-B',build,f'-DCMAKE_INSTALL_PREFIX={dest}',
            f'-DCMAKE_BUILD_TYPE={config}',f'-DPHUB_DEMO_LIB={flag}')
        manifest.parent.mkdir(parents=True, exist_ok=True)
        manifest.write_bytes(b'stale')
        exe.write_bytes(b'stale')
        if config == 'Debug' and flag:
            run('--build',build,'--config',config)
            # Simulate a repack in the same second, even on slow builders.
            for path in (manifest, exe):
                compiled = next(build.rglob(path.name))
                os.utime(path, ns=(compiled.stat().st_atime_ns, compiled.stat().st_mtime_ns))
        run('--install',build,'--config',config,'--component','Runtime')
        if config == 'Debug' and flag:
            assert manifest.read_bytes() == expected and exe.stat().st_size > 5, (manifest.stat().st_size,exe.stat().st_size)
        else:
            assert not manifest.exists() and not exe.exists()
    # Install into the binary output directory, as in Flutter's default build.
    build = root/'same'
    run('-S',project,'-B',build,f'-DCMAKE_INSTALL_PREFIX={dest}',
        f'-DCMAKE_RUNTIME_OUTPUT_DIRECTORY={dest}','-DCMAKE_BUILD_TYPE=Debug','-DPHUB_DEMO_LIB=stub')
    run('--build',build,'--config','Debug')
    current = exe.read_bytes()
    run('--install',build,'--config','Debug','--component','Runtime')
    assert exe.read_bytes() == current and manifest.read_bytes() == expected
    fixture.write_bytes(expected + b' ')
    run('-S',project,'-B',root/'modified','-DPHUB_DEMO_LIB=stub',failure=True)
print('Demo staging: Debug opt-in, clean installs and digest checks passed')
