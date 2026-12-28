"""Bind the reviewed service registry to the QuickJS worker."""
from hashlib import sha256
import json
from pathlib import Path
import re
import runpy
import sys

SHARED = runpy.run_path(str(Path(__file__).resolve().parents[2]/'native/distribution/review.py'))


def require(ok):
    if not ok:
        raise ValueError('Invalid service review or mismatched service bytes')


def unique(pairs):
    result = dict(pairs)
    require(len(result)==len(pairs))
    return result


def generate(rows, distribution, out):
    SHARED['validate_service_registry'](rows)
    if distribution is not None:
        require(not (distribution/'services').is_symlink())
    else:
        require(not rows)
    require(len(json.dumps(rows,ensure_ascii=False).encode()) < 65536)
    out.mkdir(exist_ok=True,parents=True)
    configs, scripts, modules = [], [], set()
    assets = out/'service-modules'
    assets.mkdir(exist_ok=True)
    for item in rows:
        require(item['profile']=='counter' and item['apiVersion']==1)
        require(re.fullmatch(r'[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}',item['id']))
        require(re.fullmatch(r'[a-z0-9-]{1,64}',item['slug']) and re.fullmatch(r'\d+\.\d+\.\d+',item['version']))
        # The value shares state and write packets with these protocol fields.
        require(item['valueKey'] not in ('ready', 'revision', 'expectedRevision'))
        for key in ['readMethod','writeMethod','valueKey']:
            require(re.fullmatch(r'[A-Za-z][A-Za-z0-9_]{0,63}',item[key]))
        folder = distribution/'services'/item['slug']
        require(not folder.is_symlink())
        def verified(name,key):
            path = folder/name
            require(not path.is_symlink() and 0 < path.stat().st_size <= 512*1024)
            raw = path.read_bytes()
            require(sha256(raw).hexdigest() == item[key])
            return raw.decode('utf-8')
        api = json.loads(verified('api.json','apiSha256'),object_pairs_hook=unique)['methods']
        source = verified('service.js','bundle')
        get, put = item['readMethod'], item['writeMethod']
        require(get in api and put in api and api[get]['access']=='read' and api[put]['access']=='control')
        require(api['stop']['access']=='stop' and api[get]['output']==api[put]['output'])
        require(all(type(item[k]) is int for k in ('minimum','maximum','step')))
        require(0 <= item['minimum'] < item['maximum'] <= 999 and 1 <= item['step'] <= item['maximum'] - item['minimum'])
        field = item['valueKey']
        shape = dict(type='integer',minimum=item['minimum'],maximum=item['maximum'])
        require(api[get]['output']['properties'].get(field)==shape and api[put]['input']['properties'].get(field)==shape)
        require(item['reply'].count('{0}')==1)
        export = 'export { createService };'
        require(source.count(export)==1 and source.rstrip().endswith(export))
        script = source.replace(export,'const service = createService({emit(){}}).methods;')
        def fields(names):
            return ', '.join(json.dumps(item[key]) for key in names.split())
        configs.append('  {'+fields('id slug title version apiVersion minimum maximum step command reply')+'},')
        require('\0' not in script)
        payload = script.encode('utf-8')
        digest = sha256(payload).hexdigest()
        modules.add(digest)
        (assets/(digest+'.js')).write_bytes(payload)
        scripts.append('  {'+fields('id minimum maximum valueKey readMethod writeMethod')+', '+json.dumps(digest)+'},')
    config = """#pragma once
#include <array>
#include <string>
struct PhCounter {
  const char *id, *slug, *title, *version;
  int apiVersion, minimum, maximum, step;
  const char *command, *reply;
};
inline constexpr std::array<PhCounter, %d> phCounters{{
%s
}};
inline const PhCounter* PhCounterCommand(const std::string& text) {
  for (const auto& row : phCounters) if (text == row.command) return &row;
  return nullptr;
}
inline bool PhPrivateCommand(const std::string& text) {
  // Reserve the old local wire operation even in an empty distribution.
  // Match input padding and ASCII case only for privacy, never for dispatch.
  const char* spaces = " \\t\\r\\n\\v\\f";
  const auto first = text.find_first_not_of(spaces);
  if (first == std::string::npos || text[first] != '/') return false;
  const auto size = text.find_last_not_of(spaces) - first + 1;
  if (size > 33) return false;
  auto fold = [](std::string value) {
    for (auto& ch : value) if ('A' <= ch && ch <= 'Z') ch = static_cast<char>(ch + ('a' - 'A'));
    return value;
  };
  const auto candidate = fold(text.substr(first, size));
  if (candidate == "/score") return true;
  for (const auto& row : phCounters) if (candidate == fold(row.command)) return true;
  return false;
}
""" % (len(rows),'\n'.join(configs))
    source = """#pragma once
typedef struct {
  const char *id;
  int minimum, maximum;
  const char *key, *read, *write, *digest;
} PhScript;
#ifndef PHUB_WORKER_ONLY
static const PhScript phScripts[] = {
%s
  {0,0,0,0,0,0,0}
};
#endif
""" % '\n'.join(scripts)
    (out/'modules.cmake').write_text('set(PHUB_SERVICE_MODULES '+
        ' '.join(sorted(modules))+')',encoding='ascii')
    (out/'counter_config.h').write_text(config,encoding='ascii')
    (out/'score_source.h').write_text(source,encoding='ascii')
    # A library built with an older evaluator must not survive an unchanged registry.
    digest = ""
    if rows:
        worker = Path(__file__).resolve().parent/'business/score_js.c'
        inputs = [sha256(worker.read_bytes()).hexdigest(), config, source, rows]
        digest = sha256(json.dumps(inputs,sort_keys=True).encode()).hexdigest()
    (out/'worker.sha256').write_text(sha256(worker.read_bytes()+source.split('#ifndef')[0].encode()).hexdigest() if rows else '',encoding='ascii')
    (out/'counter.sha256').write_text(digest,encoding='ascii')
    (out/'services.json').write_text(json.dumps(rows,ensure_ascii=False)+'\n',encoding='utf-8')
    return bool(rows)


def build(out):
    directory = SHARED['distribution']()
    rows = SHARED['read_service_registry'](directory)
    return generate(rows,directory,out)


if __name__=='__main__':
    build(Path(sys.argv[1]))
