#![allow(dead_code)]
//! 正式终译的纯预算与分块策略。模型/线程只提供 token 计数与逐 token 生成，本模块不读时钟或全局状态。

/// PLaMo 桥接的模板化输入 token 上限（`plamo_begin` 的固定数组长度，包含指令模板）。
pub const INPUT_TOKEN_BUDGET: usize = 256;
/// 单次生成的步数上限；耗尽时是失败终态，不能把残文当作完整译文。
pub const MAX_OUTPUT_STEPS: usize = 160;
/// 单个块的生成时间上限。
pub const BLOCK_TIMEOUT_MS: u64 = 18_000;
/// 一个完整父段（含输入超限分块与细化重试）的总时间预算。
pub const SEGMENT_BUDGET_MS: u64 = 45_000;
/// 步数耗尽/输入超限后从原文更细分重译的最大重试深度。
pub const MAX_RETRY_DEPTH: usize = 1;
/// 正式待译 FIFO 的初始容量（等待执行者取走的段数，不含正在执行的一段）。
pub const FINAL_QUEUE_CAPACITY: usize = 8;
/// 等待精修的 PCM 总字节预算；超预算的段降级为流式原文终译，不截断其 PCM。
pub const PCM_QUEUE_BUDGET_BYTES: usize = 4 * 1024 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SplitError {
    TokenBudget,
    Measure,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FinishReason {
    Eog,
    Protocol,
    StepsExhausted,
    Timeout,
    InputTooLong,
    DecodeFailed,
    Cancelled,
}

impl FinishReason {
    pub fn is_complete(self) -> bool {
        matches!(self, Self::Eog | Self::Protocol)
    }

    pub fn is_retryable_finer(self) -> bool {
        matches!(self, Self::StepsExhausted | Self::InputTooLong)
    }

    /// 对 Kotlin 的显式失败码；不携带任何字幕正文或模型输出。
    pub fn failure_code(self) -> &'static str {
        match self {
            Self::StepsExhausted => "incomplete_steps",
            Self::Timeout => "incomplete_timeout",
            Self::InputTooLong => "incomplete_input",
            Self::DecodeFailed => "incomplete_decode",
            Self::Cancelled => "unavailable",
            Self::Eog | Self::Protocol => "unavailable",
        }
    }
}

fn is_cjk(c: char) -> bool {
    matches!(c as u32, 0x3400..=0x9FFF | 0xF900..=0xFAFF | 0x20000..=0x2FA1F)
}

fn is_punctuation(c: char) -> bool {
    c.is_ascii_punctuation()
        || matches!(c, '，' | '。' | '！' | '？' | '；' | '：' | '、' | '“' | '”' | '（' | '）')
}

fn safe_boundary(text: &str, end: usize) -> bool {
    if end == 0 || end >= text.len() || !text.is_char_boundary(end) {
        return false;
    }
    let prev = text[..end].chars().next_back().unwrap_or_default();
    let next = text[end..].chars().next().unwrap_or_default();
    prev.is_whitespace()
        || next.is_whitespace()
        || is_punctuation(prev)
        || is_punctuation(next)
        || is_cjk(prev)
        || is_cjk(next)
}

/// 贪心按真实模板 token 预算切块：短段保持单块；超限块优先在标点、词界或汉字字符边界切。
///
/// `tokens` 必须返回含完整指令模板的 token 数；返回 `None` 表示计数失败，不猜测长度。
pub fn greedy_blocks<'a>(
    text: &'a str,
    budget: usize,
    mut tokens: impl FnMut(&str) -> Option<usize>,
) -> Result<Vec<&'a str>, SplitError> {
    if text.trim().is_empty() {
        return Ok(Vec::new());
    }
    match tokens(text) {
        Some(count) if count > 0 && count <= budget => return Ok(vec![text]),
        Some(_) => {}
        None => return Err(SplitError::Measure),
    }
    let mut blocks = Vec::new();
    let mut start = 0usize;
    while start < text.len() {
        // 跳过已经落在块外的纯空白，下一块从可译内容开始。
        while start < text.len() {
            let c = text[start..].chars().next().unwrap_or_default();
            if c.is_whitespace() {
                start += c.len_utf8();
            } else {
                break;
            }
        }
        if start >= text.len() {
            break;
        }
        let tail = &text[start..];
        match tokens(tail) {
            Some(count) if count > 0 && count <= budget => {
                blocks.push(tail);
                break;
            }
            Some(_) => {}
            None => return Err(SplitError::Measure),
        }
        let mut safe_fit: Option<usize> = None;
        let mut any_fit: Option<usize> = None;
        let ends: Vec<usize> = tail
            .char_indices()
            .skip(1)
            .map(|(at, _)| at)
            .filter(|end| *end < tail.len())
            .collect();
        for end in ends.into_iter().rev() {
            let candidate = tail[..end].trim_end();
            if candidate.is_empty() {
                continue;
            }
            let Some(count) = tokens(candidate) else {
                return Err(SplitError::Measure);
            };
            if count == 0 || count > budget {
                continue;
            }
            if any_fit.is_none() {
                any_fit = Some(end);
            }
            if safe_boundary(tail, end) {
                safe_fit = Some(end);
                break;
            }
        }
        let Some(end) = safe_fit.or(any_fit) else {
            return Err(SplitError::TokenBudget);
        };
        let piece = tail[..end].trim_end();
        if piece.is_empty() {
            return Err(SplitError::TokenBudget);
        }
        blocks.push(piece);
        start += end;
    }
    Ok(blocks)
}

/// 一次更细的原文二分：优先标点/空白/汉字边界，英语长单词只能退回字符边界。
pub fn finer_parts<'a>(text: &'a str) -> Option<Vec<&'a str>> {
    if text.trim().is_empty() {
        return None;
    }
    let mid = text.len() / 2;
    let mut best_safe: Option<usize> = None;
    let mut best_any: Option<usize> = None;
    for (at, _) in text.char_indices().skip(1) {
        if at >= text.len() {
            break;
        }
        let distance = at.abs_diff(mid);
        if safe_boundary(text, at)
            && best_safe.is_none_or(|old| distance < old.abs_diff(mid))
        {
            best_safe = Some(at);
        }
        if best_any.is_none_or(|old| distance < old.abs_diff(mid)) {
            best_any = Some(at);
        }
    }
    let at = best_safe.or(best_any)?;
    let (left, right) = text.split_at(at);
    if left.trim().is_empty() || right.trim().is_empty() {
        return None;
    }
    Some(vec![left, right])
}

/// 拼接已完成块或流式预览时，避免英文/数字在缺少空白时粘连；中文与标点直接拼接。
pub fn append_translation(prefix: &str, next: &str) -> String {
    let next = next.trim();
    let mut output = prefix.trim_end().to_owned();
    if next.is_empty() {
        return output;
    }
    if let (Some(left), Some(right)) = (output.chars().last(), next.chars().next())
        && left.is_ascii_alphanumeric()
        && right.is_ascii_alphanumeric()
    {
        output.push(' ');
    }
    output.push_str(next);
    output
}

#[cfg(test)]
mod tests {
    use super::*;

    fn char_tokens() -> impl FnMut(&str) -> Option<usize> {
        |text: &str| {
            let count = text.chars().count();
            (count > 0).then_some(count)
        }
    }

    #[test]
    fn short_text_stays_single_block_and_budget_boundary_is_exact() {
        let ok = greedy_blocks("abcdefghij", 10, char_tokens()).unwrap();
        assert_eq!(ok, vec!["abcdefghij"]);
        let over = greedy_blocks("abcdefghijk", 10, char_tokens()).unwrap();
        assert!(over.iter().all(|part| part.chars().count() <= 10));
        assert_eq!(over.concat(), "abcdefghijk");
    }

    #[test]
    fn english_words_are_never_split_by_greedy_blocks() {
        let text = "alpha beta gamma delta epsilon zeta eta theta iota kappa";
        let tokens = |part: &str| Some(part.chars().count());
        let blocks = greedy_blocks(text, 16, tokens).unwrap();
        assert!(blocks.len() > 1);
        for block in &blocks {
            assert!(block.chars().count() <= 16);
        }
        let normalized = blocks.join(" ");
        assert_eq!(normalized.split_whitespace().collect::<Vec<_>>(), text.split_whitespace().collect::<Vec<_>>());
        assert!(blocks.iter().all(|block| block.split_whitespace().all(|w| text.split_whitespace().any(|o| o == w))));
    }

    #[test]
    fn chinese_and_mixed_text_keep_every_character_in_order() {
        let text = "今天天气很好，我们继续观察 inflation 的变化，并记录后续政策走向。";
        let blocks = greedy_blocks(text, 12, char_tokens()).unwrap();
        assert!(blocks.len() > 1);
        assert_eq!(blocks.concat().replace(char::is_whitespace, ""), text.replace(char::is_whitespace, ""));
        for block in &blocks {
            assert!(block.chars().count() <= 12);
        }
        let uk = greedy_blocks("international markets", 16, char_tokens()).unwrap();
        assert_eq!(uk, vec!["international", "markets"]);
    }

    #[test]
    fn measure_failure_is_explicit_not_guessed() {
        assert_eq!(greedy_blocks("hello", 10, |_| None), Err(SplitError::Measure));
        assert_eq!(finer_parts("a").is_none(), true);
        let parts = finer_parts("alpha, beta, gamma").unwrap();
        assert_eq!(parts.concat(), "alpha, beta, gamma");
        assert!(parts.iter().all(|part| !part.trim().is_empty()));
    }

    #[test]
    fn reason_classification_and_joining() {
        assert!(FinishReason::Eog.is_complete());
        assert!(FinishReason::Protocol.is_complete());
        assert!(!FinishReason::StepsExhausted.is_complete());
        assert!(FinishReason::StepsExhausted.is_retryable_finer());
        assert!(!FinishReason::Timeout.is_retryable_finer());
        assert_eq!(FinishReason::StepsExhausted.failure_code(), "incomplete_steps");
        assert_eq!(append_translation("The central", "bank"), "The central bank");
        assert_eq!(append_translation("央行", "降息"), "央行降息");
        assert_eq!(append_translation("hello", ", world"), "hello, world");
        assert_eq!(append_translation("hello", "."), "hello.");
    }
}
