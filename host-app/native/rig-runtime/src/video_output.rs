//! Private, synchronous host ABI. No paths are accepted by the task or game
//! dispatchers. Adapters hold their media lock and provide an optional final
//! cancellation / input revision probe. Only caller-owned file handles and
//! platform event journals need a post-commit notification.
use serde_json::{Value, json};
use std::{
    ffi::c_void,
    fs::{self, OpenOptions},
    io::{self, Write},
    path::{Component, Path},
};

type Result<T> = io::Result<T>;
type Probe = Option<unsafe extern "C" fn(*mut c_void) -> i32>;
const OK: i32 = 1;
const EVENTS: i32 = 2;
const COMPLETE: i32 = 4;
fn invalid() -> io::Error {
    io::Error::other("invalid video output")
}
fn require(ok: bool) -> Result<()> {
    if ok { Ok(()) } else { Err(invalid()) }
}
fn write(path: &Path, bytes: &[u8], active: &impl Fn() -> bool) -> Result<()> {
    require(!bytes.is_empty() && bytes.len() < 16 << 20)?;
    let dir = path.parent().ok_or_else(invalid)?;
    fs::create_dir_all(dir)?;
    let temp = dir.join(format!(
        ".video-{}.tmp",
        crate::tasks::token().map_err(io::Error::other)?
    ));
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&temp)?;
    let result = (|| {
        file.write_all(bytes)?;
        file.sync_all()?;
        drop(file);
        require(active())?;
        fs::rename(&temp, path)
    })();
    if result.is_err() {
        let _ = fs::remove_file(&temp);
    }
    result
}
fn merge(request: &mut Value) -> Result<(Value, i32)> {
    let mut new = request["new"].take();
    let old = &request["old"];
    let sound = request["sound"].as_bool().ok_or_else(invalid)?;
    let frames = request["frames"].as_bool().ok_or_else(invalid)?;
    require(matches!(new["duration"].as_u64(), Some(1..=86400000)))?;
    require(
        ["values", "extensions", "audioCurves"]
            .iter()
            .any(|k| new[k].as_array().is_some_and(|a| !a.is_empty())),
    )?;
    let mut flags = OK;
    if sound && new.get("eventSlot").is_some() {
        flags |= EVENTS
    }
    if new.get("failedHooks").is_none() {
        flags |= COMPLETE
    }
    let mut rows = new
        .get_mut("extensions")
        .map(Value::take)
        .unwrap_or(json!([]));
    let tracks = rows.as_array_mut().ok_or_else(invalid)?;
    if old["duration"] == new["duration"] {
        if !frames {
            for key in ["values", "labels"] {
                if let Some(value) = old.get(key) {
                    new[key] = value.clone()
                }
            }
        }
        if !sound && old.get("audioCurves").is_some() {
            for key in ["audioCurves", "audioRevision", "eventSlot"] {
                if let Some(value) = old.get(key) {
                    new[key] = value.clone()
                }
            }
            if new.get("fingerprint").is_some()
                && (old.get("fingerprint").is_none() || old.get("audioUnverified").is_some())
            {
                new["audioUnverified"] = json!(true);
            }
        }
        for item in old["extensions"].as_array().into_iter().flatten() {
            let replaced = tracks.iter().any(|row| {
                ["id", "producer"]
                    .iter()
                    .filter_map(|key| row[key].as_str())
                    .any(|id| item["id"] == id || item["producer"] == id)
            });
            if !replaced {
                tracks.push(item.clone())
            }
        }
    }
    require(tracks.len() <= 32)?;
    if !tracks.is_empty() {
        new["extensions"] = rows
    } else {
        new.as_object_mut()
            .ok_or_else(invalid)?
            .remove("extensions");
    }
    Ok((new, flags))
}

const FILES: [&str; 6] = [
    "activity.track",
    "voice.track",
    "whisper.track",
    "events.jsonl",
    "audio-input-v1.json",
    "silent",
];
fn remove(path: &Path) -> Result<()> {
    match fs::remove_file(path) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        result => result,
    }
}
// The marker lists the previous generation. Until it is removed every reader
// can roll back a partially installed set, including after process death.
fn recover(dir: &Path) -> Result<()> {
    let backup = dir.join(".audio-rollback");
    if !backup.try_exists()? {
        return Ok(());
    }
    require(backup.symlink_metadata()?.is_dir())?;
    let marker = backup.join("restore");
    if marker.try_exists()? {
        require(marker.metadata()?.len() <= 128)?;
        let names = fs::read_to_string(&marker)?;
        require(names.lines().all(|name| FILES.contains(&name)))?;
        for name in FILES {
            let target = dir.join(name);
            let saved = backup.join(name);
            if !names.lines().any(|line| line == name) {
                remove(&target)?
            } else if saved.is_file() {
                fs::rename(saved, target)?
            } else {
                require(target.is_file())?
            }
        }
        fs::remove_file(marker)?;
    }
    fs::remove_dir_all(backup)
}
fn audio(dir: &Path, active: &impl Fn() -> bool) -> Result<()> {
    recover(dir)?;
    let stage = dir.join(".audio-staging");
    require(stage.symlink_metadata()?.is_dir())?;
    let present = |root: &Path| {
        FILES
            .into_iter()
            .filter(|name| root.join(name).is_file())
            .collect::<Vec<_>>()
    };
    let next = present(&stage);
    require(next == FILES[..4] || next == FILES[..5] || next == ["silent"])?;
    let backup = dir.join(".audio-rollback");
    fs::create_dir(&backup)?;
    let result = (|| {
        let original = present(dir);
        let marker = backup.join("restore");
        let mut pending = fs::File::create(backup.join("pending"))?;
        pending.write_all(original.join("\n").as_bytes())?;
        pending.sync_all()?;
        drop(pending);
        fs::rename(backup.join("pending"), &marker)?;
        for name in original {
            fs::rename(dir.join(name), backup.join(name))?
        }
        for name in next {
            require(active())?;
            fs::rename(stage.join(name), dir.join(name))?;
        }
        require(active())?;
        fs::remove_file(marker)
    })();
    recover(dir)?;
    result
}
fn publish(mut request: Value, active: &impl Fn() -> bool) -> Result<i32> {
    let path = std::path::PathBuf::from(request["path"].as_str().ok_or_else(invalid)?);
    require(path.is_absolute() && !path.components().any(|c| c == Component::ParentDir))?;
    let name = path
        .file_name()
        .and_then(|v| v.to_str())
        .ok_or_else(invalid)?;
    match request["action"].as_str() {
        Some("trace") if name.ends_with(".brightness") || name.ends_with(".track") => {
            let (trace, flags) = merge(&mut request)?;
            write(&path, &serde_json::to_vec(&trace)?, active)?;
            return Ok(flags);
        }
        Some("write")
            if matches!(name, "prep.json" | "pending-v2.json")
                || name.ends_with(".track")
                || name.ends_with(".partial") =>
        {
            write(
                &path,
                request["text"].as_str().ok_or_else(invalid)?.as_bytes(),
                active,
            )?;
        }
        Some("clear") if name == "pending-v2.json" => remove(&path)?,
        Some("audio") if name == "analysis" => audio(&path, active)?,
        Some("recover") if name == "analysis" => recover(&path)?,
        _ => return Err(invalid()),
    }
    Ok(OK)
}
/// # Safety
/// Trusted adapter supplies a readable JSON buffer, an absolute host-owned
/// destination and an optional non-throwing synchronous callback valid for
/// this call. No pointer is retained. Zero on failure, otherwise a flag mask.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_video_output(
    data: *const u8,
    len: usize,
    ctx: *mut c_void,
    probe: Probe,
) -> i32 {
    if data.is_null() || len > 40 << 20 {
        return 0;
    }
    std::panic::catch_unwind(|| {
        let bytes = unsafe { std::slice::from_raw_parts(data, len) };
        let active = || probe.is_none_or(|f| unsafe { f(ctx) != 0 });
        serde_json::from_slice(bytes)
            .ok()
            .and_then(|request| publish(request, &active).ok())
            .unwrap_or(0)
    })
    .unwrap_or(0)
}
