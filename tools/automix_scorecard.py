#!/usr/bin/env python3
"""Offline objective audio scorecard for BitChord Mix vc103 (Phase 3A).

Evaluates rendered transition pairs (or a single captured WAV / extracted
djmix-reports bundle) against the vc103 release gates:

  1. True Peak (8x oversampled)         <= -0.90 dBTP
  2. Step-Click / Discontinuity Count   == 0 unmusical clicks
  3. Short-Term LUFS Stability (1.0 s)  <  1.8 LU std-dev vs A->B line
  4. Dual Sub-Bass Clash (< 120 Hz)     <  2.5 dB surge vs solo tracks
  5. Song-Arc Respect (exit ratio)      Median >= 0.72 and Min >= 0.62

  7. Anti-Cowardice (suite)             >= 90% beatmatched on beatmatchable
                                         CLUB/FESTIVAL pairs, 0 S5, 0 unbeat-
                                         matched C2, <= 1 last-resort exit
  8. Anti-Mellow-Intro Cliff (suite)    100% of high-energy-out pairs land on
                                         the incoming buildup/groove (0 cliffs)
  9. Audio-Domain Beat Phase Lock       median |lag_ms| <= 12.0 ms across all
                                         beatmatched pairs with deck audio
  6. No-Stutter / Contract Hygiene      0 ROLL/LOOP_ROLL/GATE/snareRoll,
                                         0 unbeatmatched F12,
                                        0 drop-free F1, 0 forbidden FX

Exit code:
  0  all applicable numeric gates PASS
  1  one or more numeric gates FAIL
  2  usage / I/O / input discovery error
"""

from __future__ import annotations

import argparse
import json
import math
import re
import struct
import sys
import tempfile
import wave
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import numpy as np
from scipy import signal

TOOL_VERSION = "1.1.0"

TRUE_PEAK_LIMIT_DBTP = -0.90
CLICK_OUTLIER_RATIO = 12.0
CLICK_MAD_FLOOR = 1e-5
LUFS_STABILITY_LIMIT_LU = 1.8
SUB_SURGE_LIMIT_DB = 2.5
SONG_ARC_MEDIAN_MIN = 0.72
SONG_ARC_MIN_FLOOR = 0.62
# vc103: FESTIVAL maxStretch = 0.12 and F12.json maxTempoGap = 0.12.
# A genuinely beatmatched F12 with stretched knots at 6.52% delta is legal;
# only > 12% tempo gap (or unbeatmatched knots/flags) is a violation.
F12_MAX_TEMPO_DELTA_PCT = 12.0
GATE_EPS = 1e-9

FORBIDDEN_RECIPES = frozenset({"F2", "F7", "F9"})
FORBIDDEN_FX_NAMES = frozenset(
    {"brake", "tapestop", "tape_stop", "tape-stop", "vinylstop", "vinyl_stop", "spinback"}
)
STUTTER_FX_NAMES = frozenset({"roll", "loop_roll", "loop-roll", "stutter"})
DROP_RECIPES = frozenset({"F1", "F11"})
_RECIPE_SUFFIX_RE = re.compile(r"^(?:S\d+|C\d+|F\d+|AUTO(?:-(?:SUBTLE|CLUB|FESTIVAL))?)$", re.IGNORECASE)

# --- vc103 Phase 3A gate constants -------------------------------------------------
# Per-DJ-level tempo reach (percent) from EngineVersion.maxStretch.
LEVEL_MAX_STRETCH_PCT: dict[str, float] = {
    "SUBTLE": 4.0,
    "CLUB": 9.0,
    "FESTIVAL": 12.0,
}
# Maximum distance (seconds) from the track head in which an incoming
# buildup/groove still counts as a legal entry skip.
MAX_ENTRY_SKIP_SEC: dict[str, float] = {
    "SUBTLE": 8.0,
    "CLUB": 16.0,
    "FESTIVAL": 16.0,
}
VALID_LEVELS = frozenset(LEVEL_MAX_STRETCH_PCT)
BEATMATCHABLE_LEVELS = frozenset({"CLUB", "FESTIVAL"})

# Recipes that are *not* beatmatched by construction (vc103 anti-cowardice).
NON_BEATMATCH_RECIPES = frozenset({"S4", "S5", "C2"})
SIMPLE_FADE_RECIPE = "S5"
FILTER_WASH_RECIPE = "C2"
BALLAD_GENRES = frozenset({"BALLAD", "BALLADS", "SLOW", "SLOWJAM"})
GRID_CONF_MIN = 0.40

# Gate 7 hard thresholds.
BEATMATCH_MIN_RATE = 0.90
MAX_LAST_RESORT_COUNT = 1

# Gate 8 energy thresholds.
HIGH_OUT_ENERGY = 0.58
MELLOW_INTRO_ENERGY = 0.45
BUILDUP_ENERGY = 0.60
LANDED_ENTRY_ENERGY = 0.48
INTRO_LOOKAHEAD_BARS = 8

# Gate 9 audio-domain beat phase lock thresholds.
BEAT_LAG_MAX_MS = 12.0
BEAT_PHASE_LOWPASS_HZ = 150.0
BEAT_PHASE_SEARCH_MS = 50.0

# Key names that indicate a stutter/roll FX payload anywhere in plan or script.
_SNARE_ROLL_KEYS = frozenset(
    {"includesnareroll", "snareroll", "snare_roll", "snare-roll", "snarerollamount", "snare-roll-amount"}
)
_GATE_NAME_KEYS = frozenset({"fx", "name", "type", "kind", "effect", "fxtype", "fxname"})
_GATE_LIST_KEYS = frozenset({"activefxnames", "fxtags", "fxnames", "activefx", "enabledfx"})


# ---------------------------------------------------------------------------
# WAV I/O
# ---------------------------------------------------------------------------


def read_wav(path: str | Path) -> tuple[int, np.ndarray]:
    """Read a WAV file into (sample_rate, stereo float64 array of shape (N, 2)).

    Supports PCM16, PCM24, PCM32, IEEE float32, and WAVE_FORMAT_EXTENSIBLE.
    Mono inputs are duplicated to 2 channels.
    """
    p = Path(path)
    blob = p.read_bytes()
    if len(blob) < 12 or blob[:4] != b"RIFF" or blob[8:12] != b"WAVE":
        raise ValueError(f"Not a valid WAVE file: {p}")

    fmt_chunk: bytes | None = None
    data_off: int | None = None
    data_size: int | None = None
    off = 12
    while off + 8 <= len(blob):
        chunk_id = blob[off : off + 4]
        chunk_size = struct.unpack_from("<I", blob, off + 4)[0]
        chunk_start = off + 8
        if chunk_start + chunk_size > len(blob):
            raise ValueError(f"Truncated RIFF chunk in {p}")
        if chunk_id == b"fmt ":
            fmt_chunk = blob[chunk_start : chunk_start + chunk_size]
        elif chunk_id == b"data":
            data_off = chunk_start
            data_size = chunk_size
        off = chunk_start + chunk_size + (chunk_size & 1)

    if fmt_chunk is None or len(fmt_chunk) < 16 or data_off is None or data_size is None:
        raise ValueError(f"Missing fmt/data chunk in {p}")

    audio_format, channels, sample_rate, _, _, bits = struct.unpack_from("<HHIIHH", fmt_chunk, 0)
    if audio_format == 0xFFFE:
        if len(fmt_chunk) < 40:
            raise ValueError(f"Short WAVE_FORMAT_EXTENSIBLE header in {p}")
        valid_bits = struct.unpack_from("<H", fmt_chunk, 18)[0]
        audio_format = struct.unpack_from("<H", fmt_chunk, 24)[0]
        if valid_bits:
            bits = valid_bits

    if channels < 1:
        raise ValueError(f"Invalid channel count {channels} in {p}")

    bytes_per_sample = bits // 8
    block_align = channels * bytes_per_sample
    if bits not in (16, 24, 32) or block_align == 0 or data_size % block_align != 0:
        raise ValueError(f"Unsupported WAV encoding fmt={audio_format} bits={bits} in {p}")

    raw = memoryview(blob)[data_off : data_off + data_size]
    if audio_format == 1 and bits == 16:
        samples = np.frombuffer(raw, dtype="<i2").astype(np.float64) / 32768.0
    elif audio_format == 1 and bits == 24:
        b = np.frombuffer(raw, dtype=np.uint8).reshape(-1, 3)
        vals = (b[:, 0].astype(np.int32)) | (b[:, 1].astype(np.int32) << 8) | (b[:, 2].astype(np.int32) << 16)
        vals = np.where(vals >= 0x800000, vals - 0x1000000, vals)
        samples = vals.astype(np.float64) / 8388608.0
    elif audio_format == 1 and bits == 32:
        samples = np.frombuffer(raw, dtype="<i4").astype(np.float64) / 2147483648.0
    elif audio_format == 3 and bits == 32:
        samples = np.frombuffer(raw, dtype="<f4").astype(np.float64)
    else:
        raise ValueError(f"Unsupported WAV format={audio_format}, bits={bits} in {p}")

    frames = samples.reshape(-1, channels)
    if channels == 1:
        stereo = np.repeat(frames, 2, axis=1)
    else:
        stereo = frames[:, :2].copy()
    return int(sample_rate), stereo


def write_wav_pcm16(path: str | Path, stereo: np.ndarray, sr: int = 48_000) -> None:
    """Helper to write stereo PCM16 WAV (primarily for tests/fixtures)."""
    arr = np.asarray(stereo, dtype=np.float64)
    if arr.ndim == 1:
        arr = np.stack([arr, arr], axis=1)
    clipped = np.clip(arr[:, :2], -1.0, 1.0)
    pcm = np.round(clipped * 32767.0).astype("<i2")
    with wave.open(str(path), "wb") as w:
        w.setnchannels(2)
        w.setsampwidth(2)
        w.setframerate(int(sr))
        w.writeframes(pcm.tobytes())


# ---------------------------------------------------------------------------
# Metadata & Pair Discovery
# ---------------------------------------------------------------------------


@dataclass
class PairSpec:
    pair_id: str
    wav_path: Path
    plan_path: Path | None = None
    script_path: Path | None = None
    analysis_out_path: Path | None = None
    analysis_in_path: Path | None = None
    analysis_summary_path: Path | None = None
    meta_path: Path | None = None
    solo_out_path: Path | None = None
    solo_in_path: Path | None = None
    deck_a_overlap_path: Path | None = None
    deck_b_overlap_path: Path | None = None


def _read_json_optional(path: Path | None) -> dict[str, Any]:
    if path is None or not path.is_file():
        return {}
    data = json.loads(path.read_text(encoding="utf-8"))
    return data if isinstance(data, dict) else {}


def _resolve_meta_entry(wav_name: str, meta_obj: dict[str, Any]) -> dict[str, Any]:
    if not meta_obj:
        return {}
    for key in ("files", "items", "pairs", "entries"):
        sub = meta_obj.get(key)
        if isinstance(sub, dict) and isinstance(sub.get(wav_name), dict):
            return sub[wav_name]
        if isinstance(sub, list):
            for item in sub:
                if isinstance(item, dict) and item.get("file") == wav_name:
                    return item
    if isinstance(meta_obj.get(wav_name), dict):
        return meta_obj[wav_name]
    return meta_obj


def _first_existing(*candidates: Path | None) -> Path | None:
    for c in candidates:
        if c is not None and c.is_file():
            return c
    return None


def _split_stem_pair(stem: str) -> str | None:
    if "_" not in stem:
        return None
    prefix, suffix = stem.rsplit("_", 1)
    if prefix and _RECIPE_SUFFIX_RE.match(suffix):
        return prefix
    return None


def _build_pair_spec_for_wav(
    wav_path: Path,
    *,
    pair_id: str | None = None,
    plan_path: Path | None = None,
    script_path: Path | None = None,
    analysis_out_path: Path | None = None,
    analysis_in_path: Path | None = None,
    meta_path: Path | None = None,
    solo_out_path: Path | None = None,
    solo_in_path: Path | None = None,
    deck_a_overlap_path: Path | None = None,
    deck_b_overlap_path: Path | None = None,
) -> PairSpec:
    parent = wav_path.parent
    stem = wav_path.stem
    pair_prefix = _split_stem_pair(stem)
    jvm_dir = parent / "jvm-pipeline"

    plan = plan_path or _first_existing(
        parent / f"{stem}.plan.json",
        parent / "plan.json",
        jvm_dir / f"{stem}.plan.json" if jvm_dir.is_dir() else None,
    )
    script = script_path or _first_existing(
        parent / f"{stem}.script.json",
        parent / "script.json",
        jvm_dir / f"{stem}.script.json" if jvm_dir.is_dir() else None,
    )
    a_out = analysis_out_path or _first_existing(
        parent / f"{stem}.analysis_out.json",
        parent / "analysis_out.json",
        parent / f"{pair_prefix}_out.analysis.json" if pair_prefix else None,
        jvm_dir / f"{pair_prefix}_out.analysis.json" if pair_prefix and jvm_dir.is_dir() else None,
        jvm_dir / f"{stem}_out.analysis.json" if jvm_dir.is_dir() else None,
    )
    a_in = analysis_in_path or _first_existing(
        parent / f"{stem}.analysis_in.json",
        parent / "analysis_in.json",
        parent / f"{pair_prefix}_in.analysis.json" if pair_prefix else None,
        jvm_dir / f"{pair_prefix}_in.analysis.json" if pair_prefix and jvm_dir.is_dir() else None,
        jvm_dir / f"{stem}_in.analysis.json" if jvm_dir.is_dir() else None,
    )
    summary = _first_existing(
        parent / f"{stem}.analysis_summary.json",
        parent / "analysis_summary.json",
    )
    meta = meta_path or _first_existing(
        parent / f"{stem}.meta.json",
        parent / "meta.json",
        jvm_dir / f"{stem}.meta.json" if jvm_dir.is_dir() else None,
    )
    solo_out = solo_out_path or _first_existing(
        parent / f"{stem}.solo_out.wav",
        parent / "solo_out.wav",
    )
    solo_in = solo_in_path or _first_existing(
        parent / f"{stem}.solo_in.wav",
        parent / "solo_in.wav",
    )
    # vc103 Gate 9: stretched deck overlap clips used for audio-domain beat
    # phase lock. These are already-locked overlap windows (0-based).
    deck_a = deck_a_overlap_path or _first_existing(
        parent / "deck_a_overlap.wav",
        parent / f"{stem}.deck_a_overlap.wav",
        jvm_dir / "deck_a_overlap.wav" if jvm_dir.is_dir() else None,
    )
    deck_b = deck_b_overlap_path or _first_existing(
        parent / "deck_b_overlap.wav",
        parent / f"{stem}.deck_b_overlap.wav",
        jvm_dir / "deck_b_overlap.wav" if jvm_dir.is_dir() else None,
    )
    return PairSpec(
        pair_id=pair_id or (parent.name if wav_path.name == "mix_capture.wav" else stem),
        wav_path=wav_path,
        plan_path=plan,
        script_path=script,
        analysis_out_path=a_out,
        analysis_in_path=a_in,
        analysis_summary_path=summary,
        meta_path=meta,
        solo_out_path=solo_out,
        solo_in_path=solo_in,
        deck_a_overlap_path=deck_a,
        deck_b_overlap_path=deck_b,
    )


def _is_ignored_wav(p: Path) -> bool:
    name = p.name.lower()
    if name in {"solo_out.wav", "solo_in.wav"}:
        return True
    if name.endswith((".solo_out.wav", ".solo_in.wav")):
        return True
    if name in {"deck_a_overlap.wav", "deck_b_overlap.wav"}:
        return True
    if name.endswith((".deck_a_overlap.wav", ".deck_b_overlap.wav")):
        return True
    return False


def _pick_subdir_wav(subdir: Path) -> Path | None:
    preferred = [
        subdir / f"{subdir.name}.wav",
        subdir / "mix_capture.wav",
        subdir / "mix.wav",
    ]
    found = _first_existing(*preferred)
    if found is not None:
        return found
    wavs = sorted(p for p in subdir.iterdir() if p.is_file() and p.suffix.lower() == ".wav" and not _is_ignored_wav(p))
    return wavs[0] if wavs else None


def discover_pairs(directory: Path) -> list[PairSpec]:
    """Discover transition pairs in an extracted bundle, subdir layout, or flat layout."""
    if not directory.is_dir():
        raise FileNotFoundError(f"Directory does not exist: {directory}")

    # Extracted djmix-reports bundle (mix_capture.wav or plan/script beside a wav)
    capture_wav = directory / "mix_capture.wav"
    if capture_wav.is_file():
        return [_build_pair_spec_for_wav(capture_wav, pair_id=directory.name)]

    has_bundle_markers = any(
        (directory / name).is_file()
        for name in ("plan.json", "script.json", "manifest.json", "analysis_summary.json")
    )
    direct_wavs = sorted(
        p for p in directory.iterdir() if p.is_file() and p.suffix.lower() == ".wav" and not _is_ignored_wav(p)
    )
    if has_bundle_markers and len(direct_wavs) == 1:
        return [_build_pair_spec_for_wav(direct_wavs[0], pair_id=directory.name)]

    pairs: list[PairSpec] = []
    seen_wavs: set[Path] = set()

    # Subdirectories containing rendered pair clips
    for child in sorted(directory.iterdir()):
        if not child.is_dir() or child.name.startswith(".") or child.name in {"jvm-pipeline", "canonical-export"}:
            continue
        wav = _pick_subdir_wav(child)
        if wav is not None:
            resolved = wav.resolve()
            if resolved not in seen_wavs:
                seen_wavs.add(resolved)
                pairs.append(_build_pair_spec_for_wav(wav, pair_id=child.name))

    # Flat WAV files in directory
    for wav in direct_wavs:
        resolved = wav.resolve()
        if resolved not in seen_wavs:
            seen_wavs.add(resolved)
            pairs.append(_build_pair_spec_for_wav(wav, pair_id=wav.stem))

    return pairs


# ---------------------------------------------------------------------------
# Metric 1: True Peak (8x oversampled)
# ---------------------------------------------------------------------------


def compute_true_peak_dbtp(audio: np.ndarray) -> float:
    """8x oversampled true peak via scipy.signal.resample_poly in dBTP."""
    if audio.size == 0:
        return float("-inf")
    if not np.all(np.isfinite(audio)):
        raise ValueError("Audio contains NaN or Inf samples")
    upsampled = signal.resample_poly(audio, 8, 1, axis=0)
    peak = float(np.max(np.abs(upsampled)))
    if peak <= 0.0:
        return float("-inf")
    return 20.0 * math.log10(peak)


# ---------------------------------------------------------------------------
# Metric 2: Step-Click / Discontinuity Count
# ---------------------------------------------------------------------------


def _collect_seam_times_sec(
    script: dict[str, Any],
    meta: dict[str, Any],
    plan: dict[str, Any],
    duration_sec: float,
) -> tuple[list[float], float, float]:
    """Extract overlap [start, end] and explicit swap/release/loop seam timestamps."""
    start_sec: float | None = None
    end_sec: float | None = None
    swap_sec: float | None = None
    seams: list[float] = []

    meta_offset_sec = 0.0
    if meta:
        ts0 = meta.get("transitionStartSec") if meta.get("transitionStartSec") is not None else meta.get("overlapStartSec")
        ts1 = meta.get("transitionEndSec") if meta.get("transitionEndSec") is not None else meta.get("overlapEndSec")
        if isinstance(ts0, (int, float)) and isinstance(ts1, (int, float)) and 0.0 <= ts0 < ts1 <= duration_sec + 0.05:
            start_sec = float(ts0)
            end_sec = min(float(ts1), duration_sec)
            seams.extend([start_sec, end_sec])
        sw = meta.get("swapSec")
        if isinstance(sw, (int, float)) and 0.0 <= sw <= duration_sec:
            swap_sec = float(sw)
            seams.append(swap_sec)
        rel_m = meta.get("releaseSec")
        if isinstance(rel_m, (int, float)) and 0.0 <= rel_m <= duration_sec:
            seams.append(float(rel_m))

    geom = script.get("renderGeometry") if isinstance(script.get("renderGeometry"), dict) else {}
    if start_sec is None or end_sec is None:
        g_in = geom.get("incomingStartMixSec")
        g_end = geom.get("handoverMixSec")
        if isinstance(g_in, (int, float)) and isinstance(g_end, (int, float)) and 0.0 <= g_in < g_end <= duration_sec + 0.05:
            start_sec = float(g_in)
            end_sec = min(float(g_end), duration_sec)
    else:
        g_in = geom.get("incomingStartMixSec")
        if isinstance(g_in, (int, float)) and g_in < start_sec:
            meta_offset_sec = start_sec - float(g_in)

    if isinstance(geom.get("incomingStartMixSec"), (int, float)):
        seams.append(float(geom["incomingStartMixSec"]) + meta_offset_sec)
    if isinstance(geom.get("handoverMixSec"), (int, float)):
        seams.append(float(geom["handoverMixSec"]) + meta_offset_sec)

    sr_script = float(script.get("sampleRateHz") or 48_000)
    for deck_key in ("out", "inbound"):
        deck = geom.get(deck_key)
        if not isinstance(deck, dict):
            continue
        rel_frame = deck.get("releaseAtFrame")
        if isinstance(rel_frame, (int, float)) and sr_script > 0:
            seams.append(float(rel_frame) / sr_script + meta_offset_sec)
        stop_sec = deck.get("stopAtMixSec")
        if isinstance(stop_sec, (int, float)):
            seams.append(float(stop_sec) + meta_offset_sec)

    if swap_sec is None and plan:
        exit_ms = plan.get("frozenExitMs")
        swap_ms = plan.get("swapDownbeatMs")
        if isinstance(exit_ms, (int, float)) and isinstance(swap_ms, (int, float)):
            rel_swap = (float(swap_ms) - float(exit_ms)) / 1000.0
            if start_sec is not None:
                cand = start_sec + rel_swap if start_sec > 0.0 else rel_swap
            else:
                cand = rel_swap
            if 0.0 <= cand <= duration_sec:
                swap_sec = cand
                seams.append(cand)

    if start_sec is None or end_sec is None:
        start_sec = 0.0
        end_sec = duration_sec

    valid_seams = sorted({round(s, 6) for s in seams if 0.0 <= s <= duration_sec})
    return valid_seams, start_sec, end_sec


def detect_step_clicks(
    audio: np.ndarray,
    sr: int,
    *,
    seam_times_sec: list[float] | None = None,
    window_start_sec: float | None = None,
    window_end_sec: float | None = None,
) -> dict[str, Any]:
    """Detect unmusical 1-sample step clicks / discontinuities above 8 kHz.

    Uses a 4th-order Butterworth HPF at 8 kHz, first-difference magnitude,
    local 50 ms MAD sigma (floored at 1e-5), outlier ratio > 12.0, and an
    immediate +/-1 ms flanking isolation check so real hi-hats/snares pass
    cleanly while isolated step clicks at block/swap/release seams are caught.
    """
    if audio.shape[0] < 64 or sr <= 16_000:
        return {"count": 0, "clicks": [], "maxOutlierRatio": 0.0}

    cutoff = min(8000.0, 0.45 * sr)
    sos = signal.butter(4, cutoff / (sr / 2.0), btype="highpass", output="sos")
    hp = signal.sosfilt(sos, audio, axis=0)
    diff = np.abs(np.diff(hp, axis=0))
    raw_diff = np.abs(np.diff(audio, axis=0))
    n = diff.shape[0]

    # 50 ms block MAD sigma with floor 1e-5 so silence does not false-trigger.
    win = max(256, int(0.05 * sr))
    n_blocks = (n + win - 1) // win
    pad_len = n_blocks * win - n
    padded = np.pad(diff, ((0, pad_len), (0, 0)), mode="edge")
    blocks = padded.reshape(n_blocks, win, diff.shape[1])
    med_b = np.median(blocks, axis=1)
    mad_b = np.median(np.abs(blocks - med_b[:, None, :]), axis=1)
    sig_b = np.maximum(1.4826 * mad_b, CLICK_MAD_FLOOR)
    sigma_arr = np.repeat(sig_b, win, axis=0)[:n]

    ratio = diff / sigma_arr
    warmup = max(32, int(0.002 * sr))
    lo_idx = warmup
    hi_idx = n
    if window_start_sec is not None and window_end_sec is not None and window_end_sec > window_start_sec:
        lo_idx = max(warmup, int(math.floor(window_start_sec * sr)))
        hi_idx = min(n, int(math.ceil(window_end_sec * sr)))

    if hi_idx <= lo_idx:
        return {"count": 0, "clicks": [], "maxOutlierRatio": 0.0}

    max_per_sample = np.max(ratio, axis=1)
    cand_rel = np.flatnonzero(max_per_sample[lo_idx:hi_idx] > CLICK_OUTLIER_RATIO)
    cand_idx = cand_rel + lo_idx

    pad_pre = max(16, int(0.001 * sr))
    pad_post = max(32, int(0.002 * sr))
    excl = 5  # exclude Butterworth 4th-order ring-down (+/-4 samples)
    min_sep = max(16, int(0.01 * sr))
    seam_samples = [int(round(t * sr)) for t in (seam_times_sec or [])]
    seam_tol = max(16, int(0.025 * sr))

    clicks: list[dict[str, Any]] = []
    non_seam_transients: list[dict[str, Any]] = []
    max_confirmed_ratio = 0.0

    for k_raw in cand_idx:
        k = int(k_raw)
        ch = int(np.argmax(ratio[k]))
        val = float(diff[k, ch])
        # Must be a local peak within +/-4 samples
        pk_lo, pk_hi = max(0, k - 4), min(n, k + 5)
        if val < float(np.max(diff[pk_lo:pk_hi, ch])):
            continue

        pre = diff[max(0, k - pad_pre) : max(0, k - excl), ch]
        post = diff[min(n, k + excl + 1) : min(n, k + pad_post + 1), ch]
        flank_all = np.concatenate([pre, post])
        if flank_all.size == 0:
            continue
        flank_p90 = float(np.percentile(flank_all, 90))
        pre_p90 = float(np.percentile(pre, 90)) if pre.size else flank_p90
        post_p90 = float(np.percentile(post, 90)) if post.size else flank_p90

        iso_all = val / max(flank_p90, CLICK_MAD_FLOOR)
        iso_pre = val / max(pre_p90, CLICK_MAD_FLOOR)
        iso_post = val / max(post_p90, CLICK_MAD_FLOOR)

        # Distinguish true 1-sample step discontinuities from smooth multi-sample
        # musical transients (e.g. hi-hats/phonk kicks) whose adjacent raw slopes
        # have comparable magnitude.
        raw_peak = float(np.max(raw_diff[max(0, k - 2) : min(n, k + 3), ch]))
        raw_k = int(max(0, k - 2) + int(np.argmax(raw_diff[max(0, k - 2) : min(n, k + 3), ch])))
        raw_nbrs = [
            float(raw_diff[j, ch])
            for j in (raw_k - 2, raw_k - 1, raw_k + 1, raw_k + 2)
            if 0 <= j < n
        ]
        raw_nbr_max = max(raw_nbrs) if raw_nbrs else 0.0
        raw_step_sharp = raw_peak > 2.2 * max(raw_nbr_max, 0.002)

        is_isolated_step = raw_step_sharp and (
            (iso_all > 5.0 and iso_post > 2.5 and val > 0.005)
            or (iso_pre > 50.0 and iso_post > 2.5 and val > 0.015)
        )
        if is_isolated_step:
            # Tag seam proximity (64-sample block seam covers 64/128/256/512/1024)
            mod64 = min(k % 64, 64 - (k % 64), (k + 1) % 64, 64 - ((k + 1) % 64))
            near_block_seam = bool(mod64 <= 2)
            near_script_seam = bool(any(abs(k - s) <= seam_tol for s in seam_samples))
            r_val = float(ratio[k, ch])
            event = {
                "sample": int(k),
                "timeSec": round(k / sr, 4),
                "channel": ch,
                "outlierRatio": round(r_val, 2),
                "isolationRatio": round(iso_all, 2),
                "diffAmplitude": round(val, 5),
                "nearBlockSeam": near_block_seam,
                "nearScriptSeam": near_script_seam,
            }
            if near_block_seam or near_script_seam:
                if clicks and (k - clicks[-1]["sample"]) < min_sep:
                    continue
                max_confirmed_ratio = max(max_confirmed_ratio, r_val)
                clicks.append(event)
            else:
                if non_seam_transients and (k - non_seam_transients[-1]["sample"]) < min_sep:
                    continue
                non_seam_transients.append(event)

    return {
        "count": len(clicks),
        "clicks": clicks,
        "nonSeamTransients": non_seam_transients,
        "maxOutlierRatio": round(max_confirmed_ratio, 2),
    }


# ---------------------------------------------------------------------------
# Metric 3: Short-Term LUFS Stability (ITU-R BS.1770-4 K-Weighting)
# ---------------------------------------------------------------------------


def bs1770_k_weighting_sos(sr: float) -> np.ndarray:
    """Exact ITU-R BS.1770-4 2-stage K-weighting biquads via bilinear transform."""
    f0_shelf = 1681.974450955533
    g_db = 3.999843853973347
    q_shelf = 0.7071752369554196
    k = math.tan(math.pi * f0_shelf / sr)
    vh = 10.0 ** (g_db / 20.0)
    vb = vh ** 0.4996667741545416
    a0 = 1.0 + k / q_shelf + k * k
    shelf = [
        (vh + vb * k / q_shelf + k * k) / a0,
        2.0 * (k * k - vh) / a0,
        (vh - vb * k / q_shelf + k * k) / a0,
        1.0,
        2.0 * (k * k - 1.0) / a0,
        (1.0 - k / q_shelf + k * k) / a0,
    ]

    f0_rlb = 38.13547087602444
    q_rlb = 0.5003270373238773
    k2 = math.tan(math.pi * f0_rlb / sr)
    a0_2 = 1.0 + k2 / q_rlb + k2 * k2
    rlb = [
        1.0,
        -2.0,
        1.0,
        1.0,
        2.0 * (k2 * k2 - 1.0) / a0_2,
        (1.0 - k2 / q_rlb + k2 * k2) / a0_2,
    ]
    return np.array([shelf, rlb], dtype=np.float64)


def compute_lufs_stability(
    audio: np.ndarray,
    sr: int,
    overlap_start_sec: float | None,
    overlap_end_sec: float | None,
) -> dict[str, Any]:
    """Compute 1.0 s sliding (100 ms hop) K-weighted LUFS std-dev vs A->B line."""
    duration_sec = audio.shape[0] / sr
    if audio.shape[0] == 0:
        return {
            "stdLu": float("inf"),
            "meanA": None,
            "meanB": None,
            "activeWindows": 0,
            "pass": False,
        }

    sos = bs1770_k_weighting_sos(float(sr))
    kw = signal.sosfilt(sos, audio, axis=0)
    # Summed stereo K-weighted instantaneous power (G_L = G_R = 1.0)
    inst_power = kw[:, 0] ** 2 + kw[:, 1] ** 2

    has_overlap = (
        overlap_start_sec is not None
        and overlap_end_sec is not None
        and overlap_end_sec > overlap_start_sec
    )
    if has_overlap:
        eval_lo_sec = max(0.0, float(overlap_start_sec) - 5.0)
        eval_hi_sec = min(duration_sec, float(overlap_end_sec) + 5.0)
    else:
        eval_lo_sec = 0.0
        eval_hi_sec = duration_sec

    lo_sample = int(round(eval_lo_sec * sr))
    hi_sample = min(len(inst_power), int(round(eval_hi_sec * sr)))
    win = min(max(1, int(round(1.0 * sr))), max(1, hi_sample - lo_sample))
    hop = max(1, int(round(0.1 * sr)))

    if hi_sample - lo_sample < win:
        return {
            "stdLu": float("inf"),
            "meanA": None,
            "meanB": None,
            "activeWindows": 0,
            "pass": False,
        }

    # Prefix sum for O(N) exact 1.0 s window mean power
    csum = np.concatenate(([0.0], np.cumsum(inst_power[lo_sample:hi_sample], dtype=np.float64)))
    starts = np.arange(0, (hi_sample - lo_sample) - win + 1, hop)
    mean_powers = (csum[starts + win] - csum[starts]) / float(win)

    lufs_vals = np.where(
        mean_powers > 1e-12,
        -0.691 + 10.0 * np.log10(np.maximum(mean_powers, 1e-12)),
        -120.0,
    )
    win_start_sec = eval_lo_sec + starts / sr
    win_end_sec = win_start_sec + win / sr
    win_center_sec = 0.5 * (win_start_sec + win_end_sec)

    active = lufs_vals > -60.0
    if not np.any(active):
        return {
            "stdLu": float("inf"),
            "meanA": None,
            "meanB": None,
            "activeWindows": 0,
            "pass": False,
        }

    act_centers = win_center_sec[active]
    act_starts = win_start_sec[active]
    act_ends = win_end_sec[active]
    act_lufs = lufs_vals[active]

    if has_overlap:
        o_start = float(overlap_start_sec)
        o_end = float(overlap_end_sec)
        # Prefer windows strictly inside [start - 5s, start] and [end, end + 5s]
        pre_mask = act_ends <= o_start + 1e-6
        if not np.any(pre_mask):
            pre_mask = act_centers < o_start
        post_mask = act_starts >= o_end - 1e-6
        if not np.any(post_mask):
            post_mask = act_centers > o_end

        mean_a = float(np.mean(act_lufs[pre_mask])) if np.any(pre_mask) else float(np.mean(act_lufs[: min(3, len(act_lufs))]))
        mean_b = float(np.mean(act_lufs[post_mask])) if np.any(post_mask) else float(np.mean(act_lufs[-min(3, len(act_lufs)) :]))
    else:
        o_start = float(act_centers[0])
        o_end = float(act_centers[-1])
        mean_a = float(np.mean(act_lufs[: min(3, len(act_lufs))]))
        mean_b = float(np.mean(act_lufs[-min(3, len(act_lufs)) :]))

    span = max(o_end - o_start, 1e-9)
    alpha = np.clip((act_centers - o_start) / span, 0.0, 1.0)
    expected = mean_a + (mean_b - mean_a) * alpha
    diff = act_lufs - expected
    std_lu = float(np.std(diff))
    max_abs_dev_lu = float(np.max(np.abs(diff)))

    return {
        "stdLu": round(std_lu, 4),
        "maxAbsDevLu": round(max_abs_dev_lu, 4),
        "meanA": round(mean_a, 3),
        "meanB": round(mean_b, 3),
        "activeWindows": int(act_lufs.size),
        "pass": bool(std_lu < LUFS_STABILITY_LIMIT_LU),
    }


# ---------------------------------------------------------------------------
# Metric 4: Dual Sub-Bass Clash (< 120 Hz)
# ---------------------------------------------------------------------------


def _sub_frame_rms_db(sub_stereo: np.ndarray, sr: int, frame_sec: float = 0.25) -> np.ndarray:
    """Short-frame RMS in dBFS for a low-pass filtered stereo signal."""
    n = sub_stereo.shape[0]
    if n == 0:
        return np.empty(0, dtype=np.float64)
    win = min(max(1, int(round(frame_sec * sr))), n)
    hop = max(1, win // 2)
    sq = 0.5 * (sub_stereo[:, 0] ** 2 + sub_stereo[:, 1] ** 2)
    csum = np.concatenate(([0.0], np.cumsum(sq, dtype=np.float64)))
    starts = np.arange(0, n - win + 1, hop)
    if starts.size == 0:
        starts = np.array([0], dtype=np.int64)
    means = (csum[starts + win] - csum[starts]) / float(win)
    rms = np.sqrt(np.maximum(means, 0.0))
    return np.where(rms > 1e-12, 20.0 * np.log10(np.maximum(rms, 1e-12)), -120.0)


def compute_sub_bass_clash(
    audio: np.ndarray,
    sr: int,
    overlap_start_sec: float | None,
    overlap_end_sec: float | None,
    *,
    solo_out_audio: np.ndarray | None = None,
    solo_out_sr: int | None = None,
    solo_in_audio: np.ndarray | None = None,
    solo_in_sr: int | None = None,
) -> dict[str, Any]:
    """Compute < 120 Hz sub-bass surge in dB during overlap vs solo references."""
    if audio.shape[0] == 0:
        return {
            "subSurgeDb": None,
            "overlapMeanSubDb": None,
            "overlapP95SubDb": None,
            "soloRefSubDb": None,
            "soloASubP95Db": None,
            "soloBSubP95Db": None,
            "applicable": False,
            "pass": True,
        }

    sos = signal.butter(4, min(120.0, 0.45 * sr) / (sr / 2.0), btype="lowpass", output="sos")
    sub_mix = signal.sosfilt(sos, audio, axis=0)
    dur = audio.shape[0] / sr

    if overlap_start_sec is not None and overlap_end_sec is not None and overlap_end_sec > overlap_start_sec:
        o_start = max(0.0, float(overlap_start_sec))
        o_end = min(dur, float(overlap_end_sec))
    else:
        o_start = dur * 0.3
        o_end = dur * 0.7

    i_start = int(round(o_start * sr))
    i_end = int(round(o_end * sr))
    overlap_sub = sub_mix[i_start:i_end]
    overlap_db = _sub_frame_rms_db(overlap_sub, sr)
    if overlap_db.size == 0:
        return {
            "subSurgeDb": None,
            "overlapMeanSubDb": None,
            "overlapP95SubDb": None,
            "soloRefSubDb": None,
            "soloASubP95Db": None,
            "soloBSubP95Db": None,
            "applicable": False,
            "pass": True,
        }

    overlap_p95 = float(np.percentile(overlap_db, 95))
    overlap_mean = float(np.mean(overlap_db))

    solo_a_p95: float | None = None
    solo_b_p95: float | None = None

    if solo_out_audio is not None and solo_out_audio.shape[0] > 0:
        sr_a = solo_out_sr or sr
        sos_a = signal.butter(4, min(120.0, 0.45 * sr_a) / (sr_a / 2.0), btype="lowpass", output="sos")
        sub_a = signal.sosfilt(sos_a, solo_out_audio, axis=0)
        db_a = _sub_frame_rms_db(sub_a, sr_a)
        if db_a.size:
            solo_a_p95 = float(np.percentile(db_a, 95))
    else:
        pre_lo = int(round(max(0.0, o_start - 5.0) * sr))
        if i_start - pre_lo >= max(1, int(0.25 * sr)):
            db_a = _sub_frame_rms_db(sub_mix[pre_lo:i_start], sr)
            if db_a.size:
                solo_a_p95 = float(np.percentile(db_a, 95))

    if solo_in_audio is not None and solo_in_audio.shape[0] > 0:
        sr_b = solo_in_sr or sr
        sos_b = signal.butter(4, min(120.0, 0.45 * sr_b) / (sr_b / 2.0), btype="lowpass", output="sos")
        sub_b = signal.sosfilt(sos_b, solo_in_audio, axis=0)
        db_b = _sub_frame_rms_db(sub_b, sr_b)
        if db_b.size:
            solo_b_p95 = float(np.percentile(db_b, 95))
    else:
        post_hi = int(round(min(dur, o_end + 5.0) * sr))
        if post_hi - i_end >= max(1, int(0.25 * sr)):
            db_b = _sub_frame_rms_db(sub_mix[i_end:post_hi], sr)
            if db_b.size:
                solo_b_p95 = float(np.percentile(db_b, 95))

    refs = [v for v in (solo_a_p95, solo_b_p95) if v is not None]
    if not refs:
        return {
            "subSurgeDb": None,
            "overlapMeanSubDb": round(overlap_mean, 3),
            "overlapP95SubDb": round(overlap_p95, 3),
            "soloRefSubDb": None,
            "soloASubP95Db": None,
            "soloBSubP95Db": None,
            "applicable": False,
            "pass": True,
        }

    solo_ref = max(refs)
    if solo_ref < -60.0 and overlap_p95 < -60.0:
        surge = 0.0
    else:
        surge = overlap_p95 - solo_ref

    return {
        "subSurgeDb": round(surge, 3),
        "overlapMeanSubDb": round(overlap_mean, 3),
        "overlapP95SubDb": round(overlap_p95, 3),
        "soloRefSubDb": round(solo_ref, 3),
        "soloASubP95Db": round(solo_a_p95, 3) if solo_a_p95 is not None else None,
        "soloBSubP95Db": round(solo_b_p95, 3) if solo_b_p95 is not None else None,
        "applicable": True,
        "pass": bool(surge < SUB_SURGE_LIMIT_DB),
    }


# ---------------------------------------------------------------------------
# Metric 5: Song-Arc Respect
# ---------------------------------------------------------------------------


def compute_song_arc(
    plan: dict[str, Any],
    analysis_out: dict[str, Any],
    analysis_summary: dict[str, Any],
    meta: dict[str, Any],
) -> dict[str, Any]:
    """Compute exit_ratio = frozenExitMs / audibleEndMs when metadata is present."""
    frozen_exit_ms = plan.get("frozenExitMs")
    if frozen_exit_ms is None and isinstance(meta.get("exitSec"), (int, float)):
        frozen_exit_ms = float(meta["exitSec"]) * 1000.0

    audible_end_ms: float | None = None
    for candidate in (
        analysis_out.get("audibleEndMs"),
        analysis_out.get("durationMs"),
        (analysis_summary.get("out") or {}).get("audibleEndMs") if isinstance(analysis_summary.get("out"), dict) else None,
        (analysis_summary.get("out") or {}).get("durationMs") if isinstance(analysis_summary.get("out"), dict) else None,
        meta.get("audibleEndMs"),
        meta.get("outAudibleEndMs"),
        meta.get("outDurationMs"),
        float(meta["outDurationSec"]) * 1000.0 if isinstance(meta.get("outDurationSec"), (int, float)) else None,
    ):
        if isinstance(candidate, (int, float)) and candidate > 0:
            audible_end_ms = float(candidate)
            break

    if not isinstance(frozen_exit_ms, (int, float)) or audible_end_ms is None or audible_end_ms <= 0:
        return {
            "exitRatio": None,
            "frozenExitMs": frozen_exit_ms,
            "audibleEndMs": audible_end_ms,
            "applicable": False,
        }

    ratio = float(frozen_exit_ms) / audible_end_ms
    return {
        "exitRatio": round(ratio, 4),
        "frozenExitMs": float(frozen_exit_ms),
        "audibleEndMs": audible_end_ms,
        "applicable": True,
    }


# ---------------------------------------------------------------------------
# Metric 6: No-Stutter / Contract Hygiene
# ---------------------------------------------------------------------------


def _tempo_delta_pct(out_bpm: float, in_bpm: float) -> float:
    """Octave-folded BPM percentage delta matching PlannerInput.tempoDeltaPct."""
    if out_bpm <= 1.0 or in_bpm <= 1.0:
        return 0.0
    fold = min((1.0, 2.0, 0.5), key=lambda f: abs(math.log((in_bpm / f) / out_bpm)))
    folded_in = in_bpm / fold
    return abs(folded_in / out_bpm - 1.0) * 100.0


def _aligned_fold(out_bpm: float, in_bpm: float) -> float:
    if out_bpm <= 0.0 or in_bpm <= 0.0:
        return 1.0
    return min((1.0, 2.0, 0.5), key=lambda f: abs(math.log((in_bpm / f) / out_bpm)))


def _scan_stutter_and_gate_fx(obj: Any, violations: list[str], path: str = "") -> None:
    """Recursively flag ANY GATE FX or positive snare-roll amount in plan/script.

    vc103 hardens Gate 6: a rendered transition must contain zero GATE FX and
    zero ``includeSnareRoll > 0`` (the 1/16th gate chopper and 1/32nd snare
    stutter that still stuttered in vc102), regardless of where they appear in
    the rendered script or plan.
    """
    if isinstance(obj, dict):
        for key, value in obj.items():
            key_l = str(key).lower()
            sub = f"{path}.{key}" if path else str(key)
            if key_l in _SNARE_ROLL_KEYS and isinstance(value, (int, float)) and not isinstance(value, bool):
                if float(value) > 0.0:
                    violations.append(f"snare_roll_positive:{sub}={float(value):g}")
            if key_l == "gate" and isinstance(value, dict):
                if value.get("enabled") is True or value.get("active") is True:
                    violations.append(f"gate_fx_enabled:{sub}")
            if key_l in _GATE_LIST_KEYS and isinstance(value, (list, tuple)):
                for idx, entry in enumerate(value):
                    if str(entry).strip().lower() == "gate":
                        violations.append(f"gate_fx_tag:{sub}[{idx}]")
            if key_l in _GATE_NAME_KEYS and isinstance(value, str) and value.strip().lower() == "gate":
                violations.append(f"gate_fx_tag:{sub}")
            _scan_stutter_and_gate_fx(value, violations, sub)
    elif isinstance(obj, (list, tuple)):
        for idx, entry in enumerate(obj):
            if isinstance(entry, str) and entry.strip().lower() == "gate":
                violations.append(f"gate_fx_tag:{path}[{idx}]")
            _scan_stutter_and_gate_fx(entry, violations, f"{path}[{idx}]")


def evaluate_contract_hygiene(
    plan: dict[str, Any],
    script: dict[str, Any],
    analysis_out: dict[str, Any],
    analysis_in: dict[str, Any],
    meta: dict[str, Any],
) -> dict[str, Any]:
    """Inspect plan, script, analyses, and meta for stutter, contract, and FX violations."""
    violations: list[str] = []

    recipe_id = str(
        plan.get("recipeId") or script.get("recipeId") or meta.get("recipeId") or ""
    ).strip().upper()

    fx_params = script.get("fxParams") if isinstance(script.get("fxParams"), dict) else {}

    # 1. ROLL / LOOP_ROLL / Gate stutter checks
    for roll_key in ("roll", "loopRoll", "loop_roll", "loop-roll"):
        roll = fx_params.get(roll_key)
        if isinstance(roll, dict) and roll.get("enabled") is True:
            violations.append(f"{roll_key}_enabled")

    gate = fx_params.get("gate")
    if isinstance(gate, dict) and gate.get("enabled") is True:
        if gate.get("isStutter") is True or gate.get("stutter") is True:
            violations.append("gate_stutter_enabled")

    for tag_source in (
        plan.get("fxTags"),
        meta.get("fxTags"),
        meta.get("activeFxNames"),
        script.get("activeFxNames"),
    ):
        if isinstance(tag_source, (list, tuple)):
            for raw_tag in tag_source:
                tag = str(raw_tag).strip().lower()
                if tag in STUTTER_FX_NAMES:
                    violations.append(f"stutter_fx_tag:{tag}")
                if tag in FORBIDDEN_FX_NAMES:
                    violations.append(f"forbidden_fx_tag:{tag}")

    # 2. Forbidden FX checks (BRAKE / TAPE_STOP / SPINBACK)
    if recipe_id in FORBIDDEN_RECIPES:
        violations.append(f"forbidden_recipe:{recipe_id}")

    for fx_key, label in (
        ("brake", "brake"),
        ("tapeStop", "tape_stop"),
        ("tape_stop", "tape_stop"),
        ("spinback", "spinback"),
    ):
        fx_obj = fx_params.get(fx_key)
        if isinstance(fx_obj, dict) and fx_obj.get("enabled") is True:
            violations.append(f"forbidden_fx:{label}")

    envelopes = script.get("envelopes")
    if isinstance(envelopes, list):
        for env in envelopes:
            if isinstance(env, dict):
                kind = env.get("kind")
                if kind == 18 or str(kind).upper() == "BRAKE":
                    violations.append("forbidden_fx_envelope:BRAKE")

    # 3. Unbeatmatched F12 check
    if recipe_id == "F12":
        out_bpm = analysis_out.get("bpm") or meta.get("bpmOut")
        in_bpm = analysis_in.get("bpm") or meta.get("bpmIn")
        explicit_delta = plan.get("tempoDeltaPct")
        if explicit_delta is None:
            explicit_delta = meta.get("tempoDeltaPct")
        if explicit_delta is None and isinstance(plan.get("recipeParams"), dict):
            explicit_delta = plan["recipeParams"].get("tempoDeltaPct")

        delta_pct: float | None = None
        if isinstance(explicit_delta, (int, float)):
            delta_pct = float(explicit_delta)
        elif isinstance(out_bpm, (int, float)) and isinstance(in_bpm, (int, float)) and out_bpm > 0 and in_bpm > 0:
            delta_pct = _tempo_delta_pct(float(out_bpm), float(in_bpm))

        if delta_pct is not None and delta_pct > F12_MAX_TEMPO_DELTA_PCT:
            violations.append(f"unbeatmatched_f12:tempoDeltaPct={delta_pct:.2f}")

        if plan.get("beatmatched") is False or meta.get("beatmatched") is False or script.get("beatmatched") is False:
            violations.append("unbeatmatched_f12:beatmatched=false")

        # Verify inbound renderGeometry knots are beatmatched (not native 1.0x when BPM differs)
        geom = script.get("renderGeometry") if isinstance(script.get("renderGeometry"), dict) else {}
        inbound = geom.get("inbound") if isinstance(geom.get("inbound"), dict) else {}
        k_frames = inbound.get("knotFrames")
        k_pos = inbound.get("knotPositions")
        if (
            isinstance(k_frames, list)
            and isinstance(k_pos, list)
            and len(k_frames) >= 2
            and len(k_frames) == len(k_pos)
            and isinstance(out_bpm, (int, float))
            and isinstance(in_bpm, (int, float))
            and float(out_bpm) > 1.0
            and float(in_bpm) > 1.0
        ):
            df = float(k_frames[-1]) - float(k_frames[0])
            dp = float(k_pos[-1]) - float(k_pos[0])
            if df > 0:
                actual_rate = dp / df
                fold = _aligned_fold(float(out_bpm), float(in_bpm))
                expected_rate = (float(out_bpm) * fold) / float(in_bpm)
                if delta_pct is not None and delta_pct > 0.5 and abs(actual_rate - 1.0) < 0.002:
                    violations.append("unbeatmatched_f12:native_rate_knots")
                elif abs(actual_rate - expected_rate) / max(expected_rate, 1e-6) > 0.03:
                    violations.append(
                        f"unbeatmatched_f12:knot_rate={actual_rate:.4f}!=expected={expected_rate:.4f}"
                    )

    # 4. Drop-free F1 / F11 check
    if recipe_id in DROP_RECIPES:
        drops = (analysis_in.get("structure") or {}).get("drops") if isinstance(analysis_in.get("structure"), dict) else None
        has_drops = isinstance(drops, list) and len(drops) > 0
        drop_win = script.get("dropWindowMs")
        has_drop_window = (
            isinstance(drop_win, dict)
            and isinstance(drop_win.get("startMs"), (int, float))
            and isinstance(drop_win.get("endMs"), (int, float))
            and float(drop_win["endMs"]) > float(drop_win["startMs"])
        )
        meta_drop = meta.get("dropWindow") or meta.get("dropWindowSec") or meta.get("dropWindowMs")
        has_meta_drop = bool(meta_drop)
        if not (has_drops or has_drop_window or has_meta_drop):
            violations.append(f"drop_free_{recipe_id.lower()}")

    # 5. vc103 hardening: ANY GATE FX or includeSnareRoll > 0 in the rendered
    #    transition script or plan (0 ROLL, 0 LOOP_ROLL, 0 GATE, 0 snareRoll).
    _scan_stutter_and_gate_fx(plan, violations, "plan")
    _scan_stutter_and_gate_fx(script, violations, "script")

    deduped = list(dict.fromkeys(violations))
    return {
        "recipeId": recipe_id or None,
        "violations": deduped,
        "violationCount": len(deduped),
        "pass": len(deduped) == 0,
    }


# ---------------------------------------------------------------------------
# vc103 Gate 7/8/9 support: metadata extraction & gate evaluators
# ---------------------------------------------------------------------------


def _as_number(*values: Any) -> float | None:
    for value in values:
        if value is None or isinstance(value, bool):
            continue
        if isinstance(value, (int, float)) and math.isfinite(float(value)):
            return float(value)
    return None


def _as_bool(*values: Any) -> bool | None:
    for value in values:
        if isinstance(value, bool):
            return value
    return None


def _as_text(*values: Any) -> str | None:
    for value in values:
        if isinstance(value, str) and value.strip():
            return value.strip()
    return None


def _script_has_beatmatch_lock(
    script: dict[str, Any],
    plan: dict[str, Any],
    meta: dict[str, Any],
    out_bpm: float | None,
    in_bpm: float | None,
) -> bool:
    """True when the render script/plan declares an active beatmatch rate/grid lock."""
    for source in (script, plan, meta):
        for key in (
            "beatmatchActive", "beatmatchEnabled", "beatmatchLock", "beatmatchRateActive",
            "gridLock", "gridLockActive", "rateLock", "timeStretchActive", "beatGridLocked",
        ):
            if _as_bool(source.get(key)) is True:
                return True

    fx = script.get("fxParams") if isinstance(script.get("fxParams"), dict) else {}
    for key in ("beatmatch", "gridLock", "timeStretch", "beatmatchRate"):
        payload = fx.get(key)
        if isinstance(payload, dict) and payload.get("enabled") is True:
            return True

    geom = script.get("renderGeometry") if isinstance(script.get("renderGeometry"), dict) else {}
    inbound = geom.get("inbound") if isinstance(geom.get("inbound"), dict) else {}
    frames, positions = inbound.get("knotFrames"), inbound.get("knotPositions")
    if isinstance(frames, list) and isinstance(positions, list) and len(frames) >= 2 and len(frames) == len(positions):
        try:
            df = float(frames[-1]) - float(frames[0])
            dp = float(positions[-1]) - float(positions[0])
            if df > 0.0 and abs(dp / df - 1.0) >= 0.002:
                return True
        except (TypeError, ValueError, ZeroDivisionError):
            pass
    return False


def collect_pair_context(
    plan: dict[str, Any],
    script: dict[str, Any],
    meta: dict[str, Any],
    analysis_out: dict[str, Any],
    analysis_in: dict[str, Any],
    analysis_summary: dict[str, Any],
    recipe_id: str | None,
) -> dict[str, Any]:
    """Extract all vc103 STOP-RULE fields from a pair's sidecar metadata."""
    summary_out = analysis_summary.get("out") if isinstance(analysis_summary.get("out"), dict) else {}
    summary_in = analysis_summary.get("in") if isinstance(analysis_summary.get("in"), dict) else {}
    recipe_params = plan.get("recipeParams") if isinstance(plan.get("recipeParams"), dict) else {}

    level = (_as_text(plan.get("djLevel"), script.get("djLevel"), meta.get("djLevel"), plan.get("level"), meta.get("level")) or "").upper()
    if level not in VALID_LEVELS:
        level = ""

    out_bpm = _as_number(analysis_out.get("bpm"), meta.get("bpmOut"), meta.get("outBpm"))
    in_bpm = _as_number(analysis_in.get("bpm"), meta.get("bpmIn"), meta.get("inBpm"))
    delta_pct = _as_number(
        plan.get("tempoDeltaPct"), meta.get("tempoDeltaPct"), recipe_params.get("tempoDeltaPct")
    )
    if delta_pct is None and out_bpm is not None and in_bpm is not None:
        delta_pct = _tempo_delta_pct(out_bpm, in_bpm)

    grid_conf = _as_number(
        plan.get("gridConfidence"), plan.get("gridConf"), meta.get("gridConfidence"),
        meta.get("gridConf"), analysis_out.get("gridConfidence"),
    )
    genre = (_as_text(meta.get("genre"), meta.get("outGenre"), plan.get("outGenre"), analysis_out.get("genre")) or "").upper()
    musical_key = _as_text(
        meta.get("musicalKey"), meta.get("key"), meta.get("keyCompat"),
        analysis_out.get("key"), summary_out.get("key"),
    )

    explicit_bm = _as_bool(
        plan.get("beatmatched"), plan.get("beatMatched"), meta.get("beatmatched"),
        meta.get("beatMatched"), script.get("beatmatched"), script.get("beatMatched"),
    )
    requires_bm = _as_bool(plan.get("requiresBeatMatch"), meta.get("requiresBeatMatch")) is True
    rate_lock = _script_has_beatmatch_lock(script, plan, meta, out_bpm, in_bpm)
    if explicit_bm is not None:
        beatmatched = explicit_bm
    elif recipe_id in NON_BEATMATCH_RECIPES:
        beatmatched = False
    else:
        beatmatched = bool(requires_bm or rate_lock)

    last_resort = _as_bool(
        plan.get("isLastResort"), plan.get("lastResort"), meta.get("isLastResort"),
        meta.get("lastResort"), script.get("isLastResort"),
    ) is True

    max_stretch = LEVEL_MAX_STRETCH_PCT.get(level)
    beatmatchable = bool(
        level in BEATMATCHABLE_LEVELS
        and genre not in BALLAD_GENRES
        and grid_conf is not None and grid_conf >= GRID_CONF_MIN - GATE_EPS
        and delta_pct is not None and max_stretch is not None
        and delta_pct <= max_stretch + GATE_EPS
    )

    entry_ms = _as_number(plan.get("frozenEntryMs"), meta.get("entryMs"), meta.get("entryAnchorMs"))
    entry_sec = _as_number(meta.get("entrySec"), plan.get("entrySec"))
    if entry_sec is None and entry_ms is not None:
        entry_sec = entry_ms / 1000.0

    bar_ms = _as_number(plan.get("barDurationMs"), meta.get("barMs"), meta.get("barDurationMs"))
    intro_start_sec = _as_number(meta.get("introStartSec"), analysis_in.get("introStartSec"))
    intro_start_ms = _as_number(meta.get("introStartMs"), analysis_in.get("introStartMs"))
    if intro_start_sec is None and intro_start_ms is not None:
        intro_start_sec = intro_start_ms / 1000.0
    if intro_start_sec is None:
        intro_start_sec = 0.0

    buildup_start_sec = _as_number(meta.get("buildupStartSec"), analysis_in.get("buildupStartSec"))
    buildup_start_ms = _as_number(meta.get("buildupStartMs"), analysis_in.get("buildupStartMs"))
    if buildup_start_sec is None and buildup_start_ms is not None:
        buildup_start_sec = buildup_start_ms / 1000.0

    max_entry_skip_sec = _as_number(meta.get("maxEntrySkipSec"), plan.get("maxEntrySkipSec"))
    if max_entry_skip_sec is None:
        max_entry_skip_sec = MAX_ENTRY_SKIP_SEC.get(level, 16.0)

    out_energy = _as_number(
        meta.get("outEnergy"), meta.get("exitEnergy"), analysis_out.get("exitEnergy"),
        analysis_out.get("meanEnergyExit"), summary_out.get("meanEnergy"),
    )
    intro_energy = _as_number(
        analysis_in.get("introEnergy"), meta.get("introEnergy"), meta.get("introMeanEnergy"),
        summary_in.get("introEnergy"),
    )
    buildup_energy = _as_number(
        analysis_in.get("buildupEnergy"), analysis_in.get("grooveEnergy"),
        meta.get("buildupEnergy"), meta.get("grooveEnergy"), meta.get("nextHighEnergy"),
    )
    entry_energy = _as_number(
        meta.get("entryEnergy"), plan.get("entryEnergy"), analysis_in.get("entryEnergy"),
        meta.get("landingEnergy"),
    )
    landed_explicit = _as_bool(
        meta.get("landedOnBuildup"), plan.get("landedOnBuildup"),
        meta.get("entryIsBuildup"), script.get("landedOnBuildup"),
    )

    return {
        "mode": level or None,
        "deltaBpmPct": round(delta_pct, 3) if delta_pct is not None else None,
        "key": musical_key,
        "gridConf": grid_conf,
        "genre": genre or None,
        "recipeId": recipe_id,
        "beatmatched": beatmatched,
        "lastResort": last_resort,
        "beatmatchable": beatmatchable,
        "rateLock": rate_lock,
        "entrySec": round(entry_sec, 3) if entry_sec is not None else None,
        "outEnergy": out_energy,
        "inEnergy": entry_energy,
        "introEnergy": intro_energy,
        "buildupEnergy": buildup_energy,
        "introStartSec": intro_start_sec,
        "barMs": bar_ms,
        "buildupStartSec": buildup_start_sec,
        "maxEntrySkipSec": max_entry_skip_sec,
        "landedExplicit": landed_explicit,
    }


def evaluate_mellow_intro_cliff(ctx: dict[str, Any]) -> dict[str, Any]:
    """Gate 8 per-pair evaluation of the anti-mellow-intro cliff rule."""
    result: dict[str, Any] = {
        "applicable": False, "cliff": False, "landedOnBuildup": None,
        "outEnergy": ctx["outEnergy"], "introEnergy": ctx["introEnergy"],
        "buildupEnergy": ctx["buildupEnergy"], "entryEnergy": ctx["inEnergy"],
    }
    out_energy, intro_energy, buildup_energy = ctx["outEnergy"], ctx["introEnergy"], ctx["buildupEnergy"]
    if out_energy is None or intro_energy is None or buildup_energy is None:
        return result

    within_skip = True
    buildup_start = ctx["buildupStartSec"]
    if buildup_start is not None:
        within_skip = (buildup_start - ctx["introStartSec"]) <= ctx["maxEntrySkipSec"] + GATE_EPS
    needs_landing = bool(
        out_energy >= HIGH_OUT_ENERGY - GATE_EPS
        and intro_energy < MELLOW_INTRO_ENERGY - GATE_EPS
        and buildup_energy >= BUILDUP_ENERGY - GATE_EPS
        and within_skip
    )
    if not needs_landing:
        return result

    landed = False
    explicit = ctx["landedExplicit"]
    if explicit is not None:
        landed = explicit
    else:
        entry_energy = ctx["inEnergy"]
        if entry_energy is not None and entry_energy >= LANDED_ENTRY_ENERGY - GATE_EPS:
            landed = True
        entry_sec = ctx["entrySec"]
        if not landed and entry_sec is not None:
            if buildup_start is not None and entry_sec >= buildup_start - 0.05:
                landed = True
            else:
                intro_end_sec = ctx["introStartSec"] + INTRO_LOOKAHEAD_BARS * (ctx["barMs"] or 2000.0) / 1000.0
                if entry_sec > intro_end_sec + GATE_EPS:
                    landed = True

    result.update({"applicable": True, "cliff": not landed, "landedOnBuildup": landed})
    return result


def _phase_envelope(mono: np.ndarray, sr: int, lowpass_hz: float) -> np.ndarray | None:
    """<150 Hz percussive onset envelope with slow trend removed."""
    nyq = sr / 2.0
    low_cut = min(lowpass_hz, 0.45 * nyq)
    sos_lp = signal.butter(4, low_cut / nyq, btype="lowpass", output="sos")
    low = signal.sosfilt(sos_lp, mono)
    try:
        analytic = np.abs(signal.hilbert(low))
    except (ValueError, np.linalg.LinAlgError):
        analytic = np.abs(low)
    hp_cut = min(0.8, 0.2 * low_cut)
    sos_hp = signal.butter(2, hp_cut / nyq, btype="highpass", output="sos")
    env = signal.sosfilt(sos_hp, analytic)
    return np.maximum(env, 0.0)


def compute_beat_phase_lag_ms(
    deck_a: np.ndarray,
    deck_a_sr: int,
    deck_b: np.ndarray,
    deck_b_sr: int,
    *,
    window_start_sec: float | None = None,
    window_end_sec: float | None = None,
    bpm: float | None = None,
    lowpass_hz: float = BEAT_PHASE_LOWPASS_HZ,
    search_ms: float = BEAT_PHASE_SEARCH_MS,
) -> float | None:
    """Cross-correlate <150 Hz percussive onset envelopes of two decks.

    Returns the lag of Deck B relative to Deck A in milliseconds (positive =
    B's kicks arrive later). Aligned kicks return ~0.0 ms.
    """
    a = np.asarray(deck_a, dtype=np.float64)
    b = np.asarray(deck_b, dtype=np.float64)
    if a.ndim == 1:
        a = np.stack([a, a], axis=1)
    if b.ndim == 1:
        b = np.stack([b, b], axis=1)
    sr = int(deck_a_sr)
    if sr <= 16_000 or b.shape[0] < 32 or a.shape[0] < 32:
        return None

    if int(deck_b_sr) != sr:
        try:
            from fractions import Fraction

            ratio = Fraction(int(deck_b_sr), sr).limit_denominator(10_000)
            resampled = signal.resample_poly(b, ratio.numerator, ratio.denominator, axis=0)
            b = resampled[: int(round(a.shape[0] * ratio.numerator / ratio.denominator))]
        except (ValueError, ZeroDivisionError):
            resampled = signal.resample(b, a.shape[0], axis=0)
            b = np.asarray(resampled, dtype=np.float64)
    if b.shape[0] < 32:
        return None

    mono_a = 0.5 * (a[:, 0] + a[:, 1])
    mono_b = 0.5 * (b[:, 0] + b[:, 1])
    common = min(mono_a.size, mono_b.size)
    start, end = 0, common
    if window_start_sec is not None and window_end_sec is not None and window_end_sec > window_start_sec:
        ws = int(round(float(window_start_sec) * sr))
        we = int(round(float(window_end_sec) * sr))
        if we > 0 and ws < common:
            cand_s, cand_e = max(0, ws), min(common, we)
            if cand_e - cand_s >= int(0.5 * sr):
                start, end = cand_s, cand_e
    mono_a, mono_b = mono_a[start:end], mono_b[start:end]
    n = min(mono_a.size, mono_b.size)
    if n < int(0.5 * sr):
        return None
    mono_a, mono_b = mono_a[:n], mono_b[:n]

    env_a = _phase_envelope(mono_a, sr, lowpass_hz)
    env_b = _phase_envelope(mono_b, sr, lowpass_hz)
    if env_a is None or env_b is None:
        return None
    a0 = env_a - float(np.mean(env_a))
    b0 = env_b - float(np.mean(env_b))
    norm_a, norm_b = float(np.linalg.norm(a0)), float(np.linalg.norm(b0))
    if norm_a < 1e-12 or norm_b < 1e-12:
        return None

    half_beat_ms = 60000.0 / (2.0 * float(bpm)) if bpm is not None and float(bpm) > 0.0 else float(search_ms)
    limit_ms = min(float(search_ms), half_beat_ms)
    max_lag = int(round(limit_ms * sr / 1000.0))
    max_lag = max(1, min(max_lag, n // 4))

    # conv[m] == sum_k a0[k] * b0[k + (n - 1 - m)]
    conv = signal.fftconvolve(a0, b0[::-1], mode="full")

    def prefix(x: np.ndarray) -> np.ndarray:
        return np.concatenate(([0.0], np.cumsum(x, dtype=np.float64)))

    sa, sb = prefix(a0), prefix(b0)
    sa2, sb2 = prefix(a0 * a0), prefix(b0 * b0)
    best_lag, best_corr = 0, -float("inf")
    for lag in range(-max_lag, max_lag + 1):
        if lag >= 0:
            i0, i1, j0, j1 = 0, n - lag, lag, n
        else:
            i0, i1, j0, j1 = -lag, n, 0, n + lag
        count = i1 - i0
        if count < int(0.25 * sr):
            continue
        sum_a = sa[i1] - sa[i0]
        sum_b = sb[j1] - sb[j0]
        sum_a2 = sa2[i1] - sa2[i0]
        sum_b2 = sb2[j1] - sb2[j0]
        var_a = sum_a2 - sum_a * sum_a / count
        var_b = sum_b2 - sum_b * sum_b / count
        if var_a <= 0.0 or var_b <= 0.0:
            continue
        cov = conv[(n - 1) - lag] - sum_a * sum_b / count
        corr = cov / math.sqrt(var_a * var_b)
        if corr > best_corr:
            best_corr, best_lag = corr, lag

    if best_corr == -float("inf"):
        return None
    return round(float(best_lag) / sr * 1000.0, 3)


def evaluate_anti_cowardice(results: list[dict[str, Any]]) -> dict[str, Any]:
    """Suite-level Gate 7: no S5 / unbeatmatched C2 / last-resort cowardice."""
    candidates = [r for r in results if r["pairContext"]["beatmatchable"]]
    if not candidates:
        return {
            "pass": True, "applicable": False, "gate": ">= 90% beatmatched; 0 S5; 0 unbeatmatched C2; <= 1 lastResort",
            "pairCount": 0, "beatmatchedRate": None, "s5Count": 0, "unbeatmatchedC2Count": 0, "lastResortCount": 0,
        }
    matched = sum(1 for r in candidates if r["pairContext"]["beatmatched"])
    rate = matched / len(candidates)
    s5 = [r["pairId"] for r in candidates if r["recipeId"] == SIMPLE_FADE_RECIPE]
    unbeat_c2 = [
        r["pairId"] for r in candidates
        if r["recipeId"] == FILTER_WASH_RECIPE and not r["pairContext"]["beatmatched"]
    ]
    last_resort = [r["pairId"] for r in candidates if r["pairContext"]["lastResort"]]
    passed = bool(
        rate >= BEATMATCH_MIN_RATE - GATE_EPS
        and not s5
        and not unbeat_c2
        and len(last_resort) <= MAX_LAST_RESORT_COUNT
    )
    return {
        "pass": passed, "applicable": True,
        "gate": ">= 90% beatmatched; 0 S5; 0 unbeatmatched C2; <= 1 lastResort",
        "pairCount": len(candidates), "beatmatchedRate": round(rate, 4),
        "s5Count": len(s5), "unbeatmatchedC2Count": len(unbeat_c2), "lastResortCount": len(last_resort),
        "s5Pairs": s5, "unbeatmatchedC2Pairs": unbeat_c2, "lastResortPairs": last_resort,
    }


def evaluate_anti_mellow_intro_cliff(results: list[dict[str, Any]]) -> dict[str, Any]:
    """Suite-level Gate 8: 100% buildup/groove landings, zero mellow-intro cliffs."""
    candidates = [r for r in results if r["mellowIntroCliff"]["applicable"]]
    if not candidates:
        return {
            "pass": True, "applicable": False,
            "gate": "100% buildup/groove landing (0 mellow-intro cliffs)",
            "pairCount": 0, "cliffCount": 0, "landedCount": 0,
        }
    cliffs = [r["pairId"] for r in candidates if r["mellowIntroCliff"]["cliff"]]
    landed = sum(1 for r in candidates if r["mellowIntroCliff"]["landedOnBuildup"])
    return {
        "pass": len(cliffs) == 0, "applicable": True,
        "gate": "100% buildup/groove landing (0 mellow-intro cliffs)",
        "pairCount": len(candidates), "cliffCount": len(cliffs), "landedCount": landed,
        "cliffPairs": cliffs,
    }


def evaluate_beat_phase_lock(results: list[dict[str, Any]]) -> dict[str, Any]:
    """Suite-level Gate 9: median |beat_lag_ms| <= 12.0 ms on beatmatched renders."""
    lags = [
        (r["pairId"], float(r["metrics"]["beatLagMs"]))
        for r in results
        if r["pairContext"]["beatmatched"] and r["metrics"]["beatLagMs"] is not None
    ]
    if not lags:
        return {
            "pass": True, "applicable": False, "gate": "median |lag| <= 12.0 ms",
            "pairCount": 0, "medianAbsLagMs": None,
        }
    abs_lags = [abs(v) for _, v in lags]
    median_abs = float(np.median(abs_lags))
    return {
        "pass": bool(median_abs <= BEAT_LAG_MAX_MS + GATE_EPS), "applicable": True,
        "gate": "median |lag| <= 12.0 ms", "pairCount": len(lags),
        "medianAbsLagMs": round(median_abs, 3),
        "perPairLagMs": {pair_id: lag for pair_id, lag in lags},
    }


# ---------------------------------------------------------------------------
# Pair Evaluation & Aggregation
# ---------------------------------------------------------------------------


def evaluate_pair(pair: PairSpec) -> dict[str, Any]:
    """Load audio + sidecar metadata and compute all vc103 metrics for one pair."""
    sr, audio = read_wav(pair.wav_path)
    duration_sec = audio.shape[0] / sr

    plan = _read_json_optional(pair.plan_path)
    script = _read_json_optional(pair.script_path)
    analysis_out = _read_json_optional(pair.analysis_out_path)
    analysis_in = _read_json_optional(pair.analysis_in_path)
    analysis_summary = _read_json_optional(pair.analysis_summary_path)
    raw_meta = _read_json_optional(pair.meta_path)
    meta = _resolve_meta_entry(pair.wav_path.name, raw_meta)

    recipe_id = str(
        plan.get("recipeId") or script.get("recipeId") or meta.get("recipeId") or ""
    ).strip().upper() or None
    ctx = collect_pair_context(plan, script, meta, analysis_out, analysis_in, analysis_summary, recipe_id)
    cliff_res = evaluate_mellow_intro_cliff(ctx)

    solo_out_sr, solo_out_audio = (None, None)
    if pair.solo_out_path is not None and pair.solo_out_path.is_file():
        solo_out_sr, solo_out_audio = read_wav(pair.solo_out_path)

    solo_in_sr, solo_in_audio = (None, None)
    if pair.solo_in_path is not None and pair.solo_in_path.is_file():
        solo_in_sr, solo_in_audio = read_wav(pair.solo_in_path)

    seams, overlap_start, overlap_end = _collect_seam_times_sec(script, meta, plan, duration_sec)
    has_explicit_overlap = bool(
        (isinstance(meta.get("transitionStartSec"), (int, float)) and isinstance(meta.get("transitionEndSec"), (int, float)))
        or (
            isinstance(script.get("renderGeometry"), dict)
            and isinstance(script["renderGeometry"].get("incomingStartMixSec"), (int, float))
            and isinstance(script["renderGeometry"].get("handoverMixSec"), (int, float))
        )
    )
    o_start_opt = overlap_start if has_explicit_overlap else None
    o_end_opt = overlap_end if has_explicit_overlap else None

    # 9. Audio-domain beat phase lock (only on beatmatched renders that ship
    #    stretched deck audio). Prefer explicit overlap clips, then solos.
    beat_lag_ms: float | None = None
    if ctx["beatmatched"]:
        phase_a_path = pair.deck_a_overlap_path
        phase_b_path = pair.deck_b_overlap_path
        phase_a_sr = phase_b_sr = None
        phase_a_audio = phase_b_audio = None
        if phase_a_path is not None and phase_a_path.is_file():
            phase_a_sr, phase_a_audio = read_wav(phase_a_path)
        if phase_b_path is not None and phase_b_path.is_file():
            phase_b_sr, phase_b_audio = read_wav(phase_b_path)
        if phase_a_audio is None and solo_out_audio is not None:
            phase_a_sr, phase_a_audio = solo_out_sr, solo_out_audio
        if phase_b_audio is None and solo_in_audio is not None:
            phase_b_sr, phase_b_audio = solo_in_sr, solo_in_audio
        if phase_a_audio is not None and phase_b_audio is not None:
            use_window = not (pair.deck_a_overlap_path is not None and pair.deck_b_overlap_path is not None)
            bpm_hint = _as_number(analysis_out.get("bpm"), meta.get("bpmOut"))
            try:
                beat_lag_ms = compute_beat_phase_lag_ms(
                    phase_a_audio, int(phase_a_sr), phase_b_audio, int(phase_b_sr),
                    window_start_sec=o_start_opt if use_window else None,
                    window_end_sec=o_end_opt if use_window else None,
                    bpm=bpm_hint,
                )
            except (ValueError, OverflowError, np.linalg.LinAlgError):
                beat_lag_ms = None

    # 1. True Peak (8x oversampled)
    try:
        tp_db = compute_true_peak_dbtp(audio)
        tp_pass = bool(math.isfinite(tp_db) and tp_db <= TRUE_PEAK_LIMIT_DBTP + GATE_EPS) if tp_db != float("-inf") else True
        tp_val: float | None = None if tp_db == float("-inf") else round(tp_db, 3)
        tp_err = None
    except ValueError as exc:
        tp_pass = False
        tp_val = None
        tp_err = str(exc)

    # 2. Step-Click / Discontinuity Count
    click_res = detect_step_clicks(
        audio,
        sr,
        seam_times_sec=seams,
        window_start_sec=o_start_opt,
        window_end_sec=o_end_opt,
    )
    click_pass = click_res["count"] == 0

    # 3. Short-Term LUFS Stability
    lufs_res = compute_lufs_stability(audio, sr, o_start_opt, o_end_opt)
    lufs_pass = bool(lufs_res["pass"])

    # 4. Dual Sub-Bass Clash (< 120 Hz)
    sub_res = compute_sub_bass_clash(
        audio,
        sr,
        o_start_opt,
        o_end_opt,
        solo_out_audio=solo_out_audio,
        solo_out_sr=solo_out_sr,
        solo_in_audio=solo_in_audio,
        solo_in_sr=solo_in_sr,
    )
    sub_pass = bool(sub_res["pass"])

    # 5. Song-Arc Respect
    arc_res = compute_song_arc(plan, analysis_out, analysis_summary, meta)

    # 6. No-Stutter / Contract Hygiene
    hygiene_res = evaluate_contract_hygiene(plan, script, analysis_out, analysis_in, meta)
    hygiene_pass = bool(hygiene_res["pass"])

    gates = {
        "truePeak": tp_pass,
        "stepClicks": click_pass,
        "lufsStability": lufs_pass,
        "subBassClash": sub_pass,
        "songArc": (arc_res["exitRatio"] >= SONG_ARC_MIN_FLOOR - GATE_EPS) if arc_res["applicable"] else None,
        "contractHygiene": hygiene_pass,
        # Gates 7-9 are suite-level and aggregated in evaluate_pairs().
        "antiCowardice": None,
        "antiMellowIntroCliff": None,
        "beatPhaseLock": None,
    }
    pair_pass = all(v is not False for v in gates.values())

    return {
        "pairId": pair.pair_id,
        "wavPath": str(pair.wav_path),
        "sampleRate": sr,
        "durationSec": round(duration_sec, 3),
        "recipeId": hygiene_res["recipeId"],
        "passOverall": pair_pass,
        "metrics": {
            "truePeakDb": tp_val,
            "truePeakError": tp_err,
            "stepClickCount": click_res["count"],
            "maxClickOutlierRatio": click_res["maxOutlierRatio"],
            "clicks": click_res["clicks"],
            "lufsStabilityStdLu": None if not math.isfinite(lufs_res["stdLu"]) else lufs_res["stdLu"],
            "lufsMaxAbsDevLu": lufs_res.get("maxAbsDevLu"),
            "lufsMeanA": lufs_res["meanA"],
            "lufsMeanB": lufs_res["meanB"],
            "lufsActiveWindows": lufs_res["activeWindows"],
            "subSurgeDb": sub_res["subSurgeDb"],
            "overlapMeanSubDb": sub_res["overlapMeanSubDb"],
            "overlapP95SubDb": sub_res["overlapP95SubDb"],
            "soloRefSubDb": sub_res["soloRefSubDb"],
            "soloASubP95Db": sub_res["soloASubP95Db"],
            "soloBSubP95Db": sub_res["soloBSubP95Db"],
            "subBassApplicable": sub_res["applicable"],
            "exitRatio": arc_res["exitRatio"],
            "frozenExitMs": arc_res["frozenExitMs"],
            "audibleEndMs": arc_res["audibleEndMs"],
            "hygieneViolations": hygiene_res["violations"],
            # vc103 STOP-RULE columns
            "mode": ctx["mode"],
            "deltaBpmPct": ctx["deltaBpmPct"],
            "musicalKey": ctx["key"],
            "gridConf": ctx["gridConf"],
            "genre": ctx["genre"],
            "beatmatched": ctx["beatmatched"],
            "lastResort": ctx["lastResort"],
            "beatmatchable": ctx["beatmatchable"],
            "entrySec": ctx["entrySec"],
            "outEnergy": ctx["outEnergy"],
            "inEnergy": ctx["inEnergy"],
            "beatLagMs": beat_lag_ms,
        },
        "gates": gates,
        "pairContext": ctx,
        "mellowIntroCliff": cliff_res,
        "context": {
            "overlapStartSec": round(overlap_start, 3),
            "overlapEndSec": round(overlap_end, 3),
            "hasExplicitOverlap": has_explicit_overlap,
            "seamsSec": seams,
        },
    }


def evaluate_pairs(pairs: list[PairSpec]) -> dict[str, Any]:
    """Evaluate all pairs and compute aggregate vc103 scorecard gates."""
    results = [evaluate_pair(p) for p in pairs]

    tp_vals = [r["metrics"]["truePeakDb"] for r in results if r["metrics"]["truePeakDb"] is not None]
    worst_tp = max(tp_vals) if tp_vals else None
    gate_tp = all(r["gates"]["truePeak"] for r in results)

    total_clicks = sum(r["metrics"]["stepClickCount"] for r in results)
    gate_clicks = total_clicks == 0

    lufs_vals = [r["metrics"]["lufsStabilityStdLu"] for r in results if r["metrics"]["lufsStabilityStdLu"] is not None]
    max_lufs_std = max(lufs_vals) if lufs_vals else None
    gate_lufs = all(r["gates"]["lufsStability"] for r in results)

    surge_vals = [r["metrics"]["subSurgeDb"] for r in results if r["metrics"]["subSurgeDb"] is not None]
    max_sub_surge = max(surge_vals) if surge_vals else None
    gate_sub = all(r["gates"]["subBassClash"] for r in results)

    exit_ratios = [r["metrics"]["exitRatio"] for r in results if r["metrics"]["exitRatio"] is not None]
    if exit_ratios:
        median_arc = float(np.median(exit_ratios))
        min_arc = float(np.min(exit_ratios))
        gate_arc = bool(
            median_arc >= SONG_ARC_MEDIAN_MIN - GATE_EPS
            and min_arc >= SONG_ARC_MIN_FLOOR - GATE_EPS
        )
        arc_applicable = True
    else:
        median_arc = None
        min_arc = None
        gate_arc = True
        arc_applicable = False

    total_violations = sum(len(r["metrics"]["hygieneViolations"]) for r in results)
    gate_hygiene = total_violations == 0

    gate_cowardice = evaluate_anti_cowardice(results)
    gate_cliff = evaluate_anti_mellow_intro_cliff(results)
    gate_phase = evaluate_beat_phase_lock(results)

    pass_overall = bool(
        results
        and gate_tp
        and gate_clicks
        and gate_lufs
        and gate_sub
        and gate_arc
        and gate_hygiene
        and gate_cowardice["pass"]
        and gate_cliff["pass"]
        and gate_phase["pass"]
    )

    return {
        "tool": "automix_scorecard",
        "version": TOOL_VERSION,
        "pairCount": len(results),
        "passOverall": pass_overall,
        "gates": {
            "truePeak": {
                "pass": gate_tp,
                "gate": "<= -0.90 dBTP",
                "worstDbtp": worst_tp,
            },
            "stepClicks": {
                "pass": gate_clicks,
                "gate": "0 clicks",
                "totalClicks": total_clicks,
            },
            "lufsStability": {
                "pass": gate_lufs,
                "gate": "< 1.8 LU",
                "maxStdLu": max_lufs_std,
            },
            "subBassClash": {
                "pass": gate_sub,
                "gate": "< 2.5 dB",
                "maxSurgeDb": max_sub_surge,
            },
            "songArc": {
                "pass": gate_arc,
                "applicable": arc_applicable,
                "gate": "Median >= 0.72, Min >= 0.62",
                "medianExitRatio": round(median_arc, 4) if median_arc is not None else None,
                "minExitRatio": round(min_arc, 4) if min_arc is not None else None,
                "count": len(exit_ratios),
            },
            "contractHygiene": {
                "pass": gate_hygiene,
                "gate": "0 ROLL/LOOP_ROLL/GATE/snareRoll, 0 unbeatmatched F12, 0 drop-free F1, 0 forbidden FX",
                "totalViolations": total_violations,
            },
            "antiCowardice": gate_cowardice,
            "antiMellowIntroCliff": gate_cliff,
            "beatPhaseLock": gate_phase,
        },
        "pairs": results,
    }


# ---------------------------------------------------------------------------
# Formatting (Markdown & Console)
# ---------------------------------------------------------------------------


def _fmt_opt(val: float | int | None, fmt: str, suffix: str = "") -> str:
    if val is None:
        return "N/A"
    return f"{format(val, fmt)}{suffix}"


def render_markdown(report: dict[str, Any]) -> str:
    """Render an acceptance scorecard Markdown report (vc103 STOP-RULE table)."""

    def gate_status(gate: dict[str, Any]) -> str:
        if not gate.get("applicable", True):
            return "N/A"
        return "PASS" if gate["pass"] else "FAIL"

    g = report["gates"]
    overall = "PASS" if report["passOverall"] else "FAIL"
    lines = [
        f"# BitChord Mix vc103 Automix Scorecard — **{overall}**",
        "",
        f"Evaluated pairs: **{report['pairCount']}**",
        "",
        "## Aggregate Gate Summary",
        "",
        "| Metric | Measured | PASS Gate | Status |",
        "| :--- | :--- | :--- | :--- |",
        f"| **1. True Peak (8× oversampled)** | {_fmt_opt(g['truePeak']['worstDbtp'], '.2f', ' dBTP')} | {g['truePeak']['gate']} | {'PASS' if g['truePeak']['pass'] else 'FAIL'} |",
        f"| **2. Step-Click / Discontinuity** | {g['stepClicks']['totalClicks']} | {g['stepClicks']['gate']} | {'PASS' if g['stepClicks']['pass'] else 'FAIL'} |",
        f"| **3. Short-Term LUFS Stability** | {_fmt_opt(g['lufsStability']['maxStdLu'], '.2f', ' LU')} | {g['lufsStability']['gate']} | {'PASS' if g['lufsStability']['pass'] else 'FAIL'} |",
        f"| **4. Dual Sub-Bass Clash (< 120 Hz)** | {_fmt_opt(g['subBassClash']['maxSurgeDb'], '+.2f', ' dB')} | {g['subBassClash']['gate']} | {'PASS' if g['subBassClash']['pass'] else 'FAIL'} |",
        (
            f"| **5. Song-Arc Respect** | med={_fmt_opt(g['songArc']['medianExitRatio'], '.3f')}, min={_fmt_opt(g['songArc']['minExitRatio'], '.3f')} | {g['songArc']['gate']} | {'PASS' if g['songArc']['pass'] else 'FAIL'} |"
            if g["songArc"]["applicable"]
            else f"| **5. Song-Arc Respect** | N/A | {g['songArc']['gate']} | N/A |"
        ),
        f"| **6. No-Stutter / Contract Hygiene** | {g['contractHygiene']['totalViolations']} violations | {g['contractHygiene']['gate']} | {'PASS' if g['contractHygiene']['pass'] else 'FAIL'} |",
        (
            f"| **7. Anti-Cowardice** | rate={_fmt_opt(g['antiCowardice']['beatmatchedRate'], '.1%')}, "
            f"S5={g['antiCowardice']['s5Count']}, C2={g['antiCowardice']['unbeatmatchedC2Count']}, "
            f"lastResort={g['antiCowardice']['lastResortCount']} | {g['antiCowardice']['gate']} | "
            f"{gate_status(g['antiCowardice'])} |"
        ),
        (
            f"| **8. Anti-Mellow-Intro Cliff** | {g['antiMellowIntroCliff']['landedCount']}/"
            f"{g['antiMellowIntroCliff']['pairCount']} landed, "
            f"{g['antiMellowIntroCliff']['cliffCount']} cliffs | {g['antiMellowIntroCliff']['gate']} | "
            f"{gate_status(g['antiMellowIntroCliff'])} |"
        ),
        (
            f"| **9. Audio-Domain Beat Phase Lock** | median abs(lag)="
            f"{_fmt_opt(g['beatPhaseLock']['medianAbsLagMs'], '.2f', ' ms')} | "
            f"{g['beatPhaseLock']['gate'].replace('|lag|', 'abs(lag)')} | "
            f"{gate_status(g['beatPhaseLock'])} |"
        ),
        "",
        "## Per-Pair Results (vc103 STOP RULE)",
        "",
        "| Pair | Mode | ΔBPM | Key | Recipe | Beatmatched? | LastResort? | ExitRatio | EntrySec | OutEnergy->InEnergy | BeatLagMs | TruePeak | Clicks | SubSurge | Hygiene | Overall |",
        "| :--- | :--- | ---: | :--- | :--- | :---: | :---: | ---: | ---: | :--- | ---: | ---: | ---: | ---: | :--- | :--- |",
    ]
    for p in report["pairs"]:
        m = p["metrics"]
        hyg = "OK" if not m["hygieneViolations"] else ", ".join(m["hygieneViolations"])
        energy_arc = f"{_fmt_opt(m['outEnergy'], '.2f')}->{_fmt_opt(m['inEnergy'], '.2f')}"
        lines.append(
            f"| {p['pairId']} | {m['mode'] or '—'} | "
            f"{_fmt_opt(m['deltaBpmPct'], '.1f', '%')} | "
            f"{m['musicalKey'] or '—'} | "
            f"{p.get('recipeId') or '—'} | "
            f"{'Y' if m['beatmatched'] else 'N'} | "
            f"{'Y' if m['lastResort'] else 'N'} | "
            f"{_fmt_opt(m['exitRatio'], '.3f')} | "
            f"{_fmt_opt(m['entrySec'], '.2f')} | "
            f"{energy_arc} | "
            f"{_fmt_opt(m['beatLagMs'], '.1f', ' ms')} | "
            f"{_fmt_opt(m['truePeakDb'], '.2f', ' dBTP')} | "
            f"{m['stepClickCount']} | "
            f"{_fmt_opt(m['subSurgeDb'], '+.2f', ' dB')} | "
            f"{hyg} | "
            f"{'PASS' if p['passOverall'] else 'FAIL'} |"
        )
    lines.append("")
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def build_parser() -> argparse.ArgumentParser:
    ap = argparse.ArgumentParser(
        description="Offline objective audio scorecard for BitChord Mix vc103 (Phase 3A)."
    )
    ap.add_argument(
        "target",
        nargs="?",
        help="Directory of transition pairs, extracted djmix-reports dir, .zip bundle, or .wav file",
    )
    ap.add_argument("--wav", help="Single rendered WAV or mix_capture.wav path")
    ap.add_argument("--plan", help="Optional plan.json path for single --wav mode")
    ap.add_argument("--script", help="Optional script.json path for single --wav mode")
    ap.add_argument("--analysis-out", help="Optional analysis_out.json path for single --wav mode")
    ap.add_argument("--analysis-in", help="Optional analysis_in.json path for single --wav mode")
    ap.add_argument("--meta", help="Optional meta.json path for single --wav mode")
    ap.add_argument("--solo-out", help="Optional solo_out.wav path for single --wav mode")
    ap.add_argument("--solo-in", help="Optional solo_in.wav path for single --wav mode")
    ap.add_argument("--deck-a", help="Optional stretched deck A overlap WAV for beat phase lock")
    ap.add_argument("--deck-b", help="Optional stretched deck B overlap WAV for beat phase lock")
    ap.add_argument("--json-out", help="Write full scorecard JSON to this path")
    ap.add_argument("--markdown-out", help="Write Markdown scorecard table to this path")
    return ap


def main(argv: list[str] | None = None) -> int:
    ap = build_parser()
    args = ap.parse_args(argv)

    if not args.target and not args.wav:
        ap.error("Provide a target directory/bundle or --wav <path>")

    temp_ctx: tempfile.TemporaryDirectory[str] | None = None
    try:
        if args.wav:
            wav_path = Path(args.wav)
            if not wav_path.is_file():
                sys.stderr.write(f"WAV file not found: {wav_path}\n")
                return 2
            pairs = [
                _build_pair_spec_for_wav(
                    wav_path,
                    plan_path=Path(args.plan) if args.plan else None,
                    script_path=Path(args.script) if args.script else None,
                    analysis_out_path=Path(args.analysis_out) if args.analysis_out else None,
                    analysis_in_path=Path(args.analysis_in) if args.analysis_in else None,
                    meta_path=Path(args.meta) if args.meta else None,
                    solo_out_path=Path(args.solo_out) if args.solo_out else None,
                    solo_in_path=Path(args.solo_in) if args.solo_in else None,
                    deck_a_overlap_path=Path(args.deck_a) if args.deck_a else None,
                    deck_b_overlap_path=Path(args.deck_b) if args.deck_b else None,
                )
            ]
            input_label = str(wav_path)
        else:
            target = Path(args.target)
            if not target.exists():
                sys.stderr.write(f"Input path does not exist: {target}\n")
                return 2
            if target.is_file() and target.suffix.lower() == ".wav":
                pairs = [_build_pair_spec_for_wav(target)]
            elif target.is_file() and target.suffix.lower() == ".zip":
                temp_ctx = tempfile.TemporaryDirectory(prefix="scorecard-zip-")
                with zipfile.ZipFile(target, "r") as zf:
                    for member in zf.infolist():
                        dest = (Path(temp_ctx.name) / member.filename).resolve()
                        if not str(dest).startswith(str(Path(temp_ctx.name).resolve())):
                            raise ValueError(f"Unsafe zip member path: {member.filename}")
                    zf.extractall(temp_ctx.name)
                pairs = discover_pairs(Path(temp_ctx.name))
            elif target.is_dir():
                pairs = discover_pairs(target)
            else:
                sys.stderr.write(f"Unsupported input path: {target}\n")
                return 2
            input_label = str(target)

        if not pairs:
            sys.stderr.write(f"No WAV pairs found in: {input_label}\n")
            return 2

        report = evaluate_pairs(pairs)
        report["input"] = input_label
        md = render_markdown(report)

        if args.json_out:
            out_json = Path(args.json_out)
            out_json.parent.mkdir(parents=True, exist_ok=True)
            out_json.write_text(json.dumps(report, indent=2), encoding="utf-8")

        if args.markdown_out:
            out_md = Path(args.markdown_out)
            out_md.parent.mkdir(parents=True, exist_ok=True)
            out_md.write_text(md, encoding="utf-8")

        print(md)
        return 0 if report["passOverall"] else 1
    except Exception as exc:  # noqa: BLE001
        sys.stderr.write(f"automix_scorecard error: {exc}\n")
        return 2
    finally:
        if temp_ctx is not None:
            temp_ctx.cleanup()


if __name__ == "__main__":
    raise SystemExit(main())
