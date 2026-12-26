use crate::postprocess::Config;
use crate::streaming_asr::{MAX_EVENT_BYTES, Worker};
use crate::{Capture, MAX_INPUT, WAV_CAPACITY};
use std::ffi::{CStr, c_char};

struct Session {
    capture: Capture,
    asr: Option<Worker>,
    scratch: Vec<i16>,
}

#[unsafe(no_mangle)]
extern "C" fn subtitle_capture_create(rate: u32, diagnostics: u8) -> *mut Session {
    Capture::new(rate, diagnostics != 0).map_or(std::ptr::null_mut(), |capture| {
        Box::into_raw(Box::new(Session {
            capture,
            asr: None,
            scratch: Vec::new(),
        }))
    })
}

#[unsafe(no_mangle)]
unsafe extern "C" fn subtitle_capture_push(
    capture: *mut Session,
    data: *const i16,
    len: usize,
) -> i32 {
    if capture.is_null() || data.is_null() || len > MAX_INPUT {
        return -1;
    }
    // SAFETY: the Kotlin capture thread exclusively owns the live handle. JNI supplies
    // a distinct aligned C buffer initialized for `len` elements. Neither borrow escapes.
    let (capture, samples) = unsafe { (&mut *capture, std::slice::from_raw_parts(data, len)) };
    if let Some(asr) = &mut capture.asr {
        capture.scratch.clear();
        let rms = capture
            .capture
            .push_with(samples, |v| capture.scratch.push(v));
        asr.submit(&capture.scratch);
        rms.map_or(-1, |rms| rms as i32)
    } else {
        capture.capture.push(samples).map_or(-1, |rms| rms as i32)
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn subtitle_capture_snapshot(
    capture: *const Session,
    out: *mut u8,
    capacity: usize,
) -> usize {
    if capture.is_null() || out.is_null() || capacity != WAV_CAPACITY {
        return 0;
    }
    // SAFETY: the Kotlin capture thread exclusively owns the live handle; JNI supplies a
    // distinct, zeroed C allocation of exactly `capacity` bytes. No pointer is retained.
    let (capture, wav) = unsafe { (&*capture, std::slice::from_raw_parts_mut(out, capacity)) };
    capture.capture.snapshot_wav(wav).unwrap_or(0)
}

#[unsafe(no_mangle)]
unsafe extern "C" fn subtitle_capture_destroy(capture: *mut Session) {
    if !capture.is_null() {
        // SAFETY: the sole owning capture thread calls this once for each successful
        // `subtitle_capture_create`, after its last read or snapshot.
        drop(unsafe { Box::from_raw(capture) });
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn subtitle_capture_enable_asr(
    handle: *mut Session,
    path: *const c_char,
    mode: i32,
    source: i32,
    target: i32,
    profile: i32,
    local: u8,
    refine: u8,
    allow_cloud_draft: u8,
) -> u8 {
    if handle.is_null() || path.is_null() {
        return 0;
    }
    // SAFETY: the owning capture thread supplies a live exclusive handle and a JVM-owned
    // NUL-terminated path, which stays valid and readable until this call returns.
    let (session, path) = unsafe { (&mut *handle, CStr::from_ptr(path)) };
    let Ok(path) = path.to_str() else {
        return 0;
    };
    if session.asr.is_some() {
        return 0;
    }
    if !(0..=2).contains(&mode)
        || !(0..=5).contains(&source)
        || !(0..=5).contains(&target)
        || !(0..=2).contains(&profile)
    {
        return 0;
    }
    let dir = std::path::Path::new(path);
    let Some(root) = dir.parent() else {
        return 0;
    };
    session.asr = Worker::start(
        dir,
        Config {
            mode: mode as u8,
            target: target as u8,
            source: source as u8,
            local: (local != 0).then(|| root.join("mt-plamo/model.gguf")),
            refine: (refine != 0).then(|| root.join("final-sense")),
            allow_cloud_draft: allow_cloud_draft != 0,
            boundary: profile as u8,
        },
    );
    if session.asr.is_some() {
        session.scratch.reserve(MAX_INPUT);
    }
    u8::from(session.asr.is_some())
}

#[unsafe(no_mangle)]
unsafe extern "C" fn subtitle_capture_poll_asr(
    handle: *const Session,
    out: *mut u8,
    capacity: usize,
) -> usize {
    if handle.is_null() || out.is_null() || capacity != MAX_EVENT_BYTES {
        return 0;
    }
    // SAFETY: owning capture thread supplies the live handle and a distinct initialized
    // C stack buffer of `capacity` bytes. Poll only borrows these during this call.
    let (session, output) = unsafe { (&*handle, std::slice::from_raw_parts_mut(out, capacity)) };
    let Some(event) = session.asr.as_ref().and_then(Worker::poll) else {
        return 0;
    };
    let bytes = event.as_bytes();
    let Some(dest) = output.get_mut(..bytes.len()) else {
        return 0;
    };
    dest.copy_from_slice(bytes);
    bytes.len()
}

#[unsafe(no_mangle)]
unsafe extern "C" fn subtitle_cloud_result(
    handle: *const Session,
    id: u64,
    bytes: *const u8,
    len: usize,
    done: u8,
) {
    if handle.is_null() || bytes.is_null() || len > 16384 {
        return;
    }
    // SAFETY: the sole Kotlin owner holds the session here; C pins `len` bytes until return.
    let (session, data) = unsafe { (&*handle, std::slice::from_raw_parts(bytes, len)) };
    if let Some(worker) = &session.asr {
        worker.cloud(id, String::from_utf8_lossy(data).into_owned(), done != 0);
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn subtitle_cloud_draft_result(
    handle: *const Session,
    request_id: u64,
    bytes: *const u8,
    len: usize,
    done: u8,
) {
    if handle.is_null() || bytes.is_null() || len > 16384 || request_id == 0 {
        return;
    }
    // SAFETY: Kotlin 是会话唯一持有者，传入固定长度缓冲区；调用返回前不保留指针。
    let (session, data) = unsafe { (&*handle, std::slice::from_raw_parts(bytes, len)) };
    if let Some(worker) = &session.asr {
        worker.cloud_draft(
            request_id,
            String::from_utf8_lossy(data).into_owned(),
            done != 0,
        );
    }
}
