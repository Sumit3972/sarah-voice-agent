#!/usr/bin/env python3
"""
Interactive laptop microphone recorder for capturing real-life voice samples
of "Sarah" (start, middle, end, standalone) + hard negatives.

Usage:
  python scripts/wakeword/record_voice_dataset.py
  python scripts/wakeword/record_voice_dataset.py --list-devices
  python scripts/wakeword/record_voice_dataset.py --device 1
"""

from __future__ import annotations

import argparse
import queue
import sys
import zipfile
from pathlib import Path

import numpy as np
import sounddevice as sd

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from common import (  # noqa: E402
    DATASET_DIR,
    RAW_USER_DIR,
    SAMPLE_RATE,
    USER_MANIFEST_PATH,
    append_jsonl,
    audio_rms,
    ensure_dataset_dirs,
    load_jsonl,
    save_wav_16k_mono,
)
from prompts import USER_RECORDING_PROMPTS  # noqa: E402


USER_BUNDLE_ZIP_PATH = DATASET_DIR / "user_voice_bundle.zip"


def assign_split(prompt: dict[str, str], idx_within_group: int) -> str:
    # Deterministic 80/20 stratified split (every 5th sample goes to test)
    return "test" if (idx_within_group % 5 == 4) else "train"


def package_user_bundle() -> Path | None:
    rows = load_jsonl(USER_MANIFEST_PATH)
    if not rows:
        return None
    wavs = sorted(RAW_USER_DIR.rglob("*.wav"))
    if not wavs:
        return None
    with zipfile.ZipFile(USER_BUNDLE_ZIP_PATH, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.write(USER_MANIFEST_PATH, arcname="user_manifest.jsonl")
        for wav in wavs:
            zf.write(wav, arcname=str(wav.relative_to(DATASET_DIR)).replace("\\", "/"))
    size_mb = USER_BUNDLE_ZIP_PATH.stat().st_size / (1024 * 1024)
    print(f"\nPackaged user voice bundle: {USER_BUNDLE_ZIP_PATH} ({size_mb:.2f} MB, {len(wavs)} clips)")
    return USER_BUNDLE_ZIP_PATH


def record_one_clip(device: int | None) -> np.ndarray:
    q: queue.Queue[np.ndarray] = queue.Queue()

    def callback(indata, frames, time_info, status):
        q.put(indata[:, 0].copy())

    with sd.InputStream(
        samplerate=SAMPLE_RATE,
        channels=1,
        dtype="float32",
        blocksize=512,
        device=device,
        callback=callback,
    ):
        input("  >> RECORDING... speak naturally, then press [Enter] to stop: ")

    chunks: list[np.ndarray] = []
    while not q.empty():
        chunks.append(q.get_nowait())
    if not chunks:
        return np.zeros(0, dtype=np.float32)
    return np.concatenate(chunks).astype(np.float32)


def main() -> int:
    parser = argparse.ArgumentParser(description="Record real voice samples on laptop microphone")
    parser.add_argument("--device", type=int, default=None, help="sounddevice input device index")
    parser.add_argument("--list-devices", action="store_true", help="List audio input devices and exit")
    args = parser.parse_args()

    if args.list_devices:
        print(sd.query_devices())
        return 0

    ensure_dataset_dirs()
    existing_rows = load_jsonl(USER_MANIFEST_PATH)
    done_ids = {r.get("clip_id") for r in existing_rows if r.get("clip_id")}

    total = len(USER_RECORDING_PROMPTS)
    print("\n=== Sarah Wake-Word Laptop Voice Recorder ===")
    print(f"Total prompts: {total} (60 positive + 40 hard negative)")
    print(f"Already recorded: {len(done_ids)}/{total}")
    print("Tip: Speak naturally like you are talking to your phone. Vary distance/volume as shown.\n")

    group_counters: dict[str, int] = {}
    for row in existing_rows:
        key = f"{row.get('label')}:{row.get('category')}"
        group_counters[key] = group_counters.get(key, 0) + 1

    recorded_now = 0
    for i, item in enumerate(USER_RECORDING_PROMPTS, start=1):
        clip_id = item["id"]
        if clip_id in done_ids:
            continue

        label = item["label"]
        category = item["category"]
        style = item["style"]
        text = item["text"]
        group_key = f"{label}:{category}"

        while True:
            print("-" * 70)
            print(f"[{i}/{total}] [{label.upper()} - {category.upper()}]  Style: {style}")
            print(f'Say:  "{text}"')
            cmd = input("Press [Enter] to start recording (or 's' skip, 'q' quit): ").strip().lower()
            if cmd == "q":
                print(f"\nSaved progress. Recorded {recorded_now} new clips this session.")
                package_user_bundle()
                return 0
            if cmd == "s":
                print("Skipped.")
                break

            audio = record_one_clip(args.device)
            dur = len(audio) / SAMPLE_RATE
            rms = audio_rms(audio)
            peak = float(np.max(np.abs(audio))) if len(audio) else 0.0
            print(f"  Captured {dur:.2f}s | rms={rms:.4f} | peak={peak:.3f}")

            if dur < 0.35:
                print("  WARNING: Clip too short (< 0.35s). Recommend re-recording.")
            elif rms < 0.0025:
                print("  WARNING: Very quiet audio. Speak slightly closer or check mic gain.")
            elif peak >= 0.98:
                print("  WARNING: Audio clipped. Back off slightly from the mic.")

            action = input("  [Enter] Accept & next | [r] Re-record | [s] Skip | [q] Save & quit: ").strip().lower()
            if action == "r":
                continue
            if action == "s":
                print("Skipped.")
                break
            if action == "q":
                print(f"\nSaved progress. Recorded {recorded_now} new clips this session.")
                package_user_bundle()
                return 0

            g_idx = group_counters.get(group_key, 0)
            group_counters[group_key] = g_idx + 1
            split = assign_split(item, g_idx)

            out_path = RAW_USER_DIR / label / f"{clip_id}.wav"
            save_wav_16k_mono(out_path, audio)
            append_jsonl(
                USER_MANIFEST_PATH,
                {
                    "clip_id": clip_id,
                    "label": label,
                    "category": category,
                    "style": style,
                    "text": text,
                    "split": split,
                    "duration_sec": round(dur, 3),
                    "rms": round(rms, 5),
                    "path": str(out_path.relative_to(DATASET_DIR)).replace("\\", "/"),
                },
            )
            done_ids.add(clip_id)
            recorded_now += 1
            break

    print(f"\nAll done! Recorded {recorded_now} new clips ({len(done_ids)}/{total} total).")
    package_user_bundle()
    print("Next step: Upload wakeword_dataset/user_voice_bundle.zip to Google Drive (MyDrive/sarah_wakeword/) or Colab,")
    print("then open and run scripts/wakeword/train_sarah_colab.ipynb on an L4 GPU.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
