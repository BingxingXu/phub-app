//! One bounded video window. Native code owns the decoder, selected JPEGs,
//! HTTP credentials and cancellation. They must never enter the Rig prompt.
use super::*;
use std::cell::RefCell;
use std::collections::{BTreeMap, BTreeSet};

thread_local! {static PAGE: RefCell<Option<Page>> = const { RefCell::new(None) };}
struct Reset;
impl Drop for Reset {
    fn drop(&mut self) {
        let _ = PAGE.with(|p| p.replace(None));
    }
}

struct Page {
    duration: i64,
    dialogue: Vec<Value>,
    shots: Vec<i64>,
    anchors: Vec<i64>,
    stage: u8,
    usage: Vec<Value>,
}
fn invalid() -> io::Error {
    io::Error::other("invalid video turn")
}
fn check(ok: bool) -> io::Result<()> {
    if ok { Ok(()) } else { Err(invalid()) }
}

impl Page {
    fn new(input: &Value) -> io::Result<Self> {
        let duration = input["duration"].as_i64().ok_or_else(invalid)?;
        check((1..=90000).contains(&duration))?;
        let dialogue = input["dialogue"].as_array().ok_or_else(invalid)?.clone();
        check(dialogue.len() <= 512)?;
        let mut last = 0;
        for row in &dialogue {
            let start = row[0].as_i64().ok_or_else(invalid)?;
            let end = row[1].as_i64().ok_or_else(invalid)?;
            check(
                start >= last
                    && end > start
                    && end <= duration
                    && row[2]
                        .as_str()
                        .is_some_and(|s| !s.is_empty() && s.len() <= 8192)
                    && row.as_array().is_some_and(|a| a.len() == 3),
            )?;
            last = start;
        }
        let shots: Vec<i64> = serde_json::from_value(input["shots"].clone())?;
        check(
            shots.iter().all(|t| (0..duration).contains(t))
                && shots.first() == Some(&0)
                && shots.last().is_some_and(|s| *s < duration)
                && shots.windows(2).all(|w| w[1] > w[0] && w[1] - w[0] >= 300),
        )?;
        Ok(Self {
            duration,
            dialogue,
            shots,
            stage: 0,
            anchors: vec![],
            usage: vec![],
        })
    }
    fn transcript(&self) -> Value {
        let mut gaps = vec![];
        let mut last = 0;
        for row in &self.dialogue {
            let start = row[0].as_i64().unwrap();
            if start - last >= 2000 {
                gaps.push([last, start]);
            }
            last = row[1].as_i64().unwrap();
        }
        if self.duration - last >= 2000 {
            gaps.push([last, self.duration]);
        }
        json!({"durationMs":self.duration,"dialogue":self.dialogue,"shots":self.shots,"gaps":gaps})
    }
    fn cut(&self, at: i64) -> i64 {
        self.shots[self.shots.partition_point(|t| *t <= at) - 1]
    }
    fn select(&self, args: &Value) -> io::Result<Vec<[i64; 2]>> {
        let times = args["times"].as_array().ok_or_else(invalid)?;
        check(times.len() <= 64)?;
        let sample = |n: i64| {
            (0..=self.duration)
                .contains(&n)
                .then_some(n.min(self.duration - 1))
        };
        let picks: Vec<_> = times
            .iter()
            .filter_map(Value::as_i64)
            .filter_map(sample)
            .collect::<BTreeSet<_>>()
            .into_iter()
            .collect();
        check(!picks.is_empty())?;
        let picks = if picks.len() > 12 {
            (0..12).map(|i| picks[i * (picks.len() - 1) / 11]).collect()
        } else {
            picks
        };
        let mut selected = BTreeMap::<i64, i64>::new();
        let add = |set: &mut BTreeMap<i64, i64>, at: i64, width: i64| {
            if set.len() < 18
                && !set
                    .keys()
                    .any(|t| self.cut(*t) == self.cut(at) && (*t - at).abs() < 450)
            {
                set.insert(at, width);
            }
        };
        if let Some(t) = args["focus"].as_i64().and_then(sample) {
            add(&mut selected, t, 832);
        }
        let mut best = 0;
        let mut detail = None;
        let end = |i: usize| self.shots.get(i + 1).copied().unwrap_or(self.duration);
        for (i, &start) in self.shots.iter().enumerate() {
            let speech: i64 = self
                .dialogue
                .iter()
                .map(|r| {
                    (end(i).min(r[1].as_i64().unwrap()) - start.max(r[0].as_i64().unwrap())).max(0)
                })
                .sum();
            if speech >= 6000 && speech > best {
                best = speech;
                detail = Some(start + (end(i) - start) * 2 / 3);
            }
        }
        if let Some(t) = detail {
            add(&mut selected, t, 832);
        }
        if self.shots.len() > 14 {
            for &t in &picks {
                if selected.len() >= 6 {
                    break;
                }
                add(&mut selected, t, 448);
            }
        }
        let slots = self.shots.len().min(18 - selected.len());
        for i in 0..slots {
            let j = i * (self.shots.len() - 1) / (slots - 1).max(1);
            let start = self.shots[j];
            add(&mut selected, start + 200.min((end(j) - start) / 2), 448);
        }
        for t in picks {
            add(&mut selected, t, 448);
        }
        Ok(selected
            .into_iter()
            .map(|(ms, width)| [ms, width])
            .collect())
    }
    fn inspect(&mut self, args: &Value) -> io::Result<Value> {
        let picks = self.select(args)?;
        let frames = raw_exchange(json!({"op":"videoFrames","picks":picks}))?;
        let times: Vec<i64> = serde_json::from_value(frames["times"].clone())?;
        check(
            !times.is_empty()
                && times.len() <= picks.len()
                && times.windows(2).all(|w| w[0] < w[1]),
        )?;
        for t in times {
            check((0..self.duration).contains(&t))?;
            let start = self.cut(t);
            self.anchors.push(if t - start <= 400 { start } else { t });
        }
        Ok(json!({"frameCount":self.anchors.len()}))
    }
    fn model(&mut self, body: &Value) -> io::Result<Value> {
        check(self.stage == 4 || self.stage == 6)?;
        let first = self.stage == 4;
        check(body["messages"].is_array() && body["tools"].is_array())?;
        let labels: Vec<_> = self
            .anchors
            .iter()
            .enumerate()
            .map(|(i, t)| format!("F{} {}ms", i + 1, t))
            .collect();
        let start = std::time::Instant::now();
        let reply = raw_exchange(json!({"op":"videoModel","labels":labels,
            "body":{"messages":body["messages"],"tools":body["tools"],"stream":false,
                "tool_choice":if first {"required"} else {"none"}}}))?;
        self.usage.push(json!({"ms":start.elapsed().as_millis(),"tokens":reply["usage"]["total_tokens"].as_u64()}));
        self.stage += 1;
        Ok(reply)
    }
    fn handle(&mut self, req: &Value) -> io::Result<Value> {
        if req["op"] == "model" {
            return self.model(&req["body"]);
        }
        check(req["jsonrpc"] == "2.0")?;
        let params = &req["params"];
        let time = json!({"type":"integer","minimum":0,"maximum":self.duration});
        let result = match (self.stage, req["method"].as_str().unwrap_or("")) {
            (0, "initialize") => {
                json!({"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"video","version":"1"}})
            }
            (1, "notifications/initialized") => {
                self.stage = 2;
                return Ok(json!({}));
            }
            (2, "tools/list") => json!({"tools":[
                {"name":"video_transcribe","description":"本地对白和切镜","inputSchema":{"type":"object","properties":{},"additionalProperties":false}},
                {"name":"video_inspect","description":"选取本段关键画面，时间单位为毫秒","inputSchema":{"type":"object",
                    "properties":{"times":{"type":"array","items":time,"minItems":1,"maxItems":12},"focus":time},
                    "required":["times"],"additionalProperties":false}}]}),
            (3, "tools/call")
                if params["name"] == "video_transcribe" && params["arguments"] == json!({}) =>
            {
                json!({"isError":false,"structuredContent":self.transcript()})
            }
            (5, "tools/call") if params["name"] == "video_inspect" => {
                json!({"isError":false,"structuredContent":self.inspect(&params["arguments"])?})
            }
            _ => return Err(invalid()),
        };
        self.stage += 1;
        Ok(json!({"jsonrpc":"2.0","id":req["id"],"result":result}))
    }
    fn finish(&self, text: &str) -> io::Result<Value> {
        check(self.stage == 7)?;
        let (summary, narration) = video::finish(text, self.duration, &self.anchors, &self.shots)?;
        Ok(
            json!({"summary":summary,"narration":narration,"dialogue":self.dialogue,
             "frames":self.anchors.len(),"shots":self.shots.len(),"usage":self.usage}),
        )
    }
}

pub(super) fn intercept(req: &Value) -> Option<io::Result<Value>> {
    PAGE.with(|page| page.borrow_mut().as_mut().map(|p| p.handle(req)))
}
fn preparation_prompt(previous: &str) -> String {
    let rules = include_str!("video_preparation.txt").trim();
    let previous: String = previous.chars().take(200).collect();
    format!("{rules}\n前段摘要仅供衔接：{previous}")
}

pub(super) async fn prepare(input: Value) -> Result<Value, &'static str> {
    let page = Page::new(&input).map_err(|_| "window")?;
    let _ = PAGE.with(|p| p.replace(Some(page)));
    let _guard = Reset;
    let prompt = preparation_prompt(input["previous"].as_str().unwrap_or_default());
    let answer = video::run(json!({"prompt":prompt,"meta":input["meta"],"webContext":input["webContext"],"offsetMs":input["offsetMs"],"durationMs":input["duration"]})).await?;
    PAGE.with(|p| {
        p.borrow()
            .as_ref()
            .ok_or("page")?
            .finish(answer["text"].as_str().ok_or("text")?)
            .map_err(|_| "cues")
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn constrain_picks_and_cues_to_this_window() {
        let mut page = Page::new(
            &json!({"duration":90000,"dialogue":[[0,8000,"对白"]],"shots":[0,10000,20000]}),
        )
        .unwrap();
        let picks = page
            .select(&json!({"times":[0,1,90000,90001],"focus":90000}))
            .unwrap();
        assert!(picks.len() <= 18 && picks.contains(&[89999, 832]));
        assert!(page.select(&json!({"times":[-1,90001]})).is_err());
        assert!(page.handle(&json!({"op":"model","body":{}})).is_err());
        page.stage = 7;
        page.anchors = vec![8000, 22000];
        let output=page.finish(r#"{"summary":"短片","cues":[[2,"第二幕"],["F1","第一幕"],[3,"错误编号"],[1,"重复"]]}"#).unwrap();
        assert_eq!(
            output["narration"],
            json!([[8000, 10000, "第一幕"], [22000, 26500, "第二幕"]])
        );
        assert!(
            page.finish(r#"{"summary":"","cues":[[0,"无效"]]}"#)
                .is_err()
        );
    }
}

#[test]
fn preparation_keeps_the_shared_frame_contract_and_bounds_context() {
    let prompt = preparation_prompt(&"段".repeat(201));
    for rule in [
        "video_inspect",
        "focus",
        "帧编号",
        "summary",
        "cues",
        "前段摘要仅供衔接",
    ] {
        assert!(prompt.contains(rule), "{rule}");
    }
    assert!(prompt.ends_with(&"段".repeat(200)));
    assert!(!prompt.contains(&"段".repeat(201)));
}
