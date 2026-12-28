"""Generate two unrelated, local-only counter packages without a parent checkout."""
import hashlib
import json
import sys
from pathlib import Path

root = Path(sys.argv[1])
rows = []
for slug, key, low, high, step, read, write in [
        ("points", "score", 0, 999, 1, "getState", "setScore"),
        ("laps", "rounds", 3, 8, 2, "inspect", "change")]:
    folder = root/"services"/slug
    folder.mkdir(parents=True)
    source = f"""function createService() {{
  let state = {{ {key}: {low}, ready: true, revision: 0 }};
  return {{ methods: {{
    {read}() {{ return {{...state}}; }},
    {write}(args) {{
      if (!state.ready || args.expectedRevision !== state.revision) throw Error("stale");
      state.{key} = args.{key};
      // Deliberately bad receipts for type/range tests on the second service.
      if ("{slug}" === "laps" && state.revision === 0) {{
        if (args.{key} === 6) state.{key} = 6.5;
        if (args.{key} === 7) state.{key} = "7";
        if (args.{key} === 8) state.ready = 1;
      }}
      state.revision++;
      return {{...state}};
    }},
    stop() {{ state.ready = false; state.revision++; }}
  }} }};
}}
export {{ createService }};
""".encode()
    shape = dict(type="integer", minimum=low, maximum=high)
    revision = dict(type="integer", minimum=0)

    def schema(fields):
        return dict(type="object", properties=fields, required=list(fields), additionalProperties=False)

    output = schema({key:shape, "ready":dict(type="boolean"), "revision":revision})
    api = json.dumps(dict(methods={
        read:dict(access="read", input=schema({}), output=output),
        write:dict(access="control", input=schema({key:shape,"expectedRevision":revision}), output=output),
        "stop":dict(access="stop", input=schema({}), output=schema({})),
    })).encode()
    (folder/"service.js").write_bytes(source)
    (folder/"api.json").write_bytes(api)
    rows.append(dict(id=f"aaaaaaaa-bbbb-cccc-dddd-{len(rows)+1:012d}", slug=slug, title=slug.title(),
                     version="1.0.0", apiVersion=1, profile="counter", command="/Lap-count_2" if slug == "laps" else "/"+slug,
                     reply=slug+" {0}", valueKey=key, minimum=low, maximum=high, step=step,
                     readMethod=read, writeMethod=write, bundle=hashlib.sha256(source).hexdigest(),
                     apiSha256=hashlib.sha256(api).hexdigest()))
(root/"services.json").write_text(json.dumps(rows))
