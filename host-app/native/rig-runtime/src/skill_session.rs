//! Pull adapter for async hosts. The worker owns the synchronous Rig stack.
//! It waits for host replies without holding Dart pointers or an isolate.
use super::*;
use std::sync::mpsc::{self, Receiver, Sender};

struct Pipe {
    events: Sender<Value>,
    replies: Receiver<Value>,
}
pub struct SkillSession {
    events: Receiver<Value>,
    replies: Sender<Value>,
    waiting: bool,
}

unsafe extern "C" fn forward(
    ctx: *mut c_void,
    input: *const u8,
    len: usize,
    out: *mut u8,
    cap: usize,
) -> isize {
    let pipe = unsafe { &*ctx.cast::<Pipe>() };
    let Ok(event) = serde_json::from_slice(unsafe { std::slice::from_raw_parts(input, len) })
    else {
        return -1;
    };
    if pipe.events.send(event).is_err() {
        return -1;
    }
    let Ok(reply) = pipe.replies.recv() else {
        return -1;
    };
    let bytes = reply.to_string();
    if bytes.len() > cap {
        return -1;
    }
    unsafe { std::ptr::copy_nonoverlapping(bytes.as_ptr(), out, bytes.len()) }
    bytes.len() as isize
}

/// # Safety
/// Input spans len readable bytes. Free the returned session once after its final step.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_skill_start(input: *const u8, len: usize) -> *mut SkillSession {
    let null = std::ptr::null_mut();
    if input.is_null() || len > LIMIT {
        return null;
    }
    let request = unsafe { std::slice::from_raw_parts(input, len) }.to_vec();
    if !serde_json::from_slice::<Value>(&request).is_ok_and(|v| v["mode"] == "skill") {
        return null;
    }
    let (send_event, events) = mpsc::channel();
    let (replies, recv_reply) = mpsc::channel();
    let worker = std::thread::Builder::new()
        .name("rig-skill".into())
        .spawn(move || {
            let mut pipe = Pipe {
                events: send_event,
                replies: recv_reply,
            };
            let mut out = vec![0u8; LIMIT];
            let n = unsafe {
                phub_rig_run(
                    request.as_ptr(),
                    request.len(),
                    (&mut pipe as *mut Pipe).cast(),
                    forward,
                    out.as_mut_ptr(),
                    LIMIT,
                )
            };
            if n > 0
                && let Ok(value) = serde_json::from_slice::<Value>(&out[..n as usize])
            {
                let _ = pipe.events.send(json!({"op":"done","value":value}));
            }
        });
    if worker.is_err() {
        return null;
    }
    Box::into_raw(Box::new(SkillSession {
        events,
        replies,
        waiting: false,
    }))
}

/// # Safety
/// Use a live exclusive session. First call has zero reply bytes. Subsequent
/// calls pass a readable JSON response. Output spans cap writable bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_skill_step(
    session: *mut SkillSession,
    input: *const u8,
    len: usize,
    out: *mut u8,
    cap: usize,
) -> isize {
    if session.is_null() || out.is_null() || len > LIMIT {
        return -1;
    }
    let s = unsafe { &mut *session };
    if s.waiting {
        if input.is_null() || len == 0 {
            return -1;
        }
        let Ok(reply) = serde_json::from_slice(unsafe { std::slice::from_raw_parts(input, len) })
        else {
            return -1;
        };
        if s.replies.send(reply).is_err() {
            return -1;
        }
    } else if len != 0 {
        return -1;
    }
    let Ok(event) = s.events.recv() else {
        return -1;
    };
    s.waiting = true;
    let bytes = event.to_string();
    if bytes.len() > cap {
        return -1;
    }
    unsafe { std::ptr::copy_nonoverlapping(bytes.as_ptr(), out, bytes.len()) }
    bytes.len() as isize
}

/// # Safety
/// The session must be live, exclusive and never used after this call.
/// Dropping the sender also unblocks a worker waiting on an abandoned request.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn phub_skill_free(session: *mut SkillSession) {
    if !session.is_null() {
        drop(unsafe { Box::from_raw(session) })
    }
}
