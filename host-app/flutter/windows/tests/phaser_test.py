from hashlib import sha256
import json
import os
from pathlib import Path
import runpy
from subprocess import run
from tempfile import TemporaryDirectory

root=Path(__file__).resolve().parents[1]
api=runpy.run_path(str(root/'helpers/phaser_assets.py'))
with TemporaryDirectory() as tmp:
    out=Path(tmp)
    packages=[]
    for name,code,sound,width,height in [('one','first','bell',800,600),('two','second','gong',360,640)]:
        folder=out/name
        folder.mkdir()
        index=[]
        for key,data in sorted([('game.js',code),(sound+'.wav',sound),('extra.wav','private')]):
            (folder/key).write_text(data)
            index.append([key,len(data),sha256(data.encode()).hexdigest()])
        digest=sha256(json.dumps(index,separators=(',',':')).encode()).hexdigest()
        row=dict(id=name,title=name,engine='Phaser',bridge='snapshot',bundle=digest,
                 viewport=dict(width=width,height=height),audio=[sound+'.wav'])
        packages.append((row,folder))
    web=dict(id='web-a',title='Web',engine='Web',bridge='ready',bundle='a'*64)
    (out/'catalog.json').write_text(json.dumps([row for row,_ in packages]+[web,dict(web,id='web-b',bundle='b'*64)]))
    review=api['REVIEW']
    review['generate'](review['load'](out/'catalog.json'),out)
    api['emit'](out,{'engine.js':b'trusted'},packages)
    rows=[row for row,_ in packages]
    signed=review['phaser_review'](rows)
    assert signed != review['phaser_review']([dict(rows[0],audio=[]),rows[1]])
    assert signed != review['phaser_review']([dict(rows[0],viewport=dict(width=1280,height=640)),rows[1]])
    assert signed in (out/'reviewed.cmake').read_text()
    (folder/'game.js').write_text('changed')
    try:
        api['read_game'](row,folder)
    except ValueError:
        pass
    else:
        raise AssertionError('modified bytes accepted')
    run([os.environ.get('CXX','c++'),'-std=c++17','-Wall','-Wextra','-Werror',
         '-I'+str(out),'-I'+str(root/'../../native/phaser-runtime/include'),
         root/'helpers/phaser_package.cpp',root/'tests/phaser_contract.cpp','-o',out/'test'],check=True)
    run([out/'test'],check=True)
print('PASS reviewed Phaser resources, callbacks, viewport and Web selection')
