#!/usr/bin/env python3
"""Host PCM measurement helpers for the Craft host-acceptance checks.

All audio here is the rendered 48 kHz stereo WAV plus the source WAVs, the plan,
the frozen geometry and the native probe JSON.  Nothing trusts engine receipts
for the PCM metrics; the native verifier metrics are recorded separately as
cross-checks.  Requires numpy (present on cursor-pc; no pip installs).
"""
from __future__ import annotations

import hashlib
import json
import math
import struct
from bisect import bisect_right
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple

import numpy as np


# ---------------------------------------------------------------------------
# WAV I/O and PCM identity
# ---------------------------------------------------------------------------

def _wav_header(raw: bytes) -> Tuple[int, int, int, int, int, int]:
    """Return (format, channels, rate, bits, data_offset, data_size)."""
    if len(raw) < 12 or raw[:4] != b"RIFF" or raw[8:12] != b"WAVE":
        raise ValueError("not a RIFF/WAVE file")
    pos = 12
    fmt = channels = rate = bits = 0
    offset = -1
    size = 0
    while pos + 8 <= len(raw):
        cid = raw[pos:pos + 4]
        clen = struct.unpack_from("<I", raw, pos + 4)[0]
        start = pos + 8
        end = start + clen
        if end > len(raw):
            raise ValueError("truncated WAV chunk")
        if cid == b"fmt ":
            fmt, channels, rate, _avg, _align, bits = struct.unpack_from("<HHIIHH", raw, start)
            if fmt == 0xFFFE and clen >= 40:
                fmt = struct.unpack_from("<H", raw, start + 24)[0]
        elif cid == b"data":
            if offset != -1:
                raise ValueError("multiple data chunks")
            offset, size = start, clen
        pos = end + (clen & 1)
    if offset < 0 or channels <= 0 or rate <= 0 or size <= 0:
        raise ValueError("missing fmt/data chunk")
    return fmt, channels, rate, bits, offset, size


def read_wav_stereo(path: str | Path) -> Tuple[int, np.ndarray]:
    """Read a WAV into (sample_rate, float32 array shape (frames, 2))."""
    raw = Path(path).read_bytes()
    fmt, channels, rate, bits, offset, size = _wav_header(raw)
    width = bits // 8
    align = width * channels
    if size % align:
        raise ValueError(f"WAV data ends inside a frame: {path}")
    frames = size // align
    payload = np.frombuffer(raw, dtype=np.uint8, count=size, offset=offset)
    if fmt == 1 and bits == 16:
        data = payload.view("<i2").astype(np.float32) / np.float32(32768.0)
    elif fmt == 1 and bits == 24:
        b = payload.reshape(-1, 3).astype(np.int32)
        v = b[:, 0] | (b[:, 1] << 8) | (b[:, 2] << 16)
        v = np.where(v & 0x800000, v - 0x1000000, v)
        data = (v.astype(np.float32) / np.float32(8388608.0))
    elif fmt == 1 and bits == 32:
        data = payload.view("<i4").astype(np.float32) / np.float32(2147483648.0)
    elif fmt == 3 and bits == 32:
        data = payload.view("<f4").astype(np.float32, copy=True)
    elif fmt == 3 and bits == 64:
        data = payload.view("<f8").astype(np.float32)
    else:
        raise ValueError(f"unsupported WAV format {fmt}/{bits}: {path}")
    data = data.reshape(frames, channels)
    if channels == 1:
        data = np.repeat(data, 2, axis=1)
    elif channels != 2:
        raise ValueError(f"expected mono/stereo, got {channels} channels")
    return rate, np.ascontiguousarray(data, dtype=np.float32)


def read_wav_mono(path: str | Path) -> Tuple[int, np.ndarray]:
    rate, stereo = read_wav_stereo(path)
    return rate, (stereo[:, 0] + stereo[:, 1]) * np.float32(0.5)


def write_wav_pcm16(path: str | Path, rate: int, stereo: np.ndarray) -> np.ndarray:
    """Write float stereo (frames, 2) as 16-bit PCM; return decoded float32 stereo."""
    x = np.asarray(stereo, dtype=np.float64)
    if x.ndim == 1:
        x = np.stack([x, x], axis=1)
    if x.shape[1] != 2:
        raise ValueError("write_wav_pcm16 expects mono or stereo")
    q = np.clip(np.round(x * 32767.0), -32768, 32767).astype("<i2")
    data = q.tobytes()
    frames = q.shape[0]
    header = (
        b"RIFF" + struct.pack("<I", 36 + len(data)) + b"WAVE"
        + b"fmt " + struct.pack("<IHHIIHH", 16, 1, 2, rate, rate * 4, 4, 16)
        + b"data" + struct.pack("<I", len(data))
    )
    p = Path(path)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_bytes(header + data)
    decoded = q.astype(np.float32) / np.float32(32768.0)
    return np.ascontiguousarray(decoded, dtype=np.float32)


def stereo_content_hash(decoded: np.ndarray) -> str:
    """SHA-256 of interleaved little-endian f32 stereo bytes, matching PcmIdentity.stereo."""
    arr = np.ascontiguousarray(decoded, dtype="<f4")
    return hashlib.sha256(arr.tobytes()).hexdigest()


def wav_content_hash(path: str | Path) -> Tuple[str, int, int]:
    rate, stereo = read_wav_stereo(path)
    return stereo_content_hash(stereo), rate, int(stereo.shape[0])


# ---------------------------------------------------------------------------
# Band filtering and geometry source mapping
# ---------------------------------------------------------------------------

def _band_mask(freqs: np.ndarray, lo: Optional[float], hi: Optional[float]) -> np.ndarray:
    mask = np.ones_like(freqs, dtype=np.float64)
    if lo is not None and lo > 0:
        tw = max(20.0, min(lo * 0.12, 200.0))
        u = np.clip((freqs - (lo - tw)) / (2.0 * tw), 0.0, 1.0)
        mask *= (0.5 - 0.5 * np.cos(np.pi * u))
    if hi is not None:
        tw = max(20.0, min(hi * 0.08, 300.0))
        u = np.clip(((hi + tw) - freqs) / (2.0 * tw), 0.0, 1.0)
        mask *= (0.5 - 0.5 * np.cos(np.pi * u))
    return mask


def bandpass(signal: np.ndarray, sr: int, lo: Optional[float], hi: Optional[float]) -> np.ndarray:
    """Zero-phase FFT band filter (cosine transitions) over the whole signal."""
    x = np.asarray(signal, dtype=np.float64)
    n = x.shape[0]
    if n == 0:
        return x.astype(np.float32)
    spec = np.fft.rfft(x)
    freqs = np.fft.rfftfreq(n, 1.0 / sr)
    spec *= _band_mask(freqs, lo, hi)
    return np.fft.irfft(spec, n=n).astype(np.float32)


def _deck_geom(geometry: Optional[Dict[str, Any]], deck: str) -> Dict[str, Any]:
    geom = geometry or {}
    if deck == "out":
        return geom.get("out") or {}
    return geom.get("inbound") or geom.get("in") or {}


def _unwrapped_relative_frames(deck_geom: Dict[str, Any], sr: int, frames: np.ndarray) -> np.ndarray:
    kf = deck_geom.get("knotFrames")
    kp = deck_geom.get("knotPositions")
    if isinstance(kf, list) and isinstance(kp, list) and len(kf) >= 2 and len(kf) == len(kp):
        kfa = np.asarray(kf, dtype=np.float64)
        kpa = np.asarray(kp, dtype=np.float64)
        out = np.interp(frames, kfa, kpa)
        out = np.where(frames <= kfa[0], kpa[0], out)
        out = np.where(frames >= kfa[-1], kpa[-1] + (frames - kfa[-1]), out)
        return out
    return frames.copy()


def deck_source_positions(deck_geom: Dict[str, Any], sr: int, frames: np.ndarray) -> np.ndarray:
    """Absolute source frame index in the full source WAV for each mix frame."""
    region_start = float(deck_geom.get("regionStartSec", 0.0)) * sr
    rel = _unwrapped_relative_frames(deck_geom, sr, frames)
    loop_start = float(deck_geom.get("loopStartFrame", 0) or 0)
    loop_end = float(deck_geom.get("loopEndFrame", 0) or 0)
    release_at = deck_geom.get("releaseAtFrame")
    if loop_end > loop_start:
        length = loop_end - loop_start
        if release_at is not None:
            rel_release = float(release_at)
        else:
            rel_release = None
        wrapped = rel.copy()
        active = rel >= loop_end
        if rel_release is None:
            wrapped = np.where(active, loop_start + np.mod(rel - loop_start, length), rel)
        else:
            looping = active & (rel < rel_release)
            released = rel >= rel_release
            wrapped = np.where(looping, loop_start + np.mod(rel - loop_start, length), rel)
            wrapped = np.where(released, loop_end + (rel - rel_release), wrapped)
        rel = wrapped
    return region_start + rel


def _sample_source(src_bp: np.ndarray, positions: np.ndarray) -> np.ndarray:
    x = np.arange(src_bp.shape[0], dtype=np.float64)
    return np.interp(positions, x, src_bp).astype(np.float64)


def _lag_candidates(sr: int, max_lag_ms: float, step: int) -> np.ndarray:
    m = int(round(max_lag_ms * sr / 1000.0))
    return np.arange(-m, m + 1, max(1, step), dtype=np.int64)


def _best_lag(target: np.ndarray, src_bp: np.ndarray, positions: np.ndarray,
              lags: np.ndarray) -> Tuple[int, float]:
    best_lag = 0
    best_score = -1.0
    for lag in lags:
        vals = _sample_source(src_bp, positions + lag)
        den = float(np.sqrt(np.dot(vals, vals)))
        if den <= 1e-12:
            continue
        score = float(np.dot(target, vals) / den)
        if score > best_score:
            best_score = score
            best_lag = int(lag)
    return best_lag, best_score


def _solve_2x2(mix: np.ndarray, a: np.ndarray, b: np.ndarray) -> Tuple[float, float]:
    aa = float(np.dot(a, a))
    ab = float(np.dot(a, b))
    bb = float(np.dot(b, b))
    ya = float(np.dot(mix, a))
    yb = float(np.dot(mix, b))
    det = aa * bb - ab * ab
    if aa > 1e-18 and bb > 1e-18 and abs(det) > 1e-12 * aa * bb:
        ga = (bb * ya - ab * yb) / det
        gb = (aa * yb - ab * ya) / det
    else:
        ga = ya / aa if aa > 1e-18 else 0.0
        gb = yb / bb if bb > 1e-18 else 0.0
    return float(ga), float(gb)


class BandDecomposer:
    """Band-limited 2-deck least-squares decomposition on geometry-mapped sources.

    Lags for each deck are estimated once on a representative window (engine filters add
    bounded group delay) and then held for the windows of the same measurement.
    """

    def __init__(self, mix_bp: np.ndarray, src_a_bp: np.ndarray, src_b_bp: np.ndarray,
                 geometry: Optional[Dict[str, Any]], sr: int, max_lag_ms: float = 6.0,
                 lag_step: int = 4):
        self.mix = mix_bp
        self.a = src_a_bp
        self.b = src_b_bp
        self.out_geom = _deck_geom(geometry, "out")
        self.in_geom = _deck_geom(geometry, "in")
        self.sr = sr
        self.lags = _lag_candidates(sr, max_lag_ms, lag_step)
        self.lag_a = 0
        self.lag_b = 0
        self._calibrated = False

    def _window_positions(self, s0: int, s1: int) -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
        frames = np.arange(s0, s1, dtype=np.float64)
        pos_a = deck_source_positions(self.out_geom, self.sr, frames)
        pos_b = deck_source_positions(self.in_geom, self.sr, frames)
        return frames, pos_a, pos_b

    def calibrate(self, t0: float, t1: float) -> None:
        if self._calibrated:
            return
        s0 = max(0, int(round(t0 * self.sr)))
        s1 = min(self.mix.shape[0], max(s0 + 256, int(round(t1 * self.sr))))
        mix = self.mix[s0:s1].astype(np.float64)
        _frames, pos_a, pos_b = self._window_positions(s0, s1)
        lag_a, _ = _best_lag(mix, self.a, pos_a, self.lags)
        av = _sample_source(self.a, pos_a + lag_a)
        ga = float(np.dot(mix, av) / np.dot(av, av)) if np.dot(av, av) > 1e-18 else 0.0
        resid = mix - ga * av
        lag_b, _ = _best_lag(resid, self.b, pos_b, self.lags)
        self.lag_a, self.lag_b = lag_a, lag_b
        self._calibrated = True

    def window(self, t0: float, t1: float, calibrate: bool = True) -> Optional[Dict[str, float]]:
        if calibrate and not self._calibrated:
            self.calibrate(t0, t1)
        s0 = max(0, int(round(t0 * self.sr)))
        s1 = min(self.mix.shape[0], int(round(t1 * self.sr)))
        if s1 - s0 < 64:
            return None
        mix = self.mix[s0:s1].astype(np.float64)
        _frames, pos_a, pos_b = self._window_positions(s0, s1)
        av = _sample_source(self.a, pos_a + self.lag_a)
        bv = _sample_source(self.b, pos_b + self.lag_b)
        ga, gb = _solve_2x2(mix, av, bv)
        rms_a = float(np.sqrt(np.mean(av * av))) if av.size else 0.0
        rms_b = float(np.sqrt(np.mean(bv * bv))) if bv.size else 0.0
        rms_mix = float(np.sqrt(np.mean(mix * mix))) if mix.size else 0.0
        return {
            "t0": t0, "t1": t1,
            "g_a": ga, "g_b": gb,
            "rms_a_src": rms_a, "rms_b_src": rms_b, "rms_mix": rms_mix,
            "a_contrib_rms": abs(ga) * rms_a,
            "b_contrib_rms": abs(gb) * rms_b,
            "a_level_db": 20.0 * math.log10(max(abs(ga) * rms_a, 1e-12)),
            "b_level_db": 20.0 * math.log10(max(abs(gb) * rms_b, 1e-12)),
            "b_gain_db": 20.0 * math.log10(max(abs(gb), 1e-12)),
            "a_gain_db": 20.0 * math.log10(max(abs(ga), 1e-12)),
        }

    def windows(self, t0: float, t1: float, win_sec: float = 0.20, hop_sec: float = 0.10,
                skip_edges_sec: float = 0.0) -> List[Dict[str, float]]:
        if t1 <= t0:
            return []
        if not self._calibrated:
            self.calibrate(t0 + min(0.05, (t1 - t0) * 0.1), min(t1, t0 + 0.55))
        out: List[Dict[str, float]] = []
        t = t0
        while t + win_sec <= t1 + 1e-9:
            if t >= t0 + skip_edges_sec - 1e-9 and t + win_sec <= t1 - skip_edges_sec + 1e-9:
                w = self.window(t, t + win_sec, calibrate=False)
                if w is not None:
                    out.append(w)
            t += hop_sec
        if not out and t1 - t0 >= 0.02:
            w = self.window(t0, t1, calibrate=False)
            if w is not None:
                out.append(w)
        return out


def energy_weighted_attenuation_db(windows: Sequence[Dict[str, float]], deck: str = "b") -> float:
    """Energy-weighted attenuation of a deck's band vs its unattenuated source band."""
    num = 0.0
    den = 0.0
    for w in windows:
        rms = w["rms_b_src"] if deck == "b" else w["rms_a_src"]
        gain = w["g_b"] if deck == "b" else w["g_a"]
        e = (rms * rms)
        num += (gain * gain) * e
        den += e
    if den <= 1e-18:
        return 0.0
    return -10.0 * math.log10(max(num / den, 1e-18))


# ---------------------------------------------------------------------------
# Envelope / lane helpers (compiled script audit)
# ---------------------------------------------------------------------------

def _eval_lane(times: Sequence[float], values: Sequence[float], t: float, exponential: bool = False) -> float:
    if not times:
        return 0.0
    if t <= times[0]:
        return float(values[0])
    if t >= times[-1]:
        return float(values[-1])
    lo, hi = 0, len(times) - 1
    while hi - lo > 1:
        mid = (lo + hi) // 2
        if times[mid] <= t:
            lo = mid
        else:
            hi = mid
    dt = times[hi] - times[lo]
    if dt <= 1e-12:
        return float(values[hi])
    u = (t - times[lo]) / dt
    if exponential and values[lo] > 0 and values[hi] > 0:
        return float(math.exp(math.log(values[lo]) + (math.log(values[hi]) - math.log(values[lo])) * u))
    return float(values[lo] + (values[hi] - values[lo]) * u)


def script_envelopes(script: Dict[str, Any], deck: str, kind: str) -> List[Dict[str, Any]]:
    out = []
    for env in script.get("envelopes") or []:
        if env.get("deck") == deck and env.get("kind") == kind:
            out.append(env)
    return out


def rack_lanes(script: Dict[str, Any], deck_index: int, kind: str) -> List[Dict[str, Any]]:
    rack = script.get("vc108Rack") or {}
    decks = rack.get("decks") or []
    if deck_index >= len(decks):
        return []
    return [lane for lane in (decks[deck_index].get("lanes") or []) if lane.get("kind") == kind]


def eval_envelope(env: Dict[str, Any], t: float) -> float:
    return _eval_lane(env.get("timesSec") or [], env.get("values") or [], t,
                      bool(env.get("exponential", False)))


def eval_lane(lane: Dict[str, Any], t: float) -> float:
    return _eval_lane(lane.get("timesSec") or [], lane.get("values") or [], t, False)


# ---------------------------------------------------------------------------
# Host PCM metrics
# ---------------------------------------------------------------------------

def loudness_span_db(mono: np.ndarray, sr: int, t0: float = 0.0, t1: Optional[float] = None,
                     win_ms: float = 400.0, hop_ms: float = 50.0) -> Dict[str, float]:
    n = mono.shape[0]
    s0 = max(0, int(round(t0 * sr)))
    s1 = n if t1 is None else min(n, int(round(t1 * sr)))
    seg = mono[s0:s1].astype(np.float64)
    win = max(1, int(round(win_ms * sr / 1000.0)))
    hop = max(1, int(round(hop_ms * sr / 1000.0)))
    if seg.size == 0:
        return {"span_db": 0.0, "min_db": -120.0, "max_db": -120.0, "windows": 0}
    if seg.size < win:
        rms = math.sqrt(float(np.mean(seg * seg)))
        db = 20.0 * math.log10(max(rms, 1e-12))
        return {"span_db": 0.0, "min_db": db, "max_db": db, "windows": 1}
    # prefix sum of squares for fast rolling RMS
    sq = np.concatenate([[0.0], np.cumsum(seg * seg)])
    starts = np.arange(0, seg.size - win + 1, hop, dtype=np.int64)
    vals = (sq[starts + win] - sq[starts]) / float(win)
    dbs = 10.0 * np.log10(np.maximum(vals, 1e-24))
    return {
        "span_db": float(dbs.max() - dbs.min()),
        "min_db": float(dbs.min()),
        "max_db": float(dbs.max()),
        "windows": int(starts.size),
    }


def probe_windows(probe: Dict[str, Any]) -> List[Dict[str, Any]]:
    return list(probe.get("windows") or [])


def probe_dual_bass_sec(probe: Dict[str, Any], sr: int, overlap_sec: float) -> float:
    total = 0.0
    floor = 10.0 ** (-55.0 / 20.0)
    for w in probe_windows(probe):
        if w.get("contextFlag") != 0:
            continue
        start_ms = float(w.get("startFrame", 0)) * 1000.0 / sr
        end_ms = (float(w.get("startFrame", 0)) + float(w.get("frameCount", 0))) * 1000.0 / sr
        span_ms = min(end_ms, overlap_sec * 1000.0) - max(start_ms, 0.0)
        if span_ms <= 0:
            continue
        pair = w.get("subBassRms") or [0.0, 0.0]
        a, b = float(pair[0]), float(pair[1])
        if min(a, b) <= floor:
            continue
        da = 20.0 * math.log10(max(a, 1e-12))
        db = 20.0 * math.log10(max(b, 1e-12))
        if abs(da - db) <= 12.0:
            total += span_ms / 1000.0
    return total


def probe_loudness_span_db(probe: Dict[str, Any], sr: int, overlap_sec: float) -> Optional[float]:
    vals = []
    for w in probe_windows(probe):
        if w.get("contextFlag") != 0:
            continue
        start_ms = float(w.get("startFrame", 0)) * 1000.0 / sr
        end_ms = (float(w.get("startFrame", 0)) + float(w.get("frameCount", 0))) * 1000.0 / sr
        if end_ms > 0 and start_ms < overlap_sec * 1000.0:
            l = w.get("masterShortTermLufs")
            if isinstance(l, (int, float)) and math.isfinite(l):
                vals.append(float(l))
    if not vals:
        return None
    return max(vals) - min(vals)


def loop_wrap_times(plan: Dict[str, Any], geometry: Optional[Dict[str, Any]], sr: int) -> List[float]:
    """Mix times (seconds) of the outgoing deck's loop-wrap destination samples.

    Sample-accurate against the renderer position model (Deck::knotHeard /
    playbackPosition composed with the canonicalPhysicalPosition loop rules):
    the unwrapped position is piecewise linear between knots (cubic-Hermite
    rate-shaped when adjacent segment rates differ, as in
    Deck::prepareKnotRateCurves), extrapolated before the first knot at the
    first segment rate and after the last knot at rate 1.0 for run-on decks or
    clamp(last knot rate, 0.85, 1.15) otherwise. A wrap destination is the
    first integer mix frame whose unwrapped position reaches
    loopEndFrame + k*loopLength while still looping (position < releaseAt).
    A crossing landing within 1e-6 frames above an integer frame is float
    representation noise in the knots (e.g. knot0 153599.99999999945 for a
    boundary at frame 192000) and snaps to that frame.
    """
    out_geom = _deck_geom(geometry, "out")
    loop_start = float(out_geom.get("loopStartFrame", 0) or 0)
    loop_end = float(out_geom.get("loopEndFrame", 0) or 0)
    if loop_end <= loop_start:
        return []
    length = loop_end - loop_start
    release_raw = out_geom.get("releaseAtFrame")
    release_at = float(release_raw) if release_raw is not None else None
    release_sec = float(plan.get("overlapDurationMs", 0)) / 1000.0
    f_max = int(round((release_sec + 0.5) * sr))
    if f_max < 1:
        return []
    snap = 1e-6  # frames

    kf: Optional[List[float]] = None
    kp: Optional[List[float]] = None
    raw_kf = out_geom.get("knotFrames")
    raw_kp = out_geom.get("knotPositions")
    if (isinstance(raw_kf, list) and isinstance(raw_kp, list)
            and len(raw_kf) >= 2 and len(raw_kf) == len(raw_kp)):
        cand_kf = [float(v) for v in raw_kf]
        cand_kp = [float(v) for v in raw_kp]
        if (all(math.isfinite(v) for v in cand_kf)
                and all(math.isfinite(v) for v in cand_kp)
                and all(cand_kf[i] > cand_kf[i - 1] for i in range(1, len(cand_kf)))):
            kf, kp = cand_kf, cand_kp

    # Deck::prepareKnotRateCurves. Approach-ramp slope shaping is not carried
    # by render geometry, so it cannot arise here.
    curves: List[Tuple[float, float, float]] = []
    if kf is not None and kp is not None:
        rates: List[float] = []
        shaped_ok = True
        for i in range(1, len(kf)):
            span = kf[i] - kf[i - 1]
            rate = (kp[i] - kp[i - 1]) / span
            if not span > 0.0 or not math.isfinite(rate) or rate < 0.0 or rate > 2.0:
                shaped_ok = False
                break
            rates.append(rate)
        if shaped_ok:
            def _slope_at(knot_i: int, mean: float) -> float:
                if knot_i == 0 or knot_i == len(kf) - 1:
                    return mean
                before, after = rates[knot_i - 1], rates[knot_i]
                if before < 0.5 or after < 0.5:
                    return mean
                return 2.0 * before * after / (before + after)

            tmp: List[Tuple[float, float, float]] = []
            shaped = False
            for i, mean in enumerate(rates):
                if mean >= 0.5:
                    start_s, end_s = _slope_at(i, mean), _slope_at(i + 1, mean)
                else:
                    start_s = end_s = mean
                shaped = shaped or abs(start_s - mean) > 1e-9 or abs(end_s - mean) > 1e-9
                tmp.append((start_s,
                            6.0 * (mean - start_s) - 2.0 * (end_s - start_s),
                            3.0 * (start_s + end_s - 2.0 * mean)))
            if shaped:
                curves = tmp

    def _knot_rate(t: float) -> float:
        if kf is None or kp is None or len(kf) < 2:
            return 1.0
        i = min(max(bisect_right(kf, t), 1), len(kf) - 1)
        span = kf[i] - kf[i - 1]
        if not span > 0.0:
            return 1.0
        rate = (kp[i] - kp[i - 1]) / span
        if not (0.5 <= rate <= 2.0):
            return 1.0
        if curves:
            u = min(1.0, max(0.0, (t - kf[i - 1]) / span))
            s_coef, lin_coef, quad_coef = curves[i - 1]
            return s_coef + u * (lin_coef + u * quad_coef)
        return rate

    tail_rate = 1.0
    if kf is not None and kp is not None:
        tail_rate = 1.0 if bool(out_geom.get("runOn", False)) else \
            min(1.15, max(0.85, _knot_rate(kf[-1])))

    def _position(frame_f: float) -> float:
        if kf is None or kp is None:
            return float(frame_f)
        if frame_f <= kf[0]:
            return kp[0] + (frame_f - kf[0]) * _knot_rate(kf[0])
        if frame_f >= kf[-1]:
            return kp[-1] + (frame_f - kf[-1]) * tail_rate
        i = bisect_right(kf, frame_f)
        span = kf[i] - kf[i - 1]
        u = (frame_f - kf[i - 1]) / span
        if curves:
            s_coef, lin_coef, quad_coef = curves[i - 1]
            return kp[i - 1] + span * (u * (s_coef + u * (0.5 * lin_coef + u * quad_coef / 3.0)))
        return kp[i - 1] + (kp[i] - kp[i - 1]) * u

    r_max = _position(float(f_max))
    r_zero = _position(0.0)
    wraps: List[float] = []
    last_frame = -1
    k = 0
    while True:
        threshold = loop_end + k * length
        k += 1
        if release_at is not None and not threshold < release_at:
            break
        if threshold - snap > r_max:
            break
        if r_zero >= threshold - snap:
            continue
        lo_i, hi_i = 1, f_max
        while lo_i < hi_i:
            mid = (lo_i + hi_i) // 2
            if _position(float(mid)) >= threshold - snap:
                hi_i = mid
            else:
                lo_i = mid + 1
        dest = lo_i
        if release_at is not None and _position(float(dest)) >= release_at - snap:
            break
        if dest != last_frame:
            wraps.append(dest / sr)
            last_frame = dest
    return wraps


def wrap_click_metrics(mono: np.ndarray, sr: int, wrap_times_sec: Sequence[float],
                       window_ms: float = 1.0, baseline_ms: float = 50.0) -> Dict[str, Any]:
    """Peak sample delta in a 1 ms window around each loop wrap, with local baseline."""
    n = mono.shape[0]
    half = max(1, int(round(window_ms * 0.5 * sr / 1000.0)))
    base_half = max(half * 2, int(round(baseline_ms * 0.5 * sr / 1000.0)))
    wraps_out = []
    worst = 0.0
    worst_baseline = 0.0
    for t in wrap_times_sec:
        c = int(round(t * sr))
        if c < 2 or c >= n - 2:
            continue
        lo = max(1, c - half)
        hi = min(n - 1, c + half)
        seg = mono[lo - 1:hi + 1].astype(np.float64)
        d = np.abs(np.diff(seg))
        click = float(d.max()) if d.size else 0.0
        blo = max(1, c - base_half)
        bhi = min(n - 1, c + base_half)
        bseg = mono[blo - 1:bhi + 1].astype(np.float64)
        bd = np.abs(np.diff(bseg))
        # Exclude the wrap window from the baseline. bd[j] is the transition
        # into destination frame blo + j, so click destinations lo..hi map to
        # mask indices lo-blo .. hi-blo inclusive.
        mask = np.ones(bd.size, dtype=bool)
        cut_lo = max(0, lo - blo)
        cut_hi = min(bd.size, hi - blo + 1)
        mask[cut_lo:cut_hi] = False
        baseline = float(bd[mask].max()) if mask.any() else 0.0
        wraps_out.append({"time_sec": round(t, 6), "click": round(click, 6),
                          "baseline_max_delta": round(baseline, 6)})
        worst = max(worst, click)
        worst_baseline = max(worst_baseline, baseline)
    return {
        "wrap_count": len(wraps_out),
        "max_click": worst,
        "max_baseline_delta": worst_baseline,
        "wraps": wraps_out,
    }


def wrap_splice_discontinuity_metrics(
        signal: np.ndarray,
        sr: int,
        wrap_times_sec: Sequence[float],
        straight_ref: Optional[np.ndarray] = None,
        reference_transitions: Optional[Sequence[Any]] = None,
        reference_pairs: Optional[Sequence[Any]] = None,
        threshold: float = 0.08,
        comparison_eps: float = 1e-6) -> Dict[str, Any]:
    """Exact-wrap splice-discontinuity residual against a straight-continuation reference.

    A loop splice directly corrupts only the single transition into the exact
    wrap destination frame ``c``: ``T_obs = x[c] - x[c-1]`` (mono, or per
    channel with the same 0.08 threshold).  Subtracting the defect-free natural
    continuation transition ``T_ref`` gives the unbiased injected/defect step
    ``delta = T_obs - T_ref``.  Natural source derivative, kick transients and
    incoming B transients are present in both and cancel; natural content
    elsewhere in a multi-millisecond window is never sampled.  ``pass`` is
    ``max_k |delta_k| < threshold`` (threshold unchanged at 0.08; a tiny
    comparison guard at PCM precision keeps an exact gate-scale +0.08 step
    failing despite float32/float64 cancellation and quantisation noise).

    ``T_ref`` can be supplied as:
      * ``straight_ref``: a reference waveform aligned to the same frames
        (isolated outgoing deck straight continuation, or mixed A+B through
        master), from which ``ref[c] - ref[c-1]`` is taken;
      * ``reference_transitions``: one scalar (or one per-channel sequence)
        per wrap in wrap-time order;
      * ``reference_pairs``: one ``(prev, curr)`` pair per wrap, giving
        ``curr - prev``.
    Missing references, non-finite transitions, or out-of-range wraps never
    pass: the result is marked fail-closed/inconclusive instead of falling back
    to a window maximum or lowering the threshold.
    """
    x = np.asarray(signal, dtype=np.float64)
    if x.ndim == 1:
        x2 = x[:, None]
    elif x.ndim == 2:
        x2 = x
    else:
        raise ValueError("wrap_splice_discontinuity_metrics expects mono or (frames, channels)")
    n, n_ch = x2.shape
    if n < 2 or n_ch <= 0:
        return {
            "wrap_count": 0,
            "threshold": float(threshold),
            "max_abs_residual": 0.0,
            "pass": False,
            "reference_available": False,
            "inconclusive": True,
            "reasons": ["empty_signal"],
            "wraps": [],
        }

    ref2: Optional[np.ndarray] = None
    if straight_ref is not None:
        r = np.asarray(straight_ref, dtype=np.float64)
        if r.ndim == 1:
            if r.shape[0] != n:
                return {
                    "wrap_count": 0,
                    "threshold": float(threshold),
                    "max_abs_residual": None,
                    "pass": False,
                    "reference_available": False,
                    "inconclusive": True,
                    "reasons": ["straight_ref_length_mismatch"],
                    "wraps": [],
                }
            ref2 = np.broadcast_to(r[:, None], x2.shape)
        elif r.ndim == 2 and r.shape == x2.shape:
            ref2 = r
        else:
            return {
                "wrap_count": 0,
                "threshold": float(threshold),
                "max_abs_residual": None,
                "pass": False,
                "reference_available": False,
                "inconclusive": True,
                "reasons": ["straight_ref_shape_mismatch"],
                "wraps": [],
            }

    ref_trans = list(reference_transitions) if reference_transitions is not None else None
    ref_pairs = list(reference_pairs) if reference_pairs is not None else None
    if ref_trans is not None and ref_pairs is not None:
        return {
            "wrap_count": 0,
            "threshold": float(threshold),
            "max_abs_residual": None,
            "pass": False,
            "reference_available": False,
            "inconclusive": True,
            "reasons": ["ambiguous_reference"],
            "wraps": [],
        }
    has_ref = ref2 is not None or ref_trans is not None or ref_pairs is not None
    if has_ref and ref_trans is not None and len(ref_trans) != len(wrap_times_sec):
        has_ref = False
        len_mismatch = True
    elif has_ref and ref_pairs is not None and len(ref_pairs) != len(wrap_times_sec):
        has_ref = False
        len_mismatch = True
    else:
        len_mismatch = False

    limit = float(threshold) - max(0.0, float(comparison_eps))
    wraps_out: List[Dict[str, Any]] = []
    worst: Optional[float] = None
    reasons: List[str] = []
    inconclusive_reasons: List[str] = []
    if len_mismatch:
        inconclusive_reasons.append("reference_count_mismatch")
    ref_valid = bool(has_ref and not len_mismatch)
    for idx, t in enumerate(wrap_times_sec):
        c = int(round(float(t) * sr))
        if c < 1 or c >= n:
            inconclusive_reasons.append(f"wrap_out_of_range:{idx}")
            ref_valid = False
            continue
        obs = x2[c] - x2[c - 1]
        if not has_ref:
            ref_val: Optional[np.ndarray] = None
        elif ref_trans is not None:
            item = ref_trans[idx]
            arr = np.asarray(item, dtype=np.float64)
            if arr.ndim == 0:
                ref_val = np.full(n_ch, float(arr))
            else:
                ref_val = arr if arr.shape == (n_ch,) else None
        elif ref_pairs is not None:
            item = ref_pairs[idx]
            arr = np.asarray(item, dtype=np.float64)
            if arr.shape == (2,):
                ref_val = np.full(n_ch, float(arr[1] - arr[0]))
            elif arr.shape == (2, n_ch):
                ref_val = arr[1] - arr[0]
            else:
                ref_val = None
        else:
            assert ref2 is not None
            ref_val = ref2[c] - ref2[c - 1]
        if ref_val is None or not np.all(np.isfinite(ref_val)) or not np.all(np.isfinite(obs)):
            inconclusive_reasons.append(f"invalid_reference_or_signal:{idx}")
            ref_valid = False
            wraps_out.append({
                "time_sec": round(float(t), 6),
                "frame": c,
                "observed_transition": float(obs[0]) if n_ch == 1 else [float(v) for v in obs],
                "reference_transition": None,
                "residual": None,
                "residual_abs": None,
                "pass": False,
            })
            continue
        residual = obs - ref_val
        abs_res = np.abs(residual)
        res_max = float(abs_res.max()) if abs_res.size else 0.0
        wrapped_pass = bool(res_max < limit)
        if not wrapped_pass:
            reasons.append(f"residual_ge_{threshold:g}:{idx}")
        if worst is None or res_max > worst:
            worst = res_max
        wraps_out.append({
            "time_sec": round(float(t), 6),
            "frame": c,
            "observed_transition": float(obs[0]) if n_ch == 1 else [float(v) for v in obs],
            "reference_transition": float(ref_val[0]) if n_ch == 1 else [float(v) for v in ref_val],
            "residual": float(residual[0]) if n_ch == 1 else [float(v) for v in residual],
            "residual_abs": res_max,
            "pass": wrapped_pass,
        })
    if not has_ref:
        inconclusive_reasons.append("seam_reference_unavailable")
    reference_available = bool(ref_valid and worst is not None)
    all_reasons = inconclusive_reasons + reasons
    inconclusive = bool(inconclusive_reasons or not reference_available or worst is None)
    all_pass = bool(wraps_out and reference_available and not inconclusive and not reasons and worst < limit)
    return {
        "wrap_count": len(wraps_out),
        "threshold": float(threshold),
        "max_abs_residual": float(worst) if worst is not None else None,
        "pass": all_pass,
        "reference_available": reference_available,
        "inconclusive": inconclusive,
        "reasons": all_reasons,
        "wraps": wraps_out,
    }


def read_f32_stereo(path: str | Path) -> np.ndarray:
    """Read exact-length interleaved stereo float32 PCM (native deck source)."""
    raw = np.fromfile(str(path), dtype="<f4")
    if raw.size == 0 or raw.size % 2 != 0:
        raise ValueError(f"interleaved stereo f32 expected: {path}")
    return np.ascontiguousarray(raw.reshape(-1, 2), dtype=np.float32)


def clean_loop_unrolled_source(source: np.ndarray, loop_start: int, loop_end: int,
                               release_at: Optional[float], seam_samples: int,
                               n_ref: int) -> np.ndarray:
    """Build the straight-continuation deck source for a clean loop render.

    At every unwrapped deck position ``p`` this reproduces the renderer's
    defect-free loop read: loop body before ``loop_end``; a micro-seam blend of
    loop-head ``loop_start + pos`` and tail ``loop_end + pos`` for the first
    ``seam_samples`` positions after a wrap; loop body afterwards; and the
    released tail at/after ``release_at``.  Rendering this PCM with the loop
    disabled (equal loopStart/loopEnd) through the same script, lanes and
    master yields an aligned full-mix reference whose exact-boundary transition
    is the straight continuation.  Missing source samples read as silence.
    """
    x = np.asarray(source, dtype=np.float32)
    if x.ndim != 2 or x.shape[1] != 2:
        raise ValueError("expected stereo source (frames, 2)")
    n_ref_i = int(n_ref)
    if n_ref_i <= 0:
        raise ValueError("n_ref must be positive")
    n_orig = x.shape[0]
    out = np.zeros((n_ref_i, 2), dtype=np.float32)
    if n_orig == 0:
        return out
    p = np.arange(n_ref_i, dtype=np.int64)
    length = int(loop_end) - int(loop_start)
    if length <= 0:
        m = min(n_ref_i, n_orig)
        out[:m] = x[:m]
        return out
    # Renderer Deck::sampleAt casts releaseAt to int64_t for its loop/release
    # branch; matching that truncation keeps the unrolled stream exact.
    rel = int(1e18 if release_at is None else float(release_at))
    before = p < int(loop_end)
    if before.any():
        pb = p[before]
        vb = pb < n_orig
        vals_b = np.zeros((pb.size, 2), dtype=np.float32)
        if vb.any():
            vals_b[vb] = x[pb[vb]]
        out[before] = vals_b
    loop_mask = (p >= int(loop_end)) & (p < rel)
    if loop_mask.any():
        pl = p[loop_mask]
        top = (pl - int(loop_start)) % length
        hidx = int(loop_start) + top
        hvalid = hidx < n_orig
        head = np.zeros((pl.size, 2), dtype=np.float32)
        if hvalid.any():
            head[hvalid] = x[hidx[hvalid]]
        val = head.copy()
        seam_eff = min(int(seam_samples), max(1, length // 2))
        if seam_eff > 1:
            sm = np.where(top < seam_eff)[0]
            if sm.size:
                u = top[sm].astype(np.float64) / float(seam_eff)
                w_in = np.sin(u * (math.pi / 2.0)).astype(np.float32)
                w_tail = np.cos(u * (math.pi / 2.0)).astype(np.float32)
                tidx = int(loop_end) + top[sm]
                tvalid = tidx < n_orig
                tail = np.zeros((sm.size, 2), dtype=np.float32)
                if tvalid.any():
                    tail[tvalid] = x[tidx[tvalid]]
                val[sm] = head[sm] * w_in[:, None] + tail * w_tail[:, None]
        out[loop_mask] = val
    rel_mask = p >= rel
    if rel_mask.any():
        pr = p[rel_mask]
        idx = int(loop_end) + (pr - rel)
        ok = (idx >= 0) & (idx < n_orig)
        vals = np.zeros((pr.size, 2), dtype=np.float32)
        if ok.any():
            vals[ok] = x[idx[ok]]
        out[rel_mask] = vals
    return out


def deck_gain_db(mono: np.ndarray, src_a: np.ndarray, src_b: np.ndarray,
                 geometry: Optional[Dict[str, Any]], sr: int, t0: float, t1: float,
                 max_lag_ms: float = 6.0) -> Optional[Dict[str, float]]:
    """Full-band 2x2 LS deck gains in [t0, t1] using geometry-mapped source slices."""
    s0 = max(0, int(round(t0 * sr)))
    s1 = min(mono.shape[0], int(round(t1 * sr)))
    if s1 - s0 < 64:
        return None
    mix = mono[s0:s1].astype(np.float64)
    frames = np.arange(s0, s1, dtype=np.float64)
    out_geom = _deck_geom(geometry, "out")
    in_geom = _deck_geom(geometry, "in")
    pos_a = deck_source_positions(out_geom, sr, frames)
    pos_b = deck_source_positions(in_geom, sr, frames)
    lags = _lag_candidates(sr, max_lag_ms, 4)
    lag_a, _ = _best_lag(mix, src_a, pos_a, lags)
    av = _sample_source(src_a, pos_a + lag_a)
    ga0 = float(np.dot(mix, av) / np.dot(av, av)) if np.dot(av, av) > 1e-18 else 0.0
    lag_b, _ = _best_lag(mix - ga0 * av, src_b, pos_b, lags)
    bv = _sample_source(src_b, pos_b + lag_b)
    ga, gb = _solve_2x2(mix, av, bv)
    rms_a = float(np.sqrt(np.mean(av * av)))
    rms_b = float(np.sqrt(np.mean(bv * bv)))
    return {
        "g_a": ga, "g_b": gb,
        "a_gain_db": 20.0 * math.log10(max(abs(ga), 1e-12)),
        "b_gain_db": 20.0 * math.log10(max(abs(gb), 1e-12)),
        "a_contrib_db": 20.0 * math.log10(max(abs(ga) * rms_a, 1e-12)),
        "b_contrib_db": 20.0 * math.log10(max(abs(gb) * rms_b, 1e-12)),
    }


def rms_db(samples: np.ndarray) -> float:
    if samples.size == 0:
        return -120.0
    return 20.0 * math.log10(max(float(np.sqrt(np.mean(samples.astype(np.float64) ** 2))), 1e-12))


def landing_energy_step_db(mono: np.ndarray, sr: int, strike_sec: float, bars: float = 2.0,
                           bar_sec: float = 0.0) -> Dict[str, float]:
    """RMS[t_land, t_land + 2 bars) minus RMS[t_land - 2 bars, t_land) per spec."""
    span = bars * bar_sec if bar_sec > 0 else 2.0
    s_strike = int(round(strike_sec * sr))
    s_after_end = min(mono.shape[0], int(round((strike_sec + span) * sr)))
    s_before_start = max(0, int(round((strike_sec - span) * sr)))
    after = rms_db(mono[s_strike:s_after_end])
    before = rms_db(mono[s_before_start:s_strike])
    return {"before_db": before, "after_db": after, "step_db": after - before, "span_sec": span}
