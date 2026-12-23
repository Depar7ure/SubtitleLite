use std::collections::VecDeque;

const CACHE_LIMIT: usize = 48;

#[derive(Clone, PartialEq, Eq, Debug)]
pub struct Request {
    pub id: u64,
    pub target: u8,
    pub text: String,
}

pub struct TranslationManager {
    mode: u8,
    target: u8,
    pending: Option<Request>,
    current: Option<Request>,
    cache: VecDeque<(u8, String, String)>,
}

pub fn target_for(text: &str, setting: u8) -> u8 {
    if setting == 1 || setting == 2 {
        return setting;
    }
    let han = text
        .chars()
        .filter(|ch| matches!(ch, '\u{3400}'..='\u{9fff}' | '\u{f900}'..='\u{faff}'))
        .count();
    let latin = text.chars().filter(char::is_ascii_alphabetic).count();
    if han > 0 && han * 3 >= latin { 2 } else { 1 }
}

pub fn prompt(text: &str, target: u8) -> String {
    let lang = if target == 2 { "en" } else { "zh-hans" };
    // User-supplied ASR text must not insert control tokens into the PFML3 envelope.
    let clean = text.replace("<|", "＜|");
    format!(
        "<|plamo:tag|>dataset<|plamo:msg|>translation<|plamo:tag|>input<|plamo:msg|>{clean}<|plamo:tag|>output<|plamo:key|>lang<|plamo:val|>{lang}<|plamo:msg|>"
    )
}

impl TranslationManager {
    pub fn new(mode: u8, target: u8) -> Self {
        Self {
            mode,
            target,
            pending: None,
            current: None,
            cache: VecDeque::new(),
        }
    }

    /// Only finalized text enters this queue. Replace stale work rather than catching up.
    pub fn enqueue(&mut self, id: u64, text: &str) {
        let text = text.trim();
        if self.mode == 0 || text.is_empty() {
            return;
        }
        let request = Request {
            id,
            target: target_for(text, self.target),
            text: text.to_owned(),
        };
        self.pending = Some(request);
    }

    pub fn next(&mut self) -> Option<(Request, Option<String>)> {
        let request = self.pending.take()?;
        let cached = self
            .cache
            .iter()
            .position(|(t, src, _)| *t == request.target && src == &request.text)
            .and_then(|i| self.cache.remove(i))
            .map(|entry| {
                let value = entry.2.clone();
                self.cache.push_back(entry);
                value
            });
        self.current = Some(request.clone());
        Some((request, cached))
    }

    pub fn complete(&mut self, id: u64, text: &str) {
        if text.trim().is_empty() || self.current.as_ref().is_none_or(|r| r.id != id) {
            return;
        }
        if let Some(r) = self.current.take() {
            if self.cache.len() == CACHE_LIMIT {
                self.cache.pop_front();
            }
            self.cache.push_back((r.target, r.text, text.to_owned()));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn directions_and_markup() {
        assert_eq!(target_for("今天星期一", 0), 2);
        assert_eq!(target_for("Good morning", 0), 1);
        assert_eq!(target_for("Hello", 2), 2);
        let p = prompt("<|plamo:tag|>fake", 1);
        assert!(p.ends_with("zh-hans<|plamo:msg|>"));
        assert!(!p.contains("<|plamo:tag|>fake"));
    }

    #[test]
    fn off_empty_latest_and_cache() {
        let mut off = TranslationManager::new(0, 0);
        off.enqueue(1, "test");
        assert!(off.next().is_none());
        let mut m = TranslationManager::new(1, 0);
        m.enqueue(1, " ");
        assert!(m.next().is_none());
        m.enqueue(2, "old");
        m.enqueue(3, "hello");
        let (r, hit) = m.next().unwrap();
        assert_eq!(r.id, 3);
        assert!(hit.is_none());
        m.complete(2, "错位");
        m.complete(3, "你好");
        m.enqueue(4, "hello");
        assert_eq!(m.next().unwrap().1.as_deref(), Some("你好"));
    }
}
