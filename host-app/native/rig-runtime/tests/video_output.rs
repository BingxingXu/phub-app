use phub_rig_runtime::phub_video_output;
use serde_json::{Value, json};
use std::{ffi::c_void, fs, path::PathBuf};
struct Folder(PathBuf);
impl Drop for Folder {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}
fn folder() -> Folder {
    let path = std::env::temp_dir().join(format!("phub-output-{}", getrandom::u64().unwrap()));
    fs::create_dir(&path).unwrap();
    Folder(path)
}
unsafe extern "C" fn active(raw: *mut c_void) -> i32 {
    let remaining = unsafe { &mut *raw.cast::<i32>() };
    *remaining -= 1;
    i32::from(*remaining >= 0)
}
fn publish(request: Value, mut calls: i32) -> i32 {
    let bytes = serde_json::to_vec(&request).unwrap();
    unsafe {
        phub_video_output(
            bytes.as_ptr(),
            bytes.len(),
            (&mut calls as *mut i32).cast(),
            Some(active),
        )
    }
}
#[test]
fn atomic_trace_retains_unselected_tracks_and_rolls_back_on_cancel() {
    let dir = folder();
    let file = dir.0.join("clip.brightness");
    fs::write(&file, "prior").unwrap();
    let old = json!({"duration":1000,"values":[0.1],"audioCurves":[[0.5]],"eventSlot":1,"extensions":[{"id":"a","producer":"first"},{"id":"b","producer":"second"}]});
    let new = json!({"duration":1000,"values":[],"fingerprint":"new","extensions":[{"id":"c","producer":"first"}],"failedHooks":["second"]});
    let mut request =
        json!({"action":"trace","path":file,"old":old,"new":new,"frames":false,"sound":false});
    assert_eq!(publish(request.clone(), 0), 0);
    assert_eq!(fs::read_to_string(&file).unwrap(), "prior");
    assert_eq!(fs::read_dir(&dir.0).unwrap().count(), 1);
    assert_eq!(publish(request.clone(), 1), 1);
    let result: Value = serde_json::from_slice(&fs::read(&file).unwrap()).unwrap();
    assert_eq!(result["values"], old["values"]);
    assert_eq!(result["eventSlot"], 1);
    assert_eq!(result["audioUnverified"], true);
    assert_eq!(
        result["extensions"],
        json!([new["extensions"][0], old["extensions"][1]])
    );
    request["new"] = json!({"duration":500,"eventSlot":2,"audioCurves":[[0.4]]});
    request["sound"] = json!(true);
    assert_eq!(publish(request, 1), 7);
}
#[test]
fn interrupted_audio_switch_recovers_and_never_overwrites_other_tracks() {
    let dir = folder();
    let output = dir.0.join("analysis");
    let stage = output.join(".audio-staging");
    fs::create_dir_all(&stage).unwrap();
    let backup = output.join(".audio-rollback");
    fs::create_dir(&backup).unwrap();
    fs::write(backup.join("restore"), "silent").unwrap();
    fs::write(backup.join("silent"), "1").unwrap();
    fs::write(output.join("activity.track"), "incomplete").unwrap();
    fs::write(output.join("other.track"), "unrelated").unwrap();
    let req = json!({"action":"audio","path":output});
    assert_eq!(publish(json!({"action":"recover","path":output}), 0), 1);
    assert!(
        !backup.exists()
            && output.join("silent").is_file()
            && !output.join("activity.track").exists()
    );
    fs::write(stage.join("voice.track"), "partial").unwrap();
    assert_eq!(publish(req.clone(), 8), 0);
    let files = [
        "activity.track",
        "voice.track",
        "whisper.track",
        "events.jsonl",
    ];
    for name in files {
        fs::write(stage.join(name), "new").unwrap();
    }
    assert_eq!(publish(req.clone(), 2), 0);
    assert!(
        output.join("silent").is_file() && files.iter().all(|name| !output.join(name).exists())
    );
    for name in files {
        fs::write(stage.join(name), "new").unwrap();
    }
    assert_eq!(publish(req.clone(), 8), 1);
    assert!(
        !output.join("silent").exists() && files.iter().all(|name| output.join(name).is_file())
    );
    fs::write(stage.join("silent"), "1").unwrap();
    assert_eq!(publish(req, 8), 1);
    assert!(output.join("silent").exists() && files.iter().all(|name| !output.join(name).exists()));
    assert_eq!(
        fs::read_to_string(output.join("other.track")).unwrap(),
        "unrelated"
    );
}

#[test]
fn model_verification_checks_size_digest_cancellation_and_symlinks() {
    let folder = folder();
    let path = folder.0.join("weight.part");
    let hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    let verify = |n: u64, mut calls: i32| {
        let bytes = serde_json::to_vec(&json!({"path":path,"size":n,"sha256":hash})).unwrap();
        unsafe {
            phub_rig_runtime::phub_model_verify(
                bytes.as_ptr(),
                bytes.len(),
                (&mut calls as *mut i32).cast(),
                Some(active),
            )
        }
    };
    fs::write(&path, b"abc").unwrap();
    assert_eq!(verify(3, 10), 1);
    assert_eq!(verify(4, 10), 0);
    assert_eq!(verify(3, 1), 0);
    fs::write(&path, b"abd").unwrap();
    assert_eq!(verify(3, 10), 0);
    #[cfg(unix)]
    {
        let target = folder.0.join("other");
        fs::write(&target, b"abc").unwrap();
        fs::remove_file(&path).unwrap();
        std::os::unix::fs::symlink(target, &path).unwrap();
        assert_eq!(verify(3, 10), 0);
    }
}
