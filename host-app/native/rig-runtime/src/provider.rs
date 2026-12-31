//! Shared model protocol. Access tokens, proxies, sockets and cancellation
//! stay with the caller. No model-controlled field can select an endpoint.
use serde_json::{Value, json};

type Result<T> = std::result::Result<T, &'static str>;
const REPLY_LIMIT: usize = 2 << 20;

// Keep the final display-name tie break in the database across all platforms.
pub(super) fn catalog_query() -> Value {
    json!({"query":"select=model_id,display_name,type,tags,enabled,sort_order&type=in.(chat,vision)&enabled=eq.true&order=sort_order.asc,display_name.asc"})
}

/// Stable partition before deduplication so a recommended duplicate wins.
/// The first eligible row is also the default used for unattended requests.
pub(super) fn models(input: &Value) -> Result<Value> {
    let rows = input["rows"].as_array().ok_or("invalid")?;
    let mut rows: Vec<_> = rows.iter().collect();
    rows.sort_by_key(|row| row["sort_order"].as_i64().unwrap_or(i64::MAX));
    let mut models = Vec::new();
    let mut seen = std::collections::HashSet::new();
    for recommended in [true, false] {
        for row in &rows {
            if !matches!(row["type"].as_str(), Some("chat" | "vision"))
                || !matches!(row.get("enabled"), None | Some(Value::Bool(true)))
                || row["tags"]
                    .as_array()
                    .is_some_and(|tags| tags.iter().any(|t| t == "recommended"))
                    != recommended
            {
                continue;
            }
            let Some(id) = row["model_id"].as_str() else {
                continue;
            };
            if !valid_model(id) || !seen.insert(id) {
                continue;
            }
            let label = row["display_name"]
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or(id);
            models.push(json!({"id":id,"label":label.chars().take(200).collect::<String>()}));
        }
    }
    Ok(json!({"default":models.first().map(|m|&m["id"]),"models":models}))
}

fn valid_model(id: &str) -> bool {
    !id.trim().is_empty() && id.len() <= 512 && !id.chars().any(char::is_control)
}

// Saving a new choice requires a catalog match. Reading a saved choice must
// never silently reroute a turn when the catalog changes or is unavailable.
pub(super) fn choice_plan(v: &Value) -> Result<Value> {
    let ids = match v.get("ids") {
        Some(value) => value.as_array().ok_or("invalid")?.as_slice(),
        None => &[],
    };
    let selected = match &v["model"] {
        Value::Null => "",
        Value::String(id) => id.trim(),
        _ => return Ok(json!({"deny":"invalid"})),
    };
    // A clock rollback also invalidates the snapshot. Saved explicit choices
    // remain authoritative even while the display list is being refreshed.
    let fresh = match (v.get("updated"), v.get("now")) {
        (None, None) => true,
        (Some(updated), Some(now)) => updated
            .as_u64()
            .zip(now.as_u64())
            .and_then(|(at, now)| now.checked_sub(at))
            .is_some_and(|age| age < 6 * 3600 * 1000),
        _ => false,
    };
    let default = ids
        .iter()
        .filter_map(Value::as_str)
        .find(|id| valid_model(id))
        .filter(|_| fresh);
    let pinned = !selected.is_empty();
    if pinned
        && (!valid_model(selected) || (v["save"] == true && !ids.iter().any(|id| id == selected)))
    {
        return Ok(json!({"deny":"invalid"}));
    }
    Ok(
        json!({"selection":pinned.then_some(selected),"default":default,"refreshCatalog":default.is_none(),
        "model":if pinned {selected} else {default.unwrap_or("")}}),
    )
}

// Only called by trusted adapters, after authenticated issuance. Keep the key
// in its original store and return only the canonical base and cache lifetime.
pub(super) fn credentials(input: &Value) -> Result<Value> {
    let raw = input["baseUrl"].as_str().ok_or("invalid_endpoint")?;
    let key = input["apiKey"].as_str().ok_or("invalid_endpoint")?;
    let url = https(raw)?;
    if !(1..=8192).contains(&key.len()) || !key.bytes().all(|c| (33..=126).contains(&c)) {
        return Err("invalid_endpoint");
    }
    let mut base = url.as_str().trim_end_matches('/').to_owned();
    if !base.ends_with("/v1") {
        base.push_str("/v1");
    }
    Ok(json!({"base":base,"ttlSeconds":300}))
}

fn https(raw: &str) -> Result<url::Url> {
    let url = url::Url::parse(raw).map_err(|_| "invalid_endpoint")?;
    if raw.len() > 2048
        || raw
            .chars()
            .any(|c| c.is_control() || c.is_whitespace() || c == '\\')
        || url.scheme() != "https"
        || !url.has_host()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.port() == Some(0)
        || url.query().is_some()
        || url.fragment().is_some()
        || !raw
            .get(..8)
            .is_some_and(|s| s.eq_ignore_ascii_case("https://"))
        || raw[8..].starts_with('/')
        || raw[8..]
            .split('/')
            .next()
            .is_some_and(|authority| authority.contains('@'))
    {
        return Err("invalid_endpoint");
    }
    Ok(url)
}

// Kept inside the trusted HTTP adapter. Compare the exact destination before
// sending a replacement key. Never put keys or prompts in retry state.
fn attempt(v: &Value) -> Result<Value> {
    let route = match v["route"].as_str() {
        Some(r @ ("cloud" | "custom")) => r,
        _ => return Err("invalid_provider"),
    };
    let model = v["model"]
        .as_str()
        .filter(|m| valid_model(m))
        .ok_or("invalid_endpoint")?;
    let raw = v["url"].as_str().ok_or("invalid_endpoint")?;
    https(raw)?;
    let mut target = json!({"route":route,"model":model,"url":raw,"refreshed":false});
    if !v["previous"].is_null() {
        if route != "cloud" || v["previous"] != target {
            return Err("cancelled");
        }
        target["refreshed"] = json!(true);
    }
    Ok(target)
}

fn status_code(status: &Value) -> Result<()> {
    match status.as_u64() {
        Some(200) => Ok(()),
        Some(401) => Err("unauthorized"),
        Some(402) => Err("payment_required"),
        Some(429) => Err("rate_limited"),
        Some(500..=599) => Err("provider_unavailable"),
        _ => Err("custom_http"),
    }
}

fn received(v: &Value) -> Result<Value> {
    let target = &v["target"];
    if target["refreshed"] == false && target["route"] == "cloud" && v["status"] == 401 {
        attempt(target)?;
        return Ok(json!({"refresh":true}));
    }
    status_code(&v["status"])?;
    Ok(json!({"refresh":false}))
}

/// The caller supplies only the ids for files it can open. A missing explicit
/// selection does not grant permission to use any other installed weight.
pub(super) fn local_choice(v: &Value) -> Result<Value> {
    let selected = match &v["model"] {
        Value::Null => "",
        Value::String(id) => id.as_str(),
        _ => return Err("invalid"),
    };
    let ids = v["ids"].as_array().ok_or("invalid")?;
    let available = ids.iter().filter_map(Value::as_str).find(|id| {
        (1..=128).contains(&id.len())
            && id
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"-_".contains(&b))
            && (selected.is_empty() || selected == *id)
    });
    Ok(match available {
        Some(id) => json!({"model":id}),
        None => json!({"deny":"model_missing"}),
    })
}

/// Input comes from the authenticated store and current profile. Never accept
/// a provider URL or credential from the chat request or a tool invocation.
pub(super) fn access(v: &Value) -> Result<Value> {
    if v["engine"] != v["requested"] {
        return Ok(json!({"deny":"cancelled"}));
    }
    let Some(role) = v["role"].as_str().filter(|r| !r.is_empty()) else {
        return Ok(json!({"deny":"invalid"}));
    };
    let Ok(source) = route(v["engine"].as_str().unwrap_or("")) else {
        return Ok(json!({"deny":"invalid"}));
    };
    if source != "cloud" {
        return Ok(json!({"source":source,"refresh":false}));
    }
    if v["signedIn"] != true || role.starts_with("local:") {
        return Ok(json!({"deny":"unauthorized"}));
    }
    let choice = choice_plan(v)?;
    if choice.get("deny").is_some() {
        return Ok(choice);
    }
    Ok(json!({"source":source,"model":choice["model"],"refresh":v["refresh"]==true}))
}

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
// Only public answer text may leave the provider. In particular, a reasoning
// field, tool arguments or a raw gateway diagnostic must never become a reply.
fn content(value: &Value) -> Result<String> {
    match value {
        Value::Null => Ok(String::new()),
        Value::String(text) => Ok(text.clone()),
        Value::Array(parts) => {
            let mut text = String::new();
            for item in parts {
                if matches!(item["type"].as_str(), Some("text" | "output_text")) {
                    text.push_str(item["text"].as_str().ok_or("model")?);
                }
            }
            Ok(text)
        }
        _ => Err("model"),
    }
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
    let piece = content(&row["delta"]["content"])?;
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
        text = content(&row["message"]["content"])?;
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
        Some("attempt") => attempt(v),
        Some("received") => received(v),
        Some("request") => request(v),
        Some("chatChoice") => choice_plan(v),
        Some("route") => {
            let name = route(v["route"].as_str().unwrap_or_default())?;
            Ok(json!({"route":name, "local":name=="local"}))
        }
        Some("delta") => {
            let (kind, piece) = delta(body)?;
            Ok(
                json!({"delta":piece,"done":matches!(kind,"end"|"finish"),"end":kind=="end","sse":kind!="skip"}),
            )
        }
        Some("response") => {
            status_code(&v["status"])?;
            response(body)
        }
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

    #[test]
    fn retry_is_bound_to_the_first_cloud_target_and_never_contains_secrets() {
        let mut req = json!({"op":"attempt","route":"cloud","url":"https://one.test/v1/chat/completions","model":"first","key":"secret"});
        let target = dispatch(&req).unwrap();
        assert!(!target.to_string().contains("secret"));
        let status =
            |t: &Value, code: u16| dispatch(&json!({"op":"received","target":t,"status":code}));
        assert_eq!(status(&target, 200).unwrap(), json!({"refresh":false}));
        assert_eq!(status(&target, 401).unwrap(), json!({"refresh":true}));
        assert_eq!(status(&target, 429), Err("rate_limited"));
        req["previous"] = target;
        req["key"] = json!("rotated");
        let retry = dispatch(&req).unwrap();
        assert_eq!(status(&retry, 401), Err("unauthorized"));
        assert_eq!(status(&retry, 200).unwrap()["refresh"], false);
        for (key, value) in [
            ("model", "second"),
            ("url", "https://other.test/v1/chat/completions"),
            ("route", "custom"),
        ] {
            let mut changed = req.clone();
            changed[key] = json!(value);
            assert_eq!(dispatch(&changed), Err("cancelled"));
        }
        req["previous"] = retry;
        assert_eq!(dispatch(&req), Err("cancelled"));
    }

    #[test]
    fn only_cloud_can_renew_and_invalid_targets_never_start() {
        let mut req = json!({"op":"attempt","route":"custom","url":"https://example.org/v1/chat/completions","model":"m"});
        let target = dispatch(&req).unwrap();
        assert_eq!(
            dispatch(&json!({"op":"received","target":target,"status":401})),
            Err("unauthorized")
        );
        for bad in [
            "http://example.org",
            "https://me@example.org",
            "https://example.org:0/api",
            "https://example.org/v1?q=secret",
        ] {
            req["url"] = json!(bad);
            assert_eq!(dispatch(&req), Err("invalid_endpoint"));
        }
        assert_eq!(
            dispatch(
                &json!({"op":"attempt","route":"local","url":"https://example.org","model":"m"})
            ),
            Err("invalid_provider")
        );
    }

    #[test]
    fn expired_catalog_cannot_route_a_game_or_chat_but_a_manual_choice_survives() {
        let mut cache = json!({"op":"chatChoice","ids":["recommended"],"updated":4000,"now":4001});
        assert_eq!(dispatch(&cache).unwrap()["model"], "recommended");
        for now in [3999, 4000 + 6 * 3600 * 1000] {
            cache["now"] = json!(now);
            assert_eq!(dispatch(&cache).unwrap()["model"], "");
            assert_eq!(dispatch(&cache).unwrap()["refreshCatalog"], true);
        }
        cache["model"] = json!("mine");
        assert_eq!(dispatch(&cache).unwrap()["model"], "mine");
    }
}
