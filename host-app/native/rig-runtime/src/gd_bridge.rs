//! Godot calls the same Rust library as the host. Only public game data and
//! bounded control messages cross the boundary. No generic model or file API
//! is registered with ClassDB. The desktop child gets only inherited pipes.
#[cfg(windows)]
use crate::godot_windows as os;
use godot::prelude::*;
use std::{collections::VecDeque, ffi::c_void, io, sync::Mutex};
const MAX: usize = 65536;
const QUEUE: usize = 128;

#[cfg(unix)]
mod os {
    use std::io;
    #[cfg(any(target_os = "macos", target_os = "linux"))]
    pub(super) fn engine_handles() -> (usize, usize) {
        (0, 1)
    }
    pub(super) fn read(fd: usize, buf: &mut [u8]) -> io::Result<usize> {
        let mut chk = libc::pollfd {
            fd: fd as i32,
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: single pipe reader, descriptor borrowed for this session.
        unsafe {
            match libc::poll(&mut chk, 1, 0) {
                -1 => return Err(io::Error::last_os_error()),
                0 => return Err(io::ErrorKind::WouldBlock.into()),
                _ => {}
            }
            let n = libc::read(chk.fd, buf.as_mut_ptr().cast(), buf.len());
            if n < 0 {
                Err(io::Error::last_os_error())
            } else {
                Ok(n as usize)
            }
        }
    }
    pub(super) fn write(fd: usize, bytes: &[u8]) -> io::Result<usize> {
        let n = unsafe { libc::write(fd as i32, bytes.as_ptr().cast(), bytes.len()) };
        if n < 0 {
            Err(io::Error::last_os_error())
        } else {
            Ok(n as usize)
        }
    }
}

struct Pipe {
    input: usize,
    output: usize,
    partial: Vec<u8>,
    pending: VecDeque<u8>,
    closed: bool,
}
impl Pipe {
    fn new(input: usize, output: usize) -> Self {
        Self {
            input,
            output,
            partial: vec![],
            pending: VecDeque::new(),
            closed: input == output,
        }
    }
    // A v3 frame may exceed PIPE_BUF. Keep the unsent suffix in order and
    // retry it on the next frame or poll, without blocking the render thread.
    fn flush(&mut self) -> bool {
        if self.closed {
            return false;
        }
        while !self.pending.is_empty() {
            let part = self.pending.as_slices().0;
            let result = os::write(self.output, part);
            match result {
                Ok(n) if n > 0 => {
                    self.pending.drain(..n);
                }
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => break,
                _ => {
                    self.closed = true;
                    return false;
                }
            }
        }
        true
    }
    fn send(&mut self, bytes: &[u8]) -> bool {
        if self.closed
            || bytes.is_empty()
            || bytes.len() > MAX
            || bytes.last() != Some(&b'\n')
            || bytes.contains(&0)
            || self.pending.len() + bytes.len() > 4 * MAX
        {
            self.closed = true;
            return false;
        }
        self.pending.extend(bytes);
        self.flush()
    }
    fn next(&mut self) -> Result<Option<Vec<u8>>, ()> {
        if !self.flush() {
            return Err(());
        }
        let mut chunk = [0u8; 4096];
        loop {
            if let Some(n) = self.partial.iter().position(|b| *b == b'\n') {
                if n >= MAX {
                    break;
                }
                let mut event: Vec<_> = self.partial.drain(..=n).collect();
                event.pop();
                if event.last() == Some(&b'\r') {
                    event.pop();
                }
                if event.is_empty() {
                    continue;
                }
                return Ok(Some(event));
            }
            if self.partial.len() >= MAX {
                break;
            }
            match os::read(self.input, &mut chunk) {
                Ok(0) => break,
                Ok(n) => self.partial.extend_from_slice(&chunk[..n]),
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => return Ok(None),
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(_) => break,
            }
        }
        self.closed = true;
        Err(())
    }
}

#[derive(Default)]
struct Bridge {
    pipe: Option<Pipe>,
    events: VecDeque<String>,
    commands: VecDeque<String>,
    failed: bool,
}
static BRIDGE: Mutex<Bridge> = Mutex::new(Bridge {
    pipe: None,
    events: VecDeque::new(),
    commands: VecDeque::new(),
    failed: false,
});

impl Bridge {
    fn post(&mut self, mut msg: String) -> bool {
        if self.failed {
            return false;
        }
        if let Some(pipe) = &mut self.pipe {
            msg.push('\n');
            return pipe.send(msg.as_bytes());
        }
        if self.events.len() >= QUEUE {
            self.failed = true;
            return false;
        }
        self.events.push_back(msg);
        true
    }
    fn exchange(&mut self, frame: String) -> String {
        if self.failed {
            return "close".into();
        }
        if frame.is_empty() {
            if let Some(pipe) = &mut self.pipe {
                return match pipe.next() {
                    Ok(Some(b)) => String::from_utf8(b).unwrap_or_else(|_| "close".into()),
                    Ok(None) => String::new(),
                    Err(()) => "close".into(),
                };
            }
            return self.commands.pop_front().unwrap_or_default();
        }
        if frame.len() >= MAX || frame.contains(['\0', '\r', '\n']) {
            return "invalid".into();
        }
        if !matches!(frame.as_str(), "PHUB_FRAME 4.4.1" | "PHUB_FRAME 4.7.3") {
            let Some((op, raw)) = frame.split_once(' ') else {
                return "invalid".into();
            };
            let Ok(value) = serde_json::from_str::<serde_json::Value>(raw) else {
                return "invalid".into();
            };
            let task = op == "PHUB_RIG"
                && value.as_object().is_some_and(|obj| obj.len() == 2)
                && value["id"].as_str().is_some_and(|s| {
                    (1..=16).contains(&s.len()) && s.bytes().all(|c| c.is_ascii_digit())
                })
                && value["raw"].as_str().is_some_and(|s| {
                    s == "authorizeAgent"
                        || s.strip_prefix("v3:").is_some_and(|r| {
                            serde_json::from_str::<serde_json::Value>(r)
                                .is_ok_and(|v| v.is_object())
                        })
                });
            if !(task
                || matches!(op, "PHUB_PUBLISH" | "PHUB_AGENT" | "PHUB_RECEIPT")
                    && value.is_object())
            {
                return "invalid".into();
            }
        }
        if self.post(frame) { "ok" } else { "closed" }.into()
    }
}

#[derive(GodotClass)]
#[class(no_init, base=RefCounted)]
struct PhubRig;

#[godot_api]
impl PhubRig {
    #[func]
    fn exchange(frame: GString) -> GString {
        let Ok(mut session) = BRIDGE.lock() else {
            return "close".into();
        };
        GString::from(session.exchange(frame.to_string()).as_str())
    }
}

struct Extension;
#[gdextension(entry_symbol = phub_godot_init)]
unsafe impl ExtensionLibrary for Extension {
    fn on_stage_init(stage: InitStage) {
        if stage != InitStage::Scene {
            return;
        }
        let Ok(mut session) = BRIDGE.lock() else {
            return;
        };
        *session = Bridge::default();
        #[cfg(any(target_os = "macos", windows, target_os = "linux"))]
        {
            let (read, write) = os::engine_handles();
            session.pipe = Some(Pipe::new(read, write));
        }
        let (major, minor, patch) = godot::init::GdextBuild::godot_runtime_version_triple();
        session.post(format!("PHUB_ENGINE {major}.{minor}.{patch}"));
    }
    fn on_stage_deinit(stage: InitStage) {
        if stage == InitStage::Scene {
            phub_godot_reset();
        }
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn phub_godot_reset() {
    if let Ok(mut b) = BRIDGE.lock() {
        *b = Bridge::default();
    }
}

unsafe fn copy(bytes: &[u8], out: *mut u8, cap: usize) -> isize {
    if out.is_null() || bytes.len() > cap {
        return -1;
    }
    unsafe { std::ptr::copy_nonoverlapping(bytes.as_ptr(), out, bytes.len()) }
    bytes.len() as isize
}

/// # Safety
/// out must hold cap writable bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_godot_poll(out: *mut u8, cap: usize) -> isize {
    let Ok(mut b) = BRIDGE.lock() else { return -1 };
    if b.failed {
        return -1;
    }
    let Some(front) = b.events.front() else {
        return 0;
    };
    let n = unsafe { copy(front.as_bytes(), out, cap) };
    if n > 0 {
        b.events.pop_front();
    }
    n
}

/// # Safety
/// input must contain len readable bytes, without a trailing newline.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_godot_command(input: *const u8, len: usize) -> i32 {
    if input.is_null() || len == 0 || len >= MAX {
        return -1;
    }
    let Ok(msg) = std::str::from_utf8(unsafe { std::slice::from_raw_parts(input, len) }) else {
        return -1;
    };
    let Ok(mut b) = BRIDGE.lock() else { return -1 };
    if b.failed || b.commands.len() >= QUEUE || msg.contains(['\r', '\n', '\0']) {
        return -1;
    }
    b.commands.push_back(msg.to_owned());
    0
}

#[unsafe(no_mangle)]
pub extern "C" fn phub_godot_open(read: usize, write: usize) -> *mut c_void {
    if read == write {
        return std::ptr::null_mut();
    }
    Box::into_raw(Box::new(Pipe::new(read, write))).cast()
}

/// # Safety
/// handle must be live, exclusive and created by open. out holds cap writable bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_godot_read(handle: *mut c_void, out: *mut u8, cap: usize) -> isize {
    let Some(p) = (unsafe { handle.cast::<Pipe>().as_mut() }) else {
        return -1;
    };
    match p.next() {
        Ok(Some(bytes)) => unsafe { copy(&bytes, out, cap) },
        Ok(None) => 0,
        Err(()) => -1,
    }
}

/// # Safety
/// Exclusive handle as for read. input holds len readable bytes, including LF.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_godot_write(
    handle: *mut c_void,
    input: *const u8,
    len: usize,
) -> i32 {
    let Some(p) = (unsafe { handle.cast::<Pipe>().as_mut() }) else {
        return -1;
    };
    if input.is_null() || len > MAX {
        return -1;
    }
    if p.send(unsafe { std::slice::from_raw_parts(input, len) }) {
        0
    } else {
        -1
    }
}

/// # Safety
/// Pass a live handle once, after the last read/write and before closing FDs.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_godot_free(handle: *mut c_void) {
    if !handle.is_null() {
        unsafe {
            drop(Box::from_raw(handle.cast::<Pipe>()));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn game_can_only_publish_single_public_frames() {
        let mut b = Bridge::default();
        for bad in [
            "PHUB_ENGINE 4.4.1",
            "PHUB_FRAME fake",
            "PHUB_AGENT []",
            r#"PHUB_RIG {"id":"3","raw":"pump"}"#,
            r#"PHUB_RIG {"id":"3","raw":"authorizeAgent","owner":"faked"}"#,
            "PHUB_PUBLISH {}\nPHUB_RECEIPT {}",
            "model {}",
            "PHUB_RECEIPT {",
        ] {
            assert_eq!(b.exchange(bad.into()), "invalid");
        }
        assert_eq!(b.exchange("PHUB_AGENT {}".into()), "ok");
        assert_eq!(b.events.pop_front().unwrap(), "PHUB_AGENT {}");
        assert!(b.events.is_empty());
        let grant = r#"PHUB_RIG {"id":"1","raw":"authorizeAgent"}"#;
        assert_eq!(b.exchange(grant.into()), "ok");
        assert_eq!(b.events.pop_front().unwrap(), grant);
        b.commands.push_back("pause".into());
        assert_eq!(b.exchange(String::new()), "pause");
        assert_eq!(b.exchange(String::new()), "");
        for _ in 0..QUEUE {
            assert!(b.post("event".into()));
        }
        assert!(!b.post("overflow".into()));
        assert_eq!(b.exchange(String::new()), "close");
    }

    #[test]
    fn reviewed_desktop_and_ios_draw_markers_reach_the_host() {
        let mut bridge = Bridge::default();
        for frame in ["PHUB_FRAME 4.4.1", "PHUB_FRAME 4.7.3"] {
            assert_eq!(bridge.exchange(frame.into()), "ok");
            assert_eq!(bridge.events.pop_front().as_deref(), Some(frame));
        }
    }

    #[cfg(unix)]
    #[test]
    fn fragmented_and_buffered_lines_survive_nonblocking_reads() {
        use std::{
            io::{Read, Write},
            os::{fd::AsRawFd, unix::net::UnixStream},
        };
        let (mut peer, endpoint) = UnixStream::pair().unwrap();
        let tx = endpoint.try_clone().unwrap();
        let mut pipe = Pipe::new(endpoint.as_raw_fd() as usize, tx.as_raw_fd() as usize);
        peer.write_all(b"pau").unwrap();
        assert!(pipe.next().unwrap().is_none());
        peer.write_all(b"se\r\nresume\n").unwrap();
        assert_eq!(pipe.next().unwrap().unwrap(), b"pause");
        assert_eq!(pipe.next().unwrap().unwrap(), b"resume");
        assert!(pipe.send(b"close\n"));
        let mut buf = [0; 6];
        peer.read_exact(&mut buf).unwrap();
        assert_eq!(&buf, b"close\n");
        drop(peer);
        assert!(pipe.next().is_err());
        assert!(!pipe.send(b"resume\n"));
    }
}
