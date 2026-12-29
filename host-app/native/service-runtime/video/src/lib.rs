//! Isolated video and MiniService workers. The only executable module is the bundled interpreter.
//! Imported files are data, never Wasm modules or host bytecode.
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    ffi::{CStr, c_char},
    ptr, slice,
    sync::OnceLock,
};
use wasmi::{Config, Engine, Error, ExternType, Linker, Memory, Module, Store, TypedFunc, Val};

fn valid(test: bool) -> Option<()> {
    test.then_some(())
}
fn field(text: &str, limit: usize) -> bool {
    (1..=limit).contains(&text.len())
        && text
            .bytes()
            .all(|x| x.is_ascii_alphanumeric() || b"_.-".contains(&x))
}

fn describe(source: &[u8]) -> Option<Value> {
    valid((1..=262144).contains(&source.len()))?;
    let header = std::str::from_utf8(source)
        .ok()?
        .lines()
        .next()?
        .strip_prefix("// ")?;
    let meta: Value = serde_json::from_str(header).ok()?;
    let name = meta["name"].as_str()?;
    let version = meta["version"].as_str()?;
    let interval = meta["intervalMs"].as_u64()?;
    let api = meta["apiVersion"].as_u64()?;
    let producer = meta["id"].as_str()?;
    valid(
        matches!(api, 1 | 2)
            && field(producer, 64)
            && !producer.starts_with("builtin.")
            && !(producer.len() == 64
                && producer
                    .bytes()
                    .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c)))
            && field(version, 24)
            && (1..=32).contains(&name.encode_utf16().count())
            && !name.chars().any(char::is_control)
            && (1000..=600000).contains(&interval),
    )?;
    let (mut frames, mut audio, mut tracks) = (false, false, false);
    for permission in meta["permissions"].as_array()? {
        match permission.as_str()? {
            "video.frames.read" if !frames => frames = true,
            "video.audio.read" if !audio => audio = true,
            "video.tracks.read" if api == 2 && !tracks => tracks = true,
            _ => return None,
        }
    }
    let hook = meta["hook"].as_str()?;
    valid(match hook {
        "frames.analyze" => frames,
        "audio.ready" => audio && !frames,
        "tracks.analyze" => tracks && !frames && !audio,
        _ => false,
    })?;
    let mut inputs = Vec::new();
    if api == 2 && meta.get("inputs").is_some() {
        for input in meta["inputs"].as_array()? {
            let key = input.as_str()?;
            valid(
                matches!(key, "dialogue" | "scene.description" | "scene.summary")
                    && !inputs.contains(&key),
            )?;
            inputs.push(key);
        }
    }
    valid(tracks != inputs.is_empty())?;
    let output = if api == 2 {
        let spec = &meta["output"];
        let title = spec["name"].as_str()?;
        valid(
            field(spec["id"].as_str()?, 64)
                && matches!(
                    spec["kind"].as_str()?,
                    "curve" | "event" | "summary" | "segment"
                )
                && (1..=32).contains(&title.encode_utf16().count())
                && !title.chars().any(char::is_control),
        )?;
        json!({"id":spec["id"],"kind":spec["kind"],"name":title})
    } else {
        json!({"id":if producer=="example.brightness" {"brightness"} else {producer},"kind":"curve","name":name})
    };
    let mut permissions = Vec::new();
    if frames {
        permissions.push("缩略图");
    }
    if audio {
        permissions.push("声音曲线");
    }
    permissions.extend_from_slice(&inputs);
    let grant = permissions.join("、");
    let id = Sha256::digest(source)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect::<String>();
    Some(
        json!({"id":id,"digest":id,"producer":producer,"apiVersion":api,"inputs":inputs,"output":output,"name":name,"version":version,"intervalMs":interval,"hook":hook,
        "grant":grant,"frames":frames,"audio":audio,"bundled":false}),
    )
}

// Reconstruct every field instead of forwarding a native row, even for a trusted producer.
fn window(manifest: &Value, row: &Value, args: &mut Value, ms: u64, duration: u64) -> Option<()> {
    let end = row["endMs"].as_u64()?;
    valid(ms < end && end <= duration && end - ms <= manifest["intervalMs"].as_u64()?)?;
    args["endMs"] = json!(end);
    let inputs = manifest["inputs"].as_array()?;
    if inputs.is_empty() {
        return Some(());
    }
    let rows = row["tracks"].as_array()?;
    valid(rows.len() <= 16)?;
    let mut safe = Vec::new();
    for entry in rows {
        let track = entry["track"].as_str()?;
        let start = entry["startMs"].as_u64()?;
        let finish = entry["endMs"].as_u64()?;
        let at = entry["availableAtMs"].as_u64()?;
        let text = entry["text"].as_str()?;
        let kind = if track == "scene.summary" {
            "summary"
        } else {
            "segment"
        };
        valid(
            inputs.contains(&entry["track"])
                && entry["source"]["extension"] == "builtin.preparation"
                && entry["kind"] == kind
                && start <= finish
                && finish <= duration
                && start <= at
                && (ms..=end).contains(&at)
                && (track == "scene.description" || finish <= at)
                && text.chars().count() <= 320,
        )?;
        safe.push(json!({"track":track,"startMs":start,"endMs":finish.min(end),"availableAtMs":at,
            "kind":kind,"text":text,"source":{"extension":"builtin.preparation","version":"1","digest":"builtin.preparation"}}));
    }
    args["tracks"] = Value::Array(safe);
    Some(())
}

fn guest() -> Option<&'static (Engine, Module)> {
    static GUEST: OnceLock<Option<(Engine, Module)>> = OnceLock::new();
    GUEST
        .get_or_init(|| {
            let mut config = Config::default();
            config.consume_fuel(true);
            let engine = Engine::new(&config);
            let module = Module::new(&engine, include_bytes!("../guest.wasm").as_slice()).ok()?;
            Some((engine, module))
        })
        .as_ref()
}

pub struct Worker {
    store: Store<()>,
    memory: Memory,
    buffer: usize,
    sample: TypedFunc<i32, i32>,
    manifest: Value,
    remaining: u32,
    failed: bool,
}
impl Worker {
    fn new(source: &[u8], expected: &str) -> Option<Self> {
        let manifest = describe(source)?;
        valid(manifest["id"] == expected)?;
        Self::load(source, manifest)
    }

    fn service(source: &[u8], expected: &str) -> Option<Self> {
        valid((1..=2097152).contains(&source.len()))?;
        std::str::from_utf8(source).ok()?;
        let hash = Sha256::digest(source)
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect::<String>();
        valid(expected == hash)?;
        Self::load(source, Value::Null)
    }

    fn load(source: &[u8], manifest: Value) -> Option<Self> {
        let general = manifest.is_null();
        let (engine, module) = guest()?;
        let mut store = Store::new(engine, ());
        store
            .set_fuel(if general { 450_000_000 } else { 150_000_000 })
            .ok()?;
        let mut linker = Linker::<()>::new(engine);
        // No WASI environment, FDs, clock, random source, network or host callbacks.
        // libc stubs are deterministic and receive no handles to host resources.
        for import in module.imports() {
            let ExternType::Func(ty) = import.ty() else {
                return None;
            };
            let kind = match (import.module(), import.name()) {
                (
                    "wasi_snapshot_preview1",
                    "clock_time_get" | "random_get" | "environ_sizes_get" | "environ_get"
                    | "fd_close" | "fd_seek" | "fd_write" | "fd_read" | "fd_fdstat_get",
                ) => 1,
                ("env", "emscripten_date_now" | "emscripten_get_now") => 2,
                ("env", "emscripten_notify_memory_growth") => 3,
                ("env", "abort" | "abort_js" | "_abort_js")
                | ("wasi_snapshot_preview1", "proc_exit") => 4,
                _ => return None,
            };
            linker
                .func_new(
                    import.module(),
                    import.name(),
                    ty.clone(),
                    move |_, _, out| {
                        match (kind, out) {
                            (1, [v]) => *v = Val::I32(76),
                            (2, [v]) => *v = Val::from(0.0f64),
                            (3, []) => {}
                            _ => return Err(Error::new("guest stopped")),
                        }
                        Ok(())
                    },
                )
                .ok()?;
        }
        let instance = linker.instantiate_and_start(&mut store, module).ok()?;
        let memory = instance.get_memory(&store, "memory")?;
        if instance.get_func(&store, "_initialize").is_some() {
            instance
                .get_typed_func::<(), ()>(&store, "_initialize")
                .ok()?
                .call(&mut store, ())
                .ok()?;
        }
        let buffer = instance
            .get_typed_func::<(), i32>(&store, "hook_buffer")
            .ok()?
            .call(&mut store, ())
            .ok()? as usize;
        memory.write(&mut store, buffer, source).ok()?;
        let load = instance
            .get_typed_func::<i32, i32>(&store, if general { "service_load" } else { "hook_load" })
            .ok()?;
        valid(load.call(&mut store, source.len() as i32).ok()? == 1)?;
        let sample = instance
            .get_typed_func::<i32, i32>(
                &store,
                if general {
                    "service_step"
                } else {
                    "hook_sample"
                },
            )
            .ok()?;
        Some(Self {
            store,
            memory,
            buffer,
            sample,
            manifest,
            remaining: 10000,
            failed: false,
        })
    }
    fn exchange(&mut self, data: &[u8]) -> Option<Vec<u8>> {
        self.store.set_fuel(100_000_000).ok()?;
        self.memory.write(&mut self.store, self.buffer, data).ok()?;
        let n = self.sample.call(&mut self.store, data.len() as i32).ok()?;
        valid((1..=65536).contains(&n))?;
        let mut reply = vec![0; n as usize];
        self.memory
            .read(&self.store, self.buffer, &mut reply)
            .ok()?;
        Some(reply)
    }
    fn run(&mut self, input: &[u8]) -> Option<Vec<u8>> {
        valid(!self.failed && input.len() <= 65536 && self.remaining > 0)?;
        if self.manifest.is_null() {
            self.failed = true;
            let row: Value = serde_json::from_slice(input).ok()?;
            valid(matches!(
                row["op"].as_str()?,
                "start" | "invoke" | "poll" | "close"
            ))?;
            let reply = self.exchange(input)?;
            self.remaining -= 1;
            self.failed = false;
            return Some(reply);
        }
        self.failed = true;
        let row: Value = serde_json::from_slice(input).ok()?;
        let ms = row["positionMs"].as_u64()?;
        let duration = row["durationMs"].as_u64()?;
        valid(ms < duration && duration <= 86400000)?;
        let mut args = json!({"positionMs":ms,"durationMs":duration,"hook":self.manifest["hook"]});
        if self.manifest["apiVersion"] == 2 {
            window(&self.manifest, &row, &mut args, ms, duration)?;
        }
        if self.manifest["frames"] == true {
            let frame = &row["frame"];
            let w = frame["width"].as_u64()?;
            let h = frame["height"].as_u64()?;
            let rgb = frame["rgb"].as_str()?;
            valid(
                (1..=96).contains(&w)
                    && (1..=96).contains(&h)
                    && rgb.len() == (6 * w * h) as usize
                    && rgb.bytes().all(|b| b.is_ascii_hexdigit()),
            )?;
            args["frame"] = json!({"width":w,"height":h,"rgb":rgb});
        }
        if self.manifest["audio"] == true {
            let mut audio = json!({});
            let scores = row["audio"].as_object()?;
            for name in ["activity", "voice", "whisper"] {
                if scores.is_empty() {
                    break;
                }
                let value = row["audio"][name].as_f64()?;
                valid((0.0..=1.0).contains(&value))?;
                audio[name] = json!(value);
            }
            args["audio"] = audio;
        }
        let data = serde_json::to_vec(&args).ok()?;
        valid(data.len() <= 65536)?;
        let reply = self.exchange(&data)?;
        let obj: Value = serde_json::from_slice(&reply).ok()?;
        if self.manifest["output"]["kind"] != "curve" {
            let annotation = obj.as_object()?;
            let text = match annotation.get("text") {
                Some(value) => value.as_str()?.trim(),
                None if annotation.is_empty() => "",
                _ => return None,
            };
            valid(text.encode_utf16().count() <= 320 && !text.chars().any(char::is_control))?;
            self.remaining -= 1;
            self.failed = false;
            return serde_json::to_vec(&json!({"text":text})).ok();
        }
        let value = obj["value"].as_f64()?;
        valid((0.0..=1.0).contains(&value))?;
        let label: String = obj["label"]
            .as_str()
            .unwrap_or("")
            .chars()
            .filter(|c| !c.is_control())
            .scan(0, |n, c| {
                *n += c.len_utf16();
                (*n <= 80).then_some(c)
            })
            .collect();
        self.remaining -= 1;
        self.failed = false;
        serde_json::to_vec(&json!({"value":value,"label":label})).ok()
    }
}
// SAFETY for the C ABI below: callers pass live disjoint buffers of the declared
// lengths; the handle is exclusively owned until closed once by its worker.
unsafe fn send(data: Option<Vec<u8>>, out: *mut u8, capacity: usize) -> usize {
    let Some(data) = data else { return 0 };
    if out.is_null() || data.len() > capacity {
        return 0;
    }
    unsafe { ptr::copy_nonoverlapping(data.as_ptr(), out, data.len()) };
    data.len()
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_hook_describe(
    code: *const u8,
    size: usize,
    out: *mut u8,
    capacity: usize,
) -> usize {
    if code.is_null() || size > 262144 {
        return 0;
    }
    let result = std::panic::catch_unwind(|| {
        let info = describe(unsafe { slice::from_raw_parts(code, size) })?;
        serde_json::to_vec(&info).ok()
    })
    .ok()
    .flatten();
    unsafe { send(result, out, capacity) }
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_service_open(
    code: *const u8,
    size: usize,
    digest: *const c_char,
) -> *mut Worker {
    if code.is_null() || size > 2097152 || digest.is_null() {
        return ptr::null_mut();
    }
    std::panic::catch_unwind(|| {
        let id = unsafe { CStr::from_ptr(digest) }.to_str().ok()?;
        let worker = Worker::service(unsafe { slice::from_raw_parts(code, size) }, id)?;
        Some(Box::into_raw(Box::new(worker)))
    })
    .ok()
    .flatten()
    .unwrap_or(ptr::null_mut())
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_hook_open(
    code: *const u8,
    size: usize,
    digest: *const c_char,
) -> *mut Worker {
    if code.is_null() || size > 262144 || digest.is_null() {
        return ptr::null_mut();
    }
    std::panic::catch_unwind(|| {
        let id = unsafe { CStr::from_ptr(digest) }.to_str().ok()?;
        let worker = Worker::new(unsafe { slice::from_raw_parts(code, size) }, id)?;
        Some(Box::into_raw(Box::new(worker)))
    })
    .ok()
    .flatten()
    .unwrap_or(ptr::null_mut())
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_hook_analyze(
    handle: *mut Worker,
    input: *const u8,
    size: usize,
    out: *mut u8,
    capacity: usize,
) -> usize {
    if handle.is_null() || input.is_null() || size > 65536 {
        return 0;
    }
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        unsafe { &mut *handle }.run(unsafe { slice::from_raw_parts(input, size) })
    }))
    .ok()
    .flatten();
    unsafe { send(result, out, capacity) }
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_hook_close(handle: *mut Worker) {
    if !handle.is_null() {
        drop(unsafe { Box::from_raw(handle) });
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_service_step(
    handle: *mut Worker,
    input: *const u8,
    size: usize,
    out: *mut u8,
    capacity: usize,
) -> usize {
    unsafe { phub_hook_analyze(handle, input, size, out, capacity) }
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_service_close(handle: *mut Worker) {
    unsafe { phub_hook_close(handle) }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn service_lifecycle() {
        let code =
            include_bytes!("../../../../../shared/fixtures/android/example-service/service.js");
        let mut worker = Worker::service(
            code,
            "f325a573231e8f8401ba2738f83ff7e0c12d1168f70a403d83508dcdd97fed5a",
        )
        .unwrap();
        let mut call = |op: &str, name: &str| -> Value {
            let data =
                serde_json::to_vec(&json!({"op":op,"method":name,"params":{},"now":1})).unwrap();
            serde_json::from_slice(&worker.run(&data).unwrap()).unwrap()
        };
        assert_eq!(call("start", "")["events"][0]["data"]["ready"], true);
        assert_eq!(call("invoke", "getState")["result"]["ready"], true);
        assert_eq!(call("invoke", "stop")["events"][0]["data"]["ready"], false);
        assert_eq!(call("invoke", "getState")["result"]["ready"], false);
        assert_eq!(call("close", "")["pending"], false);
    }
    const EXAMPLE: &[u8] =
        include_bytes!("../../../../flutter/android/app/src/main/assets/video-hooks/brightness.js");
    fn open(source: &[u8]) -> Worker {
        let id = describe(source).unwrap();
        Worker::new(source, id["id"].as_str().unwrap()).unwrap()
    }
    #[test]
    fn track_capabilities_and_annotation_are_bounded() {
        let source = r#"// {"apiVersion":2,"id":"demo.subtitle","name":"Demo","version":"2","intervalMs":2000,"hook":"tracks.analyze","permissions":["video.tracks.read"],"inputs":["dialogue"],"output":{"id":"quote","name":"Quote","kind":"event"}}
export function createService() {return {methods:{analyze(p) {
    if(p.frame || p.audio || p.secret || p.tracks[0].source.path || p.tracks[0].cookie) throw Error();
    return {text:p.tracks[0].text, extra:1};
}}}}"#;
        let row = json!({"durationMs":3000,"positionMs":0,"endMs":2000,"secret":1,"audio":{},"frame":{},
            "tracks":[{"source":{"extension":"builtin.preparation","path":"hidden"},"cookie":true,
            "kind":"segment","track":"dialogue","startMs":0,"endMs":1900,"availableAtMs":1900,"text":"Hello"}]});
        let code = source.as_bytes();
        assert_eq!(describe(code).unwrap()["producer"], "demo.subtitle");
        let reply = open(code).run(&serde_json::to_vec(&row).unwrap()).unwrap();
        assert_eq!(
            serde_json::from_slice::<Value>(&reply).unwrap(),
            json!({"text":"Hello"})
        );
        for (key, invalid) in [
            ("availableAtMs", json!(2200)),
            ("track", json!("scene.summary")),
            ("endMs", json!(2100)),
            ("source", json!({"extension":"other"})),
            ("text", json!("x".repeat(321))),
        ] {
            let mut bad = row.clone();
            bad["tracks"][0][key] = invalid;
            assert!(open(code).run(&serde_json::to_vec(&bad).unwrap()).is_none());
        }
        for bad in [
            source.replace("demo.subtitle", "builtin.audio"),
            source.replace("video.tracks.read", "video.audio.read"),
            source.replace("dialogue", "unknown"),
        ] {
            assert!(describe(bad.as_bytes()).is_none());
        }
    }
    #[test]
    fn imported_producer_cannot_alias_an_installed_script_digest() {
        let code = std::str::from_utf8(EXAMPLE).unwrap();
        let example = describe(EXAMPLE).unwrap();
        let digest = example["digest"].as_str().unwrap();
        assert!(describe(code.replace("example.brightness", digest).as_bytes()).is_none());
        assert!(
            describe(
                code.replace("example.brightness", &"z".repeat(64))
                    .as_bytes()
            )
            .is_some()
        );
    }
    #[test]
    fn android_brightness_and_invalid_manifests() {
        let meta = describe(EXAMPLE).unwrap();
        assert!(Worker::new(EXAMPLE, "wrong").is_none());
        assert_eq!(meta["intervalMs"], 10000);
        let mut worker = open(EXAMPLE);
        let out=worker.run(br#"{"durationMs":1000,"positionMs":0,"frame":{"width":1,"height":1,"rgb":"000000"}}"#).unwrap();
        let result: Value = serde_json::from_slice(&out).unwrap();
        assert_eq!(result["value"], 0.0);
        assert_eq!(result["label"], "暗场");
        let code = std::str::from_utf8(EXAMPLE).unwrap();
        for bad in [
            code.replace("10000", "999"),
            code.replace("video.frames.read", "ble.write"),
            code.replace("frames.analyze", "audio.ready"),
        ] {
            assert!(describe(bad.as_bytes()).is_none());
        }
    }
    #[test]
    fn voice_example_consumes_only_host_scores() {
        let code = include_bytes!(
            "../../../../flutter/android/app/src/main/assets/video-hooks/voice-level.js"
        );
        let meta = describe(code).unwrap();
        assert_eq!(meta["producer"], "demo.voice-level");
        assert_eq!(meta["audio"], true);
        assert_eq!(meta["frames"], false);
        let mut worker = open(code);
        for (i, (scores, value, label)) in [
            (json!({}), 0.0, "无采样"),
            (json!({"voice":0.25,"activity":0.9,"whisper":0}), 0.25, ""),
            (
                json!({"voice":0.5,"activity":0.8,"whisper":0}),
                0.5,
                "有人声",
            ),
        ]
        .into_iter()
        .enumerate()
        {
            let input =
                json!({"durationMs":18000,"positionMs":i*6000,"endMs":(i+1)*6000,"audio":scores});
            let out = worker.run(&serde_json::to_vec(&input).unwrap()).unwrap();
            assert_eq!(
                serde_json::from_slice::<Value>(&out).unwrap(),
                json!({"value":value,"label":label})
            );
        }
        let bad = br#"{"durationMs":6000,"positionMs":0,"endMs":6000,"audio":{"voice":0.6}}"#;
        assert!(worker.run(bad).is_none());
    }

    #[test]
    fn restrict_input_and_bound_execution() {
        let source = r#"// {"apiVersion":1,"id":"demo","version":"1","name":"voice","intervalMs":1000,"hook":"audio.ready","permissions":["video.audio.read"]}
export function createService(ctx) {
  return {methods:{analyze(p){
    if (p.frame || p.secret || p.audio.other || ctx.ble || globalThis.fetch) throw Error();
    return {value:p.audio.voice};
  }}};
}"#;
        let input=br#"{"durationMs":5,"positionMs":1,"frame":{},"secret":1,"audio":{"voice":0.5,"activity":0,"whisper":0,"other":42}}"#;
        let out = open(source.as_bytes()).run(input).unwrap();
        assert_eq!(serde_json::from_slice::<Value>(&out).unwrap()["value"], 0.5);
        for bad in ["for (;;) {}", "return {value:2};", "return {value:true};"] {
            let code = source.replace("return {value:p.audio.voice};", bad);
            assert!(open(code.as_bytes()).run(input).is_none());
        }
    }
}

#[cfg(feature = "service-demo")]
mod demo;
