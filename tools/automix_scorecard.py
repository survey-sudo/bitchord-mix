#!/usr/bin/env python3
"""Offline objective audio scorecard for BitChord Mix vc102 (PR-7).

Evaluates rendered transition pairs (or a single captured WAV / extracted
djmix-reports bundle) against the 6 vc102 release gates:

  1. True Peak (8x oversampled)         <= -0.90 dBTP
  2. Step-Click / Discontinuity Count   == 0 unmusical clicks
  3. Short-Term LUFS Stability (1.0 s)  <  1.8 LU std-dev vs A->B line
  4. Dual Sub-Bass Clash (< 120 Hz)     <  2.5 dB surge vs solo tracks
  5. Song-Arc Respect (exit ratio)      Median >= 0.72 and Min >= 0.62
  6. No-Stutter / Contract Hygiene      0 ROLL/stutter, 0 unbeatmatched F12,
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

TOOL_VERSION = "1.0.0"

TRUE_PEAK_LIMIT_DBTP = -0.90
CLICK_OUTLIER_RATIO = 12.0
CLICK_MAD_FLOOR = 1e-5
LUFS_STABILITY_LIMIT_LU = 1.8
SUB_SURGE_LIMIT_DB = 2.5
SONG_ARC_MEDIAN_MIN = 0.72
SONG_ARC_MIN_FLOOR = 0.62
F12_MAX_TEMPO_DELTA_PCT = 6.0
GATE_EPS = 1e-9

FORBIDDEN_RECIPES = frozenset({"F2", "F7", "F9"})
FORBIDDEN_FX_NAMES = frozenset(
    {"brake", "tapestop", "tape_stop", "tape-stop", "vinylstop", "vinyl_stop", "spinback"}
)
STUTTER_FX_NAMES = frozenset({"roll", "loop_roll", "loop-roll", "stutter"})
DROP_RECIPES = frozenset({"F1", "F11"})
_RECIPE_SUFFIX_RE = re.compile(r"^(?:S\d+|C\d+|F\d+|AUTO(?:-(?:SUBTLE|CLUB|FESTIVAL))?)$", re.IGNORECASE)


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
    )


def _is_ignored_wav(p: Path) -> bool:
    name = p.name.lower()
    if name in {"solo_out.wav", "solo_in.wav"}:
        return True
    if name.endswith((".solo_out.wav", ".solo_in.wav")):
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
    roll = fx_params.get("roll")
    if isinstance(roll, dict) and roll.get("enabled") is True:
        violations.append("roll_enabled")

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

    deduped = list(dict.fromkeys(violations))
    return {
        "recipeId": recipe_id or None,
        "violations": deduped,
        "violationCount": len(deduped),
        "pass": len(deduped) == 0,
    }


# ---------------------------------------------------------------------------
# Pair Evaluation & Aggregation
# ---------------------------------------------------------------------------


def evaluate_pair(pair: PairSpec) -> dict[str, Any]:
    """Load audio + sidecar metadata and compute all 6 vc102 metrics for one pair."""
    sr, audio = read_wav(pair.wav_path)
    duration_sec = audio.shape[0] / sr

    plan = _read_json_optional(pair.plan_path)
    script = _read_json_optional(pair.script_path)
    analysis_out = _read_json_optional(pair.analysis_out_path)
    analysis_in = _read_json_optional(pair.analysis_in_path)
    analysis_summary = _read_json_optional(pair.analysis_summary_path)
    raw_meta = _read_json_optional(pair.meta_path)
    meta = _resolve_meta_entry(pair.wav_path.name, raw_meta)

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
        },
        "gates": gates,
        "context": {
            "overlapStartSec": round(overlap_start, 3),
            "overlapEndSec": round(overlap_end, 3),
            "hasExplicitOverlap": has_explicit_overlap,
            "seamsSec": seams,
        },
    }


def evaluate_pairs(pairs: list[PairSpec]) -> dict[str, Any]:
    """Evaluate all pairs and compute aggregate vc102 scorecard gates."""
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

    pass_overall = bool(
        results
        and gate_tp
        and gate_clicks
        and gate_lufs
        and gate_sub
        and gate_arc
        and gate_hygiene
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
                "gate": "0 ROLL/stutter, 0 unbeatmatched F12, 0 drop-free F1, 0 forbidden FX",
                "totalViolations": total_violations,
            },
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
    """Render an acceptance scorecard Markdown report."""
    g = report["gates"]
    overall = "PASS" if report["passOverall"] else "FAIL"
    lines = [
        f"# BitChord Mix vc102 Automix Scorecard — **{overall}**",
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
        "",
        "## Per-Pair Results",
        "",
        "| Pair | Recipe | True Peak | Clicks | LUFS Std | Sub Surge | Exit Ratio | Hygiene | Overall |",
        "| :--- | :--- | ---: | ---: | ---: | ---: | ---: | :--- | :--- |",
    ]
    for p in report["pairs"]:
        m = p["metrics"]
        hyg = "OK" if not m["hygieneViolations"] else ", ".join(m["hygieneViolations"])
        lines.append(
            f"| {p['pairId']} | {p.get('recipeId') or '—'} | "
            f"{_fmt_opt(m['truePeakDb'], '.2f', ' dBTP')} | "
            f"{m['stepClickCount']} | "
            f"{_fmt_opt(m['lufsStabilityStdLu'], '.2f', ' LU')} | "
            f"{_fmt_opt(m['subSurgeDb'], '+.2f', ' dB')} | "
            f"{_fmt_opt(m['exitRatio'], '.3f')} | "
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
        description="Offline objective audio scorecard for BitChord Mix vc102 (PR-7)."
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
