//! Synchronous policy for one owner, page and lifetime. The page's serial queue
//! holds the returned state privately. The game can supply only the snapshot,
//! never the state, clock, authorization, ticket or command.
use super::{Result, task, ttl};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::collections::HashSet;

const MAX_SEQ: u64 = (1 << 53) - 1;

#[derive(Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct GameSession {
    next_ms: u64,
    serial: u64,
    deadline: u64,
    publication: Option<Publication>,
    #[serde(default)]
    pilot: Option<Move>,
}

#[derive(Deserialize, Serialize)]
struct Move {
    expected: u64,
    deadline: u64,
    deciding: bool,
}
#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Publication {
    seq: u64,
    paused: bool,
    versioned: bool,
    fields: Value,
    actions: Value,
    armed: bool,
    committed: bool,
}

fn valid_fields(fields: &Value) -> bool {
    let Some(map) = fields.as_object() else {
        return false;
    };
    map.len() <= 20
        && map.iter().all(|(k, v)| {
            !matches!(k.as_str(), "" | "__proto__" | "prototype" | "constructor")
                && !k.contains('\0')
                && k.chars().count() <= 32
                && match v {
                    Value::String(s) => s.chars().count() <= 128 && !s.contains('\0'),
                    Value::Bool(_) | Value::Number(_) => true,
                    _ => false,
                }
        })
        && fields.to_string().chars().count() <= 1024
}

impl Publication {
    fn parse(snapshot: &Value, strict: bool, previous: Option<&Self>) -> Option<Self> {
        let mut map = snapshot.as_object()?.clone();
        let seq = map.remove("seq")?.as_u64()?;
        if seq == 0 || seq > MAX_SEQ || previous.is_some_and(|prev| seq <= prev.seq) {
            return None;
        }
        let paused = map.remove("paused")?.as_bool()?;
        let actions = map.remove("actions")?;
        let rows = actions.as_array()?;
        let versioned = match map.remove("publicStateVersion") {
            None => false,
            Some(v) if v.as_u64() == Some(2) => true,
            _ => return None,
        };
        if rows.len() > 12 || (versioned && map.is_empty()) {
            return None;
        }
        let fields = Value::Object(map);
        if strict || versioned {
            if !valid_fields(&fields)
                || (!rows.is_empty() && fields["observation"].as_str()?.trim().is_empty())
            {
                return None;
            }
        } else if !matches!(fields["phase"].as_str()?, "menu" | "playing" | "end")
            || i32::try_from(fields["score"].as_i64()?).is_err()
        {
            return None;
        }
        let mut ids = HashSet::new();
        for row in rows {
            let id = row["id"].as_str()?;
            if id.is_empty()
                || id.len() > 40
                || !id
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
                || !ids.insert(id)
            {
                return None;
            }
            if versioned || strict {
                let label = row["label"].as_str()?;
                if row.as_object()?.len() != 2
                    || label.trim().is_empty()
                    || label.contains('\0')
                    || label.chars().count() > 50
                {
                    return None;
                }
            }
        }
        if strict {
            if paused && previous.is_none_or(|prev| prev.paused) {
                return None;
            }
            if let Some(prev) = previous
                && paused != prev.paused
                && !prev.committed
                && (prev.versioned != versioned || prev.fields != fields || prev.actions != actions)
            {
                return None;
            }
        }
        Some(Self {
            seq,
            paused,
            versioned,
            fields,
            armed: paused && !rows.is_empty(),
            actions,
            committed: false,
        })
    }
}

impl GameSession {
    fn disarm(&mut self) {
        self.pilot = None;
        if let Some(p) = self.publication.as_mut() {
            p.armed = false
        }
    }
    fn transition(&mut self, v: &Value) -> Result<Value> {
        let active = v["active"] == true;
        let now = || {
            v["nowMs"]
                .as_u64()
                .filter(|t| *t <= MAX_SEQ)
                .ok_or("invalid_argument")
        };
        // This clock belongs to the host, never the public game snapshot.
        let clock = || {
            static EPOCH: std::sync::OnceLock<std::time::Instant> = std::sync::OnceLock::new();
            v["nowMs"].as_u64().unwrap_or_else(|| {
                EPOCH
                    .get_or_init(std::time::Instant::now)
                    .elapsed()
                    .as_millis() as u64
            })
        };
        let status = match v["action"].as_str() {
            Some("pilotPoll") => {
                let time = clock();
                if !active || self.pilot.is_none() {
                    self.disarm();
                    "inactive"
                } else if let Some(pilot) = self.pilot.as_ref().filter(|p| p.deadline > time) {
                    return Ok(json!({
                        "status":if pilot.deciding { "choosing" } else { "waiting" },
                        "remainingMs":pilot.deadline-time
                    }));
                } else {
                    self.disarm();
                    "expired"
                }
            }
            Some("arm") => {
                let time = clock();
                if !active {
                    self.disarm();
                    "inactive"
                } else if self.pilot.as_ref().is_some_and(|m| m.deadline > time) {
                    "busy"
                } else if let Some(p) = &self.publication
                    && !p.paused
                    && p.seq < MAX_SEQ
                    && p.actions.as_array().is_some_and(|a| !a.is_empty())
                {
                    let expected = p.seq + 1;
                    self.pilot = Some(Move {
                        expected,
                        deadline: time.saturating_add(3000),
                        deciding: false,
                    });
                    return Ok(json!({"status":"accepted","expected":expected,"timeoutMs":3000}));
                } else {
                    "invalid"
                }
            }
            Some("commit") => {
                let seq = v["seq"].as_u64();
                let id = v["id"].as_str();
                let granted = self
                    .pilot
                    .as_ref()
                    .is_some_and(|m| m.deciding && seq == Some(m.expected) && clock() < m.deadline);
                if !active {
                    self.disarm();
                    "inactive"
                } else if granted
                    && let Some(p) = self.publication.as_mut()
                    && p.armed
                    && p.paused
                    && Some(p.seq) == seq
                    && let Some(choice) = p
                        .actions
                        .as_array()
                        .and_then(|a| a.iter().find(|opt| opt["id"].as_str() == id))
                {
                    p.committed = true;
                    p.armed = false;
                    self.pilot = None;
                    return Ok(
                        json!({"status":"accepted","command":{"type":"act","seq":p.seq,"id":id},
                        "label":choice["label"].as_str().or(id)}),
                    );
                } else {
                    if self.pilot.as_ref().is_some_and(|m| seq == Some(m.expected)) {
                        self.disarm();
                    }
                    "invalid"
                }
            }
            Some("begin") => {
                let time = now()?;
                let decision = task(v)?;
                let lifetime = ttl(v)?;
                if !active {
                    self.deadline = 0;
                    self.disarm();
                    "inactive"
                } else if self.deadline > time || v["busy"] == true {
                    "busy"
                } else if !decision && time < self.next_ms {
                    "rate_limited"
                } else {
                    self.deadline = time
                        .checked_add(lifetime)
                        .filter(|t| *t <= MAX_SEQ)
                        .ok_or("invalid_argument")?;
                    self.serial = self
                        .serial
                        .checked_add(1)
                        .filter(|n| *n <= MAX_SEQ)
                        .ok_or("invalid_argument")?;
                    if !decision {
                        self.next_ms = time
                            .checked_add(8000)
                            .filter(|n| *n <= MAX_SEQ)
                            .ok_or("invalid_argument")?;
                    }
                    return Ok(
                        json!({"status":"accepted","ticket":self.serial,"deadlineMs":self.deadline,"nextMs":self.next_ms}),
                    );
                }
            }
            Some("finish") => {
                if self.deadline == 0 || v["ticket"].as_u64() != Some(self.serial) {
                    "stale"
                } else {
                    let deadline = std::mem::take(&mut self.deadline);
                    if !active {
                        "inactive"
                    } else if now()? >= deadline {
                        "expired"
                    } else {
                        "accepted"
                    }
                }
            }
            Some("cancel") => {
                self.deadline = 0;
                self.disarm();
                "accepted"
            }
            Some("publish") => {
                let pending = self.pilot.take();
                self.disarm();
                if let Some(p) = Publication::parse(
                    &v["snapshot"],
                    v["strict"] == true,
                    self.publication.as_ref(),
                ) {
                    let time = clock();
                    self.pilot = pending
                        .filter(|m| {
                            !m.deciding
                                && p.armed
                                && p.seq == m.expected
                                && time < m.deadline
                                && self
                                    .publication
                                    .as_ref()
                                    .is_some_and(|prev| prev.actions == p.actions)
                        })
                        .map(|m| Move {
                            deciding: true,
                            deadline: time.saturating_add(30000),
                            ..m
                        });
                    let result = json!({"status":"accepted","fields":p.fields,
                        "decision":self.pilot.is_some(),"timeoutMs":30000, "delayMs":1200});
                    self.publication = Some(p);
                    return Ok(result);
                }
                "invalid"
            }
            Some("resume") => {
                self.disarm();
                "accepted"
            }
            Some("consume") => {
                if !active {
                    self.disarm();
                    "inactive"
                } else if let Some(p) = self.publication.as_mut()
                    && p.armed
                    && p.paused
                    && v["seq"].as_u64() == Some(p.seq)
                    && p.actions
                        .as_array()
                        .is_some_and(|a| a.iter().any(|opt| opt["id"] == v["id"]))
                {
                    p.committed = true;
                    p.armed = false;
                    "accepted"
                } else {
                    "invalid"
                }
            }
            _ => return Err("invalid_operation"),
        };
        Ok(json!({"status":status}))
    }
}

pub(super) fn step(v: &Value) -> Result<Value> {
    let mut session = match &v["state"] {
        Value::Null => GameSession::default(),
        value if value.as_object().is_some_and(|m| m.is_empty()) => GameSession::default(),
        value => serde_json::from_value(value.clone()).map_err(|_| "invalid_session")?,
    };
    let mut reply = session.transition(v)?;
    reply["state"] = json!(session);
    Ok(reply)
}
