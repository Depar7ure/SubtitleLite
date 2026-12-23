//! Optional blocking second pass. Construct, call and drop on the same background worker.
use std::ffi::{CStr, CString, c_char, c_void};
use std::path::Path;

const SAMPLE_RATE: usize = 16_000;
type Opaque = *const c_void;

unsafe extern "C" {
    fn subtitle_sherpa_final_recognizer(model: *const c_char, tokens: *const c_char) -> Opaque;
    fn subtitle_sherpa_final_text(result: Opaque) -> *const c_char;
    fn SherpaOnnxDestroyOfflineRecognizer(rec: Opaque);
    fn SherpaOnnxCreateOfflineStream(rec: Opaque) -> Opaque;
    fn SherpaOnnxDestroyOfflineStream(stream: Opaque);
    fn SherpaOnnxAcceptWaveformOffline(stream: Opaque, hz: i32, samples: *const f32, count: i32);
    fn SherpaOnnxDecodeOfflineStream(rec: Opaque, stream: Opaque);
    fn SherpaOnnxGetOfflineStreamResult(stream: Opaque) -> Opaque;
    fn SherpaOnnxDestroyOfflineRecognizerResult(result: Opaque);
}

/// The raw handle intentionally makes the recognizer neither Send nor Sync.
pub struct FinalAsr(Opaque);

impl FinalAsr {
    /// Call only when enabled, with the private directory SHA-256 verified by ModelPack.
    /// Recheck size and type in case the files disappeared before the worker started.
    pub fn load(dir: &Path) -> Option<Self> {
        if !dir.is_absolute() || !dir.symlink_metadata().ok()?.is_dir() {
            return None;
        }
        let path = |name: &str, size: u64| {
            let file = dir.join(name);
            let meta = file.symlink_metadata().ok()?;
            if !meta.is_file() || meta.len() != size {
                return None;
            }
            CString::new(file.as_os_str().as_encoded_bytes()).ok()
        };
        let model = path("model.int8.onnx", 239_233_841)?;
        let tokens = path("tokens.txt", 315_894)?;
        // SAFETY: both C strings remain alive while the factory copies its config.
        let rec = unsafe { subtitle_sherpa_final_recognizer(model.as_ptr(), tokens.as_ptr()) };
        if rec.is_null() { None } else { Some(Self(rec)) }
    }

    /// Takes a complete mono PCM16 segment. On failure keep the streaming transcript.
    pub fn refine(&self, pcm: &[i16]) -> Option<String> {
        // Skip sub-100 ms fragments and oversized segments rather than transcribing a prefix.
        if !(SAMPLE_RATE / 10..=SAMPLE_RATE * 30).contains(&pcm.len()) {
            return None;
        }
        let samples: Vec<f32> = pcm.iter().map(|&s| f32::from(s) / 32768.0).collect();
        // SAFETY: this thread owns the live recognizer. Each fresh stream receives one
        // bounded waveform, valid for the entire decode. Copy text before freeing its
        // result, then release the stream regardless of empty, invalid or missing text.
        unsafe {
            let stream = SherpaOnnxCreateOfflineStream(self.0);
            if stream.is_null() {
                return None;
            }
            SherpaOnnxAcceptWaveformOffline(
                stream,
                SAMPLE_RATE as i32,
                samples.as_ptr(),
                samples.len() as i32,
            );
            SherpaOnnxDecodeOfflineStream(self.0, stream);
            let result = SherpaOnnxGetOfflineStreamResult(stream);
            let mut text = None;
            if !result.is_null() {
                let ptr = subtitle_sherpa_final_text(result);
                if !ptr.is_null() {
                    text = CStr::from_ptr(ptr)
                        .to_str()
                        .ok()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(str::to_owned);
                }
                SherpaOnnxDestroyOfflineRecognizerResult(result);
            }
            SherpaOnnxDestroyOfflineStream(stream);
            text
        }
    }
}

impl Drop for FinalAsr {
    fn drop(&mut self) {
        // SAFETY: only a successful factory call constructs Self; no streams outlive refine.
        unsafe { SherpaOnnxDestroyOfflineRecognizer(self.0) }
    }
}
