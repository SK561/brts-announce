#!/usr/bin/env python3
"""
Generate bundled pre-recorded Hindi Ogg Opus (24 kbps, mono, 48 kHz) audio clips
for BRTS Announce (Janmarg BRTS + AMTS municipal buses).

Zero device TTS is used at runtime and duplicate station audios are never created:
  - Existing BRTS clips (195 unique slugs):
      audio/arrival/<slug>.ogg   : "जनमार्ग स्टेशन, <name>"
      audio/approach/<slug>.ogg  : "नेक्स्ट जनमार्ग स्टेशन, <name>"
      audio/common/pause.ogg     : 220ms silence
  - Shared BRT ∩ AMTS slugs (52 unique slugs):
      Automatically REUSED from the existing BRTS clips (never duplicated!).
  - Brand-new AMTS-only slugs (2,676 unique slugs):
      audio/common/amts_arrival.ogg  : "ए एम टी एस स्टॉप,"
      audio/common/amts_approach.ogg : "नेक्स्ट ए एम टी एस स्टॉप,"
      audio/name/<slug>.ogg          : single shared clip per unique stop name!

Usage (CI — reuse downloaded BRTS artifact and synthesize ONLY missing AMTS-only names):
    python3 tools/generate_audio_clips.py --only-missing-names --engine gtts --gtts-tld co.in

Usage (full rebuild of BRTS clips):
    python3 tools/generate_audio_clips.py --scope brt --engine gtts --gtts-tld co.in
"""

from __future__ import annotations

import argparse
import array
import asyncio
import json
import math
import re
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_ASSETS = ROOT / "app" / "src" / "main" / "assets"
DEFAULT_HINDI_MAP = Path(__file__).resolve().parent / "station_hindi_names.json"

SAMPLE_RATE = 48000
BIT_RATE = 24000
FRAME_SIZE = 960  # 20ms at 48kHz
PAUSE_SECONDS = 0.22

# Clean common abbreviations & typos in AMTS stop names so Google Translate Hindi voice
# reads them naturally without needing thousands of manual Devanagari entries.
_ABBREV_RULES: list[tuple[re.Pattern[str], str]] = [
    (re.compile(r"\bA\.?M\.?T\.?S\.?\b", re.I), "A M T S"),
    (re.compile(r"\bB\.?R\.?T\.?S\.?\b", re.I), "B R T S"),
    (re.compile(r"\bB\.?R\.?T\.?\b", re.I), "B R T"),
    (re.compile(r"\bR\.?T\.?O\.?\b", re.I), "R T O"),
    (re.compile(r"\bS\.?T\.?\b", re.I), "S T"),
    (re.compile(r"\bG\.?I\.?D\.?C\.?\b", re.I), "G I D C"),
    (re.compile(r"\bO\.?N\.?G\.?C\.?\b", re.I), "O N G C"),
    (re.compile(r"\bC\.?T\.?M\.?\b", re.I), "C T M"),
    (re.compile(r"\bD\.?C\.?I\.?S\.?\b", re.I), "D C I S"),
    (re.compile(r"\bI\.?I\.?M\.?\b", re.I), "I I M"),
    (re.compile(r"\bA\.?E\.?C\.?\b", re.I), "A E C"),
    (re.compile(r"\bG\.?E\.?B\.?\b", re.I), "G E B"),
    (re.compile(r"\bG\.?C\.?S\.?\b", re.I), "G C S"),
    (re.compile(r"\bA\.?P\.?M\.?C\.?\b", re.I), "A P M C"),
    (re.compile(r"\bOpp\.?(?=\s|$)", re.I), "Opposite"),
    (re.compile(r"\bNr\.?(?=\s|$)", re.I), "Near"),
    (re.compile(r"\bRd\.?(?=\s|$)", re.I), "Road"),
    (re.compile(r"\bX\s+Rd\.?\b", re.I), "Cross Road"),
    (re.compile(r"\bRly\.?(?=\s|$)", re.I), "Railway"),
    (re.compile(r"\bSch\.?(?=\s|$)", re.I), "School"),
    (re.compile(r"\bSoc\.?(?=\s|$)", re.I), "Society"),
    (re.compile(r"\bHosp\.?(?=\s|$)", re.I), "Hospital"),
    (re.compile(r"\bApproch\b", re.I), "Approach"),
    (re.compile(r"\bBunglows?\b", re.I), "Bungalow"),
    (re.compile(r"\bChokdi\b", re.I), "Chowkdi"),
    (re.compile(r"&"), " and "),
]


def normalize_spoken_name(name: str, hindi_map: dict[str, str]) -> str:
    if name in hindi_map:
        return hindi_map[name]
    out = name.strip()
    for pat, repl in _ABBREV_RULES:
        out = pat.sub(repl, out)
    out = re.sub(r"[()\[\]]", ", ", out)
    out = re.sub(r"\s+", " ", out).strip(" ,.")
    return out or name.strip()


def encode_pcm_to_opus_pyav(samples: list[int], out_path: Path) -> float:
    import av

    out_path.parent.mkdir(parents=True, exist_ok=True)
    container = av.open(str(out_path), mode="w", format="ogg")
    stream = container.add_stream("libopus", rate=SAMPLE_RATE)
    stream.layout = "mono"
    stream.bit_rate = BIT_RATE
    stream.format = "s16"
    stream.options = {"application": "voip", "vbr": "on"}

    pts = 0
    total = len(samples)
    for offset in range(0, total, FRAME_SIZE):
        chunk = samples[offset : offset + FRAME_SIZE]
        if len(chunk) < FRAME_SIZE:
            chunk = chunk + [0] * (FRAME_SIZE - len(chunk))
        arr = array.array("h", chunk)
        frame = av.AudioFrame(format="s16", layout="mono", samples=FRAME_SIZE)
        frame.sample_rate = SAMPLE_RATE
        frame.pts = pts
        frame.planes[0].update(arr.tobytes())
        pts += FRAME_SIZE
        for pkt in stream.encode(frame):
            container.mux(pkt)
    for pkt in stream.encode(None):
        container.mux(pkt)
    container.close()
    return round(total / SAMPLE_RATE, 3)


def make_silence_ogg(out_path: Path, seconds: float = PAUSE_SECONDS) -> float:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    if shutil.which("ffmpeg"):
        subprocess.run(
            [
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", f"anullsrc=r={SAMPLE_RATE}:cl=mono",
                "-t", str(seconds),
                "-c:a", "libopus", "-b:a", "24k",
                str(out_path),
            ],
            check=True,
        )
        return seconds
    return encode_pcm_to_opus_pyav([0] * int(SAMPLE_RATE * seconds), out_path)


def transcode_to_opus(src_audio: Path, dst_ogg: Path, trim_silence: bool = True) -> float:
    dst_ogg.parent.mkdir(parents=True, exist_ok=True)
    if shutil.which("ffmpeg"):
        filters = []
        if trim_silence:
            filters.append(
                "silenceremove=start_periods=1:start_threshold=-45dB:start_silence=0.03,"
                "areverse,"
                "silenceremove=start_periods=1:start_threshold=-45dB:start_silence=0.05,"
                "areverse"
            )
        filters.append("loudnorm=I=-16:TP=-1.5:LRA=11")
        cmd = [
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
            "-i", str(src_audio),
            "-af", ",".join(filters),
            "-ac", "1",
            "-ar", str(SAMPLE_RATE),
            "-c:a", "libopus",
            "-b:a", "24k",
            "-vbr", "on",
            "-application", "voip",
            str(dst_ogg),
        ]
        subprocess.run(cmd, check=True)
        if dst_ogg.stat().st_size < 450 and trim_silence:
            return transcode_to_opus(src_audio, dst_ogg, trim_silence=False)
        return 0.0

    import av

    resampler = av.AudioResampler(format="s16", layout="mono", rate=SAMPLE_RATE)
    samples: list[int] = []
    with av.open(str(src_audio)) as container:
        for frame in container.decode(audio=0):
            for out_frame in resampler.resample(frame):
                arr = array.array("h")
                arr.frombytes(bytes(out_frame.planes[0]))
                samples.extend(arr)
    for out_frame in resampler.resample(None):
        arr = array.array("h")
        arr.frombytes(bytes(out_frame.planes[0]))
        samples.extend(arr)
    return encode_pcm_to_opus_pyav(samples, dst_ogg)


async def synth_edge_tts(text: str, voice: str, out_mp3: Path, rate: str = "-5%") -> None:
    import edge_tts

    await edge_tts.Communicate(text=text, voice=voice, rate=rate).save(str(out_mp3))


def synth_gtts(text: str, out_mp3: Path, tld: str = "co.in", retries: int = 6) -> None:
    from gtts import gTTS

    last_err: Exception | None = None
    for attempt in range(1, retries + 1):
        try:
            gTTS(text=text, lang="hi", tld=tld, slow=False).save(str(out_mp3))
            if out_mp3.exists() and out_mp3.stat().st_size > 200:
                return
            raise RuntimeError("gTTS returned an empty/tiny MP3")
        except Exception as err:
            last_err = err
            wait_s = min(30.0, 1.5 * (2 ** (attempt - 1)))
            print(
                f"  [retry {attempt}/{retries}] gTTS failed for {text!r}: {err} (wait {wait_s:.1f}s)",
                file=sys.stderr,
                flush=True,
            )
            time.sleep(wait_s)
    raise RuntimeError(f"gTTS failed after {retries} attempts for {text!r}: {last_err}")


def synth_piper(text: str, model_path: str, out_wav: Path) -> None:
    if not shutil.which("piper"):
        raise RuntimeError("piper binary not found on PATH")
    subprocess.run(
        ["piper", "--model", model_path, "--output_file", str(out_wav)],
        input=text.encode("utf-8"),
        check=True,
    )


def load_routed_stations(assets_dir: Path, agencies: set[str] | None = None) -> list[tuple[str, str, set[str]]]:
    """Return sorted list of (slug, representative_name, agencies_using_slug)."""
    with (assets_dir / "stops.json").open("r", encoding="utf-8") as f:
        data = json.load(f)
    by_slug: dict[str, tuple[str, set[str]]] = {}
    for s in data["stops"]:
        if not s.get("in_route", False):
            continue
        ag = s.get("agency", "brt")
        if agencies is not None and ag not in agencies:
            continue
        slug = s["audio_slug"]
        if slug not in by_slug:
            by_slug[slug] = (s["name"], {ag})
        else:
            by_slug[slug][1].add(ag)
    return sorted(((slug, name, ags) for slug, (name, ags) in by_slug.items()), key=lambda x: x[0])


def compute_audio_stats(audio_dir: Path) -> dict:
    approach_files = sorted((audio_dir / "approach").glob("*.ogg")) if (audio_dir / "approach").is_dir() else []
    arrival_files = sorted((audio_dir / "arrival").glob("*.ogg")) if (audio_dir / "arrival").is_dir() else []
    name_files = sorted((audio_dir / "name").glob("*.ogg")) if (audio_dir / "name").is_dir() else []
    common_files = sorted((audio_dir / "common").glob("*.ogg")) if (audio_dir / "common").is_dir() else []
    all_files = approach_files + arrival_files + name_files + common_files
    return {
        "approach_count": len(approach_files),
        "arrival_count": len(arrival_files),
        "name_count": len(name_files),
        "common_count": len(common_files),
        "total_bytes": sum(p.stat().st_size for p in all_files),
    }


def write_manifest(audio_dir: Path, *, placeholder: bool, engine: str, voice: str, total_unique_slugs: int) -> dict:
    stats = compute_audio_stats(audio_dir)
    manifest = {
        "placeholder": placeholder,
        "engine": engine,
        "voice": voice,
        "phrases": {
            "brt_arrival": "जनमार्ग स्टेशन, {station}",
            "brt_approach": "नेक्स्ट जनमार्ग स्टेशन, {station}",
            "amts_arrival": "ए एम टी एस स्टॉप, {station}",
            "amts_approach": "नेक्स्ट ए एम टी एस स्टॉप, {station}",
        },
        "codec": "opus",
        "container": "ogg",
        "bitrate_bps": BIT_RATE,
        "channels": 1,
        "sample_rate": SAMPLE_RATE,
        "station_count": total_unique_slugs,
        "reused_brt_clips": stats["arrival_count"],
        "amts_name_clips": stats["name_count"],
        "total_bytes": stats["total_bytes"],
        "stats": stats,
    }
    manifest_path = audio_dir / "manifest.json"
    with manifest_path.open("w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)
    return manifest


async def run_only_missing_names(
    assets_dir: Path,
    hindi_map: dict[str, str],
    engine: str,
    voice: str,
    gtts_tld: str,
    gtts_delay_s: float,
    piper_model: str | None,
    max_new: int | None,
    max_seconds: int | None,
) -> dict:
    """
    Preserve all existing BRTS clips (arrival/ + approach/ + common/pause.ogg) and
    generate ONLY ONE audio/name/<slug>.ogg clip for each AMTS-only slug that does
    not already have a clip. Shared BRT ∩ AMTS slugs are never duplicated!
    """
    audio_dir = assets_dir / "audio"
    (audio_dir / "name").mkdir(parents=True, exist_ok=True)
    (audio_dir / "common").mkdir(parents=True, exist_ok=True)

    stations = load_routed_stations(assets_dir, agencies=None)
    missing: list[tuple[str, str]] = []
    skipped_brt_reused = 0
    skipped_name_exists = 0

    for slug, eng_name, _ags in stations:
        has_brt = (
            (audio_dir / "arrival" / f"{slug}.ogg").is_file()
            and (audio_dir / "approach" / f"{slug}.ogg").is_file()
        )
        if has_brt:
            skipped_brt_reused += 1
            continue
        if (audio_dir / "name" / f"{slug}.ogg").is_file() and (audio_dir / "name" / f"{slug}.ogg").stat().st_size > 200:
            skipped_name_exists += 1
            continue
        missing.append((slug, eng_name))

    print(
        f"Audio audit: {len(stations)} total unique routed slugs | "
        f"{skipped_brt_reused} reusing existing BRTS clips (0 duplicates) | "
        f"{skipped_name_exists} AMTS name clips already cached | "
        f"{len(missing)} missing AMTS-only name clips to generate",
        flush=True,
    )

    with tempfile.TemporaryDirectory() as tmp:
        tmp_dir = Path(tmp)

        async def synth_one(text: str, dst_ogg: Path) -> None:
            raw_ext = ".wav" if engine == "piper" else ".mp3"
            raw_path = tmp_dir / f"{dst_ogg.stem}_{abs(hash(text))}{raw_ext}"
            if engine == "edge-tts":
                await synth_edge_tts(text, voice, raw_path)
            elif engine == "gtts":
                synth_gtts(text, raw_path, tld=gtts_tld)
                if gtts_delay_s > 0:
                    time.sleep(gtts_delay_s)
            elif engine == "piper":
                if not piper_model:
                    raise ValueError("--piper-model required for piper")
                synth_piper(text, piper_model, raw_path)
            transcode_to_opus(raw_path, dst_ogg, trim_silence=True)

        # Ensure shared common clips exist
        pause_path = audio_dir / "common" / "pause.ogg"
        if not pause_path.is_file() or pause_path.stat().st_size < 100:
            make_silence_ogg(pause_path, PAUSE_SECONDS)

        for key, text in (
            ("amts_arrival", "ए एम टी एस स्टॉप,"),
            ("amts_approach", "नेक्स्ट ए एम टी एस स्टॉप,"),
        ):
            p = audio_dir / "common" / f"{key}.ogg"
            if not p.is_file() or p.stat().st_size < 300:
                await synth_one(text, p)
                print(f"Created shared prefix clip: {p.name} ({text})", flush=True)

        start_ts = time.monotonic()
        generated = 0
        failed: list[tuple[str, str, str]] = []
        limit = len(missing) if max_new is None else min(len(missing), max_new)

        for idx, (slug, eng_name) in enumerate(missing[:limit], start=1):
            if max_seconds is not None and (time.monotonic() - start_ts) >= max_seconds:
                print(f"Reached --max-seconds={max_seconds}; stopping cleanly after {generated} clips.", flush=True)
                break
            spoken = normalize_spoken_name(eng_name, hindi_map)
            dst = audio_dir / "name" / f"{slug}.ogg"
            try:
                await synth_one(spoken, dst)
                generated += 1
            except Exception as err:
                failed.append((slug, eng_name, str(err)))
                print(f"WARNING: skipped {slug} ({eng_name!r}): {err}", file=sys.stderr, flush=True)
                if len(failed) >= 25:
                    print("Too many consecutive/total failures; stopping cleanly so cache is saved.", file=sys.stderr, flush=True)
                    break

            if idx % 50 == 0 or idx == limit:
                elapsed = time.monotonic() - start_ts
                rate = generated / max(0.1, elapsed)
                print(f"Progress: {idx}/{limit} (ok={generated}, failed={len(failed)}, {rate:.2f} clips/s)", flush=True)

    voice_label = f"google-translate-hi-{gtts_tld}" if engine == "gtts" else voice
    manifest = write_manifest(
        audio_dir,
        placeholder=False,
        engine=engine,
        voice=voice_label,
        total_unique_slugs=len(stations),
    )
    print(
        f"Done! Generated={generated}, Failed={len(failed)}, Total size={manifest['total_bytes']/(1024*1024):.2f} MB",
        flush=True,
    )
    return manifest


async def run_full_brts(
    assets_dir: Path,
    hindi_map: dict[str, str],
    engine: str,
    voice: str,
    gtts_tld: str,
    gtts_delay_s: float,
    piper_model: str | None,
) -> dict:
    """Synthesize full Janmarg BRTS arrival + approach clips (for initial setup only)."""
    audio_dir = assets_dir / "audio"
    stations = load_routed_stations(assets_dir, agencies={"brt"})
    with tempfile.TemporaryDirectory() as tmp:
        tmp_dir = Path(tmp)

        async def synth_one(text: str, dst_ogg: Path) -> None:
            raw_ext = ".wav" if engine == "piper" else ".mp3"
            raw_path = tmp_dir / f"{dst_ogg.stem}_{abs(hash(text))}{raw_ext}"
            if engine == "edge-tts":
                await synth_edge_tts(text, voice, raw_path)
            elif engine == "gtts":
                synth_gtts(text, raw_path, tld=gtts_tld)
                if gtts_delay_s > 0:
                    time.sleep(gtts_delay_s)
            elif engine == "piper":
                if not piper_model:
                    raise ValueError("--piper-model required for piper")
                synth_piper(text, piper_model, raw_path)
            transcode_to_opus(raw_path, dst_ogg, trim_silence=True)

        make_silence_ogg(audio_dir / "common" / "pause.ogg", PAUSE_SECONDS)
        for idx, (slug, eng_name, _ags) in enumerate(stations, start=1):
            hi = normalize_spoken_name(eng_name, hindi_map)
            await synth_one(f"जनमार्ग स्टेशन, {hi}", audio_dir / "arrival" / f"{slug}.ogg")
            await synth_one(f"नेक्स्ट जनमार्ग स्टेशन, {hi}", audio_dir / "approach" / f"{slug}.ogg")
            if idx % 20 == 0 or idx == len(stations):
                print(f"Synthesized BRTS {idx}/{len(stations)} ({eng_name})", flush=True)

    voice_label = f"google-translate-hi-{gtts_tld}" if engine == "gtts" else voice
    return write_manifest(
        audio_dir,
        placeholder=False,
        engine=engine,
        voice=voice_label,
        total_unique_slugs=len(stations),
    )


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate deduplicated Hindi Opus 24 kbps mono clips.")
    parser.add_argument("--assets", type=Path, default=DEFAULT_ASSETS)
    parser.add_argument("--hindi-map", type=Path, default=DEFAULT_HINDI_MAP)
    parser.add_argument("--only-missing-names", action="store_true", help="Reuse existing BRTS clips & generate ONLY missing AMTS-only name clips.")
    parser.add_argument("--engine", choices=["gtts", "edge-tts", "piper"], default="gtts")
    parser.add_argument("--gtts-tld", default="co.in")
    parser.add_argument("--gtts-delay", type=float, default=0.08)
    parser.add_argument("--voice", default="hi-IN-SwaraNeural")
    parser.add_argument("--piper-model", default=None)
    parser.add_argument("--max-new", type=int, default=None)
    parser.add_argument("--max-seconds", type=int, default=None)
    args = parser.parse_args()

    with args.hindi_map.open("r", encoding="utf-8") as f:
        hindi_map: dict[str, str] = json.load(f)

    if args.only_missing_names:
        asyncio.run(
            run_only_missing_names(
                args.assets,
                hindi_map,
                args.engine,
                args.voice,
                args.gtts_tld,
                args.gtts_delay,
                args.piper_model,
                args.max_new,
                args.max_seconds,
            )
        )
    else:
        asyncio.run(
            run_full_brts(
                args.assets,
                hindi_map,
                args.engine,
                args.voice,
                args.gtts_tld,
                args.gtts_delay,
                args.piper_model,
            )
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
