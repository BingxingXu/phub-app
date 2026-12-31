//! Shared model protocol. Access tokens, proxies, sockets and cancellation
//! stay with the caller. No model-controlled field can select an endpoint.
use serde_json::{Value, json};

type Result<T> = std::result::Result<T, &'static str>;
const REPLY_LIMIT: usize = 2 << 20;

pub(super) fn route(name: &str) -> Result<&str> {
    match name {
        "cloud" | "custom" | "local" => Ok(name),
        _ => Err("invalid_provider"),
    }
}
fn request(v: &Value) -> Result<Value> {
    let kind = route(v["route"].as_str().unwrap_or(""))?;
    if kind == "local" {
        return Err("invalid_provider");
    }
    let model = v["model"]
        .as_str()
        .filter(|s| !s.trim().is_empty())
        .ok_or("invalid_endpoint")?;
    let system = v["system"].as_str().ok_or("invalid_argument")?;
    let user = v["input"].as_str().ok_or("invalid_argument")?;
    let stream = v["stream"].as_bool().ok_or("invalid_argument")?;
    let mut messages = vec![json!({"role":"system","content":system})];
    if let Some(history) = v.get("history") {
        for row in history.as_array().ok_or("invalid_history")? {
            let role = row["role"]
                .as_str()
                .filter(|r| matches!(*r, "assistant" | "user"))
                .ok_or("invalid_history")?;
            let text = row["text"].as_str().ok_or("invalid_history")?;
            messages.push(json!({"role":role,"content":text}));
        }
    }
    let content = match v.get("jpeg") {
        None => json!(user),
        Some(Value::String(data))
            if !data.is_empty()
                && data
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"+/=".contains(&b)) =>
        {
            json!([{"type":"text","text":user},{"type":"image_url","image_url":{"url":format!("data:image/jpeg;base64,{data}")}}])
        }
        _ => return Err("invalid_image"),
    };
    messages.push(json!({"role":"user","content":content}));
    Ok(json!({"body":{"model":model,"stream":stream,"messages":messages}}))
}

fn choice(data: &str) -> Result<Option<Value>> {
    let mut value: Value = serde_json::from_str(data).map_err(|_| "model")?;
    if !value["error"].is_null() {
        return Err("model");
    }
    let rows = value["choices"].as_array_mut().ok_or("model")?;
    Ok(rows.first_mut().map(Value::take))
}
fn delta(line: &str) -> Result<(&'static str, String)> {
    if line
        .trim_start()
        .strip_prefix("event:")
        .is_some_and(|s| s.trim() == "error")
    {
        return Err("model");
    }
    let Some(raw) = line.trim_start().strip_prefix("data:") else {
        return Ok(("skip", String::new()));
    };
    if raw.trim() == "[DONE]" {
        return Ok(("end", String::new()));
    }
    let Some(row) = choice(raw)? else {
        return Ok(("part", String::new()));
    };
    let piece = match &row["delta"]["content"] {
        Value::Null => String::new(),
        Value::String(s) => s.clone(),
        _ => return Err("model"),
    };
    Ok((
        if row["finish_reason"].is_null() {
            "part"
        } else {
            "finish"
        },
        piece,
    ))
}
fn response(body: &str) -> Result<Value> {
    let mut text = String::new();
    let mut sse = false;
    let mut done = false;
    for line in body.lines() {
        let (kind, piece) = delta(line)?;
        if kind == "skip" {
            continue;
        }
        sse = true;
        text.push_str(&piece);
        done |= kind == "finish" || kind == "end";
        if kind == "end" {
            break;
        }
    }
    if !sse {
        let row = choice(body)?.ok_or("empty_reply")?;
        text = row["message"]["content"]
            .as_str()
            .ok_or("model")?
            .to_owned();
    } else if !done {
        return Err("incomplete_stream");
    }
    if text.trim().is_empty() {
        return Err("empty_reply");
    }
    Ok(json!({"text":text}))
}
fn dispatch(v: &Value) -> Result<Value> {
    let body = v["body"].as_str().unwrap_or_default();
    if body.len() > REPLY_LIMIT {
        return Err("reply_limit");
    }
    match v["op"].as_str() {
        Some("request") => request(v),
        Some("route") => {
            let name = route(v["route"].as_str().unwrap_or_default())?;
            Ok(
                json!({"route":name, "local":name=="local", "refresh": name=="cloud" && v["status"]==401 && v["attempt"]==0}),
            )
        }
        Some("delta") => {
            let (kind, piece) = delta(body)?;
            Ok(
                json!({"delta":piece,"done":matches!(kind,"end"|"finish"),"end":kind=="end","sse":kind!="skip"}),
            )
        }
        Some("response") => match v["status"].as_u64() {
            Some(200..=299) => response(body),
            Some(401) => Err("unauthorized"),
            Some(402) => Err("payment_required"),
            Some(429) => Err("rate_limited"),
            Some(500..=599) => Err("provider_unavailable"),
            _ => Err("custom_http"),
        },
        _ => Err("invalid_argument"),
    }
}

/// # Safety
/// Caller provides disjoint readable input and writable output for the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_provider(
    input: *const u8,
    len: usize,
    out: *mut u8,
    cap: usize,
) -> isize {
    if input.is_null() || out.is_null() || len == 0 || len > 32 << 20 {
        return -1;
    }
    std::panic::catch_unwind(|| {
        let bytes = unsafe { std::slice::from_raw_parts(input, len) };
        let reply = serde_json::from_slice(bytes)
            .map_err(|_| "invalid_argument")
            .and_then(|v| dispatch(&v))
            .unwrap_or_else(|e| json!({"error":e}));
        let Ok(data) = serde_json::to_vec(&reply) else {
            return -1;
        };
        if data.len() > cap {
            return -1;
        }
        unsafe { std::ptr::copy_nonoverlapping(data.as_ptr(), out, data.len()) };
        data.len() as isize
    })
    .unwrap_or(-1)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn no_credential_or_old_media_in_history() {
        let mut v = json!({"route":"custom","model":"m","stream":false,"key":"secret","system":"s","input":"x",
            "history":[{"role":"user","text":"a","media":"secret"}],"jpeg":"AQI="});
        let request = request(&v).unwrap();
        assert_eq!(
            request["body"]["messages"][2]["content"][1]["image_url"]["url"],
            "data:image/jpeg;base64,AQI="
        );
        assert!(!request.to_string().contains("secret"));
        v["op"] = json!("request");
        v["history"][0]["role"] = json!("system");
        assert_eq!(dispatch(&v), Err("invalid_history"));
        v["route"] = json!("local");
        assert_eq!(dispatch(&v), Err("invalid_provider"));
    }
    #[test]
    fn no_partial_or_raw_error_replies() {
        let line = "data: {\"choices\":[{\"delta\":{\"content\":\"雨\"}}]}\r\n";
        assert_eq!(response(line), Err("incomplete_stream"));
        assert_eq!(
            response(&format!("{line}event: error\ndata: [DONE]\n")),
            Err("model")
        );
        assert_eq!(
            response(&format!(": ping\n{line}data: [DONE]\n")).unwrap()["text"],
            "雨"
        );
        assert_eq!(response("data: {\"error\":\"secret\"}"), Err("model"));
        for (status, error) in [
            (401, "unauthorized"),
            (429, "rate_limited"),
            (503, "provider_unavailable"),
        ] {
            assert_eq!(
                dispatch(&json!({"op":"response","status":status,"body":"secret"})),
                Err(error)
            );
        }
    }
}
