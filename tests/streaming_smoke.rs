#[path = "../rust/src/streaming_asr.rs"]
mod streaming_asr;

use std::{env, fs, path::Path, thread, time::{Duration, Instant}};
use streaming_asr::Worker;

const MAX_INPUT: usize = 4096;

fn pcm(path: &Path) -> Vec<i16> {
    let wav = fs::read(path).unwrap();
    assert_eq!(&wav[..4], b"RIFF");
    assert_eq!(&wav[8..12], b"WAVE");
    let mut chunks = &wav[12..];
    let mut formatted = false;
    while chunks.len() >= 8 {
        let len = u32::from_le_bytes(chunks[4..8].try_into().unwrap()) as usize;
        let data = &chunks[8..8 + len];
        match &chunks[..4] {
            b"fmt " => {
                assert_eq!(&data[..8], &[1, 0, 1, 0, 128, 62, 0, 0]);
                assert_eq!(&data[14..16], &[16, 0]);
                formatted = true;
            }
            b"data" => {
                assert!(formatted && len.is_multiple_of(2));
                return data.as_chunks::<2>().0.iter().copied().map(i16::from_le_bytes).collect();
            }
            _ => {}
        }
        chunks = &chunks[8 + len + len % 2..];
    }
    panic!("expected PCM data");
}

fn main() {
    let args: Vec<_> = env::args_os().collect();
    assert_eq!(args.len(), 3, "usage: streaming_smoke <model_dir> <wav>");
    let samples = pcm(Path::new(&args[2]));
    let mut worker = Worker::start(Path::new(&args[1])).expect("models initialize");
    let mut partial = 0;
    let mut final_count = 0;
    let mut early = false;
    let start = Instant::now();
    let tail = [0_i16; 48_000];
    for (i, block) in samples.chunks(480).chain(tail.chunks(480)).enumerate() {
        worker.submit(block);
        let deadline = start + Duration::from_millis((i as u64 + 1) * 30);
        thread::sleep(deadline.saturating_duration_since(Instant::now()));
        while let Some(event) = worker.poll() {
            if event.starts_with("P\t") {
                partial += 1;
                early |= (i + 1) * 480 < samples.len();
            } else if event.starts_with("F\t") {
                final_count += 1;
            } else {
                panic!("unexpected ASR event");
            }
        }
    }
    assert!(early && partial >= 2 && final_count >= 1);
    println!("Streaming Rust integration: partials={partial}, finals={final_count}, partial before EOF={early}");
}
