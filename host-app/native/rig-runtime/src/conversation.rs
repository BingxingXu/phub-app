//! Private Flutter FFI. This ABI is never registered as a Rig tool or exposed
//! to mini-apps. Legacy archives remain in their original stores.
use rusqlite::{Connection, Result, TransactionBehavior, params};
use serde_json::{Value, json};
use std::{
    ffi::{CString, c_char},
    path::Path,
    time::Duration,
};

fn required<'a>(v: &'a Value, key: &str) -> Result<&'a str> {
    v[key]
        .as_str()
        .filter(|s| !s.is_empty() && !s.contains('\0'))
        .ok_or(rusqlite::Error::InvalidQuery)
}

fn run(v: &Value) -> Result<Value> {
    let op = required(v, "op")?;
    if op == "servicePlan" {
        return Ok(super::service_release::plan(v).unwrap_or_else(|code| json!({"error":code})));
    }
    if op == "serviceSnapshot" {
        return Ok(super::service_release::snapshot(v));
    }
    if op == "serviceRelease" {
        return Ok(super::service_release::release(v));
    }
    if op == "videoCheckpoint" {
        return Ok(super::video::checkpoint(v).unwrap_or(Value::Null));
    }
    if op == "counter" {
        return Ok(counter(v).unwrap_or_else(|code| json!({"error":code})));
    }
    if op == "roleMemory" {
        return Ok(super::role_context::memory(v).unwrap_or_else(|| json!({"error":"invalid"})));
    }
    if op == "roleEdit" {
        return Ok(super::role_context::edit(v).unwrap_or_else(|error| json!({"error":error})));
    }
    if op == "context" {
        return Ok(super::role_context::chat(v).unwrap_or_else(|error| json!({"error":error})));
    }
    if op == "search" {
        return Ok(match super::search::query(v) {
            None => Value::Null,
            Some(q) if v.get("reply").is_none() => json!(q),
            Some(q) => super::search::format_results(v, &q, v.get("reply")),
        });
    }
    let path = Path::new(required(v, "directory")?);
    if !path.is_absolute() {
        return Err(rusqlite::Error::InvalidPath(path.into()));
    }
    let owner = required(v, "owner")?;
    let mut db = Connection::open(path.join("role-chat-v1.sqlite3"))?;
    db.busy_timeout(Duration::from_secs(3))?;
    db.execute_batch("PRAGMA secure_delete=ON;
        CREATE TABLE IF NOT EXISTS turns(
        id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL, role TEXT NOT NULL,
        thread TEXT NOT NULL, question TEXT NOT NULL, answer TEXT NOT NULL, updated INTEGER NOT NULL,
        media TEXT, wav TEXT, duration INTEGER NOT NULL, steps TEXT NOT NULL);
        CREATE INDEX IF NOT EXISTS by_chat ON turns(owner,role,thread,id);")?;
    if op == "list" {
        let mut st=db.prepare("SELECT id,role,thread,substr(answer,1,256),updated FROM turns WHERE id IN
        (SELECT max(id) FROM turns WHERE owner=? GROUP BY role,thread) ORDER BY updated DESC,id DESC")?;
        let rows=st.query_map([owner], |r|Ok(json!({"id":r.get::<_,i64>(0)?,"role":r.get::<_,String>(1)?,
            "thread":r.get::<_,String>(2)?,"text":r.get::<_,String>(3)?,"updatedAt":r.get::<_,i64>(4)?})))?;
        return Ok(Value::Array(rows.collect::<Result<_>>()?));
    }
    let role = required(v, "role")?;
    let thread = v["thread"].as_str().unwrap_or("");
    let key = params![owner, role, thread];
    if op == "read" {
        let n = v["limit"].as_i64().unwrap_or(50).clamp(1, 200);
        let mut st = db.prepare(
            "SELECT id,question,answer,media IS NOT NULL,wav IS NOT NULL,duration,steps
          FROM turns WHERE owner=? AND role=? AND thread=? ORDER BY id DESC LIMIT ?",
        )?;
        let mut rows = st.query(params![owner, role, thread, (n + 1) / 2])?;
        let mut lines = vec![];
        let mut latest = 0;
        while let Some(r) = rows.next()? {
            let id: i64 = r.get(0)?;
            latest = latest.max(id);
            let mut user =
                json!({"role":"user","text":r.get::<_,String>(1)?,"durationMs":r.get::<_,i64>(5)?});
            if r.get::<_, bool>(3)? {
                user["image"] = json!(format!("rig:{id}"));
            }
            if r.get::<_, bool>(4)? {
                user["recording"] = json!(format!("rig:{id}"));
            }
            lines.push(json!({"role":"assistant","text":r.get::<_,String>(2)?,"steps":r.get::<_,String>(6)?}));
            lines.push(user);
        }
        lines.truncate(n as usize);
        lines.reverse();
        return Ok(json!({"id":latest,"rows":lines}));
    }
    if op == "image" || op == "recording" {
        let idx = usize::from(op == "recording");
        return db.query_row(
            "SELECT media,wav FROM turns WHERE owner=? AND role=? AND thread=? AND id=?",
            params![owner, role, thread, v["id"].as_i64()],
            |r| Ok(json!(r.get::<_, String>(idx)?)),
        );
    }
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let latest: i64 = tx.query_row(
        "SELECT coalesce(max(id),0) FROM turns WHERE owner=? AND role=? AND thread=?",
        key,
        |r| r.get(0),
    )?;
    if v["id"].as_i64() != Some(latest) {
        return Ok(json!({"conflict":true}));
    }
    let mut id = latest;
    match op {
        "append" => {
            let question = required(v, "question")?;
            let answer = required(v, "answer")?;
            if question.chars().count() > 2000
                || answer.len() > 512 * 1024
                || answer.trim().is_empty()
            {
                return Err(rusqlite::Error::InvalidQuery);
            }
            tx.execute("INSERT INTO turns(owner,role,thread,question,answer,updated,media,wav,duration,steps)
             VALUES(?,?,?,?,?,?,?,?,?,?)",params![owner,role,thread,question,answer,v["updatedAt"].as_i64(),
             v["media"].as_str(),v["wav"].as_str(),v["durationMs"].as_i64().unwrap_or(0),v["steps"].to_string()])?;
            id = tx.last_insert_rowid();
        }
        "clear" => {
            tx.execute(
                "DELETE FROM turns WHERE owner=? AND role=? AND thread=?",
                key,
            )?;
        }
        "move" => {
            let dest = required(v, "destination")?;
            let handle = required(v, "handle")?;
            if tx.query_row(
                "SELECT EXISTS(SELECT 1 FROM turns WHERE owner=? AND role=? AND thread=?)",
                params![owner, dest, handle],
                |row| row.get::<_, bool>(0),
            )? {
                return Ok(json!({"conflict":true}));
            }
            tx.execute(
                "UPDATE turns SET role=?,thread=? WHERE owner=? AND role=? AND thread=?",
                params![dest, handle, owner, role, thread],
            )?;
        }
        _ => return Err(rusqlite::Error::InvalidQuery),
    }
    tx.commit()?;
    Ok(json!({"id":id}))
}

/// # Safety
/// Input is a readable UTF-8 JSON buffer for this call. The caller releases
/// the returned NUL-terminated buffer once using phub_chat_free.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_chat_data(data: *const u8, len: usize) -> *mut c_char {
    if data.is_null() || len > 24 * 1024 * 1024 {
        return std::ptr::null_mut();
    }
    std::panic::catch_unwind(|| {
        let input = unsafe { std::slice::from_raw_parts(data, len) };
        let result = run(&serde_json::from_slice(input).ok()?).ok()?;
        Some(
            CString::new(serde_json::to_vec(&result).ok()?)
                .ok()?
                .into_raw(),
        )
    })
    .ok()
    .flatten()
    .unwrap_or(std::ptr::null_mut())
}

/// # Safety
/// Pointer is owned by the caller and was returned by phub_chat_data.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_chat_free(p: *mut c_char) {
    if !p.is_null() {
        drop(unsafe { CString::from_raw(p) });
    }
}

/// Only trusted host metadata is accepted here. The score tool cannot supply
/// a template, select a worker, or substitute another worker's receipt.
fn counter(v: &Value) -> std::result::Result<Value, &'static str> {
    let text = v["text"].as_str().ok_or("invalid")?.trim();
    let rows = v["services"].as_array().ok_or("invalid")?;
    let exact = rows.iter().find(|s| s["command"] == text);
    let Some(row) = exact else {
        if text.eq_ignore_ascii_case("/score")
            || rows.iter().any(|s| {
                s["command"]
                    .as_str()
                    .is_some_and(|c| c.eq_ignore_ascii_case(text))
            })
        {
            return Err("unavailable");
        }
        return Ok(Value::Null);
    };
    if v["attachment"] != false {
        return Err("invalid");
    }
    if v["engine"] != "local" || v["role"] != "phub.builtin.xiaopi" {
        return Err("score_local_only");
    }
    let id = row["id"]
        .as_str()
        .filter(|s| !s.is_empty())
        .ok_or("invalid")?;
    if v["serviceId"] != id
        || v["reading"] != true
        || v["session"].as_str().is_none_or(str::is_empty)
    {
        return Err("score_grant_required");
    }
    if let Some(receipt) = v.get("receipt") {
        let value = receipt["value"].as_i64().ok_or("failed")?;
        let min = row["minimum"].as_i64().ok_or("failed")?;
        let max = row["maximum"].as_i64().ok_or("failed")?;
        let answer = value.to_string();
        let template = row["reply"]
            .as_str()
            .filter(|s| s.matches("{0}").count() == 1)
            .ok_or("failed")?;
        if !(min..=max).contains(&value) || receipt["answer"] != answer {
            return Err("failed");
        }
        return Ok(json!({"text":template.replace("{0}",&answer),"temporary":true}));
    }
    Ok(json!({"serviceId":id,"session":v["session"]}))
}
