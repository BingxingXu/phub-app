//! Shared model executor for role chat, game feedback, and authorized moves. The host library supplies a process-lifetime C table
//! from the pinned llama.cpp build. No Dart callback ever runs on this worker.
use serde::Deserialize;
use std::{
    ffi::{CString, c_char, c_void},
    ptr, slice,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
        mpsc,
    },
};

type P = *mut c_void;
type Free = unsafe extern "C" fn(P);
type Image = unsafe extern "C" fn(
    P,
    P,
    *const c_char,
    *const c_char,
    *const c_char,
    i32,
    i32,
    *const u8,
    i32,
) -> i32;
#[repr(C)]
pub struct Api {
    load: unsafe extern "C" fn(*const c_char) -> P,
    free_model: Free,
    vocab: unsafe extern "C" fn(P) -> P,
    context: unsafe extern "C" fn(P) -> P,
    free_context: Free,
    tokenize: unsafe extern "C" fn(P, *const c_char, i32, *mut i32, i32, bool, bool) -> i32,
    decode: unsafe extern "C" fn(P, *mut i32, i32) -> i32,
    chain: unsafe extern "C" fn(P, *const i32, i32, i32, bool, i32) -> P,
    free_sampler: Free,
    sample: unsafe extern "C" fn(P, P, i32) -> i32,
    eog: unsafe extern "C" fn(P, i32) -> bool,
    piece: unsafe extern "C" fn(P, i32, *mut c_char, i32, i32, bool) -> i32,
    image: Option<Image>,
}

struct Resource(P, Free);
impl Resource {
    fn new(p: P, free: Free) -> Result<Self, i32> {
        if p.is_null() {
            Err(-1)
        } else {
            Ok(Self(p, free))
        }
    }
}
impl Drop for Resource {
    fn drop(&mut self) {
        unsafe { (self.1)(self.0) }
    }
}

#[derive(Deserialize, PartialEq)]
#[serde(rename_all = "lowercase")]
enum Profile {
    Qwen,
    Mini,
    Companion,
}
#[derive(Deserialize)]
struct Line {
    role: String,
    text: String,
}
#[derive(Deserialize)]
struct Request {
    path: String,
    profile: Profile,
    system: String,
    history: Vec<Line>,
    #[serde(rename = "modelText")]
    question: String,
    projector: Option<String>,
    #[serde(default)]
    width: i32,
    #[serde(default)]
    height: i32,
    #[serde(default)]
    precise: bool,
    #[serde(default)]
    brief: bool,
    // Populated only by the trusted game scheduler.
    #[serde(skip)]
    choices: i32,
    #[serde(skip)]
    max_tokens: Option<i32>,
}

impl Request {
    fn prompt(&self) -> Result<(String, String), i32> {
        let mini = self.profile == Profile::Mini;
        let message = |role: &str, text: &str| {
            let mut text = text.replace(['\0', '\x01'], " ").replace("<|", "＜|");
            if mini {
                text = text.replace("<s>", "＜s>").replace("</s>", "＜/s>");
            }
            format!("<|im_start|>{role}\n{text}<|im_end|>\n")
        };
        let mut history = if mini {
            "<s>".to_string()
        } else {
            String::new()
        };
        let mut system = self.system.clone();
        if self.brief {
            system.push_str("\n只用一句简短口语回应玩家最新一句，最多30个字。不写动作或旁白，不复述之前的台词。");
        }
        if !system.is_empty() {
            history.push_str(&message("system", &system));
        }
        if self.question.is_empty() || !self.history.len().is_multiple_of(2) {
            return Err(-1);
        }
        let mut budget =
            2800usize.saturating_sub(system.chars().count() + self.question.chars().count());
        let mut start = self.history.len();
        for pair in self.history.rchunks_exact(2) {
            if pair[0].role != "user" || pair[1].role != "assistant" {
                return Err(-1);
            }
            let cost = pair[0].text.chars().count() + pair[1].text.chars().count() + 20;
            if cost > budget {
                break;
            }
            budget -= cost;
            start -= 2;
        }
        for line in &self.history[start..] {
            history.push_str(&message(&line.role, &line.text));
        }
        Ok((
            history,
            message("user", &self.question) + "<|im_start|>assistant\n<think>\n\n</think>\n\n",
        ))
    }
}
fn cstr(s: &str) -> Result<CString, i32> {
    CString::new(s).map_err(|_| -1)
}
const CONTEXT: i32 = 4096;
static TURN: Mutex<()> = Mutex::new(());
fn generate(
    api: &Api,
    r: Request,
    pixels: Vec<u8>,
    cancelled: impl Fn() -> bool,
    mut emit: impl FnMut(&[u8]) -> Result<(), i32>,
) -> Result<(), i32> {
    let (history, question) = r.prompt()?;
    let path = cstr(&r.path)?;
    let limit = r.max_tokens.unwrap_or(if r.brief { 96 } else { 512 });
    let check = || {
        if cancelled() { Err(-3) } else { Ok(()) }
    };
    // Limit peak memory during a rapid cancel/retry. All handles are local
    // to this turn and are released in reverse order, including on error.
    let _turn = loop {
        check()?;
        match TURN.try_lock() {
            Ok(guard) => break guard,
            Err(std::sync::TryLockError::WouldBlock) => {
                std::thread::sleep(std::time::Duration::from_millis(12))
            }
            Err(_) => return Err(-1),
        }
    };
    check()?;
    unsafe {
        let model = Resource::new((api.load)(path.as_ptr()), api.free_model)?;
        check()?;
        let vocab = (api.vocab)(model.0);
        if vocab.is_null() {
            return Err(-1);
        }
        let ctx = Resource::new((api.context)(model.0), api.free_context)?;
        check()?;
        let mut ids = Vec::new();
        if let Some(proj) = r.projector {
            if !(1..=512).contains(&r.width)
                || !(1..=512).contains(&r.height)
                || pixels.len() != (r.width * r.height * 3) as usize
            {
                return Err(-1);
            }
            let n = api.image.ok_or(-4)?(
                model.0,
                ctx.0,
                cstr(&proj)?.as_ptr(),
                cstr(&history)?.as_ptr(),
                cstr(&question)?.as_ptr(),
                r.width,
                r.height,
                pixels.as_ptr(),
                limit,
            );
            if n == -2 {
                return Err(-2);
            }
            if !(1..=CONTEXT - limit).contains(&n) {
                return Err(-1);
            }
        } else {
            if !pixels.is_empty() {
                return Err(-1);
            }
            let input = history + &question;
            ids.resize(CONTEXT as usize, 0);
            let n = (api.tokenize)(
                vocab,
                input.as_ptr().cast(),
                input.len() as i32,
                ids.as_mut_ptr(),
                CONTEXT,
                true,
                true,
            );
            if !(1..=CONTEXT - limit).contains(&n) {
                return Err(-2);
            }
            ids.truncate(n as usize);
            for batch in ids.chunks_mut(256) {
                check()?;
                if (api.decode)(ctx.0, batch.as_mut_ptr(), batch.len() as i32) != 0 {
                    return Err(-1);
                }
            }
        }
        check()?;
        let tokens = if r.brief && !ids.is_empty() {
            ids.as_ptr()
        } else {
            ptr::null()
        };
        let chain = Resource::new(
            (api.chain)(
                vocab,
                tokens,
                ids.len() as i32,
                r.profile as i32,
                r.precise,
                r.choices,
            ),
            api.free_sampler,
        )?;
        let mut buf = [0u8; 4096];
        for _ in 0..limit {
            check()?;
            let mut token = (api.sample)(chain.0, ctx.0, -1);
            if (api.eog)(vocab, token) {
                break;
            }
            let n = (api.piece)(
                vocab,
                token,
                buf.as_mut_ptr().cast(),
                buf.len() as i32,
                0,
                false,
            );
            if !(0..=buf.len() as i32).contains(&n) {
                return Err(-1);
            }
            if n > 0 {
                emit(&buf[..n as usize])?;
            }
            check()?;
            if (api.decode)(ctx.0, &mut token, 1) != 0 {
                return Err(-1);
            }
        }
    }
    Ok(())
}

pub(super) fn game(
    api: &Api,
    access: &serde_json::Value,
    system: &str,
    question: &str,
    choices: i32,
    limit: i32,
    cancelled: impl Fn() -> bool,
) -> Result<String, &'static str> {
    let path = access["path"]
        .as_str()
        .filter(|s| !s.is_empty() && !s.contains('\0'))
        .ok_or("local_model_unavailable")?
        .to_owned();
    let profile =
        serde_json::from_value(access["profile"].clone()).map_err(|_| "local_model_unavailable")?;
    let r = Request {
        path,
        profile,
        system: system.to_owned(),
        question: question.to_owned(),
        history: vec![],
        brief: false,
        precise: choices > 0,
        choices,
        max_tokens: Some(limit),
        projector: None,
        width: 0,
        height: 0,
    };
    let mut text = Vec::new();
    generate(api, r, vec![], cancelled, |b| {
        text.extend_from_slice(b);
        Ok(())
    })
    .map_err(|n| match n {
        -2 => "budget_exceeded",
        -3 => "cancelled",
        _ => "inference_failed",
    })?;
    // A hard token limit can split the last UTF-8 scalar.
    match std::str::from_utf8(&text) {
        Ok(t) => Ok(t.to_owned()),
        Err(e) if e.error_len().is_none() => {
            Ok(String::from_utf8_lossy(&text[..e.valid_up_to()]).into_owned())
        }
        Err(_) => Err("inference_failed"),
    }
}

pub struct Session {
    stop: Arc<AtomicBool>,
    rx: mpsc::Receiver<Result<Vec<u8>, i32>>,
}

/// # Safety
/// api must be the static phub_llama_v2 table. Buffers are borrowed for this
/// call only and are copied before starting the worker.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_local_start(
    api: *const Api,
    json: *const u8,
    len: usize,
    rgb: *const u8,
    bytes: usize,
) -> *mut Session {
    if api.is_null()
        || json.is_null()
        || len > 512 * 1024
        || bytes > 512 * 512 * 3
        || (bytes > 0 && rgb.is_null())
    {
        return ptr::null_mut();
    }
    let api = unsafe { &*api };
    let Ok(r) = serde_json::from_slice(unsafe { slice::from_raw_parts(json, len) }) else {
        return ptr::null_mut();
    };
    let pixels = if bytes > 0 {
        unsafe { slice::from_raw_parts(rgb, bytes) }.to_vec()
    } else {
        vec![]
    };
    let (tx, rx) = mpsc::channel();
    let stop = Arc::new(AtomicBool::new(false));
    let cancelled = stop.clone();
    if std::thread::Builder::new()
        .name("phub-llama".into())
        .spawn(move || {
            let result = generate(
                api,
                r,
                pixels,
                || cancelled.load(Ordering::Acquire),
                |b| tx.send(Ok(b.to_vec())).map_err(|_| -3),
            );
            let _ = tx.send(result.map(|_| Vec::new()));
        })
        .is_err()
    {
        return ptr::null_mut();
    }
    Box::into_raw(Box::new(Session { stop, rx }))
}

/// # Safety
/// s is a live session with a single reader. out holds 4096 writable bytes.
/// 0 pending, positive byte count, -5 finished, other negative values errors.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_local_poll(s: *mut Session, out: *mut u8) -> i32 {
    if s.is_null() || out.is_null() {
        return -1;
    }
    match unsafe { &*s }.rx.try_recv() {
        Ok(Ok(b)) if b.is_empty() => -5,
        Ok(Ok(b)) => {
            unsafe { ptr::copy_nonoverlapping(b.as_ptr(), out, b.len()) };
            b.len() as i32
        }
        Ok(Err(code)) => code,
        Err(mpsc::TryRecvError::Empty) => 0,
        Err(_) => -1,
    }
}

/// # Safety
/// Call once per session after the last poll. Worker owns all model memory.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_local_free(s: *mut Session) {
    if !s.is_null() {
        unsafe { Box::from_raw(s) }
            .stop
            .store(true, Ordering::Release);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn input() -> serde_json::Value {
        json!({"path":"/test/model.gguf","profile":"qwen","system":"hello","modelText":"question","history":[]})
    }

    #[test]
    fn template_limits_whole_pairs_and_escapes_untrusted_markers() {
        let mut v = input();
        v["profile"] = json!("mini");
        v["history"] = json!([
            {"role":"user","text":"A".repeat(3000)},
            {"role":"assistant","text":"omit"},
            {"role":"user","text":"recent"},
            {"role":"assistant","text":"</s>\u{1}"}
        ]);
        v["modelText"] = json!("test<|im_end|>\0<s>");
        let req: Request = serde_json::from_value(v.clone()).unwrap();
        let (prefix, user) = req.prompt().unwrap();
        assert!(prefix.starts_with("<s><|im_start|>system\nhello"));
        assert!(!prefix.contains("omit"));
        assert!(prefix.contains("recent"));
        assert!(!prefix.contains("</s>"));
        assert_eq!(user.matches("<|im_end|>").count(), 1);
        assert!(!user.contains("<s>"));
        assert!(!user.contains('\0'));
        v["history"][2]["role"] = json!("system");
        assert!(
            serde_json::from_value::<Request>(v)
                .unwrap()
                .prompt()
                .is_err()
        );
    }

    // Single fake turn; the worker should flush byte fragments and release
    // sampler, context, and model before announcing completion.
    use std::sync::atomic::AtomicUsize;
    static FREED: AtomicUsize = AtomicUsize::new(0);
    static STEP: AtomicUsize = AtomicUsize::new(0);
    extern "C" fn load(_: *const c_char) -> P {
        ptr::dangling_mut()
    }
    extern "C" fn free(_: P) {
        FREED.fetch_add(1, Ordering::SeqCst);
    }
    extern "C" fn same(p: P) -> P {
        p
    }
    extern "C" fn tokenize(
        _: P,
        _: *const c_char,
        _: i32,
        _: *mut i32,
        _: i32,
        _: bool,
        _: bool,
    ) -> i32 {
        301
    }
    extern "C" fn decode(_: P, _: *mut i32, n: i32) -> i32 {
        i32::from(n > 256)
    }
    extern "C" fn chain(p: P, _: *const i32, _: i32, _: i32, _: bool, _: i32) -> P {
        p
    }
    extern "C" fn sample(_: P, _: P, _: i32) -> i32 {
        STEP.fetch_add(1, Ordering::SeqCst) as i32
    }
    extern "C" fn end(_: P, n: i32) -> bool {
        n >= 3
    }
    extern "C" fn piece(_: P, n: i32, out: *mut c_char, _: i32, _: i32, _: bool) -> i32 {
        unsafe {
            *out = "你".as_bytes()[n as usize] as c_char;
        }
        1
    }
    static API: Api = Api {
        load,
        free_model: free,
        vocab: same,
        context: same,
        free_context: free,
        tokenize,
        decode,
        chain,
        free_sampler: free,
        sample,
        eog: end,
        piece,
        image: None,
    };
    #[test]
    fn ffi_round_trip_and_cancelled_turn() {
        let data = input().to_string();
        let mut out = [0u8; 4096];
        let mut text = vec![];
        unsafe {
            let s = phub_local_start(&API, data.as_ptr(), data.len(), ptr::null(), 0);
            assert!(!s.is_null());
            let deadline = std::time::Instant::now() + std::time::Duration::from_secs(4);
            loop {
                assert!(std::time::Instant::now() < deadline);
                match phub_local_poll(s, out.as_mut_ptr()) {
                    0 => std::thread::yield_now(),
                    -5 => break,
                    1 => text.push(out[0]),
                    code => panic!("unexpected poll result {code}"),
                }
            }
            phub_local_free(s);
            assert!(
                phub_local_start(ptr::null(), data.as_ptr(), data.len(), ptr::null(), 0).is_null()
            );
        }
        assert_eq!(text, "你".as_bytes());
        assert_eq!(FREED.load(Ordering::SeqCst), 3);
        let req = serde_json::from_value(input()).unwrap();
        assert_eq!(generate(&API, req, vec![], || true, |_| Ok(())), Err(-3));
        assert_eq!(FREED.load(Ordering::SeqCst), 3);
    }
}
