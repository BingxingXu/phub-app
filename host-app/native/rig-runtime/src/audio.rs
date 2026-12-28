use serde_json::Value;
#[derive(Default, serde::Serialize, serde::Deserialize)]
pub struct AudioGate {
    active: Option<String>,
    seen: std::collections::BTreeSet<String>,
    closed: bool,
}

#[derive(Debug, Eq, PartialEq)]
pub enum Playback<'a> {
    Flush,
    Enqueue(&'a str),
    Completed(&'a str),
    Ignore,
}

impl AudioGate {
    pub fn responses(&self) -> usize {
        self.seen.len()
    }

    pub fn begin(
        &mut self,
        event: &Value,
        limit: usize,
        muted: bool,
    ) -> Result<bool, &'static str> {
        let id = event["response"]["id"]
            .as_str()
            .filter(|id| !id.is_empty() && id.len() <= 256)
            .ok_or("invalid_event")?;
        if self.closed || self.seen.contains(id) {
            return Ok(false);
        }
        if self.seen.len() >= limit {
            return Err("limit");
        }
        self.seen.insert(id.to_owned());
        self.active = (!muted).then(|| id.to_owned());
        Ok(true)
    }

    pub fn current(&self) -> Option<&str> {
        self.active.as_deref()
    }

    pub fn close(&mut self) -> Playback<'static> {
        self.active = None;
        self.closed = true;
        Playback::Flush
    }

    pub fn receive<'a>(&mut self, event: &'a Value) -> Playback<'a> {
        if self.closed {
            return Playback::Ignore;
        }
        match event["type"].as_str() {
            Some("input_audio_buffer.speech_started") => {
                self.active = None;
                return Playback::Flush;
            }
            Some("response.audio.delta")
                if self.active.is_some()
                    && self.active.as_deref() == event["response_id"].as_str() =>
            {
                if let Some(data) = event["delta"].as_str() {
                    return Playback::Enqueue(data);
                }
            }
            Some("response.done") => {
                if let Some(id) = event["response"]["id"].as_str()
                    && self.active.as_deref() == Some(id)
                {
                    self.active = None;
                    return Playback::Completed(id);
                }
            }
            _ => {}
        }
        Playback::Ignore
    }
}
