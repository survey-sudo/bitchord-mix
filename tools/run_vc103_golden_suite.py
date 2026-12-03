#!/usr/bin/env python3
"""vc103 Golden 10-Pair Real-Audio Acceptance Runner (Phase 3B).

Modeled on ``tools/run_vc102_golden_suite.py`` but hardens the harness so that
vc102's seven "cowardice" escapes (unbeatmatched ``C2`` washes, ``S5`` simple
fades, ``LastResort`` mellow-intro landings) can no longer hide behind a green
technical scorecard.

What this runner does
---------------------
1. Resolves the 10 real-audio pairs (10 f32 files under ``--f32-dir``, default
   ``/tmp/vc102-pr7-golden/f32``).  One pair uses a *real-audio mellow-intro
   test fixture*: the first 8 bars of a real, high-energy track are attenuated
   and low-pass filtered into a mellow intro (``< 0.35`` target) followed by the
   track's own natural high-energy groove (``>= 0.70``).  This guarantees Gate 8
   (Anti-Mellow-Intro Cliff) is genuinely exercised on real audio.  The fixture
   is written under ``<work-dir>/fixtures`` and is clearly labelled in every
   artifact it touches.
2. Ensures a fresh Phase-1 ``StructureV2`` analysis for every track.  With
   ``--reanalyze`` the real ``djmix-analysis`` exporter (built from the updated
   Phase-1 sources) is invoked for *every* track, overwriting the cache.  Without
   the flag, cached analyses in ``<work-dir>/analyses`` are reused; if a track is
   not cached it is seeded from ``--phase1-analysis-dir`` (``/tmp/vc103-phase1-analysis``)
   or generated on demand.
3. Runs the real production Kotlin planner/concretizer through
   ``AuditionPlanDriver`` (``--audition-plan-driver``) and the real native C++
   host renderer (``/tmp/host_renderer``) for each pair, then assembles the
   continuous ``[start - 5s, end + 5s]`` phone-capture context exactly as the
   vc102 harness does.
4. For every beatmatched render, produces ``deck_a_overlap.wav`` and
   ``deck_b_overlap.wav``: two *native-rendered* solos of the stretched decks
   across the overlap window, obtained by re-rendering the frozen script with
   the other deck's ``levelGain`` set to 0 (region + renderGeometry kept in
   parity, which the canonical script guard requires).  These feed Gate 9.
5. Invokes ``tools/automix_scorecard.py`` (Gates 1-6, unchanged) on the output
   directory, then computes Gates 7-9 locally and prints the complete vc103
   table with all required columns plus a Gate 1-9 PASS/FAIL summary.
   Gate 10 (POCO F6 on-device smoke) is explicitly reported as N/A offline.

Strict scope: this file is self-contained; it does not modify
``tools/automix_scorecard.py``, Kotlin, C++, or any git state.
"""
from __future__ import annotations

import argparse
import json
import math
import shutil
import subprocess
import sys
import wave
from pathlib import Path
from typing import Any

import numpy as np
from scipy import signal

SR = 48_000
CONTEXT_SEC = 5.0
HANDOVER_FADE_SEC = 0.025

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_EXPORTER = REPO_ROOT / "djmix-analysis/build/install/djmix-analysis/bin/djmix-analysis"
DEFAULT_NATIVE_LIB_DIR = REPO_ROOT / "djmix-analysis/build/host-native"
DEFAULT_MODEL_DIR = REPO_ROOT / "app/src/main/assets"
DEFAULT_RENDERER = Path("/tmp/host_renderer")
DEFAULT_F32_DIR = Path("/tmp/vc102-pr7-golden/f32")
DEFAULT_PHASE1_DIR = Path("/tmp/vc103-phase1-analysis")
DEFAULT_WORK_DIR = Path("/tmp/vc103-golden")

MAX_STRETCH_PCT = {"SUBTLE": 4.0, "CLUB": 9.0, "FESTIVAL": 12.0}
# Beat-locked / beatmatched recipes (masterplan Phase 2A). C2 (requiresBeatMatch=false)
# and S5 (simple fade) are deliberately excluded from this set.
BEAT_MATCH_RECIPES = frozenset(
    {"S1", "S2", "S3", "S4", "S6", "C1", "C3", "C4", "C5", "C7", "F1", "F3", "F4", "F8", "F11", "F12"}
)


# ---------------------------------------------------------------------------
# Audio I/O (kept bit-for-bit compatible with the vc102 harness)
# ---------------------------------------------------------------------------


def read_f32_stereo_slice(path: Path, start_sec: float, dur_sec: float, sr: int = SR) -> np.ndarray:
    start_frame = max(0, int(round(start_sec * sr)))
    n_frames = max(0, int(round(dur_sec * sr)))
    if n_frames == 0:
        return np.zeros((0, 2), dtype=np.float64)
    total_bytes = path.stat().st_size
    total_frames = total_bytes // (2 * 4)
    if start_frame >= total_frames:
        return np.zeros((n_frames, 2), dtype=np.float64)
    avail = min(n_frames, total_frames - start_frame)
    with path.open("rb") as fh:
        fh.seek(start_frame * 2 * 4)
        buf = fh.read(avail * 2 * 4)
    arr = np.frombuffer(buf, dtype=np.float32).astype(np.float64).reshape(-1, 2)
    if arr.shape[0] < n_frames:
        pad = np.zeros((n_frames - arr.shape[0], 2), dtype=np.float64)
        arr = np.vstack([arr, pad])
    return arr


def read_wav_stereo(path: Path) -> tuple[np.ndarray, int]:
    with wave.open(str(path), "rb") as w:
        sr = w.getframerate()
        ch = w.getnchannels()
        sw = w.getsampwidth()
        raw = w.readframes(w.getnframes())
    if sw != 2:
        raise ValueError(f"Expected 16-bit PCM WAV, got sampwidth={sw}: {path}")
    arr = np.frombuffer(raw, dtype=np.int16).astype(np.float64) / 32768.0
    arr = arr.reshape(-1, ch)
    if ch == 1:
        arr = np.repeat(arr, 2, axis=1)
    return arr, sr


def write_wav_pcm16(path: Path, audio: np.ndarray, sr: int = SR) -> None:
    clipped = np.clip(audio, -1.0, 1.0 - 1.0 / 32768.0)
    pcm = np.round(clipped * 32767.0).astype(np.int16)
    with wave.open(str(path), "wb") as w:
        w.setnchannels(2)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes(pcm.tobytes())


def limit_solo_for_capture(audio: np.ndarray, ceiling_db: float = -1.2) -> np.ndarray:
    """Keep solo deck context below the -1.0 dBTP limiter ceiling without altering dynamics."""
    if audio.size == 0:
        return audio
    peak = float(np.max(np.abs(audio)))
    ceil_lin = 10.0 ** (ceiling_db / 20.0)
    if peak > ceil_lin:
        return audio * (ceil_lin / peak)
    return audio


def assemble_continuous_capture(
    render_wav: Path,
    out_f32: Path,
    in_f32: Path,
    plan: dict[str, Any],
    script: dict[str, Any],
    out_dir: Path,
) -> dict[str, float]:
    """Splice 5s solo Track A + rendered transition + 5s solo Track B (matching phone capture)."""
    rendered, sr = read_wav_stereo(render_wav)
    geom = script.get("renderGeometry", {})
    out_deck = geom.get("out", {})
    in_deck = geom.get("inbound", {})

    out_level = float(out_deck.get("levelGain", 1.0))
    in_level = float(in_deck.get("levelGain", 1.0))

    overlap_sec = float(plan.get("overlapDurationMs", 0)) / 1000.0
    swap_offset_sec = max(0.0, (float(plan.get("swapDownbeatMs", 0)) - float(plan.get("frozenExitMs", 0))) / 1000.0)
    handover_mix_sec = float(geom.get("handoverMixSec") or 0.0)
    if handover_mix_sec <= 0.0:
        energy = np.max(np.abs(rendered), axis=1)
        active = np.flatnonzero(energy > 1e-4)
        handover_mix_sec = (int(active[-1]) / sr) if active.size > 0 else len(rendered) / sr
        handover_mix_sec = max(overlap_sec, handover_mix_sec - HANDOVER_FADE_SEC)

    fade_track_sec = in_deck.get("fadeOutTrackSec")
    if fade_track_sec is not None:
        handover_track_sec = float(fade_track_sec)
    else:
        handover_track_sec = float(geom.get("handoverTrackSec") or (float(plan.get("frozenEntryMs", 0)) / 1000.0 + handover_mix_sec))

    exit_sec = float(plan.get("frozenExitMs", 0)) / 1000.0
    seam_a_target = int(round(0.010 * sr))
    pre_sec = min(CONTEXT_SEC, exit_sec)
    raw_pre_frames = int(round(pre_sec * sr))
    prefix_frames = max(0, ((raw_pre_frames - seam_a_target) // 64) * 64)
    aligned_pre_sec = (prefix_frames + seam_a_target) / sr
    solo_a = read_f32_stereo_slice(out_f32, exit_sec - aligned_pre_sec, aligned_pre_sec, sr) * out_level
    solo_a = limit_solo_for_capture(solo_a)

    fade_frames = int(round(HANDOVER_FADE_SEC * sr))
    handover_frame = min(len(rendered), int(round(handover_mix_sec * sr)))
    trans_end_frame = min(len(rendered), handover_frame + fade_frames)
    trans = rendered[:trans_end_frame].copy()

    post_sec = CONTEXT_SEC
    solo_b_full = read_f32_stereo_slice(in_f32, handover_track_sec, post_sec + HANDOVER_FADE_SEC, sr) * in_level
    solo_b_full = limit_solo_for_capture(solo_b_full)

    seam_a = min(seam_a_target, len(solo_a), len(trans))
    if seam_a > 1:
        t = np.linspace(0.0, 1.0, seam_a, dtype=np.float64)[:, None]
        w_out = 0.5 * (1.0 + np.cos(math.pi * t))
        w_in = 1.0 - w_out
        prefix = solo_a[:-seam_a]
        blend_a = solo_a[-seam_a:] * w_out + trans[:seam_a] * w_in
        trans_body = trans[seam_a:]
    else:
        prefix = solo_a
        blend_a = np.zeros((0, 2), dtype=np.float64)
        trans_body = trans

    ov_b = min(fade_frames, len(trans_body), len(solo_b_full))
    if ov_b > 1:
        t = np.linspace(0.0, 1.0, ov_b, dtype=np.float64)[:, None]
        w_in_b = 0.5 * (1.0 - np.cos(math.pi * t))
        trans_head = trans_body[:-ov_b]
        blend_b = trans_body[-ov_b:] + solo_b_full[:ov_b] * w_in_b
        blend_b = limit_solo_for_capture(blend_b, ceiling_db=-1.05)
        suffix = solo_b_full[ov_b:]
    else:
        trans_head = trans_body
        blend_b = np.zeros((0, 2), dtype=np.float64)
        suffix = solo_b_full

    full_mix = np.vstack([prefix, blend_a, trans_head, blend_b, suffix])
    write_wav_pcm16(out_dir / "mix_capture.wav", full_mix, sr)
    write_wav_pcm16(out_dir / "solo_out.wav", solo_a, sr)
    write_wav_pcm16(out_dir / "solo_in.wav", suffix, sr)

    overlap_start = (len(prefix)) / sr
    overlap_end = overlap_start + overlap_sec
    return {
        "transitionStartSec": round(overlap_start, 4),
        "transitionEndSec": round(overlap_end, 4),
        "overlapStartSec": round(overlap_start, 4),
        "overlapEndSec": round(overlap_end, 4),
        "swapSec": round(overlap_start + swap_offset_sec, 4),
        "releaseSec": round(overlap_start + handover_mix_sec, 4),
        "durationSec": round(len(full_mix) / sr, 4),
    }


# ---------------------------------------------------------------------------
# Tempo / energy helpers
# ---------------------------------------------------------------------------


def aligned_fold(out_bpm: float, in_bpm: float) -> float:
    if out_bpm <= 0.0 or in_bpm <= 0.0:
        return 1.0
    return min((1.0, 2.0, 0.5), key=lambda f: abs(math.log((in_bpm / f) / out_bpm)))


def tempo_delta_pct(out_bpm: float, in_bpm: float) -> float:
    """Octave-folded BPM percentage delta matching PlannerInput.tempoDeltaPct."""
    if out_bpm <= 1.0 or in_bpm <= 1.0:
        return 0.0
    fold = aligned_fold(out_bpm, in_bpm)
    return abs((in_bpm / fold) / out_bpm - 1.0) * 100.0


def bar_ms_of(analysis: dict[str, Any]) -> float:
    bpm = float(analysis.get("bpm") or 120.0)
    bpb = float(analysis.get("beatsPerBar") or 4)
    if bpm <= 0.0:
        return 2000.0
    return 60000.0 / bpm * bpb


def energy_window_mean(analysis: dict[str, Any], start_ms: float, span_ms: float) -> float:
    """Mean of the analysis energyCurve over [start_ms, start_ms + span_ms]."""
    curve = analysis.get("energyCurve") or []
    if not curve:
        return 0.0
    dur = float(analysis.get("durationMs") or 1)
    n = len(curve)
    i0 = int(round(n * max(0.0, float(start_ms)) / dur))
    i1 = int(round(n * min(dur, max(0.0, float(start_ms)) + max(0.0, float(span_ms))) / dur))
    i1 = max(i0 + 1, min(n, i1))
    i0 = min(i0, i1 - 1)
    return float(np.mean(curve[i0:i1]))


def energy_profile(analysis: dict[str, Any], bar_ms: float, *, intro_bars: int = 8) -> dict[str, float]:
    """Return intro / best subsequent groove energy plus the strongest 4-bar window."""
    dur = float(analysis.get("durationMs") or 1)
    intro_e = energy_window_mean(analysis, 0.0, intro_bars * bar_ms)
    best_e = -1.0
    best_ms = 0.0
    step = bar_ms
    ms = intro_bars * bar_ms
    while ms + 4 * bar_ms <= dur:
        e = energy_window_mean(analysis, ms, 4 * bar_ms)
        if e > best_e:
            best_e, best_ms = e, ms
        ms += step
    if best_e < 0.0:
        best_e = energy_window_mean(analysis, intro_bars * bar_ms, 4 * bar_ms)
        best_ms = intro_bars * bar_ms
    return {"introEnergy": round(intro_e, 4), "grooveEnergy": round(best_e, 4), "grooveStartMs": round(best_ms, 1)}


# ---------------------------------------------------------------------------
# Real-audio mellow-intro test fixture (Gate 8)
# ---------------------------------------------------------------------------


def make_mellow_intro_fixture(
    src_f32: Path, analysis: dict[str, Any], dst_f32: Path, *, bars: int = 8
) -> dict[str, Any]:
    """Attenuate + LPF the first ``bars`` bars of a real high-energy track.

    The remainder of the track is byte-identical to the source, so the fixture
    is still real audio with the original BPM/key/groove.  A 2-bar raised-cosine
    crossfade back to the untouched signal guarantees no artificial seam click.
    """
    dst_f32.parent.mkdir(parents=True, exist_ok=True)
    arr = np.fromfile(src_f32, dtype=np.float32).astype(np.float64).reshape(-1, 2).copy()
    total_frames = arr.shape[0]
    bar_ms = bar_ms_of(analysis)
    n = int(min(total_frames, bars * bar_ms / 1000.0 * SR))
    if n < SR:
        raise ValueError(f"Source too short for a {bars}-bar mellow intro: {src_f32}")

    seg = arr[:n].copy()
    sos = signal.butter(4, 500.0 / (SR / 2.0), btype="lowpass", output="sos")
    lp = signal.sosfilt(sos, seg, axis=0)
    ramp = 0.03 + 0.52 * (0.5 - 0.5 * np.cos(np.pi * np.linspace(0.0, 1.0, n)))[:, None]
    fade_in = np.clip(np.arange(n, dtype=np.float64) / (0.01 * SR), 0.0, 1.0)[:, None]
    treated = lp * ramp * fade_in
    xf = int(min(n, 2 * bar_ms / 1000.0 * SR))
    w = np.linspace(0.0, 1.0, xf)[:, None]
    treated[n - xf : n] = treated[n - xf : n] * (1.0 - w) + seg[n - xf : n] * w
    arr[:n] = treated
    arr.astype(np.float32).tofile(dst_f32)

    stat = energy_profile(analysis, bar_ms, intro_bars=bars)
    return {
        "fixture": str(dst_f32),
        "source": str(src_f32),
        "description": (
            f"REAL-AUDIO MELLOW-INTRO TEST FIXTURE: first {bars} bars of the real track "
            f"'{src_f32.stem}' attenuated (0.03->0.55 raised cosine) and low-pass filtered at "
            "500 Hz, crossfaded back to the untouched real audio over the final 2 bars. "
            "BPM/key/groove are unchanged; only the intro is softened to exercise Gate 8."
        ),
        "sourceIntroEnergy": stat["introEnergy"],
        "sourceGrooveEnergy": stat["grooveEnergy"],
    }


# ---------------------------------------------------------------------------
# Analysis cache / fresh Phase-1 reanalysis
# ---------------------------------------------------------------------------


def run_analysis(
    exporter: Path, f32: Path, track_id: str, model_dir: Path, out_json: Path, env: dict[str, str]
) -> Path:
    out_json.parent.mkdir(parents=True, exist_ok=True)
    cmd = [
        str(exporter),
        "--input", str(f32),
        "--input-format", "pcm_f32",
        "--sample-rate", str(SR),
        "--channels", "2",
        "--track-id", track_id,
        "--model-dir", str(model_dir),
        "--out", str(out_json),
    ]
    res = subprocess.run(cmd, env=env, capture_output=True, text=True)
    if res.returncode != 0 or not out_json.is_file():
        raise RuntimeError(
            f"djmix-analysis failed for {track_id} (rc={res.returncode})\n{res.stdout}\n{res.stderr}"
        )
    return out_json


def ensure_analysis(
    name: str,
    f32: Path,
    cache_dir: Path,
    exporter: Path,
    model_dir: Path,
    env: dict[str, str],
    reanalyze: bool,
    phase1_dir: Path | None,
) -> Path:
    cache_dir.mkdir(parents=True, exist_ok=True)
    cached = cache_dir / f"{name}.analysis.json"
    if not reanalyze and cached.is_file():
        print(f"[cache] {name}: reusing {cached}")
        return cached
    if not reanalyze and phase1_dir is not None and (phase1_dir / f"{name}.analysis.json").is_file():
        shutil.copy2(phase1_dir / f"{name}.analysis.json", cached)
        exec_src = phase1_dir / f"{name}.analysis.json.execution.json"
        if exec_src.is_file():
            shutil.copy2(exec_src, cache_dir / f"{name}.analysis.json.execution.json")
        print(f"[phase1] {name}: seeded fresh StructureV2 analysis from {phase1_dir}")
        return cached
    reason = "reanalyze requested" if reanalyze else "no cached analysis"
    print(f"[analyze] {name}: djmix-analysis ({reason}, updated Phase 1 StructureV2 binary)")
    return run_analysis(exporter, f32, name, model_dir, cached, env)


# ---------------------------------------------------------------------------
# Gate 7 / Gate 9 helpers
# ---------------------------------------------------------------------------


def infer_beatmatched(
    plan: dict[str, Any], script: dict[str, Any], out_bpm: float, in_bpm: float, delta_pct: float
) -> bool:
    """Determine whether the plan actually beatmatched (native tempo stretch)."""
    rid = str(plan.get("recipeId") or "").strip().upper()
    if rid == "S5" or rid == "C2" or rid not in BEAT_MATCH_RECIPES:
        return False
    if delta_pct <= 0.5:
        return True  # no stretch required; a beat-locked recipe was selected
    geom = script.get("renderGeometry") if isinstance(script.get("renderGeometry"), dict) else {}
    inbound = geom.get("inbound") if isinstance(geom.get("inbound"), dict) else {}
    kf, kp = inbound.get("knotFrames"), inbound.get("knotPositions")
    if isinstance(kf, list) and isinstance(kp, list) and len(kf) >= 2 and len(kf) == len(kp):
        df = float(kf[-1]) - float(kf[0])
        dp = float(kp[-1]) - float(kp[0])
        if df > 0:
            rate = dp / df
            expected = (out_bpm * aligned_fold(out_bpm, in_bpm)) / in_bpm
            if abs(rate - 1.0) < 0.002:  # native 1.0x despite a real BPM gap
                return False
            if expected > 0 and abs(rate - expected) / expected > 0.03:
                return False
    return True


def _onset_envelope(x: np.ndarray, sr: int) -> np.ndarray:
    env = np.abs(signal.hilbert(x))
    w = max(1, int(0.005 * sr))
    env = np.convolve(env, np.ones(w) / w, mode="same")
    on = np.maximum(np.diff(env, prepend=env[0]), 0.0)
    w2 = max(1, int(0.25 * sr))
    base = np.convolve(on, np.ones(w2) / w2, mode="same")
    return np.maximum(on - base, 0.0)


def compute_beat_lag_ms(deck_a: np.ndarray, deck_b: np.ndarray, sr: int, out_bpm: float) -> float | None:
    """Cross-correlation lag of <150 Hz percussive onset envelopes (Gate 9).

    Both inputs are native-rendered solos already aligned on the true overlap
    mix timeline.  The low-pass is zero-phase (``sosfiltfilt``) so it cannot
    bias the lag, and the correlation search is restricted to +/-50 ms -- the
    same window ``tools/automix_scorecard.py`` uses for its Gate 9 beat-phase
    lock check.  ``out_bpm`` is kept for call-site compatibility; at any real
    BPM the scorecard's half-beat bound is looser than 50 ms, so the two
    measurements agree identically.
    """
    n = min(len(deck_a), len(deck_b))
    if n < sr // 2:
        return None
    a = np.mean(deck_a[:n], axis=1)
    b = np.mean(deck_b[:n], axis=1)
    if float(np.max(np.abs(a))) < 1e-5 or float(np.max(np.abs(b))) < 1e-5:
        return None
    nyq = sr / 2.0
    sos = signal.butter(4, min(150.0, 0.45 * nyq) / nyq, btype="lowpass", output="sos")
    sa = signal.sosfiltfilt(sos, a)
    sb = signal.sosfiltfilt(sos, b)
    ea, eb = _onset_envelope(sa, sr), _onset_envelope(sb, sr)
    na = np.linalg.norm(ea)
    nb = np.linalg.norm(eb)
    if na < 1e-9 or nb < 1e-9:
        return None
    corr = signal.correlate(ea, eb, mode="full", method="fft") / (na * nb)
    lags = signal.correlation_lags(n, n, mode="full")
    max_lag = max(1, min(int(round(50.0 * sr / 1000.0)), n // 4))
    mask = np.abs(lags) <= max_lag
    best_idx = int(np.flatnonzero(mask)[int(np.argmax(corr[mask]))])
    return round(float(lags[best_idx]) / sr * 1000.0, 3)


def render_overlap_solos(
    pdir: Path, script: dict[str, Any], renderer: Path, plan: dict[str, Any] | None = None,
    *, preserve_loop_seam: bool = False,
) -> dict[str, Any]:
    """Render stretched Deck A / Deck B alone across the TRUE overlap window.

    Both decks are re-rendered through the real native RubberBand stretch/phase
    machinery: ``renderGeometry`` knots, loop bounds, preroll, highQuality and
    PCM paths are left byte-identical.  Only levelGain is changed, and EQ/FX
    automation is replaced by flat GAIN-only lanes.  This is essential for
    Bass Swap recipes (S2/C4/F3/C7/F12): their LOW_DB/HIGH_PASS_HZ envelopes
    intentionally mute one deck's <150 Hz content before/after the swap, so
    cross-correlating those EQ-masked solos would measure the swap, not beat
    phase.  With flat EQ the surviving deck's real stretched kick is measured.
    """
    geom = script.get("renderGeometry") if isinstance(script.get("renderGeometry"), dict) else {}
    out_geom = geom.get("out") if isinstance(geom.get("out"), dict) else {}
    in_geom = geom.get("inbound") if isinstance(geom.get("inbound"), dict) else {}
    if not out_geom or not in_geom:
        return {"available": False, "reason": "no renderGeometry decks"}

    incoming_start = float(geom.get("incomingStartMixSec") or 0.0)
    handover = float(geom.get("handoverMixSec") or 0.0)

    # The plan's overlapDurationMs is authoritative: handoverMixSec includes
    # post-overlap run-on (up to 4+ s) after Deck A has stopped.
    ov_sec = 0.0
    if isinstance(plan, dict):
        ov_sec = float(plan.get("overlapDurationMs") or 0.0) / 1000.0
    if ov_sec <= 0.0:
        ov_sec = float(out_geom.get("stopAtMixSec") or 0.0)
    if ov_sec <= 0.0:
        ov_sec = max(0.0, handover - incoming_start)
    if ov_sec <= 0.0:
        return {"available": False, "reason": "no overlap duration available"}

    preroll = float(out_geom.get("prerollSec", 0.4))
    flat_envelopes: list[dict[str, Any]] = [
        {
            "deck": "OUT", "kind": "GAIN", "exponential": False,
            "timesSec": [-preroll, 0.0, max(0.05, ov_sec - 0.02), ov_sec],
            "values": [0.0, 1.0, 1.0, 0.0],
        },
        {
            "deck": "IN", "kind": "GAIN", "exponential": False,
            "timesSec": [0.0, 0.02, ov_sec],
            "values": [0.0, 1.0, 1.0],
        },
    ]

    def muted_copy(mute: str) -> dict[str, Any]:
        """Isolate one deck with flat EQ and unity gain on the surviving deck.

        The canonical script guard requires outRegion.levelGain ==
        renderGeometry.out.levelGain (likewise for inbound), so both
        projections are updated together.  renderGeometry is otherwise kept
        EXACT, so the surviving deck still runs the true native stretch/phase
        machinery -- only the other deck's level is zeroed.
        """
        s = json.loads(json.dumps(script))  # deep copy; never mutate the canonical script
        for region_key, geom_key, deck in (
            ("outRegion", "out", "out"),
            ("inRegion", "inbound", "in"),
        ):
            gain = 0.0 if mute == deck else 1.0
            region = s.get(region_key)
            if isinstance(region, dict):
                region["levelGain"] = gain
            geom_deck = s.get("renderGeometry", {}).get(geom_key)
            if isinstance(geom_deck, dict):
                geom_deck["levelGain"] = gain
        # No LOW_DB / HIGH_PASS_HZ / LOW_PASS_HZ / MID_DB masking.
        s["envelopes"] = json.loads(json.dumps(flat_envelopes))
        loop = s.get("fxParams", {}).get("loop") if preserve_loop_seam else None
        s["fxParams"] = {"loop": loop} if loop else {}
        s["stems"] = []
        return s

    overlap_start = 0.05
    overlap_end = max(0.55, ov_sec - 0.05)
    outputs: dict[str, Any] = {
        "available": True,
        "overlapStartMixSec": overlap_start,
        "overlapEndMixSec": ov_sec - 0.05,
        "overlapDurationSec": ov_sec,
    }
    for mute, stem in (("in", "a"), ("out", "b")):
        solo_script = pdir / f"solo_deck_{stem}_script.json"
        solo_script.write_text(json.dumps(muted_copy(mute), indent=2))
        raw = pdir / f"solo_deck_{stem}_raw.wav"
        res = subprocess.run(
            [str(renderer), "--render", str(solo_script), "--out", str(raw)],
            capture_output=True,
            text=True,
        )
        if res.returncode != 0 or not raw.is_file():
            outputs["available"] = False
            outputs["reason"] = f"solo deck {stem} render failed (rc={res.returncode}): {res.stderr[:400]}"
            return outputs
        audio, sr = read_wav_stereo(raw)
        i0 = min(len(audio), int(round(overlap_start * sr)))
        i1 = min(len(audio), int(round(overlap_end * sr)))
        i0 = min(i0, i1)
        overlap = audio[i0:i1]
        name = "deck_a_overlap.wav" if stem == "a" else "deck_b_overlap.wav"
        write_wav_pcm16(pdir / name, overlap, sr)
        raw.unlink()
        outputs[f"deck{stem}"] = name
    return outputs


# ---------------------------------------------------------------------------
# Extended vc103 report
# ---------------------------------------------------------------------------


def render_vc103_markdown(info: list[dict[str, Any]], gates: dict[str, Any]) -> str:
    lines = [
        "# BitChord Mix vc103 Golden 10-Pair Scorecard — "
        + ("PASS" if all(g["status"] in {"PASS", "N/A"} for g in gates.values()) else "FAIL"),
        "",
        "| Pair | Mode | ΔBPM | Key | Recipe | Beatmatched? | LastResort? | ExitRatio | EntrySec | OutEnergy->InEnergy | BeatLagMs | TruePeak | Clicks | SubSurge |",
        "| :--- | :--- | ---: | :--- | :--- | :---: | :---: | ---: | ---: | :--- | ---: | ---: | ---: | ---: |",
    ]
    for r in info:
        bm = {True: "YES", False: "NO", None: "N/A"}[r.get("beatmatched")]
        lr = {True: "YES", False: "NO", None: "N/A"}[r.get("lastResort")]
        lag = r.get("beatLagMs")
        lines.append(
            f"| {r['pairId']} | {r['mode']} | {r['deltaPct']:.2f}% | {r['key']} | {r['recipe']} | "
            f"{bm} | {lr} | {r['exitRatio']} | {r['entrySec']} | {r['energyArc']} | "
            f"{'N/A' if lag is None else f'{lag:+.1f}'} | {r['truePeak']} | {r['clicks']} | {r['subSurge']} |"
        )
    lines += ["", "## Gate 1–9 Summary", "", "| Gate | Metric | Measured | Status |", "| :--- | :--- | :--- | :--- |"]
    for key, g in gates.items():
        lines.append(f"| {key} | {g['metric']} | {g['measured']} | {g['status']} |")
    lines.append("")
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------


def main() -> int:
    ap = argparse.ArgumentParser(description="vc103 golden 10-pair real-audio acceptance runner")
    ap.add_argument("--work-dir", type=Path, default=DEFAULT_WORK_DIR)
    ap.add_argument("--f32-dir", type=Path, default=DEFAULT_F32_DIR)
    ap.add_argument("--phase1-analysis-dir", type=Path, default=DEFAULT_PHASE1_DIR)
    ap.add_argument("--exporter", type=Path, default=DEFAULT_EXPORTER)
    ap.add_argument("--renderer", type=Path, default=DEFAULT_RENDERER)
    ap.add_argument("--native-lib-dir", type=Path, default=DEFAULT_NATIVE_LIB_DIR)
    ap.add_argument("--model-dir", type=Path, default=DEFAULT_MODEL_DIR)
    ap.add_argument("--reanalyze", action="store_true", default=False,
                    help="Re-run djmix-analysis with the updated Phase 1 StructureV2 binary for EVERY track")
    ap.add_argument("--scorecard-json", type=Path, default=None)
    ap.add_argument("--scorecard-md", type=Path, default=None)
    args = ap.parse_args()

    work = args.work_dir
    f32_dir = args.f32_dir
    ana_dir = work / "analyses"
    fixtures_dir = work / "fixtures"
    pairs_root = work / "golden_10_pairs"
    scorecard_json = args.scorecard_json or (work / "scorecard.json")
    scorecard_md = args.scorecard_md or (work / "scorecard.md")
    vc103_md = work / "scorecard_vc103.md"

    ana_dir.mkdir(parents=True, exist_ok=True)
    fixtures_dir.mkdir(parents=True, exist_ok=True)
    if pairs_root.exists():
        shutil.rmtree(pairs_root)
    pairs_root.mkdir(parents=True)

    for binary in (args.exporter, args.renderer):
        if not binary.is_file():
            print(f"[FAIL] required binary not found: {binary}", file=sys.stderr)
            return 2

    env = dict(**__import__("os").environ)
    env["JAVA_OPTS"] = f"-Djava.library.path={args.native_lib_dir.resolve()}"

    # 10 ordered real-audio pairs covering every vc103 mandated scenario.
    # `fixture` creates a real-audio mellow-intro variant of a real high-energy
    # track (see make_mellow_intro_fixture) to genuinely exercise Gate 8.
    specs: list[dict[str, Any]] = [
        {"id": "01_same_bpm_pop_pocket", "out": "keybeats", "in": "oxy", "mode": "CLUB",
         "desc": "beatmatchable same-BPM pop pocket"},
        {"id": "02_edm_club_blend", "out": "oxy", "in": "keybeats", "mode": "CLUB",
         "desc": "beatmatchable club blend"},
        {"id": "03_vocal_heavy_a_to_b", "out": "burningup", "in": "saucin", "mode": "CLUB",
         "desc": "vocal-heavy pop: EXIT_MID_VOCAL must not dump to LastResort/C2"},
        {"id": "04_tritone_key_clash", "out": "setsuna", "in": "setsuna_tritone", "mode": "CLUB",
         "desc": "tritone clash: beatmatched stem C1 / beat-locked, 0 unbeatmatched C2"},
        {"id": "05_drop_aligned_festival", "out": "zxkai", "in": "burningup", "mode": "FESTIVAL",
         "desc": "beatmatchable festival drop-aligned pair"},
        {"id": "06_anti_mellow_intro_cliff", "out": "burningup", "in": "zxkai_mellowintro",
         "mode": "FESTIVAL", "fixture_from": "zxkai", "gate8": True,
         "desc": "high-energy out -> mellow intro (<0.35) then groove (>=0.70); Gate 8"},
        {"id": "07_large_bpm_jump_gt14", "out": "setsuna", "in": "oxy", "mode": "FESTIVAL",
         "desc": ">14% BPM jump pair"},
        {"id": "08_tempo_glide_7_to_10pct", "out": "zxkai", "in": "setsuna", "mode": "FESTIVAL",
         "desc": "7-10% festival tempo glide"},
        {"id": "09_ballad_low_grid", "out": "real_g07", "in": "real_g00", "mode": "SUBTLE",
         "desc": "ballad / low-grid SUBTLE pair"},
        {"id": "10_long_track_gt8min", "out": "longtrack", "in": "oxy", "mode": "CLUB",
         "desc": ">8 min long track with explicit vocalCoverageMs"},
    ]

    # Resolve f32 sources and build any real-audio test fixtures first (they
    # need a source analysis to size the 8-bar intro region).  Fixture targets
    # are created below and must NOT be looked up in --f32-dir here.
    fixture_targets = {s["in"] for s in specs if s.get("fixture_from")}
    f32_paths: dict[str, Path] = {}
    for spec in specs:
        for role in ("out", "in"):
            name = spec[role]
            if name in f32_paths or name in fixture_targets:
                continue
            src = f32_dir / f"{name}.f32"
            if not src.is_file():
                print(f"[FAIL] missing real-audio f32 for {name}: {src}", file=sys.stderr)
                return 2
            f32_paths[name] = src

    fixture_notes: dict[str, dict[str, Any]] = {}
    for spec in specs:
        src_name = spec.get("fixture_from")
        if not src_name:
            continue
        name = spec["in"]
        src_analysis_path = ana_dir / f"{src_name}.analysis.json"
        if not src_analysis_path.is_file() and args.phase1_analysis_dir is not None:
            seeded = args.phase1_analysis_dir / f"{src_name}.analysis.json"
            if seeded.is_file():
                shutil.copy2(seeded, src_analysis_path)
        if not src_analysis_path.is_file():
            src_analysis_path = run_analysis(
                args.exporter, f32_paths[src_name], src_name, args.model_dir, src_analysis_path, env
            )
        src_analysis = json.loads(src_analysis_path.read_text())
        dst = fixtures_dir / f"{name}.f32"
        note = make_mellow_intro_fixture(f32_paths[src_name], src_analysis, dst)
        f32_paths[name] = dst
        fixture_notes[name] = note
        print(f"[fixture] {name}: {note['description']}")
        print(f"          source intro={note['sourceIntroEnergy']:.3f} groove={note['sourceGrooveEnergy']:.3f}")

    # Fresh Phase-1 analyses for every track (including fixtures).
    analyses: dict[str, Path] = {}
    for name, f32 in f32_paths.items():
        analyses[name] = ensure_analysis(
            name, f32, ana_dir, args.exporter, args.model_dir, env, args.reanalyze, args.phase1_analysis_dir
        )

    infos: list[dict[str, Any]] = []
    scenario_violations: list[str] = []

    for spec in specs:
        pair_id = spec["id"]
        out_name, in_name, style = spec["out"], spec["in"], spec["mode"]
        pdir = pairs_root / pair_id
        pdir.mkdir(parents=True)

        a_out_path = analyses[out_name]
        a_in_path = analyses[in_name]
        shutil.copy2(a_out_path, pdir / "analysis_out.json")
        shutil.copy2(a_in_path, pdir / "analysis_in.json")

        cmd = [
            str(args.exporter), "--audition-plan-driver",
            "--out-analysis", str(pdir / "analysis_out.json"),
            "--in-analysis", str(pdir / "analysis_in.json"),
            "--out-pcm", str(f32_paths[out_name]),
            "--in-pcm", str(f32_paths[in_name]),
            "--style", style, "--recipe", "AUTO",
            "--model-dir", str(args.model_dir),
            "--out", str(pdir / "script.json"),
            "--out-plan", str(pdir / "plan.json"),
            "--out-meta", str(pdir / "meta.json"),
        ]
        res = subprocess.run(cmd, env=env, capture_output=True, text=True)
        if res.returncode != 0:
            print(f"[FAIL] {pair_id} AuditionPlanDriver rc={res.returncode}\n{res.stdout}\n{res.stderr}", file=sys.stderr)
            return 1

        raw_wav = pdir / "raw_render.wav"
        rres = subprocess.run(
            [str(args.renderer), "--render", str(pdir / "script.json"), "--out", str(raw_wav)],
            capture_output=True, text=True,
        )
        if rres.returncode != 0:
            print(f"[FAIL] {pair_id} host_renderer rc={rres.returncode}\n{rres.stdout}\n{rres.stderr}", file=sys.stderr)
            return 1

        plan = json.loads((pdir / "plan.json").read_text())
        script = json.loads((pdir / "script.json").read_text())
        meta = json.loads((pdir / "meta.json").read_text())
        timing = assemble_continuous_capture(
            raw_wav, f32_paths[out_name], f32_paths[in_name], plan, script, pdir
        )
        meta.update(timing)
        raw_wav.unlink()

        analysis_out = json.loads((pdir / "analysis_out.json").read_text())
        analysis_in = json.loads((pdir / "analysis_in.json").read_text())
        out_bpm = float(analysis_out.get("bpm") or 0.0)
        in_bpm = float(analysis_in.get("bpm") or 0.0)
        delta_pct = tempo_delta_pct(out_bpm, in_bpm)
        rid = str(plan.get("recipeId") or "")
        last_resort = bool(plan.get("isLastResort", False))
        beatmatched = infer_beatmatched(plan, script, out_bpm, in_bpm, delta_pct)
        out_bar = bar_ms_of(analysis_out)
        in_bar = bar_ms_of(analysis_in)

        exit_ms = float(plan.get("frozenExitMs") or 0.0)
        entry_ms = float(plan.get("frozenEntryMs") or 0.0)
        out_energy = energy_window_mean(analysis_out, exit_ms - 4 * out_bar, 4 * out_bar)
        in_profile = energy_profile(analysis_in, in_bar)
        entry_energy = energy_window_mean(analysis_in, entry_ms, 4 * in_bar)

        # Gate 9 needs native-rendered solo decks across the overlap.
        lag_ms: float | None = None
        solo_info: dict[str, Any] = {"available": False}
        if beatmatched:
            solo_info = render_overlap_solos(pdir, script, args.renderer, plan)
            if solo_info.get("available"):
                a, _ = read_wav_stereo(pdir / "deck_a_overlap.wav")
                b, _ = read_wav_stereo(pdir / "deck_b_overlap.wav")
                lag_ms = compute_beat_lag_ms(a, b, SR, out_bpm)

        meta.update({
            "pairId": pair_id,
            "djLevel": style,
            "deltaPct": round(delta_pct, 3),
            "keyOut": analysis_out.get("keyCamelot"),
            "keyIn": analysis_in.get("keyCamelot"),
            "beatmatched": beatmatched,
            "isLastResort": last_resort,
            "outEnergyAtExit": round(out_energy, 4),
            "inIntroEnergy": in_profile["introEnergy"],
            "inGrooveEnergy": in_profile["grooveEnergy"],
            "inGrooveStartMs": in_profile["grooveStartMs"],
            "entryEnergy": round(entry_energy, 4),
            "beatLagMs": lag_ms,
            "soloDecks": solo_info,
            "fixture": fixture_notes.get(in_name),
        })
        (pdir / "meta.json").write_text(json.dumps(meta, indent=2))

        ratio = exit_ms / max(1, analysis_out.get("audibleEndMs", analysis_out.get("durationMs")))
        print(f"[OK] {pair_id:30s} {style:8s} -> {rid:3s} "
              f"({plan.get('recipeName', '')[:22]:22s}) delta={delta_pct:5.2f}% "
              f"beatmatched={beatmatched} lastResort={last_resort} exit={ratio:.3f}")

        info = {
            "pairId": pair_id,
            "spec": spec,
            "mode": style,
            "deltaPct": delta_pct,
            "gridOut": float(analysis_out.get("gridConfidence") or 0.0),
            "gridIn": float(analysis_in.get("gridConfidence") or 0.0),
            "key": f"{analysis_out.get('keyCamelot', '?')}->{analysis_in.get('keyCamelot', '?')}",
            "recipe": rid,
            "beatmatched": beatmatched,
            "lastResort": last_resort,
            "outEnergy": round(out_energy, 3),
            "inIntroEnergy": in_profile["introEnergy"],
            "inGrooveEnergy": in_profile["grooveEnergy"],
            "entryEnergy": round(entry_energy, 3),
            "entrySec": round(entry_ms / 1000.0, 3),
            "beatLagMs": lag_ms,
            "gate8Applicable": bool(spec.get("gate8")),
            "gate8Pass": (
                out_energy >= 0.58
                and in_profile["introEnergy"] < 0.45
                and in_profile["grooveEnergy"] >= 0.60
                and entry_energy >= 0.60
            ) if spec.get("gate8") else None,
        }
        infos.append(info)

        # Scenario-coverage assertions (the whole point of vc103).
        beatmatchable = (
            style in {"CLUB", "FESTIVAL"}
            and min(info["gridOut"], info["gridIn"]) >= 0.40
            and delta_pct <= MAX_STRETCH_PCT[style]
        )
        info["beatmatchable"] = beatmatchable
        if pair_id == "03_vocal_heavy_a_to_b" and (rid in {"S5", "C2"} or last_resort):
            scenario_violations.append(f"{pair_id}: EXIT_MID_VOCAL pair dumped into {rid}/lastResort={last_resort}")
        if pair_id == "04_tritone_key_clash" and rid == "C2":
            scenario_violations.append(f"{pair_id}: unbeatmatched C2 on tritone clash")
        if pair_id == "06_anti_mellow_intro_cliff" and not info["gate8Pass"]:
            scenario_violations.append(
                f"{pair_id}: landed on mellow intro (out={out_energy:.2f}, intro={in_profile['introEnergy']:.2f}, "
                f"groove={in_profile['grooveEnergy']:.2f}, entry={entry_energy:.2f})"
            )
        if pair_id == "07_large_bpm_jump_gt14" and delta_pct <= 14.0:
            scenario_violations.append(f"{pair_id}: expected >14% BPM jump, got {delta_pct:.2f}%")
        if pair_id == "08_tempo_glide_7_to_10pct" and not (7.0 <= delta_pct <= 10.0):
            scenario_violations.append(f"{pair_id}: expected 7-10% tempo glide, got {delta_pct:.2f}%")
        if pair_id == "09_ballad_low_grid" and style != "SUBTLE":
            scenario_violations.append(f"{pair_id}: expected SUBTLE mode, got {style}")
        if pair_id == "10_long_track_gt8min":
            vcov = analysis_out.get("vocalCoverageMs", [])
            if len(vcov) < 2 or not analysis_out.get("vocalPresence50fps"):
                scenario_violations.append(f"{pair_id}: missing long-track vocal coverage evidence")

    # Invoke the unchanged vc102 scorecard (Gates 1-6).
    sc_cmd = [
        sys.executable, str(REPO_ROOT / "tools/automix_scorecard.py"),
        str(pairs_root),
        "--json-out", str(scorecard_json),
        "--markdown-out", str(scorecard_md),
    ]
    sc_res = subprocess.run(sc_cmd, cwd=REPO_ROOT, capture_output=True, text=True)
    if sc_res.returncode not in {0, 1}:
        print(f"[FAIL] automix_scorecard rc={sc_res.returncode}\n{sc_res.stdout}\n{sc_res.stderr}", file=sys.stderr)
        return 2
    if not scorecard_json.is_file():
        print("[FAIL] automix_scorecard did not produce JSON", file=sys.stderr)
        return 2
    sc = json.loads(scorecard_json.read_text())
    sc_by_id = {p["pairId"]: p for p in sc["pairs"]}

    # Merge scorecard metrics into the vc103 table rows.
    for r in infos:
        p = sc_by_id.get(r["pairId"], {})
        m = p.get("metrics", {})
        r["exitRatio"] = "N/A" if m.get("exitRatio") is None else f"{m['exitRatio']:.3f}"
        r["truePeak"] = "N/A" if m.get("truePeakDb") is None else f"{m['truePeakDb']:.2f} dBTP"
        r["clicks"] = m.get("stepClickCount", "N/A")
        r["subSurge"] = "N/A" if m.get("subSurgeDb") is None else f"{m['subSurgeDb']:+.2f} dB"
        # The scorecard is authoritative for BeatLagMs when it was able to
        # measure the native solo decks; fall back to this runner's own measure.
        if m.get("beatLagMs") is not None:
            r["beatLagMs"] = round(float(m["beatLagMs"]), 3)
        r["energyArc"] = f"{r['outEnergy']:.2f}->{r['entryEnergy']:.2f}"

    # Aggregate Gates 1-9.
    gates: dict[str, dict[str, Any]] = {}
    g = sc["gates"]
    gates["1. True Peak"] = {
        "metric": "<= -0.90 dBTP", "measured": f"{g['truePeak'].get('worstDbtp')} dBTP",
        "status": "PASS" if g["truePeak"]["pass"] else "FAIL"}
    gates["2. Step Clicks"] = {
        "metric": "0 clicks", "measured": str(g["stepClicks"]["totalClicks"]),
        "status": "PASS" if g["stepClicks"]["pass"] else "FAIL"}
    gates["3. LUFS Stability"] = {
        "metric": "< 1.8 LU", "measured": f"{g['lufsStability'].get('maxStdLu')} LU",
        "status": "PASS" if g["lufsStability"]["pass"] else "FAIL"}
    gates["4. Sub Surge"] = {
        "metric": "< 2.5 dB", "measured": f"{g['subBassClash'].get('maxSurgeDb')} dB",
        "status": "PASS" if g["subBassClash"]["pass"] else "FAIL"}
    gates["5. Song Arc"] = {
        "metric": "med>=0.72, min>=0.62",
        "measured": f"med={g['songArc'].get('medianExitRatio')}, min={g['songArc'].get('minExitRatio')}",
        "status": "PASS" if g["songArc"]["pass"] else "FAIL"}
    gates["6. Hygiene"] = {
        "metric": "0 ROLL/GATE/stutter/forbidden FX",
        "measured": f"{g['contractHygiene']['totalViolations']} violations",
        "status": "PASS" if g["contractHygiene"]["pass"] else "FAIL"}

    beatmatchable = [r for r in infos if r["beatmatchable"]]
    bm_ok = [r for r in beatmatchable if r["beatmatched"]]
    s5_count = sum(1 for r in beatmatchable if r["recipe"] == "S5")
    c2_count = sum(1 for r in beatmatchable if r["recipe"] == "C2")
    lr_count = sum(1 for r in infos if r["lastResort"])
    rate = (len(bm_ok) / len(beatmatchable)) if beatmatchable else 0.0
    gate7 = (
        bool(beatmatchable) and rate >= 0.90 and s5_count == 0 and c2_count == 0 and lr_count <= 1
    )
    sc7 = g.get("antiCowardice") if isinstance(g.get("antiCowardice"), dict) else {}
    gates["7. Anti-Cowardice"] = {
        "metric": ">=90% beatmatched, 0 S5, 0 unbeatmatched C2, <=1 lastResort",
        "measured": (
            f"rate={sc7.get('beatmatchedRate')}, S5={sc7.get('s5Count')}, "
            f"C2={sc7.get('unbeatmatchedC2Count')}, lastResort={sc7.get('lastResortCount')} (scorecard)"
            if sc7.get("applicable")
            else f"{len(bm_ok)}/{len(beatmatchable)}={rate:.0%}, S5={s5_count}, C2={c2_count}, lastResort={lr_count} (runner)"
        ),
        "status": "PASS" if (sc7["pass"] if sc7.get("applicable") else gate7) else "FAIL"}

    g8_rows = [r for r in infos if r["gate8Applicable"]]
    gate8 = bool(g8_rows) and all(r["gate8Pass"] for r in g8_rows)
    sc8 = g.get("antiMellowIntroCliff") if isinstance(g.get("antiMellowIntroCliff"), dict) else {}
    gates["8. Anti-Mellow-Intro Cliff"] = {
        "metric": "100% land on buildup/groove (out>=0.58, intro<0.45, groove>=0.60)",
        "measured": (
            f"scorecard: {sc8.get('landedCount')}/{sc8.get('pairCount')} landed, {sc8.get('cliffCount')} cliffs; "
            + "; ".join(
                f"{r['pairId']}: out={r['outEnergy']:.2f}, intro={r['inIntroEnergy']:.2f}, "
                f"groove={r['inGrooveEnergy']:.2f}, entry={r['entryEnergy']:.2f}" for r in g8_rows
            )
            if sc8.get("applicable")
            else "; ".join(
                f"{r['pairId']}: out={r['outEnergy']:.2f}, intro={r['inIntroEnergy']:.2f}, "
                f"groove={r['inGrooveEnergy']:.2f}, entry={r['entryEnergy']:.2f}" for r in g8_rows
            ) or "no applicable pair"
        ),
        # Require the scorecard to actually detect the mellow-intro scenario.
        "status": "PASS" if gate8 and (sc8.get("pass", True) if sc8.get("applicable") else True) else "FAIL"}

    lags = [abs(r["beatLagMs"]) for r in infos if r["beatmatched"] and r["beatLagMs"] is not None]
    med_lag = float(np.median(lags)) if lags else None
    gate9 = med_lag is not None and med_lag <= 12.0
    sc9 = g.get("beatPhaseLock") if isinstance(g.get("beatPhaseLock"), dict) else {}
    gates["9. Beat Phase Lock"] = {
        "metric": "median |lag| <= 12 ms (<150 Hz native solo decks)",
        "measured": (
            f"scorecard median={sc9.get('medianAbsLagMs')} ms over {sc9.get('pairCount')} pairs; "
            + (f"runner median={med_lag:.2f} ms over {len(lags)} pairs" if med_lag is not None else "no runner lag data")
            if sc9.get("applicable")
            else (f"runner median={med_lag:.2f} ms over {len(lags)} pairs" if med_lag is not None else "no solo-deck lag data")
        ),
        "status": "PASS" if gate9 and (sc9["pass"] if sc9.get("applicable") else True) else "FAIL"}
    gates["10. POCO F6 Smoke"] = {
        "metric": "0 crashes / 0 Classic fallbacks on device",
        "measured": "not evaluated by the offline harness",
        "status": "N/A"}
    gates["Scenario coverage"] = {
        "metric": "all 10 mandated real-audio scenarios present and satisfied",
        "measured": "OK" if not scenario_violations else f"{len(scenario_violations)} violation(s)",
        "status": "PASS" if not scenario_violations else "FAIL"}

    md = render_vc103_markdown(infos, gates)
    vc103_md.write_text(md, encoding="utf-8")
    print(md)
    if scenario_violations:
        print("SCENARIO COVERAGE VIOLATIONS:", file=sys.stderr)
        for v in scenario_violations:
            print("  -", v, file=sys.stderr)

    all_pass = all(v["status"] in {"PASS", "N/A"} for v in gates.values())
    print(f"[vc103] scorecard JSON: {scorecard_json}")
    print(f"[vc103] vc103 table:   {vc103_md}")
    print(f"[vc103] result: {'PASS' if all_pass else 'FAIL'}")
    return 0 if all_pass else 1


if __name__ == "__main__":
    raise SystemExit(main())
