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
                let v=rpc("tools/call",json!({"name":Self::NAME,"arguments":args}))?;
                Ok(v["structuredContent"].clone())
            }
        }
    }
}

video_tool!(Inspect, "video_inspect");

pub(super) async fn run(input: Value) -> Result<Value, &'static str> {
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
            input["prompt"].as_str().ok_or("prompt")?,
            video_meta::background(&input),
            input["webContext"].as_str().unwrap_or_default(),
            local["structuredContent"]
        ))
        .max_turns(3)
        .await
        .map_err(|_| "model or tool failed")?;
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
