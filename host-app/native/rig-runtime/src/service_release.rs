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

fn envelope(v: &Value) -> &'static str {
    const FIELDS: &[&str] = &[
        "schemaVersion",
        "artifactType",
        "serviceId",
        "releaseId",
        "buildId",
        "version",
        "apiVersion",
        "runtime",
        "entrypoint",
        "apiFile",
        "deviceProfileFile",
        "files",
        "capabilities",
        "policy",
    ];
    let runtime = &v["runtime"];
    if v["schemaVersion"] != 1
        || v["artifactType"] != "miniservice"
        || v["apiVersion"] != 1
        || v["version"].as_str().and_then(version).is_none()
        || !runtime.is_object()
    {
        return "installation_invalid";
    }
    if !v["keys"].as_array().is_some_and(|keys| {
        keys.iter()
            .all(|k| k.as_str().is_some_and(|k| FIELDS.contains(&k)))
    }) || !runtime.as_object().is_some_and(|obj| {
        obj.keys().all(|k| {
            matches!(
                k.as_str(),
                "abi" | "minHostServiceProtocol" | "minAndroidApi"
            )
        })
    }) {
        return "invalid_params";
    }
    let abi = v["hostAbi"].as_str().unwrap_or("phub-service-js-v1");
    let protocol = v["hostProtocol"].as_u64().unwrap_or(1);
    let api = v["androidApi"].as_u64().unwrap_or(i32::MAX as u64);
    if runtime["abi"] != abi
        || api < 29
        || !runtime["minHostServiceProtocol"]
            .as_u64()
            .is_some_and(|n| (1..=protocol).contains(&n))
        || !runtime["minAndroidApi"]
            .as_u64()
            .is_some_and(|n| (1..=api).contains(&n))
    {
        return "host_incompatible";
    }
    "ok"
}

fn resolve(v: &Value) -> Result<Value, &'static str> {
    let rows = v["rows"].as_array().ok_or("invalid")?;
    let range = v["range"].as_str().ok_or("invalid")?;
    compatible("1.0.0", range).ok_or("invalid")?;
    if let Some(active) = v["active"].as_str() {
        let Some(i) = rows.iter().position(|r| r["release"] == active) else {
            return Ok(json!({"conflict":"version_conflict"}));
        };
        let row = &rows[i];
        if row["api"] != v["api"] {
            return Ok(json!({"conflict":"version_mismatch"}));
        }
        if compatible(row["version"].as_str().ok_or("invalid")?, range) != Some(true) {
            return Ok(json!({"conflict":"version_conflict"}));
        }
        if row["authorized"] != true {
            return Ok(json!({"deny":"permission_denied"}));
        }
        return Ok(json!({"index":i,"pinned":true}));
    }
    let candidates: Vec<_> = rows
        .iter()
        .enumerate()
        .filter(|(_, r)| r["api"] == v["api"] && r["stable"] == true && r["authorized"] == true)
        .collect();
    let versions: Vec<_> = candidates.iter().map(|(_, r)| &r["version"]).collect();
    let selected = plan(&json!({"action":"select","versions":versions,"range":range}))?;
    Ok(match selected["index"].as_u64() {
        Some(i) => json!({"index":candidates[i as usize].0,"pinned":false}),
        None => json!({"deny":"service_not_installed"}),
    })
}

/// Return an index into the caller's account-scoped records. Never transfer
/// credentials, file contents or platform paths through the policy call.
pub(crate) fn plan(v: &Value) -> Result<Value, &'static str> {
    let action = v["action"].as_str().ok_or("invalid")?;
    if action == "deviceTicket" {
        let allow = v["current"] == true && v["elapsed"].as_u64().is_some_and(|ms| ms < 120_000);
        return Ok(json!({"allow":allow}));
    }
    if action == "deviceOrder" {
        let rows = v["rows"].as_array().ok_or("invalid")?;
        let mut unique = std::collections::HashMap::new();
        for row in rows {
            if let Some(id) = row[0].as_str() {
                *unique.entry(id).or_insert(0usize) += 1;
            }
        }
        let mut eligible: Vec<_> = rows
            .iter()
            .enumerate()
            .filter_map(|(i, row)| {
                let id = row[0].as_str()?;
                let title = row[1].as_str()?.trim();
                if id.is_empty() || unique.get(id) != Some(&1) || title.is_empty() {
                    return None;
                }
                Some((
                    title.to_lowercase(),
                    std::cmp::Reverse(version(row[2].as_str()?)?),
                    i,
                ))
            })
            .collect();
        eligible.sort_unstable();
        return Ok(json!({"order":eligible.into_iter().map(|(_,_,i)|i).collect::<Vec<_>>()}));
    }
    if action == "rollback" {
        // The adapter compares canonical paths locally. A newer registry
        // generation owns its own bytes even if our backup is still present.
        let expected = v["expected"].as_u64().ok_or("invalid")?;
        let newer = v["samePath"] == true
            && v["ownAttempt"] == false
            && v["generation"].as_u64().is_some_and(|n| n > expected);
        let file = match (
            v["swapped"].as_bool().ok_or("invalid")?,
            v["target"].as_bool().ok_or("invalid")?,
            v["backup"].as_bool().ok_or("invalid")?,
        ) {
            (false, false, true) => "RESTORE_BACKUP",
            (false, ..) => "KEEP_TARGET",
            (true, ..) if newer => "KEEP_TARGET",
            (true, _, true) => "RESTORE_BACKUP",
            (true, _, false) => "DELETE_TARGET",
        };
        return Ok(json!({"file":file}));
    }
    if action == "manifest" {
        return Ok(json!({"code":envelope(v)}));
    }
    if action == "resolve" {
        return resolve(v);
    }
    if action == "select" {
        let versions = v["versions"].as_array().ok_or("invalid")?;
        let range = v["range"].as_str();
        if let Some(r) = range {
            compatible("1.0.0", r).ok_or("invalid")?;
        }
        let pinned = if v["pinned"].is_null() {
            None
        } else {
            Some(v["pinned"].as_u64().ok_or("invalid")?)
        };
        let mut best = None;
        let mut parts = None;
        for (i, raw) in versions.iter().enumerate() {
            let raw = raw.as_str().ok_or("invalid")?;
            let parsed = version(raw).ok_or("invalid")?;
            if pinned.is_some_and(|n| n != i as u64)
                || range.is_some_and(|r| compatible(raw, r) != Some(true))
            {
                continue;
            }
            if parts.is_none_or(|previous| parsed > previous) {
                best = Some(i);
                parts = Some(parsed);
            }
        }
        return Ok(json!({"index":best,"version":parts}));
    }
    let phase = v["phase"].as_str().ok_or("invalid")?;
    if action != "abort"
        && ["cancelled", "generationChanged", "ownerChanged", "revoked"]
            .iter()
            .any(|key| v[*key] == true)
    {
        return Err("cancelled");
    }
    let next = match (phase, action) {
        ("absent" | "failed", "download") => "downloading",
        ("downloading", "verify") => "verifying",
        ("verifying", "authorize") => "authorized",
        ("authorized", "swap") => "swapped",
        ("swapped", "commit") => "installed",
        ("installed" | "failed", "remove") => "removing",
        ("removing", "removed") => "absent",
        ("downloading" | "verifying" | "authorized" | "swapped", "abort") => "failed",
        ("absent" | "installed" | "removing" | "failed", "abort") => phase,
        _ => return Err("installation_invalid"),
    };
    Ok(
        json!({"phase":next,"restore":action=="abort" && phase=="swapped",
        "clearGrant":action=="abort" && matches!(phase,"authorized"|"swapped")}),
    )
}
