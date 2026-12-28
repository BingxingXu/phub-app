"""Stage audited HTML packages with one build of the bundled SDK."""
from pathlib import Path
import os
import subprocess
import sys
import tempfile

here = Path(__file__).resolve().parent
sys.path.insert(0,str(here.parent/'distribution'))
from review import default_review, load, stage_web

rows = [r for r in load(default_review()) if r['engine']=='Web']
if not rows:
    sys.exit(0)
root = Path(os.environ.get('PHUB_WEB_PROJECTS', here.parents[4]/'examples/minigames'))
target = Path(sys.argv[1])
legacy = os.environ.get('PHUB_MEOW_HTML')
if legacy and len(rows) != 1:
    sys.exit('Use PHUB_WEB_PROJECTS when staging multiple packages')
sdk = here.parents[3]/'sdk/minigame/src/android-adapter.ts'
with tempfile.TemporaryDirectory() as directory:
    bundle = Path(directory)/'minigame.js'
    subprocess.run(['bun','build',str(sdk),'--target=browser','--format=iife',
                    '--outfile',str(bundle)],check=True)
    stage_web(rows,target,root,bundle.read_bytes(),Path(legacy) if legacy else None)
