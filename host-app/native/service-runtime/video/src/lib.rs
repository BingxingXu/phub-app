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
    valid(
        meta["apiVersion"] == 1
            && field(meta["id"].as_str()?, 64)
            && field(version, 24)
            && (1..=32).contains(&name.encode_utf16().count())
            && !name.chars().any(char::is_control)
            && (1000..=600000).contains(&interval),
    )?;
    let (mut frames, mut audio) = (false, false);
    for permission in meta["permissions"].as_array()? {
        match permission.as_str()? {
            "video.frames.read" if !frames => frames = true,
            "video.audio.read" if !audio => audio = true,
            _ => return None,
        }
    }
    let hook = meta["hook"].as_str()?;
    valid(match hook {
        "frames.analyze" => frames,
        "audio.ready" => audio && !frames,
        _ => false,
    })?;
    let grant = match (frames, audio) {
        (true, true) => "缩略图、声音曲线",
        (true, false) => "缩略图",
        _ => "声音曲线",
    };
    let id = Sha256::digest(source)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect::<String>();
    Some(
        json!({"id":id,"name":name,"version":version,"intervalMs":interval,"hook":hook,
        "grant":grant,"frames":frames,"audio":audio,"bundled":false}),
    )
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
