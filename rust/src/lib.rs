mod capture;
pub use capture::{Capture, MAX_INPUT, WAV_CAPACITY};

#[cfg(any(target_os = "android", test))]
mod event_queue;

#[cfg(target_os = "android")]
mod android_ffi;

#[cfg(target_os = "android")]
mod streaming_asr;

#[cfg(target_os = "android")]
mod final_asr;
#[cfg(target_os = "android")]
mod postprocess;
#[cfg(any(target_os = "android", test))]
mod translation;
