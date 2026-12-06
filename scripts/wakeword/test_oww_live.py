#!/usr/bin/env python3
"""
Standalone laptop microphone & WAV/dataset evaluator for the trained openWakeWord
ONNX pipeline (melspectrogram.onnx -> embedding_model.onnx -> sarah.onnx).

Usage:
  python scripts/wakeword/test_oww_live.py --model path/to/sarah.onnx --models-dir path/to/oww_backbones
  python scripts/wakeword/test_oww_live.py --model path/to/sarah.onnx --wav sample.wav
  python scripts/wakeword/test_oww_live.py --model path/to/sarah.onnx --test-dir wakeword_dataset/sliced
"""

from __future__ import annotations

import argparse
import queue
import sys
import time
import wave
from pathlib import Path

import numpy as np
import onnxruntime as ort

SAMPLE_RATE = 16_000
FRAME_SAMPLES = 1280  # 80 ms openWakeWord step
MEL_WINDOW_SAMPLES = 1280 + 480  # 80ms + 30ms context


class StreamingOwwRunner:
    """Exact streaming mel -> embedding -> classifier runner matching Android ONNX Runtime."""

    def __init__(self, model_path: Path, mel_path: Path, emb_path: Path) -> None:
        opts = ort.SessionOptions()
        opts.inter_op_num_threads = 1
        opts.intra_op_num_threads = 2
        self.mel_sess = ort.InferenceSession(str(mel_path), opts, providers=["CPUExecutionProvider"])
        self.emb_sess = ort.InferenceSession(str(emb_path), opts, providers=["CPUExecutionProvider"])
        self.cls_sess = ort.InferenceSession(str(model_path), opts, providers=["CPUExecutionProvider"])

        self.mel_in = self.mel_sess.get_inputs()[0].name
        self.emb_in = self.emb_sess.get_inputs()[0].name
        self.cls_in = self.cls_sess.get_inputs()[0].name

        self.reset()

    def reset(self) -> None:
        self.raw_tail = np.zeros(480, dtype=np.float32)
        self.mel_buf = np.zeros((76, 32), dtype=np.float32)
        self.mel_frames_collected = 0
        self.emb_buf = np.zeros((16, 96), dtype=np.float32)
        self.emb_frames_collected = 0

    def step_1280(self, pcm_int16_scale: np.ndarray) -> float:
        """
        Feed 1280 samples scaled to [-32768, 32767] float32 (openWakeWord melspectrogram convention).
        Returns wake probability in [0, 1].
        """
        window = np.concatenate([self.raw_tail, pcm_int16_scale])[None, :].astype(np.float32)
        self.raw_tail = pcm_int16_scale[-480:].copy()

        mel_out = self.mel_sess.run(None, {self.mel_in: window})[0]
        # openWakeWord melspectrogram transform: x / 10 + 2
        mel_frames = np.squeeze(mel_out)
        if mel_frames.ndim == 1:
            mel_frames = mel_frames[None, :]
        mel_frames = (mel_frames / 10.0) + 2.0

        # Take up to 8 mel frames per 80ms step
        n_new = mel_frames.shape[0]
        if n_new >= 76:
            self.mel_buf[:] = mel_frames[-76:, :32]
            self.mel_frames_collected = 76
        else:
            self.mel_buf = np.roll(self.mel_buf, shift=-n_new, axis=0)
            self.mel_buf[-n_new:, :] = mel_frames[:, :32]
            self.mel_frames_collected = min(76, self.mel_frames_collected + n_new)

        if self.mel_frames_collected < 76:
            return 0.0

        emb_in = self.mel_buf[None, :, :, None].astype(np.float32)
        emb_out = self.emb_sess.run(None, {self.emb_in: emb_in})[0]
        emb_vec = np.squeeze(emb_out).astype(np.float32)

        self.emb_buf = np.roll(self.emb_buf, shift=-1, axis=0)
        self.emb_buf[-1, :] = emb_vec
        self.emb_frames_collected = min(16, self.emb_frames_collected + 1)

        if self.emb_frames_collected < 16:
            return 0.0

        cls_in = self.emb_buf[None, :, :].astype(np.float32)
        prob = float(np.squeeze(self.cls_sess.run(None, {self.cls_in: cls_in})[0]))
        return prob

    def score_clip(self, pcm_float32: np.ndarray) -> float:
        self.reset()
        # Prepend 2.0s leading silence (matches always-on live mic warm-up) + 0.8s trailing silence
        padded = np.concatenate([
            np.zeros(2 * SAMPLE_RATE, dtype=np.float32),
            pcm_float32,
            np.zeros(int(0.8 * SAMPLE_RATE), dtype=np.float32),
        ])
        scaled = (padded * 32767.0).astype(np.float32)
        max_prob = 0.0
        for idx in range(0, len(scaled) - FRAME_SAMPLES + 1, FRAME_SAMPLES):
            p = self.step_1280(scaled[idx : idx + FRAME_SAMPLES])
            if p > max_prob:
                max_prob = p
        return max_prob


def read_wav_float32(path: Path) -> np.ndarray:
    with wave.open(str(path), "rb") as wf:
        if wf.getnchannels() != 1 or wf.getsampwidth() != 2 or wf.getframerate() != SAMPLE_RATE:
            raise ValueError(f"{path}: expected 16kHz mono 16-bit WAV")
        return np.frombuffer(wf.readframes(wf.getnframes()), dtype="<i2").astype(np.float32) / 32768.0


def run_test_dir(runner: StreamingOwwRunner, test_dir: Path, threshold: float) -> int:
    pos_dir = test_dir / "positive_test"
    neg_dir = test_dir / "negative_test"
    pos_files = sorted(pos_dir.glob("*.wav")) if pos_dir.is_dir() else []
    neg_files = sorted(neg_dir.glob("*.wav")) if neg_dir.is_dir() else []

    if not pos_files and not neg_files:
        print(f"ERROR: No positive_test/ or negative_test/ WAVs found under {test_dir}", file=sys.stderr)
        return 1

    pos_scores = [(p.name, runner.score_clip(read_wav_float32(p))) for p in pos_files]
    neg_scores = [(p.name, runner.score_clip(read_wav_float32(p))) for p in neg_files]

    tp = sum(1 for _, s in pos_scores if s >= threshold)
    fp = sum(1 for _, s in neg_scores if s >= threshold)
    user_pos = [(n, s) for n, s in pos_scores if n.startswith("user_")]
    user_tp = sum(1 for _, s in user_pos if s >= threshold)

    print(f"=== Benchmark @ threshold={threshold:.2f} ===")
    if pos_scores:
        print(f"Overall Positive Recall: {tp}/{len(pos_scores)} ({100.0 * tp / len(pos_scores):.1f}%)")
    if user_pos:
        print(f"User Voice Recall:       {user_tp}/{len(user_pos)} ({100.0 * user_tp / len(user_pos):.1f}%)")
    if neg_scores:
        print(f"Hard Negative FP:        {fp}/{len(neg_scores)} ({100.0 * fp / len(neg_scores):.1f}%)")
        top_fp = sorted([(s, n) for n, s in neg_scores if s >= threshold], reverse=True)[:10]
        if top_fp:
            print("Top false positives:", [(n, round(s, 3)) for s, n in top_fp])
    return 0


def run_live(runner: StreamingOwwRunner, threshold: float, device: int | None) -> int:
    import sounddevice as sd

    q: queue.Queue[np.ndarray] = queue.Queue()

    def callback(indata, frames, time_info, status):
        q.put(indata[:, 0].copy())

    print(f"Listening live on laptop mic (threshold={threshold:.2f}). Say full sentences with 'Sarah'. Ctrl+C to stop.")
    cooldown_until = 0.0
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
                chunk = q.get()
                if len(chunk) != FRAME_SAMPLES:
                    continue
                prob = runner.step_1280((chunk * 32767.0).astype(np.float32))
                now = time.time()
                if prob >= threshold and now >= cooldown_until:
                    ts = time.strftime("%H:%M:%S")
                    print(f"[{ts}] >>> WAKE DETECTED 'sarah' (score={prob:.3f})")
                    cooldown_until = now + 1.4
                    runner.reset()
        except KeyboardInterrupt:
            print("\nStopped.")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Test trained openWakeWord sarah.onnx on laptop")
    parser.add_argument("--model", type=Path, required=True, help="Path to sarah.onnx")
    parser.add_argument("--models-dir", type=Path, default=None, help="Dir containing melspectrogram.onnx & embedding_model.onnx (defaults to --model parent)")
    parser.add_argument("--threshold", type=float, default=0.50, help="Detection probability threshold")
    parser.add_argument("--wav", type=Path, default=None, help="Evaluate a single 16kHz mono WAV")
    parser.add_argument("--test-dir", type=Path, default=None, help="Evaluate positive_test/ and negative_test/ under dir")
    parser.add_argument("--device", type=int, default=None, help="sounddevice input device index")
    args = parser.parse_args()

    mdir = args.models_dir or args.model.parent
    mel_path = mdir / "melspectrogram.onnx"
    emb_path = mdir / "embedding_model.onnx"
    for p in (args.model, mel_path, emb_path):
        if not p.is_file():
            print(f"ERROR: Missing ONNX file: {p}", file=sys.stderr)
            return 1

    runner = StreamingOwwRunner(args.model, mel_path, emb_path)
    if args.wav is not None:
        score = runner.score_clip(read_wav_float32(args.wav))
        print(f"{args.wav.name}: max_score={score:.4f} detected={score >= args.threshold}")
        return 0
    if args.test_dir is not None:
        return run_test_dir(runner, args.test_dir, args.threshold)
    return run_live(runner, args.threshold, args.device)


if __name__ == "__main__":
    raise SystemExit(main())
