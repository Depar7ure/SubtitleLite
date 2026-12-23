use crate::final_asr::FinalAsr;
use crate::streaming_asr::{Results, emit};
use crate::translation::{TranslationManager, prompt};
use std::ffi::{CString, c_char, c_void};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

unsafe extern "C" {
    fn plamo_open(path: *const c_char) -> *mut c_void;
    fn plamo_close(model: *mut c_void);
    fn plamo_begin(model: *mut c_void, prompt: *const u8, size: i32) -> bool;
    fn plamo_next(model: *mut c_void, piece: *mut u8, cap: i32) -> i32;
}

struct Local(*mut c_void);

impl Local {
    fn open(path: &Path) -> Option<Self> {
        let path = CString::new(path.as_os_str().as_encoded_bytes()).ok()?;
        // SAFETY: only a SHA-checked private GGUF is selected; factory consumes the path now.
        let p = unsafe { plamo_open(path.as_ptr()) };
        if p.is_null() { None } else { Some(Self(p)) }
    }

    fn translate(&self, text: &str, target: u8, id: u64, lane: &Lane) -> Option<String> {
        let start = Instant::now();
        let prompt = prompt(text, target);
        // SAFETY: the engine is exclusively owned by this worker and input lives through prefill.
        if !unsafe { plamo_begin(self.0, prompt.as_ptr(), prompt.len() as i32) } {
            return None;
        }
        let mut bytes = Vec::with_capacity(512);
        let mut sent = 0;
        let mut piece = [0u8; 1024];
        for _ in 0..160 {
            if !lane.current(id) || start.elapsed() > Duration::from_secs(18) {
                return None;
            }
            // SAFETY: engine is live, C writes no more than piece.len() and does not retain it.
            let n = unsafe { plamo_next(self.0, piece.as_mut_ptr(), piece.len() as i32) };
            if n < 0 {
                return None;
            }
            if n == 0 {
                break;
            }
            bytes.extend_from_slice(piece.get(..n as usize)?);
            let Ok(value) = std::str::from_utf8(&bytes) else {
                continue;
            };
            if let Some(offset) = value.find("<|plamo:") {
                bytes.truncate(offset);
                break;
            }
            if !value.contains("<|") && value.len() > sent {
                lane.event(id, "T", value);
                sent = value.len();
            }
        }
        let translated = String::from_utf8(bytes).ok()?.trim().to_owned();
        (!translated.is_empty()).then_some(translated)
    }
}

impl Drop for Local {
    fn drop(&mut self) {
        // SAFETY: `open` returned a live handle on this worker, released exactly once here.
        unsafe { plamo_close(self.0) };
    }
}

pub struct Config {
    pub mode: u8,
    pub target: u8,
    pub local: Option<PathBuf>,
    pub refine: Option<PathBuf>,
}

struct Segment {
    id: u64,
    text: String,
    pcm: Vec<i16>,
}
#[derive(Default)]
struct Inbound {
    next: Option<Segment>,
    cloud: Option<(u64, String, bool)>,
}

pub struct Lane {
    inbox: Mutex<Inbound>,
    wake: Condvar,
    stopped: AtomicBool,
    newest: AtomicU64,
    results: Arc<Results>,
    pub need_audio: bool,
}

impl Lane {
    pub fn submit(&self, id: u64, text: String, pcm: Vec<i16>) {
        self.newest.store(id, Ordering::Release);
        if let Ok(mut state) = self.inbox.lock() {
            state.next = Some(Segment { id, text, pcm });
            state.cloud = None;
            self.wake.notify_all();
        }
    }

    pub fn cloud_result(&self, id: u64, text: String, done: bool) {
        if !self.current(id) {
            return;
        }
        if let Ok(mut state) = self.inbox.lock() {
            state.cloud = Some((id, text, done));
            self.wake.notify_all();
        }
    }

    fn current(&self, id: u64) -> bool {
        !self.stopped.load(Ordering::Acquire) && self.newest.load(Ordering::Acquire) == id
    }

    fn event(&self, id: u64, kind: &str, content: &str) {
        if self.current(id) {
            emit(&self.results, kind, &format!("{id}\t{content}"));
        }
    }

    fn wait_cloud(&self, id: u64) -> Option<String> {
        let end = Instant::now() + Duration::from_secs(22);
        while self.current(id) && Instant::now() < end {
            let state = self.inbox.lock().ok()?;
            let (mut state, _) = self
                .wake
                .wait_timeout_while(state, end.saturating_duration_since(Instant::now()), |s| {
                    s.cloud.is_none() && self.current(id)
                })
                .ok()?;
            let Some((seq, text, done)) = state.cloud.take() else {
                continue;
            };
            drop(state);
            if seq != id {
                continue;
            }
            if !text.is_empty() {
                self.event(id, "T", &text);
            }
            if done {
                return (!text.is_empty()).then_some(text);
            }
        }
        None
    }

    fn run(&self, cfg: Config) {
        let mut manager = TranslationManager::new(cfg.mode, cfg.target);
        let refinement = cfg.refine.as_deref().and_then(FinalAsr::load);
        let mut local = None;
        while !self.stopped.load(Ordering::Acquire) {
            let Ok(state) = self.inbox.lock() else {
                return;
            };
            let Ok(mut state) = self.wake.wait_while(state, |s| {
                s.next.is_none() && !self.stopped.load(Ordering::Acquire)
            }) else {
                return;
            };
            let Some(job) = state.next.take() else {
                break;
            };
            drop(state);
            let id = job.id;
            if !self.current(id) {
                continue;
            }
            let mut source = job.text;
            if let Some(ref model) = refinement {
                if let Some(better) = model.refine(&job.pcm) {
                    source = better;
                    self.event(id, "R", &source);
                }
            }
            if cfg.mode == 0 || !self.current(id) {
                continue;
            }
            manager.enqueue(id, &source);
            let Some((request, hit)) = manager.next() else {
                continue;
            };
            if let Some(cached) = hit {
                // 缓存命中直接给出完整终态，不经过可被后续事件合并掉的流式 T。
                self.event(id, "D", &format!("cache\t{cached}"));
                continue;
            }
            let mut result = None;
            let mut provider = "offline";
            if cfg.mode == 2 {
                self.event(id, "C", &format!("{}\t{}", request.target, request.text));
                result = self.wait_cloud(id);
                provider = "cloud";
            }
            if result.is_none() && self.current(id) {
                if let Some(path) = cfg.local.as_deref() {
                    provider = if cfg.mode == 2 { "fallback" } else { "offline" };
                    self.event(
                        id,
                        "S",
                        if local.is_some() {
                            "translating"
                        } else {
                            "loading"
                        },
                    );
                    if local.is_none() {
                        local = Local::open(path);
                    }
                    if let Some(model) = &local {
                        if self.current(id) {
                            result = model.translate(&request.text, request.target, id, self);
                        }
                    }
                }
            }
            if let Some(text) = result {
                manager.complete(id, &text);
                // 端侧、云端与回退成功统一在这里发出带来源的最终全文；队列会撤掉同号未消费 T。
                self.event(id, "D", &format!("{provider}\t{text}"));
            } else {
                self.event(
                    id,
                    "S",
                    if cfg.mode == 1 && cfg.local.is_none() {
                        "missing"
                    } else {
                        "unavailable"
                    },
                );
            }
        }
    }
}

pub struct PostWorker {
    pub lane: Arc<Lane>,
    thread: Option<JoinHandle<()>>,
}

impl PostWorker {
    pub fn start(cfg: Config, results: Arc<Results>) -> Option<Self> {
        let lane = Arc::new(Lane {
            inbox: Mutex::default(),
            wake: Condvar::new(),
            stopped: AtomicBool::new(false),
            newest: AtomicU64::new(0),
            results,
            need_audio: cfg.refine.is_some(),
        });
        let work = Arc::clone(&lane);
        let thread = thread::Builder::new()
            .name("subtitle-mt".into())
            .spawn(move || work.run(cfg))
            .ok()?;
        Some(Self {
            lane,
            thread: Some(thread),
        })
    }
}

impl Drop for PostWorker {
    fn drop(&mut self) {
        self.lane.stopped.store(true, Ordering::Release);
        if let Ok(_guard) = self.lane.inbox.lock() {
            self.lane.wake.notify_all();
        }
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}
