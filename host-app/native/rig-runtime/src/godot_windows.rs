//! Windows transport for the host and the Godot extension. Both borrow the
//! pipe handles for the session. The launcher owns them and sets PIPE_NOWAIT
//! on both writers before starting the game. Console output is never parsed.
use std::{ffi::c_void, io, ptr::null_mut};

const FILE_TYPE_PIPE: u32 = 3;
const ERROR_BROKEN_PIPE: i32 = 109;
const ERROR_PIPE_NOT_CONNECTED: i32 = 233;

#[link(name = "kernel32")]
unsafe extern "system" {
    fn GetFileType(file: usize) -> u32;
    fn SetHandleInformation(object: usize, mask: u32, flags: u32) -> i32;
    fn PeekNamedPipe(
        pipe: usize,
        buffer: *mut c_void,
        size: u32,
        read: *mut u32,
        available: *mut u32,
        left: *mut u32,
    ) -> i32;
    fn ReadFile(
        file: usize,
        data: *mut u8,
        size: u32,
        read: *mut u32,
        overlapped: *mut c_void,
    ) -> i32;
    fn WriteFile(
        file: usize,
        data: *const u8,
        size: u32,
        written: *mut u32,
        overlapped: *mut c_void,
    ) -> i32;
}

pub(super) fn engine_handles() -> (usize, usize) {
    fn inherited(key: &str) -> Option<usize> {
        let handle = std::env::var(key).ok()?.parse::<usize>().ok()?;
        // SAFETY: GetFileType validates the handle without taking ownership.
        (handle != 0 && handle != usize::MAX && unsafe { GetFileType(handle) } == FILE_TYPE_PIPE)
            .then_some(handle)
    }
    match (inherited("PHUB_GODOT_READ"), inherited("PHUB_GODOT_WRITE")) {
        (Some(read), Some(write)) if read != write => {
            // The two borrowed endpoints are private to this game, never to
            // a further child process. SAFETY: both Win32 handles are valid.
            const HANDLE_FLAG_INHERIT: u32 = 1;
            if unsafe {
                SetHandleInformation(read, HANDLE_FLAG_INHERIT, 0) != 0
                    && SetHandleInformation(write, HANDLE_FLAG_INHERIT, 0) != 0
            } {
                (read, write)
            } else {
                (0, 0)
            }
        }
        _ => (0, 0),
    }
}

fn read_error() -> io::Result<usize> {
    let error = io::Error::last_os_error();
    match error.raw_os_error() {
        Some(ERROR_BROKEN_PIPE | ERROR_PIPE_NOT_CONNECTED) => Ok(0),
        _ => Err(error),
    }
}

pub(super) fn read(handle: usize, buf: &mut [u8]) -> io::Result<usize> {
    if buf.is_empty() {
        return Ok(0);
    }
    let mut available = 0;
    // SAFETY: synchronous peek only fills the output byte count.
    if unsafe {
        PeekNamedPipe(
            handle,
            null_mut(),
            0,
            null_mut(),
            &mut available,
            null_mut(),
        )
    } == 0
    {
        return read_error();
    }
    if available == 0 {
        return Err(io::ErrorKind::WouldBlock.into());
    }
    // Each pipe has a single reader. Reading no more than the pending
    // byte count keeps a foreground poll from waiting for the next frame.
    let size = buf.len().min(available as usize) as u32;
    let mut count = 0;
    // SAFETY: the synchronous call borrows the writable slice for at most size bytes.
    if unsafe { ReadFile(handle, buf.as_mut_ptr(), size, &mut count, null_mut()) } == 0 {
        return read_error();
    }
    Ok(count as usize)
}

pub(super) fn write(handle: usize, bytes: &[u8]) -> io::Result<usize> {
    let size = u32::try_from(bytes.len()).map_err(|_| io::ErrorKind::InvalidInput)?;
    let mut written = 0;
    // SAFETY: the synchronous call borrows exactly the initialized input bytes.
    if unsafe { WriteFile(handle, bytes.as_ptr(), size, &mut written, null_mut()) } == 0 {
        return Err(io::Error::last_os_error());
    }
    // PIPE_NOWAIT byte pipes may accept a prefix or, when full, no data.
    // The shared queue retains precisely the unsent suffix.
    if written == 0 && size != 0 {
        return Err(io::ErrorKind::WouldBlock.into());
    }
    Ok(written as usize)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::windows::io::AsRawHandle;

    #[test]
    fn isolated_pipe_poll_round_trip_and_eof() {
        let (reader, writer) = std::io::pipe().unwrap();
        let read_handle = reader.as_raw_handle() as usize;
        let write_handle = writer.as_raw_handle() as usize;
        let mut buffer = [0; 8];
        assert_eq!(
            read(read_handle, &mut buffer).unwrap_err().kind(),
            io::ErrorKind::WouldBlock
        );
        assert_eq!(write(write_handle, b"one\ntwo\n").unwrap(), 8);
        assert_eq!(read(read_handle, &mut buffer[..3]).unwrap(), 3);
        assert_eq!(&buffer[..3], b"one");
        drop(writer);
        assert_eq!(read(read_handle, &mut buffer).unwrap(), 5);
        assert_eq!(&buffer[..5], b"\ntwo\n");
        assert_eq!(read(read_handle, &mut buffer).unwrap(), 0);
    }
}
