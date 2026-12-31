//! One release decision for the catalog preview and installation. The caller
//! supplies authenticated resolution facts and never forwards a bearer token.
use serde_json::{Value, json};

fn version(raw: &str) -> Option<[u32; 3]> {
    let mut fields = raw.split('.');
    let mut result = [0; 3];
    for part in &mut result {
        let s = fields.next()?;
        if s.len() > 9
            || (s.len() > 1 && s.starts_with('0'))
            || !s.bytes().all(|b| b.is_ascii_digit())
        {
            return None;
        }
        *part = s.parse().ok()?;
    }
    (fields.next().is_none() && result[0] > 0).then_some(result)
}
fn compatible(actual: &str, range: &str) -> Option<bool> {
    let v = version(actual)?;
    if let Some(min) = range.strip_prefix('^') {
        let min = version(min)?;
        Some(v[0] == min[0] && v >= min)
    } else if let Some(min) = range.strip_prefix('~') {
        let min = version(min)?;
        Some(v[..2] == min[..2] && v >= min)
    } else {
        Some(v == version(range)?)
    }
}

fn decide(req: &Value, installing: bool) -> Option<&'static str> {
    let expected = &req["expected"];
    let actual = &req["actual"];
    let version = actual["version"].as_str()?;
    if expected["apiVersion"] != 1
        || actual["apiVersion"] != 1
        || ["serviceId", "releaseId", "buildId"]
            .iter()
            .any(|key| actual[key].as_str().is_none_or(str::is_empty))
        || expected["serviceId"] != req["requested"]
        || expected["serviceId"] != actual["serviceId"]
        || expected["buildId"] != actual["buildId"]
        || (!expected["releaseId"].is_null() && expected["releaseId"] != actual["releaseId"])
        || (!expected["version"].is_null() && expected["version"] != version)
        || !compatible(version, req["range"].as_str()?)?
    {
        return Some("version_mismatch");
    }
    let admission = actual["admission"].as_str()?;
    if expected["admission"].as_str().unwrap_or("public") != admission
        || !matches!(admission, "public" | "owner-only" | "allowlist")
        || (admission != "public"
            && installing
            && !(req["verified"] == true && req["authenticated"] == true))
    {
        return Some("permission_denied");
    }
    match req["state"].as_str()? {
        "revoked" => return Some("service_revoked"),
        "withdrawn" => return Some("service_unavailable"),
        "active" => (),
        _ => return None,
    }
    if !req["until"].is_null() && req["until"].as_i64()? <= req["now"].as_i64()? {
        return Some("policy_expired");
    }
    Some("ok")
}
pub(crate) fn release(input: &Value) -> Value {
    json!({"code":decide(input,true).unwrap_or("invalid_params")})
}

// Reading a pinned, installed device profile never authorizes installation.
// This operation is only wired to the private Flutter read path.
pub(crate) fn snapshot(input: &Value) -> Value {
    json!({"code":decide(input,false).unwrap_or("invalid_params")})
}
