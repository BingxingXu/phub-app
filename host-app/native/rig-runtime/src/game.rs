//! Private host entry. Game documents, event text and model responses can
//! neither select a backend nor name a tool. Both game tasks enter Rig's
//! role skill dispatcher, then the same llama.cpp executor as Flutter chat.
use super::{Exchange, HOST, LIMIT, Scope, llama, raw_exchange, skill};
use serde_json::{Value, json};
use std::{
    cell::RefCell,
    collections::HashSet,
    ffi::c_void,
    io,
    time::{Duration, Instant},
};

#[path = "game_session.rs"]
mod session;

type Result<T> = std::result::Result<T, &'static str>;
const COMPANION: &str = include_str!("skills/game-companion.md");
const SERVICE: &str = include_str!("skills/game-service.md");
const DECISION: &str = include_str!("skills/game-decision.md");

fn field<'a>(v: &'a Value, k: &str) -> Result<&'a str> {
    match &v[k] {
        Value::Null => Ok(""),
        Value::String(s) if !s.contains('\0') => Ok(s.trim()),
        _ => Err("invalid_argument"),
    }
}
fn task(v: &Value) -> Result<bool> {
    match field(v, "task")? {
        "decision" => Ok(true),
        "companion" => Ok(false),
        _ => Err("invalid_argument"),
    }
}

fn ttl(v: &Value) -> Result<u64> {
    match v.get("ttlMs") {
        None => Ok(60000),
        Some(t) => t
            .as_u64()
            .filter(|t| (1000..=60000).contains(t))
            .ok_or("invalid_argument"),
    }
}

struct Plan {
    skill: &'static str,
    document: &'static str,
    system: String,
    input: String,
    minimal: String,
    ids: Vec<String>,
    limit: i32,
    in_progress: bool,
}
impl Plan {
    fn build(v: &Value) -> Result<Self> {
        let event = field(v, "event")?;
        if event.is_empty() || event.len() > 65536 {
            return Err("invalid_event");
        }
        // A signed service owns the wire payload, including grants and tool
        // receipts. The host binds it before entry. Never rewrite it as chat.
        if v["engine"] == "service" {
            if v["task"] != "service" || !v["actions"].is_null() {
                return Err("invalid_argument");
            }
            return Ok(Self {
                skill: "game-service",
                document: SERVICE,
                system: "只接受本轮已授权的服务回执。".into(),
                input: event.into(),
                minimal: String::new(),
                ids: vec![],
                limit: 0,
                in_progress: false,
            });
        }
        let decision = task(v)?;
        let mut system = super::role_context::identity(v, true)?;
        let instruction = field(v, "instruction")?;
        if !instruction.is_empty() {
            system.push('\n');
            system.push_str(instruction);
        }
        if decision {
            system.push_str("\n人设只影响风格，不能改变本席身份、规则或合法选项。");
        }
        // Legacy score events describe progress toward a goal. A target in
        // the observation is not evidence that the player reached it.
        let in_progress =
            !decision && v["context"]["phase"] == "playing" && v["context"]["score"].is_number();
        if in_progress {
            system.push_str("\n本局仍在进行中。目标尚未达成，只鼓励当前进展，不宣布结束或胜负。");
        }
        if system.len() > 64000 {
            return Err("budget_exceeded");
        }
        let mut ids = vec![];
        let mut data = json!({"event":event});
        let (skill, document, limit) = if decision {
            let actions = v["actions"]
                .as_array()
                .filter(|a| (1..=128).contains(&a.len()))
                .ok_or("invalid_actions")?;
            let mut seen = HashSet::new();
            let mut options = Vec::new();
            for a in actions {
                let id = a["id"].as_str().ok_or("invalid_actions")?;
                let label = field(a, "label").map_err(|_| "invalid_actions")?;
                if !(1..=64).contains(&id.len())
                    || !id
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b"_:-".contains(&b))
                    || !seen.insert(id)
                    || label.is_empty()
                    || label.chars().count() > 256
                {
                    return Err("invalid_actions");
                }
                ids.push(id.to_owned());
                options.push(json!({"id":ids.len(),"label":label}));
            }
            data["actions"] = Value::Array(options);
            if v["engine"] != "local" {
                // A character may normally answer in prose. This turn is a
                // selection, with the same legal range as the local sampler.
                system.push_str("\n本轮只做选择，不进行角色对话。只输出一个合法编号，不加引号、解释或标点。合法编号为 ");
                for i in 1..=ids.len() {
                    if i > 1 {
                        system.push('、');
                    }
                    system.push_str(&i.to_string());
                }
            }
            ("game-decision", DECISION, 4)
        } else {
            if v["actions"].as_array().is_some_and(|a| !a.is_empty()) {
                return Err("invalid_actions");
            }
            let n = v["limit"].as_i64().unwrap_or(64);
            if !(1..=512).contains(&n) {
                return Err("invalid_argument");
            }
            ("game-companion", COMPANION, n as i32)
        };
        let minimal = data.to_string();
        if !v["context"].is_null() {
            data["context"] = super::role_context::game_context(&v["context"])?;
        }
        let previous = field(v, "previous")?;
        if !previous.is_empty() {
            data["previous"] = json!(previous);
        }
        let mut input = data.to_string();
        if input.len() > 128 * 1024 {
            input.clone_from(&minimal);
        }
        if input.len() > 128 * 1024 {
            return Err("budget_exceeded");
        }
        Ok(Self {
            skill,
            document,
            system,
            input,
            minimal,
            ids,
            limit,
            in_progress,
        })
    }

    fn finish(&self, text: &str) -> Result<Value> {
        let text = text.trim();
        if self.skill == "game-service"
            && !serde_json::from_str::<Value>(text).is_ok_and(|r| r.is_object())
        {
            return Err("invalid_receipt");
        }
        if self.ids.is_empty() {
            if text.is_empty() || text.len() > 65536 {
                return Err("inference_failed");
            }
            if self.in_progress {
                return Ok(json!({"text":progress_reply(text)}));
            }
            return Ok(json!({"text":text}));
        }
        let choice = text.parse::<usize>().map_err(|_| "invalid_choice")?;
        if choice == 0 || choice > self.ids.len() || choice.to_string() != text {
            return Err("invalid_choice");
        }
        let id = &self.ids[choice - 1];
        Ok(json!({"text":id,"actionId":id}))
    }
}

// A score alone does not prove completion. Keep independent encouragement
// when the model adds an unsupported outcome to a legacy progress event.
fn progress_reply(text: &str) -> String {
    let grounded: String = text
        .split_inclusive(['。', '！', '？', '!', '?', '\n'])
        .filter(|line| {
            let s = line.to_ascii_lowercase();
            let all = ["全", "都", "所有"].iter().any(|word| s.contains(word));
            let done = ["亮", "完成", "达成", "收集齐", "集齐", "拿到手"]
                .iter()
                .any(|word| s.contains(word));
            !(all && done
                || [
                    "已经完成目标",
                    "通关了",
                    "赢了",
                    "本局结束",
                    "game over",
                    "you won",
                ]
                .iter()
                .any(|claim| s.contains(claim)))
        })
        .collect();
    let line = grounded.trim();
    if line.chars().any(char::is_alphabetic) {
        line.to_owned()
    } else {
        "继续加油！".into()
    }
}

struct Turn {
    plan: Plan,
    access: Value,
    api: *const llama::Api,
    deadline: Instant,
    consumed: bool,
    error: Option<&'static str>,
}
thread_local! {static CURRENT:RefCell<Option<Turn>>=const{RefCell::new(None)};}
pub(super) fn active() -> bool {
    CURRENT.with(|v| v.try_borrow().map_or(true, |s| s.is_some()))
}
struct Reset;
impl Drop for Reset {
    fn drop(&mut self) {
        CURRENT.with(|v| *v.borrow_mut() = None);
    }
}

impl Turn {
    fn cancelled(&self) -> bool {
        Instant::now() >= self.deadline
            || (HOST.get().is_some()
                && !raw_exchange(json!({"op":"cancelled"})).is_ok_and(|r| r["cancelled"] == false))
    }
    fn provider(&self, system: &str) -> Result<String> {
        if self.cancelled() {
            return Err("cancelled");
        }
        let plan = &self.plan;
        if self.access["engine"] == "local" {
            // SAFETY: the synchronous host entry keeps this table live.
            let api = unsafe { self.api.as_ref() }.ok_or("local_model_unavailable")?;
            let generate = |input: &str| {
                llama::game(
                    api,
                    &self.access,
                    system,
                    input,
                    plan.ids.len() as i32,
                    plan.limit,
                    || self.cancelled(),
                )
            };
            match generate(&plan.input) {
                Err("budget_exceeded") if plan.input != plan.minimal => generate(&plan.minimal),
                result => result,
            }
        } else {
            let request = if self.access["engine"] == "service" {
                json!({"op":"service"})
            } else {
                json!({"op":"model","system":system,"input":plan.input})
            };
            let response = raw_exchange(request).map_err(|_| "inference_failed")?;
            if let Some(error) = response["error"].as_str() {
                // Only a stable category may leave the trusted provider. Never
                // copy a remote error body or value into the game response.
                return Err(match error {
                    "cancelled" => "cancelled",
                    "network" | "network_error" => "network_error",
                    "session_expired" | "account_required" | "model_auth" => "account_required",
                    "http_429" | "rate_limited" => "rate_limited",
                    "http_402" | "payment_required" => "payment_required",
                    "provider_unavailable" | "http_502" | "http_503" | "http_504" => {
                        "provider_unavailable"
                    }
                    "budget_exceeded" => "budget_exceeded",
                    _ => "inference_failed",
                });
            }
            let answer = field(&response, "text")?;
            if answer.is_empty() || answer.len() > 65536 {
                return Err("inference_failed");
            }
            Ok(answer.to_owned())
        }
    }
    fn handle(&mut self, req: &Value) -> Result<Value> {
        let plan = &self.plan;
        match req["op"].as_str() {
            Some("skill_read") if req["skill"] == plan.skill && req["path"] == "SKILL.md" => {
                Ok(json!({"text":plan.document}))
            }
            Some("tools_list") if req["skill"] == plan.skill => {
                Ok(json!({"tools":[],"roleSystem":plan.system}))
            }
            Some("model") if !self.consumed => {
                self.consumed = true;
                let rows = req["body"]["messages"]
                    .as_array()
                    .filter(|m| m.len() == 2)
                    .ok_or("invalid_request")?;
                let system = rows[0]["content"][0]["text"]
                    .as_str()
                    .ok_or("invalid_request")?;
                let input: Value =
                    serde_json::from_str(rows[1]["content"].as_str().ok_or("invalid_request")?)
                        .map_err(|_| "invalid_request")?;
                if rows[0]["role"] != "system"
                    || rows[1]["role"] != "user"
                    || !system.starts_with(&plan.system)
                    || input["skill"] != plan.skill
                    || input["request"] != plan.input
                {
                    return Err("invalid_request");
                }
                let answer = self.provider(system)?;
                if self.cancelled() {
                    return Err("cancelled");
                }
                Ok(json!({"local":answer}))
            }
            _ => Err("denied"),
        }
    }
}

pub(super) fn intercept(req: &Value) -> Option<io::Result<Value>> {
    CURRENT.with(|slot| {
        let mut slot = slot.try_borrow_mut().ok()?;
        let turn = slot.as_mut()?;
        Some(turn.handle(req).map_err(|code| {
            turn.error = Some(code);
            io::Error::other(code)
        }))
    })
}

fn run(v: Value, api: *const llama::Api) -> Result<Value> {
    match field(&v, "op")? {
        "session" => return session::step(&v),
        "turn" => (),
        _ => return Err("invalid_operation"),
    }
    match v["engine"].as_str() {
        Some("local") if !api.is_null() => (),
        Some("local") => return Err("local_model_unavailable"),
        Some("apple" | "service") if HOST.get().is_some() => (),
        Some(name) if HOST.get().is_some() && crate::provider::route(name).is_ok() => (),
        _ => return Err("unavailable"),
    }
    let plan = Plan::build(&v)?;
    let input = json!({"mode":"skill","skill":plan.skill,"prompt":plan.input});
    let deadline = Instant::now() + Duration::from_millis(ttl(&v)?);
    CURRENT.with(|slot| {
        *slot.borrow_mut() = Some(Turn {
            plan,
            api,
            access: v,
            deadline,
            consumed: false,
            error: None,
        })
    });
    let _reset = Reset;
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_time()
        .build()
        .map_err(|_| "runtime")?;
    let result = rt.block_on(skill::dispatch(input, true));
    CURRENT.with(|slot| {
        let mut slot = slot.borrow_mut();
        let turn = slot.take().ok_or("inference_failed")?;
        if let Some(e) = turn.error {
            return Err(e);
        }
        let answer = result?;
        if !turn.consumed {
            return Err("inference_failed");
        }
        turn.plan
            .finish(answer["text"].as_str().ok_or("inference_failed")?)
    })
}

/// # Safety
/// Caller owns readable input and disjoint writable output; both live through
/// return. api is null or a verified phub_llama_v2 table. Callback, context
/// and library must remain live on this thread for the duration of the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_game_run(
    input: *const u8,
    len: usize,
    api: *const llama::Api,
    ctx: *mut c_void,
    cb: Option<Exchange>,
    out: *mut u8,
    cap: usize,
) -> isize {
    if input.is_null() || out.is_null() || len > LIMIT || HOST.get().is_some() || active() {
        return -1;
    }
    std::panic::catch_unwind(|| {
        HOST.set(cb.map(|c| (ctx, c)));
        let _scope = Scope;
        let bytes = unsafe { std::slice::from_raw_parts(input, len) };
        let reply = serde_json::from_slice(bytes)
            .map_err(|_| "invalid_argument")
            .and_then(|v| run(v, api))
            .unwrap_or_else(|e| json!({"error":e}))
            .to_string();
        if reply.len() > cap {
            return -1;
        }
        unsafe { std::ptr::copy_nonoverlapping(reply.as_ptr(), out, reply.len()) };
        reply.len() as isize
    })
    .unwrap_or(-1)
}
