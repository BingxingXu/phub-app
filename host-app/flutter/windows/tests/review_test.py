import json
from pathlib import Path
from subprocess import run
import sys
from tempfile import TemporaryDirectory
import unittest

ROOT = Path(__file__).resolve().parents[1]
TABLE = dict(id="sample", title="Table", engine="Lynx", role="table", bridge="ready",
             source="table", seats=["A","B"], bundle="b"*64, manifest="a"*64)
MEDIA = dict(id="preview", title="Video", engine="Lynx", role="media", bridge="ready",
             source="preview", storage=True, onlyKey="items", windowsPolicy="c"*64,
             bundle="b"*64, manifest="a"*64)


class Review(unittest.TestCase):
    def generate(self, rows, valid=True):
        with TemporaryDirectory() as tmp:
            path = Path(tmp) / "review.json"
            path.write_text(json.dumps(rows))
            result = run([sys.executable, "-B", ROOT / "helpers/review.py", tmp, path], capture_output=True)
            if not valid:
                self.assertNotEqual(result.returncode, 0)
                return
            self.assertEqual(result.returncode, 0, result.stderr)
            return ((Path(tmp) / "reviewed.inc").read_text(), (Path(tmp) / "reviewed.cmake").read_text())

    def test_many_tables(self):
        second = dict(TABLE, id="other", seats=["west"], bundle="e"*64, compatibleSave="c"*64)
        cpp, cmake = self.generate([TABLE, second])
        self.assertIn("tableProfiles", cpp)
        self.assertIn('REVIEW_TABLE_IDS "sample;other"', cmake)
        self.assertIn("west", cpp)
        self.assertIn("c"*64, cpp)
        self.assertIn("e"*64, cpp)

    def test_rename(self):
        row = TABLE.copy()
        row.update(id="new-table", title="New", seats=["blue","red","green"], seatLabels={"blue":"Player"})
        cpp, cmake = self.generate([row])
        self.assertIn("new-table", cpp)
        self.assertIn("blue", cpp)
        self.assertIn("Player", cpp)
        self.assertIn(row["bundle"], cmake)
        self.assertNotIn("silent-seven", cpp+cmake)

    def test_no_review_no_market(self):
        cpp, cmake = self.generate([])
        self.assertNotIn("phaser-stars",cpp+cmake)
        self.assertNotIn("silent-seven",cpp+cmake)

    def test_multiple_games(self):
        one = dict(id='one', title='First', engine='Phaser', bridge='snapshot', bundle='1'*64,
                   viewport={'width':800,'height':600},audio=['assets/bell.wav'])
        two = dict(one,id='two',title='Second',bundle='2'*64,viewport={'width':360,'height':640})
        web = dict(id='web-a',title='Card',engine='Web',bridge='ready',bundle='3'*64)
        cpp,cmake = self.generate([one,two,web,dict(web,id='web-b',bundle='4'*64)])
        self.assertIn('web-b',cpp)
        self.assertIn('web-b',cmake)
        self.assertIn('360',cpp)
        self.assertIn('640',cpp)
        self.assertIn('2'*64,cpp)

    def test_web_update_is_per_game(self):
        web = dict(id='web-a',title='A',engine='Web',bridge='ready',bundle='3'*64)
        other = dict(web,id='web-b',title='B',bundle='4'*64,
                     marketId='aaaaaaaa-1111-2222-3333-444444444444',updateKey='04'+'1'*128)
        cpp,cmake=self.generate([web,other])
        self.assertIn('set(REVIEW_WEB_UPDATES ON)',cmake)
        self.assertIn('set(REVIEW_WEB_UPDATES OFF)',self.generate([web])[1])
        bindings=cpp.split("marketBindings{")[1]
        self.assertNotIn('web-a', bindings)
        self.assertNotIn('webGames[0]', bindings)
        self.assertIn('webGames[1].id', bindings)
        self.assertIn(other['marketId'], bindings)
        self.assertIn(other['updateKey'], bindings)
        self.generate([web,dict(other,marketId=None)],valid=False)

    def test_many_settings(self):
        row = dict(id='notes',title='Notes',engine='Lynx',bridge='setNavigationBarColor',role='standard',
                   source='archive',storage=True,manifest='c'*64,bundle='a'*64,
                   record=dict(key='endpoint',required=['url'],optional=['origin']))
        cpp,cmake = self.generate([row,dict(row,id='reader',bundle='d'*64,record=dict(key='feed',required=['link'],optional=['src']))])
        self.assertIn('notes',cpp)
        self.assertIn('reader',cpp)
        self.assertIn('feed',cpp)
        self.assertIn('d'*64,cmake)

    def test_many_companions(self):
        first = dict(id="first", title="One", engine="Lynx", role="companion", bridge="gameIntro",
                     source="archive", bundle="1"*64, manifest="a"*64, delegateSeat="east")
        second = dict(first, id="another", title="Two", delegateSeat="west", bundle="2"*64)
        cpp,cmake = self.generate([first,second])
        self.assertIn("companionProfiles", cpp)
        self.assertIn('"east"', cpp)
        self.assertIn('"west"', cpp)
        self.assertIn('REVIEW_COMPANION_IDS "first;another"', cmake)
        self.assertIn("2"*64,cmake)
        self.generate([first,first], False)

    def test_delegated_seat(self):
        row = dict(id='example',title='Example',engine='Lynx',bridge='gameIntro',role='companion',
                   source='archive',manifest='c'*64,bundle='a'*64,delegateSeat='navigator',delegateLabel='Lead')
        cpp,_ = self.generate([row])
        self.assertIn('navigator', cpp)
        self.assertIn('Lead', cpp)
        self.generate([dict(row,delegateSeat='other\n')],False)

    def test_storage_schema_independent_of_helper(self):
        standard = dict(id='notes', title='Notes', engine='Lynx', role='standard',
                        bridge='setNavigationBarColor', source='archive', storage=True,
                        manifest='c'*64, bundle='a'*64, onlyKey='draft')
        media = dict(MEDIA, record=dict(key='servers', required=['base','assets'], optional=[]))
        del media['onlyKey']
        cpp, _ = self.generate([standard, media])
        self.assertIn('"draft"', cpp)
        self.assertIn('"servers",{"base","assets"},{}', cpp)
        self.generate([dict(media, onlyKey='other')], False)
        self.generate([dict(standard, storage=False)], False)
        self.generate([dict(standard, onlyKey='')], False)
        del standard['onlyKey']
        self.generate([standard], False)

    def test_many_media(self):
        second = dict(MEDIA, id="reader", onlyKey="recent", windowsPolicy="d"*64)
        cpp, cmake = self.generate([MEDIA, second])
        self.assertIn("mediaProfiles", cpp)
        self.assertIn('"recent"', cpp)
        self.assertIn('REVIEW_MEDIA_IDS "preview;reader"', cmake)
        self.assertIn('REVIEW_POLICY_reader "' + second["windowsPolicy"], cmake)
        self.assertNotIn("playerStorage", cpp)

    def test_media_binding(self):
        from hashlib import sha256
        import runpy
        stage = runpy.run_path(str(ROOT / "helpers/lynx/stage_media.py"))["stage"]
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            manifest, policy = root / "app.json", root / "windows.json"
            manifest.write_bytes(b'{"storage":true,"networkHosts":["example.org"],"mediaDomains":[],"hostCapabilities":{"required":[],"optional":[]}}')
            policy.write_bytes(b'{"app":"sample"}')
            digest = lambda p: sha256(p.read_bytes()).hexdigest()
            args = [manifest, policy, digest(manifest), digest(policy)]
            self.assertIn("example.org", stage("sample", *args))
            with self.assertRaises(ValueError):
                stage("other", *args)
            policy.write_bytes(b'{"app":"sample","sites":{}}')
            with self.assertRaises(ValueError):
                stage("sample", *args)
            policy.write_bytes(b'{"app":"other","app":"sample"}')
            with self.assertRaises(ValueError):
                stage("sample", *args[:-1], digest(policy))

    def test_fail_closed(self):
        row = MEDIA.copy()
        self.generate([row])
        self.generate([dict(row, executable="other.exe")], False)
        self.generate([dict(row, windowsPolicy="")], False)
        self.generate([dict(row, id="../escape")], False)
        self.generate([row, row], False)
        self.generate([dict(TABLE, bridge="gameIntro")], False)
        self.generate([dict(TABLE,seatLabels={"absent":"other"})],False)


if __name__ == '__main__':
    unittest.main()
