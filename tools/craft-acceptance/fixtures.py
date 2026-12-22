#!/usr/bin/env python3
"""Deterministic synthetic host fixtures for the Craft acceptance checks.

These fixtures are generated on the test host at run time; no audio is stored in git.
They exist to exercise the real engine end to end (--add-craft, planner, compiler,
native renderer) where a real recording is missing or where a controlled clash/loop/drop
condition is required.  Results from them are reported as FIXTURE verification, never
as real-track verification.
"""
from __future__ import annotations

import json
import math
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Sequence, Tuple

import numpy as np

from craft_pcm import bandpass, stereo_content_hash, write_wav_pcm16

SR = 48_000


# ---------------------------------------------------------------------------
# Synthesis primitives
# ---------------------------------------------------------------------------

def _chord_chroma(notes: Sequence[int]) -> List[float]:
    v = np.zeros(12, dtype=np.float64)
    for n in notes:
        v[n % 12] = 1.0
    norm = float(np.sqrt(np.dot(v, v)))
    if norm > 0:
        v /= norm
    return [round(float(x), 6) for x in v]


def _add_sine_layer(buf: np.ndarray, sr: int, start: int, n: int, t_abs: np.ndarray,
                    freqs: Sequence[float], amp: float, phases: Optional[Sequence[float]] = None) -> None:
    if amp <= 0.0 or not freqs:
        return
    env = np.ones(n, dtype=np.float64)
    fade = min(n // 2, int(0.005 * sr))
    if fade > 0:
        ramp = np.linspace(0.0, 1.0, fade, endpoint=False)
        env[:fade] *= ramp
        env[-fade:] *= ramp[::-1]
    acc = np.zeros(n, dtype=np.float64)
    for i, f in enumerate(freqs):
        ph = 0.0 if phases is None else float(phases[i % len(phases)])
        acc += np.sin(2.0 * np.pi * float(f) * t_abs + ph)
    acc *= (amp / max(1, len(freqs))) * env
    end = min(buf.shape[0], start + n)
    m = end - start
    if m <= 0:
        return
    buf[start:end, 0] += acc[:m] * 0.98
    buf[start:end, 1] += acc[:m] * 1.02


def _add_kick(buf: np.ndarray, sr: int, at: int, amp: float, freq: float = 55.0, seed: int = 0, decay: float = 0.055) -> None:
    if amp <= 0.0:
        return
    n = int(0.20 * sr)
    end = min(buf.shape[0], at + n)
    m = end - at
    if m <= 0:
        return
    t = np.arange(m, dtype=np.float64) / sr
    env = np.exp(-t / decay)
    # Pitch drop from ~1.6x to base gives a clear downbeat transient.
    phase = 2.0 * np.pi * (freq * t + freq * 0.35 * (1.0 - np.exp(-t / 0.025)) * 0.025)
    body = np.sin(phase) * env
    rng = np.random.default_rng(seed + at)
    click = rng.standard_normal(m) * np.exp(-t / 0.002) * 0.15
    x = (body + click) * amp
    buf[at:end, 0] += x
    buf[at:end, 1] += x


def _add_hat(buf: np.ndarray, sr: int, at: int, amp: float, seed: int) -> None:
    if amp <= 0.0:
        return
    n = int(0.035 * sr)
    end = min(buf.shape[0], at + n)
    m = end - at
    if m <= 0:
        return
    rng = np.random.default_rng(seed)
    noise = rng.standard_normal(m)
    # High-pass: two first-differences keep this mostly above 4 kHz.
    hp = np.diff(noise, prepend=0.0)
    hp = np.diff(hp, prepend=0.0)
    t = np.arange(m, dtype=np.float64) / sr
    env = np.exp(-t / 0.006)
    x = hp * env * amp
    # Slight stereo spread so the renderer's stereo path is exercised.
    buf[at:end, 0] += x * 0.95
    buf[at:end, 1] += x * 1.05


def _add_snare(buf: np.ndarray, sr: int, at: int, amp: float, seed: int) -> None:
    if amp <= 0.0:
        return
    n = int(0.12 * sr)
    end = min(buf.shape[0], at + n)
    m = end - at
    if m <= 0:
        return
    rng = np.random.default_rng(seed + 77)
    noise = rng.standard_normal(m)
    hp = np.diff(noise, prepend=0.0)
    t = np.arange(m, dtype=np.float64) / sr
    env = np.exp(-t / 0.035)
    tone = np.sin(2.0 * np.pi * 185.0 * t) * np.exp(-t / 0.02)
    x = (hp * 0.5 + tone * 0.4) * env * amp
    buf[at:end, 0] += x
    buf[at:end, 1] += x


def synth_track(bars: int, bpm: float, seed: int,
                bar_spec: Callable[[int, float], Dict[str, Any]]) -> Tuple[np.ndarray, float]:
    """Render a deterministic stereo track; returns float64 (frames, 2) and bar duration sec."""
    beat_sec = 60.0 / bpm
    bar_sec = 4.0 * beat_sec
    total = int(round(bars * bar_sec * SR))
    buf = np.zeros((total, 2), dtype=np.float64)
    rng = np.random.default_rng(seed)
    # Per-track deterministic phases for sine layers.
    base_phases = rng.uniform(0.0, 2.0 * np.pi, size=64)
    for bar in range(bars):
        start = int(round(bar * bar_sec * SR))
        end = min(total, int(round((bar + 1) * bar_sec * SR)))
        n = end - start
        if n <= 0:
            continue
        t_abs = (start + np.arange(n, dtype=np.float64)) / SR
        spec = bar_spec(bar, bar_sec)
        _add_sine_layer(buf, SR, start, n, t_abs, spec.get("pad", []), spec.get("pad_amp", 0.0), base_phases)
        _add_sine_layer(buf, SR, start, n, t_abs, spec.get("body", []), spec.get("body_amp", 0.0), base_phases[12:])
        _add_sine_layer(buf, SR, start, n, t_abs, spec.get("vocal", []), spec.get("vocal_amp", 0.0), base_phases[24:])
        if spec.get("sub_amp", 0.0) > 0.0:
            _add_sine_layer(buf, SR, start, n, t_abs, [spec.get("sub_hz", 55.0)], spec["sub_amp"], [0.0])
        beat_len = beat_sec * SR
        for b in spec.get("kick_beats", []):
            _add_kick(buf, SR, start + int(round(b * beat_len)), spec.get("kick_amp", 0.0),
                      spec.get("kick_hz", 55.0), seed + bar * 31, decay=spec.get("kick_decay", 0.055))
        for b in spec.get("snare_beats", []):
            _add_snare(buf, SR, start + int(round(b * beat_len)), spec.get("snare_amp", 0.0), seed + bar * 17)
        for pos in spec.get("hat_positions", []):
            at = start + int(round(pos * bar_sec * SR / 16.0))
            _add_hat(buf, SR, at, spec.get("hat_amp", 0.0), seed * 100003 + bar * 97 + int(pos))
    peak = float(np.max(np.abs(buf))) if buf.size else 0.0
    if peak > 0.80:
        buf *= 0.72 / peak
    return buf, bar_sec


# ---------------------------------------------------------------------------
# Base TrackAnalysisV3 construction (craft features come from --add-craft)
# ---------------------------------------------------------------------------

def _section(bar: int, end_bar: int, bar_ms: float, kind: str, energy: float = .8,
             vocal: float = 0.0, bass: float = .8) -> Dict[str, Any]:
    return {
        "startMs": int(round(bar * bar_ms)), "endMs": int(round(end_bar * bar_ms)),
        "startBar": bar, "endBar": end_bar, "type": kind, "confidence": .95,
        "familyId": 0, "repeatIndex": 0, "energy": energy, "vocal": vocal, "bass": bass,
        "loopable": True, "lufs": -14.0, "onsetRate": 3.0,
    }


def build_base_analysis(track_id: str, decoded: np.ndarray, bpm: float,
                        key_camelot: str, key_confidence: float,
                        per_beat_chroma: List[List[float]],
                        vocal50: List[float],
                        sections: List[Dict[str, Any]],
                        drops: Optional[List[Dict[str, Any]]] = None,
                        phrases_bars: Optional[Sequence[int]] = None,
                        min_safe_exit_ms: Optional[int] = None,
                        audible_end_ms: Optional[int] = None) -> Dict[str, Any]:
    frames = int(decoded.shape[0])
    duration_ms = int(round(frames * 1000.0 / SR))
    beat_sec = 60.0 / bpm
    bar_ms = 4.0 * beat_sec * 1000.0
    bars = int(round(duration_ms / bar_ms))
    beats_ms = [int(round(k * beat_sec * 1000.0)) for k in range(int(bars * 4)) if round(k * beat_sec * 1000.0) < duration_ms]
    downbeats_ms = [int(round(b * bar_ms)) for b in range(bars) if round(b * bar_ms) < duration_ms]
    # Ensure per-beat arrays match the beat count.
    n_beats = len(beats_ms)
    if len(per_beat_chroma) < n_beats:
        per_beat_chroma = list(per_beat_chroma) + [per_beat_chroma[-1]] * (n_beats - len(per_beat_chroma))
    per_beat_chroma = per_beat_chroma[:n_beats]
    mono = (decoded[:, 0].astype(np.float64) + decoded[:, 1].astype(np.float64)) * 0.5
    rms_total = float(np.sqrt(np.mean(mono * mono))) if mono.size else 0.0
    lufs = round(20.0 * math.log10(max(rms_total, 1e-6)), 3)
    # Per-beat sub-bass (<150 Hz) RMS in dBFS.
    sub = bandpass(mono.astype(np.float32), SR, None, 150.0)
    sub_db: List[float] = []
    for i, ms in enumerate(beats_ms):
        nxt = beats_ms[i + 1] if i + 1 < len(beats_ms) else duration_ms
        a = max(0, int(ms * SR / 1000))
        b = min(frames, int(nxt * SR / 1000))
        if b <= a:
            sub_db.append(-90.0)
        else:
            seg = sub[a:b].astype(np.float64)
            sub_db.append(round(20.0 * math.log10(max(float(np.sqrt(np.mean(seg * seg))), 1e-9)), 3))
    # Short-term loudness curve in the planner's convention: 3 s windows at a 1 s hop,
    # index s covering [s*1000, s*1000+3000) ms (centered s*1000+1500), which is how
    # TrackAnalysisV3.shortTermLufsAt samples it ((ms-1500)/1000) and how real analyses
    # are shaped (length ~= durationSec-2). Emitting 1 s windows here sampled the
    # envelope simulation 1.5 s stale, corrupting its pre/post baselines at drops.
    secs = max(1, int(math.ceil(duration_ms / 1000.0)) - 2)
    st: List[float] = []
    for s in range(secs):
        a = max(0, int(s * SR))
        b = min(frames, int((s + 3) * SR))
        if b <= a:
            st.append(lufs)
        else:
            seg = mono[a:b]
            st.append(round(20.0 * math.log10(max(float(np.sqrt(np.mean(seg * seg))), 1e-6)), 3))
    vocal_len = int(math.ceil(duration_ms / 20.0))
    if len(vocal50) < vocal_len:
        vocal50 = list(vocal50) + [vocal50[-1] if vocal50 else 0.0] * (vocal_len - len(vocal50))
    vocal50 = [round(float(x), 4) for x in vocal50[:vocal_len]]
    phrase_bars = list(phrases_bars) if phrases_bars is not None else list(range(0, bars + 1, 8))
    phrases = [{"timeMs": int(round(b * bar_ms)), "barIndex": b, "confidence": 1.0, "isReanchor": False}
               for b in phrase_bars if b * bar_ms < duration_ms]
    structure = {
        "sections": sections,
        "phrases": phrases,
        "builds": [],
        "drops": drops or [],
        "breakdowns": [],
        "chorusFamilies": [],
        "phraseLenBars": 8,
        "phraseAnchorBar": 0,
        "phraseConfidence": .95,
        "labelConfidence": .9,
        "mode": "",
        "mood": "",
        "barChroma12": [],
        "stemBarChroma": [],
        "barGridMs": downbeats_ms,
        "structurePass": None,
    }
    return {
        "schema": 3,
        "trackId": track_id,
        "contentHash": stereo_content_hash(decoded),
        "durationMs": duration_ms,
        "analysisLevel": "FULL",
        "bpm": bpm,
        "gridConfidence": .95,
        "beatsMs": beats_ms,
        "downbeatsMs": downbeats_ms,
        "keyCamelot": key_camelot,
        "keyConfidence": key_confidence,
        "integratedLufs": lufs,
        "shortTermLufsCurve": st,
        "energyCurve": [1.0] * secs,
        "vocalPresence50fps": vocal50,
        "structure": structure,
        "silentIntroEndMs": 0,
        "audibleEndMs": audible_end_ms if audible_end_ms is not None else duration_ms,
        "modelVersions": {"beat": "fixture", "structure": "fixture", "vocal": "fixture"},
        "vocalCoverageMs": [{"startMs": 0, "endMs": duration_ms}],
        "beatsPerBar": 4,
        "perBeatSubBassRmsDb": sub_db,
        "perBeatChroma": per_beat_chroma,
        "perBeatBassChroma": [],
        "phraseSpans": [],
        "lyricSpans": [],
        "minSafeExitMs": min_safe_exit_ms if min_safe_exit_ms is not None else int(round(duration_ms * .8)),
        "recommendedCueInMs": 0,
        "breathPocketsMs": [],
        "loudSectionP90Lufs": lufs,
        "pickupTimeMs": None,
        "beatsWholeTrack": True,
    }


def _write_track(out_dir: Path, track_id: str, stereo: np.ndarray) -> Tuple[Path, np.ndarray]:
    wav_path = out_dir / f"{track_id}.wav"
    decoded = write_wav_pcm16(wav_path, SR, stereo)
    return wav_path, decoded


def _vocal50_from_fn(duration_ms: int, fn: Callable[[float], float]) -> List[float]:
    n = int(math.ceil(duration_ms / 20.0))
    return [round(float(max(0.0, min(1.0, fn(i * 0.020)))), 4) for i in range(n)]


def _write_json(path: Path, obj: Dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(obj, separators=(",", ":")), encoding="utf-8")


# ---------------------------------------------------------------------------
# Fixture pair builders
# ---------------------------------------------------------------------------

BPM = 120.0
BARS = 80
BAR_MS = 4.0 * 60000.0 / BPM  # 2000 ms


def _steady_sections(vocal_from_bar: int = 24, chorus_bar: int = 24) -> List[Dict[str, Any]]:
    return [
        _section(0, 8, BAR_MS, "INTRO", energy=.75, vocal=0.0, bass=.8),
        _section(8, 24, BAR_MS, "VERSE", energy=.8, vocal=0.0, bass=.8),
        _section(chorus_bar, 40, BAR_MS, "CHORUS", energy=.85, vocal=.6, bass=.85),
        _section(40, 56, BAR_MS, "VERSE", energy=.8, vocal=.2, bass=.8),
        _section(56, 60, BAR_MS, "CHORUS", energy=.85, vocal=.6, bass=.85),
        _section(60, 80, BAR_MS, "OUTRO", energy=.8, vocal=.2, bass=.8),
    ]


def make_key_clash_pair(out_dir: Path) -> Dict[str, Any]:
    """A/B same tempo & straight groove, keys 3 Camelot steps apart, clashing semitone chroma."""
    out_dir.mkdir(parents=True, exist_ok=True)
    chord_a = [220.0, 329.63, 440.0]
    chord_b = [233.08, 349.23, 466.16]
    body_a = [220.0, 330.0, 440.0, 660.0, 880.0, 1320.0, 1760.0, 2640.0]
    body_b = [233.08, 349.23, 466.16, 699.0, 932.0, 1398.0, 1864.0, 2796.0]

    def spec_a(bar: int, bar_sec: float) -> Dict[str, Any]:
        return {
            "pad": chord_a, "pad_amp": .35, "body": body_a, "body_amp": .28,
            "sub_hz": 55.0, "sub_amp": .30,
            "kick_beats": [0, 1, 2, 3], "kick_amp": .42,
            "hat_positions": [0, 4, 8, 12], "hat_amp": .18,
        }

    def spec_b(bar: int, bar_sec: float) -> Dict[str, Any]:
        return {
            "pad": chord_b, "pad_amp": .35, "body": body_b, "body_amp": .28,
            "sub_hz": 58.27, "sub_amp": .30,
            "kick_beats": [0, 1, 2, 3], "kick_amp": .42,
            "hat_positions": [0, 4, 8, 12], "hat_amp": .18,
        }

    a_st, _ = synth_track(BARS, BPM, 101, spec_a)
    b_st, _ = synth_track(BARS, BPM, 202, spec_b)
    a_wav, a_dec = _write_track(out_dir, "key_a", a_st)
    b_wav, b_dec = _write_track(out_dir, "key_b", b_st)
    chroma_a = [_chord_chroma([0]) for _ in range(int(BARS * 4))]
    chroma_b = [_chord_chroma([1]) for _ in range(int(BARS * 4))]
    dur_ms = int(round(a_dec.shape[0] * 1000.0 / SR))
    a_base = build_base_analysis("key_a", a_dec, BPM, "8A", .92, chroma_a,
                                 [0.0] * int(math.ceil(dur_ms / 20.0)), _steady_sections())
    b_base = build_base_analysis("key_b", b_dec, BPM, "11A", .92, chroma_b,
                                 [0.0] * int(math.ceil(dur_ms / 20.0)), _steady_sections())
    a_json, b_json = out_dir / "key_a.base.json", out_dir / "key_b.base.json"
    _write_json(a_json, a_base)
    _write_json(b_json, b_base)
    return {"name": "key_clash", "out_id": "key_a", "in_id": "key_b",
            "out_wav": a_wav, "in_wav": b_wav, "out_base": a_json, "in_base": b_json,
            "expected_mask": "keyClash"}


def make_groove_clash_pair(out_dir: Path) -> Dict[str, Any]:
    """A straight quarter-note hats, B offbeat hats; same key/chroma/vocal."""
    out_dir.mkdir(parents=True, exist_ok=True)
    chord = [220.0, 329.63, 440.0]
    body = [220.0, 330.0, 440.0, 660.0, 880.0, 1320.0, 1760.0, 2640.0]

    def spec_a(bar: int, bar_sec: float) -> Dict[str, Any]:
        return {"pad": chord, "pad_amp": .32, "body": body, "body_amp": .26,
                "sub_hz": 55.0, "sub_amp": .30, "kick_beats": [0, 1, 2, 3], "kick_amp": .42,
                "hat_positions": [0, 4, 8, 12], "hat_amp": .24}

    def spec_b(bar: int, bar_sec: float) -> Dict[str, Any]:
        return {"pad": chord, "pad_amp": .32, "body": body, "body_amp": .26,
                "sub_hz": 55.0, "sub_amp": .30, "kick_beats": [0, 1, 2, 3], "kick_amp": .42,
                "hat_positions": [2, 6, 10, 14], "hat_amp": .24}

    a_st, _ = synth_track(BARS, BPM, 303, spec_a)
    b_st, _ = synth_track(BARS, BPM, 404, spec_b)
    a_wav, a_dec = _write_track(out_dir, "groove_a", a_st)
    b_wav, b_dec = _write_track(out_dir, "groove_b", b_st)
    chroma = [_chord_chroma([0, 4, 7]) for _ in range(int(BARS * 4))]
    dur_ms = int(round(a_dec.shape[0] * 1000.0 / SR))
    a_base = build_base_analysis("groove_a", a_dec, BPM, "8A", .92, chroma,
                                 [0.0] * int(math.ceil(dur_ms / 20.0)), _steady_sections())
    b_base = build_base_analysis("groove_b", b_dec, BPM, "8A", .92, chroma,
                                 [0.0] * int(math.ceil(dur_ms / 20.0)), _steady_sections())
    a_json, b_json = out_dir / "groove_a.base.json", out_dir / "groove_b.base.json"
    _write_json(a_json, a_base)
    _write_json(b_json, b_base)
    return {"name": "groove_clash", "out_id": "groove_a", "in_id": "groove_b",
            "out_wav": a_wav, "in_wav": b_wav, "out_base": a_json, "in_base": b_json,
            "expected_mask": "grooveClash"}


def make_vocal_clash_pair(out_dir: Path) -> Dict[str, Any]:
    """Both tracks carry dense simultaneous vocal presence and 1-4 kHz energy."""
    out_dir.mkdir(parents=True, exist_ok=True)
    chord = [220.0, 329.63, 440.0]
    body_a = [330.0, 550.0, 780.0, 1100.0, 1500.0, 2000.0, 2400.0, 3000.0]
    body_b = [392.0, 620.0, 880.0, 1250.0, 1700.0, 2200.0, 2700.0, 3300.0]

    def spec_a(bar: int, bar_sec: float) -> Dict[str, Any]:
        return {"pad": chord, "pad_amp": .25, "body": body_a, "body_amp": .30,
                "sub_hz": 55.0, "sub_amp": .30, "kick_beats": [0, 1, 2, 3], "kick_amp": .40,
                "hat_positions": [0, 4, 8, 12], "hat_amp": .20}

    def spec_b(bar: int, bar_sec: float) -> Dict[str, Any]:
        return {"pad": chord, "pad_amp": .25, "body": body_b, "body_amp": .30,
                "sub_hz": 55.0, "sub_amp": .30, "kick_beats": [0, 1, 2, 3], "kick_amp": .40,
                "hat_positions": [0, 4, 8, 12], "hat_amp": .20}

    a_st, _ = synth_track(BARS, BPM, 505, spec_a)
    b_st, _ = synth_track(BARS, BPM, 606, spec_b)
    a_wav, a_dec = _write_track(out_dir, "vocal_a", a_st)
    b_wav, b_dec = _write_track(out_dir, "vocal_b", b_st)
    chroma = [_chord_chroma([0, 4, 7]) for _ in range(int(BARS * 4))]
    dur_ms = int(round(a_dec.shape[0] * 1000.0 / SR))
    vocal = [0.8] * int(math.ceil(dur_ms / 20.0))
    a_base = build_base_analysis("vocal_a", a_dec, BPM, "8A", .92, chroma, vocal, _steady_sections(vocal_from_bar=0))
    b_base = build_base_analysis("vocal_b", b_dec, BPM, "8A", .92, chroma, vocal, _steady_sections(vocal_from_bar=0))
    a_json, b_json = out_dir / "vocal_a.base.json", out_dir / "vocal_b.base.json"
    _write_json(a_json, a_base)
    _write_json(b_json, b_base)
    return {"name": "vocal_clash", "out_id": "vocal_a", "in_id": "vocal_b",
            "out_wav": a_wav, "in_wav": b_wav, "out_base": a_json, "in_base": b_json,
            "expected_mask": "vocalClash"}


# ---- 2-bar pop vocal hook track A (shared by loop & hook/drop fixtures) ----

HOOK_START_BAR = 64  # 128.0 s at 120 BPM
LOOP_BARS = 80       # 160 s


def _hook_a_bar_spec(bar: int, bar_sec: float, seed_base: int = 707) -> Dict[str, Any]:
    in_hook = bar >= HOOK_START_BAR
    # Two distinct bars form the 2-bar hook; other bars follow a 4-bar variation.
    if in_hook:
        second = ((bar - HOOK_START_BAR) % 2) == 1
        chord = [196.0, 246.94, 293.66] if second else [261.63, 329.63, 392.0]
        notes = [7, 11, 2] if second else [0, 4, 7]
        vocal_freqs = [330.0, 495.0, 660.0] if second else [261.63, 392.0, 523.25]
    else:
        idx = bar % 4
        chords = [
            [220.0, 277.18, 329.63], [246.94, 311.13, 369.99],
            [261.63, 329.63, 392.0], [196.0, 246.94, 293.66],
        ]
        chord = chords[idx]
        vocal_freqs = []
    body = [chord[0] * 2, chord[1] * 2, chord[2] * 2, 880.0, 1320.0]
    return {
        "pad": chord, "pad_amp": .22 if in_hook else .084,
        "body": body, "body_amp": .18 if in_hook else .048,
        "vocal": vocal_freqs, "vocal_amp": .70 if in_hook else 0.0,
        "sub_hz": (49.0 if ((bar - HOOK_START_BAR) % 2) == 1 else 65.41) if in_hook else 55.0,
        "sub_amp": .12 if in_hook else .192, "kick_decay": .14,
        "kick_beats": [0, 1, 2, 3], "kick_amp": .68 if in_hook else .82,
        "snare_beats": [1, 3], "snare_amp": .36,
        "hat_positions": [0, 2, 4, 6, 8, 10, 12, 14], "hat_amp": .34,
    }


def _hook_a_vocal50(bar_sec: float) -> Callable[[float], float]:
    def fn(t: float) -> float:
        bar = int(t // bar_sec)
        if bar < HOOK_START_BAR or bar >= LOOP_BARS:
            return 0.0
        in_bar = t - bar * bar_sec
        if ((bar - HOOK_START_BAR) % 2) == 1 and in_bar >= bar_sec - 0.15:
            return 0.0
        return 0.8
    return fn


def make_loop_pair(out_dir: Path) -> Dict[str, Any]:
    """2-bar pop vocal loop in A's late hook; B instrumental run-up with chorus landing."""
    out_dir.mkdir(parents=True, exist_ok=True)
    a_st, bar_sec = synth_track(LOOP_BARS, BPM, 707, lambda b, s: _hook_a_bar_spec(b, s))
    a_wav, a_dec = _write_track(out_dir, "loop_a", a_st)
    dur_ms = int(round(a_dec.shape[0] * 1000.0 / SR))
    chroma_a = []
    for bar in range(LOOP_BARS):
        if bar >= HOOK_START_BAR and ((bar - HOOK_START_BAR) % 2) == 1:
            notes = [7, 11, 2]
        elif bar >= HOOK_START_BAR:
            notes = [0, 4, 7]
        else:
            notes = [[9, 0, 4], [11, 2, 6], [0, 4, 7], [7, 11, 2]][bar % 4]
        chroma_a.extend([_chord_chroma(notes)] * 4)
    vocal_a = _vocal50_from_fn(dur_ms, _hook_a_vocal50(bar_sec))
    sections_a = [
        _section(0, 8, BAR_MS, "INTRO", energy=.75), _section(8, 24, BAR_MS, "VERSE", energy=.8),
        _section(24, 40, BAR_MS, "CHORUS", energy=.85, vocal=.5),
        _section(40, 56, BAR_MS, "VERSE", energy=.8),
        _section(56, 60, BAR_MS, "CHORUS", energy=.85, vocal=.5),
        _section(60, 80, BAR_MS, "OUTRO", energy=.8, vocal=.5),
    ]
    a_base = build_base_analysis("loop_a", a_dec, BPM, "8A", .92, chroma_a, vocal_a, sections_a,
                                 min_safe_exit_ms=120000)

    # B: loud steady instrumental run-up, CHORUS starts at bar 8; vocal enters at the chorus.
    chord_b = [220.0, 329.63, 440.0]
    body_b = [220.0, 330.0, 440.0, 660.0, 880.0, 1320.0, 1760.0, 2640.0]

    def spec_b(bar: int, bar_sec: float) -> Dict[str, Any]:
        return {"pad": chord_b, "pad_amp": .108, "body": body_b, "body_amp": .06,
                "sub_hz": 55.0, "sub_amp": .192, "kick_decay": .14, "kick_beats": [0, 1, 2, 3], "kick_amp": .80,
                "snare_beats": [1, 3], "snare_amp": .30,
                "hat_positions": [0, 2, 4, 6, 8, 10, 12, 14], "hat_amp": .32}

    b_st, _ = synth_track(LOOP_BARS, BPM, 808, spec_b)
    b_wav, b_dec = _write_track(out_dir, "loop_b", b_st)
    b_dur = int(round(b_dec.shape[0] * 1000.0 / SR))
    chroma_b = [_chord_chroma([0, 4, 7]) for _ in range(LOOP_BARS * 4)]
    vocal_b = _vocal50_from_fn(b_dur, lambda t: 0.0 if t < 8 * bar_sec else 0.8)
    sections_b = [
        _section(0, 8, BAR_MS, "INTRO", energy=.85, vocal=0.0),
        _section(8, 24, BAR_MS, "CHORUS", energy=.9, vocal=.6),
        _section(24, 40, BAR_MS, "VERSE", energy=.85, vocal=.2),
        _section(40, 56, BAR_MS, "CHORUS", energy=.9, vocal=.6),
        _section(56, 80, BAR_MS, "OUTRO", energy=.85, vocal=.2),
    ]
    b_base = build_base_analysis("loop_b", b_dec, BPM, "8A", .92, chroma_b, vocal_b, sections_b)
    a_json, b_json = out_dir / "loop_a.base.json", out_dir / "loop_b.base.json"
    _write_json(a_json, a_base)
    _write_json(b_json, b_base)
    return {"name": "loop_pair", "out_id": "loop_a", "in_id": "loop_b",
            "out_wav": a_wav, "in_wav": b_wav, "out_base": a_json, "in_base": b_json,
            "expected_move": "PHRASE_LOOP_CARRY", "hook_start_bar": HOOK_START_BAR}


def _drop_b_bar_spec(bar: int, bar_sec: float, drop_bar: int = 16) -> Dict[str, Any]:
    chord = [220.0, 329.63, 440.0]
    body = [220.0, 330.0, 440.0, 660.0, 880.0, 1320.0, 1760.0, 2640.0]
    if bar < drop_bar - 8:
        return {"pad": chord, "pad_amp": .25, "body": body, "body_amp": .10,
                "sub_hz": 55.0, "sub_amp": 0.0, "kick_beats": [], "kick_amp": 0.0,
                "hat_positions": [0, 4, 8, 12], "hat_amp": .22}
    if bar < drop_bar:
        # 8-bar build-up: hats grow and double; no sub bass; pad thins.
        k = bar - (drop_bar - 8)
        if k < 4:
            hats = [0, 4, 8, 12]
            hat_amp = .22 + .08 * k
        else:
            hats = [0, 2, 4, 6, 8, 10, 12, 14]
            hat_amp = .42 + .08 * (k - 4)
        return {"pad": chord, "pad_amp": max(.09, .25 - .02 * k), "body": body, "body_amp": .10,
                "sub_hz": 55.0, "sub_amp": 0.0, "kick_beats": [], "kick_amp": 0.0,
                "hat_positions": hats, "hat_amp": hat_amp}
    # Drop and following chorus: full sub + kick, steady loud body.
    return {"pad": chord, "pad_amp": .096, "body": body, "body_amp": .06,
            "sub_hz": 55.0, "sub_amp": .264, "kick_decay": .14, "kick_beats": [0, 1, 2, 3], "kick_amp": .88,
            "snare_beats": [1, 3], "snare_amp": .38,
            "hat_positions": [0, 2, 4, 6, 8, 10, 12, 14], "hat_amp": .36}


def make_hook_drop_pair(out_dir: Path) -> Dict[str, Any]:
    """A late 2-bar vocal hook + B 8-bar build into a verified drop at bar 16."""
    out_dir.mkdir(parents=True, exist_ok=True)
    # Reuse the hook track A from the loop fixture (same construction, new ids).
    a_st, bar_sec = synth_track(LOOP_BARS, BPM, 707, lambda b, s: _hook_a_bar_spec(b, s))
    a_wav, a_dec = _write_track(out_dir, "hook_a", a_st)
    dur_ms = int(round(a_dec.shape[0] * 1000.0 / SR))
    chroma_a = []
    for bar in range(LOOP_BARS):
        if bar >= HOOK_START_BAR and ((bar - HOOK_START_BAR) % 2) == 1:
            notes = [7, 11, 2]
        elif bar >= HOOK_START_BAR:
            notes = [0, 4, 7]
        else:
            notes = [[9, 0, 4], [11, 2, 6], [0, 4, 7], [7, 11, 2]][bar % 4]
        chroma_a.extend([_chord_chroma(notes)] * 4)
    vocal_a = _vocal50_from_fn(dur_ms, _hook_a_vocal50(bar_sec))
    sections_a = [
        _section(0, 8, BAR_MS, "INTRO", energy=.75), _section(8, 24, BAR_MS, "VERSE", energy=.8),
        _section(24, 40, BAR_MS, "CHORUS", energy=.85, vocal=.5),
        _section(40, 56, BAR_MS, "VERSE", energy=.8),
        _section(56, 60, BAR_MS, "CHORUS", energy=.85, vocal=.5),
        _section(60, 80, BAR_MS, "OUTRO", energy=.8, vocal=.5),
    ]
    a_base = build_base_analysis("hook_a", a_dec, BPM, "8A", .92, chroma_a, vocal_a, sections_a,
                                 min_safe_exit_ms=120000)

    drop_bar = 16
    b_st, _ = synth_track(LOOP_BARS, BPM, 909, lambda b, s: _drop_b_bar_spec(b, s, drop_bar))
    b_wav, b_dec = _write_track(out_dir, "hook_b", b_st)
    b_dur = int(round(b_dec.shape[0] * 1000.0 / SR))
    chroma_b = [_chord_chroma([0, 4, 7]) for _ in range(LOOP_BARS * 4)]
    vocal_b = _vocal50_from_fn(b_dur, lambda t: 0.0 if t < drop_bar * bar_sec else 0.8)
    sections_b = [
        _section(0, 8, BAR_MS, "INTRO", energy=.35, vocal=0.0, bass=.0),
        _section(8, 16, BAR_MS, "BUILD", energy=.45, vocal=0.0, bass=.0),
        _section(16, 32, BAR_MS, "DROP", energy=.95, vocal=.6, bass=.95),
        _section(32, 48, BAR_MS, "CHORUS", energy=.9, vocal=.6, bass=.9),
        _section(48, 64, BAR_MS, "CHORUS", energy=.9, vocal=.6, bass=.9),
        _section(64, 80, BAR_MS, "OUTRO", energy=.85, vocal=.4, bass=.85),
    ]
    drops_b = [{"timeMs": int(round(drop_bar * BAR_MS)), "barIndex": drop_bar, "strength": 0.95}]
    b_base = build_base_analysis("hook_b", b_dec, BPM, "8A", .92, chroma_b, vocal_b, sections_b, drops=drops_b)
    a_json, b_json = out_dir / "hook_a.base.json", out_dir / "hook_b.base.json"
    _write_json(a_json, a_base)
    _write_json(b_json, b_base)
    return {"name": "hook_build_drop", "out_id": "hook_a", "in_id": "hook_b",
            "out_wav": a_wav, "in_wav": b_wav, "out_base": a_json, "in_base": b_json,
            "expected_move": "HOOK_BUILD_DROP", "drop_bar": drop_bar,
            "drop_time_ms": int(round(drop_bar * BAR_MS)), "hook_start_bar": HOOK_START_BAR}


_CRAFT_EDGES = [20.0, 60.0, 100.0, 150.0, 220.0, 320.0, 500.0, 700.0, 1000.0, 1400.0, 2000.0,
                2500.0, 3200.0, 4000.0, 5000.0, 6300.0, 8000.0]
_MODEL_RATE = 22_050


def _f32_b64(arr: np.ndarray) -> str:
    """Float32 little-endian bytes as base64 (mirrors CraftBandFramesV3 storage)."""
    import base64

    return base64.b64encode(np.ascontiguousarray(arr, dtype="<f4").tobytes()).decode("ascii")


def _craft_band_frames(mono: np.ndarray) -> Dict[str, Any]:
    """Extractor-exact per-frame features over model-rate mono PCM, as the analysis stage stores them.

    Mirrors CraftFeatureExtractor.analyseFrames + groove envelope: Tukey window (taper n/4), hop = n,
    17 fine bands with the extractor's bin rounding and scale, per-frame sum of squares and positive
    band-dB flux, third-difference groove envelope (block 128). Computed here in float64 from the
    float32 PCM the pipeline hands the extractor; stored values are float32.
    """
    n = 1024
    count = mono.shape[0] // n
    frames = mono[:count * n].reshape(count, n)
    taper = n // 4
    idx = np.arange(n)
    d = np.minimum(idx, n - 1 - idx)
    window = np.where(d >= taper, 1.0, 0.5 - 0.5 * np.cos(np.pi * d / taper)).astype(np.float32)
    mean_sq = float(np.mean(window.astype(np.float64) ** 2))
    scale = 2.0 / (float(n) * float(n) * mean_sq)
    bin_hz = _MODEL_RATE / n
    half = n // 2
    bands = len(_CRAFT_EDGES)
    lo = [min(half, max(1, int(math.floor(e / bin_hz + 0.5)))) for e in _CRAFT_EDGES]
    hi = [half if b == bands - 1 else min(half, max(lo[b], int(math.floor(_CRAFT_EDGES[b + 1] / bin_hz + 0.5))))
          for b in range(bands)]
    spec = np.fft.rfft(frames.astype(np.float64) * window.astype(np.float64), axis=1)
    power = spec.real ** 2 + spec.imag ** 2
    ms = np.empty((count, bands), dtype=np.float64)
    for b in range(bands):
        ms[:, b] = power[:, lo[b]:hi[b]].sum(axis=1) * scale
    ms32 = ms.astype(np.float32)
    ssq = (frames.astype(np.float64) ** 2).sum(axis=1).astype(np.float32)
    db = np.maximum(-80.0, 10.0 * np.log10(ms32.astype(np.float64) + np.float32(1e-12)))
    flux = np.zeros(count, dtype=np.float64)
    prev = np.full(bands, -80.0)
    for f in range(count):
        delta = np.where(db[f] > prev, db[f] - prev, 0.0)
        flux[f] = float(delta.sum())
        prev = db[f]
    block = 128
    blocks = mono.shape[0] // block
    padded = np.concatenate([np.zeros(3, dtype=np.float32), mono]).astype(np.float32)
    y = (padded[3:] - np.float32(3.0) * padded[2:-1] + np.float32(3.0) * padded[1:-2]
         - padded[:-3]).astype(np.float32)
    acc = (y[:blocks * block].reshape(blocks, block).astype(np.float64) ** 2).sum(axis=1)
    env = np.sqrt(acc / block).astype(np.float32)
    return {"frameSize": n, "bands": bands,
            "msB64": _f32_b64(ms32), "ssqB64": _f32_b64(ssq),
            "fluxB64": _f32_b64(flux.astype(np.float32)), "grooveEnvB64": _f32_b64(env)}


def _fft_resample_stereo(stereo: np.ndarray, to_rate: int) -> np.ndarray:
    """Brick-wall FFT resample of float64 stereo from SR to [to_rate] (deterministic, numpy only)."""
    n_old = stereo.shape[0]
    n_new = int(round(n_old * to_rate / SR))
    spec = np.fft.rfft(stereo, axis=0)
    out_spec = np.zeros((n_new // 2 + 1, stereo.shape[1]), dtype=complex)
    m = min(spec.shape[0], out_spec.shape[0])
    out_spec[:m] = spec[:m] * (n_new / n_old)
    return np.fft.irfft(out_spec, n=n_new, axis=0)


def make_extractor_4min(out_dir: Path) -> Dict[str, Any]:
    """Exact 4:00 track at 124 BPM with a known drop downbeat at bar 45 (fixture ground truth)."""
    out_dir.mkdir(parents=True, exist_ok=True)
    bpm = 124.0
    bars = 124
    bar_ms = 4.0 * 60000.0 / bpm
    drop_bar = 45
    chord = [220.0, 329.63, 440.0]
    body = [220.0, 330.0, 440.0, 660.0, 880.0, 1320.0, 1760.0, 2640.0]

    def spec(bar: int, bar_sec: float) -> Dict[str, Any]:
        if bar < drop_bar - 8:
            return {"pad": chord, "pad_amp": .18, "body": body, "body_amp": .10,
                    "sub_hz": 55.0, "sub_amp": 0.0, "kick_beats": [], "kick_amp": 0.0,
                    "hat_positions": [0, 4, 8, 12], "hat_amp": .06}
        if bar < drop_bar:
            k = bar - (drop_bar - 8)
            hats = [0, 4, 8, 12] if k < 4 else [0, 2, 4, 6, 8, 10, 12, 14]
            hat_amp = (.05 + .04 * k) if k < 4 else (.12 + .045 * (k - 4))
            return {"pad": chord, "pad_amp": max(.04, .18 - .02 * k), "body": body, "body_amp": .06,
                    "sub_hz": 55.0, "sub_amp": 0.0, "kick_beats": [], "kick_amp": 0.0,
                    "hat_positions": hats, "hat_amp": hat_amp}
        return {"pad": chord, "pad_amp": .24, "body": body, "body_amp": .18,
                "sub_hz": 55.0, "sub_amp": .46, "kick_beats": [0, 1, 2, 3], "kick_amp": .70,
                "snare_beats": [1, 3], "snare_amp": .22,
                "hat_positions": [0, 4, 8, 12], "hat_amp": .24}

    st, bar_sec = synth_track(bars, bpm, 1111, spec)
    # The extractor timing fixture is written at the 22,050 Hz model rate (time-based synth, identical
    # musical content) with the analysis-stored craft frames beside it, exactly as a fresh analysis
    # stores them; the 48 kHz master still drives the base analysis fields. --add-craft then reads the
    # frames back with no FFT in the Craft path, as in production.
    dec = (np.clip(np.round(st * 32767.0), -32768, 32767).astype(np.float32) / np.float32(32768.0))
    stereo22 = _fft_resample_stereo(st, _MODEL_RATE)
    wav = out_dir / "extractor_4min.wav"
    dec22 = write_wav_pcm16(wav, _MODEL_RATE, stereo22)
    mono22 = ((dec22[:, 0] + dec22[:, 1]) * np.float32(0.5)).astype(np.float32)
    dur_ms = int(round(dec.shape[0] * 1000.0 / SR))
    chroma = [_chord_chroma([0, 4, 7]) for _ in range(bars * 4)]
    vocal = _vocal50_from_fn(dur_ms, lambda t: 0.0 if t < drop_bar * bar_sec else 0.8)
    sections = [
        _section(0, 8, bar_ms, "INTRO", energy=.35, vocal=0.0, bass=0.0),
        _section(8, 24, bar_ms, "VERSE", energy=.45, vocal=0.0, bass=0.0),
        _section(24, 37, bar_ms, "CHORUS", energy=.6, vocal=.2, bass=.5),
        _section(37, 45, bar_ms, "BUILD", energy=.45, vocal=0.0, bass=0.0),
        _section(45, 77, bar_ms, "DROP", energy=.95, vocal=.6, bass=.95),
        _section(77, 124, bar_ms, "OUTRO", energy=.85, vocal=.4, bass=.85),
    ]
    drops = [{"timeMs": int(round(drop_bar * bar_ms)), "barIndex": drop_bar, "strength": 0.95}]
    base = build_base_analysis("extractor_4min", dec, bpm, "8A", .92, chroma, vocal, sections, drops=drops)
    base["craftBandFrames"] = _craft_band_frames(mono22)
    base_json = out_dir / "extractor_4min.base.json"
    _write_json(base_json, base)
    return {"name": "extractor_4min", "track_id": "extractor_4min", "wav": wav,
            "base": base_json, "drop_bar": drop_bar, "drop_time_ms": int(round(drop_bar * bar_ms)),
            "duration_ms": dur_ms}


def generate_all(work_dir: Path) -> Dict[str, Any]:
    work_dir.mkdir(parents=True, exist_ok=True)
    return {
        "extractor_4min": make_extractor_4min(work_dir / "extractor_4min"),
        "key_clash": make_key_clash_pair(work_dir / "key_clash"),
        "groove_clash": make_groove_clash_pair(work_dir / "groove_clash"),
        "vocal_clash": make_vocal_clash_pair(work_dir / "vocal_clash"),
        "loop_pair": make_loop_pair(work_dir / "loop_pair"),
        "hook_build_drop": make_hook_drop_pair(work_dir / "hook_build_drop"),
    }
