import json
import shutil
from hashlib import sha256
from pathlib import Path
import runpy
import unittest
from unittest.mock import patch
from tempfile import TemporaryDirectory

windows = Path(__file__).resolve().parents[1]


class Services(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.folder = Path(tmp.name)
        root = self.folder/'services'/'sample'
        root.mkdir(parents=True)
        shape = dict(properties=dict(count=dict(type='integer', minimum=0, maximum=9)))
        api = dict(methods=dict(read=dict(access='read',output=shape),
                                write=dict(access='control',input=shape,output=shape),
                                stop=dict(access='stop')))
        source = b'function createService(){return {methods:{}}} export { createService };'
        data = json.dumps(api).encode()
        (root/'service.js').write_bytes(source)
        (root/'api.json').write_bytes(data)
        self.row = dict(id='aaaaaaaa-1111-2222-3333-444444444444',slug='sample',
                        title='Sample',version='1.0.0',apiVersion=1,profile='counter',
                        command='/sample',reply='Count {0}',valueKey='count',minimum=0,maximum=9,
                        step=1,readMethod='read',writeMethod='write',bundle=sha256(source).hexdigest(),
                        apiSha256=sha256(data).hexdigest())

    @patch.dict('os.environ', {'PHUB_DISTRIBUTION_DIR':''})
    def test_distribution_only_when_requested(self):
        with TemporaryDirectory() as tmp:
            out = Path(tmp)
            api = runpy.run_path(str(windows/'helpers/services.py'))
            api['build'](out)
            self.assertEqual(json.loads((out/'services.json').read_bytes()), [])
            (self.folder/'services.json').write_text(json.dumps([self.row]))
            with patch.dict('os.environ', {'PHUB_DISTRIBUTION_DIR':str(self.folder)}):
                api['build'](out)
            self.assertEqual(json.loads((out/'services.json').read_bytes()), [self.row])

    def test_independent_packages(self):
        generate = runpy.run_path(str(windows/'helpers/services.py'))['generate']
        first = self.row
        second = dict(first,id='aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee',slug='laps',command='/laps')
        with TemporaryDirectory() as temp:
            folder = Path(temp)
            out = folder/'generated'
            for item in (first,second):
                shutil.copytree(self.folder/'services'/first['slug'],folder/'services'/item['slug'])
            generate([first],folder,out)
            pin = (out/'counter.sha256').read_bytes()
            worker = (out/'worker.sha256').read_bytes()
            self.assertNotIn('createService', (out/'score_source.h').read_text())
            self.assertTrue(list((out/'service-modules').glob('*.js')))
            generate([first,second],folder,out)
            self.assertNotEqual(pin,(out/'counter.sha256').read_bytes())
            self.assertEqual(worker,(out/'worker.sha256').read_bytes())
            for item in (first,second):
                self.assertIn(item['id'],(out/'score_source.h').read_text())
                self.assertIn(item['command'],(out/'counter_config.h').read_text())
            for key in ('id','slug','command'):
                with self.subTest(key=key), self.assertRaises(ValueError):
                    generate([first,dict(second,**{key:first[key]})],folder,out)
            generate([],folder,out)
            self.assertEqual((out/'counter.sha256').read_bytes(),b'')
            self.assertNotIn(second['id'],(out/'score_source.h').read_text())

    def test_worker_source_invalidates_library_review(self):
        helpers = self.folder/'app/host-app/flutter/windows/helpers'
        worker = helpers/'business/score_js.c'
        worker.parent.mkdir(parents=True)
        shared = helpers.parents[1]/'native/distribution/review.py'
        shared.parent.mkdir(parents=True)
        shutil.copyfile(windows.parent/'native/distribution/review.py', shared)
        shutil.copyfile(windows/'helpers/services.py',helpers/'services.py')
        shutil.copyfile(windows/'helpers/business/score_js.c',worker)
        out = self.folder/'generated'
        def pin():
            generate = runpy.run_path(str(helpers/'services.py'))['generate']
            generate([self.row],self.folder,out)
            return (out/'counter.sha256').read_text()
        before = pin()
        self.assertEqual(before, pin())
        worker.write_bytes(worker.read_bytes()+b'\n/* change */\n')
        self.assertNotEqual(before, pin())

    def test_nonzero_minimum(self):
        api = runpy.run_path(str(windows/'helpers/services.py'))
        path = self.folder/'services/sample/api.json'
        data = path.read_bytes().replace(b'"minimum": 0', b'"minimum": 3')
        path.write_bytes(data)
        row = dict(self.row, minimum=3, step=2, apiSha256=sha256(data).hexdigest())
        out = self.folder/'generated'
        api['generate']([row], self.folder, out)
        for step in (0, 7, True):
            with self.subTest(step=step), self.assertRaises(ValueError):
                api['generate']([dict(row, step=step)], self.folder, out)

    def test_bound_package(self):
        api = runpy.run_path(str(windows/'helpers/services.py'))
        row = self.row
        with TemporaryDirectory() as out:
            write = lambda item: api['generate']([item],self.folder,Path(out))
            write(row)
            for key,value in [('bundle','0'*64),('apiSha256','f'*64),('slug','../escape'),
                              ('readMethod','stop'),('maximum',1000),('valueKey','notApproved')]:
                with self.subTest(key=key), self.assertRaises(ValueError):
                    write(dict(row,**{key:value}))


if __name__=='__main__':
    unittest.main()
