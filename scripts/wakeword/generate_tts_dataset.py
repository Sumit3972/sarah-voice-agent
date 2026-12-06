#!/usr/bin/env python3
"""
Generate diverse synthetic positive ("Sarah" at start/middle/end/standalone)
and hard-negative WAVs (16 kHz mono PCM) using Deepgram Aura-2 + Fish Audio TTS.

Usage:
  python scripts/wakeword/generate_tts_dataset.py --smoke-test
  python scripts/wakeword/generate_tts_dataset.py --positives 2000 --negatives 1500
"""

from __future__ import annotations

import argparse
import asyncio
import json
import random
import sys
import time
from dataclasses import dataclass
from pathlib import Path

import aiohttp

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from common import (  # noqa: E402
    DATASET_DIR,
    RAW_TTS_DIR,
    SAMPLE_RATE,
    TTS_MANIFEST_PATH,
    append_jsonl,
    audio_rms,
    decode_wav_bytes_to_16k_mono,
    ensure_dataset_dirs,
    load_jsonl,
    load_secrets,
    save_wav_16k_mono,
)
from prompts import HARD_NEGATIVE_PROMPTS, POSITIVE_PROMPTS  # noqa: E402

DEEPGRAM_AURA2_VOICES = [
    "aura-2-thalia-en",
    "aura-2-andromeda-en",
    "aura-2-helena-en",
    "aura-2-apollo-en",
    "aura-2-arcas-en",
    "aura-2-aries-en",
    "aura-2-athena-en",
    "aura-2-atlas-en",
    "aura-2-aurora-en",
    "aura-2-callista-en",
    "aura-2-draco-en",
    "aura-2-hermes-en",
    "aura-2-luna-en",
    "aura-2-orion-en",
]

DEEPGRAM_AURA1_FALLBACKS = [
    "aura-asteria-en",
    "aura-luna-en",
    "aura-stella-en",
    "aura-athena-en",
    "aura-hera-en",
    "aura-orion-en",
    "aura-arcas-en",
    "aura-perseus-en",
    "aura-angus-en",
    "aura-orpheus-en",
    "aura-helios-en",
    "aura-zeus-en",
]


@dataclass
class TtsTask:
    clip_id: str
    label: str  # "positive" | "negative"
    category: str
    text: str
    provider: str  # "deepgram" | "fish"
    voice: str
    out_path: Path


class ProviderState:
    def __init__(self) -> None:
        self.dg_disabled = False
        self.fish_disabled = False
        self.fish_model_header: str = "s2.1-pro-free"
        self.fish_key_idx: int = 0
        self.fish_keys: list[str] = []
        self.dg_key: str = ""
        self.lock = asyncio.Lock()

    def current_fish_key(self) -> str:
        return self.fish_keys[self.fish_key_idx % len(self.fish_keys)]

    async def rotate_fish_key(self) -> None:
        async with self.lock:
            self.fish_key_idx = (self.fish_key_idx + 1) % len(self.fish_keys)


async def synth_deepgram(
    session: aiohttp.ClientSession,
    api_key: str,
    voice: str,
    text: str,
) -> tuple[int, bytes, str]:
    url = (
        f"https://api.deepgram.com/v1/speak"
        f"?model={voice}&encoding=linear16&sample_rate={SAMPLE_RATE}&container=wav"
    )
    headers = {
        "Authorization": f"Token {api_key}",
        "Content-Type": "application/json",
    }
    async with session.post(url, headers=headers, json={"text": text}) as resp:
        data = await resp.read()
        err = "" if resp.status == 200 else data.decode("utf-8", errors="replace")[:250]
        return resp.status, data, err


async def synth_fish(
    session: aiohttp.ClientSession,
    api_key: str,
    model_header: str,
    voice_id: str,
    text: str,
) -> tuple[int, bytes, str]:
    url = "https://api.fish.audio/v1/tts"
    headers = {
        "Authorization": f"Bearer {api_key}",
        "Content-Type": "application/json",
        "model": model_header,
    }
    payload = {
        "text": text,
        "reference_id": voice_id,
        "format": "wav",
        "sample_rate": SAMPLE_RATE,
    }
    async with session.post(url, headers=headers, json=payload) as resp:
        data = await resp.read()
        err = "" if resp.status == 200 else data.decode("utf-8", errors="replace")[:250]
        return resp.status, data, err


async def validate_deepgram_voices(
    session: aiohttp.ClientSession,
    dg_key: str,
) -> list[str]:
    if not dg_key:
        return []
    valid: list[str] = []
    sem = asyncio.Semaphore(6)

    async def probe(v: str) -> str | None:
        async with sem:
            try:
                status, data, _ = await synth_deepgram(session, dg_key, v, "Sarah, test.")
                if status == 200 and len(data) > 1000:
                    return v
            except Exception:
                return None
        return None

    results = await asyncio.gather(*(probe(v) for v in DEEPGRAM_AURA2_VOICES))
    valid = [v for v in results if v]
    if len(valid) >= 4:
        return valid

    # Fall back to Aura-1 voices if Aura-2 isn't enabled
    results_v1 = await asyncio.gather(*(probe(v) for v in DEEPGRAM_AURA1_FALLBACKS))
    for v in results_v1:
        if v and v not in valid:
            valid.append(v)
    return valid


async def discover_fish_voices(
    session: aiohttp.ClientSession,
    state: ProviderState,
    configured_voice_id: str,
    configured_model: str,
) -> tuple[list[str], str | None]:
    if not state.fish_keys:
        return [], None

    candidate_ids: list[str] = []
    if configured_voice_id:
        candidate_ids.append(configured_voice_id)

    key = state.current_fish_key()
    try:
        headers = {"Authorization": f"Bearer {key}"}
        params = {"language": "en", "sort_by": "task_count", "page_size": "30"}
        async with session.get("https://api.fish.audio/model", headers=headers, params=params) as resp:
            if resp.status == 200:
                payload = await resp.json()
                items = payload.get("items") or payload.get("data") or []
                for item in items:
                    vid = str(item.get("_id") or item.get("id") or "").strip()
                    title = str(item.get("title") or "").lower()
                    # Skip novelty/meme/anime/robot voices where obvious from title
                    if any(bad in title for bad in ("meme", "anime", "robot", "demon", "chipmunk", "spongebob", "trump", "biden", "elon")):
                        continue
                    if vid and vid not in candidate_ids:
                        candidate_ids.append(vid)
    except Exception as exc:
        print(f"[fish] model catalog query failed ({exc}); using configured voice fallback")

    # Pin strictly to the configured/free Fish Audio model (no fallback to paid models)
    target_model = configured_model or "s2.1-pro-free"
    working_model: str | None = None
    probe_voice = candidate_ids[0] if candidate_ids else ""
    if not probe_voice:
        return [], None

    for _ in range(len(state.fish_keys)):
        k = state.current_fish_key()
        try:
            status, data, err = await synth_fish(session, k, target_model, probe_voice, "Sarah, open WhatsApp.")
            if status == 200 and len(data) > 1000:
                working_model = target_model
                break
            if status in (401, 402, 429):
                await state.rotate_fish_key()
                continue
            print(f"[fish] probe model={target_model} HTTP {status}: {err}")
            break
        except Exception as exc:
            print(f"[fish] probe model={target_model} error: {exc}")

    if not working_model:
        return [], None

    # Validate up to 14 voices from candidate_ids
    sem = asyncio.Semaphore(4)

    async def probe_voice_id(vid: str) -> str | None:
        async with sem:
            try:
                status, data, _ = await synth_fish(
                    session, state.current_fish_key(), working_model, vid, "Sarah, test."
                )
                if status == 200 and len(data) > 1000:
                    return vid
            except Exception:
                return None
        return None

    checked = await asyncio.gather(*(probe_voice_id(v) for v in candidate_ids[:16]))
    valid_voices = [v for v in checked if v]
    if not valid_voices and probe_voice:
        valid_voices = [probe_voice]
    return valid_voices[:14], working_model


def build_tasks(
    num_pos: int,
    num_neg: int,
    dg_voices: list[str],
    fish_voices: list[str],
    out_dir: Path,
    seed: int = 42,
) -> list[TtsTask]:
    rng = random.Random(seed)
    tasks: list[TtsTask] = []

    def pick_provider_voice(idx: int) -> tuple[str, str]:
        if dg_voices and fish_voices:
            if idx % 2 == 0:
                return "deepgram", dg_voices[(idx // 2) % len(dg_voices)]
            return "fish", fish_voices[(idx // 2) % len(fish_voices)]
        if dg_voices:
            return "deepgram", dg_voices[idx % len(dg_voices)]
        return "fish", fish_voices[idx % len(fish_voices)]

    # Shuffle prompt order deterministically while cycling evenly over all prompts
    pos_pool = list(POSITIVE_PROMPTS)
    neg_pool = list(HARD_NEGATIVE_PROMPTS)
    rng.shuffle(pos_pool)
    rng.shuffle(neg_pool)

    for i in range(num_pos):
        cat, text = pos_pool[i % len(pos_pool)]
        provider, voice = pick_provider_voice(i)
        clip_id = f"tts_pos_{i + 1:05d}"
        out_path = out_dir / "positive" / f"{clip_id}.wav"
        tasks.append(TtsTask(clip_id, "positive", cat, text, provider, voice, out_path))

    for i in range(num_neg):
        cat, text = neg_pool[i % len(neg_pool)]
        provider, voice = pick_provider_voice(i + 1)  # alternate opposite parity
        clip_id = f"tts_neg_{i + 1:05d}"
        out_path = out_dir / "negative" / f"{clip_id}.wav"
        tasks.append(TtsTask(clip_id, "negative", cat, text, provider, voice, out_path))

    return tasks


async def run_generation(
    tasks: list[TtsTask],
    state: ProviderState,
    dg_voices: list[str],
    fish_voices: list[str],
    manifest_path: Path,
    dg_concurrency: int,
    fish_concurrency: int,
) -> tuple[int, int, int]:
    existing_ids = {row.get("clip_id") for row in load_jsonl(manifest_path)}
    pending: list[TtsTask] = []
    skipped = 0
    for t in tasks:
        if t.out_path.is_file() and t.out_path.stat().st_size > 4096 and t.clip_id in existing_ids:
            skipped += 1
        else:
            pending.append(t)

    if not pending:
        print(f"All {len(tasks)} tasks already generated (skipped={skipped}).")
        return len(tasks), skipped, 0

    print(f"Starting TTS generation: total={len(tasks)}, resuming={skipped}, pending={len(pending)}")
    dg_sem = asyncio.Semaphore(dg_concurrency)
    fish_sem = asyncio.Semaphore(fish_concurrency)
    manifest_lock = asyncio.Lock()

    completed = 0
    failed = 0
    t_start = time.perf_counter()

    timeout = aiohttp.ClientTimeout(total=45)
    connector = aiohttp.TCPConnector(limit=dg_concurrency + fish_concurrency + 8)
    async with aiohttp.ClientSession(timeout=timeout, connector=connector) as session:

        async def process_one(idx: int, task: TtsTask) -> None:
            nonlocal completed, failed
            provider = task.provider
            voice = task.voice

            # If original provider was disabled due to quota, fail over dynamically
            if provider == "fish" and state.fish_disabled and dg_voices and not state.dg_disabled:
                provider = "deepgram"
                voice = dg_voices[idx % len(dg_voices)]
            elif provider == "deepgram" and state.dg_disabled and fish_voices and not state.fish_disabled:
                provider = "fish"
                voice = fish_voices[idx % len(fish_voices)]

            for attempt in range(5):
                # Re-check failover inside retry loop
                if provider == "fish" and state.fish_disabled:
                    if dg_voices and not state.dg_disabled:
                        provider = "deepgram"
                        voice = dg_voices[idx % len(dg_voices)]
                    else:
                        break
                if provider == "deepgram" and state.dg_disabled:
                    if fish_voices and not state.fish_disabled:
                        provider = "fish"
                        voice = fish_voices[idx % len(fish_voices)]
                    else:
                        break

                try:
                    if provider == "deepgram":
                        async with dg_sem:
                            status, data, err = await synth_deepgram(session, state.dg_key, voice, task.text)
                    else:
                        async with fish_sem:
                            status, data, err = await synth_fish(
                                session,
                                state.current_fish_key(),
                                state.fish_model_header,
                                voice,
                                task.text,
                            )

                    if status == 200:
                        samples = decode_wav_bytes_to_16k_mono(data)
                        dur = len(samples) / SAMPLE_RATE
                        rms = audio_rms(samples)
                        if dur < 0.25 or rms < 0.002:
                            raise ValueError(f"Empty/quiet TTS audio dur={dur:.2f}s rms={rms:.5f}")
                        save_wav_16k_mono(task.out_path, samples)
                        record = {
                            "clip_id": task.clip_id,
                            "label": task.label,
                            "category": task.category,
                            "text": task.text,
                            "provider": provider,
                            "voice": voice,
                            "duration_sec": round(dur, 3),
                            "rms": round(rms, 5),
                            "path": str(task.out_path.relative_to(DATASET_DIR)).replace("\\", "/"),
                        }
                        async with manifest_lock:
                            append_jsonl(manifest_path, record)
                            completed += 1
                            done_total = completed + failed
                            if done_total % 100 == 0 or done_total == len(pending):
                                elapsed = max(0.1, time.perf_counter() - t_start)
                                rate = completed / elapsed
                                print(
                                    f"  Progress: {done_total}/{len(pending)} "
                                    f"(ok={completed}, fail={failed}, {rate:.1f} clips/s)"
                                )
                        return

                    if status in (401, 402, 403):
                        if provider == "fish":
                            await state.rotate_fish_key()
                            if attempt >= len(state.fish_keys):
                                print(f"[fish] Hard auth/quota error HTTP {status}: {err}. Failing over to Deepgram.")
                                state.fish_disabled = True
                                continue
                        else:
                            print(f"[deepgram] Hard auth/quota error HTTP {status}: {err}.")
                            state.dg_disabled = True
                            continue

                    if status == 429 or status >= 500:
                        if provider == "fish" and len(state.fish_keys) > 1:
                            await state.rotate_fish_key()
                        await asyncio.sleep(min(12.0, 1.0 * (2**attempt)) + random.uniform(0.0, 0.5))
                        continue

                    # 400/404 etc.
                    if attempt == 4:
                        print(f"[{provider}] HTTP {status} for {task.clip_id} ({voice}): {err}")
                    await asyncio.sleep(0.5)
                except Exception as exc:
                    if attempt == 4:
                        print(f"[{provider}] Error for {task.clip_id}: {exc}")
                    await asyncio.sleep(min(8.0, 0.8 * (2**attempt)))

            async with manifest_lock:
                failed += 1

        await asyncio.gather(*(process_one(i, t) for i, t in enumerate(pending)))

    return completed, skipped, failed


async def async_main(args: argparse.Namespace) -> int:
    ensure_dataset_dirs()
    secrets = load_secrets()

    state = ProviderState()
    state.dg_key = secrets.get("DEEPGRAM_API_KEY", "").strip()
    state.fish_keys = [
        k.strip()
        for k in (
            secrets.get("FISH_AUDIO_API_KEY", ""),
            secrets.get("FISH_AUDIO_BACKUP_KEY", ""),
        )
        if k.strip()
    ]
    configured_voice = secrets.get("FISH_AUDIO_VOICE_ID", "").strip()
    configured_model = (args.fish_model or secrets.get("FISH_AUDIO_MODEL", "") or "s2.1-pro-free").strip()

    timeout = aiohttp.ClientTimeout(total=30)
    async with aiohttp.ClientSession(timeout=timeout) as session:
        print("Validating Deepgram voices...")
        dg_voices = await validate_deepgram_voices(session, state.dg_key)
        print(f"  Deepgram valid voices ({len(dg_voices)}): {dg_voices[:6]}{'...' if len(dg_voices) > 6 else ''}")

        print("Discovering & validating Fish Audio voices...")
        fish_voices, fish_model = await discover_fish_voices(
            session, state, configured_voice, configured_model
        )
        if fish_model:
            state.fish_model_header = fish_model
        print(f"  Fish Audio model={fish_model} valid voices ({len(fish_voices)}): {fish_voices[:4]}")

    if not dg_voices and not fish_voices:
        print("ERROR: Neither Deepgram nor Fish Audio TTS voices succeeded.", file=sys.stderr)
        return 1

    if args.smoke_test:
        smoke_dir = DATASET_DIR / "smoke_test" / "raw"
        smoke_manifest = DATASET_DIR / "smoke_test" / "tts_manifest.jsonl"
        smoke_tasks: list[TtsTask] = []
        if dg_voices:
            smoke_tasks.append(
                TtsTask("smoke_dg_pos", "positive", "middle", "Wait Sarah, open WhatsApp right now.", "deepgram", dg_voices[0], smoke_dir / "smoke_dg_pos.wav")
            )
            smoke_tasks.append(
                TtsTask("smoke_dg_neg", "negative", "phonetic", "Sorry, check the server status right now.", "deepgram", dg_voices[-1], smoke_dir / "smoke_dg_neg.wav")
            )
        if fish_voices:
            smoke_tasks.append(
                TtsTask("smoke_fish_pos", "positive", "start", "Sarah, what is on my calendar today?", "fish", fish_voices[0], smoke_dir / "smoke_fish_pos.wav")
            )
            smoke_tasks.append(
                TtsTask("smoke_fish_neg", "negative", "phonetic", "Several people are waiting near the Sierra gate.", "fish", fish_voices[-1], smoke_dir / "smoke_fish_neg.wav")
            )

        ok, skipped, fail = await run_generation(
            smoke_tasks,
            state,
            dg_voices,
            fish_voices,
            smoke_manifest,
            dg_concurrency=4,
            fish_concurrency=2,
        )
        print(f"SMOKE TEST DONE: ok={ok}, skipped={skipped}, failed={fail}")
        return 0 if fail == 0 else 1

    tasks = build_tasks(
        num_pos=args.positives,
        num_neg=args.negatives,
        dg_voices=dg_voices,
        fish_voices=fish_voices,
        out_dir=RAW_TTS_DIR,
    )
    ok, skipped, fail = await run_generation(
        tasks,
        state,
        dg_voices,
        fish_voices,
        TTS_MANIFEST_PATH,
        dg_concurrency=args.dg_concurrency,
        fish_concurrency=args.fish_concurrency,
    )
    print(f"TTS GENERATION COMPLETE: new_ok={ok}, resumed={skipped}, failed={fail}")
    total_ok = ok + skipped
    if total_ok == 0 or fail > max(20, int(0.30 * len(tasks))):
        return 2
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate synthetic wake-word TTS dataset")
    parser.add_argument("--positives", type=int, default=2000, help="Number of positive TTS clips")
    parser.add_argument("--negatives", type=int, default=1500, help="Number of hard-negative TTS clips")
    parser.add_argument("--dg-concurrency", type=int, default=8, help="Deepgram concurrent requests")
    parser.add_argument("--fish-concurrency", type=int, default=4, help="Fish Audio concurrent requests")
    parser.add_argument("--fish-model", type=str, default="s2.1-pro-free", help="Fish Audio model header (default: s2.1-pro-free)")
    parser.add_argument("--smoke-test", action="store_true", help="Generate 4 test clips and exit")
    args = parser.parse_args()
    return asyncio.run(async_main(args))


if __name__ == "__main__":
    raise SystemExit(main())
