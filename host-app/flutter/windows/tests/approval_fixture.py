from pathlib import Path
import hashlib,json,runpy,sys
import subprocess, tempfile, time

def build(d, now, role):
    def openssl(*args):
        subprocess.run(['openssl', *args], check=True)
    openssl('ecparam','-name','prime256v1','-genkey','-noout','-out',d/'key')
    openssl('pkey','-in',d/'key','-pubout','-outform','DER','-out',d/'pub.der')
    review=runpy.run_path('helpers/review.py')
    app=dict(id='sample',title='Sample',engine='Lynx',role='standard',bridge='setNavigationBarColor',
             source='archive',storage=True,onlyKey='draft',marketId='aaaaaaaa-1111-2222-3333-444444444444',
             updateKey=(d/'pub.der').read_bytes()[-65:].hex(),
             manifest=hashlib.sha256(b'{}').hexdigest(),bundle=hashlib.sha256(b'old').hexdigest())
    if role == 'companion':
        app.update(role='companion',bridge='gameIntro',delegateSeat='test')
        del app['onlyKey'],app['storage']
    if role == 'media':
        app.update(role='media',source='preview',bridge='ready',windowsPolicy='9'*64)
    if role == 'table':
        app.update(role='table',source='table',bridge='ready',seats=['A','B','C'])
        del app['onlyKey'],app['storage']
    if role == 'web':
        app={k:app[k] for k in ('id','title','bundle','marketId','updateKey')}
        app.update(engine='Web',bridge='ready')
    other=dict(app,id='other',marketId='dddddddd-1111-2222-3333-444444444444')
    (d/'desktop.json').write_text(json.dumps([app,other]))
    review['generate'](review['load'](d/'desktop.json'),d)
    script=b'new\x00data\n'
    (d/'app.json').write_bytes(b'{}')
    (d/('index.html' if role == 'web' else 'main.lynx.bundle')).write_bytes(script)
    decision=dict(appId=app['marketId'],releaseId='bbbbbbbb-1111-2222-3333-444444444444',
                  buildId='cccccccc-1111-2222-3333-444444444444',bytes=len(script),
                  sha256=hashlib.sha256(script).hexdigest(),policy=review['shared']['update_policy'](app),
                  validFrom=now-1,expires=now+86400)
    (d/'decision.json').write_text(json.dumps(decision))
    sys.path.insert(0, str(Path('../native/distribution').resolve()))
    approval = runpy.run_path('../native/distribution/approval.py')
    data, key = approval['message'](d/'desktop.json', d/'decision.json', d)
    prefix,body=data.split(b'|',1)
    (d/'input').write_bytes((b'phub-lynx-v1' if role=='web' else b'phub-web-v1')+b'|'+body)
    openssl('dgst','-sha256','-sign',d/'key','-out',d/'signature',d/'input')
    import base64
    (d/'wrong-engine').write_bytes((d/'input').read_bytes()+b'|'+base64.b64encode((d/'signature').read_bytes()))
    (d/'input').write_bytes(data)
    openssl('dgst','-sha256','-sign',d/'key','-out',d/'signature',d/'input')
    (d/'receipt').write_bytes(approval['attach'](data,key,(d/'signature').read_bytes()))


if __name__ == '__main__':
    if len(sys.argv) >= 2:
        build(Path(sys.argv[1]), 1900000000, sys.argv[2] if len(sys.argv)>2 else 'standard')
    else:
        for role in ("standard", "companion", "table", "media", "web"):
            with tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                build(root, int(time.time()), role)
                subprocess.run(['cl','/nologo','/std:c++17','/EHsc','/utf-8','/D_WIN32_WINNT=0x0A00',
                                '/DNOMINMAX','/I.',Path('tests/approval_win.cpp').resolve(),'bcrypt.lib'],
                               cwd=root,check=True)
                subprocess.run([root/'approval_win.exe'], cwd=root, check=True)
