use crate::boundary::{BoundaryGate, BoundaryPolicy};
use crate::event_queue::EventQueue;
pub(crate) use crate::event_queue::MAX_EVENT_BYTES;
use crate::postprocess::{Config, DraftHandle, DraftService, Lane, PostWorker};
use std::ffi::{CStr, CString, c_char, c_void};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, SyncSender, TrySendError};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Instant;

const SAMPLE_RATE: i32 = 16_000;
const AUDIO_CAPACITY: usize = 24;
type Opaque = *const c_void;

unsafe extern "C" {
    fn subtitle_sherpa_recognizer(
        e: *const c_char,
        d: *const c_char,
        j: *const c_char,
        t: *const c_char,
    ) -> Opaque;
    fn subtitle_sherpa_vad(model: *const c_char, min_silence_seconds: f32) -> Opaque;
    fn subtitle_sherpa_result_text(result: Opaque) -> *const c_char;
    fn SherpaOnnxCreateOnlineStream(rec: Opaque) -> Opaque;
    fn SherpaOnnxDestroyOnlineRecognizer(rec: Opaque);
    fn SherpaOnnxDestroyOnlineStream(stream: Opaque);
    fn SherpaOnnxDestroyVoiceActivityDetector(vad: Opaque);
    fn SherpaOnnxOnlineStreamAcceptWaveform(
        stream: Opaque,
        hz: i32,
        samples: *const f32,
        count: i32,
    );
    fn SherpaOnnxIsOnlineStreamReady(rec: Opaque, stream: Opaque) -> i32;
    fn SherpaOnnxDecodeOnlineStream(rec: Opaque, stream: Opaque);
    fn SherpaOnnxGetOnlineStreamResult(rec: Opaque, stream: Opaque) -> Opaque;
    fn SherpaOnnxDestroyOnlineRecognizerResult(result: Opaque);
    fn SherpaOnnxOnlineStreamIsEndpoint(rec: Opaque, stream: Opaque) -> i32;
    fn SherpaOnnxOnlineStreamReset(rec: Opaque, stream: Opaque);
    fn SherpaOnnxVoiceActivityDetectorAcceptWaveform(vad: Opaque, samples: *const f32, count: i32);
    fn SherpaOnnxVoiceActivityDetectorDetected(vad: Opaque) -> i32;
    fn SherpaOnnxVoiceActivityDetectorEmpty(vad: Opaque) -> i32;
    fn SherpaOnnxVoiceActivityDetectorPop(vad: Opaque);
}

struct Vad(Opaque);

impl Vad {
    fn segment_ended(&self, samples: &[f32]) -> bool {
        // SAFETY: the worker exclusively owns the detector; samples live until the call returns.
        unsafe {
            SherpaOnnxVoiceActivityDetectorAcceptWaveform(
                self.0,
                samples.as_ptr(),
                samples.len() as i32,
            );
            let mut ended = false;
            while SherpaOnnxVoiceActivityDetectorEmpty(self.0) == 0 {
                SherpaOnnxVoiceActivityDetectorPop(self.0);
                ended = true;
            }
            // If fresh speech is already detected, prefer preserving the ongoing partial.
            ended && SherpaOnnxVoiceActivityDetectorDetected(self.0) == 0
        }
    }
    fn is_speech(&self) -> bool {
        // SAFETY: detector is live and only accessed by its worker.
        unsafe { SherpaOnnxVoiceActivityDetectorDetected(self.0) != 0 }
    }
}

impl Drop for Vad {
    fn drop(&mut self) {
        // SAFETY: this wrapper is the sole owner, constructed only for a non-null handle.
        unsafe { SherpaOnnxDestroyVoiceActivityDetector(self.0) }
    }
}

struct StreamingAsr {
    rec: Opaque,
    stream: Opaque,
    last: String,
    gate: BoundaryGate,
    vad: Vad,
    seq: u64,
    segment: Vec<i16>,
    started: Instant,
}

impl StreamingAsr {
    fn load(dir: &Path, policy: BoundaryPolicy) -> Option<Self> {
        let path = |name| CString::new(dir.join(name).as_os_str().as_encoded_bytes()).ok();
        let encoder = path("encoder.onnx")?;
        let decoder = path("decoder.onnx")?;
        let joiner = path("joiner.onnx")?;
        let tokens = path("tokens.txt")?;
        let vad_path = path("silero_vad.onnx")?;
        // SAFETY: the upstream factories copy their configs during creation; all paths are
        // non-null, NUL-terminated and live during calls. Android validates files before init.
        unsafe {
            let vad_ptr = subtitle_sherpa_vad(vad_path.as_ptr(), policy.min_silence_seconds());
            if vad_ptr.is_null() {
                return None;
            }
            let vad = Vad(vad_ptr);
            let rec = subtitle_sherpa_recognizer(
                encoder.as_ptr(),
                decoder.as_ptr(),
                joiner.as_ptr(),
                tokens.as_ptr(),
            );
            if rec.is_null() {
                return None;
            }
            let stream = SherpaOnnxCreateOnlineStream(rec);
            if stream.is_null() {
                SherpaOnnxDestroyOnlineRecognizer(rec);
                return None;
            }
            Some(Self {
                rec,
                stream,
                last: String::new(),
                gate: BoundaryGate::new(policy.tuning.tail_samples),
                vad,
                seq: 0,
                segment: Vec::new(),
                started: Instant::now(),
            })
        }
    }

    fn step(
        &mut self,
        pcm: &[f32],
        results: &Results,
        cancelled: &AtomicBool,
        lane: Option<&Lane>,
        draft: Option<&DraftHandle>,
    ) {
        // 只有 Silero VAD 报告真实段结束才启动尾窗；阈值由句界档位决定，默认与 Alpha1 相同。
        // 尾窗期间重新检测到语音会取消倒计时，避免抢在下一句开头前切成两条。
        let tail_end =
            self.gate
                .observe(self.vad.segment_ended(pcm), self.vad.is_speech(), pcm.len());
        // SAFETY: rec/stream are valid and exclusively used on this thread. The waveform
        // call consumes the correctly sized slice during the call.
        let (decoded, endpoint) = unsafe {
            SherpaOnnxOnlineStreamAcceptWaveform(
                self.stream,
                SAMPLE_RATE,
                pcm.as_ptr(),
                pcm.len() as i32,
            );
            let mut decoded = false;
            while !cancelled.load(Ordering::Relaxed)
                && SherpaOnnxIsOnlineStreamReady(self.rec, self.stream) != 0
            {
                SherpaOnnxDecodeOnlineStream(self.rec, self.stream);
                decoded = true;
            }
            (
                decoded,
                SherpaOnnxOnlineStreamIsEndpoint(self.rec, self.stream) != 0,
            )
        };
        if cancelled.load(Ordering::Relaxed) {
            return;
        }
        let ended = endpoint || tail_end;
        if decoded || ended {
            let text = self.text();
            let now_ms = self.started.elapsed().as_millis().min(u64::MAX as u128) as u64;
            if ended {
                let samples = std::mem::take(&mut self.segment);
                if !text.is_empty() {
                    self.seq += 1;
                    let tagged = draft
                        .and_then(|service| service.finalize(self.seq, &text, now_ms))
                        .map(|(utterance, revision)| {
                            format!("{}\tu={utterance}\tr={revision}\t{text}", self.seq)
                        });
                    emit(
                        results,
                        "F",
                        tagged
                            .as_deref()
                            .unwrap_or(&format!("{}\t{text}", self.seq)),
                    );
                    if let Some(post) = lane {
                        post.submit(self.seq, text, samples);
                    }
                } else if let Some(service) = draft {
                    // 空端点同样结束本轮临时段的生命周期；下一轮 P 必须获得新的独立 ID。
                    service.endpoint_reset();
                }
                // SAFETY: both handles are valid and exclusively used on this worker.
                unsafe { SherpaOnnxOnlineStreamReset(self.rec, self.stream) };
                self.last.clear();
                self.gate.clear();
            } else if !text.is_empty() && text != self.last {
                let tagged = draft
                    .and_then(|service| service.partial(&text, now_ms))
                    .map(|(utterance, revision)| format!("u={utterance}\tr={revision}\t{text}"));
                emit(results, "P", tagged.as_deref().unwrap_or(&text));
                self.last = text;
            }
        }
    }

    fn text(&self) -> String {
        // SAFETY: live owning handles, result text is owned by the result and copied before
        // it is destroyed. Null returns do not produce text.
        unsafe {
            let result = SherpaOnnxGetOnlineStreamResult(self.rec, self.stream);
            if result.is_null() {
                return String::new();
            }
            let ptr = subtitle_sherpa_result_text(result);
            let text = if ptr.is_null() {
                String::new()
            } else {
                CStr::from_ptr(ptr).to_string_lossy().trim().to_owned()
            };
            SherpaOnnxDestroyOnlineRecognizerResult(result);
            text
        }
    }
}

impl Drop for StreamingAsr {
    fn drop(&mut self) {
        // SAFETY: initialized handles are owned by this worker; destroy stream before recognizer.
        unsafe {
            SherpaOnnxDestroyOnlineStream(self.stream);
            SherpaOnnxDestroyOnlineRecognizer(self.rec);
        }
    }
}

pub(crate) type Results = Mutex<EventQueue>;

pub(crate) fn emit(results: &Results, kind: &str, text: &str) {
    if let Ok(mut entries) = results.lock() {
        entries.emit(kind, text);
    }
}

pub struct Worker {
    audio: Option<SyncSender<Box<[i16]>>>,
    results: Arc<Results>,
    cancelled: Arc<AtomicBool>,
    thread: Option<JoinHandle<()>>,
    post: Option<PostWorker>,
    draft: Option<DraftService>,
    draft_handle: Option<DraftHandle>,
}

impl Worker {
    pub fn start(dir: &Path, cfg: Config) -> Option<Self> {
        let boundary = BoundaryPolicy::for_profile(cfg.boundary)?;
        let dir = dir.to_path_buf();
        let (audio, input) = mpsc::sync_channel::<Box<[i16]>>(AUDIO_CAPACITY);
        let (boot_tx, boot_rx) = mpsc::sync_channel(0);
        let results = Arc::new(Results::default());
        let draft = DraftService::start(cfg.clone(), Arc::clone(&results));
        let draft_handle = draft.as_ref().map(DraftService::handle);
        let post = if cfg.mode == 0 && cfg.refine.is_none() {
            None
        } else {
            PostWorker::start(cfg, Arc::clone(&results), draft_handle.clone())
        };
        let lane = post.as_ref().map(|p| Arc::clone(&p.lane));
        let cancelled = Arc::new(AtomicBool::new(false));
        let (flags, events) = (Arc::clone(&cancelled), Arc::clone(&results));
        let asr_draft_handle = draft_handle.clone();
        let thread = thread::Builder::new()
            .name("subtitle-asr".to_owned())
            .spawn(move || {
                let mut model = StreamingAsr::load(&dir, boundary);
                if boot_tx.send(model.is_some()).is_err() {
                    return;
                }
                let Some(ref mut model) = model else {
                    return;
                };
                let mut normalized = Vec::with_capacity(crate::MAX_INPUT);
                while let Ok(pcm) = input.recv() {
                    if flags.load(Ordering::Relaxed) {
                        break;
                    }
                    normalized.clear();
                    normalized.extend(pcm.iter().map(|&v| f32::from(v) / 32768.0));
                    if lane.as_ref().is_some_and(|p| p.need_audio)
                        && model.segment.len() + pcm.len() <= 30 * 16000
                    {
                        model.segment.extend_from_slice(&pcm);
                    }
                    model.step(
                        &normalized,
                        &events,
                        &flags,
                        lane.as_deref(),
                        asr_draft_handle.as_ref(),
                    );
                }
            })
            .ok()?;
        let worker = Self {
            audio: Some(audio),
            results,
            cancelled,
            thread: Some(thread),
            post,
            draft,
            draft_handle,
        };
        if boot_rx.recv().ok()? {
            Some(worker)
        } else {
            None
        }
    }

    pub fn submit(&mut self, pcm: &[i16]) {
        if pcm.is_empty() {
            return;
        }
        if let Some(sender) = &self.audio {
            let code = match sender.try_send(pcm.into()) {
                Ok(()) => return,
                Err(TrySendError::Full(_)) => "overloaded",
                Err(TrySendError::Disconnected(_)) => "worker_closed",
            };
            self.cancelled.store(true, Ordering::Relaxed);
            self.audio = None;
            emit(&self.results, "E", code);
        }
    }

    pub fn poll(&self) -> Option<String> {
        self.results.try_lock().ok()?.pop_front()
    }

    pub fn cloud(&self, id: u64, text: String, done: bool) {
        if let Some(post) = &self.post {
            post.lane.cloud_result(id, text, done);
        }
    }

    pub fn cloud_draft(&self, id: u64, text: String, done: bool) {
        if let Some(draft) = &self.draft_handle {
            draft.cloud_result(id, text, done);
        }
    }
}

impl Drop for Worker {
    fn drop(&mut self) {
        self.cancelled.store(true, Ordering::Relaxed);
        self.audio.take();
        self.draft.take();
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}
