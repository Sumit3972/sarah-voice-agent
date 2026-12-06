#!/usr/bin/env python3
"""
Align positive utterances using Deepgram Nova-3 word-level timestamps, slice
right-aligned 2.0s windows ending cleanly after "Sarah", extract bonus negative
fragments, and package wakeword_dataset/sarah_oww_bundle.zip for Colab L4 training.

Usage:
  python scripts/wakeword/prepare_oww_dataset.py --smoke-test
  python scripts/wakeword/prepare_oww_dataset.py
"""

from __future__ import annotations

import argparse
import asyncio
import json
import re
import shutil
import sys
import zipfile
from pathlib import Path
from typing import Any

import aiohttp
import numpy as np

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from common import (  # noqa: E402
    BUNDLE_ZIP_PATH,
    DATASET_DIR,
    SAMPLE_RATE,
    SLICED_DIR,
    STT_CACHE_PATH,
    TTS_MANIFEST_PATH,
    USER_MANIFEST_PATH,
    WAKE_VARIANTS,
    append_jsonl,
    load_jsonl,
    load_secrets,
    load_wav_16k_mono,
    save_wav_16k_mono,
)

WINDOW_SEC = 2.0
WINDOW_SAMPLES = int(WINDOW_SEC * SAMPLE_RATE)  # 32,000 samples
NON_ALNUM = re.compile(r"[^a-z0-9]+")


def clean_word(w: str) -> str:
    return NON_ALNUM.sub("", w.lower())


def detect_speech_end_energy(samples: np.ndarray) -> float | None:
    """Fallback speech-end detector for short standalone clips."""
    if len(samples) < int(0.15 * SAMPLE_RATE):
        return None
    hop = 320  # 20 ms
    peak = float(np.max(np.abs(samples)))
    if peak < 0.005:
        return None
    thresh = max(0.003, peak * 0.12)
    last_active_idx = None
    for idx in range(0, len(samples) - hop + 1, hop):
        frame_rms = float(np.sqrt(np.mean(np.square(samples[idx : idx + hop]))))
        if frame_rms >= thresh:
            last_active_idx = idx + hop
    if last_active_idx is None:
        return None
    return min(len(samples) / SAMPLE_RATE, (last_active_idx / SAMPLE_RATE) + 0.04)


def slice_right_aligned(samples: np.ndarray, target_end_sec: float, tail_pad_sec: float = 0.16) -> np.ndarray:
    end_sample = int(round((target_end_sec + tail_pad_sec) * SAMPLE_RATE))
    start_sample = end_sample - WINDOW_SAMPLES

    out = np.random.normal(0.0, 1e-4, size=WINDOW_SAMPLES).astype(np.float32)

    src_start = max(0, start_sample)
    src_end = min(len(samples), end_sample)
    if src_end <= src_start:
        return out

    dst_start = src_start - start_sample
    dst_end = dst_start + (src_end - src_start)
    out[dst_start:dst_end] = samples[src_start:src_end]
    return np.clip(out, -1.0, 1.0)


async def transcribe_one_dg(
    session: aiohttp.ClientSession,
    dg_key: str,
    wav_path: Path,
    sem: asyncio.Semaphore,
) -> dict[str, Any]:
    url = "https://api.deepgram.com/v1/listen?model=nova-3&smart_format=false&punctuate=false"
    headers = {
        "Authorization": f"Token {dg_key}",
        "Content-Type": "audio/wav",
    }
    raw = wav_path.read_bytes()
    for attempt in range(4):
        async with sem:
            try:
                async with session.post(url, headers=headers, data=raw) as resp:
                    if resp.status == 200:
                        data = await resp.json()
                        alt = (
                            data.get("results", {})
                            .get("channels", [{}])[0]
                            .get("alternatives", [{}])[0]
                        )
                        return {
                            "transcript": alt.get("transcript", ""),
                            "words": [
                                {
                                    "word": w.get("word", ""),
                                    "start": float(w.get("start", 0.0)),
                                    "end": float(w.get("end", 0.0)),
                                    "confidence": float(w.get("confidence", 0.0)),
                                }
                                for w in alt.get("words", [])
                            ],
                        }
                    if resp.status == 429 or resp.status >= 500:
                        await asyncio.sleep(1.0 * (2**attempt))
                        continue
                    err = await resp.text()
                    return {"error": f"HTTP {resp.status}: {err[:200]}", "words": []}
            except Exception as exc:
                if attempt == 3:
                    return {"error": str(exc), "words": []}
                await asyncio.sleep(1.0 * (2**attempt))
    return {"error": "max_retries", "words": []}


async def align_positives_with_dg(
    rows: list[dict[str, Any]],
    dg_key: str,
    cache_path: Path,
    base_dir: Path,
    concurrency: int = 12,
) -> dict[str, dict[str, Any]]:
    cache: dict[str, dict[str, Any]] = {}
    for item in load_jsonl(cache_path):
        cid = item.get("clip_id")
        if cid:
            cache[cid] = item

    pending = [r for r in rows if r["clip_id"] not in cache]
    if not pending:
        print(f"STT cache hit for all {len(rows)} positive clips.")
        return cache

    print(f"Running Deepgram Nova-3 word alignment on {len(pending)} positive clips (cached={len(rows) - len(pending)})...")
    sem = asyncio.Semaphore(concurrency)
    cache_lock = asyncio.Lock()
    done = 0
    timeout = aiohttp.ClientTimeout(total=30)

    async with aiohttp.ClientSession(timeout=timeout) as session:
        async def work(row: dict[str, Any]) -> None:
            nonlocal done
            wav_path = base_dir / row["path"]
            res = await transcribe_one_dg(session, dg_key, wav_path, sem)
            entry = {
                "clip_id": row["clip_id"],
                "transcript": res.get("transcript", ""),
                "words": res.get("words", []),
                "error": res.get("error"),
            }
            async with cache_lock:
                cache[row["clip_id"]] = entry
                append_jsonl(cache_path, entry)
                done += 1
                if done % 100 == 0 or done == len(pending):
                    print(f"  Aligned {done}/{len(pending)}")

        await asyncio.gather(*(work(r) for r in pending))

    return cache


def find_wake_word_span(
    words: list[dict[str, Any]],
    category: str,
    samples: np.ndarray,
) -> tuple[float, float, str] | None:
    for w in words:
        cw = clean_word(str(w.get("word", "")))
        if cw in WAKE_VARIANTS:
            return float(w["start"]), float(w["end"]), "stt"

    # Standalone fallback if short clip (< 1.8s)
    dur = len(samples) / SAMPLE_RATE
    if category == "standalone" and dur <= 1.8:
        end_t = detect_speech_end_energy(samples)
        if end_t is not None:
            return max(0.0, end_t - 0.55), end_t, "energy_fallback"

    return None


def deterministic_tts_split(clip_id: str) -> str:
    # ~10% test, ~90% train
    digits = "".join(ch for ch in clip_id if ch.isdigit())
    num = int(digits) if digits else 0
    return "test" if (num % 10 == 9) else "train"


def process_dataset(
    pos_rows: list[dict[str, Any]],
    neg_rows: list[dict[str, Any]],
    stt_cache: dict[str, dict[str, Any]],
    base_dir: Path,
    out_dir: Path,
    create_zip: bool,
) -> dict[str, Any]:
    if out_dir.exists():
        shutil.rmtree(out_dir)

    subdirs = {
        "positive_train": out_dir / "positive_train",
        "positive_test": out_dir / "positive_test",
        "negative_train": out_dir / "negative_train",
        "negative_test": out_dir / "negative_test",
    }
    for d in subdirs.values():
        d.mkdir(parents=True, exist_ok=True)

    metadata: list[dict[str, Any]] = []
    stats = {
        "pos_aligned_stt": 0,
        "pos_aligned_energy": 0,
        "pos_unaligned_skipped": 0,
        "positive_train": 0,
        "positive_test": 0,
        "user_positive_train": 0,
        "user_positive_test": 0,
        "negative_train": 0,
        "negative_test": 0,
        "bonus_negative_fragments": 0,
    }

    for row in pos_rows:
        wav_path = base_dir / row["path"]
        if not wav_path.is_file():
            continue
        samples = load_wav_16k_mono(wav_path)
        stt = stt_cache.get(row["clip_id"], {})
        span = find_wake_word_span(stt.get("words", []), row.get("category", ""), samples)
        if span is None:
            stats["pos_unaligned_skipped"] += 1
            continue

        w_start, w_end, method = span
        if method == "stt":
            stats["pos_aligned_stt"] += 1
        else:
            stats["pos_aligned_energy"] += 1

        source = row["source"]  # "user" or "tts"
        split = row.get("split") or deterministic_tts_split(row["clip_id"])
        bucket = f"positive_{split}"

        # Primary right-aligned 2.0s slice
        tail_offsets = [0.16, 0.24] if (source == "user" and split == "train") else [0.16]
        for j, tail_pad in enumerate(tail_offsets):
            sliced = slice_right_aligned(samples, w_end, tail_pad_sec=tail_pad)
            fname = f"{row['clip_id']}_v{j}.wav" if len(tail_offsets) > 1 else f"{row['clip_id']}.wav"
            dest = subdirs[bucket] / fname
            save_wav_16k_mono(dest, sliced)
            stats[bucket] += 1
            if source == "user":
                stats[f"user_positive_{split}"] += 1
            metadata.append(
                {
                    "file": f"{bucket}/{fname}",
                    "label": "positive",
                    "split": split,
                    "source": source,
                    "category": row.get("category", ""),
                    "provider": row.get("provider", source),
                    "align_method": method,
                    "word_start": round(w_start, 3),
                    "word_end": round(w_end, 3),
                }
            )

        # Extract bonus non-wake negative fragments from the rest of the sentence
        dur = len(samples) / SAMPLE_RATE
        neg_bucket = f"negative_{split}"
        frag_ranges = []
        if w_start - 0.8 >= 1.2:
            frag_ranges.append((0.0, w_start - 0.8))
        if dur - (w_end + 0.8) >= 1.2:
            frag_ranges.append((w_end + 0.8, dur))

        for fi, (fs, fe) in enumerate(frag_ranges):
            s0 = int(fs * SAMPLE_RATE)
            s1 = min(len(samples), int(fe * SAMPLE_RATE))
            frag = samples[s0:s1]
            if len(frag) >= int(1.2 * SAMPLE_RATE):
                fname = f"{row['clip_id']}_frag{fi}.wav"
                save_wav_16k_mono(subdirs[neg_bucket] / fname, frag)
                stats[neg_bucket] += 1
                stats["bonus_negative_fragments"] += 1
                metadata.append(
                    {
                        "file": f"{neg_bucket}/{fname}",
                        "label": "negative",
                        "split": split,
                        "source": source,
                        "category": "sentence_fragment",
                        "provider": row.get("provider", source),
                    }
                )

    for row in neg_rows:
        wav_path = base_dir / row["path"]
        if not wav_path.is_file():
            continue
        samples = load_wav_16k_mono(wav_path)
        if len(samples) < int(0.4 * SAMPLE_RATE):
            continue
        source = row["source"]
        split = row.get("split") or deterministic_tts_split(row["clip_id"])
        bucket = f"negative_{split}"
        fname = f"{row['clip_id']}.wav"
        save_wav_16k_mono(subdirs[bucket] / fname, samples)
        stats[bucket] += 1
        metadata.append(
            {
                "file": f"{bucket}/{fname}",
                "label": "negative",
                "split": split,
                "source": source,
                "category": row.get("category", ""),
                "provider": row.get("provider", source),
            }
        )

    meta_obj = {"stats": stats, "clips": metadata}
    (out_dir / "metadata.json").write_text(json.dumps(meta_obj, indent=2), encoding="utf-8")

    if create_zip:
        print(f"Packaging {BUNDLE_ZIP_PATH} ...")
        with zipfile.ZipFile(BUNDLE_ZIP_PATH, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            for path in sorted(out_dir.rglob("*")):
                if path.is_file():
                    zf.write(path, arcname=str(path.relative_to(out_dir)).replace("\\", "/"))
        size_mb = BUNDLE_ZIP_PATH.stat().st_size / (1024 * 1024)
        print(f"Created {BUNDLE_ZIP_PATH} ({size_mb:.1f} MB)")

    return stats


async def async_main(args: argparse.Namespace) -> int:
    secrets = load_secrets()
    dg_key = secrets.get("DEEPGRAM_API_KEY", "").strip()
    if not dg_key:
        print("ERROR: DEEPGRAM_API_KEY is missing in secrets.properties", file=sys.stderr)
        return 1

    if args.smoke_test:
        base_dir = DATASET_DIR
        smoke_manifest = DATASET_DIR / "smoke_test" / "tts_manifest.jsonl"
        rows = load_jsonl(smoke_manifest)
        if not rows:
            print("ERROR: Run generate_tts_dataset.py --smoke-test first.", file=sys.stderr)
            return 1
        for r in rows:
            r["source"] = "tts"
            # paths in smoke manifest are relative to DATASET_DIR
        pos_rows = [r for r in rows if r["label"] == "positive"]
        neg_rows = [r for r in rows if r["label"] == "negative"]
        cache = await align_positives_with_dg(
            pos_rows,
            dg_key,
            DATASET_DIR / "smoke_test" / "stt_cache.jsonl",
            base_dir,
            concurrency=4,
        )
        stats = process_dataset(
            pos_rows,
            neg_rows,
            cache,
            base_dir,
            DATASET_DIR / "smoke_test" / "sliced",
            create_zip=False,
        )
        print("SMOKE ALIGNMENT STATS:", json.dumps(stats, indent=2))
        if stats["pos_aligned_stt"] == 0:
            print("ERROR: Smoke test failed to align any positive clip via Deepgram Nova-3.", file=sys.stderr)
            return 1
        return 0

    tts_rows = load_jsonl(TTS_MANIFEST_PATH)
    for r in tts_rows:
        r["source"] = "tts"

    user_rows = load_jsonl(USER_MANIFEST_PATH)
    for r in user_rows:
        r["source"] = "user"

    all_rows = user_rows + tts_rows
    if not all_rows:
        print("ERROR: No manifests found. Run generate_tts_dataset.py and/or record_voice_dataset.py first.", file=sys.stderr)
        return 1

    pos_rows = [r for r in all_rows if r.get("label") == "positive"]
    neg_rows = [r for r in all_rows if r.get("label") == "negative"]

    cache = await align_positives_with_dg(pos_rows, dg_key, STT_CACHE_PATH, DATASET_DIR, concurrency=args.concurrency)
    stats = process_dataset(pos_rows, neg_rows, cache, DATASET_DIR, SLICED_DIR, create_zip=True)
    print("\nDATASET PREPARATION COMPLETE:")
    print(json.dumps(stats, indent=2))
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Align & slice Sarah wake-word dataset for openWakeWord")
    parser.add_argument("--concurrency", type=int, default=12, help="Deepgram Nova-3 STT concurrency")
    parser.add_argument("--smoke-test", action="store_true", help="Verify alignment/slicing on smoke-test clips")
    args = parser.parse_args()
    return asyncio.run(async_main(args))


if __name__ == "__main__":
    raise SystemExit(main())
