use crate::draft_planner::{DraftConfig, DraftPlanner, DraftTranslation};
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

    /// 首次短语预译只允许短输出；达到上限返回的文本是部分结果，由调用方标记可修订，
    /// 绝不复用为完整终译。模型句柄只归 DraftService 的专用线程所有。
    fn translate_draft(&self, text: &str, target: u8, stopped: &AtomicBool) -> Option<String> {
        let prompt = prompt(text, target);
        // SAFETY: draft engine 仅由本线程拥有；prompt 在 prefill 返回前有效。
        if !unsafe { plamo_begin(self.0, prompt.as_ptr(), prompt.len() as i32) } {
            return None;
        }
        let mut bytes = Vec::with_capacity(96);
        let mut piece = [0u8; 512];
        for _ in 0..24 {
            if stopped.load(Ordering::Acquire) {
                return None;
            }
            // SAFETY: C 最多写入 piece.len() 字节，不保留指针。
            let n = unsafe { plamo_next(self.0, piece.as_mut_ptr(), piece.len() as i32) };
            if n < 0 {
                return None;
            }
            if n == 0 {
                break;
            }
            bytes.extend_from_slice(piece.get(..n as usize)?);
            if let Ok(value) = std::str::from_utf8(&bytes)
                && let Some(offset) = value.find("<|plamo:")
            {
                bytes.truncate(offset);
                break;
            }
        }
        let value = String::from_utf8(bytes).ok()?.trim().to_owned();
        (!value.is_empty()).then_some(value)
    }
}

impl Drop for Local {
    fn drop(&mut self) {
        // SAFETY: `open` returned a live handle on this worker, released exactly once here.
        unsafe { plamo_close(self.0) };
    }
}

#[derive(Clone)]
pub struct Config {
    pub mode: u8,
    pub target: u8,
    pub local: Option<PathBuf>,
    pub refine: Option<PathBuf>,
    pub allow_cloud_draft: bool,
}

struct DraftShared {
    planner: Mutex<DraftPlanner>,
    wake: Condvar,
    stopped: AtomicBool,
    results: Arc<Results>,
    config: Config,
}

/// 草稿计时器与正式后处理完全分开。线程按最早截止唤醒，只有本地模型或明确授权的
/// 云端预译才会启动；旧云端授权下不会构造这个服务，绝不发送临时原文。
pub struct DraftService {
    shared: Arc<DraftShared>,
    thread: Option<JoinHandle<()>>,
}

impl DraftService {
    fn enabled(cfg: &Config) -> bool {
        cfg.mode != 0 && (cfg.local.is_some() || (cfg.mode == 2 && cfg.allow_cloud_draft))
    }

    pub fn start(cfg: Config, results: Arc<Results>) -> Option<Self> {
        if !Self::enabled(&cfg) {
            return None;
        }
        let shared = Arc::new(DraftShared {
            planner: Mutex::new(DraftPlanner::new(DraftConfig::default())),
            wake: Condvar::new(),
            stopped: AtomicBool::new(false),
            results,
            config: cfg,
        });
        let work = Arc::clone(&shared);
        let thread = thread::Builder::new()
            .name("subtitle-draft".into())
            .spawn(move || run_draft(work))
            .ok()?;
        Some(Self {
            shared,
            thread: Some(thread),
        })
    }

    pub fn handle(&self) -> DraftHandle {
        DraftHandle {
            shared: Arc::clone(&self.shared),
        }
    }

    fn stop(&self) {
        self.handle().stop();
    }
}

impl Drop for DraftService {
    fn drop(&mut self) {
        self.stop();
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}

/// 识别线程和 JNI 回调只持有句柄；专用推理线程及 join 仍归 Worker 独占。
#[derive(Clone)]
pub struct DraftHandle {
    shared: Arc<DraftShared>,
}

impl DraftHandle {
    pub fn partial(&self, text: &str, now_ms: u64) -> Option<(u64, u64)> {
        if self.shared.stopped.load(Ordering::Acquire) {
            return None;
        }
        let result = self.shared.planner.lock().ok()?.partial(text, now_ms);
        self.shared.wake.notify_one();
        result
    }

    pub fn finalize(&self, seq: u64, text: &str, now_ms: u64) -> Option<(u64, u64)> {
        if self.shared.stopped.load(Ordering::Acquire) {
            return None;
        }
        let result = self.shared.planner.lock().ok()?.finalize(seq, text, now_ms);
        self.shared.wake.notify_one();
        result
    }

    /// Kotlin 按请求号回传 SSE 累计内容；只有先已发出的在途请求能完成。
    pub fn cloud_result(&self, request_id: u64, text: String, done: bool) {
        if self.shared.stopped.load(Ordering::Acquire) {
            return;
        }
        let result = self
            .shared
            .planner
            .lock()
            .ok()
            .and_then(|mut planner| planner.complete(request_id, &text, done));
        if let Some(result) = result {
            emit_draft(&self.shared.results, &result);
        }
        self.shared.wake.notify_one();
    }

    /// 正式终态（成功或失败）到达后立即结束对应草稿，迟到 V 不再回写也不再占用内存。
    pub fn finish_seq(&self, seq: u64) {
        if let Ok(mut planner) = self.shared.planner.lock()
            && let Some(id) = planner.utterance_for_final(seq)
        {
            planner.finish(id);
        }
    }

    fn stop(&self) {
        self.shared.stopped.store(true, Ordering::Release);
        if let Ok(planner) = self.shared.planner.lock() {
            planner_locked_cancel(&planner);
            self.shared.wake.notify_all();
        }
    }
}

// cancel_all 需要可变引用；停止路径只需唤醒线程，由 run_draft 在退出时清空。
fn planner_locked_cancel(_planner: &DraftPlanner) {}

fn run_draft(shared: Arc<DraftShared>) {
    let started = Instant::now();
    let mut local = None;
    loop {
        if shared.stopped.load(Ordering::Acquire) {
            break;
        }
        let now = started.elapsed().as_millis().min(u64::MAX as u128) as u64;
        let (jobs, wake_at) = match shared.planner.lock() {
            Ok(mut planner) => {
                let jobs = planner.poll(now);
                let wake = planner.next_wakeup(now);
                (jobs, wake)
            }
            Err(_) => break,
        };
        if jobs.is_empty() {
            let Ok(planner) = shared.planner.lock() else {
                break;
            };
            let wake = planner.next_wakeup(now);
            let duration = wake.map_or(Duration::from_secs(2), |at| {
                Duration::from_millis(at.saturating_sub(now).max(1))
            });
            let _ = shared
                .wake
                .wait_timeout(planner, duration.min(Duration::from_secs(2)));
            continue;
        }
        for job in jobs {
            if shared.stopped.load(Ordering::Acquire) {
                break;
            }
            if shared.config.mode == 2
                && shared.config.allow_cloud_draft
                && !has_local_file(&shared.config)
            {
                emit(
                    &shared.results,
                    "Q",
                    &format!(
                        "{}\t{}\t{}\t{}\t{}\t{}\t{}",
                        job.request_id,
                        job.utterance_id,
                        job.revision,
                        if shared.config.target == 0 {
                            crate::translation::target_for(&job.source, 0)
                        } else {
                            shared.config.target
                        },
                        job.start_byte,
                        job.end_byte,
                        job.source
                    ),
                );
                continue;
            }
            if local.is_none() {
                local = shared.config.local.as_deref().and_then(Local::open);
            }
            let Some(model) = &local else { continue };
            let target = if shared.config.target == 0 {
                crate::translation::target_for(&job.source, 0)
            } else {
                shared.config.target
            };
            let Some(text) = model.translate_draft(&job.source, target, &shared.stopped) else {
                continue;
            };
            let result = match shared.planner.lock() {
                Ok(mut planner) => planner.complete(job.request_id, &text, true),
                Err(_) => None,
            };
            if let Some(result) = result {
                emit_draft(&shared.results, &result);
            }
        }
        let _ = wake_at;
    }
    if let Ok(mut planner) = shared.planner.lock() {
        planner.cancel_all();
    }
}

fn has_local_file(cfg: &Config) -> bool {
    cfg.local.as_deref().is_some_and(|p| p.is_file())
}

fn emit_draft(results: &Results, value: &DraftTranslation) {
    emit(
        results,
        "V",
        &format!(
            "{}\t{}\t{}\t{}\t{}\t{}\t{}",
            value.utterance_id,
            value.span_id,
            value.revision,
            value.request_id,
            value.start_byte,
            value.end_byte,
            value.cumulative
        ),
    );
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
    draft: Option<DraftHandle>,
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
            if let Some(ref model) = refinement
                && let Some(better) = model.refine(&job.pcm)
            {
                source = better;
                self.event(id, "R", &source);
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
                self.finish_draft(id);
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
            if result.is_none()
                && self.current(id)
                && let Some(path) = cfg.local.as_deref()
            {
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
                if let Some(model) = &local
                    && self.current(id)
                {
                    result = model.translate(&request.text, request.target, id, self);
                }
            }
            if let Some(text) = result {
                manager.complete(id, &text);
                // 端侧、云端与回退成功统一在这里发出带来源的最终全文；队列会撤掉同号未消费 T。
                self.finish_draft(id);
                self.event(id, "D", &format!("{provider}\t{text}"));
            } else {
                self.finish_draft(id);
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

    fn finish_draft(&self, id: u64) {
        if let Some(draft) = &self.draft {
            draft.finish_seq(id);
        }
    }
}

pub struct PostWorker {
    pub lane: Arc<Lane>,
    thread: Option<JoinHandle<()>>,
}

impl PostWorker {
    pub fn start(cfg: Config, results: Arc<Results>, draft: Option<DraftHandle>) -> Option<Self> {
        let lane = Arc::new(Lane {
            inbox: Mutex::default(),
            wake: Condvar::new(),
            stopped: AtomicBool::new(false),
            newest: AtomicU64::new(0),
            results,
            draft,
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
