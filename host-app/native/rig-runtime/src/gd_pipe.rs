//! Android gives each authorized game one connected AF_UNIX socket on launch.
//! Its two endpoints have one writer and one reader each. Requests and replies
//! are length-prefixed. The only permitted out-of-band byte is CANCEL. A client
//! drains its reply before starting another turn, including after cancellation.
use crate::{Exchange, llama, phub_game_run};
use serde_json::Value;
use std::{
    ffi::c_void,
    io::{self, Read, Write},
    os::{
        fd::{AsRawFd, BorrowedFd},
        unix::net::UnixStream,
    },
    time::{Duration, Instant},
};
const MAX: usize = 65536;
const CANCEL: u8 = 255;
const INVALID: &[u8] = br#"{"error":"invalid_request"}"#;
const CANCELLED: &[u8] = br#"{"error":"cancelled"}"#;
const FAILED: &[u8] = br#"{"error":"inference_failed"}"#;

fn socket(fd: i32) -> io::Result<UnixStream> {
    if fd < 0 {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    // SAFETY: Kotlin holds the original PFD through the entire synchronous call.
    Ok(UnixStream::from(
        unsafe { BorrowedFd::borrow_raw(fd) }.try_clone_to_owned()?,
    ))
}
fn write_frame(s: &mut UnixStream, bytes: &[u8]) -> io::Result<()> {
    if bytes.is_empty() || bytes.len() > MAX {
        return Err(io::ErrorKind::InvalidData.into());
    }
    s.write_all(&(bytes.len() as u32).to_be_bytes())?;
    s.write_all(bytes)
}
fn read_frame(s: &mut UnixStream) -> io::Result<Vec<u8>> {
    let mut head = [0; 4];
    // A cancel can race with a result already written by the server.
    loop {
        s.read_exact(&mut head[..1])?;
        if head[0] != CANCEL {
            break;
        }
    }
    s.read_exact(&mut head[1..])?;
    let n = u32::from_be_bytes(head) as usize;
    if !(1..=MAX).contains(&n) {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut body = vec![0; n];
    s.read_exact(&mut body)?;
    Ok(body)
}
fn peek(fd: i32) -> io::Result<Option<u8>> {
    let mut byte = 0u8;
    // SAFETY: no consumption or ownership change, just peek at one byte.
    let n = unsafe {
        libc::recv(
            fd,
            (&mut byte as *mut u8).cast(),
            1,
            libc::MSG_PEEK | libc::MSG_DONTWAIT,
        )
    };
    if n == 1 {
        return Ok(Some(byte));
    }
    if n == 0 {
        return Err(io::ErrorKind::UnexpectedEof.into());
    }
    let err = io::Error::last_os_error();
    if matches!(
        err.kind(),
        io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
    ) {
        Ok(None)
    } else {
        Err(err)
    }
}
fn grant(config: &[u8]) -> Option<Value> {
    let v: Value = serde_json::from_slice(config).ok()?;
    match v["engine"].as_str()? {
        "local" if v["path"].is_string() && v["profile"].is_string() => Some(v),
        "custom" | "cloud" => Some(v),
        _ => None,
    }
}

fn bind(raw: &[u8], grant: &Value) -> Option<Vec<u8>> {
    let mut v: Value = serde_json::from_slice(raw).ok()?;
    let allowed = [
        "op",
        "task",
        "name",
        "persona",
        "description",
        "override",
        "event",
        "context",
        "previous",
        "instruction",
        "actions",
    ];
    if !v.as_object()?.keys().all(|k| allowed.contains(&k.as_str())) || v["op"] != "turn" {
        return None;
    }
    match v["task"].as_str()? {
        "decision" if (1..=12).contains(&v["actions"].as_array()?.len()) => (),
        "companion" if v.get("actions").is_none() => (),
        _ => return None,
    }
    for key in ["engine", "path", "profile"] {
        if let Some(value) = grant.get(key) {
            v[key] = value.clone();
        }
    }
    serde_json::to_vec(&v).ok()
}

struct Endpoint {
    fd: i32,
    ctx: *mut c_void,
    callback: Exchange,
}
unsafe extern "C" fn provider(
    raw: *mut c_void,
    data: *const u8,
    len: usize,
    out: *mut u8,
    cap: usize,
) -> isize {
    let e = unsafe { &*raw.cast::<Endpoint>() };
    // Only the server can bind credentials. A cancelled/closed peer may no
    // longer enter a model callback even if its last frame was valid.
    if !matches!(peek(e.fd), Ok(None)) {
        return -1;
    }
    unsafe { (e.callback)(e.ctx, data, len, out, cap) }
}
fn serve(
    mut s: UnixStream,
    grant: Value,
    api: *const llama::Api,
    ctx: *mut c_void,
    callback: Exchange,
) -> io::Result<()> {
    let mut endpoint = Endpoint {
        fd: s.as_raw_fd(),
        ctx,
        callback,
    };
    let mut reply = vec![0; MAX];
    loop {
        let frame = read_frame(&mut s)?;
        let Some(input) = bind(&frame, &grant) else {
            write_frame(&mut s, INVALID)?;
            continue;
        };
        let n = unsafe {
            phub_game_run(
                input.as_ptr(),
                input.len(),
                api,
                (&mut endpoint as *mut Endpoint).cast(),
                Some(provider),
                reply.as_mut_ptr(),
                reply.len(),
            )
        };
        let answer = if n > 0 && n as usize <= reply.len() {
            &reply[..n as usize]
        } else {
            FAILED
        };
        write_frame(&mut s, answer)?;
    }
}

fn request(mut s: UnixStream, raw: &[u8], cancelled: impl Fn() -> bool) -> io::Result<Vec<u8>> {
    if raw.is_empty() || raw.len() > MAX {
        return Ok(INVALID.to_vec());
    }
    if cancelled() {
        return Ok(CANCELLED.to_vec());
    }
    write_frame(&mut s, raw)?;
    let deadline = Instant::now() + Duration::from_secs(65);
    let mut cancelling = false;
    loop {
        if !cancelling && cancelled() {
            s.write_all(&[CANCEL])?;
            cancelling = true;
        }
        if Instant::now() >= deadline {
            s.shutdown(std::net::Shutdown::Both)?;
            return Ok(CANCELLED.to_vec());
        }
        let mut p = libc::pollfd {
            fd: s.as_raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: p is a live single-element poll array. Socket lives until return.
        match unsafe { libc::poll(&mut p, 1, 25) } {
            0 => continue,
            -1 => {
                let err = io::Error::last_os_error();
                if err.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                return Err(err);
            }
            _ => break,
        }
    }
    let reply = read_frame(&mut s)?;
    if cancelling || cancelled() {
        Ok(CANCELLED.to_vec())
    } else {
        Ok(reply)
    }
}

/// # Safety
/// Borrow a live session descriptor, config, synchronous callback and optional
/// model table for the duration of the server loop, on this thread only.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_godot_serve(
    fd: i32,
    config: *const u8,
    len: usize,
    api: *const llama::Api,
    ctx: *mut c_void,
    cb: Exchange,
) {
    if config.is_null() || len > MAX {
        return;
    }
    let Some(g) = grant(unsafe { std::slice::from_raw_parts(config, len) }) else {
        return;
    };
    if let Ok(s) = socket(fd) {
        let _ = serve(s, g, api, ctx, cb);
    }
}
/// # Safety
/// Borrow an exclusive client end. Input and output buffers must be valid and
/// disjoint, and ctx/callback valid until the synchronous response is read.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_godot_request(
    fd: i32,
    data: *const u8,
    len: usize,
    ctx: *mut c_void,
    cb: Exchange,
    out: *mut u8,
    cap: usize,
) -> isize {
    if data.is_null() || out.is_null() || len > MAX {
        return -1;
    }
    let raw = unsafe { std::slice::from_raw_parts(data, len) };
    let cancelled = || {
        let msg = br#"{"op":"cancelled"}"#;
        let mut status = [0u8; 128];
        let n = unsafe {
            cb(
                ctx,
                msg.as_ptr(),
                msg.len(),
                status.as_mut_ptr(),
                status.len(),
            )
        };
        !(1..=128).contains(&n)
            || !serde_json::from_slice::<Value>(&status[..n as usize])
                .is_ok_and(|v| v["cancelled"] == false)
    };
    let result = socket(fd).and_then(|s| request(s, raw, cancelled));
    if result.is_err() {
        phub_godot_shutdown(fd)
    }
    let reply = result.as_deref().unwrap_or(CANCELLED);
    if reply.len() > cap {
        return -1;
    }
    unsafe { std::ptr::copy_nonoverlapping(reply.as_ptr(), out, reply.len()) }
    reply.len() as isize
}

#[unsafe(no_mangle)]
pub extern "C" fn phub_godot_shutdown(fd: i32) {
    if fd >= 0 {
        unsafe {
            libc::shutdown(fd, libc::SHUT_RDWR);
        }
    }
}

/// # Safety
/// The calling thread owns a live host callback and borrows the server end.
/// The watcher only peeks, including while the model provider blocks in HTTP.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_godot_watch(
    fd: i32,
    ctx: *mut c_void,
    cancel: unsafe extern "C" fn(*mut c_void),
) {
    let mut p = libc::pollfd {
        fd,
        events: libc::POLLIN,
        revents: 0,
    };
    loop {
        // Do not wake a worker while no request or cancellation is pending.
        if unsafe { libc::poll(&mut p, 1, -1) } < 0 {
            if io::Error::last_os_error().kind() == io::ErrorKind::Interrupted {
                continue;
            }
            unsafe { cancel(ctx) };
            break;
        }
        match peek(fd) {
            Err(_) => {
                unsafe { cancel(ctx) };
                break;
            }
            Ok(Some(CANCEL)) => unsafe { cancel(ctx) },
            _ => (),
        }
        std::thread::sleep(Duration::from_millis(20))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn game_pipe_accepts_display_fields_without_private_chat_data() {
        let grant = grant(br#"{"engine":"local","path":"/verified","profile":"qwen"}"#).unwrap();
        let mut input = serde_json::json!({"op":"turn","task":"decision","name":"小皮",
            "description":"角色简介","persona":"","override":"用户修改","event":"开始",
            "actions":[{"id":"move_left","label":"左"}]});
        let encode = |value: &Value| bind(&serde_json::to_vec(value).unwrap(), &grant);
        let bound: Value = serde_json::from_slice(&encode(&input).unwrap()).unwrap();
        assert_eq!(bound["description"], "角色简介");
        for key in [
            "scenario", "greeting", "history", "memories", "tools", "owner",
        ] {
            input[key] = Value::String("private".into());
            assert!(encode(&input).is_none());
            input.as_object_mut().unwrap().remove(key);
        }
    }

    #[test]
    fn only_host_grant_selects_inference() {
        let config = grant(br#"{"engine":"local","path":"/verified","profile":"qwen"}"#).unwrap();
        for bad in [
            r#"{"op":"turn","task":"companion","engine":"cloud"}"#,
            r#"{"op":"turn","task":"companion","path":"/other"}"#,
            r#"{"op":"turn","task":"decision","actions":[]}"#,
            r#"{"op":"session","action":"begin","active":true}"#,
            r#"{"op":"turn","task":"companion","state":{},"ticket":1}"#,
            r#"{"op":"tool","task":"companion"}"#,
        ] {
            assert!(bind(bad.as_bytes(), &config).is_none());
        }
        let bytes = bind(br#"{"op":"turn","task":"companion"}"#, &config).unwrap();
        let bound: Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(bound["path"], "/verified");
        assert_eq!(bound["engine"], "local");
    }

    #[test]
    fn cancelled_response_is_drained_before_next_request() {
        let (client, mut server) = UnixStream::pair().unwrap();
        server
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let other = std::thread::spawn(move || {
            assert_eq!(read_frame(&mut server).unwrap(), b"first");
            let mut buf = [0];
            server.read_exact(&mut buf).unwrap();
            assert_eq!(buf, [CANCEL]);
            write_frame(&mut server, b"stale").unwrap();
            assert_eq!(read_frame(&mut server).unwrap(), b"second");
            write_frame(&mut server, b"current").unwrap();
        });
        let sent = std::cell::Cell::new(false);
        assert_eq!(
            request(client.try_clone().unwrap(), b"first", || sent.replace(true)).unwrap(),
            CANCELLED
        );
        assert_eq!(request(client, b"second", || false).unwrap(), b"current");
        other.join().unwrap();
    }

    #[test]
    fn stale_cancel_is_skipped_and_bad_length_rejected() {
        let (mut client, mut server) = UnixStream::pair().unwrap();
        client.write_all(&[CANCEL]).unwrap();
        write_frame(&mut client, b"ok").unwrap();
        assert_eq!(read_frame(&mut server).unwrap(), b"ok");
        client.write_all(&(MAX as u32 + 1).to_be_bytes()).unwrap();
        assert_eq!(
            read_frame(&mut server).unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );
    }
}
