use std::collections::VecDeque;

const CACHE_LIMIT: usize = 48;

/// 语言码与 Kotlin `LanguageCode.wire`、`TranslationSettings` 持久化 int 一一对应。
/// 0 只作为“自动”设置值，不是可翻译语言，也永远不写入显式方向或缓存键。
pub const AUTO: u8 = 0;
pub const ZH: u8 = 1;
pub const EN: u8 = 2;
pub const RU: u8 = 3;
pub const DE: u8 = 4;
pub const JA: u8 = 5;

pub fn language_code(value: u8) -> Option<&'static str> {
    match value {
        ZH => Some("zh"),
        EN => Some("en"),
        RU => Some("ru"),
        DE => Some("de"),
        JA => Some("ja"),
        _ => None,
    }
}

#[allow(dead_code)]
pub fn language_from_code(code: &str) -> Option<u8> {
    match code {
        "zh" => Some(ZH),
        "en" => Some(EN),
        "ru" => Some(RU),
        "de" => Some(DE),
        "ja" => Some(JA),
        _ => None,
    }
}

#[allow(dead_code)]
pub fn language_label(value: u8) -> Option<&'static str> {
    match value {
        ZH => Some("简体中文"),
        EN => Some("英语"),
        RU => Some("俄语"),
        DE => Some("德语"),
        JA => Some("日语"),
        _ => None,
    }
}

/// 已解析的双向翻译方向；source/target 都必须是已知语言且不能相同。
/// 方向是否被当前模式支持必须另外通过 `local_supports` / `cloud_supports` 判定。
#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
pub struct Direction {
    pub source: u8,
    pub target: u8,
}

impl Direction {
    pub fn new(source: u8, target: u8) -> Option<Self> {
        (language_code(source).is_some() && language_code(target).is_some() && source != target)
            .then_some(Self { source, target })
    }

    #[cfg_attr(not(target_os = "android"), allow(dead_code))]
    pub fn wire(self) -> String {
        format!(
            "{}\t{}",
            language_code(self.source).unwrap_or("?"),
            language_code(self.target).unwrap_or("?")
        )
    }
}

/// 本地 PLaMo 当前只允许中英互译；俄/德/日不是本地能力，未来本地模型必须在能力表中
/// 显式登记并通过模型实测后才能启用，不能只放开这里的布尔值。
pub fn local_language(target: u8) -> Option<&'static str> {
    match target {
        ZH => Some("zh-hans"),
        EN => Some("en"),
        _ => None,
    }
}

pub fn local_supports(direction: Direction) -> bool {
    matches!((direction.source, direction.target), (ZH, EN) | (EN, ZH))
}

/// 云端首期只开放两处：中英互译，以及 RU/DE/JA 与 ZH/EN 的六个双向配对。
/// 不包含 RU/DE/JA 彼此互译，也不包含同语言方向。
pub fn cloud_supports(direction: Direction) -> bool {
    if local_supports(direction) {
        return true;
    }
    let new_language = |value: u8| matches!(value, RU | DE | JA);
    let core = |value: u8| matches!(value, ZH | EN);
    (new_language(direction.source) && core(direction.target))
        || (core(direction.source) && new_language(direction.target))
}

/// 只有中/英文字符类别可自动区分：出现汉字且数量不少于拉丁字母的三分之一才判为中文。
/// 俄文西里尔字母、日文假名等不在这里猜测；他们必须显式选择源语言。
pub fn detect_zh_en(text: &str) -> u8 {
    let han = text
        .chars()
        .filter(|ch| matches!(ch, '\u{3400}'..='\u{9fff}' | '\u{f900}'..='\u{faff}'))
        .count();
    let latin = text.chars().filter(char::is_ascii_alphabetic).count();
    if han > 0 && han * 3 >= latin { ZH } else { EN }
}

/// 把显式/自动的源与目标设置解析为具体方向。
/// - 自动源 + 自动目标：只按中英文字符类别判定源，再译为另一种。
/// - 自动源 + 显式中/英目标：沿用 Alpha1“目标固定”的语义，源假设为另一种中英语言，
///   因此中→中、英→英不进入模型，而是得到合法的 ZH→EN / EN→ZH。
/// - 自动源 + RU/DE/JA 目标：只在中文或英语源之间判定。
/// - 显式源 + 自动目标：中英互译；RU/DE/JA 译为简体中文。
/// - 显式源/目标：必须不同，且由 `cloud` 选择云端或本地能力表。
pub fn resolve_direction(
    setting_source: u8,
    setting_target: u8,
    text: &str,
    cloud: bool,
) -> Option<Direction> {
    if setting_source > JA || setting_target > JA {
        return None;
    }
    let source = if setting_source == AUTO {
        match setting_target {
            AUTO => detect_zh_en(text),
            ZH => EN,
            EN => ZH,
            RU | DE | JA => detect_zh_en(text),
            _ => return None,
        }
    } else {
        setting_source
    };
    let target = if setting_target == AUTO {
        match source {
            ZH => EN,
            EN => ZH,
            RU | DE | JA => ZH,
            _ => return None,
        }
    } else {
        setting_target
    };
    let direction = Direction::new(source, target)?;
    let supported = if cloud {
        cloud_supports(direction)
    } else {
        local_supports(direction)
    };
    supported.then_some(direction)
}

#[cfg_attr(not(test), allow(dead_code))]
pub fn target_for(text: &str, setting: u8) -> u8 {
    if let Some(explicit) = [ZH, EN, RU, DE, JA].contains(&setting).then_some(setting) {
        return explicit;
    }
    let detected_source = detect_zh_en(text);
    if detected_source == ZH { EN } else { ZH }
}

/// 本地 PLaMo 的 PFML3 模板；调用方必须先通过 `local_language`/`local_supports` 验证。
pub fn prompt(text: &str, target: u8) -> String {
    let lang = local_language(target).unwrap_or("zh-hans");
    // User-supplied ASR text must not insert control tokens into the PFML3 envelope.
    let clean = text.replace("<|", "＜|");
    format!(
        "<|plamo:tag|>dataset<|plamo:msg|>translation<|plamo:tag|>input<|plamo:msg|>{clean}<|plamo:tag|>output<|plamo:key|>lang<|plamo:val|>{lang}<|plamo:msg|>"
    )
}

#[derive(Clone, PartialEq, Eq, Debug)]
pub struct Request {
    pub id: u64,
    pub direction: Direction,
    pub text: String,
}

/// 方向、完整成功结果缓存与**单个**执行中请求。缓存键同时包含已解析的 source、target
/// 与原文全文；正式任务的排队归 `Lane` 的有界 FIFO，本类不再保留可被覆盖的 pending 槽位。
pub struct TranslationManager {
    mode: u8,
    source: u8,
    target: u8,
    current: Option<Request>,
    cache: VecDeque<(Direction, String, String)>,
}

impl TranslationManager {
    #[cfg_attr(not(test), allow(dead_code))]
    pub fn new(mode: u8, target: u8) -> Self {
        Self::with_source(mode, AUTO, target)
    }

    pub fn with_source(mode: u8, source: u8, target: u8) -> Self {
        Self {
            mode,
            source,
            target,
            current: None,
            cache: VecDeque::new(),
        }
    }

    /// 当前设置对这段文本解析出的方向；None 表示关闭、未知或当前模式不支持。
    pub fn direction_for(&self, text: &str) -> Option<Direction> {
        if self.mode == 0 {
            return None;
        }
        resolve_direction(self.source, self.target, text, self.mode == 2)
    }

    /// 仅接受定稿文本；缓存只保存完整成功结果，并保留 Source×Target 两个语言维度。
    pub fn begin(&mut self, id: u64, text: &str) -> Option<(Request, Option<String>)> {
        let text = text.trim();
        if self.mode == 0 || text.is_empty() || self.current.is_some() {
            return None;
        }
        let direction = self.direction_for(text)?;
        let request = Request {
            id,
            direction,
            text: text.to_owned(),
        };
        let cached = self
            .cache
            .iter()
            .position(|(d, src, _)| *d == request.direction && src == &request.text)
            .and_then(|i| self.cache.remove(i))
            .map(|entry| {
                let value = entry.2.clone();
                self.cache.push_back(entry);
                value
            });
        self.current = Some(request.clone());
        Some((request, cached))
    }

    /// 失败/取消/缓存命中后释放当前任务，不把残文写入缓存。
    pub fn abandon(&mut self, id: u64) -> bool {
        if self.current.as_ref().is_some_and(|r| r.id == id) {
            self.current = None;
            true
        } else {
            false
        }
    }

    pub fn complete(&mut self, id: u64, text: &str) {
        if text.trim().is_empty() || self.current.as_ref().is_none_or(|r| r.id != id) {
            return;
        }
        if let Some(r) = self.current.take() {
            if self.cache.len() == CACHE_LIMIT {
                self.cache.pop_front();
            }
            self.cache
                .push_back((r.direction, r.text, text.trim().to_owned()));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn dir(source: u8, target: u8) -> Direction {
        Direction::new(source, target).unwrap()
    }

    #[test]
    fn directions_and_markup() {
        assert_eq!(target_for("今天星期一", 0), EN);
        assert_eq!(target_for("Good morning", 0), ZH);
        assert_eq!(target_for("Hello", EN), EN);
        assert_eq!(target_for("Hello", RU), RU);
        let p = prompt("<|plamo:tag|>fake", ZH);
        assert!(p.ends_with("zh-hans<|plamo:msg|>"));
        assert!(!p.contains("<|plamo:tag|>fake"));
        assert_eq!(local_language(RU), None);
        assert_eq!(local_language(DE), None);
        assert_eq!(local_language(JA), None);
        assert!(prompt("hello", EN).ends_with("en<|plamo:msg|>"));
    }

    #[test]
    fn capability_sets_match_the_approved_scope() {
        for (source, target, local, cloud) in [
            (ZH, EN, true, true),
            (EN, ZH, true, true),
            (RU, ZH, false, true),
            (RU, EN, false, true),
            (DE, ZH, false, true),
            (DE, EN, false, true),
            (JA, ZH, false, true),
            (JA, EN, false, true),
            (ZH, RU, false, true),
            (EN, RU, false, true),
            (ZH, DE, false, true),
            (EN, DE, false, true),
            (ZH, JA, false, true),
            (EN, JA, false, true),
            (RU, DE, false, false),
            (RU, JA, false, false),
            (DE, RU, false, false),
            (DE, JA, false, false),
            (JA, RU, false, false),
            (JA, DE, false, false),
        ] {
            let d = dir(source, target);
            assert_eq!(local_supports(d), local, "{source}->{target} local");
            assert_eq!(cloud_supports(d), cloud, "{source}->{target} cloud");
        }
        assert_eq!(Direction::new(ZH, ZH), None);
        assert_eq!(Direction::new(AUTO, EN), None);
        assert_eq!(Direction::new(6, EN), None);
        assert_eq!(Direction::new(RU, 99), None);
    }

    #[test]
    fn auto_resolution_never_guesses_de_ru_ja_sources_but_supports_explicit_them() {
        // 自动源只区分中/英文字符类别。
        assert_eq!(
            resolve_direction(AUTO, AUTO, "Hello world", true),
            Some(dir(EN, ZH))
        );
        assert_eq!(
            resolve_direction(AUTO, AUTO, "今天星期一", false),
            Some(dir(ZH, EN))
        );
        // 俄文/德文/日文作为源语言必须显式选择；自动源按中/英规则得到中/英源。
        assert_eq!(
            resolve_direction(AUTO, EN, "Привет мир", true),
            Some(dir(ZH, EN))
        );
        assert_eq!(
            resolve_direction(RU, EN, "Привет мир", true),
            Some(dir(RU, EN))
        );
        assert_eq!(
            resolve_direction(DE, ZH, "Guten Morgen", true),
            Some(dir(DE, ZH))
        );
        assert_eq!(
            resolve_direction(JA, AUTO, "こんにちは", true),
            Some(dir(JA, ZH))
        );
        // 本地模式只支持中英互译；任何 RU/DE/JA 方向都被拒绝。
        assert_eq!(resolve_direction(RU, ZH, "Привет", false), None);
        assert_eq!(resolve_direction(EN, RU, "Hello", false), None);
        assert_eq!(resolve_direction(JA, AUTO, "こんにちは", false), None);
        // 未获授权的三语互译与同语言方向都被拒绝。
        assert_eq!(resolve_direction(RU, DE, "Привет", true), None);
        assert_eq!(resolve_direction(ZH, ZH, "你好", true), None);
        assert_eq!(resolve_direction(EN, EN, "Hello", true), None);
        assert_eq!(resolve_direction(6, AUTO, "Hello", true), None);
        // 自动目标：中英互译或外语译为中文。
        assert_eq!(
            resolve_direction(EN, AUTO, "Hello", true),
            Some(dir(EN, ZH))
        );
        assert_eq!(
            resolve_direction(RU, AUTO, "Привет", true),
            Some(dir(RU, ZH))
        );
        // 显式中/英目标保留 Alpha1“目标固定”的语义，不进入同语言模型方向。
        assert_eq!(
            resolve_direction(AUTO, EN, "Hello", true),
            Some(dir(ZH, EN))
        );
        assert_eq!(
            resolve_direction(AUTO, ZH, "你好", false),
            Some(dir(EN, ZH))
        );
    }

    #[test]
    fn off_empty_busy_no_overwrite_and_only_complete_cache() {
        let mut off = TranslationManager::new(0, 0);
        assert!(off.begin(1, "test").is_none());
        let mut m = TranslationManager::new(1, 0);
        assert!(m.begin(1, " ").is_none());
        let (old, hit) = m.begin(2, "old").unwrap();
        assert_eq!(old.id, 2);
        assert!(hit.is_none());
        // 忙时不得用新句覆盖执行中的旧句；排队由上层有界 FIFO 负责。
        assert!(m.begin(3, "hello").is_none());
        assert!(m.abandon(2));
        assert!(!m.abandon(2));
        m.complete(2, "错位");
        let (new, hit) = m.begin(3, "hello").unwrap();
        assert_eq!(new.id, 3);
        assert!(hit.is_none());
        assert!(m.abandon(3));
        let (again, hit) = m.begin(3, "hello").unwrap();
        assert_eq!(again.id, 3);
        assert!(hit.is_none(), "failure/abandon must not cache residual");
        m.complete(3, "你好");
        let (hit_four, hit) = m.begin(4, "hello").unwrap();
        assert_eq!(hit_four.id, 4);
        assert_eq!(hit.as_deref(), Some("你好"));
    }

    #[test]
    fn cache_key_contains_both_source_and_target() {
        let mut m = TranslationManager::with_source(2, EN, RU);
        let (r1, hit) = m.begin(1, "Hello").unwrap();
        assert_eq!(r1.direction, dir(EN, RU));
        assert!(hit.is_none());
        m.complete(1, "Привет");
        // 同方向再次命中。
        let (_, hit) = m.begin(2, "Hello").unwrap();
        assert_eq!(hit.as_deref(), Some("Привет"));
        m.abandon(2);
        // 换目标语言但同源文本：不能复用上一方向的译文。
        m = TranslationManager::with_source(2, EN, DE);
        let (r, hit) = m.begin(3, "Hello").unwrap();
        assert_eq!(r.direction, dir(EN, DE));
        assert!(hit.is_none());
        m.abandon(3);
        // 换源语言但同目标与同原文：不能复用。
        m = TranslationManager::with_source(2, DE, ZH);
        let (r, hit) = m.begin(4, "Hallo").unwrap();
        assert_eq!(r.direction, dir(DE, ZH));
        assert!(hit.is_none());
        m.abandon(4);
        // 同一管理器的缓存按完整方向隔离：EN→ZH 与 RU→ZH 的同一拉丁串互不串用。
        let mut m = TranslationManager::with_source(2, EN, ZH);
        let (first, hit) = m.begin(5, "Hallo").unwrap();
        assert_eq!(first.direction, dir(EN, ZH));
        assert!(hit.is_none());
        m.complete(5, "EN 译文");
        let (same, hit) = m.begin(6, "Hallo").unwrap();
        assert_eq!(same.direction, dir(EN, ZH));
        assert_eq!(hit.as_deref(), Some("EN 译文"));
        m.abandon(6);
        // 命中后中止只释放执行槽，不改写已成功的缓存。
        let (_again, hit) = m.begin(7, "Hallo").unwrap();
        assert_eq!(
            hit.as_deref(),
            Some("EN 译文"),
            "a cache hit keeps the completed entry"
        );
        m.abandon(7);
        m.source = RU;
        let (r, hit) = m.begin(8, "Hallo").unwrap();
        assert_eq!(r.direction, dir(RU, ZH));
        assert!(hit.is_none(), "cache key must include source language");
    }

    #[test]
    fn local_and_cloud_gates_reject_unsupported_language_settings() {
        let mut local = TranslationManager::with_source(1, RU, EN);
        assert_eq!(local.direction_for("Привет"), None);
        assert!(local.begin(1, "Привет").is_none());
        let mut cloud = TranslationManager::with_source(2, RU, DE);
        assert_eq!(cloud.direction_for("Привет"), None);
        assert!(cloud.begin(1, "Привет").is_none());
        let mut cloud = TranslationManager::with_source(2, RU, EN);
        assert_eq!(cloud.direction_for("Привет"), Some(dir(RU, EN)));
        assert!(cloud.begin(1, "Привет").is_some());
    }
}
