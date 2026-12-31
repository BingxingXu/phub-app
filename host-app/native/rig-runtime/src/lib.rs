//! One call per agent turn. The host owns credentials, tools, I/O and cancellation.
mod audio;
mod conversation;
mod game;
mod provider;
pub use provider::phub_provider;
mod gd_bridge;
#[cfg(any(target_os = "android", all(test, unix)))]
mod gd_pipe;
#[cfg(windows)]
mod godot_windows;
pub use game::phub_game_run;
mod image;
mod llama;
pub use image::phub_rig_image;
mod coach;
pub use coach::phub_rig_coach;
mod role_context;
mod search;
mod skill;
mod skill_session;
mod host;
mod service_release;
mod video_resume;
mod model_verify;
pub use model_verify::phub_model_verify;
mod video_output;
pub use video_output::phub_video_output;
mod tasks;
pub use skill_session::{phub_skill_free, phub_skill_start, phub_skill_step};
pub use tasks::{phub_task_call, phub_task_free};
mod video;
mod video_meta;
#[cfg(not(target_os = "android"))]
mod video_page;
mod watch;
use audio::{AudioGate, Playback};
use futures::{StreamExt, stream};
use http::{Bytes, LazyBody, MultipartForm, Request, Response, StreamingResponse};
use rig_agent::{
    prelude::*,
    streaming::{Item, StreamEvent},
    tool::ToolContext,
};
use rig_core::{http_client as http, providers::openai::OpenAIConfig};
use serde_json::{Value, json};
use std::{cell::Cell, ffi::c_void, io};

const LIMIT: usize = 512 * 1024;
type Exchange = unsafe extern "C" fn(*mut c_void, *const u8, usize, *mut u8, usize) -> isize;
type Host = (*mut c_void, Exchange);
// Never send JNIEnv or borrowed host data to a worker. Fail closed off-thread.
thread_local! {static HOST: Cell<Option<Host>>=const{Cell::new(None)};}
struct Scope;
impl Drop for Scope {
    fn drop(&mut self) {
        HOST.set(None)
    }
}
fn exchange(mut req: Value) -> io::Result<Value> {
    video::prepare_model(&mut req)?;
    if let Some(result) = game::intercept(&req) {
        return result;
    }
    #[cfg(not(target_os = "android"))]
    if let Some(reply) = video_page::intercept(&req) {
        return reply;
    }
    raw_exchange(req)
}
fn raw_exchange(req: Value) -> io::Result<Value> {
    let (ctx, cb) = HOST.get().ok_or_else(|| io::Error::other("no host"))?;
    let input = serde_json::to_vec(&req)?;
    if input.len() > LIMIT {
        return Err(io::Error::other("large request"));
    }
    // Cancellation is polled during prefill and sampling. A boolean response
    // does not need the full model response buffer for every generated token.
    let cap = if req["op"] == "cancelled" { 128 } else { LIMIT };
    let mut out = Vec::<u8>::with_capacity(cap);
    // SAFETY: the synchronous entry keeps the callback live until it returns.
    let n = unsafe { cb(ctx, input.as_ptr(), input.len(), out.as_mut_ptr(), cap) };
    if !(1..=cap as isize).contains(&n) {
        return Err(io::Error::other("host failed"));
    }
    unsafe { out.set_len(n as usize) }
    Ok(serde_json::from_slice(&out)?)
}
struct Native;
fn request(req: Request<Bytes>) -> http::Result<Value> {
    let body: Value = serde_json::from_slice(req.body()).map_err(http::Error::permanent)?;
    exchange(json!({"op":"model","body":body})).map_err(http::Error::permanent)
}
impl http::HttpClientExt for Native {
    fn send(
        &self,
        req: Request<Bytes>,
    ) -> impl Future<Output = http::Result<Response<LazyBody>>> + Send + 'static {
        async move {
            let v = request(req)?;
            let data = if let Some(text) = v["local"].as_str() {
                json!({"id":"local","object":"chat.completion","created":0,"model":"local","choices":[{"index":0,"message":{"role":"assistant","content":text},"finish_reason":"stop"}]})
            } else {
                v
            };
            let data = Bytes::from(data.to_string());
            Ok(Response::builder()
                .header("content-type", "application/json")
                .body(Box::pin(async move { Ok(data) }) as LazyBody)?)
        }
    }
    fn send_multipart(
        &self,
        _: Request<MultipartForm>,
    ) -> impl Future<Output = http::Result<Response<LazyBody>>> + Send + 'static {
        async { Err(http::Error::permanent("unsupported")) }
    }
    async fn send_streaming(&self, req: Request<Bytes>) -> http::Result<StreamingResponse> {
        request(req)?;
        let body = stream::try_unfold((), |_| async {
            // Yield to the agent consumer before another blocking platform read.
            tokio::task::yield_now().await;
            let v = exchange(json!({"op":"next"})).map_err(http::Error::permanent)?;
            Ok(v["sse"].as_str().map(|s| (Bytes::from(s.to_owned()), ())))
        });
        Ok(Response::builder()
            .header("content-type", "text/event-stream")
            .body(Box::pin(body) as http::BoxedStream)?)
    }
}
struct Score(std::sync::atomic::AtomicBool);
impl Tool for Score {
    const NAME: &'static str = "score_get";
    type Args = Value;
    type Output = Value;
    type Error = io::Error;
    fn description(&self) -> String {
        "Read the current counter value once".into()
    }
    fn parameters(&self) -> Value {
        json!({"type":"object","properties":{},"additionalProperties":false})
    }
    async fn call(&self, _: &mut ToolContext, args: Value) -> io::Result<Value> {
        if args != json!({}) || self.0.swap(true, std::sync::atomic::Ordering::SeqCst) {
            return Err(io::Error::other("denied"));
        }
        exchange(json!({"op":"tool","name":Self::NAME,"args":args}))
    }
}
async fn run(input: Value) -> Result<Value, &'static str> {
    let mode = input["mode"].as_str().ok_or("mode")?;
    #[cfg(not(target_os = "android"))]
    if mode == "videoPreparation" {
        return video_page::prepare(input).await;
    }
    if mode == "skill" {
        return skill::run(input).await;
    }
    if mode == "search" {
        return Ok(search::run(&input));
    }
    if mode == "watch" {
        return watch::run(input).await;
    }
    if mode == "video" {
        return video::run(input).await;
    }
    if mode == "voice" {
        let mut gate = AudioGate::default();
        for _ in 0..4096 {
            let event = exchange(json!({"op":"listen"})).map_err(|_| "listen")?;
            if event["type"] == "response.created" {
                gate.begin(&event, 4096, false)?;
                continue;
            }
            let closing = event["type"] == "close";
            let action = if closing {
                gate.close()
            } else {
                gate.receive(&event)
            };
            let cmd = match action {
                Playback::Flush => json!({"op":"flush"}),
                Playback::Enqueue(data) => json!({"op":"play","data":data}),
                // Return only the active response ID. The host retains the signed-in
                // session, tool arguments and the final legal-action check.
                Playback::Completed(id) if input["delegate"] == true => {
                    json!({"op":"completed","id":id})
                }
                Playback::Completed(_) | Playback::Ignore => continue,
            };
            exchange(cmd).map_err(|_| "playback")?;
            if closing {
                return Ok(json!({"closed":true}));
            }
        }
        return Err("voice limit");
    }
    use rig_core::completion::message::{
        DocumentSourceKind, Image, ImageMediaType, Message, UserContent,
    };
    let text = input["prompt"].as_str().ok_or("prompt")?;
    let prompt = match input.get("imageBase64") {
        None => Message::user(text),
        Some(Value::String(data))
            if matches!(mode, "stream" | "local")
                && data.starts_with("/9j/")
                && data.len() <= (256 * 1024usize).div_ceil(3) * 4
                && data.len() % 4 == 0
                && data
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"+/=".contains(&b)) =>
        {
            Message::User {
                content: vec![
                    UserContent::text(text),
                    UserContent::Image(Image {
                        data: DocumentSourceKind::base64(data),
                        media_type: Some(ImageMediaType::JPEG),
                        detail: None,
                        native: None,
                    }),
                ],
            }
        }
        _ => return Err("image"),
    };
    let model = OpenAIConfig::new("host")
        .with_base_url("https://host.invalid/v1")
        .connect(Native)
        .chat("phub");
    let builder = AgentBuilder::new(model);
    let agent = match mode {
        "score" => builder.tool(Score(Default::default())).build(),
        "stream" | "local" | "chat" => builder.build(),
        _ => return Err("mode"),
    };
    if mode == "stream" {
        let mut stream = agent.prompt(prompt).max_turns(1).stream();
        while let Some(item) = stream.next().await {
            match item.map_err(|_| "stream")? {
                MultiTurnStreamItem::StreamAssistantItem(Item::Event(StreamEvent::Text {
                    text,
                    ..
                })) => {
                    if exchange(json!({"op":"delta","text":text})).map_err(|_| "delta")?["continue"]
                        != true
                    {
                        exchange(json!({"op":"cancel"})).map_err(|_| "cancel")?;
                        return Ok(json!({"cancelled":true}));
                    }
                }
                MultiTurnStreamItem::FinalResponse(r) => return Ok(json!({"text":r.output()})),
                _ => {}
            }
        }
        return Err("truncated");
    }
    let r = agent
        .prompt(prompt)
        .max_turns(if mode == "score" { 2 } else { 1 })
        .await
        .map_err(|_| "completion")?;
    Ok(json!({"text":r.output()}))
}
/// # Safety
/// Caller supplies non-overlapping readable input and writable output spans of the given sizes.
/// Callback must remain live, return initialized byte count or -1, and never unwind.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_rig_run(
    input: *const u8,
    len: usize,
    ctx: *mut c_void,
    cb: Exchange,
    out: *mut u8,
    cap: usize,
) -> isize {
    if len > LIMIT || input.is_null() || out.is_null() || HOST.get().is_some() || game::active() {
        return -1;
    }
    std::panic::catch_unwind(|| {
        HOST.set(Some((ctx, cb)));
        let _scope = Scope;
        let request = unsafe { std::slice::from_raw_parts(input, len) };
        let result = serde_json::from_slice::<Value>(request)
            .map_err(|_| "invalid")
            .and_then(|req| {
                if req["mode"] == "videoPlan" {
                    return video::plan(&req);
                }
                if req["mode"] == "coach" {
                    return coach::step(req);
                }
                let rt = tokio::runtime::Builder::new_current_thread()
                    .enable_time()
                    .build()
                    .map_err(|_| "runtime")?;
                rt.block_on(run(req))
            })
            .unwrap_or_else(|e| json!({"error":e}));
        let bytes = result.to_string();
        if bytes.len() > cap {
            return -1;
        }
        unsafe { std::ptr::copy_nonoverlapping(bytes.as_ptr(), out, bytes.len()) }
        bytes.len() as isize
    })
    .unwrap_or(-1)
}
