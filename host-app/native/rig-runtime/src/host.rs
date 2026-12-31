//! Stateless host policy. No task scope, network, credentials cache or disk access.
//! Only fixed error codes are allowed across this boundary.
use serde_json::{Value, json};
type Result<T> = std::result::Result<T, &'static str>;
fn string(value: &Value) -> Result<&str> {
    value.as_str().ok_or("invalid")
}
fn grant_request(v: &Value) -> Result<Value> {
    if v["action"] == "read" {
        return Ok(json!({"path":"auth/grants","method":"GET","query":""}));
    }
    let id = string(&v["appId"])?;
    if v["action"] != "revoke" || !uuid(id) || id.bytes().any(|c| c.is_ascii_uppercase()) {
        return Err("invalid");
    }
    let query = match string(&v["permission"])? {
        "auth_base" => String::new(),
        scope @ ("auth_user" | "auth_phone" | "auth_email" | "auth_union") => {
            format!("scope={scope}")
        }
        _ => return Err("invalid"),
    };
    Ok(json!({"path":format!("auth/grants/{id}"),"method":"DELETE","query":query}))
}
fn uuid(s: &str) -> bool {
    s.len() == 36
        && s.bytes().enumerate().all(|(i, b)| {
            if matches!(i, 8 | 13 | 18 | 23) {
                b == b'-'
            } else {
                b.is_ascii_hexdigit()
            }
        })
}
fn token(v: &Value) -> Result<&str> {
    let s = string(v)?;
    if (1..=16384).contains(&s.len())
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"-_.~+/=".contains(&b))
    {
        Ok(s)
    } else {
        Err("invalid")
    }
}
fn grant(v: &Value) -> Result<Value> {
    let action = string(&v["action"])?;
    let (path, body) = match action {
        "refresh_token" => (
            "token?grant_type=refresh_token",
            json!({"refresh_token":token(&v["refresh_token"])?}),
        ),
        "id_token" => (
            "token?grant_type=id_token",
            json!({"provider":"google","id_token":token(&v["id_token"])?,"nonce":token(&v["nonce"])?}),
        ),
        "password" | "signup" | "recover" => {
            let email = string(&v["email"])?.trim();
            if !email.contains('@') || email.len() > 320 || email.chars().any(char::is_control) {
                return Err("invalid");
            }
            let mut body = json!({"email":email});
            if action != "recover" {
                let password = string(&v["password"])?;
                if !(1..=4096).contains(&password.encode_utf16().count()) {
                    return Err("invalid");
                }
                body["password"] = json!(password);
            }
            (
                if action == "password" {
                    "token?grant_type=password"
                } else {
                    action
                },
                body,
            )
        }
        _ => return Err("invalid"),
    };
    Ok(json!({"path":format!("auth/v1/{path}"),"body":body}))
}
fn label(v: &Value) -> Option<&str> {
    v.as_str().map(str::trim).filter(|s| !s.is_empty())
}
fn profile(user: &Value, prev: &Value) -> Result<Value> {
    let old = prev["id"].as_str();
    let id = match user.get("id") {
        Some(value) => string(value)?,
        None => old.ok_or("invalid")?,
    };
    if !uuid(id) || old.is_some_and(|s| !s.eq_ignore_ascii_case(id)) {
        return Err("invalid");
    }
    let email = label(&user["email"])
        .or_else(|| label(&prev["email"]))
        .unwrap_or("");
    let name = ["full_name", "name", "display_name", "preferred_username"]
        .iter()
        .find_map(|key| label(&user["user_metadata"][*key]))
        .or_else(|| label(&prev["name"]))
        .unwrap_or(if email.is_empty() { "PHub" } else { email });
    Ok(
        json!({"id":old.unwrap_or(id),"email":email,"name":name.chars().take(128).collect::<String>()}),
    )
}
fn seconds(v: &Value) -> Result<i64> {
    v.as_i64().filter(|t| *t >= 0).ok_or("invalid")
}
fn session(v: &Value) -> Result<Value> {
    let raw = &v["response"];
    let mut out = profile(&raw["user"], &v["previous"])?;
    let now = seconds(&v["now"])?;
    let expiry = if let Some(at) = raw.get("expires_at") {
        seconds(at)?
    } else {
        let life = raw
            .get("expires_in")
            .map(seconds)
            .transpose()?
            .unwrap_or(3600);
        now.checked_add(life).ok_or("invalid")?
    };
    if expiry <= now || expiry - now > 365 * 86400 {
        return Err("invalid");
    }
    out["expiry"] = json!(expiry);
    out["access"] = json!(token(&raw["access_token"])?);
    out["refresh"] = json!(token(&raw["refresh_token"])?);
    Ok(out)
}
// A platform can verify its local file, but only an exact revision may stand
// in for a public offer. Private offers always need a new owner authorization.
fn copy(v: &Value) -> Result<Value> {
    let exact = |local: &str, wanted: &str| label(&v[wanted]).is_some() && v[local] == v[wanted];
    market_plan(
        &json!({"phase":"inventory","supported":true,"valid":v["valid"]==true,
        "exists":true,"private":v["private"]==true,
        "updated":!(exact("key","wantedKey") && exact("digest","wantedDigest"))}),
    )
}

// Platforms check signatures, own launch leases and perform the atomic rename.
// A verified replacement can run without matching the offer on the shelf.
fn market_plan(v: &Value) -> Result<Value> {
    let flag = |key: &str| v[key].as_bool().ok_or("invalid");
    match string(&v["phase"])? {
        "inventory" => {
            let supported = flag("supported")?;
            let exists = flag("exists")?;
            let valid = flag("valid")?;
            let launch = supported && exists && valid && v["private"] != true;
            let updated = v["updated"] == true;
            Ok(
                json!({"launch":launch, "installed":launch && !updated, "available":supported,
                "broken":exists && !valid, "source":if launch && updated {"replacement"}
                else if launch {"verified"} else if supported && !exists && v["bundled"]==true && v["private"]!=true {"bundle"} else {"deny"}}),
            )
        }
        "publish" => {
            let next = if !flag("owner")? {
                "account_changed"
            } else if !flag("latest")? {
                "cancelled"
            } else if flag("busy")? {
                "busy"
            } else {
                match string(&v["action"])? {
                    "download" if flag("verified")? => "replace",
                    "download" => "failed",
                    "remove" => "remove",
                    _ => return Err("invalid"),
                }
            };
            Ok(json!({"next":next, "invalidate":matches!(next,"remove"|"replace")}))
        }
        _ => Err("invalid"),
    }
}

// The native verifier supplies a receipt, never a URL or path selected by the UI.
// Compare inside the storage lock, preserving unrelated records byte-for-value.
fn download_commit(v: &Value) -> Result<Value> {
    let previous = &v["expected"];
    let new = &v["record"];
    let target = if new.is_null() { previous } else { new };
    let app = string(&target["appId"])?;
    if app.is_empty() || (!previous.is_null() && previous["appId"] != app) {
        return Err("invalid");
    }
    let mut rows = v["index"]["downloads"].as_array().ok_or("invalid")?.clone();
    let mut seen = std::collections::HashSet::new();
    let mut replaced = false;
    for row in &rows {
        let id = string(&row["appId"])?;
        if !seen.insert(id) {
            return Err("invalid");
        }
        if id == app {
            if previous.is_null()
                || [
                    "releaseId",
                    "buildId",
                    "manifestSha256",
                    "directory",
                    "verifiedAt",
                ]
                .iter()
                .any(|k| row[*k] != previous[*k])
            {
                return Err("stale_entry");
            }
            replaced = true;
        }
    }
    if replaced == previous.is_null() {
        return Err("stale_entry");
    }
    rows.retain(|row| row["appId"] != app);
    if !new.is_null() {
        for key in ["releaseId", "buildId", "directory"] {
            if string(&new[key])?.is_empty() {
                return Err("invalid");
            }
        }
        seconds(&new["verifiedAt"])?;
        rows.push(new.clone());
    }
    rows.sort_by_key(|row| std::cmp::Reverse(row["verifiedAt"].as_u64().unwrap_or_default()));
    Ok(json!({"index":{"version":1,"downloads":rows}}))
}

fn market_request(v: &Value) -> Result<Value> {
    let owner = v["private"].as_bool().ok_or("invalid")?;
    let mut path = if owner {
        "/api/host/market/private?limit=50"
    } else {
        "/api/host/market?limit=50"
    }
    .to_owned();
    if !v["cursor"].is_null() {
        catalog(&json!({"private":owner,"visited":[],"count":0,"next":v["cursor"]}))?;
        let encoded = url::form_urlencoded::byte_serialize(string(&v["cursor"])?.as_bytes())
            .collect::<String>()
            .replace('+', "%20");
        path.push_str(if owner { "&after=" } else { "&cursor=" });
        path.push_str(&encoded);
    }
    Ok(json!({"path":path}))
}

fn market_items(v: &Value) -> Result<Value> {
    let apps = v["apps"]
        .as_array()
        .filter(|rows| rows.len() <= 50)
        .ok_or("invalid")?;
    let rows = apps
        .iter()
        .filter_map(|item| {
            let mut row = item.as_object()?.clone();
            for key in ["id", "releaseId", "buildId"] {
                if !uuid(item[key].as_str()?) {
                    return None;
                }
            }
            for (key, limit) in [("name", 128), ("description", 1024)] {
                let value = item[key].as_str().unwrap_or("").trim();
                if value.contains('\0') || (key == "name" && value.is_empty()) {
                    return None;
                }
                row.insert(
                    key.into(),
                    json!(value.chars().take(limit).collect::<String>()),
                );
            }
            // An owner credential is a property of the selected endpoint, never of an item.
            row.remove("private");
            Some(row)
        })
        .collect::<Vec<_>>();
    Ok(json!({"apps":rows}))
}

fn catalog(v: &Value) -> Result<Value> {
    let visited = v["visited"].as_array().ok_or("invalid")?;
    if visited.len() >= 100 || seconds(&v["count"])? > 50 {
        return Err("invalid");
    }
    if v["next"].is_null() {
        return Ok(json!({"cursor":null}));
    }
    let cursor = string(&v["next"])?;
    if visited.len() >= 99
        || visited.contains(&v["next"])
        || (v["private"] == true
            && visited.iter().any(|s| {
                s.as_str()
                    .is_some_and(|old| old.eq_ignore_ascii_case(cursor))
            }))
        || cursor.trim().is_empty()
        || cursor.len() > 512
        || cursor.chars().any(char::is_control)
        || (v["private"] == true && !uuid(cursor))
    {
        return Err("invalid");
    }
    Ok(json!({"cursor":cursor}))
}
fn caption(event: &Value) -> Option<&str> {
    ["summary", "line", "label", "text"]
        .iter()
        .find_map(|key| label(&event[*key]))
}

// Android stores per-turn arrays of public events. Never stringify unrecognized fields.
fn public_archive(v: &Value) -> Result<Value> {
    let mut lines = Vec::new();
    let mut evidence = Vec::new();
    for (i, turn) in v["events"].as_array().ok_or("invalid")?.iter().enumerate() {
        let events = turn.as_array().ok_or("invalid")?;
        if events.iter().any(|event| event["highlight"] == true) {
            evidence.push(i)
        }
        let line = events
            .iter()
            .filter_map(caption)
            .collect::<Vec<_>>()
            .join("\n");
        lines.push(if line.is_empty() {
            format!("第 {} 步", i + 1)
        } else {
            line
        });
    }
    replay(
        &json!({"turns":lines,"evidence":evidence,"step":v["step"],"full":v["full"],
        "result":caption(&v["outcome"]).unwrap_or("已完成")}),
    )
}
// A local checkpoint never carries permission to run a remote stage.
// Job identity is allocated here, never supplied by the view or a worker.
// Inputs describe the verified capabilities of the selected local hooks.
// Reuse must be explicit: a missing prior track never silently starts AI work.
fn video_dependencies(v: &Value) -> Result<Value> {
    let flag = |name: &str| v[name].as_bool().ok_or("invalid");
    let sound = flag("sound")?;
    let reuse = flag("reuse")?;
    let audio = flag("audio")?;
    let notes = flag("notes")?;
    let prepare = flag("prepare")?;
    if reuse && (sound || !audio) {
        return Err("invalid");
    }
    let analyze = sound || (audio && !reuse);
    let input = if reuse {
        "cached"
    } else if analyze {
        "analyze"
    } else {
        "none"
    };
    Ok(json!({"input":input,"sound":analyze,"requireNotes":notes && !prepare}))
}

// One media-time clock for downloaded playback. The host advances next only
// after obtaining evidence and starting the turn. An explicit seek clears state.
fn watch_clock(v: &Value) -> Result<Value> {
    let ms = seconds(&v["ms"])?;
    if ms > 86_400_000 {
        return Err("invalid");
    }
    let duration = seconds(&v["duration"])?;
    let reset = v["last"].as_i64().is_some_and(|last| ms < last);
    let due = (reset || ms >= seconds(&v["next"])?)
        && (duration == 0 || duration.saturating_sub(ms) > 3000);
    let fresh = !reset
        && v["requested"]
            .as_i64()
            .is_some_and(|at| at >= 0 && ms >= at && ms - at <= 12_000);
    let history = watch_history(v, reset, fresh)?;
    Ok(json!({"reset":reset,"due":due,"fresh":fresh,"next":ms+30_000,"history":history}))
}

fn watch_history(v: &Value, reset: bool, fresh: bool) -> Result<Vec<String>> {
    let mut history = Vec::new();
    if !reset {
        if let Some(rows) = v["history"].as_array() {
            for row in &rows[rows.len().saturating_sub(4)..] {
                history.push(string(row)?.chars().take(100).collect::<String>());
            }
        }
        if let Some(reply) = v["reply"]
            .as_str()
            .filter(|s| !s.trim().is_empty() && fresh)
        {
            history.push(reply.chars().take(100).collect());
        }
        if history.len() > 4 {
            history.remove(0);
        }
    }
    Ok(history)
}

fn video_begin(v: &Value) -> Result<Value> {
    let flag = |name: &str| v[name].as_bool().ok_or("invalid");
    let prepare = flag("prepare")?;
    let analyze = flag("analyze")?;
    let resume = flag("resume")?;
    if string(&v["id"])?.trim().is_empty()
        || v.get("jobId").is_some()
        || (!prepare && !analyze)
        || flag("mailbox")? != prepare
        || (prepare && resume)
    {
        return Err("invalid");
    }
    if flag("busy")? {
        return Ok(json!({"busy":true}));
    }
    Ok(json!({"jobId":crate::tasks::token()?,"resume":resume,"busy":false}))
}

fn video_job(v: &Value) -> Result<Value> {
    let key = string(&v["id"])?;
    let job = string(&v["job"])?;
    let exact = !job.is_empty() && v["jobId"] == job;
    let legacy = v["unified"] == false && (v["jobId"].is_null() || exact);
    let allow = v["active"] == true
        && !key.is_empty()
        && v["current"] == key
        && match string(&v["action"])? {
            "cancel" | "progress" => exact,
            "cancelPrep" => legacy && v["stage"] == "prepare",
            "cancelAnalysis" => legacy && v["stage"] == "analysis",
            _ => false,
        };
    Ok(json!({"allow":allow}))
}

fn replay_action(v: &Value) -> Result<Value> {
    let action = string(&v["action"])?;
    let finished = v["finished"].as_bool().ok_or("invalid")?;
    let hidden = v["hidden"] == true;
    let next = match action {
        "hide" if !hidden => "hide",
        "restore" if hidden => "restore",
        "resume" if !hidden && !finished => "resume",
        "replay" if !hidden && finished => "full",
        "read" | "saveMemory" if finished => "page",
        "delete" if finished => "delete",
        _ => return Err("stale_entry"),
    };
    Ok(json!({"next":next,"dropMemory":next=="delete" && v["also"]==true}))
}

fn replay(v: &Value) -> Result<Value> {
    if v.get("events").is_some() {
        return public_archive(v);
    }

    let turns = v["turns"].as_array().ok_or("invalid")?;
    let result = string(&v["result"])?;
    let count = turns.len();
    if count > 16384 || !turns.iter().all(Value::is_string) {
        return Err("invalid");
    }
    if v["full"] == true {
        use std::fmt::Write;
        let mut text = String::new();
        for (i, line) in turns.iter().enumerate() {
            writeln!(&mut text, "第 {} 步\n{}", i + 1, string(line)?).map_err(|_| "invalid")?;
        }
        text.push_str(result);
        return Ok(json!({"text":text}));
    }
    let step = v["step"].as_i64().unwrap_or(0).clamp(0, count as i64) as usize;
    let evidence: std::collections::BTreeSet<_> = v["evidence"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_u64)
        .filter(|&i| i < count as u64)
        .collect();
    let text = turns.get(step).and_then(Value::as_str).unwrap_or(result);
    Ok(json!({"text":text,"step":step,"count":count,"evidence":evidence}))
}
fn auth_status(status: i64) -> &'static str {
    match status {
        200..=299 => "ok",
        400 | 401 | 403 | 422 => "unauthorized",
        429 => "rate_limited",
        _ => "failed",
    }
}

fn expired(v: &Value, rejected: bool) -> Result<bool> {
    Ok(
        seconds(&v["expiry"])? <= seconds(&v["now"])?.saturating_add(60)
            || (rejected && v["rotated"] != true),
    )
}

/// The transport owns cancellation, the per-owner lock and the secure store.
/// Advancing the flow never needs bearer tokens, passwords or response bodies.
fn session_step(v: &Value) -> Result<Value> {
    if v["stale"] == true
        || (v.get("expected").is_some()
            && (string(&v["expected"])?.is_empty() || v["current"] != v["expected"]))
    {
        return Ok(json!({"next":"cancel","code":"account_changed"}));
    }
    // A second request must join a forced (401) refresh even when the cached
    // token still looks fresh. A late writer can only reuse the winner.
    if v["phase"] == "commit"
        || (v["phase"] == "exchange" && v["grant"] == "refresh_token" && v["rotated"] == true)
    {
        return Ok(json!({"next":if v["rotated"]==true {"use"} else {"accept"}}));
    }
    if v["phase"] == "read" {
        return Ok(json!({"next":if v["inflight"]==true {"join"}
            else if expired(v,v["rejected"]==true)? {"refresh"} else {"use"}}));
    }
    let status = seconds(&v["status"])?;
    let code = auth_status(status);
    let next = match string(&v["phase"])? {
        "authorized" => match (status, seconds(&v["attempt"])?) {
            (401, 0) => "refresh",
            (200..=299, _) => "accept",
            _ => "fail",
        },
        "exchange" => match (string(&v["grant"])?, code) {
            ("signup" | "recover", "ok") => "discard",
            ("refresh_token" | "password" | "id_token", "ok") => "persist",
            ("refresh_token", "unauthorized") => "clear",
            ("refresh_token" | "password" | "id_token" | "signup" | "recover", _) => "fail",
            _ => return Err("invalid"),
        },
        _ => return Err("invalid"),
    };
    Ok(json!({"next":next,"code":code}))
}

pub fn run(v: &Value) -> Result<Value> {
    match string(&v["op"])? {
        "chatCatalog" => Ok(super::provider::catalog_query()),
        "chatChoice" => super::provider::choice_plan(v),
        "cloudCredentials" => super::provider::credentials(v),
        "chatModels" => super::provider::models(v),
        "localChoice" => super::provider::local_choice(v),
        "modelAccess" => super::provider::access(v),
        "roleSave" => {
            // An empty override means reset. Reject unnormalised whitespace
            // on a local record that has no catalog default to restore.
            if v["original"].as_str().unwrap_or("").is_empty()
                && v["prompt"]
                    .as_str()
                    .is_some_and(|s| !s.is_empty() && s.trim().is_empty())
            {
                return Err("invalid");
            }
            super::role_context::edit(v)
        }
        "roleRemove" => {
            let id = string(&v["id"])?;
            let reset = v["reset"].as_bool().ok_or("invalid")?;
            if id.is_empty() || id.contains('\0') {
                return Err("invalid");
            }
            Ok(json!({"retain":!reset && !id.starts_with("local:")}))
        }
        "roleAssets" => super::role_context::assets(v),
        "roleInstall" => super::role_context::install(v),
        "memoryCommit" => super::role_context::memory_commit(v),
        "grant" => grant(v),
        "session" => session(v),
        "profile" => profile(&v["user"], &v["previous"]),
        "sessionStep" => session_step(v),
        "authStatus" => Ok(json!({"code":auth_status(seconds(&v["status"])?) })),
        "refresh" => Ok(json!({"refresh":expired(v,v["force"]==true)?})),
        "copy" => copy(v),
        "marketPlan" => market_plan(v),
        "downloadCommit" => download_commit(v),
        "grantRequest" => grant_request(v),
        "marketRequest" => market_request(v),
        "marketItems" => market_items(v),
        "catalog" => catalog(v),
        "servicePlan" => crate::service_release::plan(v),
        "serviceRelease" => Ok(crate::service_release::release(v)),
        "videoJournal" => Ok(json!({"journal":crate::video_resume::journal(v)})),
        "videoSamples" => Ok(json!({"resume":crate::video_resume::samples(v).unwrap_or(false)})),
        "videoRestore" => Ok(json!({"plan":crate::video_resume::restore(v)})),
        "videoAdvance" => crate::video_resume::advance(v),
        "videoBegin" => video_begin(v),
        "videoDependencies" => video_dependencies(v),
        "watchClock" => watch_clock(v),
        "watchHistory" => Ok(json!({"history":watch_history(v,false,true)?})),
        "videoJob" => video_job(v),
        "replayMemory" => super::role_context::replay_memory(v),
        "replayAction" => replay_action(v),
        "replay" => replay(v),
        _ => Err("invalid"),
    }
}
