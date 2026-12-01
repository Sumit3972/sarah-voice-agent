#!/usr/bin/env python3
"""
Live laptop microphone & WAV tester for Sara's offline sherpa-onnx KWS wake-word engine
(`sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20`, FP32 chunk-16-left-64).

Matches `LocalWakeWordEngine.kt`:
  - Stage 1: 400 ms pre-speech ring while IDLE (0% KWS CPU while silent)
  - Stage 2: Streaming KeywordSpotter with gentle EMA-smoothed gain (<= 3.0x)
    and 650 ms trailing silence hangover
  - Sensitivities: STRICT (1.6 / 0.28), BALANCED (2.6 / 0.15), HIGH_PICKUP (3.2 / 0.10)

Usage:
  python scripts/test_wakeword_live.py
  python scripts/test_wakeword_live.py --list-devices
  python scripts/test_wakeword_live.py --wav path/to/sample.wav
  python scripts/test_wakeword_live.py --check
"""

from __future__ import annotations

import argparse
import queue
import sys
import time
import wave
from pathlib import Path

import numpy as np
import sherpa_onnx

SAMPLE_RATE = 16_000
FRAME_SAMPLES = 512  # 32 ms
FRAME_MS = 32.0
PRE_SPEECH_SAMPLES = 6_400  # 400 ms
HANGOVER_SILENCE_MS = 650.0
MAX_FEED_RESET_MS = 12_000.0
COOLDOWN_SEC = 1.4

RMS_ACTIVE_FLOOR = 0.0020
TARGET_QUIET_WAKE_RMS = 0.045
MAX_STREAM_GAIN = 3.0
MIN_GAIN_RMS_FLOOR = 0.0010
QUIET_RMS_CEILING = 0.035

SENSITIVITIES = {
    "strict": (1.6, 0.28),
    "balanced": (2.6, 0.15),
    "high_pickup": (3.2, 0.10),
}


def default_model_dir() -> Path:
    repo_root = Path(__file__).resolve().parent.parent
    return repo_root / "app" / "src" / "main" / "assets" / "wakeword" / "sherpa-kws"


def compute_adaptive_gain(rms: float) -> float:
    if rms < MIN_GAIN_RMS_FLOOR or rms >= QUIET_RMS_CEILING:
        return 1.0
    return float(np.clip(TARGET_QUIET_WAKE_RMS / rms, 1.0, MAX_STREAM_GAIN))


def apply_gain_clamped(samples: np.ndarray, gain: float) -> np.ndarray:
    if gain <= 1.02:
        return samples
    return np.clip(samples * gain, -0.95, 0.95).astype(np.float32)


def normalize_detected_keyword(raw: str) -> str:
    cleaned = raw.strip().lstrip("@").replace("_", " ").strip().lower()
    return cleaned if cleaned else "sarah"


def create_spotter(
    model_dir: Path,
    keywords_score: float = 2.6,
    keywords_threshold: float = 0.15,
) -> sherpa_onnx.KeywordSpotter:
    encoder = model_dir / "encoder-epoch-13-avg-2-chunk-16-left-64.onnx"
    decoder = model_dir / "decoder-epoch-13-avg-2-chunk-16-left-64.onnx"
    joiner = model_dir / "joiner-epoch-13-avg-2-chunk-16-left-64.onnx"
    tokens = model_dir / "tokens.txt"
    keywords = model_dir / "keywords.txt"

    for p in (encoder, decoder, joiner, tokens, keywords):
        if not p.is_file():
            raise FileNotFoundError(f"Missing sherpa-kws asset: {p}")

    return sherpa_onnx.KeywordSpotter(
        tokens=str(tokens),
        encoder=str(encoder),
        decoder=str(decoder),
        joiner=str(joiner),
        keywords_file=str(keywords),
        keywords_score=keywords_score,
        keywords_threshold=keywords_threshold,
        num_trailing_blanks=1,
        max_active_paths=4,
        num_threads=2,
        provider="cpu",
    )


def run_check(model_dir: Path) -> int:
    try:
        kws = create_spotter(model_dir)
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    t0 = time.perf_counter()
    s = kws.create_stream()
    s.accept_waveform(SAMPLE_RATE, np.zeros(SAMPLE_RATE, dtype=np.float32))
    while kws.is_ready(s):
        kws.decode_stream(s)
    res = kws.get_result(s)
    dt_ms = (time.perf_counter() - t0) * 1000.0
    print(f"CHECK OK: model=sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20 silence_kw={res!r} infer_1s_ms={dt_ms:.2f}")
    return 0


def run_pcm_stream(kws: sherpa_onnx.KeywordSpotter, pcm: np.ndarray, verbose: bool = True) -> list[tuple[float, str, float]]:
    stream = kws.create_stream()
    pre_buf: list[np.ndarray] = []
    pre_samples = 0
    in_speech = False
    silence_ms = 0.0
    feed_ms = 0.0
    smoothed_gain = 1.0
    hits: list[tuple[float, str, float]] = []

    for idx in range(0, len(pcm), FRAME_SAMPLES):
        chunk = pcm[idx : idx + FRAME_SAMPLES]
        if len(chunk) < FRAME_SAMPLES:
            pad = np.zeros(FRAME_SAMPLES, dtype=np.float32)
            pad[: len(chunk)] = chunk
            chunk = pad

        t_sec = idx / SAMPLE_RATE
        rms = float(np.sqrt(np.mean(chunk * chunk)))
        vad = rms >= RMS_ACTIVE_FLOOR

        if not in_speech:
            smoothed_gain = smoothed_gain * 0.85 + 1.0 * 0.15
            if not vad:
                pre_buf.append(chunk)
                pre_samples += len(chunk)
                while pre_samples > PRE_SPEECH_SAMPLES and pre_buf:
                    pre_samples -= len(pre_buf.pop(0))
                continue

            in_speech = True
            silence_ms = 0.0
            feed_ms = 0.0
            if pre_buf:
                pre_arr = np.concatenate(pre_buf)
                stream.accept_waveform(SAMPLE_RATE, pre_arr)
                pre_buf.clear()
                pre_samples = 0

        feed_ms += FRAME_MS
        silence_ms = 0.0 if vad else silence_ms + FRAME_MS

        target_gain = compute_adaptive_gain(rms)
        smoothed_gain = smoothed_gain * 0.85 + target_gain * 0.15
        fed = apply_gain_clamped(chunk, smoothed_gain)

        t0 = time.perf_counter()
        stream.accept_waveform(SAMPLE_RATE, fed)
        while kws.is_ready(stream):
            kws.decode_stream(stream)
        raw_kw = kws.get_result(stream).strip()
        dt_ms = (time.perf_counter() - t0) * 1000.0

        if raw_kw:
            norm_kw = normalize_detected_keyword(raw_kw)
            kws.reset_stream(stream)
            in_speech = False
            silence_ms = 0.0
            feed_ms = 0.0
            pre_buf.clear()
            pre_samples = 0
            hits.append((t_sec, norm_kw, smoothed_gain))
            if verbose:
                print(f"[{t_sec:5.2f}s] >>> WAKE DETECTED ({norm_kw!r}, raw={raw_kw!r}, gain={smoothed_gain:.2f}x, {dt_ms:.1f}ms)")
            continue

        if silence_ms >= HANGOVER_SILENCE_MS:
            kws.reset_stream(stream)
            in_speech = False
            silence_ms = 0.0
            feed_ms = 0.0
            pre_buf.clear()
            pre_samples = 0
        elif feed_ms >= MAX_FEED_RESET_MS:
            kws.reset_stream(stream)
            feed_ms = 0.0

    # Flush trailing tail padding so final utterances near EOF can emit
    if in_speech:
        tail = np.zeros(FRAME_SAMPLES * 10, dtype=np.float32)
        stream.accept_waveform(SAMPLE_RATE, tail)
        stream.input_finished()
        while kws.is_ready(stream):
            kws.decode_stream(stream)
        raw_kw = kws.get_result(stream).strip()
        if raw_kw:
            norm_kw = normalize_detected_keyword(raw_kw)
            hits.append((len(pcm) / SAMPLE_RATE, norm_kw, smoothed_gain))
            if verbose:
                print(f"[{len(pcm)/SAMPLE_RATE:5.2f}s] >>> WAKE DETECTED EOF ({norm_kw!r}, raw={raw_kw!r})")

    return hits


def run_wav(kws: sherpa_onnx.KeywordSpotter, wav_path: Path) -> int:
    with wave.open(str(wav_path), "rb") as wf:
        if wf.getnchannels() != 1 or wf.getsampwidth() != 2 or wf.getframerate() != SAMPLE_RATE:
            print(
                f"ERROR: Expected 16kHz mono 16-bit WAV, got {wf.getnchannels()}ch {wf.getframerate()}Hz {wf.getsampwidth()*8}bit",
                file=sys.stderr,
            )
            return 1
        pcm = np.frombuffer(wf.readframes(wf.getnframes()), dtype=np.int16).astype(np.float32) / 32768.0

    hits = run_pcm_stream(kws, pcm, verbose=True)
    print(f"WAV summary: total_hits={len(hits)}")
    return 0


def run_live(kws: sherpa_onnx.KeywordSpotter, device: int | None) -> int:
    try:
        import sounddevice as sd
    except ImportError as exc:
        print(f"ERROR: sounddevice not installed ({exc}). Run: pip install sounddevice", file=sys.stderr)
        return 1

    audio_q: queue.Queue[np.ndarray] = queue.Queue()

    def callback(indata, frames, time_info, status):
        audio_q.put(indata[:, 0].copy())

    stream = kws.create_stream()
    pre_buf: list[np.ndarray] = []
    pre_samples = 0
    in_speech = False
    silence_ms = 0.0
    feed_ms = 0.0
    smoothed_gain = 1.0
    cooldown_until = 0.0

    print("Loaded model: sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20")
    print("Say 'Hey Sarah' or 'Sarah' once (soft or loud). Press Ctrl+C to stop.\n")

    with sd.InputStream(
        samplerate=SAMPLE_RATE,
        channels=1,
        dtype="float32",
        blocksize=FRAME_SAMPLES,
        device=device,
        callback=callback,
    ):
        try:
            while True:
                chunk = audio_q.get()
                if len(chunk) != FRAME_SAMPLES:
                    continue

                now = time.time()
                if now < cooldown_until:
                    continue

                rms = float(np.sqrt(np.mean(chunk * chunk)))
                vad = rms >= RMS_ACTIVE_FLOOR

                if not in_speech:
                    smoothed_gain = smoothed_gain * 0.85 + 1.0 * 0.15
                    if not vad:
                        pre_buf.append(chunk)
                        pre_samples += len(chunk)
                        while pre_samples > PRE_SPEECH_SAMPLES and pre_buf:
                            pre_samples -= len(pre_buf.pop(0))
                        continue

                    in_speech = True
                    silence_ms = 0.0
                    feed_ms = 0.0
                    if pre_buf:
                        stream.accept_waveform(SAMPLE_RATE, np.concatenate(pre_buf))
                        pre_buf.clear()
                        pre_samples = 0

                feed_ms += FRAME_MS
                silence_ms = 0.0 if vad else silence_ms + FRAME_MS

                target_gain = compute_adaptive_gain(rms)
                smoothed_gain = smoothed_gain * 0.85 + target_gain * 0.15
                fed = apply_gain_clamped(chunk, smoothed_gain)

                t0 = time.perf_counter()
                stream.accept_waveform(SAMPLE_RATE, fed)
                while kws.is_ready(stream):
                    kws.decode_stream(stream)
                raw_kw = kws.get_result(stream).strip()
                dt_ms = (time.perf_counter() - t0) * 1000.0

                ts = time.strftime("%H:%M:%S")
                if raw_kw:
                    norm_kw = normalize_detected_keyword(raw_kw)
                    print(f"[{ts}] >>> WAKE DETECTED ({norm_kw!r}, raw={raw_kw!r}, gain={smoothed_gain:.2f}x, {dt_ms:.1f}ms)")
                    kws.reset_stream(stream)
                    in_speech = False
                    silence_ms = 0.0
                    feed_ms = 0.0
                    pre_buf.clear()
                    pre_samples = 0
                    cooldown_until = now + COOLDOWN_SEC
                elif silence_ms >= HANGOVER_SILENCE_MS:
                    kws.reset_stream(stream)
                    in_speech = False
                    silence_ms = 0.0
                    feed_ms = 0.0
                    pre_buf.clear()
                    pre_samples = 0
                elif feed_ms >= MAX_FEED_RESET_MS:
                    kws.reset_stream(stream)
                    feed_ms = 0.0
        except KeyboardInterrupt:
            print("\nStopped.")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Live tester for Sara's sherpa-onnx KWS engine")
    parser.add_argument("--model-dir", type=Path, default=default_model_dir(), help="Path to sherpa-kws asset dir")
    parser.add_argument("--sensitivity", choices=list(SENSITIVITIES.keys()), default="balanced", help="Sensitivity preset")
    parser.add_argument("--device", type=int, default=None, help="Sounddevice input index")
    parser.add_argument("--list-devices", action="store_true", help="List audio input devices and exit")
    parser.add_argument("--wav", type=Path, default=None, help="Run against a 16kHz mono WAV file instead of live mic")
    parser.add_argument("--check", action="store_true", help="Verify sherpa-onnx KWS loads & runs dummy inference, then exit")
    args = parser.parse_args()

    if args.list_devices:
        import sounddevice as sd
        print(sd.query_devices())
        return 0

    if args.check:
        return run_check(args.model_dir)

    score, threshold = SENSITIVITIES[args.sensitivity]
    try:
        kws = create_spotter(args.model_dir, keywords_score=score, keywords_threshold=threshold)
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    if args.wav is not None:
        return run_wav(kws, args.wav)

    return run_live(kws, args.device)


if __name__ == "__main__":
    raise SystemExit(main())
