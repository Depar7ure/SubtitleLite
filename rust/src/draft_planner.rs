use std::collections::BTreeMap;

/// 预译预算。时间均由调用方传入的单调毫秒时钟计算，模块本身不读系统时间。
#[derive(Clone, Copy, Debug)]
pub struct DraftConfig {
    pub preferred_ms: u64,
    pub deadline_ms: u64,
    pub min_latin_words: usize,
    pub min_cjk_chars: usize,
    pub max_source_tokens: usize,
    pub max_pending_segments: usize,
    pub max_in_flight: usize,
    /// 预译请求的在途上限；候选调度期限 `deadline_ms` 不是请求超时。
    pub max_in_flight_ms: u64,
    /// 失败后的受控重试间隔；稳定失败两次后跳过该前缀直到原文继续增长。
    pub retry_backoff_ms: u64,
}

impl Default for DraftConfig {
    fn default() -> Self {
        Self {
            // 首个词一出现就送译；后续新增词通过前缀重译改写草稿，不重启计时。
            preferred_ms: 0,
            deadline_ms: 950,
            min_latin_words: 1,
            min_cjk_chars: 1,
            max_source_tokens: 32,
            max_pending_segments: 4,
            max_in_flight: 1,
            max_in_flight_ms: 5_000,
            retry_backoff_ms: 250,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DraftRequest {
    pub request_id: u64,
    pub utterance_id: u64,
    pub span_id: u64,
    pub revision: u64,
    /// 原始识别文本的 UTF-8 字节半开区间；边界永远是 char 边界。
    pub start_byte: usize,
    pub end_byte: usize,
    pub source: String,
    pub context: String,
    pub first_seen_ms: u64,
    pub ready_ms: u64,
    pub deadline_ms: u64,
    /// 派发后的请求级截止；0 表示尚未派发。
    pub in_flight_deadline_ms: u64,
    pub final_seq: Option<u64>,
    pub(crate) epoch: u64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DraftTranslation {
    pub request_id: u64,
    pub utterance_id: u64,
    pub span_id: u64,
    pub revision: u64,
    pub start_byte: usize,
    pub end_byte: usize,
    pub text: String,
    pub cumulative: String,
    pub complete: bool,
    pub final_seq: Option<u64>,
    pub first_seen_ms: u64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DraftDrop {
    pub utterance_id: u64,
    pub first_seen_ms: u64,
    pub deadline_ms: u64,
    pub reason: &'static str,
}

struct Utterance {
    id: u64,
    revision: u64,
    text: String,
    previous: Option<String>,
    final_seq: Option<u64>,
    final_text: String,
    started_ms: u64,
    /// 每个 UTF-8 char 的首见时间；回改时只保留仍相同前缀的时间。
    seen: Vec<(usize, u64)>,
    /// 当前句/当前短窗起点；同一窗口的新请求始终从该点累计重译。
    next_start: usize,
    /// 当前窗口已派发过请求的最大源字节；允许旧前缀结果先显示，再被新前缀覆盖。
    covered_end: usize,
    /// 已收到完整成功结果的覆盖终点；失败只能回退到这里，不能把失败前缀当作已覆盖。
    confirmed_end: usize,
    /// 改文回滚时递增；旧代次的在途结果不得进入新窗口。
    epoch: u64,
    pending: Option<DraftRequest>,
    in_flight: Vec<DraftRequest>,
    translations: BTreeMap<usize, String>,
    next_span: u64,
    failed_end: usize,
    failed_revision: u64,
    failures: u8,
    retry_after_ms: u64,
    finished: bool,
}

pub struct DraftPlanner {
    pub config: DraftConfig,
    next_utterance: u64,
    next_request: u64,
    utterances: BTreeMap<u64, Utterance>,
    dropped: Vec<DraftDrop>,
}

impl DraftPlanner {
    pub fn new(config: DraftConfig) -> Self {
        Self {
            config,
            next_utterance: 1,
            next_request: 1,
            utterances: BTreeMap::new(),
            dropped: Vec::new(),
        }
    }

    /// 第一次非空 P 分配 utteranceId；只有尚未 F 的临时段可继续追加。
    /// 已 F 的段即使原文完全相同也不再复用，新 P 总是新的独立段。
    pub fn partial(&mut self, text: &str, now_ms: u64) -> Option<(u64, u64)> {
        if text.trim().is_empty() {
            return None;
        }
        if let Some((id, u)) = self
            .utterances
            .iter_mut()
            .rev()
            .find(|(_, u)| !u.finished && u.final_seq.is_none())
        {
            if u.text != text {
                update_revision(*id, u, text, now_ms);
                return Some((*id, u.revision));
            }
            if u.text == text {
                return Some((*id, u.revision));
            }
        }
        let id = self.next_utterance;
        self.next_utterance += 1;
        let mut u = new_utterance(id, text, now_ms);
        u.revision = 1;
        self.utterances.insert(id, u);
        Some((id, 1))
    }

    /// 同一识别流当前唯一未定稿临时段由紧随其后的 F 接管，不按文本相似度猜段；
    /// 原文可能被端点解码大幅改写，只要尚未 F 就属于同一流。没有临时段则直接新建。
    pub fn finalize(&mut self, seq: u64, text: &str, now_ms: u64) -> Option<(u64, u64)> {
        if text.trim().is_empty() {
            return None;
        }
        let candidate = self
            .utterances
            .iter_mut()
            .rev()
            .find(|(_, u)| !u.finished && u.final_seq.is_none());
        if let Some((id, u)) = candidate {
            if u.text != text {
                update_revision(*id, u, text, now_ms);
            }
            u.final_seq = Some(seq);
            u.final_text = text.to_owned();
            return Some((*id, u.revision));
        }
        let id = self.next_utterance;
        self.next_utterance += 1;
        let mut u = new_utterance(id, text, now_ms);
        u.revision = 1;
        u.final_seq = Some(seq);
        u.final_text = text.to_owned();
        self.utterances.insert(id, u);
        Some((id, 1))
    }

    /// 识别端点已经重置（包括空结果、异常取消）：退役当前临时段及其在途请求，
    /// 旧回调因找不到 utterance 而被拒绝，下一轮非空 P 必得新编号。
    pub fn endpoint_reset(&mut self) {
        let retire = self
            .utterances
            .iter()
            .rev()
            .find(|(_, u)| !u.finished && u.final_seq.is_none())
            .map(|(id, _)| *id);
        if let Some(id) = retire {
            self.utterances.remove(&id);
        }
    }

    /// 把最近空闲的临时段映射到正式 seq；返回值已经由 finalize 记录。
    pub fn utterance_for_final(&self, seq: u64) -> Option<u64> {
        self.utterances
            .iter()
            .find(|(_, u)| u.final_seq == Some(seq))
            .map(|(id, _)| *id)
    }

    /// 下一次需要唤醒调度器的绝对单调时刻，不依赖新的 P 回调。
    pub fn next_wakeup(&self, now_ms: u64) -> Option<u64> {
        let active: usize = self.utterances.values().map(|u| u.in_flight.len()).sum();
        if active >= self.config.max_in_flight.max(1) {
            // 槽位释放时 cloud_result 会 notify；不能因 pending 已到时而每毫秒空转。
            return None;
        }
        let mut next: Option<u64> = None;
        for u in self.utterances.values().filter(|u| !u.finished) {
            if u.in_flight.len() >= self.config.max_in_flight {
                continue;
            }
            if let Some(req) = &u.pending {
                let at = req.ready_ms.max(now_ms);
                next = Some(next.map_or(at, |old| old.min(at)));
            } else if let Some((ready_units, ready_ms)) = candidate_ready_for(u, now_ms, self.config) {
                let bounded = bounded_end(&u.text, u.next_start, ready_units, self.config.max_source_tokens)
                    .max(u.next_start);
                let candidate_end = if bounded > u.next_start { bounded } else { ready_units };
                if candidate_end <= u.failed_end && u.revision == u.failed_revision {
                    if u.failures >= 2 {
                        continue;
                    }
                    let at = u.retry_after_ms.max(now_ms);
                    next = Some(next.map_or(at, |old| old.min(at)));
                } else {
                    let ready = ready_ms.max(now_ms);
                    next = Some(next.map_or(ready, |old| old.min(ready)));
                }
            }
        }
        next
    }

    /// 定时唤醒、首帧观察到足够字词、或 F 到来时推进调度。
    /// 每个段只保留一个在途和一份可替换的最新待译快照；超限明确记录 dropped，不静默删除。
    pub fn poll(&mut self, now_ms: u64) -> Vec<DraftRequest> {
        let mut active: usize = self.utterances.values().map(|u| u.in_flight.len()).sum();
        let mut ids: Vec<u64> = self.utterances.keys().copied().collect();
        ids.sort_by_key(|id| {
            let u = &self.utterances[id];
            let p = u.pending.as_ref().map_or(u64::MAX, |r| r.deadline_ms);
            let f = u.final_seq.unwrap_or(u64::MAX);
            (f == u64::MAX, p, f, *id)
        });
        let max_inflight = self.config.max_in_flight.max(1);
        let mut newly = Vec::new();
        for id in ids {
            let Some(u) = self.utterances.get_mut(&id) else {
                continue;
            };
            if u.finished {
                continue;
            }
            // 恰好已覆盖满一个短窗且后文继续到来时，先推进到下一窗，避免重复派发同一首窗。
            advance_saturated_window(u, self.config.max_source_tokens);
            if u.pending.is_none()
                && let Some(request) = make_request(self.config, self.next_request, u, now_ms)
            {
                self.next_request += 1;
                u.pending = Some(request);
            }
            if active >= max_inflight {
                // 继续为受限段保留/替换一份最新待译快照，但不超出全局在途上限。
                continue;
            }
            let Some(req) = u.pending.as_ref() else {
                continue;
            };
            if now_ms < req.ready_ms {
                continue;
            }
            let mut request = u.pending.take().expect("pending checked above");
            u.covered_end = request.end_byte.max(u.covered_end);
            request.in_flight_deadline_ms =
                now_ms.saturating_add(self.config.max_in_flight_ms.max(1));
            u.in_flight.push(request.clone());
            // 超过短窗后，大段无停顿语音可从前一窗终点继续；旧结果仍按 start 独立累积。
            advance_saturated_window(u, self.config.max_source_tokens);
            newly.push(request);
            active += 1;
        }
        while self.pending_count() > self.config.max_pending_segments.max(1) {
            let Some(drop_id) = self
                .utterances
                .iter()
                .filter(|(_, item)| item.pending.is_some())
                .max_by_key(|(_, item)| item.pending.as_ref().map_or(0, |r| r.deadline_ms))
                .map(|(id, _)| *id)
            else {
                break;
            };
            if let Some(req) = self
                .utterances
                .get_mut(&drop_id)
                .and_then(|item| item.pending.take())
            {
                self.dropped.push(DraftDrop {
                    utterance_id: req.utterance_id,
                    first_seen_ms: req.first_seen_ms,
                    deadline_ms: req.deadline_ms,
                    reason: "pending_capacity",
                });
            }
        }
        newly
    }

    /// 完成请求并返回累计译文；旧 revision、已改写/已结束的请求永远不能复活。
    #[allow(dead_code)]
    pub fn complete(
        &mut self,
        request_id: u64,
        text: &str,
        complete: bool,
    ) -> Option<DraftTranslation> {
        self.complete_at(request_id, text, complete, 0)
    }

    /// 带调用方单调时钟的完成入口；空结束包按失败处理并进入受控重试退避。
    pub fn complete_at(
        &mut self,
        request_id: u64,
        text: &str,
        complete: bool,
        now_ms: u64,
    ) -> Option<DraftTranslation> {
        let (id, idx) = self.utterances.iter().find_map(|(id, u)| {
            u.in_flight
                .iter()
                .position(|r| r.request_id == request_id)
                .map(|idx| (*id, idx))
        })?;
        let u = self.utterances.get_mut(&id)?;
        let req = u.in_flight.get(idx)?.clone();
        // 追加文字不会取消仍在生成的前缀：旧结果先显示，稍后由更长前缀原位替换。
        let range_valid = req.epoch == u.epoch
            && u.text.get(req.start_byte..req.end_byte) == Some(req.source.as_str());
        if !range_valid {
            u.in_flight.remove(idx);
            return None;
        }
        let partial = text.trim();
        if complete && partial.is_empty() {
            // 空结束包是失败终态，必须释放槽位，不能永久占住后续预译。
            let req = u.in_flight.remove(idx);
            mark_failed(u, &req, now_ms, self.config.retry_backoff_ms);
            return None;
        }
        if partial.is_empty() {
            return None;
        }
        let cumulative = if complete {
            u.in_flight.remove(idx);
            if req.end_byte >= u.failed_end {
                u.failures = 0;
                u.failed_end = 0;
                u.failed_revision = u64::MAX;
            }
            u.translations.insert(req.start_byte, partial.to_owned());
            u.confirmed_end = u.confirmed_end.max(req.end_byte);
            join_translations(&u.translations)
        } else {
            // SSE 首批 token 到达就返回累计预览；仍在途，不能被当作完整结果。
            let mut staged = u.translations.clone();
            staged.insert(req.start_byte, partial.to_owned());
            join_translations(&staged)
        };
        Some(DraftTranslation {
            request_id,
            utterance_id: id,
            span_id: req.span_id,
            // 源前缀仍有效时以当前候选修订号发布，界面不因后续词到来而丢弃此预览。
            revision: u.revision,
            start_byte: req.start_byte,
            end_byte: req.end_byte,
            text: partial.to_owned(),
            cumulative,
            complete,
            final_seq: req.final_seq,
            first_seen_ms: req.first_seen_ms,
        })
    }

    /// 派发后任何失败（本地打开失败、空输出、推理异常）都必须调用，恰好释放一次槽位。
    pub fn fail(&mut self, request_id: u64, now_ms: u64) -> bool {
        let Some((id, idx)) = self.locate_request(request_id) else {
            return false;
        };
        let u = self
            .utterances
            .get_mut(&id)
            .expect("located utterance still exists");
        let req = u.in_flight.remove(idx);
        mark_failed(u, &req, now_ms, self.config.retry_backoff_ms);
        true
    }

    /// 请求级超时：移除全部已过派发截止的在途请求，返回给调用方取消真实传输/清理。
    pub fn expire(&mut self, now_ms: u64) -> Vec<DraftRequest> {
        let mut expired = Vec::new();
        let backoff = self.config.retry_backoff_ms;
        for u in self.utterances.values_mut() {
            let mut index = 0;
            while index < u.in_flight.len() {
                if u.in_flight[index].in_flight_deadline_ms <= now_ms {
                    let req = u.in_flight.remove(index);
                    mark_failed(u, &req, now_ms, backoff);
                    expired.push(req);
                } else {
                    index += 1;
                }
            }
        }
        expired
    }

    #[allow(dead_code)]
    pub fn in_flight_count(&self) -> usize {
        self.utterances.values().map(|u| u.in_flight.len()).sum()
    }

    fn locate_request(&self, request_id: u64) -> Option<(u64, usize)> {
        self.utterances.iter().find_map(|(id, u)| {
            u.in_flight
                .iter()
                .position(|r| r.request_id == request_id)
                .map(|idx| (*id, idx))
        })
    }

    /// 原生识别错误或会话停止时撤销全部未完成段并清空时钟。
    pub fn cancel_all(&mut self) {
        self.utterances.clear();
        self.dropped.clear();
    }

    /// D 已确认正式译文后，后续草稿不得回写。
    pub fn finish(&mut self, utterance_id: u64) {
        if let Some(u) = self.utterances.get_mut(&utterance_id) {
            u.finished = true;
            u.pending = None;
        }
        self.utterances.retain(|_, u| !u.finished);
    }

    #[allow(dead_code)]
    pub fn dropped(&self) -> &[DraftDrop] {
        &self.dropped
    }

    pub fn pending_count(&self) -> usize {
        self.utterances
            .values()
            .filter(|u| u.pending.is_some())
            .count()
    }
}

fn new_utterance(id: u64, text: &str, now_ms: u64) -> Utterance {
    let mut seen = Vec::new();
    for (at, _) in text.char_indices() {
        seen.push((at, now_ms));
    }
    Utterance {
        id,
        revision: 0,
        text: text.to_owned(),
        previous: None,
        final_seq: None,
        final_text: String::new(),
        started_ms: now_ms,
        seen,
        next_start: 0,
        covered_end: 0,
        confirmed_end: 0,
        epoch: 0,
        pending: None,
        in_flight: Vec::new(),
        translations: BTreeMap::new(),
        next_span: 1,
        failed_end: 0,
        failed_revision: u64::MAX,
        failures: 0,
        retry_after_ms: 0,
        finished: false,
    }
}

fn mark_failed(u: &mut Utterance, req: &DraftRequest, now_ms: u64, backoff_ms: u64) {
    if req.end_byte == u.failed_end && req.revision == u.failed_revision {
        u.failures = u.failures.saturating_add(1);
    } else {
        u.failed_end = req.end_byte;
        u.failed_revision = req.revision;
        u.failures = 1;
    }
    u.retry_after_ms = now_ms.saturating_add(backoff_ms.max(1));
    u.covered_end = u.confirmed_end.max(req.start_byte);
}

fn update_revision(id: u64, u: &mut Utterance, text: &str, now_ms: u64) {
    let prefix = common_prefix_bytes(&u.text, text);
    let old = std::mem::replace(&mut u.text, text.to_owned());
    u.previous = Some(old);
    u.revision += 1;
    u.pending = None;
    let mut seen = Vec::new();
    for (at, _) in text.char_indices() {
        let at_time = u
            .seen
            .iter()
            .find(|(old_at, _)| *old_at == at)
            .map(|(_, t)| *t)
            .unwrap_or(now_ms);
        seen.push((at, if at < prefix { at_time } else { now_ms }));
    }
    u.seen = seen;
    if prefix < u.covered_end {
        // 回改进入已送译内容：旧前缀不可再与新原文拼成一句，从段首重译并让旧代次失效。
        u.translations.clear();
        u.next_start = 0;
        u.covered_end = 0;
        u.confirmed_end = 0;
        u.epoch += 1;
        u.failed_end = 0;
        u.failed_revision = u64::MAX;
        u.failures = 0;
    } else if text.len() > u.failed_end {
        // 后续新词到达后允许对新快照做一次受控尝试，不沿用旧前缀的“已失败两次”判定。
        u.failures = 0;
    }
    // 回改跨入已在途范围：真实在途请求仍占用唯一槽位直至回调收尾，完成时因范围不匹配被拒绝；
    // 不能在网络仍运行时删掉它并并发发出第二个请求。
    let _ = id;
}

fn candidate_ready_for(u: &Utterance, now_ms: u64, config: DraftConfig) -> Option<(usize, u64)> {
    let start = u.next_start;
    let full_end = u.text.len();
    if start >= full_end {
        return None;
    }
    let tail = &u.text[start..];
    let first_seen = seen_at(u, start);
    let preferred = first_seen.saturating_add(config.preferred_ms);
    let deadline = first_seen.saturating_add(config.deadline_ms);
    let ready_units = if u.final_seq.is_some() {
        char_boundary_at_or_before(&u.text, full_end)
    } else {
        available_boundary(&u.text, full_end, start, true)
    };
    if ready_units <= start {
        return None;
    }
    // 只增空白不算新词；重复相同可译前缀不反复请求。
    let new_text = u.text.get(start..ready_units)?.trim_end();
    let covered_to = char_boundary_at_or_before(&u.text, u.covered_end.max(start).min(full_end));
    let covered_text = u.text.get(start..covered_to)?.trim_end();
    if new_text.len() <= covered_text.len() {
        return None;
    }
    let units = source_units(&u.text[start..ready_units]);
    if units == 0 {
        // 标点/空白不能单独冒充一个“词”触发翻译。
        return None;
    }
    let threshold = min_units(tail, &config).max(1);
    let strong = strong_boundary(&u.text, ready_units, start);
    let ready_ms = if now_ms >= deadline {
        now_ms
    } else if units >= threshold || strong {
        preferred
    } else {
        deadline
    };
    Some((ready_units, ready_ms))
}

/// 生成当前未被请求覆盖的最新快照。旧 pending 会被替换，但首见时钟、绝对截止不重置。
fn make_request(
    config: DraftConfig,
    next_request: u64,
    u: &mut Utterance,
    now_ms: u64,
) -> Option<DraftRequest> {
    if u.next_start >= u.text.len() {
        return None;
    }
    let (mut candidate_end, ready_ms) = candidate_ready_for(u, now_ms, config)?;
    let bounded = bounded_end(
        &u.text,
        u.next_start,
        candidate_end,
        config.max_source_tokens,
    )
    .max(u.next_start);
    if bounded > u.next_start {
        candidate_end = bounded;
    }
    // 同一个短窗从起点累计送译：新增词出现时重译整句前缀，而不是把碎片译文相加。
    let source = u.text.get(u.next_start..candidate_end)?.to_owned();
    let context_start = previous_boundary(&u.text, u.next_start, config.max_source_tokens);
    let context = u
        .text
        .get(context_start..u.next_start)
        .unwrap_or_default()
        .to_owned();
    let first_seen = seen_at(u, u.next_start);
    let deadline = first_seen.saturating_add(config.deadline_ms);
    let is_final = u.final_seq.is_some();
    let mut request_ready_ms = if is_final {
        now_ms
    } else {
        ready_ms.min(deadline).max(now_ms)
    };
    if candidate_end <= u.failed_end && u.revision == u.failed_revision {
        // 同一失败前缀最多重试一次；之后等原文继续增长产生新快照，避免高 CPU 空转。
        if u.failures >= 2 {
            return None;
        }
        request_ready_ms = request_ready_ms.max(u.retry_after_ms);
    }
    let req = DraftRequest {
        request_id: next_request,
        utterance_id: u.id,
        span_id: u.next_span,
        revision: u.revision,
        start_byte: u.next_start,
        end_byte: candidate_end,
        source,
        context,
        first_seen_ms: first_seen,
        ready_ms: request_ready_ms,
        deadline_ms: deadline,
        in_flight_deadline_ms: 0,
        final_seq: u.final_seq,
        epoch: u.epoch,
    };
    u.next_span += 1;
    Some(req)
}

/// 当前窗口已覆盖满 max_source_tokens 且后文还有内容时，才进入下一短窗。
/// 同一自然句未超短窗时不调用，新增词会重译完整句前缀并原位替换累计译文。
fn advance_saturated_window(u: &mut Utterance, max_units: usize) {
    let start = u.next_start;
    if start >= u.text.len() || source_units(&u.text[start..]) <= max_units {
        return;
    }
    let covered = char_boundary_at_or_before(&u.text, u.covered_end.min(u.text.len()));
    if covered <= start || source_units(&u.text[start..covered]) < max_units {
        return;
    }
    let bounded = bounded_end(&u.text, start, u.text.len(), max_units);
    // 追加的空白可能把“到第 33 个单位前”的边界向后推，但已覆盖满 32 个单位即可进入下一窗。
    if bounded > start && covered <= bounded {
        u.pending = None;
        u.next_start = bounded;
        u.covered_end = bounded;
    }
}

fn min_units(text: &str, config: &DraftConfig) -> usize {
    if text.chars().any(is_cjk) {
        config.min_cjk_chars
    } else {
        config.min_latin_words
    }
}

fn is_cjk(c: char) -> bool {
    matches!(c as u32, 0x3400..=0x9FFF | 0xF900..=0xFAFF | 0x20000..=0x2FA1F)
}

fn source_units(text: &str) -> usize {
    let mut units = 0;
    let mut word = false;
    for ch in text.chars() {
        if ch.is_whitespace() || is_punctuation(ch) {
            word = false;
        } else if is_cjk(ch) {
            units += 1;
            word = false;
        } else if ch.is_alphanumeric() {
            if !word {
                units += 1;
                word = true;
            }
        } else {
            word = false;
        }
    }
    units
}

fn is_punctuation(c: char) -> bool {
    c.is_ascii_punctuation() || matches!(c, '，' | '。' | '！' | '？' | '；' | '：' | '、')
}

fn strong_boundary(text: &str, end: usize, start: usize) -> bool {
    let Some(prefix) = text.get(start..end) else {
        return false;
    };
    prefix.chars().last().is_some_and(|c| {
        matches!(
            c,
            '.' | '!' | '?' | ',' | ';' | ':' | '。' | '！' | '？' | '，' | '；' | '：'
        )
    })
}

fn available_boundary(text: &str, end: usize, start: usize, keep_words: bool) -> usize {
    let end = end.min(text.len());
    let end = char_boundary_at_or_before(text, end);
    if end <= start {
        return start;
    }
    if !keep_words {
        return end;
    }
    let prefix = &text[start..end];
    let last = prefix.chars().last().unwrap_or_default();
    if last.is_whitespace() || strong_boundary(text, end, start) || is_cjk(last) {
        return end;
    }
    // 英文候选可能仍缺最后一个音节：只送到最近完整词边界，保留易变的末词。
    match prefix.char_indices().rev().find(|(_, c)| c.is_whitespace()) {
        Some((at, _)) if at > 0 => start + at + 1,
        // 只有一个新词（尚无空格词界）时不能永远空等；立即送出这一词，后续再重译整句。
        _ => end,
    }
}

fn bounded_end(text: &str, start: usize, end: usize, max_units: usize) -> usize {
    if max_units == 0 || start >= end {
        return start.max(0).min(text.len()).min(end);
    }
    if source_units(&text[start..end]) <= max_units {
        return end;
    }
    let mut units = 0;
    let mut word = false;
    let mut cut = start;
    for (offset, ch) in text[start..end].char_indices() {
        let next = start + offset + ch.len_utf8();
        if is_cjk(ch) {
            if units >= max_units {
                return cut;
            }
            units += 1;
            word = false;
            cut = next;
        } else if ch.is_alphanumeric() {
            if !word {
                if units >= max_units {
                    // 第 33 个单位开始前才切：第 32 个英文词完整保留，不切半个单词。
                    return cut;
                }
                units += 1;
                word = true;
            }
            cut = next;
        } else {
            // 空白与标点跟随前一个完整单位，下一窗从第 33 个单位的起点开始。
            word = false;
            cut = next;
        }
    }
    cut.min(end)
}

fn previous_boundary(text: &str, start: usize, max_units: usize) -> usize {
    let prefix = &text[..start];
    let mut units = 0;
    for (at, ch) in prefix.char_indices().rev() {
        if ch.is_whitespace() {
            if units > 0 {
                return at + ch.len_utf8();
            }
        } else if is_cjk(ch)
            || (ch.is_ascii_alphanumeric()
                && !prefix[..at]
                    .chars()
                    .next_back()
                    .is_some_and(|c| c.is_ascii_alphanumeric()))
        {
            units += 1;
        }
        if units >= max_units {
            return at;
        }
    }
    if prefix.len() > 128 {
        char_boundary_at_or_before(text, prefix.len() - 128)
    } else {
        0
    }
}

/// 跨预译短窗组合累计译文：英文/数字边界若两侧都缺空白则补一个空格，中文与标点直接拼接。
fn join_translations(translations: &BTreeMap<usize, String>) -> String {
    let mut output = String::new();
    for text in translations.values() {
        let piece = text.trim();
        if piece.is_empty() {
            continue;
        }
        if let (Some(left), Some(right)) = (output.chars().last(), piece.chars().next())
            && left.is_ascii_alphanumeric()
            && right.is_ascii_alphanumeric()
        {
            output.push(' ');
        }
        output.push_str(piece);
    }
    output
}

fn common_prefix_bytes(a: &str, b: &str) -> usize {
    a.char_indices()
        .zip(b.char_indices())
        .take_while(|((_, x), (_, y))| x == y)
        .last()
        .map_or(0, |((at, ch), _)| at + ch.len_utf8())
}

fn char_boundary_at_or_before(text: &str, mut at: usize) -> usize {
    at = at.min(text.len());
    while at > 0 && !text.is_char_boundary(at) {
        at -= 1;
    }
    at
}

fn seen_at(u: &Utterance, byte: usize) -> u64 {
    let at = char_boundary_at_or_before(&u.text, byte);
    u.seen
        .iter()
        .rev()
        .find(|(offset, _)| *offset <= at)
        .map(|(_, time)| *time)
        .unwrap_or(u.started_ms)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cfg() -> DraftConfig {
        DraftConfig::default()
    }

    #[test]
    fn partial_gets_stable_id_and_increasing_revision() {
        let mut p = DraftPlanner::new(cfg());
        assert_eq!(p.partial("The", 0), Some((1, 1)));
        assert_eq!(p.partial("The central bank", 30), Some((1, 2)));
        assert_eq!(p.partial("The central bank", 60), Some((1, 2)));
        let (id, rev) = p.finalize(7, "The central bank", 80).unwrap();
        assert_eq!((id, rev), (1, 2));
        assert_eq!(p.utterance_for_final(7), Some(1));
    }

    #[test]
    fn twenty_five_seconds_without_endpoint_keeps_producing_before_final() {
        let mut p = DraftPlanner::new(cfg());
        let words = "The central bank has cut rates and markets reacted immediately while analysts continued to debate the path ahead for inflation growth employment and future policy decisions across several regions";
        let all = words.to_owned();
        let mut delivered = std::collections::HashSet::new();
        let mut count = 0;
        for step in 0..=850u64 {
            let t = step * 30;
            let take = ((step as usize * words.len()) / 851)
                .max(1)
                .min(words.len());
            let candidate = words
                .chars()
                .take(words.chars().count() * take / words.len())
                .collect::<String>();
            p.partial(&candidate, t);
            for req in p.poll(t) {
                assert_eq!(req.final_seq, None);
                assert!(req.end_byte <= all.len());
                assert!(delivered.insert(req.request_id), "request not duplicated");
                count += 1;
                let done = p
                    .complete(req.request_id, &format!("译文{}", req.request_id), true)
                    .unwrap();
                assert!(done.first_seen_ms <= t);
            }
            let _ = t;
        }
        assert!(count >= 2, "must pretranslate without F");
    }

    #[test]
    fn first_word_translates_immediately_then_growing_prefix_replaces_old_translation() {
        let mut p = DraftPlanner::new(cfg());
        p.partial("The", 100);
        // 不等第二个词：首个词的可译前缀在首帧即可派发。
        assert_eq!(p.next_wakeup(100), Some(100));
        assert!(p.poll(99).is_empty());
        let req = p.poll(100);
        assert_eq!(req.len(), 1);
        assert_eq!(req[0].source, "The");
        assert_eq!(req[0].first_seen_ms, 100);
        assert_eq!(req[0].deadline_ms, 1050);
        // 在首个请求尚未返回时继续识别到多个词：新结果不能取消；旧前缀先返回也能显示。
        p.partial("The central bank", 160);
        assert!(p.poll(160).is_empty(), "one in-flight draft");
        assert_eq!(p.pending_count(), 1, "latest growing snapshot is waiting");
        let old = p.complete(req[0].request_id, "这", true).unwrap();
        assert_eq!(
            old.revision, 2,
            "old prefix is republished under current revision"
        );
        assert_eq!(old.cumulative, "这");
        let next = p.poll(160).remove(0);
        assert_eq!(next.start_byte, 0, "re-translate the whole sentence prefix");
        assert_eq!(
            next.source, "The central ",
            "whole growing words, not a suffix fragment"
        );
        let full = p.complete(next.request_id, "央行", true).unwrap();
        assert_eq!(full.revision, 2);
        assert_eq!(
            full.cumulative, "央行",
            "new sentence translation replaces old word draft"
        );
        assert!(
            p.poll(170).is_empty(),
            "unchanged covered prefix does not resend"
        );
        assert_eq!(p.next_wakeup(170), None);
        // 中文同样首字/首词即发，不能等凑够四个字。
        let mut chinese = DraftPlanner::new(cfg());
        chinese.partial("你", 200);
        assert_eq!(chinese.poll(200).remove(0).source, "你");
        // 纯标点不是有效词，不产生无意义请求。
        let mut punctuation = DraftPlanner::new(cfg());
        punctuation.partial("...", 0);
        assert!(punctuation.poll(1000).is_empty());
        assert_eq!(punctuation.next_wakeup(1000), None);
    }

    #[test]
    fn rewrite_invalidates_changed_prefix_and_preserves_clock() {
        let mut p = DraftPlanner::new(cfg());
        p.partial("The central bank", 0);
        let req = p.poll(1000).remove(0);
        let first = req.first_seen_ms;
        p.complete(req.request_id, "央行", true).unwrap();
        p.partial("The central bank has cut rates", 1100);
        let rev = p
            .partial("The central banks have cut rates", 1200)
            .unwrap()
            .1;
        assert_eq!(rev, 3);
        let next = p.poll(1300);
        for r in &next {
            assert_eq!(r.revision, rev);
            assert_eq!(r.first_seen_ms, first);
        }
        assert!(p.complete(req.request_id, "旧结果", true).is_none());
    }

    #[test]
    fn direct_final_and_final_before_preview_keep_priority() {
        let mut p = DraftPlanner::new(cfg());
        let (id, rev) = p.finalize(9, "Direct final text", 20).unwrap();
        let req = p.poll(20).remove(0);
        assert_eq!(
            (req.utterance_id, req.revision, req.final_seq),
            (id, rev, Some(9))
        );
        let done = p.complete(req.request_id, "直接终译", true).unwrap();
        assert!(done.complete);
        assert_eq!(done.final_seq, Some(9));
    }

    #[test]
    fn utf8_and_emoji_range_never_splits_a_character() {
        let mut p = DraftPlanner::new(cfg());
        p.partial("今天用AI。Hello 😀世界！", 10);
        let reqs = p.poll(10_000);
        for r in &reqs {
            assert!(r.source.is_char_boundary(r.start_byte));
            assert!(r.source.is_char_boundary(r.end_byte));
            assert!(std::str::from_utf8(&r.source.as_bytes()).is_ok());
        }
    }

    #[test]
    fn pending_is_bounded_and_drop_is_reported_not_silent() {
        let mut c = cfg();
        c.max_pending_segments = 1;
        c.max_in_flight = 1;
        let mut p = DraftPlanner::new(c);
        let texts = [
            "First final has enough words",
            "Second final has enough words",
            "Third final has enough words",
            "Fourth final has enough words",
        ];
        for (i, text) in texts.iter().enumerate() {
            if i == 0 {
                p.finalize(1, text, 0).unwrap();
            } else {
                let (id, _) = p.partial(text, 0).unwrap();
                assert_eq!(id, i as u64 + 1);
                p.finalize(i as u64 + 1, text, 0).unwrap();
            }
        }
        let first = p.poll(650);
        assert_eq!(first.len(), 1, "global in-flight bound");
        assert_eq!(p.pending_count(), 1, "pending capacity is explicit");
        assert_eq!(
            p.dropped().len(),
            2,
            "two older-deadline snapshots carry visible drop records"
        );
        assert!(p.dropped().iter().all(|d| d.reason == "pending_capacity"));
        assert!(
            p.next_wakeup(660).is_none(),
            "full slots wait for completion notify, not spin"
        );
        p.complete(first[0].request_id, "译文", true).unwrap();
        assert!(
            !p.poll(700).is_empty(),
            "the retained pending snapshot runs next"
        );
    }

    #[test]
    fn cancel_and_finish_prevent_late_revival() {
        let mut p = DraftPlanner::new(cfg());
        p.partial("Some words here", 0);
        let req = p.poll(1000).remove(0);
        p.finish(req.utterance_id);
        assert!(p.complete(req.request_id, "迟到译文", true).is_none());
        p.cancel_all();
        assert!(p.poll(2000).is_empty());
        assert!(p.next_wakeup(2000).is_none());
    }

    #[test]
    fn streaming_partial_keeps_inflight_until_complete_and_empty_done_frees_slot() {
        let mut p = DraftPlanner::new(cfg());
        p.partial("The central bank", 100);
        let req = p.poll(750).remove(0);
        let partial = p.complete(req.request_id, "央行", false).unwrap();
        assert!(!partial.complete);
        assert_eq!(partial.cumulative, "央行");
        assert!(p.poll(800).is_empty(), "same request remains in flight");
        let full = p.complete(req.request_id, "央行已降息", true).unwrap();
        assert!(full.complete);
        assert_eq!(full.cumulative, "央行已降息");
        p.partial("The central bank said more words", 900);
        let next = p.poll(2000).remove(0);
        assert!(p.complete(next.request_id, "", true).is_none());
        p.partial("The central bank said more words today", 2100);
        // 空结束包之后槽位已释放，下一次截止仍可继续派发。
        let rest = p.poll(5000);
        assert!(!rest.is_empty());
    }

    #[test]
    fn finalized_utterance_id_is_never_reused_and_empty_endpoint_retires() {
        let mut p = DraftPlanner::new(cfg());
        assert_eq!(p.partial("hello", 0), Some((1, 1)));
        // 端点改写很大仍接管同一识别流的临时段，不按文本相似度新建孤儿段。
        assert_eq!(p.finalize(1, "hello world, a completely rewritten tail", 10), Some((1, 2)));
        let finalized = p.poll(10).remove(0);
        assert_eq!(finalized.utterance_id, 1);
        assert_eq!(p.utterance_for_final(1), Some(1));
        p.complete(finalized.request_id, "完整译文", true).unwrap();
        p.finish(1);
        // 旧段已 F 即不能被同文新 P 复用。
        assert_eq!(p.partial("hello", 20), Some((2, 1)));
        // 空端点退役当前临时段（含同文），下一轮必得新 ID；旧 ID 的迟到回调被拒绝。
        let req = p.poll(20).into_iter().find(|r| r.utterance_id == 2).unwrap();
        p.endpoint_reset();
        assert!(p.complete(req.request_id, "迟到", true).is_none());
        assert_eq!(p.partial("hello", 30), Some((3, 1)));
    }

    #[test]
    fn bounded_window_keeps_32nd_english_word_whole_and_advances_after_append() {
        let mut p = DraftPlanner::new(cfg());
        let prefix = format!("{}international markets continue", "a ".repeat(31));
        p.partial(&prefix, 0);
        let first = p.poll(0).remove(0);
        assert!(first.source.trim_end().ends_with("international"), "must not cut a word: {:?}", first.source);
        assert_eq!(source_units(&first.source), 32);
        assert_eq!(p.complete(first.request_id, "第一窗", true).unwrap().complete, true);
        let second = p.poll(1).remove(0);
        assert_eq!(second.start_byte, first.end_byte, "next window starts at previous boundary");
        assert!(second.source.starts_with("markets"), "no overlap/leak: {:?}", second.source);

        // 恰好 32 个单位的首窗已被覆盖后，追加后文必须先推进窗口，不能重复派发/卡死。
        let mut exact = DraftPlanner::new(cfg());
        let baseline = "a ".repeat(32);
        exact.partial(&baseline, 0);
        let req = exact.poll(0).remove(0);
        assert_eq!(source_units(&req.source), 32);
        exact.complete(req.request_id, "首窗", true).unwrap();
        exact.partial(&format!("{baseline} extra tail"), 10).unwrap();
        let next = exact.poll(10).remove(0);
        assert!(next.start_byte > 0, "must advance to appended content: {next:?}");
        assert!(next.source.contains("extra"), "next window covers new tail: {:?}", next.source);
    }

    #[test]
    fn timeout_failure_releases_slot_with_backoff_and_no_busy_spin() {
        let mut config = cfg();
        config.max_in_flight_ms = 1_000;
        let mut p = DraftPlanner::new(config);
        p.partial("hello world", 0);
        let req = p.poll(0).remove(0);
        assert_eq!(p.in_flight_count(), 1);
        let expired = p.expire(req.in_flight_deadline_ms);
        assert_eq!(expired.len(), 1);
        assert_eq!(p.in_flight_count(), 0);
        assert!(p.complete(req.request_id, "迟到", true).is_none());
        // 失败后受控退避，不是立刻空转；一次重试仍失败则跳过该前缀直到原文增长。
        assert!(p.poll(req.in_flight_deadline_ms).is_empty());
        let retry = p.poll(req.in_flight_deadline_ms + config.retry_backoff_ms).remove(0);
        assert_eq!(retry.source, req.source);
        assert!(p.fail(retry.request_id, 2_000));
        assert!(p.poll(2_100).is_empty());
        assert_eq!(p.next_wakeup(2_100), None);
        p.partial("hello world again ", 2_200).unwrap();
        let newer = p.poll(2_200).remove(0);
        assert!(newer.source.contains("again"));
    }

    #[test]
    fn cross_window_translation_keeps_english_word_separation() {
        let mut config = cfg();
        config.max_source_tokens = 2;
        let mut p = DraftPlanner::new(config);
        p.partial("one two three", 0);
        let first = p.poll(0).remove(0);
        assert_eq!(first.source, "one two ");
        let done = p.complete(first.request_id, "uno dos", true).unwrap();
        assert_eq!(done.cumulative, "uno dos");
        let second = p.poll(1).remove(0);
        assert_eq!(second.source, "three");
        let done = p.complete(second.request_id, "tres", true).unwrap();
        assert_eq!(done.cumulative, "uno dos tres", "english blocks must not glue words");
    }
}
