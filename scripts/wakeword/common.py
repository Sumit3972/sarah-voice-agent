from __future__ import annotations

import io
import json
import math
import wave
from pathlib import Path
from typing import Any

import numpy as np
from scipy.signal import resample_poly

SAMPLE_RATE = 16_000
REPO_ROOT = Path(__file__).resolve().parent.parent.parent
DATASET_DIR = REPO_ROOT / "wakeword_dataset"
RAW_TTS_DIR = DATASET_DIR / "raw_tts"
RAW_USER_DIR = DATASET_DIR / "raw_user"
SLICED_DIR = DATASET_DIR / "sliced"
TTS_MANIFEST_PATH = DATASET_DIR / "tts_manifest.jsonl"
USER_MANIFEST_PATH = DATASET_DIR / "user_manifest.jsonl"
STT_CACHE_PATH = DATASET_DIR / "stt_cache.jsonl"
BUNDLE_ZIP_PATH = DATASET_DIR / "sarah_oww_bundle.zip"

WAKE_VARIANTS = {
    "sarah",
    "sara",
    "sarrah",
    "sarra",
    "sera",
    "serah",
    "sahra",
    "saara",
    "saarah",
    "saraa",
    "saira",
}


def ensure_dataset_dirs() -> None:
    for d in (DATASET_DIR, RAW_TTS_DIR, RAW_USER_DIR, SLICED_DIR):
        d.mkdir(parents=True, exist_ok=True)


def load_secrets(repo_root: Path = REPO_ROOT) -> dict[str, str]:
    """Read key=value pairs from secrets.properties without printing any secret values."""
    secrets_path = repo_root / "secrets.properties"
    if not secrets_path.is_file():
        raise FileNotFoundError(f"Missing {secrets_path}")
    out: dict[str, str] = {}
    for raw_line in secrets_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, val = line.split("=", 1)
        out[key.strip()] = val.strip().strip('"').strip("'")
    return out


def resample_to_16k(samples: np.ndarray, orig_sr: int) -> np.ndarray:
    if orig_sr == SAMPLE_RATE:
        return samples.astype(np.float32, copy=False)
    gcd = math.gcd(orig_sr, SAMPLE_RATE)
    up = SAMPLE_RATE // gcd
    down = orig_sr // gcd
    return resample_poly(samples, up, down).astype(np.float32)


def decode_wav_bytes_to_16k_mono(raw_bytes: bytes) -> np.ndarray:
    """Decode WAV bytes (16-bit/24-bit/32-bit/float PCM) into 16 kHz mono float32 [-1, 1]."""
    with wave.open(io.BytesIO(raw_bytes), "rb") as wf:
        n_channels = wf.getnchannels()
        sampwidth = wf.getsampwidth()
        framerate = wf.getframerate()
        n_frames = wf.getnframes()
        frames = wf.readframes(n_frames)

    if sampwidth == 2:
        data = np.frombuffer(frames, dtype="<i2").astype(np.float32) / 32768.0
    elif sampwidth == 1:
        data = (np.frombuffer(frames, dtype=np.uint8).astype(np.float32) - 128.0) / 128.0
    elif sampwidth == 4:
        data = np.frombuffer(frames, dtype="<i4").astype(np.float32) / 2147483648.0
    elif sampwidth == 3:
        raw_u8 = np.frombuffer(frames, dtype=np.uint8).reshape(-1, 3)
        padded = np.zeros((raw_u8.shape[0], 4), dtype=np.uint8)
        padded[:, 1:] = raw_u8
        vals = padded.view("<i4").reshape(-1) >> 8
        data = vals.astype(np.float32) / 8388608.0
    else:
        raise ValueError(f"Unsupported WAV sample width: {sampwidth} bytes")

    if n_channels > 1:
        data = data.reshape(-1, n_channels).mean(axis=1)

    return np.clip(resample_to_16k(data, framerate), -1.0, 1.0)


def save_wav_16k_mono(path: Path, samples: np.ndarray) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    clipped = np.clip(samples, -1.0, 1.0)
    pcm16 = (clipped * 32767.0).astype("<i2")
    with wave.open(str(path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(SAMPLE_RATE)
        wf.writeframes(pcm16.tobytes())


def load_wav_16k_mono(path: Path) -> np.ndarray:
    return decode_wav_bytes_to_16k_mono(path.read_bytes())


def audio_rms(samples: np.ndarray) -> float:
    if len(samples) == 0:
        return 0.0
    return float(np.sqrt(np.mean(np.square(samples, dtype=np.float64))))


def append_jsonl(path: Path, record: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a", encoding="utf-8") as fh:
        fh.write(json.dumps(record, ensure_ascii=False) + "\n")


def load_jsonl(path: Path) -> list[dict[str, Any]]:
    if not path.is_file():
        return []
    rows: list[dict[str, Any]] = []
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            rows.append(json.loads(line))
        except json.JSONDecodeError:
            continue
    return rows
