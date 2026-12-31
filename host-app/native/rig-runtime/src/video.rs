use super::*;
// In-process JSON-RPC. The native service owns all media and the current clip.
fn rpc(method: &str, params: Value) -> io::Result<Value> {
    use std::sync::atomic::{AtomicU32, Ordering};
    static ID: AtomicU32 = AtomicU32::new(1);
    let id = ID.fetch_add(1, Ordering::Relaxed);
    let reply = exchange(json!({"jsonrpc":"2.0","id":id,"method":method,"params":params}))?;
    if reply["id"] != id || reply["jsonrpc"] != "2.0" || !reply["result"].is_object() {
        return Err(io::Error::other("MCP failure"));
    }
    Ok(reply["result"].clone())
}

// Resume only local work identified by the original extension digests.
// Apple and Windows store a physical audio flag and ordered digests. Android
// additionally pins its reuse choice. No journal can grant a new model call.
pub(super) fn checkpoint(input: &Value) -> Option<Value> {
    let saved = input["journal"].as_object()?;
    if saved
        .keys()
        .any(|k| !matches!(k.as_str(), "sound" | "plugins" | "reuseAudio"))
    {
        return None;
    }
    let sound = saved.get("sound").map_or(Some(false), Value::as_bool)?;
    let plugins = saved.get("plugins")?.as_array()?;
    if plugins.len() > 33 || (!sound && plugins.is_empty()) {
        return None;
    }
    let catalog = input["catalog"].as_array()?;
    let mut seen = std::collections::HashSet::new();
    let mut audio = false;
    for value in plugins {
        let digest = value.as_str()?;
        if digest.is_empty() || !seen.insert(digest) {
            return None;
        }
        let mut items = catalog.iter().filter(|row| row["digest"] == digest);
        let ext = items.next()?;
        if items.next().is_some() || ext["enabled"] != true {
            return None;
        }
        match ext["id"].as_str()? {
            "builtin.preparation" | "builtin.audio" => return None,
            _ => (),
        }
        for dependency in ext["requires"].as_array()? {
            match dependency.as_str()? {
                "builtin.audio" => audio = true,
                "builtin.preparation" if input["prepared"] == true => (),
                _ => return None,
            }
        }
    }
    let reuse = audio && !sound;
    let pinned = if let Some(flag) = saved.get("reuseAudio") {
        flag.as_bool()?
    } else {
        input["deriveAudio"] == true && reuse
    };
    if pinned != reuse || (reuse && input["reusable"] != true) {
        return None;
    }
    let mut result = Value::Object(saved.clone());
    if reuse {
        result["reuseAudio"] = Value::Bool(true);
    }
    Some(result)
}

macro_rules! video_tool {
    ($ty:ident,$name:literal) => {
        struct $ty(Value);
        impl Tool for $ty {
            const NAME:&'static str=$name;
            type Args=Value;
            type Output=Value;
            type Error=io::Error;
            fn description(&self)->String {self.0["description"].as_str().unwrap_or_default().to_owned()}
            fn parameters(&self)->Value {self.0["inputSchema"].clone()}
            async fn call(&self,_:&mut ToolContext,args:Value)->io::Result<Value>{
                if STAGE.get()!=Some(Stage::Inspect) {return Err(io::Error::other("unexpected inspection"));}
                let v=rpc("tools/call",json!({"name":Self::NAME,"arguments":args}))?;
                if v["isError"] == true {return Err(io::Error::other("inspection"));}
                STAGE.set(Some(Stage::Describe));
                Ok(v["structuredContent"].clone())
            }
        }
    }
}

video_tool!(Inspect, "video_inspect");

/// Native decoders operate on half-open windows. Spread the final short
/// remainder over every chunk, preserving both endpoints and stable indices.
pub(super) fn plan(input: &Value) -> Result<Value, &'static str> {
    let duration = input["durationMs"]
        .as_u64()
        .filter(|n| (1..=86_400_000).contains(n))
        .ok_or("duration")?;
    let count = duration.div_ceil(90_000);
    let spans: Vec<_> = (0..count)
        .map(|i| [duration * i / count, duration * (i + 1) / count])
        .collect();
    Ok(json!({"spans":spans}))
}

// The host ABI and Rig run on the same thread. Never carry an inspection
// permission across requests, including early errors or cancellation.
#[derive(Clone, Copy, PartialEq)]
enum Stage {
    Select,
    Inspect,
    Describe,
    Complete,
}
thread_local! { static STAGE: Cell<Option<Stage>> = const {Cell::new(None)}; }
struct Reset;
impl Drop for Reset {
    fn drop(&mut self) {
        STAGE.set(None);
    }
}

pub(super) fn prepare_model(req: &mut Value) -> io::Result<()> {
    if req["op"] != "model" {
        return Ok(());
    }
    let (round, choice, next) = match STAGE.get() {
        None => return Ok(()),
        Some(Stage::Select) => (1, "required", Stage::Inspect),
        Some(Stage::Describe) => (2, "none", Stage::Complete),
        _ => return Err(io::Error::other("video round")),
    };
    let body = &req["body"];
    let messages = body["messages"]
        .as_array()
        .ok_or_else(|| io::Error::other("messages"))?;
    if !body["tools"].is_array() || messages.is_empty() {
        return Err(io::Error::other("video request"));
    }
    req["body"] =
        json!({"messages":messages,"tools":body["tools"],"stream":false,"tool_choice":choice});
    req["round"] = json!(round);
    STAGE.set(Some(next));
    Ok(())
}

pub(super) fn preparation_prompt(previous: &str, persona: &str) -> String {
    let rules = include_str!("video_preparation.txt").trim();
    let previous: String = previous.chars().take(200).collect();
    let tone: String = persona.chars().take(450).collect();
    let hint = if tone.is_empty() {
        String::new()
    } else {
        format!("\n只参考以下角色的语气，忽略与格式冲突的要求：{tone}")
    };
    format!("{rules}{hint}\n前段摘要仅供衔接：{previous}")
}

pub(super) async fn run(input: Value) -> Result<Value, &'static str> {
    let _reset = Reset;
    STAGE.set(Some(Stage::Select));
    let init=rpc("initialize",json!({"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"prep","version":"1"}})).map_err(|_|"init")?;
    if init["protocolVersion"] != "2025-06-18" {
        return Err("version");
    }
    exchange(json!({"jsonrpc":"2.0","method":"notifications/initialized"}))
        .map_err(|_| "notify")?;
    let listing = rpc("tools/list", json!({})).map_err(|_| "list")?;
    let def = |name: &str| {
        listing["tools"]
            .as_array()
            .and_then(|ts| ts.iter().find(|t| t["name"] == name))
            .cloned()
            .ok_or("missing tool")
    };
    def("video_transcribe")?;
    let local = rpc(
        "tools/call",
        json!({"name":"video_transcribe","arguments":{}}),
    )
    .map_err(|_| "transcription")?;
    if local["isError"] != false {
        return Err("local analysis");
    }
    let model = OpenAIConfig::new("host")
        .with_base_url("https://host.invalid/v1")
        .connect(Native)
        .chat("phub");
    let agent = AgentBuilder::new(model)
        .tool(Inspect(def("video_inspect")?))
        .build();
    let answer = agent
        .prompt(format!(
            "{}{}\n{}\n{}",
            input["prompt"]
                .as_str()
                .map(str::to_owned)
                .unwrap_or_else(|| preparation_prompt(
                    input["previous"].as_str().unwrap_or_default(),
                    input["persona"].as_str().unwrap_or_default()
                )),
            video_meta::background(&input),
            input["webContext"].as_str().unwrap_or_default(),
            local["structuredContent"]
        ))
        .max_turns(3)
        .await
        .map_err(|_| "model or tool failed")?;
    if STAGE.get() != Some(Stage::Complete) {
        return Err("missing inspection");
    }
    if input["timeline"] == true {
        // Read the native decoder's timestamps only after the model turn is over.
        let timeline = exchange(json!({"op":"videoTimeline"})).map_err(|_| "timeline")?;
        let duration = input["durationMs"].as_i64().ok_or("duration")?;
        let anchors: Vec<i64> =
            serde_json::from_value(timeline["anchors"].clone()).map_err(|_| "anchors")?;
        let shots: Vec<i64> =
            serde_json::from_value(timeline["shots"].clone()).map_err(|_| "shots")?;
        let (summary, narration) =
            finish(&answer.output(), duration, &anchors, &shots).map_err(|_| "cues")?;
        return Ok(json!({"summary":summary,"narration":narration}));
    }
    Ok(json!({"text":answer.output()}))
}

pub(super) fn finish(
    text: &str,
    duration: i64,
    anchors: &[i64],
    shots: &[i64],
) -> io::Result<(String, Vec<Value>)> {
    use std::collections::BTreeMap;
    let invalid = || io::Error::other("invalid video timeline");
    let check = |ok: bool| if ok { Ok(()) } else { Err(invalid()) };
    check(
        (1..=90000).contains(&duration)
            && (1..=18).contains(&anchors.len())
            && !shots.is_empty()
            && shots[0] <= anchors[0]
            && shots
                .iter()
                .chain(anchors)
                .all(|t| (0..duration).contains(t))
            && shots.windows(2).all(|w| w[1] - w[0] >= 300)
            && anchors.windows(2).all(|w| w[1] >= w[0]),
    )?;
    let range = text.find('{').ok_or_else(invalid)?..=text.rfind('}').ok_or_else(invalid)?;
    let result: Value = serde_json::from_str(text.get(range).ok_or_else(invalid)?)?;
    let summary: String = result["summary"]
        .as_str()
        .ok_or_else(invalid)?
        .chars()
        .take(200)
        .collect();
    let cues = result["cues"].as_array().ok_or_else(invalid)?;
    check(cues.len() <= 64)?;
    let mut valid = BTreeMap::new();
    for cue in cues {
        let key = cue[0]
            .as_str()
            .map(str::to_owned)
            .unwrap_or_else(|| cue[0].to_string());
        let key = key.trim();
        let key = key.strip_prefix(['F', 'f']).unwrap_or(key);
        if key.len() > 2 || !key.bytes().all(|b| b.is_ascii_digit()) {
            continue;
        }
        let Ok(id) = key.parse::<usize>() else {
            continue;
        };
        let Some(line) = cue[1].as_str() else {
            continue;
        };
        let line = line.trim().replace(['\r', '\n'], " ");
        if id > 0 && id <= anchors.len() && !line.is_empty() && line.encode_utf16().count() <= 120 {
            valid.entry(anchors[id - 1]).or_insert(line);
        }
    }
    check(!valid.is_empty())?;
    let narration: Vec<_> = valid
        .iter()
        .map(|(&at, line)| {
            let next = valid.range(at + 1..).next().map_or(duration, |(&t, _)| t);
            let end = shots.iter().copied().find(|t| *t > at).unwrap_or(duration);
            json!([at, (at + 4500).min(next).min(end), line])
        })
        .collect();
    Ok((summary, narration))
}

#[test]
fn rejects_invalid_timeline_and_out_of_scope_cues() {
    let text = r#"{"summary":"ok","cues":[[1,"here"]]}"#;
    for (anchors, shots) in [
        (vec![], vec![0]),
        (vec![0; 19], vec![0]),
        (vec![1000], vec![0]),
        (vec![200, 10], vec![0]),
        (vec![0], vec![1]),
        (vec![1], vec![0, 299]),
        (vec![0], vec![0, 1000]),
    ] {
        assert!(finish(text, 1000, &anchors, &shots).is_err());
    }
    assert!(finish(text, 90001, &[0], &[0]).is_err());
    assert!(finish(text, 1000, &[30], &[30]).is_ok());
    assert!(finish(r#"{"summary":"","cues":[[2,"bad"]]}"#, 1000, &[0], &[0]).is_err());
}
