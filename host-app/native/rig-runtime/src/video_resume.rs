//! Decode both on-disk formats into the same local-only plan. File identity and
//! codec duration are checked by the adapter under its media reader lock.
use serde::Deserialize;
use serde_json::{Value, json};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Plan {
    sound: bool,
    plugins: Vec<String>,
    #[serde(default)]
    reuse_audio: bool,
}
fn digest(id: &str) -> bool {
    id.len() == 64 && id.bytes().all(|b| matches!(b,b'0'..=b'9'|b'a'..=b'f'))
}

fn decode(value: &Value) -> Option<Value> {
    let mut plan = if let Some(raw) = value.as_str() {
        if raw.len() > 2113 || raw.len() % 64 != 1 || !raw.is_ascii() {
            return None;
        }
        let sound = match raw.as_bytes()[0] {
            b'0' => false,
            b'1' => true,
            _ => return None,
        };
        let plugins: Vec<_> = (1..raw.len())
            .step_by(64)
            .map(|i| raw[i..i + 64].to_owned())
            .collect();
        if plugins.windows(2).any(|p| p[0] >= p[1]) {
            return None;
        }
        Plan {
            sound,
            plugins,
            reuse_audio: false,
        }
    } else {
        serde_json::from_value::<Plan>(value.clone()).ok()?
    };
    plan.plugins.sort_unstable();
    if plan.plugins.len() > 33
        || (!plan.sound && plan.plugins.is_empty())
        || (plan.sound && plan.reuse_audio)
        || plan.plugins.windows(2).any(|p| p[0] == p[1])
        || plan.plugins.iter().any(|id| !digest(id))
    {
        return None;
    }
    let mut out = json!({"sound":plan.sound,"plugins":plan.plugins});
    if plan.reuse_audio {
        out["reuseAudio"] = json!(true)
    }
    Some(out)
}

pub(crate) fn restore(input: &Value) -> Option<Value> {
    let plan = decode(&input["saved"])?;
    if let Some(request) = input.get("requested") {
        if plan != decode(request)? {
            return None;
        }
    }
    if input.get("catalog").is_some() {
        let mut facts = input.clone();
        facts["journal"] = plan;
        facts["deriveAudio"] = Value::Bool(input["saved"].is_string());
        return crate::video::checkpoint(&facts);
    }
    Some(plan)
}

// Flat stores can commit individual tracks. Keep the audio dependency only
// while a remaining plugin needs it. A failed track stays in the journal.
pub(crate) fn advance(input: &Value) -> Result<Value, &'static str> {
    let plan = decode(&input["saved"]).ok_or("invalid")?;
    let id = input["id"].as_str().ok_or("invalid")?;
    let sound = plan["sound"] == true;
    let ready = input["ready"].as_bool().ok_or("invalid")?;
    let plugins = plan["plugins"].as_array().ok_or("invalid")?;
    if (ready && !sound)
        || !(if id == "builtin.audio" {
            sound
        } else {
            plugins.contains(&input["id"])
        })
    {
        return Err("invalid");
    }
    let remaining: Vec<_> = plugins.iter().filter(|item| *item != id).collect();
    let audio = input["audio"].as_array().ok_or("invalid")?;
    let depends = remaining.iter().any(|item| audio.contains(item));
    let scored = ready || id == "builtin.audio";
    let retain = if scored { depends } else { sound };
    let mut next = json!({"sound":retain,"plugins":remaining});
    if plan["reuseAudio"] == true && depends {
        next["reuseAudio"] = json!(true)
    }
    if remaining.is_empty() && !retain {
        next = Value::Null
    }
    Ok(json!({"plan":next,"ready":scored && retain}))
}

// Decode the flat journal without accepting any persisted model or endpoint.
pub(crate) fn journal(input: &Value) -> Option<Value> {
    let mut plan = input["saved"].clone();
    let fields = plan.as_object_mut()?;
    let stamp = fields.remove("stamp")?;
    let ready = fields.remove("audioReady")?.as_bool()?;
    if !digest(stamp.as_str()?) || stamp != input["stamp"] {
        return None;
    }
    let mut restored = decode(&plan)?;
    if ready && (restored["sound"] != true || restored["plugins"].as_array()?.is_empty()) {
        return None;
    }
    restored["audioReady"] = json!(ready);
    Some(restored)
}

// The source key binds the script, media, sampling interval and permitted
// inputs. Only complete 16-sample checkpoints may seed a resumed worker.
pub(crate) fn samples(input: &Value) -> Option<bool> {
    let track = &input["track"];
    let values = track["values"].as_array()?;
    let count = input["count"].as_u64()?;
    Some(
        digest(input["key"].as_str()?)
            && track["source"]["checkpoint"] == input["key"]
            && track["id"] == input["id"].as_str()?
            && track["kind"] == input["kind"].as_str()?
            && (1..=10000).contains(&values.len())
            && values.len() as u64 <= count
            && values.len() % 16 == 0
            && values
                .iter()
                .all(|v| v.as_f64().is_some_and(|n| (0.0..=1.0).contains(&n)))
            && track["labels"].as_object()?.iter().all(|(k, v)| {
                v.is_string()
                    && k.parse::<usize>()
                        .is_ok_and(|i| i < values.len() && i.to_string() == *k)
            }),
    )
}
