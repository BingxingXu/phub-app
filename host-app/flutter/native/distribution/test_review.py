import hashlib
import json
import runpy
import tempfile
import unittest
from unittest.mock import patch
from pathlib import Path
import subprocess
import sys
import zipfile
import review

HERE = Path(__file__).resolve().parent
class ReviewTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.app = self.root / 'other'
        self.app.mkdir()
        self.entry = dict(id='other', title='Other', engine='Lynx', role='standard',
                          bridge='ready', source='archive', storage=True,
                          record=dict(key='endpoint', required=['url'], optional=['mirror']))
        for key, name, data in [('manifest','app.json', b'{}'), ('bundle','main.lynx.bundle', b'binary')]:
            (self.app / name).write_bytes(data)
            self.entry[key] = hashlib.sha256(data).hexdigest()

    def check(self, entries, ok):
        path = self.root / 'approved.json'
        path.write_text(entries if isinstance(entries,str) else json.dumps(entries))
        p = subprocess.run([sys.executable, str(HERE / 'review.py'), 'verify', str(path),
                            str(self.root)], capture_output=True, text=True)
        self.assertEqual(p.returncode, 0 if ok else 1, p.stderr)

    def test_canvas_decision_binds_complete_sorted_index(self):
        import canvas_approval
        project = "aaaaaaaa-1111-2222-3333-444444444444"
        folder = self.root/"canvas"
        folder.mkdir()
        (folder/"game.js").write_text("start()")
        (folder/"game.json").write_text('{"deviceOrientation":"landscape"}')
        (folder/"phub-game.json").write_text(json.dumps(dict(entrypoint="game.js",miniGame=dict(
            protocol=1,engine="phaser",engineVersion="3.90.0",mode="game",renderer="canvas2d",
            deviceOrientation="landscape",webOnly=False,requires=["canvas2d","touch","image","audio","phaser-native-v1"]))))
        index = [[f.name,f.stat().st_size,hashlib.sha256(f.read_bytes()).hexdigest()] for f in sorted(folder.iterdir())]
        pin = hashlib.sha256(json.dumps(index,separators=(',',':')).encode()).hexdigest()
        catalog = self.root/"public-phaser.json"
        catalog.write_text(json.dumps({project:['a'*64,pin]}))
        decision = self.root/"decision.json"
        decision.write_text(json.dumps(dict(appId=project,releaseId=project.replace("aaaa","bbbb"),
            buildId=project.replace("aaaa","cccc"),index=pin,validFrom=100,expires=200)))
        expected = f"phub-canvas-v1|{project}|{project.replace('aaaa','bbbb')}|{project.replace('aaaa','cccc')}|{pin}|100|200"
        self.assertEqual(canvas_approval.message(catalog,decision,folder),expected.encode())
        (folder/"extra.js").write_text("extra")
        with self.assertRaises(ValueError):
            canvas_approval.message(catalog,decision,folder)
        (folder/"extra.js").unlink()
        catalog.write_text(json.dumps({project:'a'*64}))
        with self.assertRaises(ValueError):
            canvas_approval.message(catalog,decision,folder)

    def test_web_update_has_separate_identity_and_policy(self):
        import approval
        project = "aaaaaaaa-1111-2222-3333-444444444444"
        app = dict(id="web-game",title="Browser",engine="Web",bridge="ready",bundle="a"*64,marketId=project)
        catalog = self.root/"web.json"
        catalog.write_text(json.dumps([app]))
        with self.assertRaises(ValueError):
            review.load(catalog)
        app.update(updateKey="04"+"12"*64)
        catalog.write_text(json.dumps([app]))
        html = b"<!doctype html><h1>Hit</h1>"
        (self.root/"index.html").write_bytes(html)
        decision = self.root/"decision.json"
        decision.write_text(json.dumps(dict(appId=project,releaseId=project.replace("aaaa","bbbb"),
            buildId=project.replace("aaaa","cccc"),policy=review.update_policy(app),sha256=hashlib.sha256(html).hexdigest(),
            bytes=len(html),validFrom=100,expires=200)))
        body, _ = approval.message(catalog,decision,self.root)
        self.assertTrue(body.startswith(b"phub-web-v1|"))
        (self.root/"index.html").write_bytes(html+b"!")
        with self.assertRaises(ValueError):
            approval.message(catalog,decision,self.root)
        catalog.write_text(json.dumps([app,dict(app,id="other")]))
        with self.assertRaises(ValueError):
            review.load(catalog)

    def test_update_requires_bound_identity_and_immutable_policy(self):
        entry = dict(self.entry, marketId="aaaaaaaa-1111-2222-3333-444444444444",
                     updateKey="04" + "12"*64)
        self.check([entry], True)
        for bad in [dict(entry,updateKey=""),dict(entry,updateKey="02"+"12"*64),
                    dict(entry,marketId=""),dict(self.entry, updateKey=entry["updateKey"])]:
            self.check([bad], False)
        self.assertNotEqual(review.update_policy(entry),
                            review.update_policy(dict(entry, record=dict(entry["record"], key="other"))))
        self.assertEqual(review.update_policy(entry),review.update_policy(dict(reversed(list(entry.items())))))

    def test_media_approval_requires_key_and_binds_both_policies(self):
        row = dict(self.entry, role='media', source='preview', bridge='ready', windowsPolicy='a'*64,
                   marketId='aaaaaaaa-1111-2222-3333-444444444444')
        self.check([row], False)
        row.update(updateKey='04'+'12'*64)
        self.check([row], True)
        for field in ('windowsPolicy','manifest'):
            self.assertNotEqual(review.update_policy(row),review.update_policy(dict(row, **{field:'b'*64})))

    def test_game_approval_binds_delegate_and_seats(self):
        row = dict(self.entry, role='companion', bridge='gameIntro', delegateSeat='player',
                   marketId='aaaaaaaa-1111-2222-3333-444444444444', updateKey='04'+'12'*64)
        del row['storage'], row['record']
        self.check([row], True)
        self.assertNotEqual(review.update_policy(row),review.update_policy(dict(row,delegateSeat='other')))
        del row['delegateSeat']
        row.update(role='table',source='table',bridge='ready',seats=['player','other'])
        self.check([row], True)
        self.assertNotEqual(review.update_policy(row),review.update_policy(dict(row,seats=['other','player'])))
        self.assertNotEqual(review.update_policy(row),review.update_policy(dict(row,compatibleSave='1'*64)))

    def test_legacy_replay_format_is_tied_to_reviewed_table(self):
        row = dict(id='sample',role='table',bundle='b'*64)
        file = self.root/'sample.json'
        valid = dict(id='sample',bundle=row['bundle'],highlight='tile.id',result=['label'],
                     lines=[['Tiles ',dict(field='tile.id',history=True,join=',')]])
        file.write_text(json.dumps(valid))
        self.assertIn('sample', review.replay_formats([row], self.root))
        self.assertEqual(review.replay_formats([dict(row,role='standard')], self.root), {})
        for bad in [dict(valid,id='other'), dict(valid,bundle='c'*64),dict(valid,highlight='..'),
                    dict(valid,lines=[[dict(field='*')]]),dict(valid,lines=[[dict(field='tile',code='x')]]),
                    dict(valid,lines=[[dict(field='flag',history=1)]]),dict(valid,lines=[['constant']]),
                    dict(valid,result=['label','private']),dict(valid,lines=[[dict(field='inputs.secret')]])]:
            file.write_text(json.dumps(bad))
            with self.assertRaises(ValueError):
                review.replay_formats([row], self.root)

    def test_migration_owner_is_never_inferred_from_title_or_role(self):
        owner = dict(id='approved',role='table',title='Renamed',bundle='a'*64,manifest='b'*64)
        file = self.root/'owners.json'
        expected = {k:owner[k] for k in ('id','bundle','manifest')}
        self.assertEqual(review.migration_owners([owner],file),{})
        file.write_text(json.dumps({'table':expected}))
        self.assertEqual(review.migration_owners([dict(owner,id='twin')],file),{})
        self.assertEqual(review.migration_owners([owner],file),{'table':'approved'})
        for change in [dict(role='companion'),dict(bundle='c'*64),dict(manifest='d'*64)]:
            with self.assertRaises(ValueError):
                review.migration_owners([dict(owner,**change)],file)
        for invalid in [{'other':expected},{'table':dict(expected,id='../x')},
                        {'table':expected,'companion':expected},{'table':dict(expected,field='chosen')}]:
            file.write_text(json.dumps(invalid))
            with self.assertRaises(ValueError):
                review.migration_owners([],file)

    def test_companion_packages(self):
        rows = []
        for name in ("left","right"):
            app = self.root/name
            app.mkdir()
            (app/"app.json").write_bytes(b"{}")
            (app/"main.lynx.bundle").write_bytes(name.encode())
            rows.append(dict(id=name, title=name, role="companion", engine="Lynx", bridge="gameIntro",
                             source="archive", delegateSeat=name, manifest=self.entry["manifest"],
                             bundle=hashlib.sha256(name.encode()).hexdigest()))
        self.check(rows, True)
        (self.root/"left"/"main.lynx.bundle").write_bytes(b"right")
        self.check(rows, False)

    def test_second_package_and_changed_content(self):
        self.check([self.entry], True)
        (self.app / 'app.json').write_bytes(b'{"direct":true}')
        self.check([self.entry], False)
        (self.app / 'app.json').write_bytes(b'{}')
        (self.app / 'main.lynx.bundle').write_bytes(b'replaced')
        self.check([self.entry], False)

    def test_web_packages_have_distinct_verified_resources(self):
        source = self.root/'sources'
        target = self.root/'Resources'
        rows = []
        for name in ('first','second'):
            app = source/name
            app.mkdir(parents=True)
            data = ('<main>'+name+'</main>').encode()
            (app/'index.html').write_bytes(data)
            rows.append(dict(id=name, title=name, engine='Web', bridge='ready',
                             bundle=hashlib.sha256(data).hexdigest()))
        path = self.root/'catalog.json'
        path.write_text(json.dumps(rows))
        reviewed = review.load(path)
        sdk = b'x'*1500
        review.stage_web(reviewed, target, source, sdk)
        for row in rows:
            app = target/row['id']
            self.assertEqual((app/'index.html').read_bytes(),(source/row['id']/'index.html').read_bytes())
            self.assertEqual((app/'minigame.js').read_bytes(),sdk)
        (source/'first/index.html').write_bytes((source/'second/index.html').read_bytes())
        with self.assertRaises(ValueError):
            review.stage_web(reviewed, target, source, sdk)
        self.assertNotEqual((target/'first/index.html').read_bytes(),(target/'second/index.html').read_bytes())

    def test_godot_packs_are_bound_to_their_review(self):
        import struct
        sys.path.insert(0, str(HERE.parent / 'godot'))
        self.addCleanup(sys.path.pop, 0)
        from build import reviewed_packs
        rows = []
        for name in ('first', 'second'):
            data = struct.pack('<4s5I', b'GDPC',2,4,4,1,0) + name.encode()
            (self.root/(name+'.pck')).write_bytes(data)
            rows.append(dict(id=name, title=name, engine='Godot', bridge='published' if name=='second' else 'orbitStatus',
                             bundle=hashlib.sha256(data).hexdigest()))
        path = self.root/'catalog.json'
        path.write_text(json.dumps(rows))
        catalog = review.load(path)
        packs = reviewed_packs(catalog, self.root)
        self.assertEqual([r['id'] for r, data in packs], ['first','second'])
        self.assertTrue(packs[1][1].endswith(b'second'))
        with self.assertRaises(ValueError):
            reviewed_packs(catalog, self.root, self.root/'first.pck')
        (self.root/'second.pck').write_bytes((self.root/'first.pck').read_bytes())
        with self.assertRaises(ValueError):
            reviewed_packs(catalog, self.root)

    def test_phaser_packages_use_separate_indexes_and_viewports(self):
        from phaser_packages import packages
        rows = []
        for width, name in enumerate(('first','second'), 1):
            folder = self.root/name
            folder.mkdir()
            data = name.encode()
            (folder/'main.js').write_bytes(data)
            index = json.dumps([['main.js',len(data),hashlib.sha256(data).hexdigest()]],
                               separators=(',',':')).encode()
            folder.with_suffix('.index.json').write_bytes(index)
            digest = hashlib.sha256(index).hexdigest()
            folder.with_suffix('.sha256').write_text(digest)
            rows.append(dict(id=name, title=name, engine='Phaser', bridge='snapshot',
                             viewport=dict(width=width,height=10),audio=[name+'.wav'],bundle=digest))
        path = self.root/'catalog.json'
        path.write_text(json.dumps(rows))
        catalog = review.load(path)
        result = packages(catalog, self.root)
        self.assertEqual([row['viewport']['width'] for row, base, index in result], [1,2])
        with self.assertRaises(ValueError):
            packages(catalog, self.root, self.root/'first')
        (self.root/'second/main.js').write_bytes(b'first')
        with self.assertRaises(ValueError):
            packages(catalog,self.root)

    def test_media_packages_may_share_a_role_but_not_identity(self):
        media = dict(id='one',title='Media',engine='Lynx',bridge='ready',role='media',
                     source='preview',storage=True,onlyKey='source',windowsPolicy='a'*64,
                     manifest='1'*64,bundle='2'*64)
        path = self.root/'catalog.json'
        path.write_text(json.dumps([media,dict(media,id='two',bundle='3'*64)]))
        rows = review.load(path)
        self.assertEqual([r['id'] for r in rows],['one','two'])
        path.write_text(json.dumps([media,media]))
        with self.assertRaises(ValueError):
            review.load(path)

    def test_closed_schema(self):
        for update in [dict(id='../other'), dict(engine='/bin/sh'), dict(role='admin'),
                       dict(direct=True), dict(storage='true'), dict(bundle=''),
                       dict(record=dict(key='a',required=[],optional=['key']))]:
            self.check([{**self.entry, **update}], False)
        self.check([self.entry,self.entry],False)
        self.check(json.dumps([self.entry]).replace('"storage":', '"storage":false,"storage":'), False)

    def test_staging_refuses_unsafe_target_before_writing(self):
        self.addCleanup(setattr, review, "FLUTTER", review.FLUTTER)
        review.FLUTTER = self.root
        pkg = self.root/'build/miniapps/other'
        (pkg/'dist').mkdir(parents=True)
        with zipfile.ZipFile(pkg/'source.zip','w') as archive:
            archive.writestr('src/app.json',b'{}')
        (pkg/'dist/main.lynx.bundle').write_bytes(b'binary')
        outside = self.root/'outside'
        outside.write_bytes(b'private')
        (self.app/'app.json').unlink()
        (self.app/'app.json').symlink_to(outside)
        with self.assertRaises(ValueError):
            review.stage([self.entry],'ios',self.root,True)
        self.assertEqual(outside.read_bytes(),b'private')

    def test_preview_only_lists_enabled_resources(self):
        env = patch.dict('os.environ', {'PHUB_DISTRIBUTION_DIR':str(self.root/'checkout/tools/distribution')})
        env.start()
        self.addCleanup(env.stop)
        flutter = self.root/'checkout/phub-app/host-app/flutter'
        self.addCleanup(setattr, review, 'FLUTTER', review.FLUTTER)
        review.FLUTTER = flutter
        external = self.root/'checkout/miniapps/arcade'
        external.mkdir(parents=True)
        (external/'preview-catalog.json').write_text('invalid external input')
        arcade = self.root/'checkout/tools/distribution'
        icons = arcade/'preview-icons'
        icons.mkdir(parents=True)
        (icons/'other.png').write_bytes(b'\x89PNG\r\n\x1a\nfixture')
        (arcade/'preview-catalog.json').write_text(json.dumps([
            dict(id='other', title='untrusted', method='danger', description='demo',icon='play',
                 artSha256=hashlib.sha256((icons/'other.png').read_bytes()).hexdigest()),
            dict(id='missing', mode='media')]))
        pkg = flutter/'build/miniapps/other'
        (pkg/'dist').mkdir(parents=True)
        with zipfile.ZipFile(pkg/'source.zip','w') as archive:
            archive.writestr('src/app.json',b'{}')
        (pkg/'dist/main.lynx.bundle').write_bytes(b'binary')
        review.stage([self.entry],'ios',self.root,True)
        catalog = self.root/'preview-catalog.json'
        self.assertTrue(catalog.exists())
        self.assertEqual(json.loads(catalog.read_bytes()),[dict(id='other',title='Other',kind='lynx',
            method='ready',mode='standard',description='demo',icon='play',storageProbe=True,
            artSha256=hashlib.sha256((icons/'other.png').read_bytes()).hexdigest())])
        self.assertEqual((self.root/'other.png').read_bytes(),(icons/'other.png').read_bytes())
        review.stage([self.entry],'ios',self.root,False)
        self.assertFalse(catalog.exists())
        self.assertFalse((self.root/'other.png').exists())

    def test_removed_preview_cleans_only_its_own_art(self):
        inputs = self.root/'distribution'
        icons = inputs/'preview-icons'
        icons.mkdir(parents=True)
        image = b'\x89PNG\r\n\x1a\nfixture'
        (icons/'other.png').write_bytes(image)
        (inputs/'preview-catalog.json').write_text(json.dumps([
            dict(id='other', icon='play', artSha256=hashlib.sha256(image).hexdigest())]))
        out = self.root/'staged'
        out.mkdir()
        unrelated = out/'keep.png'
        unrelated.write_bytes(b'keep')
        with patch.object(review, 'distribution', return_value=inputs):
            review.preview([self.entry], {'other'}, out)
            self.assertEqual((out/'other.png').read_bytes(), image)
            (icons/'other.png').write_bytes(image+b'bad')
            with self.assertRaises(ValueError):
                review.preview([self.entry], {'other'}, out)
            (inputs/'preview-catalog.json').write_text('invalid')
            review.preview([], set(), out)
            self.assertEqual(list(out.iterdir()), [unrelated])
            self.assertEqual(unrelated.read_bytes(), b'keep')

    def test_service_demo_is_opt_in_and_uses_only_reviewed_fixture(self):
        checkout = self.root/'checkout'
        flutter = checkout/'phub-app/host-app/flutter'
        fixture = Path('shared/fixtures/android/example-miniapp/service-dependencies.json')
        source = flutter.parents[1]/fixture
        source.parent.mkdir(parents=True)
        expected = (review.FLUTTER.parents[1]/fixture).read_bytes()
        source.write_bytes(expected)
        external = checkout/'miniapps/service-demo/src/service-dependencies.json'
        external.parent.mkdir(parents=True)
        external.write_bytes(b'unreviewed')
        target = self.root/'out'
        target.mkdir()
        staged = target/'service-dependencies.json'
        marker = target/'service-demo.enabled'
        def build(platform, config, flag, enabled=True):
            with patch.object(review, 'FLUTTER', flutter), patch.dict('os.environ',
                    CONFIGURATION=config, PHUB_SERVICE_DEMO=flag):
                review.stage([], platform, target, enabled)
        for platform, flag in [('ios','YES'), ('macos','1')]:
            build(platform, 'Debug', flag)
            self.assertEqual(staged.read_bytes(), expected)
            self.assertEqual(marker.exists(), platform == 'macos')
            for config, value, enabled in [('Debug','',True), ('Release',flag,True),
                                           ('Profile',flag,True), ('Debug',flag,False)]:
                staged.write_bytes(b'old')
                marker.touch()
                build(platform, config, value, enabled)
                self.assertFalse(staged.exists())
                self.assertFalse(marker.exists())
        source.write_bytes(expected + b' ')
        with self.assertRaises(ValueError):
            build('macos','Debug','1')
        self.assertFalse(marker.exists())

    @patch.dict('os.environ', {'PHUB_DISTRIBUTION_DIR':''})
    def test_standalone_ignores_parent_distribution(self):
        flutter = self.root/'checkout/phub-app/host-app/flutter'
        self.addCleanup(setattr, review, 'FLUTTER', review.FLUTTER)
        review.FLUTTER = flutter
        directory = self.root/'checkout/tools/distribution'
        directory.mkdir(parents=True)
        for name in ['desktop.json','windows.json','services.json','game-migrations.json','preview-catalog.json']:
            (directory/name).write_text('not a valid distribution')
        self.assertIsNone(review.default_review())
        self.assertEqual(review.load(review.default_review()),[])
        self.assertEqual(review.migration_owners([]), {})
        with patch.dict('os.environ', {'PHUB_DISTRIBUTION_DIR':str(directory)}):
            with self.assertRaises(ValueError):
                review.load(review.default_review())
        with patch.dict('os.environ', {'PHUB_DISTRIBUTION_DIR':'relative'}):
            with self.assertRaises(ValueError):
                review.default_review()
        review.stage([], 'ios', self.root, False)
        self.assertFalse((self.root/'preview-catalog.json').exists())
        self.assertTrue((self.root/'services.json').is_file())
        self.assertEqual(json.loads((self.root/'services.json').read_bytes()),[])

    def test_service_registry_rejects_private_metadata_on_both_builds(self):
        helpers = HERE.parents[1]/'windows/helpers/services.py'
        generate = runpy.run_path(str(helpers))['generate']
        subprocess.run([sys.executable, str(HERE.parent/'tests/counter_fixture.py'), str(self.root)], check=True)
        registry = self.root/'services.json'
        rows = json.loads(registry.read_bytes())
        rows[0].update(en={'title':'Points', 'labels':{'increment':'Add'}},
                       notices={'granted':'Ready'}, labels={'reset':'Reset'})
        with patch.object(review, 'distribution', return_value=self.root):
            registry.write_text(json.dumps(rows))
            self.assertEqual(review.services()[0], rows)
            generate(rows, self.root, self.root/'valid')
            for index, extra in enumerate([
                {'command':'/bad cmd'}, {'command':'/bad/cmd'}, {'command':'/Lap-Count_2'},
                {'command':'/'+'a'*33}, {'internalNote':'internal'}, {'en':{'token':'internal'}},
                {'en':{'title':{'debug':'internal'}}}, {'en':{'minimum':42}},
                {'labels':{'install':'unverified'}}, {'notices':{'sessionKey':'internal'}},
                {'en':{'labels':{'reset':{'debug':True}}}}, {'apiVersion':True},
                {'title':['internal']}, {'readDescription':{'endpoint':'internal'}},
            ]):
                proposed = [dict(rows[0], **extra), rows[1]]
                registry.write_text(json.dumps(proposed))
                with self.subTest(target='Apple', extra=extra), self.assertRaises(ValueError):
                    review.services()
                output = self.root/str(index)
                with self.subTest(target='Windows', extra=extra), self.assertRaises(ValueError):
                    generate(proposed, self.root, output)
                self.assertFalse((output/'services.json').exists())

    def test_service_inputs_cannot_redirect_outside_distribution(self):
        helpers = HERE.parents[1]/'windows/helpers/services.py'
        build = runpy.run_path(str(helpers))['build']
        env = patch.dict('os.environ', {'PHUB_DISTRIBUTION_DIR':str(self.root)})
        env.start()
        self.addCleanup(env.stop)
        subprocess.run([sys.executable, str(HERE.parent/'tests/counter_fixture.py'), str(self.root)], check=True)
        with patch.object(review, 'distribution', return_value=self.root):
            for name in ['services.json', 'services']:
                source = self.root/name
                moved = self.root/('outside-' + name)
                source.rename(moved)
                source.symlink_to(moved, target_is_directory=moved.is_dir())
                with self.subTest(target='Apple', name=name), self.assertRaises(ValueError):
                    review.services()
                with self.subTest(target='Windows', name=name), self.assertRaises(ValueError):
                    build(self.root/'generated')
                source.unlink()
                moved.rename(source)

    def test_counter_cannot_alias_protocol_fields(self):
        helpers = HERE.parents[1]/'windows/helpers/services.py'
        generate = runpy.run_path(str(helpers))['generate']
        subprocess.run([sys.executable, str(HERE.parent/'tests/counter_fixture.py'), str(self.root)], check=True)
        registry = self.root/'services.json'
        first, second = json.loads(registry.read_bytes())
        api = self.root/'services'/second['slug']/'api.json'
        original = api.read_bytes()
        with patch.object(review, 'distribution', return_value=self.root):
            review.services()
            generate([first, second], self.root, self.root/'generated')
            for key in ['ready', 'revision', 'expectedRevision']:
                # Make the proposed field and reviewed API digest agree. The
                # packet would still collide with the worker's control fields.
                contract = json.loads(original)
                for method in contract['methods'].values():
                    for schema in (method['input'], method['output']):
                        fields = schema['properties']
                        if 'rounds' in fields:
                            fields[key] = fields.pop('rounds')
                            schema['required'] = list(fields)
                data = json.dumps(contract).encode()
                api.write_bytes(data)
                rows = [first, dict(second, valueKey=key, apiSha256=hashlib.sha256(data).hexdigest())]
                registry.write_text(json.dumps(rows))
                with self.subTest(target='Apple', key=key), self.assertRaises(ValueError):
                    review.services()
                with self.subTest(target='Windows', key=key), self.assertRaises(ValueError):
                    generate(rows, self.root, self.root/'generated')

    def test_ios_rebuild_removes_retired_packages_and_services(self):
        bundle = self.root/'Guest.app'
        apps = bundle/'PHubApps'
        for folder, names in [('old', ['app.json','main.lynx.bundle','capabilities.json']),
                              ('game', ['game.pck']), ('canvas',['stars.plist']),
                              ('web', ['index.html','minigame.js'])]:
            (apps/folder).mkdir(parents=True)
            for name in names:
                (apps/folder/name).write_bytes(b'old package')
        (apps/'old.png').write_bytes(b'old icon')
        (bundle/'PHubOrbit').mkdir()
        (bundle/'PHubOrbit/godot.js').write_bytes(b'old engine')
        unrelated = bundle/'Info.plist'
        unrelated.write_bytes(b'keep')
        with patch.object(review, 'distribution', return_value=self.root):
            subprocess.run([sys.executable, str(HERE.parent/'tests/counter_fixture.py'), str(self.root)], check=True)
            review.package_ios([], bundle, False)
            self.assertTrue((bundle/'points/service.js').is_file())
            self.assertTrue((bundle/'laps/api.json').is_file())
            self.assertFalse((bundle/'PHubOrbit').exists())
            self.assertEqual(list(apps.iterdir()), [apps/'services.json'])
            (self.root/'services.json').write_text('[]')
            review.package_ios([], bundle, False)
        self.assertEqual(set(bundle.iterdir()), {apps, unrelated})
        self.assertEqual(unrelated.read_bytes(), b'keep')
        self.assertEqual((apps/'services.json').read_bytes(), b'[]')

    def test_ios_rebuild_preserves_previous_product_on_failure(self):
        bundle = self.root/'Guest.app'
        apps = bundle/'PHubApps'
        apps.mkdir(parents=True)
        old = apps/'services.json'
        old.write_bytes(b'[]')
        with patch.object(review, 'distribution', return_value=self.root):
            with self.assertRaises(ValueError):
                review.package_ios([self.entry], bundle, True)
            self.assertEqual(old.read_bytes(), b'[]')
            outside = self.root/'outside'
            outside.write_bytes(b'keep')
            (apps/'old.png').symlink_to(outside)
            with self.assertRaises(ValueError):
                review.package_ios([], bundle, False)
            self.assertEqual(outside.read_bytes(), b'keep')
            self.assertEqual(old.read_bytes(), b'[]')

    def test_ios_swap_restores_services_on_rename_error(self):
        bundle = self.root/'Guest.app'
        with patch.object(review, 'distribution', return_value=self.root):
            subprocess.run([sys.executable, str(HERE.parent/'tests/counter_fixture.py'), str(self.root)], check=True)
            review.package_ios([], bundle, False)
            snapshot = lambda: {p.relative_to(bundle):p.read_bytes() for p in bundle.rglob('*') if p.is_file()}
            before = snapshot()
            rename = Path.rename
            interrupted = False
            def fail_install(path, target):
                nonlocal interrupted
                if target == bundle/'laps' and not interrupted:
                    interrupted = True
                    raise OSError('install interrupted')
                return rename(path, target)
            with patch.object(Path, 'rename', new=fail_install), self.assertRaises(OSError):
                review.package_ios([], bundle, False)
            self.assertEqual(snapshot(), before)

    def test_ios_rejects_unowned_service_resources(self):
        bundle = self.root/'Guest.app'
        folder = bundle/'points'
        folder.mkdir(parents=True)
        script = folder/'service.js'
        script.write_bytes(b'preserve')
        with patch.object(review, 'distribution', return_value=self.root):
            with self.assertRaises(ValueError):
                review.package_ios([], bundle, False)
            self.assertEqual(script.read_bytes(), b'preserve')
            apps = bundle/'PHubApps'
            apps.mkdir(exist_ok=True)
            (apps/'services.json').write_text('[{"slug":"points"}]')
            script.unlink()
            with self.assertRaises(ValueError):
                review.package_ios([], bundle, False)
            self.assertTrue(folder.exists())

    def test_empty_selection(self):
        self.check([],True)

if __name__=='__main__':
    unittest.main()
