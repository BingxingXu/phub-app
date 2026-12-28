"""Build-only. Never derive a grant or an expected digest from staged content."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import shutil
import sys
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
FLUTTER = HERE.parent.parent
IDENTIFIER = r'[a-z0-9][a-z0-9-]{0,63}'
FIELD = r'[a-zA-Z][a-zA-Z0-9_.-]{0,63}'
BRIDGES = {'Lynx': ('ready','gameIntro','setNavigationBarColor'), 'Web': ('ready',),
           'Phaser': ('snapshot',), 'Godot': ('published','orbitStatus')}
SOURCES = {'standard':'archive', 'companion':'archive', 'media':'preview', 'table':'table'}


GENERATED = HERE/'generated'


def distribution():
    # The open-source host must not discover sibling projects or their grants.
    value = os.environ.get('PHUB_DISTRIBUTION_DIR')
    if not value:
        return None
    directory = Path(value)
    require(directory.is_absolute() and not directory.is_symlink() and directory.is_dir())
    return directory


def distribution_file(name):
    directory = distribution()
    return directory/name if directory is not None else None


def default_review():
    path = distribution_file('desktop.json')
    if path is not None:
        require(not path.is_symlink())
    return path if path is not None and path.exists() else None


def require(valid):
    if not valid:
        raise ValueError('Invalid Apple review or mismatched embedded resource')


def unique(pairs):
    result = dict(pairs)
    require(len(result) == len(pairs))
    return result


def update_policy(row):
    # Includes the exact manifest, baseline script, bridge, storage restrictions,
    # role and public key. Two hosts can share a receipt only for identical rows.
    data = json.dumps(row, ensure_ascii=True, sort_keys=True, separators=(',', ':'))
    return hashlib.sha256(data.encode('ascii')).hexdigest()


def load(path, windows=False):
    if path is None:
        return []
    rows = json.loads(path.read_text(encoding='utf-8'), object_pairs_hook=unique)
    require(type(rows) is list)
    ids = set()
    projects = set()
    for row in rows:
        name, engine = row['id'], row['engine']
        require(re.fullmatch(IDENTIFIER, name) and name not in ids and name != 'service-demo')
        ids.add(name)
        require(row['bridge'] in BRIDGES[engine])
        for title in (row['title'], row.get('window',row['title'])):
            require(isinstance(title,str) and title.isprintable() and 0 < len(title) <= 128)
        allowed = {'id','engine','title','bridge'}
        if engine == 'Phaser':
            allowed.update(('viewport','audio'))
            view = row['viewport']
            require(set(view)=={'width','height'} and all(type(n) is int and 1 <= n <= 4096 for n in view.values()))
            require(type(row['audio']) is list and len(row['audio']) <= 32)
            for path in row['audio']:
                require(re.fullmatch(r'(?:[a-zA-Z0-9_-]+/)*[a-zA-Z0-9_-]+\.wav',path))
        if engine in BRIDGES:
            allowed.add('bundle')
            require(re.fullmatch('[a-f0-9]{64}',row['bundle']))
        if engine in ('Web','Lynx'):
            if 'marketId' in row:
                allowed.add('marketId')
                project = row['marketId']
                require((row.get('role') != 'media' and engine != 'Web' or 'updateKey' in row) and type(project) is str and
                        re.fullmatch(r'[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}', project)
                        and project not in projects)
                projects.add(project)
                if 'updateKey' in row:
                    allowed.add('updateKey')
                    require(type(row['updateKey']) is str and re.fullmatch('04[a-f0-9]{128}',row['updateKey']))
        if engine == 'Lynx':
            allowed.update(('manifest','source','role','storage','record','window','optionalIOS'))
            role = row['role']
            require(row['source'] == SOURCES[role] and re.fullmatch('[a-f0-9]{64}',row['manifest']))
            if role == 'companion' and 'delegateSeat' in row:
                allowed.update(('delegateSeat','delegateLabel'))
                require(re.fullmatch(FIELD,row['delegateSeat']))
                label = row.get('delegateLabel',row['delegateSeat'])
                require(type(label) is str and label.isprintable() and 0 < len(label) <= 64)
            if role == 'media':
                allowed.add('windowsPolicy')
                require(re.fullmatch('[a-f0-9]{64}',row['windowsPolicy']))
            if role in ('media','standard'):
                # onlyKey is the Windows helper's legacy single-key restriction.
                allowed.add('onlyKey')
                if 'onlyKey' in row:
                    require(row.get('storage') and 'record' not in row and re.fullmatch(FIELD,row['onlyKey']))
                if role == 'media':
                    require('onlyKey' in row or 'record' in row)
            if role == 'table':
                allowed.update(('seats','seatLabels'))
                require(type(row['seats']) is list and 1 <= len(row['seats']) == len(set(row['seats'])) <= 5
                        and all(re.fullmatch(FIELD,x) for x in row['seats']))
                labels = row.get('seatLabels',{})
                require(type(labels) is dict and set(labels) <= set(row['seats']))
                require(all(type(v) is str and v.isprintable() and 0 < len(v) <= 64 for v in labels.values()))
            if role == 'table' and 'compatibleSave' in row:
                allowed.add('compatibleSave')
                require(re.fullmatch('[a-f0-9]{64}',row['compatibleSave']) and row['compatibleSave'] != row['bundle'])
            for key in ('storage','optionalIOS'):
                require(type(row.get(key,False)) is bool)
            if 'record' in row:
                record = row['record']
                require(row.get('storage') and set(record) == {'key','required','optional'})
                require(re.fullmatch(FIELD,record['key']) and type(record['required']) is list
                        and type(record['optional']) is list and record['required'])
                fields = record['required'] + record['optional']
                require(len(fields) == len(set(fields)) <= 8 and all(re.fullmatch(FIELD,x) for x in fields))
        require(set(row) <= allowed)
    return rows


def verify(row, app):
    require(app.is_dir() and not app.is_symlink())
    for name, key in [('app.json','manifest'),('main.lynx.bundle','bundle')]:
        path = app / name
        require(path.is_file() and not path.is_symlink() and 0 < path.stat().st_size <= 4*1024*1024)
        require(hashlib.sha256(path.read_bytes()).hexdigest() == row[key])


def objc(value):
    if value is True:
        return '@YES'
    if isinstance(value, dict):
        return '@{' + ', '.join(objc(k)+':'+objc(v) for k,v in value.items()) + '}'
    if isinstance(value, list):
        return '@[' + ', '.join(map(objc,value)) + ']'
    return '@' + json.dumps(value, ensure_ascii=False)


def engine_entry(engine):
    return next(r for r in load(default_review()) if r['engine'] == engine)


def read_service_registry(directory):
    if directory is None:
        return []
    path = directory/'services.json'
    require(not path.is_symlink() and not (directory/'services').is_symlink())
    if not path.exists():
        return []
    require(path.is_file())
    return json.loads(path.read_text(encoding='utf-8'),object_pairs_hook=unique)


def validate_service_registry(entries):
    """Only reviewed protocol fields and public UI text may enter services.json."""
    required = {'id','slug','version','profile','command','reply','bundle','apiSha256',
                'valueKey','readMethod','writeMethod','title'}
    numbers = {'apiVersion','minimum','maximum','step'}
    text = {'title','unit','description','readDescription','valueText'}
    groups = {'labels':{'increment','reset'}, 'notices':{'reading','granted'}}
    presentation = text | set(groups)
    require(type(entries) is list and len(json.dumps(entries,ensure_ascii=False).encode()) <= 65536)
    for entry in entries:
        require(type(entry) is dict and required | numbers <= set(entry)
                and set(entry) <= required | numbers | presentation | {'en'})
        require(all(type(entry[key]) is str for key in required))
        require(all(type(entry[key]) is int for key in numbers))
        require(re.fullmatch(r'/[a-zA-Z0-9_-]{1,32}',entry['command']))
        translated = entry.get('en', {})
        require(type(translated) is dict and set(translated) <= presentation)
        for copy in (entry, translated):
            require(all(type(copy[key]) is str for key in text.intersection(copy)))
            for group, allowed in groups.items():
                values = copy.get(group, {})
                require(type(values) is dict and set(values) <= allowed
                        and all(type(value) is str for value in values.values()))
    for key in ('id','slug','command'):
        require(len({row[key].casefold() for row in entries}) == len(entries))


def services():
    directory = distribution()
    entries = read_service_registry(directory)
    validate_service_registry(entries)
    files = {}
    for entry in entries:
        require(entry['profile']=='counter' and re.fullmatch(IDENTIFIER,entry['slug']))
        require(re.fullmatch(r'[a-f0-9-]{36}',entry['id']) and entry['apiVersion']==1)
        # The value shares state and write packets with these protocol fields.
        require(entry['valueKey'] not in ('ready', 'revision', 'expectedRevision'))
        for key in ('valueKey','readMethod','writeMethod'):
            require(re.fullmatch(FIELD,entry[key]))
        for key in ('minimum','maximum','step'):
            require(type(entry[key]) is int)
        require(0 <= entry['minimum'] < entry['maximum'] <= 999 and 1 <= entry['step'] <= entry['maximum'] - entry['minimum'])
        for key in ('title','version','reply'):
            require(type(entry[key]) is str and entry[key].isprintable() and 1 <= len(entry[key]) <= 256)
        require(not (directory/'services'/entry['slug']).is_symlink())
        require(entry['reply'].count('{0}') == 1)
        assets = files[entry['slug']] = {}
        for name,key,limit in [('service.js','bundle',2800),('api.json','apiSha256',65536)]:
            source = directory/'services'/entry['slug']/name
            require(source.is_file() and not source.is_symlink() and 0 < source.stat().st_size <= limit)
            assets[name] = source.read_bytes()
            require(hashlib.sha256(assets[name]).hexdigest()==entry[key])
        methods = json.loads(assets['api.json'],object_pairs_hook=unique)['methods']
        read, write = methods[entry['readMethod']], methods[entry['writeMethod']]
        require(read['access']=='read' and write['access']=='control' and methods['stop']['access']=='stop')
        require(read['output']==write['output'])
        shape = dict(type='integer',minimum=entry['minimum'],maximum=entry['maximum'])
        for schema in (read['output'],write['input']):
            require(schema['properties'].get(entry['valueKey'])==shape)
    return entries,files


def counter():
    entries,files = services()
    strings = ('id','slug','title','version','bundle','command','reply','valueKey','readMethod','writeMethod')
    numbers = ('minimum','maximum','step','apiVersion','size')
    lines = ['struct ReviewedCounter {']
    lines += ['  let '+key+': String' for key in strings]
    lines += ['  let '+key+': Int' for key in numbers]
    lines.append('  static let all: [ReviewedCounter] = [')
    for entry in entries:
        row = dict(entry,size=len(files[entry['slug']]['service.js']))
        fields = [key+': '+json.dumps(row[key],ensure_ascii=False) for key in strings+numbers]
        lines.append('    ReviewedCounter('+', '.join(fields)+'),')
    return '\n'.join(lines+['  ]','}', ''])


def replay_formats(rows, root=None):
    # Only operator-reviewed files are eligible. A downloaded script cannot
    # choose a format or request access to an active save.
    root = root or distribution_file('replays')
    if root is None:
        return {}
    formats = {}
    def field(value):
        require(type(value) is str and re.fullmatch(r'[A-Za-z][A-Za-z0-9_]{0,47}(?:\.[A-Za-z][A-Za-z0-9_]{0,47})?',value))
        reserved = {'private','observation','observations','input','inputs','pending','records','choices',
                    'sealedhumanchoice','bindings','handle','token','secret','__proto__','constructor','prototype'}
        require(not reserved.intersection(value.lower().split('.')))
    def literal(value):
        require(type(value) is str and len(value)<=128 and
                all(c in '\n　' or c.isprintable() for c in value))
    for row in rows:
        if row.get('role')!='table':
            continue
        name = row['id']
        require(re.fullmatch(IDENTIFIER,name))
        path = root/(name+'.json')
        require(not path.is_symlink())
        if not path.exists():
            continue
        require(path.is_file() and path.stat().st_size<=8192)
        fmt = json.loads(path.read_bytes(),object_pairs_hook=unique)
        require(type(fmt) is dict and set(fmt)=={'id','bundle','lines','highlight','result'} and
                fmt['id']==name and fmt['bundle']==row['bundle'])
        field(fmt['highlight'])
        require(type(fmt['result']) is list and 1<=len(fmt['result'])<=8 and fmt['result'][0]=='label')
        for key in fmt['result']:
            field(key)
        require(type(fmt['lines']) is list and 1<=len(fmt['lines'])<=16)
        for line in fmt['lines']:
            require(type(line) is list and 1<=len(line)<=12 and any(type(x) is dict for x in line))
            for part in line:
                if type(part) is str:
                    literal(part)
                    continue
                require(type(part) is dict and 'field' in part and set(part)<={'field','join','history'})
                field(part['field'])
                literal(part.get('join',''))
                require(type(part.get('history',False)) is bool)
        formats[name] = json.dumps(fmt,ensure_ascii=False,separators=(',',':'))
    return formats


def migration_owners(rows, path=None):
    # A former global namespace has exactly one owner. No fallback by title,
    # first available app, engine or identical script in a different project.
    path = path or distribution_file('game-migrations.json')
    if path is None:
        return {}
    require(not path.is_symlink())
    if not path.exists():
        return {}
    require(path.is_file() and path.stat().st_size<=2048)
    rules = json.loads(path.read_bytes(),object_pairs_hook=unique)
    require(type(rules) is dict and set(rules)<={'companion','table'})
    owners, seen = {}, set()
    for role, rule in rules.items():
        require(type(rule) is dict and set(rule)=={'id','bundle','manifest'})
        name = rule['id']
        require(type(name) is str and re.fullmatch(IDENTIFIER,name) and name not in seen)
        seen.add(name)
        for key in ['bundle','manifest']:
            require(type(rule[key]) is str and re.fullmatch('[a-f0-9]{64}',rule[key]))
        for row in rows:
            if row['id'] != name:
                continue
            require(row.get('role')==role and all(row.get(k)==v for k,v in rule.items()))
            owners[role] = name
    return owners


def generated(rows, replay_root=None, migration_path=None):
    comment = '// Generated by native/distribution/review.py from reviewed distribution input.\n'
    profiles, apps = [], []
    for row in rows:
        if row['engine'] == 'Lynx':
            profile = dict(title=row.get('window',row['title']), bundle=row['bundle'], manifest=row['manifest'])
            if row['role'] != 'standard':
                profile['direct' if row['role']=='media' else row['role']] = True
            if 'delegateSeat' in row:
                profile['delegateSeat'] = row['delegateSeat']
            if 'compatibleSave' in row:
                profile['compatibleSave'] = row['compatibleSave']
            if row.get('storage'):
                profile['storage'] = True
            if 'record' in row:
                profile['record'] = row['record']
            if 'updateKey' in row:
                if row['role']=='media':
                    profile['mediaUpdate'] = True
                profile.update(updateKey=row['updateKey'], updatePolicy=update_policy(row), marketId=row['marketId'])
            profiles.append('  '+objc(row['id'])+':'+objc(profile))
        args = [json.dumps(row.get(k,''),ensure_ascii=False) for k in
                ('id','title','engine','bridge','manifest','bundle')]
        args += ['.' + row.get('role','standard'), 'true' if row.get('storage') else 'false']
        args.append(json.dumps(row.get('seats',[])))
        labels = row.get('seatLabels',{})
        args.append('[' + ', '.join(json.dumps(key)+': '+json.dumps(value,ensure_ascii=False)
                                    for key,value in labels.items()) + ']' if labels else '[:]')
        args.append(json.dumps(row.get('marketId','')))
        if 'updateKey' in row:
            args.extend([json.dumps(row['updateKey']),json.dumps(update_policy(row))])
        apps.append('    ReviewedApp('+', '.join(args)+')')
    phasers = [r for r in rows if r['engine']=='Phaser']
    titles = {r['id']:r['title'] for r in phasers}
    godot = {r['id']:r['bundle'] for r in rows if r['engine']=='Godot'}
    bridges = {r['id']:r['bridge'] for r in rows if r['engine']=='Godot'}
    web = {r['id']:{k:r[k] for k in ('id','title','bundle')} for r in rows if r['engine']=='Web'}
    for r in rows:
        if r['engine']=='Web' and 'updateKey' in r:
            web[r['id']].update(web=True,marketId=r['marketId'],updateKey=r['updateKey'],updatePolicy=update_policy(r))
    stages = []
    for row in phasers:
        values = [row['id'], row['bundle'], row['viewport']['width'], row['viewport']['height']]
        audio = ', '.join([*map(json.dumps, row['audio']), 'nullptr'])
        stages.append('    {' + ', '.join(map(json.dumps, values)) + ', {' + audio + '}}')
    config = """#ifdef __cplusplus
#include <cstring>
struct PHStage {
  const char *key, *digest;
  unsigned width, height;
  const char *audio[33];
  bool permits(const char *path) const {
    for (auto name : audio) if (path && name && !std::strcmp(path, name)) return true;
    return false;
  }
};
static inline const PHStage *phStage(const char *key) {
  static const PHStage stages[] = {
""" + ',\n'.join(stages + ['    {}']) + """
  };
  for (const auto &s : stages) if (key && s.key && !std::strcmp(key, s.key)) return &s;
  return nullptr;
}
#endif
"""
    entries, _ = services()
    config += '#define PH_LOCAL_COMMANDS '+objc([entry['command'] for entry in entries])+'\n'
    yield GENERATED/'Engines.h', (comment + '#pragma once\n' + config + '#define PH_EMBED_PHASER ' +
        str(int(bool(phasers))) + '\n#ifdef __OBJC__\n' +
        'static inline NSString *PHStageTitle(NSString *key) { return key ? ' +
        objc(titles) + '[key] : nil; }\n' +
        'static inline NSString *PHGodotBridge(NSString *key) { return key ? ' +
        objc(bridges) + '[key] : nil; }\n' +
        'static inline NSString *PHGodotDigest(NSString *key) { return key ? ' +
        objc(godot) + '[key] : nil; }\n' +
        'static inline NSDictionary *PHWebPackage(NSString *key) { return key ? ' +
        objc(web) + '[key] : nil; }\n#endif\n')
    yield GENERATED/'profiles.inc', comment+'@{\n'+',\n'.join(profiles)+'\n}\n'
    owners = migration_owners(rows,migration_path)
    replays = [json.dumps(key)+': '+json.dumps(text,ensure_ascii=False)
               for key,text in replay_formats(rows,replay_root).items()]
    yield GENERATED/'Catalog.swift', (comment+'extension ReviewedApp {\n  static let all: [ReviewedApp] = [\n'
                                 +',\n'.join(apps)+'\n  ]\n  static let replayFormats: [String:String] = '
                                 + ('['+', '.join(replays)+']' if replays else '[:]')
                                 + '\n  static let legacyCompanionID: String? = '+(json.dumps(owners['companion']) if 'companion' in owners else 'nil')
                                 + '\n  static let legacyTableID: String? = '+(json.dumps(owners['table']) if 'table' in owners else 'nil')
                                 + '\n}\n'+counter())


def output(destination, content):
    with tempfile.NamedTemporaryFile(dir=destination.parent, delete=False) as temp:
        temp.write(content)
    os.replace(temp.name,destination)


def stage_web(rows, target, projects, sdk, override=None):
    require(not target.is_symlink() and 1000 <= len(sdk) <= 512*1024)
    packages = []
    for row in rows:
        if row['engine'] != 'Web':
            continue
        name = row['id']
        require(re.fullmatch(IDENTIFIER, name))
        source = override or projects/name/'index.html'
        require(source.is_file() and not source.is_symlink() and 0 < source.stat().st_size <= 4*1024*1024)
        data = source.read_bytes()
        require(hashlib.sha256(data).hexdigest() == row['bundle'])
        app = target/name
        require(not app.is_symlink() and (not app.exists() or app.is_dir()))
        packages.append((app,data))
    for app,data in packages:
        app.mkdir(parents=True,exist_ok=True)
        output(app/'index.html',data)
        output(app/'minigame.js',sdk)


def preview(rows, included, target):
    # Optional display metadata is never an admission or launch source.
    index = target/'preview-catalog.json'
    require(not index.is_symlink())
    previous = []
    if index.is_file():
        require(index.stat().st_size <= 256*1024)
        previous = json.loads(index.read_bytes(),object_pairs_hook=unique)
        require(type(previous) is list)
    directory = distribution()
    path = directory/'preview-catalog.json' if directory else None
    details = {}
    if included and path is not None and path.is_file():
        require(not path.is_symlink() and path.stat().st_size <= 256*1024)
        for item in json.loads(path.read_bytes(),object_pairs_hook=unique):
            require(item['id'] not in details)
            details[item['id']] = item
    catalog = []
    for row in rows:
        name = row['id']
        if name not in included:
            continue
        metadata = details.get(name,{})
        kind = row['engine'].lower()
        mode = 'external' if kind in ('web','godot') else {'media':'media','table':'replay'}.get(row.get('role'),'standard')
        item = dict(id=name, title=row['title'], kind=kind, method=row['bridge'], mode=mode,
                    description=metadata.get('description',''), icon=metadata.get('icon','play'))
        if 'record' in row:
            item['storageProbe'] = True
        require(type(item['description']) is str and type(item['icon']) is str)
        if 'artSha256' in metadata:
            icons = directory/'preview-icons'
            source = icons/(name+'.png')
            require(not icons.is_symlink() and source.is_file() and not source.is_symlink()
                    and source.stat().st_size <= 2*1024*1024)
            data = source.read_bytes()
            digest = hashlib.sha256(data).hexdigest()
            require(data.startswith(b'\x89PNG\r\n\x1a\n') and digest == metadata['artSha256'])
            item['artSha256'] = digest
            output(target/source.name,data)
        catalog.append(item)
    # Retire only files owned by the previous catalog, even when an ID
    # disappeared from the review table. Do not glob the bundle's Resources.
    current = {row['id'] for row in catalog if 'artSha256' in row}
    for old in previous:
        if 'artSha256' not in old or old['id'] in current:
            continue
        require(re.fullmatch(IDENTIFIER,old['id']))
        icon = target/(old['id']+'.png')
        if icon.exists():
            require(not icon.is_symlink() and icon.stat().st_size <= 2*1024*1024 and
                    hashlib.sha256(icon.read_bytes()).hexdigest()==old['artSha256'])
            icon.unlink()
    if catalog:
        encoded = json.dumps(catalog,ensure_ascii=False).encode()
        require(len(catalog) <= 256 and len(encoded) <= 256*1024)
        output(index,encoded)
    else:
        index.unlink(missing_ok=True)


def stage(rows, platform, target, enabled, phaser=False):
    require(not target.is_symlink())
    target.mkdir(parents=True,exist_ok=True)
    ios = platform == 'ios'
    included = set()
    for row in rows:
        app = target / row['id']
        engine = row['engine']
        if engine != 'Lynx':
            if ios:
                checks = {'Phaser':'stars.plist','Godot':row['id']+'.pck','Web':'index.html'}
                if (app/checks[engine]).is_file():
                    included.add(row['id'])
            elif (engine == 'Phaser' and phaser) or os.getenv('PHUB_'+engine.upper()) == '1':
                included.add(row['id'])
            continue
        source = row['source']
        root = FLUTTER/'build/miniapps'/row['id']
        if source == 'table' and os.getenv('MINIAPP_OUTPUT'):
            root = Path(os.environ['MINIAPP_OUTPUT'])/row['id']
        if source == 'preview':
            root = Path(os.getenv('PHUB_MINIAPPS_DIR',FLUTTER.parent.parent.parent/'miniapps'))/row['id']
        binary = root/'dist/main.lynx.bundle'
        include = enabled
        if source == 'preview':
            include = (os.getenv('PHUB_IOS_DIRECT_PREVIEW',os.getenv('PHUB_IOS_BILILITE')) if ios
                       else os.getenv('PHUB_APPLE_DIRECT_PREVIEW')) == '1'
        elif source == 'table':
            include = os.getenv('PHUB_TABLES',os.getenv('PHUB_SEVEN')) == '1'
        elif ios and row.get('optionalIOS') and not binary.exists():
            include = False
        require(not app.is_symlink())
        for name in ('app.json','main.lynx.bundle','capabilities.json'):
            existing = app/name
            require(not existing.is_symlink() and (not existing.exists() or
                    existing.is_file() and existing.stat().st_nlink == 1))
        if not include:
            for name in ('app.json','main.lynx.bundle','capabilities.json'):
                (app/name).unlink(missing_ok=True)
            continue
        require(enabled)
        require(binary.is_file() and not binary.is_symlink() and 0 < binary.stat().st_size <= 4*1024*1024)
        if source == 'table':
            require(not ios or os.getenv('PHUB_IOS_LLAMA_LIB'))
            manifest = b'{}\n'
        elif source == 'archive':
            with zipfile.ZipFile(root/'source.zip') as archive:
                require(archive.namelist().count('src/app.json') == 1)
                require(archive.getinfo('src/app.json').file_size <= 4*1024*1024)
                manifest = archive.read('src/app.json')
        else:
            manifest = (root/'src/app.json').read_bytes()
        bundle = binary.read_bytes()
        require(hashlib.sha256(manifest).hexdigest() == row['manifest'])
        require(hashlib.sha256(bundle).hexdigest() == row['bundle'])
        app.mkdir(parents=True,exist_ok=True)
        (app/'app.json').write_bytes(manifest)
        (app/'main.lynx.bundle').write_bytes(bundle)
        verify(row,app)
        included.add(row['id'])
        if not ios and source == 'preview':
            caps = subprocess.check_output([target.parent/'MacOS/PHubLynx','--media-capabilities',row['id']])
            features = json.loads(caps)
            needs = json.loads((app/'app.json').read_bytes())['hostCapabilities']['required']
            require(all(features.get(k)==1 for k in needs))
            output(app/'capabilities.json',caps)
    preview(rows,included,target)
    entries,files = services()
    output(target/'services.json',json.dumps(entries,ensure_ascii=False).encode())
    dependencies = target/'service-dependencies.json'
    marker = target/'service-demo.enabled'
    marker.unlink(missing_ok=True)
    dependencies.unlink(missing_ok=True)
    if enabled and os.getenv('CONFIGURATION') == 'Debug' and os.getenv('PHUB_SERVICE_DEMO') == ('YES' if ios else '1'):
        # Match the fixture compiled into the opt-in Rust page, also in a standalone checkout.
        demo = FLUTTER.parents[1]/'shared/fixtures/android/example-miniapp/service-dependencies.json'
        require(demo.is_file() and not demo.is_symlink() and demo.stat().st_size <= 65536)
        data = demo.read_bytes()
        require(hashlib.sha256(data).hexdigest() == '003fd37bcb91c923f010f08ced0f7704d7da46b0eb2bdaa6da28798636f1a27e')
        output(dependencies,data)
        if not ios:
            output(marker,b'')


def write_services(target, entries, files):
    for entry in entries:
        directory = target/entry['slug']
        require(not directory.is_symlink())
        directory.mkdir(parents=True,exist_ok=True)
        for name,content in files[entry['slug']].items():
            output(directory/name,content)


def ios_previous(bundle):
    """Identify generated resources only. Never follow links into another product."""
    apps = bundle/'PHubApps'
    engine = bundle/'PHubOrbit'
    owned = set()
    for path in (apps, engine):
        require(not path.is_symlink())
        if not path.exists():
            continue
        require(path.is_dir())
        owned.add(path.name)
        for child in path.iterdir():
            require(not child.is_symlink())
            if path == engine:
                require(child.is_file() and child.name in {
                    'version','godot.js','godot.wasm','godot.audio.worklet.js',
                    'godot.audio.position.worklet.js','index.html','launch.js','Orbit.gd','LICENSE-Godot.txt'})
            elif child.is_dir():
                require(re.fullmatch(IDENTIFIER,child.name))
                for resource in child.iterdir():
                    require(not resource.is_symlink() and resource.is_file() and resource.name in {
                        'app.json','main.lynx.bundle','capabilities.json','index.html','minigame.js',
                        'stars.plist',child.name+'.pck'})
            else:
                require(child.is_file() and (child.name in {'preview-catalog.json','services.json',
                    'service-dependencies.json','service-demo.enabled'} or
                    (child.suffix == '.png' and re.fullmatch(IDENTIFIER,child.stem))))
    registry = apps/'services.json'
    if registry.exists():
        require(registry.stat().st_size <= 65536)
        entries = json.loads(registry.read_bytes(),object_pairs_hook=unique)
        require(type(entries) is list)
        for entry in entries:
            slug = entry['slug']
            require(re.fullmatch(IDENTIFIER,slug) and slug not in owned)
            folder = bundle/slug
            require(not folder.is_symlink())
            if not folder.exists():
                continue
            require(folder.is_dir())
            keys = {'service.js':'bundle','api.json':'apiSha256'}
            require({asset.name for asset in folder.iterdir()} == set(keys))
            for asset in folder.iterdir():
                require(asset.name in keys and not asset.is_symlink() and asset.is_file()
                        and asset.stat().st_size <= 65536
                        and hashlib.sha256(asset.read_bytes()).hexdigest() == entry[keys[asset.name]])
            owned.add(slug)
    for folder in bundle.iterdir():
        if re.fullmatch(IDENTIFIER, folder.name) and folder.name not in owned:
            require(not folder.is_symlink())
            if folder.is_dir():
                for name in ('service.js', 'api.json'):
                    require(not (folder/name).is_symlink() and not (folder/name).exists())
    return owned


def package_ios(rows, bundle, enabled):
    # Rebuild even when every reviewed engine is disabled. In-place updates
    # cannot tell whether an old package is still meant to ship.
    require(not bundle.is_symlink())
    bundle.mkdir(parents=True,exist_ok=True)
    previous = ios_previous(bundle)
    with tempfile.TemporaryDirectory(dir=bundle.parent) as temp:
        candidate = Path(temp)
        apps = candidate/'PHubApps'
        engines = {row['engine'] for row in rows}
        for engine, script, target in (
                ('Web', HERE.parent/'web/fixture.py', apps),
                ('Phaser', FLUTTER/'ios/stage-stars.py', apps),
                ('Godot', FLUTTER/'ios/stage-orbit.py', candidate)):
            if engine in engines:
                subprocess.run([sys.executable,'-B',str(script),str(target)],check=True)
        entries, files = services()
        write_services(candidate, entries, files)
        stage(rows, 'ios', apps, enabled)
        require(json.loads((apps/'services.json').read_bytes()) == entries)
        incoming = ios_previous(candidate)
        require(incoming == {p.name for p in candidate.iterdir()})
        for name in incoming:
            require(not (bundle/name).is_symlink() and
                    (name in previous or not (bundle/name).exists()))
        # Keep backups outside the signed product until every rename succeeds.
        backup = Path(tempfile.mkdtemp(dir=bundle.parent))
        moved = []
        try:
            for name in sorted(previous):
                (bundle/name).rename(backup/name)
            for name in sorted(incoming):
                (candidate/name).rename(bundle/name)
                moved.append(name)
        except BaseException:
            for name in reversed(moved):
                (bundle/name).rename(candidate/name)
            for path in backup.iterdir():
                path.rename(bundle/path.name)
            backup.rmdir()
            raise
        shutil.rmtree(backup)


if __name__ == '__main__':
    op, *args = sys.argv[1:]
    if op == 'verify':
        for row in load(Path(args[0])):
            if row['engine']=='Lynx':
                verify(row,Path(args[1])/row['id'])
    else:
        rows = load(default_review())
        for path, content in generated(rows):
            if op == 'generate':
                if path.is_file() and path.read_text(encoding='utf-8') == content:
                    continue
                path.parent.mkdir(exist_ok=True)
                with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as out:
                    out.write(content.encode('utf-8'))
                os.replace(out.name,path)
            elif path.read_text(encoding='utf-8') != content:
                raise SystemExit('Stale reviewed catalog, run native/distribution/review.py generate')
        if op == 'generate':
            flags = FLUTTER/'ios/.generated/HostEngines.xcconfig'
            flags.parent.mkdir(parents=True, exist_ok=True)
            link = '-lphub_phaser' if any(row['engine'] == 'Phaser' for row in rows) else ''
            flags.write_text('PHUB_PHASER_LINK = ' + link + '\n', encoding='ascii')
        if op == 'archives':
            print(' '.join(row['id'] for row in rows if row.get('source')=='archive'))
        elif op == 'media':
            print(' '.join(row['id'] for row in rows if row.get('role')=='media'))
        elif op == 'services':
            write_services(Path(args[0]), *services())
        elif op == 'package-ios':
            package_ios(rows, Path(args[0]), Path('.generated/Lynx.xcconfig').is_file())
        elif op == 'id':
            print(next((row['id'] for row in rows if row['engine']==args[0]),''))
        elif op == 'engines':
            print(' '.join(row['engine'] for row in rows))
        elif op in ('macos','ios'):
            stage(rows,op,Path(args[0]),op=='macos' or Path('.generated/Lynx.xcconfig').is_file(),args[1:]==['true'])
        elif op in ('tables','table-digest'):
            tables = [r for r in rows if r.get('role')=='table']
            if op == 'table-digest':
                require(len(tables)==1)
                print(tables[0]['bundle'])
            else:
                for row in tables:
                    require(row['manifest']==hashlib.sha256(b'{}\n').hexdigest())
                    print(row['id'], row['bundle'])
        else:
            require(op in ('generate','check'))
