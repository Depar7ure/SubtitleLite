use crate::draft_planner::{DraftConfig, DraftPlanner, DraftTranslation};
use crate::final_asr::FinalAsr;
use crate::final_plan::{
    BLOCK_TIMEOUT_MS, FINAL_QUEUE_CAPACITY, FinishReason, INPUT_TOKEN_BUDGET, MAX_OUTPUT_STEPS,
    MAX_RETRY_DEPTH, PCM_QUEUE_BUDGET_BYTES, SEGMENT_BUDGET_MS, append_translation, finer_parts,
    greedy_blocks,
};
use crate::streaming_asr::{Results, emit};
use crate::translation::{
    TranslationManager, cloud_supports, language_code, local_supports, prompt, resolve_direction,
};
use std::collections::VecDeque;
use std::ffi::{CString, c_char, c_void};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

unsafe extern "C" {
    fn plamo_open(path: *const c_char) -> *mut c_void;
    fn plamo_close(model: *mut c_void);
    fn plamo_begin(model: *mut c_void, prompt: *const u8, size: i32) -> bool;
    fn plamo_next(model: *mut c_void, piece: *mut u8, cap: i32) -> i32;
    fn plamo_prompt_tokens(model: *mut c_void, prompt: *const u8, size: i32) -> i32;
}

struct Local(*mut c_void);

struct BlockResult {
    text: String,
    reason: FinishReason,
    #[allow(dead_code)]
    steps: usize,
}

impl Local {
    fn open(path: &Path) -> Option<Self> {
        let path = CString::new(path.as_os_str().as_encoded_bytes()).ok()?;
        // SAFETY: only a SHA-checked private GGUF is selected; factory consumes the path now.
        let p = unsafe { plamo_open(path.as_ptr()) };
        if p.is_null() { None } else { Some(Self(p)) }
    }

    /// 用实际 PFML3 模板化输入计数；不把字符数当作模型 token 数。
    fn prompt_tokens(&self, text: &str, target: u8) -> Option<usize> {
        let prompt = prompt(text, target);
        // SAFETY: engine is exclusively owned by this worker; prompt lives during the call.
        let count = unsafe { plamo_prompt_tokens(self.0, prompt.as_ptr(), prompt.len() as i32) };
        (count >= 0).then_some(count as usize)
    }

    /// 一次完整块生成。只有正常 EOG 或协议结束且非空才是完整译文；
    /// 自然耗尽步数、超时、输入超限、解码失败与取消分别返回结构化原因。
    fn translate_block(
        &self,
        text: &str,
        target: u8,
        lane: &Lane,
        started: Instant,
        on_partial: &mut dyn FnMut(&str),
    ) -> BlockResult {
        let empty = |reason| BlockResult {
            text: String::new(),
            reason,
            steps: 0,
        };
        let Some(tokens) = self.prompt_tokens(text, target) else {
            return empty(FinishReason::DecodeFailed);
        };
        if tokens > INPUT_TOKEN_BUDGET {
            return empty(FinishReason::InputTooLong);
        }
        if !lane.alive() {
            return empty(FinishReason::Cancelled);
        }
        let prompt = prompt(text, target);
        // SAFETY: the engine is exclusively owned by this worker and input lives through prefill.
        if !unsafe { plamo_begin(self.0, prompt.as_ptr(), prompt.len() as i32) } {
            return empty(FinishReason::DecodeFailed);
        }
        let block_started = Instant::now();
        let block_limit = Duration::from_millis(BLOCK_TIMEOUT_MS);
        let total_limit = Duration::from_millis(SEGMENT_BUDGET_MS);
        let mut bytes = Vec::with_capacity(512);
        let mut sent = 0usize;
        let mut steps = 0usize;
        let mut piece = [0u8; 1024];
        let finish = |bytes: Vec<u8>, reason: FinishReason, steps: usize| {
            let text = String::from_utf8(bytes)
                .ok()
                .map(|value| value.trim().to_owned())
                .filter(|value| !value.is_empty());
            match text {
                Some(text) => BlockResult {
                    text,
                    reason,
                    steps,
                },
                None => BlockResult {
                    text: String::new(),
                    reason: if reason.is_complete() {
                        FinishReason::DecodeFailed
                    } else {
                        reason
                    },
                    steps,
                },
            }
        };
        loop {
            if !lane.alive() {
                return finish(bytes, FinishReason::Cancelled, steps);
            }
            if started.elapsed() >= total_limit || block_started.elapsed() >= block_limit {
                return finish(bytes, FinishReason::Timeout, steps);
            }
            if steps >= MAX_OUTPUT_STEPS {
                // 生成到上限仍没有 EOG/协议结束：残文不得作为完整结果或写入缓存。
                return finish(bytes, FinishReason::StepsExhausted, steps);
            }
            // SAFETY: engine is live, C writes no more than piece.len() and does not retain it.
            let n = unsafe { plamo_next(self.0, piece.as_mut_ptr(), piece.len() as i32) };
            if n < 0 {
                return finish(bytes, FinishReason::DecodeFailed, steps);
            }
            if n == 0 {
                return finish(bytes, FinishReason::Eog, steps);
            }
            let Some(fragment) = piece.get(..n as usize) else {
                return finish(bytes, FinishReason::DecodeFailed, steps);
            };
            steps += 1;
            bytes.extend_from_slice(fragment);
            let Ok(value) = std::str::from_utf8(&bytes) else {
                continue;
            };
            if let Some(offset) = value.find("<|plamo:") {
                bytes.truncate(offset);
                return finish(bytes, FinishReason::Protocol, steps);
            }
            if !value.contains("<|") && value.len() > sent {
                on_partial(value);
                sent = value.len();
            }
        }
    }

    /// 对整段原文分块翻译并累计预览；目标语言只从完整原文确定一次。
    /// 全部块正常结束才返回完整全文，任一块最终失败则整段返回 Err，不缓存残文。
    fn translate_segment(
        &self,
        text: &str,
        target: u8,
        id: u64,
        lane: &Lane,
        started: Instant,
    ) -> Result<String, FinishReason> {
        let mut output = String::new();
        self.translate_piece(text, target, id, lane, started, 0, &mut output)?;
        let trimmed = output.trim();
        if trimmed.is_empty() {
            Err(FinishReason::DecodeFailed)
        } else {
            Ok(trimmed.to_owned())
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn translate_piece(
        &self,
        piece: &str,
        target: u8,
        id: u64,
        lane: &Lane,
        started: Instant,
        retry_depth: usize,
        output: &mut String,
    ) -> Result<(), FinishReason> {
        if !lane.alive() {
            return Err(FinishReason::Cancelled);
        }
        let measured = self
            .prompt_tokens(piece, target)
            .ok_or(FinishReason::DecodeFailed)?;
        if measured > INPUT_TOKEN_BUDGET {
            // 初始输入超限：按真实模板 token 预算贪心切块，每个块仍走完整生成。
            let blocks = greedy_blocks(piece, INPUT_TOKEN_BUDGET, |part| {
                self.prompt_tokens(part, target)
            })
            .map_err(|error| match error {
                crate::final_plan::SplitError::Measure => FinishReason::DecodeFailed,
                crate::final_plan::SplitError::TokenBudget => FinishReason::InputTooLong,
            })?;
            if blocks.len() < 2 && blocks.first().is_some_and(|block| *block == piece) {
                return Err(FinishReason::InputTooLong);
            }
            for block in blocks {
                self.translate_piece(block, target, id, lane, started, retry_depth, output)?;
            }
            return Ok(());
        }
        let mut on_partial = |part: &str| {
            let candidate = append_translation(output, part);
            lane.event(id, "T", &candidate);
        };
        let result = self.translate_block(piece, target, lane, started, &mut on_partial);
        if result.reason.is_complete() {
            *output = append_translation(output, &result.text);
            lane.event(id, "T", output);
            return Ok(());
        }
        if result.reason.is_retryable_finer() && retry_depth < MAX_RETRY_DEPTH {
            // 步数耗尽/输入超限：从原文更细分一次重译；失败块的残文不进入 output。
            if let Some(parts) = finer_parts(piece) {
                for part in parts {
                    self.translate_piece(part, target, id, lane, started, retry_depth + 1, output)?;
                }
                return Ok(());
            }
        }
        Err(result.reason)
    }

    /// 首次短语预译只允许短输出；达到上限返回的文本只是可修订预览，
    /// 绝不复用为完整终译。模型句柄只归 DraftService 的专用线程所有。
    fn translate_draft(&self, text: &str, target: u8, stopped: &AtomicBool) -> Option<String> {
        if stopped.load(Ordering::Acquire) {
            return None;
        }
        let prompt = prompt(text, target);
        // SAFETY: draft engine 仅由本线程拥有；prompt 在 prefill 返回前有效。
        if !unsafe { plamo_begin(self.0, prompt.as_ptr(), prompt.len() as i32) } {
            return None;
        }
        let started = Instant::now();
        let mut bytes = Vec::with_capacity(96);
        let mut piece = [0u8; 512];
        for _ in 0..24 {
            if stopped.load(Ordering::Acquire) || started.elapsed() > Duration::from_secs(3) {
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
    pub source: u8,
    pub local: Option<PathBuf>,
    pub refine: Option<PathBuf>,
    pub allow_cloud_draft: bool,
    pub boundary: u8,
}

struct DraftShared {
    planner: Mutex<DraftPlanner>,
    wake: Condvar,
    stopped: AtomicBool,
    results: Arc<Results>,
    config: Config,
    started: Instant,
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
            started: Instant::now(),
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

    /// 端点重置（含空结果）退役当前临时段，不让下一轮 P 复用旧 ID。
    pub fn endpoint_reset(&self) {
        if let Ok(mut planner) = self.shared.planner.lock() {
            planner.endpoint_reset();
            self.shared.wake.notify_one();
        }
    }

    /// Kotlin 按请求号回传 SSE 累计内容；只有先已发出的在途请求能完成。
    pub fn cloud_result(&self, request_id: u64, text: String, done: bool) {
        if self.shared.stopped.load(Ordering::Acquire) {
            return;
        }
        let result = self.shared.planner.lock().ok().and_then(|mut planner| {
            let now = self
                .shared
                .started
                .elapsed()
                .as_millis()
                .min(u64::MAX as u128) as u64;
            planner.complete_at(request_id, &text, done, now)
        });
        if let Some(result) = result {
            emit_draft(&self.shared.results, &result);
        }
        self.shared.wake.notify_one();
    }

    /// 正式终态（成功或失败）到达后立即结束对应草稿，迟到 V 不再回写也不再占用内存。
    /// 释放后唤醒调度器，使已完成终译的旧段不挤占下一轮。
    pub fn finish_seq(&self, seq: u64) {
        if let Ok(mut planner) = self.shared.planner.lock()
            && let Some(id) = planner.utterance_for_final(seq)
        {
            planner.finish(id);
            self.shared.wake.notify_one();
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
    let started = shared.started;
    let mut local = None;
    let mut local_open_failed = false;
    loop {
        if shared.stopped.load(Ordering::Acquire) {
            break;
        }
        let now = started.elapsed().as_millis().min(u64::MAX as u128) as u64;
        let (jobs, expired, wake_at) = match shared.planner.lock() {
            Ok(mut planner) => {
                let expired = planner.expire(now);
                let jobs = planner.poll(now);
                let wake = planner.next_wakeup(now);
                (jobs, expired, wake)
            }
            Err(_) => break,
        };
        for request in expired {
            // 通知 Kotlin 取消对应真实传输；Rust 已移除该请求，迟到 cloud_result 会被忽略。
            emit(
                &shared.results,
                "X",
                &format!("{}\tdeadline", request.request_id),
            );
        }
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
            // 预译的能力门与正式翻译使用同一套方向表：本地模型仅中英互译；云端预译还须
            // 单独授权且方向在云端能力表内。外语文档不能悄悄走 PLaMo。
            let direction = resolve_direction(
                shared.config.source,
                shared.config.target,
                &job.source,
                shared.config.mode == 2,
            );
            let Some(direction) = direction else {
                let now = started.elapsed().as_millis().min(u64::MAX as u128) as u64;
                if let Ok(mut planner) = shared.planner.lock() {
                    planner.fail(job.request_id, now);
                }
                continue;
            };
            let local_allowed = local_supports(direction);
            let cloud_allowed = shared.config.mode == 2
                && shared.config.allow_cloud_draft
                && cloud_supports(direction);
            if !local_allowed && !cloud_allowed {
                let now = started.elapsed().as_millis().min(u64::MAX as u128) as u64;
                if let Ok(mut planner) = shared.planner.lock() {
                    planner.fail(job.request_id, now);
                }
                continue;
            }
            if cloud_allowed
                && (!local_allowed || !has_local_file(&shared.config) || local_open_failed)
            {
                let source = language_code(direction.source).unwrap_or("?");
                let target = language_code(direction.target).unwrap_or("?");
                emit(
                    &shared.results,
                    "Q",
                    &format!(
                        "{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}",
                        job.request_id,
                        job.utterance_id,
                        job.revision,
                        source,
                        target,
                        job.start_byte,
                        job.end_byte,
                        job.source
                    ),
                );
                // Q 发送后仍在途；由 cloud_result 或请求级 expire 恰一次收尾。
                continue;
            }
            if local.is_none() && !local_open_failed {
                local = shared.config.local.as_deref().and_then(Local::open);
                if local.is_none() {
                    local_open_failed = true;
                }
            }
            let Some(model) = &local else {
                // 本地模型打开失败必须释放名额，否则整个草稿调度永久卡死。
                let now = started.elapsed().as_millis().min(u64::MAX as u128) as u64;
                if let Ok(mut planner) = shared.planner.lock() {
                    planner.fail(job.request_id, now);
                }
                continue;
            };
            let text = model.translate_draft(&job.source, direction.target, &shared.stopped);
            let now = started.elapsed().as_millis().min(u64::MAX as u128) as u64;
            let result = match shared.planner.lock() {
                Ok(mut planner) => match text {
                    Some(text) => planner.complete_at(job.request_id, &text, true, now),
                    None => {
                        // 空输出、超时或取消同样有且仅有一次失败收尾，进入受控重试退避。
                        planner.fail(job.request_id, now);
                        None
                    }
                },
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
    /// 正式终译的待处理 FIFO；容量只限制等待中的段，不阻塞采集或识别线程。
    queue: VecDeque<Segment>,
    /// 当前由唯一执行者处理的段号；云端回调只接受这个活动身份。
    active: Option<u64>,
    cloud: Option<(u64, String, bool)>,
    pcm_bytes: usize,
}

pub struct Lane {
    inbox: Mutex<Inbound>,
    wake: Condvar,
    stopped: AtomicBool,
    results: Arc<Results>,
    draft: Option<DraftHandle>,
    pub need_audio: bool,
}

impl Lane {
    pub fn submit(&self, id: u64, text: String, pcm: Vec<i16>) {
        if !self.alive() {
            return;
        }
        let mut overflow = false;
        let Ok(mut state) = self.inbox.lock() else {
            return;
        };
        if state.queue.len() >= FINAL_QUEUE_CAPACITY {
            overflow = true;
        } else {
            let mut segment = Segment { id, text, pcm };
            if self.need_audio {
                let bytes = segment.pcm.len().saturating_mul(2);
                if state.pcm_bytes.saturating_add(bytes) > PCM_QUEUE_BUDGET_BYTES {
                    // 只降级该段的精修输入为流式原文；绝不截半段 PCM，也不影响文本终译排队。
                    segment.pcm.clear();
                } else {
                    state.pcm_bytes = state.pcm_bytes.saturating_add(bytes);
                }
            } else {
                segment.pcm.clear();
            }
            state.queue.push_back(segment);
            self.wake.notify_all();
        }
        drop(state);
        if overflow {
            // 明确失败终态并释放该段草稿，不让它永久等待，也不阻塞后续采音。
            self.finish_draft(id);
            self.event(id, "S", "queue_overflow");
        }
    }

    pub fn cloud_result(&self, id: u64, text: String, done: bool) {
        if !self.alive() {
            return;
        }
        if let Ok(mut state) = self.inbox.lock()
            && state.active == Some(id)
        {
            state.cloud = Some((id, text, done));
            self.wake.notify_all();
        }
    }

    fn alive(&self) -> bool {
        !self.stopped.load(Ordering::Acquire)
    }

    fn event(&self, id: u64, kind: &str, content: &str) {
        if self.alive() {
            emit(&self.results, kind, &format!("{id}\t{content}"));
        }
    }

    fn wait_cloud(&self, id: u64) -> Option<String> {
        let end = Instant::now() + Duration::from_secs(22);
        loop {
            let remaining = end.saturating_duration_since(Instant::now());
            if remaining.is_zero() || !self.alive() {
                return None;
            }
            let Ok(guard) = self.inbox.lock() else {
                return None;
            };
            let Ok((mut state, _)) = self
                .wake
                .wait_timeout_while(guard, remaining, |s| {
                    s.active == Some(id)
                        && self.alive()
                        && s.cloud.as_ref().is_none_or(|(seq, _, _)| *seq != id)
                })
                .map(|result| result)
            else {
                return None;
            };
            if !self.alive() || state.active != Some(id) {
                return None;
            }
            let Some((seq, text, done)) = state.cloud.take() else {
                // 超时：不延长无界等待，交给本地回退或显式失败。
                return None;
            };
            drop(state);
            if seq != id {
                continue;
            }
            if !text.is_empty() {
                self.event(id, "T", &text);
            }
            if done {
                return (!text.trim().is_empty()).then_some(text);
            }
        }
    }

    fn clear_active(&self, id: u64) {
        if let Ok(mut state) = self.inbox.lock()
            && state.active == Some(id)
        {
            state.active = None;
            state.cloud = None;
        }
    }

    fn run(&self, cfg: Config) {
        let mut manager = TranslationManager::with_source(cfg.mode, cfg.source, cfg.target);
        let refinement = cfg.refine.as_deref().and_then(FinalAsr::load);
        let mut local = None;
        let mut local_open_failed = false;
        while self.alive() {
            let job = {
                let Ok(mut state) = self.inbox.lock() else {
                    return;
                };
                loop {
                    if !self.alive() {
                        state.active = None;
                        return;
                    }
                    if let Some(job) = state.queue.pop_front() {
                        state.pcm_bytes = state
                            .pcm_bytes
                            .saturating_sub(job.pcm.len().saturating_mul(2));
                        state.active = Some(job.id);
                        state.cloud = None;
                        break job;
                    }
                    let Ok(next) = self.wake.wait(state) else {
                        return;
                    };
                    state = next;
                }
            };
            let id = job.id;
            let mut source = job.text;
            if let Some(ref model) = refinement
                && !job.pcm.is_empty()
                && let Some(better) = model.refine(&job.pcm)
                && !better.trim().is_empty()
            {
                source = better;
                self.event(id, "R", &source);
                // 精修改写原文后，旧原文的草稿预览失效：立即结束该段草稿，D 仍可正常收尾。
                self.finish_draft(id);
            }
            if cfg.mode == 0 || !self.alive() {
                self.clear_active(id);
                continue;
            }
            if manager.direction_for(&source).is_none() {
                // 设置与当前模式/语言能力不相容：显式失败，不让该段永远停在“等待译文”。
                self.finish_draft(id);
                self.event(id, "S", "unavailable");
                self.clear_active(id);
                continue;
            }
            let Some((request, hit)) = manager.begin(id, &source) else {
                self.clear_active(id);
                continue;
            };
            if let Some(cached) = hit {
                manager.abandon(id);
                self.finish_draft(id);
                self.event(id, "D", &format!("cache\t{cached}"));
                self.clear_active(id);
                continue;
            }
            let target = request.direction.target;
            let original = request.text.clone();
            let mut result: Option<String> = None;
            let mut provider = "offline";
            let mut failure: Option<FinishReason> = None;
            if cfg.mode == 2 {
                self.event(
                    id,
                    "C",
                    &format!("{}\t{original}", request.direction.wire()),
                );
                result = self.wait_cloud(id);
                provider = "cloud";
            }
            if result.is_none()
                && self.alive()
                && local_supports(request.direction)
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
                if local.is_none() && !local_open_failed {
                    local = Local::open(path);
                    if local.is_none() {
                        local_open_failed = true;
                    }
                }
                if let Some(model) = &local {
                    let started = Instant::now();
                    match model.translate_segment(&original, target, id, self, started) {
                        Ok(text) if !text.trim().is_empty() => result = Some(text),
                        Ok(_) => failure = Some(FinishReason::DecodeFailed),
                        Err(reason) => failure = Some(reason),
                    }
                }
            }
            if !self.alive() {
                manager.abandon(id);
                self.finish_draft(id);
                self.clear_active(id);
                return;
            }
            if let Some(text) = result {
                manager.complete(id, &text);
                self.finish_draft(id);
                // 只有完整成功块才写入缓存并在这里发出唯一带正文的 D。
                self.event(id, "D", &format!("{provider}\t{text}"));
            } else {
                manager.abandon(id);
                self.finish_draft(id);
                let code = match failure {
                    Some(reason)
                        if reason.is_retryable_finer()
                            || matches!(
                                reason,
                                FinishReason::Timeout | FinishReason::DecodeFailed
                            ) =>
                    {
                        reason.failure_code()
                    }
                    _ if cfg.mode == 1 && (cfg.local.is_none() || local_open_failed) => "missing",
                    _ => "unavailable",
                };
                self.event(id, "S", code);
            }
            self.clear_active(id);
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
