//! 句界调参的纯逻辑部分。真实句界由 Silero VAD 的 `segment_ended` 与
//! Sherpa 在线识别器的 endpoint 决定；这里只负责把同一套“VAD 尾窗倒计时”状态做成可重放、
//! 可表驱动测试的策略，并给出各档位交给原生层的参数。绝不按字符数或译文拆句。

pub const PROFILE_CONSERVATIVE: u8 = 0;
pub const PROFILE_BALANCED: u8 = 1;
pub const PROFILE_RESPONSIVE: u8 = 2;

/// 单个档位交给原生 Silero VAD 与 ASR 尾窗的参数。`vad_min_silence_ms` 是 VAD 判定
/// 一段语音结束所需的尾部静音；`tail_samples` 是 VAD 报告结束后继续等待的音频样本数
/// （16 kHz、单声道，30 ms 一块 = 480 样本）。两者相加是 VAD 路径上最晚的句界延迟估计；
/// 识别器自身 endpoint 仍可在更长的静音后提前结束，本策略不改它。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct BoundaryTuning {
    pub vad_min_silence_ms: u32,
    pub tail_samples: usize,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct BoundaryPolicy {
    pub profile: u8,
    pub tuning: BoundaryTuning,
}

impl BoundaryPolicy {
    pub fn for_profile(profile: u8) -> Option<Self> {
        let (vad_min_silence_ms, tail_samples) = match profile {
            // Alpha1 行为，默认保守：0.50 s 静音 + 0.48 s 尾窗。
            PROFILE_CONSERVATIVE => (500, 7_680),
            // 仅在 Silero 明确报告一个语音段结束后才进入尾窗；0.34 s + 0.30 s。
            PROFILE_BALANCED => (340, 4_800),
            // 更灵敏：0.26 s + 0.24 s；可能在句内自然停顿处多切。
            PROFILE_RESPONSIVE => (260, 3_840),
            _ => return None,
        };
        Some(Self {
            profile,
            tuning: BoundaryTuning {
                vad_min_silence_ms,
                tail_samples,
            },
        })
    }

    /// 便于测试与文档：两段等待的理论和（毫秒，不含 30 ms 分块与 Silero 窗口误差）。
    #[cfg_attr(not(test), allow(dead_code))]
    pub fn nominal_deferral_ms(&self) -> u32 {
        self.tuning.vad_min_silence_ms + (self.tuning.tail_samples as u64 * 1_000 / 16_000) as u32
    }

    #[cfg_attr(not(target_os = "android"), allow(dead_code))]
    pub fn min_silence_seconds(&self) -> f32 {
        self.tuning.vad_min_silence_ms as f32 / 1_000.0
    }
}

/// 与 `StreamingAsr::step` 原 Tail 逻辑等价的显式状态机：只有 VAD 报告段结束后才启动
/// 尾窗；尾窗期间若检测到新语音则取消（保留同一临时段，避免抢在下一句开头前误切）；
/// 每个 30 ms 音频块递减剩余样本，恰好在降到 0 时给出一次句界信号。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct BoundaryGate {
    tail: Option<usize>,
    tail_samples: usize,
}

impl BoundaryGate {
    pub fn new(tail_samples: usize) -> Self {
        Self {
            tail: None,
            tail_samples: tail_samples.max(1),
        }
    }

    #[cfg_attr(not(test), allow(dead_code))]
    pub fn pending(&self) -> bool {
        self.tail.is_some()
    }

    #[cfg_attr(not(test), allow(dead_code))]
    pub fn remaining(&self) -> Option<usize> {
        self.tail
    }

    /// 返回 true 表示本块结束时应当产生 F 并重置在线识别流。
    pub fn observe(&mut self, segment_ended: bool, speech_detected: bool, samples: usize) -> bool {
        if segment_ended {
            self.tail = Some(self.tail_samples);
        } else if self.tail.is_some() && speech_detected {
            self.tail = None;
        } else if let Some(left) = self.tail.as_mut() {
            *left = left.saturating_sub(samples);
        }
        self.tail == Some(0)
    }

    /// 句界真正产生后（无论来自 VAD 尾窗还是识别器 endpoint）清空尾窗。
    pub fn clear(&mut self) {
        self.tail = None;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn profiles_are_validated_and_monotonic() {
        assert!(BoundaryPolicy::for_profile(3).is_none());
        assert_eq!(
            BoundaryPolicy::for_profile(0).unwrap().tuning,
            BoundaryTuning {
                vad_min_silence_ms: 500,
                tail_samples: 7_680
            }
        );
        let conservative = BoundaryPolicy::for_profile(PROFILE_CONSERVATIVE).unwrap();
        let balanced = BoundaryPolicy::for_profile(PROFILE_BALANCED).unwrap();
        let responsive = BoundaryPolicy::for_profile(PROFILE_RESPONSIVE).unwrap();
        assert!(conservative.nominal_deferral_ms() > balanced.nominal_deferral_ms());
        assert!(balanced.nominal_deferral_ms() > responsive.nominal_deferral_ms());
        assert_eq!(conservative.nominal_deferral_ms(), 980);
        assert_eq!(balanced.nominal_deferral_ms(), 640);
        assert_eq!(responsive.nominal_deferral_ms(), 500);
        // 默认档位必须与 Alpha1 完全一致，不能在无音频验证时改变线上行为。
        assert_eq!(conservative.tuning.vad_min_silence_ms, 500);
        assert_eq!(conservative.tuning.tail_samples, 7_680);
    }

    #[test]
    fn gate_matches_alpha1_tail_countdown_and_fires_once() {
        let mut gate = BoundaryGate::new(7_680);
        // 30 ms @ 16 kHz = 480 样本；Alpha1 的 7680 样本尾窗应恰好 16 块后触发一次。
        assert!(!gate.pending());
        assert!(!gate.observe(true, false, 480));
        assert!(gate.pending());
        for _ in 0..15 {
            assert!(!gate.observe(false, false, 480));
        }
        assert_eq!(gate.remaining(), Some(480));
        assert!(gate.observe(false, false, 480));
        gate.clear();
        assert!(!gate.pending());
        assert!(
            !gate.observe(false, false, 480),
            "boundary must not repeat without a new segment end"
        );
    }

    #[test]
    fn fresh_speech_cancels_the_tail_and_keeps_the_segment_alive() {
        let mut gate = BoundaryGate::new(4_800);
        assert!(!gate.observe(true, false, 480));
        assert!(!gate.observe(false, false, 480));
        assert_eq!(gate.remaining(), Some(4_320));
        // 仍有语音：不递减，取消尾窗。
        assert!(!gate.observe(false, true, 480));
        assert!(!gate.pending());
        // 之后即使出现静音块也不会凭空产生句界，必须等 VAD 再次报告 segment end。
        for _ in 0..40 {
            assert!(!gate.observe(false, false, 480));
        }
        assert!(!gate.pending());
    }

    #[test]
    fn segment_end_rearms_and_short_profiles_end_sooner() {
        for (profile, expected_chunks) in [(PROFILE_BALANCED, 10), (PROFILE_RESPONSIVE, 8)] {
            let policy = BoundaryPolicy::for_profile(profile).unwrap();
            let mut gate = BoundaryGate::new(policy.tuning.tail_samples);
            assert!(!gate.observe(true, false, 480));
            let mut fired = None;
            for chunk in 1..=32 {
                if gate.observe(false, false, 480) {
                    fired = Some(chunk);
                    break;
                }
            }
            assert_eq!(fired, Some(expected_chunks), "profile {profile}");
            gate.clear();
        }
    }

    #[test]
    fn recognizer_endpoint_can_clear_an_armed_tail_without_double_final() {
        let mut gate = BoundaryGate::new(4_800);
        assert!(!gate.observe(true, false, 480));
        // 调用方因识别器 endpoint 结束了一段，必须调用 clear（这里模拟这一步）。
        gate.clear();
        assert!(!gate.pending());
        assert!(!gate.observe(false, false, 480));
        assert!(!gate.observe(false, false, 480));
    }

    #[test]
    fn zero_or_odd_chunk_sizes_never_underflow() {
        let mut gate = BoundaryGate::new(0);
        assert!(!gate.observe(true, false, 0));
        assert_eq!(
            gate.remaining(),
            Some(1),
            "zero tail is clamped to one sample"
        );
        assert!(!gate.observe(false, false, 0));
        assert!(gate.observe(false, false, 1));
        gate.clear();

        let mut gate = BoundaryGate::new(4_800);
        assert!(!gate.observe(true, false, 10_000));
        assert_eq!(
            gate.remaining(),
            Some(4_800),
            "arming never subtracts the current chunk"
        );
        assert!(
            gate.observe(false, false, 10_000),
            "oversized chunk saturates the countdown"
        );
        gate.clear();
    }
}
