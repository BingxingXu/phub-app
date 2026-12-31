//! Per-launch Rig v3 service. Script input enters request() only. A separate
//! trusted channel carries cancellable transport jobs with one-use IDs.
mod media;
mod runner;
mod store;
use base64::{Engine, engine::general_purpose::STANDARD as B64};
use serde_json::{Value, json};
use std::{
    collections::{HashMap, VecDeque},
    ffi::{CString, c_char},
    sync::{Arc, LazyLock, Mutex, mpsc},
    time::{Duration, Instant},
};
use store::{Store, Transfers};
type Result<T> = std::result::Result<T, &'static str>;
fn name(v: &Value) -> Result<&str> {
    v.as_str()
        .filter(|s| crate::skill::identifier(s))
        .ok_or("invalid_name")
}
fn text(v: &Value, max: usize) -> Result<&str> {
    v.as_str()
        .filter(|s| !s.trim().is_empty() && s.len() <= max && !s.contains('\0'))
        .ok_or("invalid_text")
}
pub(crate) fn token() -> Result<String> {
    let mut b = [0; 16];
    getrandom::fill(&mut b).map_err(|_| "random")?;
    Ok(format!("{:032x}", u128::from_be_bytes(b)))
}
fn failure(code: &str) -> Value {
    json!({"ok":false,"error":code})
}
type History = VecDeque<[String; 2]>;
type Histories = Arc<Mutex<VecDeque<(String, History)>>>;
type Jobs = Arc<Mutex<VecDeque<Value>>>;
type Replies = mpsc::Receiver<Value>;
struct Waiter {
    id: String,
    callback: bool,
    send: mpsc::SyncSender<Value>,
}
struct Inner {
    events: VecDeque<Value>,
    waiting: Option<Waiter>,
    done: bool,
    touched: Instant,
}
struct Task {
    id: String,
    chat: Option<String>,
    deadline: Instant,
    inner: Mutex<Inner>,
    jobs: Jobs,
}
impl Task {
    fn alive(&self) -> Result<()> {
        if self.inner.lock().unwrap().done {
            return Err("cancelled");
        }
        if Instant::now() >= self.deadline {
            return Err("timeout");
        }
        Ok(())
    }
    fn emit(&self, event: Value) -> Result<()> {
        let mut t = self.inner.lock().unwrap();
        if t.done {
            return Err("cancelled");
        }
        if event["type"] == "delta"
            && let Some(last) = t.events.back_mut()
            && last["type"] == "delta"
            && let Some(s) = last["text"].as_str()
            && s.len() < 2048
        {
            last["text"] = json!(format!("{}{}", s, event["text"].as_str().ok_or("delta")?));
            return Ok(());
        }
        if t.events.len() >= 256 {
            return Err("event_limit");
        }
        t.events.push_back(event);
        Ok(())
    }
    fn finish(&self, event: Value, commit: impl FnOnce()) {
        let mut t = self.inner.lock().unwrap();
        if t.done {
            return;
        }
        t.done = true;
        if let Some(w) = t.waiting.take()
            && !w.callback
        {
            let mut jobs = self.jobs.lock().unwrap();
            jobs.retain(|v| v["task"] != self.id);
            jobs.push_back(json!({"op":"cancel","task":self.id,"id":w.id}));
        }
        t.events.retain(|v| v["type"] != "call");
        commit();
        t.events.push_back(event);
    }
    fn cancel(&self, code: &str) {
        self.finish(json!({"type":"error","code":code}), || {});
    }
    fn start(&self, mut job: Value, callback: bool) -> Result<Replies> {
        self.alive()?;
        let (send, recv) = mpsc::sync_channel(128);
        let mut t = self.inner.lock().unwrap();
        if t.done {
            return Err("cancelled");
        }
        if t.waiting.is_some() {
            return Err("busy");
        }
        let id = token()?;
        if callback {
            job["call"] = json!(id);
            if t.events.len() >= 256 {
                return Err("event_limit");
            }
            t.events.push_back(job);
        } else {
            job["task"] = json!(self.id);
            job["id"] = json!(id);
            self.jobs.lock().unwrap().push_back(job);
        }
        t.waiting = Some(Waiter { id, callback, send });
        Ok(recv)
    }
    fn receive(&self, rx: &Replies, callback: bool) -> Result<Value> {
        let remain = self.deadline.saturating_duration_since(Instant::now());
        let timeout = if callback {
            remain.min(Duration::from_secs(60))
        } else {
            remain
        };
        let value = rx.recv_timeout(timeout).map_err(|_| {
            if callback {
                "callback_timeout"
            } else {
                "timeout"
            }
        })?;
        self.alive()?;
        if callback && value["failed"] == true {
            return Err("callback_failed");
        }
        if let Some(code) = value["error"].as_str() {
            return Err(match code {
                "cancelled" => "cancelled",
                "timeout" => "timeout",
                "unauthorized" => "unauthorized",
                "http_401" => "http_401",
                "http_402" => "http_402",
                "http_429" => "http_429",
                "http_503" => "http_503",
                _ => "model_failed",
            });
        }
        Ok(value)
    }
    fn resolve(&self, id: &str, callback: bool, chunk: bool, value: Value) -> Result<Value> {
        let mut t = self.inner.lock().unwrap();
        let w = t
            .waiting
            .as_ref()
            .filter(|w| w.callback == callback && w.id == id)
            .ok_or("stale_call")?;
        if w.send.try_send(value).is_err() {
            drop(t);
            self.cancel("event_limit");
            return Err("event_limit");
        }
        if !chunk {
            t.waiting = None
        }
        Ok(json!({}))
    }
}
struct Scope {
    owner: String,
    app: String,
    store: Store,
    transfers: Transfers,
    jobs: Jobs,
    tasks: HashMap<String, Arc<Task>>,
    history: Histories,
    closed: bool,
}
impl Scope {
    fn busy(&self, key: &str) -> bool {
        self.tasks
            .values()
            .any(|t| t.chat.as_deref() == Some(key) && !t.inner.lock().unwrap().done)
    }
    fn request(&mut self, r: &Value) -> Result<Value> {
        let op = r["op"].as_str().ok_or("invalid_request")?;
        match op {
            "clear" => {
                let key = format!("{}:{}", name(&r["skill"])?, name(&r["conversation"])?);
                if self.busy(&key) {
                    return Err("busy");
                }
                self.history.lock().unwrap().retain(|(k, _)| k != &key);
                Ok(json!({}))
            }
            "run" => {
                if self.tasks.len() >= 8 {
                    return Err("busy");
                }
                let skill = name(&r["skill"])?;
                text(&r["prompt"], 16384)?;
                let chat = if r["conversation"].is_null() {
                    None
                } else {
                    Some(format!("{skill}:{}", name(&r["conversation"])?))
                };
                if chat.as_deref().is_some_and(|k| self.busy(k)) {
                    return Err("busy");
                }
                let files = self.store.skill(skill)?;
                let task = Arc::new(Task {
                    id: token()?,
                    chat,
                    deadline: Instant::now() + Duration::from_secs(1500),
                    jobs: self.jobs.clone(),
                    inner: Mutex::new(Inner {
                        events: VecDeque::new(),
                        waiting: None,
                        done: false,
                        touched: Instant::now(),
                    }),
                });
                let id = task.id.clone();
                runner::launch(
                    task.clone(),
                    r.clone(),
                    files,
                    self.store.clone(),
                    self.history.clone(),
                )?;
                self.tasks.insert(id.clone(), task);
                Ok(json!({"task":id}))
            }
            "cancel" | "resolve" | "poll" => {
                let id = name(&r["task"])?;
                let task = self.tasks.get(id).ok_or("missing_task")?;
                if op == "cancel" {
                    task.cancel("cancelled");
                    return Ok(json!({}));
                }
                if op == "resolve" {
                    return task.resolve(
                        name(&r["call"])?,
                        true,
                        false,
                        json!({"result":r["result"],"failed":r["failed"]}),
                    );
                }
                let mut t = task.inner.lock().unwrap();
                t.touched = Instant::now();
                let mut result = vec![];
                let mut bytes = 0;
                while let Some(e) = t.events.front() {
                    bytes += e.to_string().len();
                    if bytes > 36000 && !result.is_empty() {
                        break;
                    }
                    result.push(t.events.pop_front().unwrap());
                }
                let remove = t.done && t.events.is_empty();
                drop(t);
                if remove {
                    self.tasks.remove(id);
                }
                Ok(json!({"events":result}))
            }
            _ => self.transfers.handle(&self.store, r),
        }
    }
    fn handle(&mut self, v: &Value) -> Result<Value> {
        if self.closed {
            return Err("closed");
        }
        self.tasks.retain(|_, task| {
            let t = task.inner.lock().unwrap();
            let elapsed = t.touched.elapsed();
            let done = t.done;
            drop(t);
            if elapsed > Duration::from_secs(90) {
                task.cancel("abandoned");
                return false;
            }
            if !done && Instant::now() >= task.deadline {
                task.cancel("timeout")
            }
            true
        });
        let cmd = v["cmd"].as_str().ok_or("invalid_request")?;
        match cmd {
            "request" => {
                if v["root"].as_str() != self.store.root.to_str() {
                    return Err("invalid_scope");
                }
                let raw = text(&v["raw"], 65536)?;
                self.request(&serde_json::from_str(raw).map_err(|_| "invalid_request")?)
            }
            "close" => {
                self.closed = true;
                for t in self.tasks.values() {
                    t.cancel("cancelled")
                }
                Ok(json!({}))
            }
            "pump" => {
                let busy = self.tasks.values().any(|t| !t.inner.lock().unwrap().done);
                let mut reply = json!({"busy":busy});
                if let Some(job) = self.jobs.lock().unwrap().pop_front() {
                    reply["busy"] = json!(true);
                    reply["job"] = job;
                }
                Ok(reply)
            }
            "reply" | "chunk" => {
                let task = self.tasks.get(name(&v["task"])?).ok_or("missing_task")?;
                let mut value = json!({"error":v["error"],"data":v["data"],"text":v["text"]});
                if cmd == "chunk" {
                    v["text"]
                        .as_str()
                        .filter(|s| s.len() <= 524288)
                        .ok_or("invalid_chunk")?;
                    value["chunk"] = json!(true)
                }
                task.resolve(name(&v["id"])?, false, cmd == "chunk", value)
            }
            _ => Err("unsupported"),
        }
    }
}
type Sessions = HashMap<String, Arc<Mutex<Scope>>>;
static LAUNCHES: LazyLock<Mutex<Sessions>> = LazyLock::new(Default::default);
fn dispatch(v: &Value) -> Result<Value> {
    if v["cmd"] == "hostCore" {
        return crate::host::run(v);
    }
    let instance = text(&v["instance"], 512)?;
    let owner = text(&v["owner"], 512)?;
    let app = text(&v["app"], 512)?;
    let session = {
        let mut sessions = LAUNCHES.lock().unwrap();
        if !sessions.contains_key(instance) {
            if v["cmd"] != "request" {
                return Err("closed");
            }
            if sessions.len() >= 64 {
                return Err("busy");
            }
            let store = Store::new(text(&v["root"], 8192)?, owner, app)?;
            sessions.insert(
                instance.to_owned(),
                Arc::new(Mutex::new(Scope {
                    owner: owner.into(),
                    app: app.into(),
                    store,
                    transfers: Transfers::default(),
                    jobs: Default::default(),
                    tasks: HashMap::new(),
                    history: Default::default(),
                    closed: false,
                })),
            );
        }
        sessions[instance].clone()
    };
    let mut scope = session.lock().unwrap();
    if scope.owner != owner || scope.app != app {
        return Err("denied");
    }
    let result = scope.handle(v);
    if v["cmd"] == "close" {
        let mut live = LAUNCHES.lock().unwrap();
        if live.get(instance).is_some_and(|s| Arc::ptr_eq(s, &session)) {
            live.remove(instance);
        }
    }
    result
}

/// # Safety
/// Data must be readable for len bytes. Return the owned result to phub_task_free.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_task_call(data: *const u8, len: usize) -> *mut c_char {
    if data.is_null() || len > 40 << 20 {
        return std::ptr::null_mut();
    }
    std::panic::catch_unwind(|| {
        let data = unsafe { std::slice::from_raw_parts(data, len) };
        let mut result = serde_json::from_slice(data)
            .map_err(|_| "invalid_request")
            .and_then(|v| dispatch(&v))
            .unwrap_or_else(failure);
        if result.get("ok").is_none() {
            result["ok"] = json!(true)
        }
        CString::new(result.to_string()).unwrap().into_raw()
    })
    .unwrap_or(std::ptr::null_mut())
}
/// # Safety
/// Only pass a non-freed allocation returned by phub_task_call, or null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_task_free(ptr: *mut c_char) {
    if !ptr.is_null() {
        drop(unsafe { CString::from_raw(ptr) });
    }
}
