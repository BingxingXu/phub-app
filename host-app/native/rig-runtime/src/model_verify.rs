//! Host-only verifier for a catalog weight or a staged import. The chat and
//! game dispatchers have no operation that accepts an arbitrary file path.
use serde::Deserialize;
use sha2::{Digest, Sha256};
use std::{
    ffi::c_void,
    fs::{self, File},
    io::Read,
    path::PathBuf,
};

#[derive(Deserialize)]
struct Weight {
    path: PathBuf,
    size: u64,
    sha256: String,
}

impl Weight {
    fn verify(&self, active: impl Fn() -> bool) -> Option<bool> {
        if !active()
            || !self.path.is_absolute()
            || self.size == 0
            || self.sha256.len() != 64
            || !self.sha256.bytes().all(|b| b.is_ascii_hexdigit())
        {
            return None;
        }
        let before = fs::symlink_metadata(&self.path).ok()?;
        if !before.is_file() || before.len() != self.size {
            return None;
        }
        let mut file = File::open(&self.path).ok()?;
        let mut hash = Sha256::new();
        let mut buf = vec![0; 512 * 1024];
        let mut total = 0u64;
        loop {
            if !active() {
                return None;
            }
            let n = file.read(&mut buf).ok()?;
            if n == 0 {
                break;
            }
            total = total.checked_add(n as u64)?;
            if total > self.size {
                return None;
            }
            hash.update(&buf[..n]);
        }
        let after = fs::symlink_metadata(&self.path).ok()?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;
            let stamp = |m: &fs::Metadata| (m.dev(), m.ino(), m.ctime(), m.ctime_nsec());
            if stamp(&before) != stamp(&after) || stamp(&before) != stamp(&file.metadata().ok()?) {
                return None;
            }
        }
        let actual = hash
            .finalize()
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect::<String>();
        Some(
            total == self.size
                && after.is_file()
                && after.len() == self.size
                && before.modified().ok()? == after.modified().ok()?
                && actual.eq_ignore_ascii_case(&self.sha256)
                && active(),
        )
    }
}

/// # Safety
/// The caller owns the readable JSON buffer and optional synchronous callback
/// for the duration of this call. No references escape to a worker thread.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_model_verify(
    data: *const u8,
    len: usize,
    ctx: *mut c_void,
    probe: Option<unsafe extern "C" fn(*mut c_void) -> i32>,
) -> i32 {
    if data.is_null() || len > 128 * 1024 {
        return 0;
    }
    std::panic::catch_unwind(|| {
        let bytes = unsafe { std::slice::from_raw_parts(data, len) };
        let active = || probe.is_none_or(|f| unsafe { f(ctx) != 0 });
        i32::from(
            serde_json::from_slice::<Weight>(bytes)
                .ok()
                .and_then(|weight| weight.verify(active))
                .unwrap_or(false),
        )
    })
    .unwrap_or(0)
}
