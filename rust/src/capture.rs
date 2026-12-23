const OUTPUT_HZ: u32 = 16_000;
const RING_LEN: usize = OUTPUT_HZ as usize * 10;
const WAV_HEADER: usize = 44;
pub const MAX_INPUT: usize = 4096;
pub const WAV_CAPACITY: usize = WAV_HEADER + RING_LEN * 2;

// Hamming-windowed sinc at 6.5 kHz (48 kHz input), normalized Q15.
// Keeping filter state and decimation phase across read boundaries is essential.
const FIR: [i32; 31] = [
    11, -41, -96, -103, 14, 257, 453, 321, -282, -1098, -1443, -573, 1765, 4975, 7778, 8892, 7778,
    4975, 1765, -573, -1443, -1098, -282, 321, 453, 257, 14, -103, -96, -41, 11,
];

struct Decimator {
    delay: [i16; FIR.len()],
    next: usize,
    phase: u8,
}

impl Decimator {
    fn sample(&mut self, value: i16) -> Option<i16> {
        self.delay[self.next] = value;
        self.next = (self.next + 1) % FIR.len();
        self.phase = (self.phase + 1) % 3;
        if self.phase != 0 {
            return None;
        }
        // Even if every 16-bit sample is full scale, sum(abs(FIR))*32768 fits i32.
        let sum: i32 = FIR
            .iter()
            .zip(
                self.delay[self.next..]
                    .iter()
                    .chain(&self.delay[..self.next]),
            )
            .map(|(&tap, &sample)| tap * i32::from(sample))
            .sum();
        let value = (sum + (1 << 14)) >> 15;
        Some(value.clamp(i32::from(i16::MIN), i32::from(i16::MAX)) as i16)
    }
}

/// Single capture session. Records only to memory, and only if diagnostics are enabled.
pub struct Capture {
    decimator: Option<Decimator>,
    ring: Box<[i16]>,
    next: usize,
    len: usize,
}

impl Capture {
    pub fn new(input_hz: u32, keep_diagnostics: bool) -> Option<Self> {
        let decimator = match input_hz {
            OUTPUT_HZ => None,
            48_000 => Some(Decimator {
                delay: [0; FIR.len()],
                next: 0,
                phase: 0,
            }),
            _ => return None,
        };
        Some(Self {
            decimator,
            ring: vec![0; if keep_diagnostics { RING_LEN } else { 0 }].into_boxed_slice(),
            next: 0,
            len: 0,
        })
    }

    /// PCM16 mono; the returned integer RMS is measured after conversion to 16 kHz.
    pub fn push(&mut self, samples: &[i16]) -> Option<u32> {
        self.push_with(samples, |_| {})
    }

    pub(crate) fn push_with(&mut self, samples: &[i16], mut emit: impl FnMut(i16)) -> Option<u32> {
        if samples.len() > MAX_INPUT {
            return None;
        }
        let (mut power, mut count) = (0_u64, 0_u64);
        for &sample in samples {
            let sample = match &mut self.decimator {
                Some(decimator) => match decimator.sample(sample) {
                    Some(sample) => sample,
                    None => continue,
                },
                None => sample,
            };
            let signed = i32::from(sample);
            emit(sample);
            power += (signed * signed) as u64;
            count += 1;
            if !self.ring.is_empty() {
                self.ring[self.next] = sample;
                self.next = (self.next + 1) % self.ring.len();
                self.len = (self.len + 1).min(self.ring.len());
            }
        }
        Some(if count == 0 {
            0
        } else {
            ((power as f64 / count as f64).sqrt().round()) as u32
        })
    }

    /// Generates a PCM WAV on demand; an empty session returns only the RIFF header.
    pub fn snapshot_wav(&self, out: &mut [u8]) -> Option<usize> {
        if self.ring.is_empty() {
            return None;
        }
        let payload = self.len * 2;
        let out = out.get_mut(..WAV_HEADER + payload)?;
        out[0..4].copy_from_slice(b"RIFF");
        out[4..8].copy_from_slice(&(36 + payload as u32).to_le_bytes());
        out[8..16].copy_from_slice(b"WAVEfmt ");
        out[16..20].copy_from_slice(&16_u32.to_le_bytes()); // canonical PCM format chunk size
        out[20..22].copy_from_slice(&1_u16.to_le_bytes()); // PCM
        out[22..24].copy_from_slice(&1_u16.to_le_bytes()); // mono
        out[24..28].copy_from_slice(&OUTPUT_HZ.to_le_bytes());
        out[28..32].copy_from_slice(&(OUTPUT_HZ * 2).to_le_bytes());
        out[32..34].copy_from_slice(&2_u16.to_le_bytes());
        out[34..36].copy_from_slice(&16_u16.to_le_bytes());
        out[36..40].copy_from_slice(b"data");
        out[40..44].copy_from_slice(&(payload as u32).to_le_bytes());
        let oldest = if self.len == self.ring.len() {
            self.next
        } else {
            0
        };
        let samples = self.ring[oldest..].iter().chain(&self.ring[..oldest]);
        let (pairs, _) = out[WAV_HEADER..].as_chunks_mut::<2>();
        for (pair, sample) in pairs.iter_mut().zip(samples) {
            *pair = sample.to_le_bytes();
        }
        Some(out.len())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn read_wav(capture: &Capture) -> Vec<u8> {
        let mut wav = vec![0; WAV_CAPACITY];
        let size = capture.snapshot_wav(&mut wav).unwrap();
        wav.truncate(size);
        wav
    }

    #[test]
    fn validates_rate_length_and_full_scale() {
        assert!(Capture::new(44_100, true).is_none());
        let mut capture = Capture::new(16_000, true).unwrap();
        assert_eq!(read_wav(&capture).len(), WAV_HEADER);
        assert_eq!(capture.push(&[]), Some(0));
        assert_eq!(capture.push(&[0; MAX_INPUT + 1]), None);
        assert_eq!(capture.push(&[i16::MIN; MAX_INPUT]), Some(32768));
        assert_eq!(capture.snapshot_wav(&mut [0; WAV_HEADER]), None);
    }

    #[test]
    fn keeps_latest_ten_seconds_in_order() {
        let mut capture = Capture::new(16_000, true).unwrap();
        let sequence: Vec<i16> = (0..RING_LEN + 37).map(|i| i as i16).collect();
        for chunk in sequence.chunks(317) {
            assert!(capture.push(chunk).is_some());
        }
        let wav = read_wav(&capture);
        assert_eq!(wav.len(), WAV_CAPACITY);
        assert_eq!(&wav[..4], b"RIFF");
        assert_eq!(&wav[24..28], &OUTPUT_HZ.to_le_bytes());
        assert_eq!(&wav[40..44], &(2 * RING_LEN as u32).to_le_bytes());
        let (pairs, _) = wav[WAV_HEADER..].as_chunks::<2>();
        let actual: Vec<_> = pairs.iter().copied().map(i16::from_le_bytes).collect();
        assert_eq!(actual, &sequence[37..]);
    }

    #[test]
    fn filters_above_new_nyquist() {
        fn tone_rms(hz: f64) -> u32 {
            let mut capture = Capture::new(48_000, false).unwrap();
            let input: Vec<_> = (0..1_920)
                .map(|i| {
                    ((f64::from(i) * std::f64::consts::TAU * hz / 48_000.0).sin() * 20_000.0) as i16
                })
                .collect();
            capture.push(&input).unwrap(); // warm the FIR history
            capture.push(&input).unwrap()
        }
        assert!(tone_rms(1_000.0) > 13_000);
        assert!(tone_rms(12_000.0) < 500);
    }

    #[test]
    fn conversion_is_independent_of_read_boundaries() {
        let mut a = Capture::new(48_000, true).unwrap();
        let mut b = Capture::new(48_000, true).unwrap();
        let input: Vec<_> = (0..3900_i32).map(|i| (i * 1837) as i16).collect();
        a.push(&input).unwrap();
        for chunk in input.chunks(101) {
            b.push(chunk).unwrap();
        }
        let wav = read_wav(&a);
        assert_eq!(wav.len(), WAV_HEADER + 1300 * 2);
        assert_eq!(wav, read_wav(&b));
    }

    #[test]
    fn no_wav_when_diagnostics_are_off() {
        let mut capture = Capture::new(16_000, false).unwrap();
        assert_eq!(capture.push(&[20; 10]), Some(20));
        assert!(capture.snapshot_wav(&mut [0; WAV_HEADER + 20]).is_none());
    }
}
