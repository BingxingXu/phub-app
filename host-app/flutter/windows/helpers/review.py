"""Compile trusted distribution records. Never read grants from the package."""
import json
from hashlib import sha256
from pathlib import Path
import runpy
import sys

distribution = Path(__file__).resolve().parents[2] / 'native/distribution'
shared = runpy.run_path(str(distribution / 'review.py'))
require = shared['require']
# Each privileged Lynx role still owns a separate helper and permission surface.
profiles = {'standard': 'settings', 'Phaser': 'phaser', 'Web': 'web', 'Godot': 'godot'}


def quoted(value):
    return json.dumps(value, ensure_ascii=False)


def storage_profile(row):
    name, title = row['id'], quoted(row['title'])
    caption = quoted(row.get('window', row['title']))
    record = row.get('record', {})
    def fields(key):
        return '{' + ','.join(map(quoted, record.get(key, []))) + '}'
    policy = ','.join([quoted(row.get('onlyKey', '')), quoted(record.get('key', '')),
                       fields('required'), fields('optional')])
    return f'  {{{{"{name}",{title},L{caption},L"PHub.{name}"}},{policy}}},'


def phaser_review(rows):
    # The resource digest alone cannot attest the audio whitelist or viewport.
    return sha256(json.dumps(rows,sort_keys=True,separators=(',',':')).encode()).hexdigest()


def generate(rows, out, replay_root=None, migration_path=None):
    out.mkdir(exist_ok=True,parents=True)
    slots = {}
    for row in rows:
        key = row.get('role', row['engine'])
        require(key in ('standard','media','companion','table') if row['engine']=='Lynx' else key in profiles)
        if row['engine'] == 'Lynx':
            bridge = {'companion':'gameIntro', 'standard':'setNavigationBarColor'}.get(key, 'ready')
            require(row['bridge'] == bridge)
        if key in ('media','standard'):
            require(row.get('storage') and (('onlyKey' in row) != ('record' in row)))
            if key == 'media':
                require(row.get('windowsPolicy'))
        else:
            require(not row.get('storage'))
        if key == 'Web':
            require(row.get('bundle'))
        slots.setdefault(key,row)
    cpp, cmake = [], []
    owners = shared['migration_owners'](rows,migration_path)
    for role in ('table','companion'):
        cpp.append('inline constexpr char legacy'+role.title()+'ID[] = '+quoted(owners.get(role,''))+';')
    cpp.append('inline const std::map<std::string,std::string> replayFormats{')
    for name, text in shared['replay_formats'](rows,replay_root).items():
        cpp.append('  {' + quoted(name) + ',' + quoted(text) + '},')
    cpp.append('};')
    for key, symbol in profiles.items():
        row = slots.get(key, {})
        name = row.get('id','')
        title = row.get('title','')
        caption = row.get('window', title)
        cpp.append(f'inline constexpr Template {symbol}{{{quoted(name)}, {quoted(title)}, '
                   f'L{quoted(caption)}, L"PHub.{name}"}};')
        # Only validated identifiers and SHA-256 hashes enter CMake.
        for field in ('id','bundle','manifest','windowsPolicy','compatibleSave'):
            cmake.append(f'set(REVIEW_{key.upper()}_{field.upper()} "{row.get(field,"")}")')
    for engine in ('Web','Phaser','Godot'):
        games = [r for r in rows if r['engine']==engine]
        require(len(games)<=64)
        if engine == 'Phaser':
            cmake.append(f'set(REVIEW_PHASER_CONFIG "{phaser_review(games)}")')
        cpp.append('inline const std::vector<Game> '+engine.lower()+'Games{')
        cmake.append('set(REVIEW_'+engine.upper()+'_IDS "'+';'.join(r['id'] for r in games)+'")')
        for index, game in enumerate(games):
            name,title = game['id'],game['title']
            view = game.get('viewport',{})
            # Resource 102 remains reserved for the shared SDK.
            rc = 101 if not index else 102 + index
            config_hash = ''
            if engine=='Godot':
                config = ('[application]\nrun/flush_stdout_on_print=true\nconfig/use_custom_user_dir=true\n'
                          f'config/custom_user_dir_name="PHub/Godot/{name}"\n[debug]\n'
                          'file_logging/enable_file_logging=false\nfile_logging/enable_file_logging.pc=false\n').encode()
                (out/(name+'.cfg')).write_bytes(config)
                config_hash = sha256(config).hexdigest()
            cpp.append(f'  {{"{name}", {quoted(title)}, L{quoted(title)}, L"PHub.{name}", '
                       f'"{game["bundle"]}", {view.get("width",0)}, {view.get("height",0)}, {rc}, "{config_hash}"}},')
            cmake.append(f'set(REVIEW_DIGEST_{name} "{game["bundle"]}")')
        cpp.append('};')
    media = [r for r in rows if r.get('role')=='media']
    require(len(media)<=64)
    cmake.append('set(REVIEW_MEDIA_IDS "'+';'.join(r['id'] for r in media)+'")')
    cpp.append('inline const std::vector<StoragePolicy> mediaProfiles{')
    for r in media:
        name = r['id']
        cpp.append(storage_profile(r))
        for field,label in [('bundle','DIGEST'),('manifest','MANIFEST'),('windowsPolicy','POLICY')]:
            cmake.append(f'set(REVIEW_{label}_{name} "{r[field]}")')
    cpp.append('};')
    storage = [r for r in rows if r.get('role')=='standard']
    require(len(storage)<=64)
    cmake.append('set(REVIEW_STORAGE_IDS "'+';'.join(r['id'] for r in storage)+'")')
    cpp.append('inline const std::vector<StoragePolicy> storageProfiles{')
    for r in storage:
        name = r['id']
        cpp.append(storage_profile(r))
        cmake.append(f'set(REVIEW_DIGEST_{name} "{r["bundle"]}")')
    cpp.append('};')
    companions = [r for r in rows if r.get('role')=='companion']
    require(len(companions)<=64)
    cmake.append('set(REVIEW_COMPANION_IDS "'+';'.join(r['id'] for r in companions)+'")')
    cpp.append('inline const std::vector<CompanionProfile> companionProfiles{')
    for r in companions:
        name,title = r['id'],quoted(r['title'])
        caption = quoted(r.get('window',r['title']))
        delegated = r.get('delegateSeat','')
        label = r.get('delegateLabel',delegated)
        cpp.append(f'  {{{{"{name}",{title},L{caption},L"PHub.{name}"}},{quoted(delegated)},L{quoted(label)}}},')
        cmake.append(f'set(REVIEW_DIGEST_{name} "{r["bundle"]}")')
    cpp.append('};')
    tables = [r for r in rows if r.get('role')=='table']
    require(len(tables)<=64)
    cmake.append('set(REVIEW_TABLE_IDS "'+';'.join(r['id'] for r in tables)+'")')
    cpp.append('inline const std::vector<TableProfile> tableProfiles{')
    for r in tables:
        name,title = r['id'],quoted(r['title'])
        caption = quoted(r.get('window',r['title']))
        seats = ','.join(map(quoted,r['seats']))
        labels = ','.join('{'+quoted(k)+','+quoted(v)+'}' for k,v in r.get('seatLabels',{}).items())
        cpp.append(f'  {{{{"{name}",{title},L{caption},L"PHub.{name}"}},'
                   f'"{r["bundle"]}","{r.get("compatibleSave","")}",{{{seats}}},{{{labels}}}}},')
        cmake.append(f'set(REVIEW_DIGEST_{name} "{r["bundle"]}")')
    cpp.append('};')
    cpp.append('inline const std::vector<MarketBinding> marketBindings{')
    web = [r for r in rows if r['engine']=='Web']
    web_updates = 'ON' if any(r.get('updateKey') for r in web) else 'OFF'
    cmake.append(f'set(REVIEW_WEB_UPDATES {web_updates})')
    for row in companions + storage + tables + [r for r in media + web if r.get('updateKey')]:
        values = [row.get(k,'') for k in ('id','marketId','bundle')]
        if row.get('updateKey'):
            values.extend([row['updateKey'],shared['update_policy'](row)])
        else:
            values.extend(['',''])
        cpp.append('  {' + ','.join(map(quoted,values)) + '},')
    cpp.append('};')
    market = [f'companionProfiles[{n}].app' for n in range(len(companions))]
    market.extend(f'storageProfiles[{n}].app' for n in range(len(storage)))
    market.extend(f'mediaProfiles[{n}].app' for n,r in enumerate(media) if r.get('updateKey'))
    for n,r in enumerate(web):
        if r.get('updateKey'):
            market.append('{' + ','.join(f'webGames[{n}].{field}' for field in ('id','title','caption','model')) + '}')
    market.extend(f'tableProfiles[{n}].app' for n in range(len(tables)))
    cpp.append('inline const std::vector<Template> market{'+','.join(market)+'};')
    out.mkdir(exist_ok=True,parents=True)
    for name, lines in [('reviewed.inc',cpp),('reviewed.cmake',cmake)]:
        dest = out / name
        text = '\n'.join(lines)+'\n'
        if not dest.exists() or dest.read_text(encoding='utf-8') != text:
            dest.write_text(text,encoding='utf-8')


def load(path=None):
    rows = shared['load'](path or shared['default_review'](),windows=True)
    extra = shared['distribution_file']('windows.json') if path is None else None
    if extra is not None:
        require(not extra.is_symlink())
        if extra.exists():
            rows += shared['load'](extra,windows=True)
    require(len(rows)==len({r['id'] for r in rows}))
    projects = [row['marketId'] for row in rows if 'marketId' in row]
    require(len(projects)==len(set(projects)))
    return rows


if __name__ == '__main__':
    path = Path(sys.argv[2]) if len(sys.argv)>2 else None
    out = Path(sys.argv[1])
    generate(load(path),out)
    runpy.run_path(str(Path(__file__).with_name('services.py')))['build'](out)
