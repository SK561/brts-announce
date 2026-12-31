#!/usr/bin/env python3
"""
Generate bundled pre-recorded Hindi Ogg Opus (24 kbps, mono, 48 kHz) audio clips
for BRTS Announce.

Zero device TTS is used at runtime. For each unique station slug, this script builds:
  - audio/approach/<slug>.ogg  : "अगला स्टेशन <name>"   (~200m before stop)
  - audio/arrival/<slug>.ogg   : "स्टेशन <name> आ गया"  (at the stop)
  - audio/name/<slug>.ogg      : "<name>"               (composed for "Abhi Y, agla Z")
And common phrase clips:
  - audio/common/abhi.ogg      : "अभी"
  - audio/common/agla.ogg      : "अगला"
  - audio/common/pause.ogg     : 120ms silence separator

Default voice engine: Google Translate online Hindi voice (gTTS, lang="hi", tld="co.in").
Also supports edge-tts and local Piper Hindi ONNX models.

Usage (Google Translate Hindi online voice):
    pip install gTTS
    python3 tools/generate_audio_clips.py --engine gtts

Usage (edge-tts):
    pip install edge-tts
    python3 tools/generate_audio_clips.py --engine edge-tts --voice hi-IN-SwaraNeural

Offline placeholder mode:
    python3 tools/generate_audio_clips.py --placeholders
"""

from __future__ import annotations

import argparse
import array
import asyncio
import json
import math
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


def encode_pcm_to_opus_pyav(samples: list[int], out_path: Path) -> float:
    """Encode 48kHz mono signed-16 PCM samples into Ogg Opus 24 kbps mono via PyAV."""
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


def make_tone_samples(notes: list[tuple[float, float, float]], gap_s: float = 0.03) -> list[int]:
    """Generate clean, gentle chime PCM samples (48kHz mono s16)."""
    samples: list[int] = []
    gap_n = int(SAMPLE_RATE * gap_s)
    for idx, (freq_hz, dur_s, amp) in enumerate(notes):
        n = int(SAMPLE_RATE * dur_s)
        fade = max(1, min(int(SAMPLE_RATE * 0.015), n // 4))
        for i in range(n):
            env = min(1.0, i / fade, (n - 1 - i) / fade)
            val = amp * env * (
                0.85 * math.sin(2.0 * math.pi * freq_hz * i / SAMPLE_RATE)
                + 0.15 * math.sin(4.0 * math.pi * freq_hz * i / SAMPLE_RATE)
            )
            samples.append(int(max(-32767, min(32767, val * 32767))))
        if idx < len(notes) - 1 and gap_n > 0:
            samples.extend([0] * gap_n)
    return samples


def transcode_to_opus(src_audio: Path, dst_ogg: Path, trim_silence: bool = True) -> float:
    """Transcode any audio file to normalized Ogg Opus 24 kbps mono 48kHz."""
    dst_ogg.parent.mkdir(parents=True, exist_ok=True)
    if shutil.which("ffmpeg"):
        filters = []
        if trim_silence:
            # Trim excess leading/trailing silence so chained phrases sound natural
            filters.append(
                "silenceremove=start_periods=1:start_threshold=-45dB:start_silence=0.04,"
                "areverse,"
                "silenceremove=start_periods=1:start_threshold=-45dB:start_silence=0.06,"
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
        probe = shutil.which("ffprobe")
        if probe:
            out = subprocess.check_output(
                [probe, "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", str(dst_ogg)],
                text=True,
            ).strip()
            return round(float(out), 3) if out else 0.0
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

    communicate = edge_tts.Communicate(text=text, voice=voice, rate=rate)
    await communicate.save(str(out_mp3))


def synth_gtts(text: str, out_mp3: Path, tld: str = "co.in", retries: int = 6) -> None:
    """Synthesize Hindi speech via Google Translate TTS with retry & backoff."""
    from gtts import gTTS

    last_err: Exception | None = None
    for attempt in range(1, retries + 1):
        try:
            gTTS(text=text, lang="hi", tld=tld, slow=False).save(str(out_mp3))
            if out_mp3.exists() and out_mp3.stat().st_size > 200:
                return
            raise RuntimeError("gTTS produced an empty or tiny MP3 file")
        except Exception as err:
            last_err = err
            wait_s = min(30.0, 1.5 * (2 ** (attempt - 1)))
            print(f"  [retry {attempt}/{retries}] gTTS failed for {text!r}: {err} (waiting {wait_s:.1f}s)", file=sys.stderr, flush=True)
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


def load_stations(assets_dir: Path, scope: str) -> list[tuple[str, str]]:
    with (assets_dir / "stops.json").open("r", encoding="utf-8") as f:
        data = json.load(f)
    seen: dict[str, str] = {}
    for s in data["stops"]:
        if scope == "route-stops" and not s.get("in_route", False):
            continue
        slug = s["audio_slug"]
        if slug not in seen:
            seen[slug] = s["name"]
    return sorted(seen.items(), key=lambda x: x[0])


def generate_placeholders(
    stations: list[tuple[str, str]],
    hindi_map: dict[str, str],
    audio_dir: Path,
) -> dict:
    """Generate valid Ogg Opus 24 kbps mono placeholder chimes for offline verification."""
    common_defs = {
        "abhi": make_tone_samples([(523.25, 0.14, 0.22)]),
        "agla": make_tone_samples([(659.25, 0.14, 0.22)]),
        "pause": [0] * int(SAMPLE_RATE * 0.12),
    }
    common_meta = {}
    for key, pcm in common_defs.items():
        path = audio_dir / "common" / f"{key}.ogg"
        dur = encode_pcm_to_opus_pyav(pcm, path)
        common_meta[key] = {"file": f"audio/common/{key}.ogg", "duration_s": dur}

    stations_meta = {}
    total_bytes = sum((audio_dir / "common" / f"{k}.ogg").stat().st_size for k in common_defs)
    for idx, (slug, eng_name) in enumerate(stations):
        base_hz = 440.0 + (idx % 12) * 20.0
        approach_path = audio_dir / "approach" / f"{slug}.ogg"
        arrival_path = audio_dir / "arrival" / f"{slug}.ogg"
        name_path = audio_dir / "name" / f"{slug}.ogg"

        d_app = encode_pcm_to_opus_pyav(
            make_tone_samples([(base_hz, 0.12, 0.22), (base_hz * 1.25, 0.16, 0.24)]),
            approach_path,
        )
        d_arr = encode_pcm_to_opus_pyav(
            make_tone_samples([(base_hz * 1.25, 0.12, 0.24), (base_hz, 0.18, 0.22)]),
            arrival_path,
        )
        d_nam = encode_pcm_to_opus_pyav(
            make_tone_samples([(base_hz * 1.12, 0.12, 0.20)]),
            name_path,
        )
        total_bytes += approach_path.stat().st_size + arrival_path.stat().st_size + name_path.stat().st_size
        stations_meta[slug] = {
            "name": eng_name,
            "hindi": hindi_map.get(eng_name, eng_name),
            "approach": f"audio/approach/{slug}.ogg",
            "arrival": f"audio/arrival/{slug}.ogg",
            "name_clip": f"audio/name/{slug}.ogg",
            "durations_s": {"approach": d_app, "arrival": d_arr, "name": d_nam},
        }

    return {
        "placeholder": True,
        "engine": "placeholder-chime",
        "voice": "PLACEHOLDER_RUN_GENERATE_AUDIO_CLIPS_PY",
        "codec": "opus",
        "container": "ogg",
        "bitrate_bps": BIT_RATE,
        "channels": 1,
        "sample_rate": SAMPLE_RATE,
        "station_count": len(stations_meta),
        "total_bytes": total_bytes,
        "common": common_meta,
        "stations": stations_meta,
    }


def make_silence_ogg(out_path: Path, seconds: float = 0.12) -> float:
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


async def generate_real_voice(
    stations: list[tuple[str, str]],
    hindi_map: dict[str, str],
    audio_dir: Path,
    engine: str,
    voice: str,
    gtts_tld: str,
    gtts_delay_s: float,
    piper_model: str | None,
) -> dict:
    """Synthesize every phrase with a single consistent Hindi voice and encode to Opus 24 kbps mono."""
    common_phrases = {
        "abhi": "अभी",
        "agla": "अगला",
    }
    with tempfile.TemporaryDirectory() as tmp:
        tmp_dir = Path(tmp)

        async def synth_one(text: str, dst_ogg: Path) -> float:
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
                    raise ValueError("--piper-model is required for engine=piper")
                synth_piper(text, piper_model, raw_path)
            else:
                raise ValueError(f"Unknown engine: {engine}")
            return transcode_to_opus(raw_path, dst_ogg, trim_silence=True)

        common_meta = {}
        for key, text in common_phrases.items():
            path = audio_dir / "common" / f"{key}.ogg"
            dur = await synth_one(text, path)
            common_meta[key] = {"file": f"audio/common/{key}.ogg", "text": text, "duration_s": dur}

        pause_path = audio_dir / "common" / "pause.ogg"
        pause_dur = make_silence_ogg(pause_path, 0.12)
        common_meta["pause"] = {"file": "audio/common/pause.ogg", "duration_s": pause_dur}

        stations_meta = {}
        total_bytes = sum((audio_dir / "common" / f"{k}.ogg").stat().st_size for k in common_meta)
        total = len(stations)
        for idx, (slug, eng_name) in enumerate(stations, start=1):
            hi = hindi_map.get(eng_name, eng_name)
            approach_text = f"अगला स्टेशन {hi}"
            arrival_text = f"स्टेशन {hi} आ गया"

            approach_path = audio_dir / "approach" / f"{slug}.ogg"
            arrival_path = audio_dir / "arrival" / f"{slug}.ogg"
            name_path = audio_dir / "name" / f"{slug}.ogg"

            d_app = await synth_one(approach_text, approach_path)
            d_arr = await synth_one(arrival_text, arrival_path)
            d_nam = await synth_one(hi, name_path)

            total_bytes += approach_path.stat().st_size + arrival_path.stat().st_size + name_path.stat().st_size
            stations_meta[slug] = {
                "name": eng_name,
                "hindi": hi,
                "approach": f"audio/approach/{slug}.ogg",
                "arrival": f"audio/arrival/{slug}.ogg",
                "name_clip": f"audio/name/{slug}.ogg",
                "durations_s": {"approach": d_app, "arrival": d_arr, "name": d_nam},
            }
            if idx % 15 == 0 or idx == total:
                print(f"Synthesized {idx}/{total} stations ({eng_name} -> {hi})", flush=True)

    voice_label = {
        "gtts": f"google-translate-hi-{gtts_tld}",
        "edge-tts": voice,
        "piper": piper_model or "piper-hi",
    }[engine]

    return {
        "placeholder": False,
        "engine": engine,
        "voice": voice_label,
        "codec": "opus",
        "container": "ogg",
        "bitrate_bps": BIT_RATE,
        "channels": 1,
        "sample_rate": SAMPLE_RATE,
        "station_count": len(stations_meta),
        "total_bytes": total_bytes,
        "common": common_meta,
        "stations": stations_meta,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate bundled Opus 24 kbps mono Hindi audio clips.")
    parser.add_argument("--assets", type=Path, default=DEFAULT_ASSETS)
    parser.add_argument("--hindi-map", type=Path, default=DEFAULT_HINDI_MAP)
    parser.add_argument("--scope", choices=["route-stops", "all-stops"], default="route-stops")
    parser.add_argument("--engine", choices=["gtts", "edge-tts", "piper"], default="gtts")
    parser.add_argument("--gtts-tld", default="co.in", help="Google Translate TLD (co.in = Indian Hindi).")
    parser.add_argument("--gtts-delay", type=float, default=0.12, help="Delay between gTTS requests in seconds.")
    parser.add_argument("--voice", default="hi-IN-SwaraNeural", help="Consistent Hindi voice (edge-tts).")
    parser.add_argument("--piper-model", default=None, help="Path to Hindi Piper ONNX model.")
    parser.add_argument(
        "--placeholders",
        action="store_true",
        help="Generate valid Ogg Opus 24 kbps mono chime placeholders instead of calling TTS.",
    )
    args = parser.parse_args()

    with args.hindi_map.open("r", encoding="utf-8") as f:
        hindi_map: dict[str, str] = json.load(f)

    stations = load_stations(args.assets, args.scope)
    missing_hindi = [name for _, name in stations if name not in hindi_map]
    if missing_hindi:
        print(f"WARNING: {len(missing_hindi)} stations missing Hindi mapping: {missing_hindi[:10]}", file=sys.stderr)

    audio_dir = args.assets / "audio"
    if args.placeholders:
        manifest = generate_placeholders(stations, hindi_map, audio_dir)
    else:
        manifest = asyncio.run(
            generate_real_voice(
                stations,
                hindi_map,
                audio_dir,
                args.engine,
                args.voice,
                args.gtts_tld,
                args.gtts_delay,
                args.piper_model,
            )
        )

    manifest_path = audio_dir / "manifest.json"
    with manifest_path.open("w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)

    mb = manifest["total_bytes"] / (1024 * 1024)
    print(f"Generated audio for {manifest['station_count']} stations ({mb:.2f} MB) -> {audio_dir}", flush=True)
    print(f"Engine: {manifest['engine']} | Voice: {manifest['voice']} | Placeholder: {manifest['placeholder']}", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
