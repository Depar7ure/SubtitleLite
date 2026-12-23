use std::collections::VecDeque;

pub const EVENT_CAPACITY: usize = 16;
pub const MAX_EVENT_BYTES: usize = 8192;

/// 原生到 Kotlin 的有界事件队列。预览、进度可被合并或丢弃；定稿、精修、最终译文、
/// 失败终态与云端/引擎控制事件受保护。关键事件本身溢出时淘汰最旧的关键事件，
/// 并用 O 事件报告累计丢弃数量与序号范围，不假造缺失的历史段落。
pub struct EventQueue {
    entries: VecDeque<Entry>,
    capacity: usize,
    dropped: u64,
    dropped_first_seq: Option<u64>,
    dropped_last_seq: Option<u64>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Priority {
    Partial,
    Preview,
    Progress,
    Critical,
}

#[derive(Clone)]
struct Entry {
    kind: char,
    text: String,
}

impl Default for EventQueue {
    fn default() -> Self {
        Self::new(EVENT_CAPACITY)
    }
}

impl EventQueue {
    pub fn new(capacity: usize) -> Self {
        Self {
            entries: VecDeque::with_capacity(capacity),
            capacity: capacity.max(2),
            dropped: 0,
            dropped_first_seq: None,
            dropped_last_seq: None,
        }
    }

    pub fn emit(&mut self, kind: &str, text: &str) {
        let bytes = kind.as_bytes();
        if bytes.len() != 1 || !bytes[0].is_ascii_alphabetic() || bytes[0] == b'O' {
            return;
        }
        let kind = bytes[0] as char;
        let text = truncate_utf8(text, MAX_EVENT_BYTES - 2).to_owned();
        let seq = seq_of(&text);
        match kind {
            'P' => {
                self.entries.retain(|entry| entry.kind != 'P');
            }
            'V' => {
                // 每段只保留最新累计译文；合并后首个有效内容仍需最先被界面取走。
                if let Some(utterance) = text.split('\t').next() {
                    self.entries.retain(|entry| {
                        entry.kind != 'V' || entry.text.split('\t').next() != Some(utterance)
                    });
                }
            }
            'T' => {
                if let Some(seq) = seq {
                    self.entries
                        .retain(|entry| !(entry.kind == 'T' && seq_of(&entry.text) == Some(seq)));
                }
            }
            'D' => {
                // D 已包含最终全文，它替代同句所有未消费的预览与进度/失败终态。
                if let Some(seq) = seq {
                    self.entries.retain(|entry| {
                        !(matches!(entry.kind, 'T' | 'S') && seq_of(&entry.text) == Some(seq))
                    });
                }
            }
            'R' => {
                // 原文精修后旧预览失配；最终译文不受此规则影响。
                if let Some(seq) = seq {
                    self.entries
                        .retain(|entry| !(entry.kind == 'T' && seq_of(&entry.text) == Some(seq)));
                }
            }
            'F' => {
                // F 只替换实时临时行。旧句流式 T 只按同号合并/由 D 撤销；
                // 队列压力时下面再按优先级淘汰可替代事件，不在正常路径跨号删除。
                self.entries.retain(|entry| entry.kind != 'P');
            }
            'S' => match priority(kind, &text) {
                Priority::Progress => {
                    if let Some(seq) = seq {
                        if self.entries.iter().any(|entry| {
                            priority(entry.kind, &entry.text) == Priority::Progress
                                && seq_of(&entry.text).is_some_and(|old| old >= seq)
                        }) {
                            return;
                        }
                        self.entries.retain(|entry| {
                            !(priority(entry.kind, &entry.text) == Priority::Progress
                                && seq_of(&entry.text).is_some_and(|old| old <= seq))
                        });
                        // 云端失败转本地时，旧云端残片不能留给界面或后续合并使用。
                        self.entries.retain(|entry| {
                            !(entry.kind == 'T' && seq_of(&entry.text) == Some(seq))
                        });
                    }
                }
                Priority::Critical => {
                    if let Some(seq) = seq {
                        self.entries.retain(|entry| {
                            !(matches!(entry.kind, 'T' | 'S') && seq_of(&entry.text) == Some(seq))
                        });
                    }
                }
                _ => {}
            },
            _ => {}
        }

        let incoming_priority = priority(kind, &text);
        let incoming = Entry { kind, text };
        if self.entries.len() >= self.capacity {
            if incoming_priority == Priority::Critical {
                while self.entries.len() >= self.capacity {
                    if self.drop_one_replaceable() {
                        continue;
                    }
                    if !self.drop_oldest_critical() {
                        return;
                    }
                }
                self.entries.push_back(incoming);
                self.ensure_overflow_report();
                return;
            }
            // 较低优先级的新事件可能本身就是可丢弃的：不挤掉任何受保护事件。
            if self.drop_one_replaceable_older_than(incoming_priority) {
                self.entries.push_back(incoming);
            }
            return;
        }
        self.entries.push_back(incoming);
    }

    pub fn pop_front(&mut self) -> Option<String> {
        let entry = self.entries.pop_front()?;
        Some(format!("{}\t{}", entry.kind, entry.text))
    }

    fn drop_one_replaceable(&mut self) -> bool {
        // 优先丢掉仅用于实时展示、之后会被 D 覆盖的流式预览，再丢进度，最后是临时原文。
        for kind in *b"VTP" {
            if let Some(index) = self.entries.iter().position(|entry| {
                let p = priority(entry.kind, &entry.text);
                ((kind == b'T' || kind == b'V') && p == Priority::Preview)
                    || (kind == b'P' && p == Priority::Partial)
            }) {
                self.entries.remove(index);
                return true;
            }
        }
        if let Some(index) = self
            .entries
            .iter()
            .position(|entry| priority(entry.kind, &entry.text) == Priority::Progress)
        {
            self.entries.remove(index);
            return true;
        }
        false
    }

    fn drop_one_replaceable_older_than(&mut self, _incoming: Priority) -> bool {
        // 新预览到来时先合并同号 T；仍满时只可能由可替代旧事件腾位。
        self.drop_one_replaceable()
    }

    fn drop_oldest_critical(&mut self) -> bool {
        let Some(index) = self.entries.iter().position(|entry| {
            entry.kind != 'O' && priority(entry.kind, &entry.text) == Priority::Critical
        }) else {
            return false;
        };
        let dropped = self
            .entries
            .remove(index)
            .expect("位于有效下标的事件必然存在");
        self.dropped = self.dropped.saturating_add(1);
        if let Some(seq) = seq_of(&dropped.text) {
            self.dropped_first_seq = Some(self.dropped_first_seq.map_or(seq, |old| old.min(seq)));
            self.dropped_last_seq = Some(self.dropped_last_seq.map_or(seq, |old| old.max(seq)));
        }
        true
    }

    fn overflow_text(&self) -> String {
        let first = self
            .dropped_first_seq
            .map_or_else(|| "-".to_owned(), |v| v.to_string());
        let last = self
            .dropped_last_seq
            .map_or_else(|| "-".to_owned(), |v| v.to_string());
        format!("{}\t{first}\t{last}", self.dropped)
    }

    fn ensure_overflow_report(&mut self) {
        if self.dropped == 0 {
            return;
        }
        let text = self.overflow_text();
        if let Some(existing) = self.entries.iter_mut().find(|entry| {
            entry.kind == 'O' && priority(entry.kind, &entry.text) == Priority::Critical
        }) {
            existing.text = text;
            return;
        }
        if self.entries.len() >= self.capacity
            && !self.drop_one_replaceable()
            && !self.drop_oldest_critical()
        {
            return;
        }
        self.entries.push_back(Entry {
            kind: 'O',
            text: self.overflow_text(),
        });
    }
}

impl std::fmt::Debug for EventQueue {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        // 测试失败时不把字幕正文打印到日志。
        f.debug_struct("EventQueue")
            .field("len", &self.entries.len())
            .field("capacity", &self.capacity)
            .field("dropped", &self.dropped)
            .finish()
    }
}

fn priority(kind: char, text: &str) -> Priority {
    match kind {
        'P' => Priority::Partial,
        'T' => Priority::Preview,
        'V' => Priority::Preview,
        'S' => match status_code(text) {
            Some("loading" | "translating") => Priority::Progress,
            Some("missing" | "unavailable" | "off" | "disabled") => Priority::Critical,
            // 旧成功来源状态没有正文，新协议由 D 携带；其余进度样状态可被丢弃。
            Some("cache" | "offline" | "cloud" | "fallback") => Priority::Progress,
            _ => Priority::Critical,
        },
        // F、R、D、C、E 与未知事件均视为受保护。
        _ => Priority::Critical,
    }
}

fn seq_of(text: &str) -> Option<u64> {
    text.split_once('\t').and_then(|(seq, _)| seq.parse().ok())
}

fn status_code(text: &str) -> Option<&str> {
    text.split_once('\t').map(|(_, code)| code)
}

pub fn truncate_utf8(text: &str, max_bytes: usize) -> &str {
    if text.len() <= max_bytes {
        return text;
    }
    let mut end = max_bytes;
    while !text.is_char_boundary(end) {
        end -= 1;
    }
    &text[..end]
}

#[cfg(test)]
mod tests {
    use super::*;

    struct WireCase {
        name: &'static str,
        kind: &'static str,
        payload: String,
        wire: &'static str,
    }

    fn wire_cases() -> Vec<WireCase> {
        let fixture = include_str!("../../tests/fixtures/native_events.tsv");
        fixture
            .lines()
            .filter(|line| !line.is_empty() && !line.starts_with('#'))
            .map(|line| {
                let mut fields = line.splitn(4, '\t');
                WireCase {
                    name: fields.next().unwrap_or_default(),
                    kind: fields.next().unwrap_or_default(),
                    payload: unescape(fields.next().unwrap_or_default()),
                    wire: fields.next().unwrap_or_default(),
                }
            })
            .collect()
    }

    fn unescape(value: &str) -> String {
        let mut output = String::new();
        let mut chars = value.chars();
        while let Some(ch) = chars.next() {
            if ch != '\\' {
                output.push(ch);
                continue;
            }
            match chars.next() {
                Some('t') => output.push('\t'),
                Some('n') => output.push('\n'),
                Some('\\') => output.push('\\'),
                Some(other) => {
                    output.push('\\');
                    output.push(other);
                }
                None => output.push('\\'),
            }
        }
        output
    }

    #[test]
    fn shared_wire_vectors_are_encoded_identically() {
        for case in wire_cases().into_iter().filter(|case| case.kind != "O") {
            let mut queue = EventQueue::new(16);
            queue.emit(case.kind, &case.payload);
            let Some(wire) = queue.pop_front() else {
                panic!("missing {}", case.name);
            };
            assert_eq!(wire, case.wire, "{}", case.name);
        }
    }

    #[test]
    fn final_done_survives_pending_preview_and_newer_sentence() {
        let mut queue = EventQueue::new(16);
        queue.emit("F", "1\tHello.");
        queue.emit("T", "1\t你好");
        queue.emit("D", "1\tcloud\t你好");
        queue.emit("F", "2\tWorld.");
        queue.emit("T", "2\t世界");
        queue.emit("D", "2\toffline\t世界");
        assert_eq!(queue.pop_front().unwrap(), "F\t1\tHello.");
        assert_eq!(queue.pop_front().unwrap(), "D\t1\tcloud\t你好");
        assert_eq!(queue.pop_front().unwrap(), "F\t2\tWorld.");
        assert_eq!(queue.pop_front().unwrap(), "D\t2\toffline\t世界");
        assert!(queue.pop_front().is_none());
    }

    #[test]
    fn done_replaces_only_same_sequence_preview() {
        let mut queue = EventQueue::new(16);
        queue.emit("T", "1\t旧的预览");
        queue.emit("T", "2\t第二句预览");
        queue.emit("D", "1\tcache\t最终译文\t含制表符");
        let first = queue.pop_front().unwrap();
        assert!(
            first.starts_with("T\t2\t"),
            "other sequence preview must remain"
        );
        assert_eq!(
            queue.pop_front().unwrap(),
            "D\t1\tcache\t最终译文\t含制表符"
        );
        assert!(queue.pop_front().is_none());
    }

    #[test]
    fn normal_path_keeps_other_sequence_preview_until_done_or_pressure() {
        let mut queue = EventQueue::new(16);
        queue.emit("T", "1\t第一句预览");
        queue.emit("F", "2\t第二句");
        queue.emit("T", "2\t第二句预览");
        assert_eq!(queue.pop_front().unwrap(), "T\t1\t第一句预览");
        assert_eq!(queue.pop_front().unwrap(), "F\t2\t第二句");
        assert_eq!(queue.pop_front().unwrap(), "T\t2\t第二句预览");
        assert!(queue.pop_front().is_none());
    }

    #[test]
    fn progress_and_previews_never_evict_critical_backlog() {
        let mut queue = EventQueue::new(EVENT_CAPACITY);
        for seq in 1..=4 {
            queue.emit("F", &format!("{seq}\t原文{seq}"));
            queue.emit("R", &format!("{seq}\t精修{seq}"));
            queue.emit("D", &format!("{seq}\tcloud\t译文{seq}"));
            queue.emit("C", &format!("{seq}\t1\t原文{seq}"));
        }
        queue.emit("P", "临时结果");
        queue.emit("T", "10\t预览");
        queue.emit("S", "10\ttranslating");
        for _ in 0..20 {
            queue.emit("P", "新临时");
            queue.emit("T", "10\t新预览");
            queue.emit("S", "10\ttranslating");
        }
        let mut lines = Vec::new();
        while let Some(line) = queue.pop_front() {
            lines.push(line);
        }
        assert_eq!(lines.len(), 16);
        assert_eq!(
            lines.iter().filter(|line| line.starts_with("F\t")).count(),
            4
        );
        assert_eq!(
            lines.iter().filter(|line| line.starts_with("R\t")).count(),
            4
        );
        assert_eq!(
            lines.iter().filter(|line| line.starts_with("D\t")).count(),
            4
        );
        assert!(!lines.iter().any(|line| line.starts_with("O\t")));
    }

    #[test]
    fn critical_overflow_reports_count_and_sequence_gap() {
        let mut queue = EventQueue::new(4);
        for seq in 1..=6 {
            queue.emit("D", &format!("{seq}\tcloud\t译文{seq}"));
        }
        let lines: Vec<String> = std::iter::from_fn(|| queue.pop_front()).collect();
        assert!(lines.iter().any(|line| line.starts_with("O\t")));
        let report = lines.iter().find(|line| line.starts_with("O\t")).unwrap();
        let parts: Vec<&str> = report.split('\t').collect();
        assert!(parts[1].parse::<u64>().unwrap() >= 2);
        assert!(parts[2].parse::<u64>().is_ok());
        assert!(parts[3].parse::<u64>().is_ok());
        assert!(lines.iter().any(|line| line.starts_with("D\t6\t")));
        assert!(lines.len() <= 4, "queue must remain bounded");
    }

    #[test]
    fn failed_terminal_and_controls_are_protected() {
        let mut queue = EventQueue::new(4);
        queue.emit("F", "1\t原句");
        queue.emit("S", "1\tmissing");
        queue.emit("C", "2\t1\t文字");
        queue.emit("E", "overloaded");
        for _ in 0..10 {
            queue.emit("P", "临时");
            queue.emit("T", "2\t预览");
            queue.emit("S", "2\tloading");
        }
        let lines: Vec<String> = std::iter::from_fn(|| queue.pop_front()).collect();
        assert!(lines.iter().any(|line| line == "F\t1\t原句"));
        assert!(lines.iter().any(|line| line == "S\t1\tmissing"));
        assert!(lines.iter().any(|line| line == "E\toverloaded"));
        assert!(!lines.iter().any(|line| line.starts_with("O\t")));
    }

    #[test]
    fn fallback_clears_cloud_preview_and_respects_utf8_boundary() {
        let mut queue = EventQueue::new(16);
        queue.emit("T", "7\t云端残片");
        queue.emit("S", "7\ttranslating");
        assert_eq!(queue.pop_front().unwrap(), "S\t7\ttranslating");
        assert!(
            queue.pop_front().is_none(),
            "progress must remove queued cloud fragment"
        );
        let long = "汉".repeat(4000);
        queue.emit("D", &format!("7\tfallback\t{long}"));
        let wire = queue.pop_front().unwrap();
        assert!(wire.len() <= MAX_EVENT_BYTES);
        assert!(std::str::from_utf8(wire.as_bytes()).is_ok());
        assert!(wire.starts_with("D\t7\tfallback\t汉"));
    }

    #[test]
    fn final_result_is_not_marked_complete_by_source_status() {
        let mut queue = EventQueue::new(16);
        queue.emit("S", "1\toffline");
        assert_eq!(queue.pop_front().unwrap(), "S\t1\toffline");
        let mut queue = EventQueue::new(16);
        queue.emit("D", "1\toffline\t完成译文");
        assert_eq!(queue.pop_front().unwrap(), "D\t1\toffline\t完成译文");
    }
}
