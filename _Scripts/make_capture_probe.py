"""Generate and verify a synthetic playback fixture without microphone or network."""

import argparse
import math
import struct
import wave
from pathlib import Path

RATE = 16_000
SEGMENTS = [(2, 0), (2, 440), (2, 0), (2, 880), (2, 0)]


def pcm(seconds: int, hz: int) -> bytes:
    length = seconds * RATE
    ramp = RATE // 50
    samples = (
        round(8192 * min(i / ramp, (length - i - 1) / ramp, 1.0)
              * math.sin(math.tau * hz * i / RATE))
        for i in range(length)
    )
    return struct.pack(f"<{length}h", *samples)


def verify(path: Path) -> None:
    with wave.open(str(path), "rb") as wav:
        if (wav.getnchannels(), wav.getsampwidth(), wav.getframerate(), wav.getnframes()) != (
            1, 2, RATE, RATE * 10,
        ):
            raise ValueError("Unexpected WAV format or length")
        for seconds, hz in SEGMENTS:
            data = wav.readframes(seconds * RATE)
            if data != pcm(seconds, hz):
                raise ValueError(f"Contents mismatch in segment {hz} Hz")
            if hz:
                samples = struct.unpack(f"<{seconds * RATE}h", data)
                measured = sum(a <= 0 < b for a, b in zip(samples, samples[1:])) / seconds
                if abs(measured - hz) > 1:
                    raise ValueError(f"Tone mismatch: expected {hz} Hz, measured {measured}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path", type=Path)
    parser.add_argument("--verify-only", action="store_true")
    args = parser.parse_args()
    if not args.verify_only:
        with args.path.open("xb") as output, wave.open(output, "wb") as wav:
            wav.setparams((1, 2, RATE, 0, "NONE", "not compressed"))
            for seconds, hz in SEGMENTS:
                wav.writeframes(pcm(seconds, hz))
    verify(args.path)
    print("Verified 10 s: silence / 440 Hz / silence / 880 Hz / silence, each 2 s.")


if __name__ == "__main__":
    main()
