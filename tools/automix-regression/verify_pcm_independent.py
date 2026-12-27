#!/usr/bin/env python3
"""Independent source-vs-rendered WAV verifier for BitChord automix transitions.

Measures directly from PCM waveforms without trusting engine event receipts:
  1. Source-A onset alignment (normalized cross-correlation & lag in ms, +/-250 ms).
  2. Source-B handover alignment (normalized cross-correlation & lag in ms, +/-250 ms).
  3. Audible overlap & takeover presence via 2x2 least-squares deck decomposition
     (early A dominance, pre-handover B presence, post-handover A suppression).
  4. Sample & 4x interpolated true peak (<= -0.5 dBFS), rolling 400 ms RMS
     dip/spike check, non-finite sample detection, and splice click check.
  5. Explicit tolerances, AMBIGUOUS handling for silent/flat signals, and
     mandatory host environment labeling.

Pure Python stdlib implementation (supports 8/16/24/32-bit PCM and 32/64-bit
IEEE float WAV including WAVE_FORMAT_EXTENSIBLE) so CI runs with zero pip installs.
"""

from __future__ import annotations

import argparse
import array
import cmath
import json
import math
import statistics
import struct
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

ENVIRONMENT_LABEL = "HOST_PCM_VERIFICATION (Android hardware unverified)"

DEFAULT_TOLERANCES: Dict[str, float] = {
    "max_onset_lag_ms": 50.0,
    "max_handover_lag_ms": 50.0,
    "min_out_corr": 0.50,
    "min_in_corr": 0.50,
    "min_b_gain_before_handover_db": -15.0,
    "max_a_residual_after_handover_rel_db": -10.0,
    "min_late_b_vs_a_db": 6.0,
    "max_peak_dbfs": -0.5,
    "max_dip_db": 12.0,
    "max_spike_db": 9.0,
    "silence_rms_dbfs": -55.0,
    "search_window_ms": 250.0,
    "max_splice_delta": 0.65,
    "max_splice_ratio": 6.0,
    "clip_sample_threshold": 0.9999,
}

# 4x oversampled windowed-sinc FIR (4 phases x 12 taps) for inter-sample true peak estimation.
_TRUE_PEAK_TAPS = 12
_TRUE_PEAK_PHASES = 4


def _build_true_peak_kernels() -> List[List[float]]:
    half = _TRUE_PEAK_TAPS // 2
    kernels: List[List[float]] = []
    for p in range(_TRUE_PEAK_PHASES):
        frac = p / float(_TRUE_PEAK_PHASES)
        row: List[float] = []
        total = 0.0
        for k in range(_TRUE_PEAK_TAPS):
            x = (k - (half - 1)) - frac
            if abs(x) < 1e-12:
                s = 1.0
            else:
                pix = math.pi * x
                s = math.sin(pix) / pix
            # Hann window over tap span.
            u = (k + 0.5) / float(_TRUE_PEAK_TAPS)
            w = 0.5 - 0.5 * math.cos(2.0 * math.pi * u)
            v = s * w
            row.append(v)
            total += v
        kernels.append([v / total for v in row])
    return kernels


_TP_KERNELS = _build_true_peak_kernels()


def _db(linear: float, floor_db: float = -120.0) -> float:
    if not math.isfinite(linear) or linear <= 0.0:
        return floor_db
    return max(floor_db, 20.0 * math.log10(linear))


def _rms(samples: Sequence[float]) -> float:
    if not samples:
        return 0.0
    acc = 0.0
    for s in samples:
        acc += s * s
    return math.sqrt(acc / len(samples))


def _read_wav_stdlib(path: str | Path) -> Tuple[int, int, List[Sequence[float]]]:
    """Read RIFF/WAVE into (sample_rate, num_channels, channels[ch][frame]) float in [-1, 1]+."""
    raw = Path(path).read_bytes()
    if len(raw) < 12 or raw[:4] != b"RIFF" or raw[8:12] != b"WAVE":
        raise ValueError(f"Unsupported or corrupt WAV header: {path}")

    pos = 12
    fmt_tag: Optional[int] = None
    channels = 0
    sample_rate = 0
    bits_per_sample = 0
    block_align = 0
    data_bytes = b""

    while pos + 8 <= len(raw):
        chunk_id = raw[pos : pos + 4]
        chunk_size = struct.unpack_from("<I", raw, pos + 4)[0]
        payload_start = pos + 8
        payload_end = payload_start + chunk_size
        if payload_end > len(raw):
            raise ValueError(f"Truncated WAV chunk {chunk_id!r} in {path}")
        if chunk_id == b"fmt ":
            if chunk_size < 16:
                raise ValueError(f"Short fmt chunk in {path}")
            fmt_tag, channels, sample_rate, _, block_align, bits_per_sample = struct.unpack_from(
                "<HHIIHH", raw, payload_start
            )
            if fmt_tag == 0xFFFE and chunk_size >= 40:
                subformat_tag = struct.unpack_from("<H", raw, payload_start + 24)[0]
                fmt_tag = subformat_tag
        elif chunk_id == b"data":
            data_bytes = raw[payload_start:payload_end]
        pos = payload_end + (chunk_size & 1)

    if fmt_tag is None or channels <= 0 or sample_rate <= 0 or block_align <= 0:
        raise ValueError(f"Missing fmt chunk in {path}")
    if not data_bytes:
        return sample_rate, channels, [[] for _ in range(channels)]

    num_frames = len(data_bytes) // block_align
    bytes_per_sample = bits_per_sample // 8
    if block_align < channels * bytes_per_sample:
        raise ValueError(f"Invalid block_align={block_align} in {path}")

    # Packed doubles: the same values in a quarter of a list's memory. A pair of songs took over 3 GB.
    ch_data = [array.array("d", bytes(8 * num_frames)) for _ in range(channels)]

    if fmt_tag == 1:  # Integer PCM
        if bits_per_sample == 8:
            for f in range(num_frames):
                base = f * block_align
                for c in range(channels):
                    ch_data[c][f] = (data_bytes[base + c] - 128) / 128.0
        elif bits_per_sample == 16:
            scale = 1.0 / 32768.0
            for f in range(num_frames):
                vals = struct.unpack_from(f"<{channels}h", data_bytes, f * block_align)
                for c in range(channels):
                    ch_data[c][f] = vals[c] * scale
        elif bits_per_sample == 24:
            scale = 1.0 / 8388608.0
            for f in range(num_frames):
                base = f * block_align
                for c in range(channels):
                    b = data_bytes[base + c * 3 : base + c * 3 + 3]
                    v = b[0] | (b[1] << 8) | (b[2] << 16)
                    if v & 0x800000:
                        v -= 0x1000000
                    ch_data[c][f] = v * scale
        elif bits_per_sample == 32:
            scale = 1.0 / 2147483648.0
            for f in range(num_frames):
                vals = struct.unpack_from(f"<{channels}i", data_bytes, f * block_align)
                for c in range(channels):
                    ch_data[c][f] = vals[c] * scale
        else:
            raise ValueError(f"Unsupported PCM bit depth {bits_per_sample} in {path}")
    elif fmt_tag == 3:  # IEEE Float
        if bits_per_sample == 32:
            for f in range(num_frames):
                vals = struct.unpack_from(f"<{channels}f", data_bytes, f * block_align)
                for c in range(channels):
                    ch_data[c][f] = float(vals[c])
        elif bits_per_sample == 64:
            for f in range(num_frames):
                vals = struct.unpack_from(f"<{channels}d", data_bytes, f * block_align)
                for c in range(channels):
                    ch_data[c][f] = float(vals[c])
        else:
            raise ValueError(f"Unsupported float bit depth {bits_per_sample} in {path}")
    else:
        raise ValueError(f"Unsupported WAV format tag {fmt_tag:#x} in {path}")

    return sample_rate, channels, ch_data


def _to_mono(channels: Sequence[Sequence[float]]) -> Sequence[float]:
    if not channels:
        return []
    n = len(channels[0])
    if len(channels) == 1:
        return channels[0]
    inv = 1.0 / len(channels)
    return array.array("d", (sum(ch[i] for ch in channels) * inv for i in range(n)))


# What the app always does to the phone speaker (AudioOutputStatus.PHONE_*, club_dsp_rack.h).
SPEAKER_MONO_BASS_HZ = 300.0
SPEAKER_HIGH_PASS_HZ = 160.0


def _butterworth(sr: int, hz: float, low: bool) -> Tuple[float, float, float, float]:
    """b0, b1, a1, a2 of vc108::Biquad low/high pass at Q = 0.7071. b2 equals b0."""
    omega = 2.0 * math.pi * hz / sr
    cosine, alpha = math.cos(omega), math.sin(omega) / math.sqrt(2.0)
    inv = 1.0 / (1.0 + alpha)
    b0 = 0.5 * (1.0 - cosine if low else 1.0 + cosine) * inv
    return b0, 2.0 * b0 if low else -2.0 * b0, -2.0 * cosine * inv, (1.0 - alpha) * inv


def _speaker_path(mono: Sequence[float], sr: int) -> Sequence[float]:
    """The mono sum of a song after the always-on phone speaker filters.

    A speaker capture is taken after these filters, so comparing it with the untouched song
    measures the filters, not the playback. The overlap-only presence and mid-dip trims
    (at most 1.5 dB) are left out: they are part of what the capture is checked for.
    """
    low = _butterworth(sr, SPEAKER_MONO_BASS_HZ, True)
    high = _butterworth(sr, SPEAKER_MONO_BASS_HZ, False)
    guard = _butterworth(sr, SPEAKER_HIGH_PASS_HZ, False)
    # Whole songs pass through here: one loop and a packed result keep this to 8 bytes a frame.
    out = array.array("d", bytes(8 * len(mono)))
    state = [[0.0, 0.0] for _ in range(6)]

    def tick(stage: int, c: Tuple[float, float, float, float], x: float) -> float:
        z = state[stage]
        y = c[0] * x + z[0]
        z[0] = c[1] * x - c[2] * y + z[1]
        z[1] = c[0] * x - c[3] * y
        return y

    for i, x in enumerate(mono):
        joined = tick(1, low, tick(0, low, x)) + tick(3, high, tick(2, high, x))
        out[i] = tick(5, guard, tick(4, guard, joined))
    return out


def _next_pow2(n: int) -> int:
    p = 1
    while p < n:
        p <<= 1
    return p


def _fft_iterative(buf: List[complex], invert: bool) -> None:
    """In-place radix-2 Cooley-Tukey FFT in pure Python."""
    n = len(buf)
    j = 0
    for i in range(1, n):
        bit = n >> 1
        while j & bit:
            j ^= bit
            bit >>= 1
        j |= bit
        if i < j:
            buf[i], buf[j] = buf[j], buf[i]

    length = 2
    sign = 2.0 if invert else -2.0
    while length <= n:
        half = length >> 1
        angle = sign * math.pi / length
        wlen = cmath.rect(1.0, angle)
        for i in range(0, n, length):
            w = 1.0 + 0.0j
            for k in range(half):
                u = buf[i + k]
                v = buf[i + k + half] * w
                buf[i + k] = u + v
                buf[i + k + half] = u - v
                w *= wlen
        length <<= 1

    if invert:
        inv_n = 1.0 / n
        for i in range(n):
            buf[i] *= inv_n


def _boxcar_downsample(sig: Sequence[float], factor: int) -> List[float]:
    if factor <= 1:
        return list(sig)
    out_len = len(sig) // factor
    inv = 1.0 / factor
    return [sum(sig[i * factor : (i + 1) * factor]) * inv for i in range(out_len)]


def _slice_zero_padded(sig: Sequence[float], start: int, length: int) -> List[float]:
    if length <= 0:
        return []
    out = [0.0] * length
    src_lo = max(0, start)
    src_hi = min(len(sig), start + length)
    if src_hi > src_lo:
        dst_lo = src_lo - start
        out[dst_lo : dst_lo + (src_hi - src_lo)] = sig[src_lo:src_hi]
    return out


def _norm_corr_direct(x: Sequence[float], y: Sequence[float]) -> float:
    n = min(len(x), len(y))
    if n == 0:
        return 0.0
    dot = 0.0
    ex = 0.0
    ey = 0.0
    for i in range(n):
        xi = x[i]
        yi = y[i]
        dot += xi * yi
        ex += xi * xi
        ey += yi * yi
    denom = math.sqrt(ex * ey)
    if denom <= 1e-18:
        return 0.0
    return max(-1.0, min(1.0, dot / denom))


def _best_positive_lag(
    target: Sequence[float],
    ref: Sequence[float],
    expected_start: int,
    max_lag_frames: int,
    sample_rate: int,
) -> Tuple[float, int]:
    """Find best positive-polarity alignment of target to ref within +/- max_lag_frames.

    Lag sign convention matches _correlate_with_lag: positive lag means target[0]
    matches ref[expected_start + lag]. Only positive correlations are considered, so
    an inverted-polarity (negative-correlation) match is never accepted.

    Uses a coarse (~3 kHz) then fine (~6 kHz) boxcar-decimated search, followed by an
    exact full-rate normalized correlation at the selected lag. Returns (0.0, 0) when
    no positive-correlation alignment exists.
    """
    n = len(target)
    if n == 0 or len(ref) == 0 or sample_rate <= 0:
        return 0.0, 0
    max_lag_frames = max(0, int(max_lag_frames))
    fine_factor = max(1, sample_rate // 6000)
    coarse_factor = fine_factor * max(1, (sample_rate // 3000) // fine_factor)
    bound = (max_lag_frames // coarse_factor) * coarse_factor
    if bound <= 0:
        y = _slice_zero_padded(ref, expected_start, n)
        c = _norm_corr_direct(target, y)
        return (c, 0) if c > 0.0 else (0.0, 0)

    padded = _slice_zero_padded(ref, expected_start - bound, n + 2 * bound)
    t_coarse = _boxcar_downsample(target, coarse_factor)
    p_coarse = _boxcar_downsample(padded, coarse_factor)
    n_coarse = len(t_coarse)
    if n_coarse <= 0:
        return 0.0, 0
    e_t_coarse = sum(v * v for v in t_coarse)
    if e_t_coarse <= 1e-18:
        return 0.0, 0
    prefix_coarse = [0.0] * (len(p_coarse) + 1)
    for i, v in enumerate(p_coarse):
        prefix_coarse[i + 1] = prefix_coarse[i] + v * v
    offset_coarse = bound // coarse_factor
    k_max_coarse = bound // coarse_factor
    best_coarse = 0.0
    best_k = 0
    for k in range(-k_max_coarse, k_max_coarse + 1):
        start = offset_coarse + k
        if start < 0 or start + n_coarse > len(p_coarse):
            continue
        dot = 0.0
        for i in range(n_coarse):
            dot += t_coarse[i] * p_coarse[start + i]
        if dot <= 0.0:
            continue
        e_src = prefix_coarse[start + n_coarse] - prefix_coarse[start]
        denom = math.sqrt(e_t_coarse * e_src)
        if denom <= 1e-18:
            continue
        c = dot / denom
        if c > best_coarse:
            best_coarse = c
            best_k = k
    if best_coarse <= 0.0:
        return 0.0, 0

    # Fine refinement around the coarse peak.
    t_fine = _boxcar_downsample(target, fine_factor)
    p_fine = _boxcar_downsample(padded, fine_factor)
    n_fine = len(t_fine)
    e_t_fine = sum(v * v for v in t_fine)
    center_lag = best_k * coarse_factor
    if n_fine <= 0 or e_t_fine <= 1e-18:
        lag = center_lag
    else:
        prefix_fine = [0.0] * (len(p_fine) + 1)
        for i, v in enumerate(p_fine):
            prefix_fine[i + 1] = prefix_fine[i] + v * v
        offset_fine = bound // fine_factor
        k_max_fine = bound // fine_factor
        k2_lo = max(-k_max_fine, (center_lag - coarse_factor) // fine_factor)
        k2_hi = min(k_max_fine, (center_lag + coarse_factor) // fine_factor)
        best_fine = 0.0
        best_k2 = None
        for k2 in range(k2_lo, k2_hi + 1):
            start = offset_fine + k2
            if start < 0 or start + n_fine > len(p_fine):
                continue
            dot = 0.0
            for i in range(n_fine):
                dot += t_fine[i] * p_fine[start + i]
            if dot <= 0.0:
                continue
            e_src = prefix_fine[start + n_fine] - prefix_fine[start]
            denom = math.sqrt(e_t_fine * e_src)
            if denom <= 1e-18:
                continue
            c = dot / denom
            if c > best_fine:
                best_fine = c
                best_k2 = k2
        lag = best_k2 * fine_factor if best_k2 is not None else center_lag

    y = _slice_zero_padded(ref, expected_start + lag, n)
    c_pos = _norm_corr_direct(target, y)
    if c_pos <= 0.0:
        return 0.0, 0
    # Positive polarity only: if the zero-lag alignment is strongly inverted and
    # at least as strong as the best positive lobe, reject the match instead of
    # re-labeling an inverted signal as a periodic time shift.
    y_zero = _slice_zero_padded(ref, expected_start, n)
    c_zero = _norm_corr_direct(target, y_zero)
    if c_zero < 0.0 and abs(c_zero) >= c_pos:
        return 0.0, 0
    return c_pos, lag


def _correlate_with_lag(
    target: Sequence[float],
    ref: Sequence[float],
    expected_start: int,
    max_lag_frames: int,
    sample_rate: int,
    silence_rms_dbfs: float,
) -> Dict[str, Any]:
    """Search ref around expected_start +/- max_lag_frames for best match to target.

    Lag sign convention:
      positive lag (+ms) means target[0] matches ref[expected_start + lag].
    """
    n_t = len(target)
    t_rms = _rms(target)
    t_rms_db = _db(t_rms)
    search_buf = _slice_zero_padded(ref, expected_start - max_lag_frames, n_t + 2 * max_lag_frames)
    ref_rms = _rms(search_buf)
    ref_rms_db = _db(ref_rms)

    if n_t == 0 or len(ref) == 0:
        return {
            "corr": 0.0,
            "negative_peak_corr": 0.0,
            "lag_frames": 0,
            "lag_ms": 0.0,
            "target_rms_db": t_rms_db,
            "ref_rms_db": ref_rms_db,
            "target_silent": True,
            "ref_silent": True,
        }

    target_silent = t_rms_db < silence_rms_dbfs
    ref_silent = ref_rms_db < silence_rms_dbfs
    if target_silent or ref_silent:
        return {
            "corr": 0.0,
            "negative_peak_corr": 0.0,
            "lag_frames": 0,
            "lag_ms": 0.0,
            "target_rms_db": t_rms_db,
            "ref_rms_db": ref_rms_db,
            "target_silent": target_silent,
            "ref_silent": ref_silent,
        }

    # Coarse anti-aliased FFT cross-correlation (~6-8 kHz effective rate) + native-rate refinement.
    # For very high-frequency synthetic tones, also try a mild stride factor=1 if buffer is small.
    target_ds_rate = 8000
    factor = max(1, sample_rate // target_ds_rate)
    if len(search_buf) <= 4096:
        factor = 1
    t_ds = _boxcar_downsample(target, factor)
    s_ds = _boxcar_downsample(search_buf, factor)
    if len(t_ds) < 8 or len(s_ds) < len(t_ds):
        factor = 1
        t_ds = list(target)
        s_ds = list(search_buf)

    n_fft = _next_pow2(len(s_ds) + len(t_ds))
    fa = [complex(v) for v in s_ds] + [0.0j] * (n_fft - len(s_ds))
    fb = [complex(v) for v in reversed(t_ds)] + [0.0j] * (n_fft - len(t_ds))
    _fft_iterative(fa, invert=False)
    _fft_iterative(fb, invert=False)
    for i in range(n_fft):
        fa[i] *= fb[i]
    _fft_iterative(fa, invert=True)

    # Prefix energy of s_ds for exact normalized correlation across every coarse shift.
    prefix_e = [0.0] * (len(s_ds) + 1)
    for i, v in enumerate(s_ds):
        prefix_e[i + 1] = prefix_e[i] + v * v
    e_t = sum(v * v for v in t_ds)
    max_shift_ds = min(len(s_ds) - len(t_ds), (2 * max_lag_frames) // factor)
    t_len_ds = len(t_ds)

    scored: List[Tuple[float, int]] = []
    min_coarse_corr = 2.0
    min_coarse_k = 0
    for k in range(max_shift_ds + 1):
        e_win = prefix_e[k + t_len_ds] - prefix_e[k]
        denom = math.sqrt(e_t * e_win)
        c = (fa[k + t_len_ds - 1].real / denom) if denom > 1e-18 else 0.0
        scored.append((c, k))
        if c < min_coarse_corr:
            min_coarse_corr = c
            min_coarse_k = k
    scored.sort(key=lambda item: item[0], reverse=True)

    # Select well-separated top coarse peaks to refine at full sample rate.
    candidates: List[int] = []
    min_sep = max(1, (sample_rate // 200) // factor)  # ~5 ms separation
    for _, k in scored:
        if all(abs(k - prev) >= min_sep for prev in candidates):
            candidates.append(k)
        if len(candidates) >= 6:
            break
    if 0 not in candidates:
        candidates.append((max_lag_frames) // factor)

    best_corr = -2.0
    best_lag = 0
    refine_half = max(factor + 2, 16)
    seen_lags = set()
    for k in candidates:
        center_lag = k * factor - max_lag_frames
        lo = max(-max_lag_frames, center_lag - refine_half)
        hi = min(max_lag_frames, center_lag + refine_half)
        # Step coarsely first if refine_half is wide, then exact 1-sample around best.
        for lag in range(lo, hi + 1):
            if lag in seen_lags:
                continue
            seen_lags.add(lag)
            y = _slice_zero_padded(ref, expected_start + lag, n_t)
            c = _norm_corr_direct(target, y)
            if c > best_corr:
                best_corr = c
                best_lag = lag

    # Measure the most negative correlation peak so inverted polarity cannot be
    # re-labeled as a positive match via a periodic or sliding-delay lobe.
    neg_center_lag = min_coarse_k * factor - max_lag_frames
    negative_peak_corr = 0.0
    for lag in range(
        max(-max_lag_frames, neg_center_lag - factor),
        min(max_lag_frames, neg_center_lag + factor) + 1,
    ):
        y = _slice_zero_padded(ref, expected_start + lag, n_t)
        c = _norm_corr_direct(target, y)
        if c < negative_peak_corr:
            negative_peak_corr = c

    return {
        "corr": round(best_corr, 6),
        "negative_peak_corr": round(negative_peak_corr, 6),
        "lag_frames": best_lag,
        "lag_ms": round(best_lag * 1000.0 / sample_rate, 3),
        "target_rms_db": round(t_rms_db, 3),
        "ref_rms_db": round(ref_rms_db, 3),
        "target_silent": False,
        "ref_silent": False,
    }


def _decompose_two_decks(
    mix: Sequence[float],
    src_a: Sequence[float],
    src_b: Sequence[float],
) -> Dict[str, float]:
    """2x2 least-squares projection of mix onto aligned Deck A and Deck B slices."""
    n = min(len(mix), len(src_a), len(src_b))
    if n == 0:
        return {
            "g_a": 0.0,
            "g_b": 0.0,
            "rms_a_src": 0.0,
            "rms_b_src": 0.0,
            "rms_a_contrib": 0.0,
            "rms_b_contrib": 0.0,
            "corr_a": 0.0,
            "corr_b": 0.0,
        }
    aa = ab = bb = ya = yb = yy = 0.0
    for i in range(n):
        a = src_a[i]
        b = src_b[i]
        y = mix[i]
        aa += a * a
        ab += a * b
        bb += b * b
        ya += y * a
        yb += y * b
        yy += y * y

    det = aa * bb - ab * ab
    if aa > 1e-18 and bb > 1e-18 and abs(det) > 1e-12 * aa * bb:
        g_a = (bb * ya - ab * yb) / det
        g_b = (aa * yb - ab * ya) / det
    else:
        g_a = (ya / aa) if aa > 1e-18 else 0.0
        g_b = (yb / bb) if bb > 1e-18 else 0.0

    rms_a_src = math.sqrt(aa / n)
    rms_b_src = math.sqrt(bb / n)
    corr_a = (ya / math.sqrt(yy * aa)) if (yy > 1e-18 and aa > 1e-18) else 0.0
    corr_b = (yb / math.sqrt(yy * bb)) if (yy > 1e-18 and bb > 1e-18) else 0.0
    return {
        "g_a": g_a,
        "g_b": g_b,
        "rms_a_src": rms_a_src,
        "rms_b_src": rms_b_src,
        "rms_a_contrib": abs(g_a) * rms_a_src,
        "rms_b_contrib": abs(g_b) * rms_b_src,
        "corr_a": max(-1.0, min(1.0, corr_a)),
        "corr_b": max(-1.0, min(1.0, corr_b)),
    }


def _interp_deck_sec(
    deck_geom: Dict[str, Any],
    t_mix_sec: float,
    fallback_start_sec: float,
    sample_rate: int,
) -> float:
    """Interpolate exact source track seconds at mix time t_mix_sec using knotFrames/knotPositions."""
    k_frames = deck_geom.get("knotFrames")
    k_pos = deck_geom.get("knotPositions")
    if isinstance(k_frames, list) and isinstance(k_pos, list) and len(k_frames) >= 2 and len(k_frames) == len(k_pos):
        reg = float(deck_geom.get("regionStartSec", 0.0))
        target_f = t_mix_sec * sample_rate
        if target_f <= float(k_frames[0]):
            return reg + float(k_pos[0]) / sample_rate
        if target_f >= float(k_frames[-1]):
            extra = target_f - float(k_frames[-1])
            return reg + (float(k_pos[-1]) + extra) / sample_rate
        for idx in range(len(k_frames) - 1):
            f0 = float(k_frames[idx])
            f1 = float(k_frames[idx + 1])
            if f0 <= target_f <= f1 and f1 > f0:
                u = (target_f - f0) / (f1 - f0)
                p = float(k_pos[idx]) + u * (float(k_pos[idx + 1]) - float(k_pos[idx]))
                return reg + p / sample_rate
    return fallback_start_sec + t_mix_sec


def _resolve_timings(
    plan: Dict[str, Any],
    geometry: Optional[Dict[str, Any]],
    sample_rate: int,
    trans_dur_sec: float,
) -> Dict[str, float]:
    """Resolve planned source coordinates strictly from geometry.json / plan.json."""
    geom = geometry or {}
    out_geom = geom.get("out") if isinstance(geom.get("out"), dict) else {}
    in_geom = (
        geom.get("inbound")
        if isinstance(geom.get("inbound"), dict)
        else (geom.get("in") if isinstance(geom.get("in"), dict) else {})
    )

    # out_start_sec: explicit -> geometry.out (regionStartSec + knotPositions[0]/sr) -> plan.frozenExitMs
    if "out_start_sec" in geom:
        out_start_sec = float(geom["out_start_sec"])
    elif out_geom.get("knotPositions"):
        out_start_sec = float(out_geom.get("regionStartSec", 0.0)) + float(out_geom["knotPositions"][0]) / sample_rate
    else:
        out_start_sec = float(plan.get("frozenExitMs", 0.0)) / 1000.0

    # overlap_sec: explicit -> plan.overlapDurationMs -> geometry.handoverMixSec -> transition duration
    if "overlap_duration_sec" in geom:
        overlap_sec = float(geom["overlap_duration_sec"])
    elif "overlapDurationMs" in plan:
        overlap_sec = float(plan["overlapDurationMs"]) / 1000.0
    elif "handoverMixSec" in geom:
        overlap_sec = float(geom["handoverMixSec"])
    else:
        overlap_sec = trans_dur_sec

    handover_sec = float(geom.get("handoverMixSec", geom.get("handover_sec", overlap_sec)))

    # in_start_sec: explicit -> geometry.inbound knotPositions[0] (exact t=0 source pos) -> plan.frozenEntryMs -> incomingStartTrackSec
    if "in_start_sec" in geom:
        in_start_sec = float(geom["in_start_sec"])
    elif in_geom.get("knotPositions"):
        in_start_sec = float(in_geom.get("regionStartSec", 0.0)) + float(in_geom["knotPositions"][0]) / sample_rate
    elif "frozenEntryMs" in plan:
        in_start_sec = float(plan["frozenEntryMs"]) / 1000.0
    elif "incomingStartTrackSec" in geom:
        in_start_sec = float(geom["incomingStartTrackSec"])
    else:
        in_start_sec = 0.0

    # in_end_sec: explicit -> geometry.inbound (regionStartSec + knotPositions[-1]/sr) -> handoverTrackSec -> in_start + overlap
    if "in_end_sec" in geom:
        in_end_sec = float(geom["in_end_sec"])
    elif in_geom.get("knotPositions"):
        in_end_sec = float(in_geom.get("regionStartSec", 0.0)) + float(in_geom["knotPositions"][-1]) / sample_rate
    elif "handoverTrackSec" in geom:
        in_end_sec = float(geom["handoverTrackSec"])
    else:
        in_end_sec = in_start_sec + overlap_sec

    return {
        "out_start_sec": out_start_sec,
        "in_start_sec": in_start_sec,
        "in_end_sec": in_end_sec,
        "overlap_sec": overlap_sec,
        "handover_sec": handover_sec,
    }


def _check_peaks_and_clicks(
    channels: List[List[float]],
    mono: Sequence[float],
    sample_rate: int,
    clip_threshold: float,
    boundary_secs: Optional[Sequence[float]] = None,
) -> Dict[str, Any]:
    non_finite_count = 0
    clipped_samples = 0
    sample_peak = 0.0
    for ch in channels:
        for v in ch:
            if not math.isfinite(v):
                non_finite_count += 1
                continue
            av = abs(v)
            if av > sample_peak:
                sample_peak = av
            if av >= clip_threshold:
                clipped_samples += 1

    # 4x windowed-sinc interpolated peak near any region >= 50% of max peak (min 0.25).
    tp_linear = sample_peak
    if non_finite_count == 0 and sample_peak > 0.0:
        half = _TRUE_PEAK_TAPS // 2
        gate = max(0.25, sample_peak * 0.5)
        for ch in channels:
            n = len(ch)
            for i in range(half, n - half):
                if abs(ch[i]) < gate:
                    continue
                base = i - (half - 1)
                for p in range(1, _TRUE_PEAK_PHASES):
                    k = _TP_KERNELS[p]
                    acc = 0.0
                    for j in range(_TRUE_PEAK_TAPS):
                        acc += ch[base + j] * k[j]
                    av = abs(acc)
                    if av > tp_linear:
                        tp_linear = av

    # Boundary click / splice discontinuity check on mono (around splice/handover boundaries when known).
    max_delta = 0.0
    max_delta_frame = 0
    deltas: List[float] = []
    stride = max(1, len(mono) // 20000)
    win_half = int(round(0.050 * sample_rate))
    boundary_ranges: List[Tuple[int, int]] = []
    if boundary_secs:
        for b_sec in boundary_secs:
            c = int(round(b_sec * sample_rate))
            lo = max(1, c - win_half)
            hi = min(len(mono), c + win_half + 1)
            if lo < hi:
                boundary_ranges.append((lo, hi))
    for i in range(1, len(mono)):
        if math.isfinite(mono[i]) and math.isfinite(mono[i - 1]):
            d = abs(mono[i] - mono[i - 1])
            if not boundary_ranges or any(lo <= i < hi for lo, hi in boundary_ranges):
                if d > max_delta:
                    max_delta = d
                    max_delta_frame = i
            if i % stride == 0:
                deltas.append(d)
    p99_delta = 0.0
    if deltas:
        deltas.sort()
        idx = min(len(deltas) - 1, int(0.99 * len(deltas)))
        p99_delta = deltas[idx]
    splice_ratio = (max_delta / p99_delta) if p99_delta > 1e-6 else (0.0 if max_delta < 1e-6 else 999.0)

    return {
        "non_finite_count": non_finite_count,
        "clipped_samples": clipped_samples,
        "sample_peak_linear": round(sample_peak, 6),
        "sample_peak_dbfs": round(_db(sample_peak), 3),
        "peak_linear": round(tp_linear, 6),
        "peak_dbfs": round(_db(tp_linear), 3),
        "max_sample_delta": round(max_delta, 6),
        "max_delta_ms": round(max_delta_frame * 1000.0 / sample_rate, 3),
        "p99_sample_delta": round(p99_delta, 6),
        "splice_discontinuity_ratio": round(splice_ratio, 3),
    }


def _rolling_rms_envelope(
    mono: Sequence[float],
    sample_rate: int,
    win_ms: float = 400.0,
    hop_ms: float = 50.0,
) -> Dict[str, float]:
    n = len(mono)
    if n == 0:
        return {"min_db": -120.0, "max_db": -120.0, "median_db": -120.0, "dip_db": 0.0, "spike_db": 0.0}
    win = max(1, min(n, int(round(sample_rate * win_ms / 1000.0))))
    hop = max(1, int(round(sample_rate * hop_ms / 1000.0)))
    dbs: List[float] = []
    # Prefix sum of squares for O(N) rolling RMS.
    prefix = [0.0] * (n + 1)
    for i, v in enumerate(mono):
        fv = v if math.isfinite(v) else 0.0
        prefix[i + 1] = prefix[i] + fv * fv
    start = 0
    while start + win <= n:
        rms = math.sqrt((prefix[start + win] - prefix[start]) / win)
        dbs.append(_db(rms))
        start += hop
    if not dbs:
        dbs.append(_db(math.sqrt(prefix[n] / n)))
    min_db = min(dbs)
    max_db = max(dbs)
    med_db = statistics.median(dbs)
    return {
        "min_db": round(min_db, 3),
        "max_db": round(max_db, 3),
        "median_db": round(med_db, 3),
        "dip_db": round(max(0.0, med_db - min_db), 3),
        "spike_db": round(max(0.0, max_db - med_db), 3),
    }


def verify_transition(
    out_wav: str | Path,
    in_wav: str | Path,
    transition_wav: str | Path,
    plan: Dict[str, Any],
    geometry: Optional[Dict[str, Any]] = None,
    tolerances: Optional[Dict[str, float]] = None,
    route: str = "dry",
) -> Dict[str, Any]:
    """Verify rendered transition.wav independently against raw out_wav and in_wav.

    [route] says what the transition was recorded after: "dry" for a host render, "speaker" for a
    phone speaker capture. It only filters the two reference songs. No tolerance changes with it.
    """
    if route not in ("dry", "speaker"):
        raise ValueError(f"Unknown route: {route}")
    tol = dict(DEFAULT_TOLERANCES)
    if tolerances:
        tol.update(tolerances)

    out_sr, _, out_ch = _read_wav_stdlib(out_wav)
    in_sr, _, in_ch = _read_wav_stdlib(in_wav)
    tr_sr, tr_channels_count, tr_ch = _read_wav_stdlib(transition_wav)
    if out_sr != tr_sr or in_sr != tr_sr:
        raise ValueError(f"Sample rate mismatch: out={out_sr}, in={in_sr}, transition={tr_sr}")

    sr = tr_sr
    out_mono = _to_mono(out_ch)
    in_mono = _to_mono(in_ch)
    del out_ch, in_ch
    if route == "speaker":
        out_mono, in_mono = _speaker_path(out_mono, sr), _speaker_path(in_mono, sr)
    tr_mono = _to_mono(tr_ch)
    tr_frames = len(tr_mono)
    tr_dur_sec = tr_frames / float(sr) if sr > 0 else 0.0

    timings = _resolve_timings(plan, geometry, sr, tr_dur_sec)
    out_start_sec = timings["out_start_sec"]
    in_start_sec = timings["in_start_sec"]
    in_end_sec = timings["in_end_sec"]
    overlap_sec = timings["overlap_sec"]
    handover_sec = timings["handover_sec"]

    geom = geometry or {}
    out_geom = geom.get("out") if isinstance(geom.get("out"), dict) else {}
    in_geom = (
        geom.get("inbound")
        if isinstance(geom.get("inbound"), dict)
        else (geom.get("in") if isinstance(geom.get("in"), dict) else {})
    )
    release_sec = min(overlap_sec, handover_sec)
    has_in_knots = isinstance(in_geom.get("knotFrames"), list) and len(in_geom.get("knotFrames")) >= 2

    reasons: List[str] = []
    ambiguous_reasons: List[str] = []

    peak_info = _check_peaks_and_clicks(
        tr_ch, tr_mono, sr, tol["clip_sample_threshold"],
        boundary_secs=[0.0, release_sec, handover_sec],
    )
    if peak_info["non_finite_count"] > 0:
        reasons.append("NON_FINITE_PCM")

    # Measure energy dip/spike across the actual overlap + 0.5 s handover landing window
    # (never blaming the transition for breakdowns 15+ s later inside unmodified solo track B).
    overlap_eval_frames = min(tr_frames, max(1, int(round((release_sec + 0.5) * sr))))
    env = _rolling_rms_envelope(tr_mono[:overlap_eval_frames], sr, win_ms=400.0, hop_ms=50.0)

    max_lag_frames = int(round(tol["search_window_ms"] * sr / 1000.0))

    # 1. Source-A onset alignment (opening 0.5-1.5 s slice).
    a_slice_sec = min(1.5, max(0.5, release_sec * 0.25))
    a_slice_frames = max(1, min(int(round(a_slice_sec * sr)), max(1, int(tr_frames * 0.45))))
    a_open_slice = tr_mono[:a_slice_frames]
    out_expected_start = int(round(out_start_sec * sr))
    out_align = _correlate_with_lag(
        target=a_open_slice,
        ref=out_mono,
        expected_start=out_expected_start,
        max_lag_frames=max_lag_frames,
        sample_rate=sr,
        silence_rms_dbfs=tol["silence_rms_dbfs"],
    )

    # Filter group delay can slide across a long opening slice (e.g. a resonant HPF
    # sweep), lowering whole-slice correlation even though every local segment tracks
    # the outgoing source. Evaluate 200 ms sub-windows within +/-6 ms of the detected
    # onset lag (positive polarity only) and accept their median only if it passes.
    if (
        not out_align["target_silent"]
        and not out_align["ref_silent"]
        and out_align["corr"] < tol["min_out_corr"]
        and abs(out_align["lag_ms"]) <= tol["max_onset_lag_ms"]
    ):
        sub_win_frames = int(round(0.2 * sr))
        sub_hop_frames = max(1, int(round(0.1 * sr)))
        sub_max_lag_frames = int(round(0.006 * sr))
        if sub_win_frames > 0 and a_slice_frames >= sub_win_frames:
            starts = list(range(0, a_slice_frames - sub_win_frames + 1, sub_hop_frames))
            if not starts:
                starts = [0]
            if starts[-1] + sub_win_frames < a_slice_frames:
                starts.append(a_slice_frames - sub_win_frames)
            sub_corrs: List[float] = []
            sub_lags_ms: List[float] = []
            for start in starts:
                target_sub = tr_mono[start : start + sub_win_frames]
                src_sec = _interp_deck_sec(out_geom, start / float(sr), out_start_sec, sr)
                expected_sub = int(round(src_sec * sr)) + out_align["lag_frames"]
                c_sub, lag_sub = _best_positive_lag(
                    target_sub, out_mono, expected_sub, sub_max_lag_frames, sr
                )
                # Every sub-window counts toward the median; rejected/inverted windows
                # contribute 0.0 rather than being silently dropped.
                sub_corrs.append(c_sub if c_sub > 0.0 else 0.0)
                sub_lags_ms.append(
                    (out_align["lag_frames"] + lag_sub) * 1000.0 / sr if c_sub > 0.0 else 0.0
                )
            if sub_corrs:
                median_sub = statistics.median(sub_corrs)
                out_align["full_slice_corr"] = out_align["corr"]
                out_align["subwindow_count"] = len(sub_corrs)
                out_align["subwindow_median_corr"] = round(median_sub, 6)
                out_align["subwindow_lags_ms"] = [round(v, 3) for v in sub_lags_ms]
                if median_sub > 0.0 and median_sub >= tol["min_out_corr"]:
                    out_align["corr"] = round(median_sub, 6)
                    out_align["corr_source"] = "subwindow_median"

    out_neg = out_align.get("negative_peak_corr", 0.0)
    if out_neg < 0.0 and abs(out_neg) > out_align["corr"]:
        out_align["polarity_inverted"] = True
        out_align["corr"] = round(out_neg, 6)

    # 2. Source-B handover alignment (post-handover slice or final 0.5-1.5 s).
    post_handover_sec = tr_dur_sec - handover_sec
    if post_handover_sec >= 0.5:
        b_slice_frames = min(int(round(1.5 * sr)), int(round(post_handover_sec * sr)))
        b_slice_start = int(round(handover_sec * sr))
        b_slice_end = min(tr_frames, b_slice_start + b_slice_frames)
    else:
        b_slice_sec = min(1.5, max(0.5, tr_dur_sec * 0.25))
        b_slice_frames = max(1, min(int(round(b_slice_sec * sr)), max(1, int(tr_frames * 0.45))))
        b_slice_end = tr_frames
        b_slice_start = max(0, b_slice_end - b_slice_frames)
    b_tail_slice = tr_mono[b_slice_start:b_slice_end]
    if has_in_knots:
        in_expected_start = int(round(_interp_deck_sec(in_geom, b_slice_start / float(sr), in_start_sec, sr) * sr))
    else:
        tail_from_end_sec = (tr_frames - b_slice_end) / float(sr)
        in_expected_start = int(round((in_end_sec - tail_from_end_sec) * sr)) - len(b_tail_slice)
        if post_handover_sec >= 0.5 and abs((in_end_sec - in_start_sec) - handover_sec) < 0.25:
            in_expected_start = int(round(in_end_sec * sr))
    in_align = _correlate_with_lag(
        target=b_tail_slice,
        ref=in_mono,
        expected_start=in_expected_start,
        max_lag_frames=max_lag_frames,
        sample_rate=sr,
        silence_rms_dbfs=tol["silence_rms_dbfs"],
    )
    in_neg = in_align.get("negative_peak_corr", 0.0)
    if in_neg < 0.0 and abs(in_neg) > in_align["corr"]:
        in_align["polarity_inverted"] = True
        in_align["corr"] = round(in_neg, 6)

    # Check source silence -> AMBIGUOUS (never silently PASS).
    if out_align["ref_silent"]:
        ambiguous_reasons.append("SILENT_OUT_SOURCE")
    if in_align["ref_silent"]:
        ambiguous_reasons.append("SILENT_IN_SOURCE")
    if out_align["target_silent"] and not out_align["ref_silent"]:
        reasons.append("OUTGOING_MISSING_OR_MISMATCH")
    elif out_align["target_silent"]:
        ambiguous_reasons.append("SILENT_TRANSITION_OPENING")

    # 3. Audible overlap & takeover presence via 2x2 least-squares deck decomposition.
    def _is_stretched(deck_geom: Dict[str, Any], t0: float, t1: float, fallback_start: float) -> bool:
        kf = deck_geom.get("knotFrames")
        kp = deck_geom.get("knotPositions")
        if not (isinstance(kf, list) and isinstance(kp, list) and len(kf) >= 2 and len(kf) == len(kp)):
            return False
        dt = max(1e-3, t1 - t0)
        ds = _interp_deck_sec(deck_geom, t1, fallback_start, sr) - _interp_deck_sec(deck_geom, t0, fallback_start, sr)
        return abs((ds / dt) - 1.0) > 1e-3

    def _deck_uses_stretch(deck_geom: Dict[str, Any]) -> bool:
        """Whether the deck's knot path requires the phase-vocoder stretch transport.

        Mirrors the renderer's unity-mode criterion (all rates within 1e-4 of 1.0).
        Stretched decks can carry arbitrary phase-vocoder polarity, so their overlap
        gain magnitude is reported as |g|; direct decks reject negative polarity.
        """
        kf = deck_geom.get("knotFrames")
        kp = deck_geom.get("knotPositions")
        if not (isinstance(kf, list) and isinstance(kp, list) and len(kf) >= 2 and len(kf) == len(kp)):
            return False
        for idx in range(len(kf) - 1):
            df = float(kf[idx + 1]) - float(kf[idx])
            if df <= 0.0:
                continue
            rate = (float(kp[idx + 1]) - float(kp[idx])) / df
            if abs(rate - 1.0) > 1e-4:
                return True
        return False

    a_stretched = _deck_uses_stretch(out_geom)
    b_stretched = _deck_uses_stretch(in_geom)

    def _warped_envelope_b_presence(t_start_sec: float, t_end_sec: float) -> Dict[str, float]:
        """Rate-warped 20 ms RMS envelope decomposition for pitch-preserving time-stretched overlaps."""
        hop = max(1, int(round(0.02 * sr)))
        win = max(hop, int(round(0.04 * sr)))
        s0 = max(0, min(tr_frames, int(round(t_start_sec * sr))))
        s1 = max(s0, min(tr_frames, int(round(t_end_sec * sr))))
        if s1 - s0 < win * 4:
            return {"b_gain_db": -120.0, "env_corr_b": 0.0}
        e_mix: List[float] = []
        e_a: List[float] = []
        e_b: List[float] = []
        pos = s0
        while pos + win <= s1:
            t_mid = (pos + 0.5 * win) / float(sr)
            a_pos = int(round(_interp_deck_sec(out_geom, t_mid, out_start_sec, sr) * sr)) - win // 2
            b_pos = int(round(_interp_deck_sec(in_geom, t_mid, in_start_sec, sr) * sr)) - win // 2
            e_mix.append(_rms(tr_mono[pos : pos + win]))
            e_a.append(_rms(_slice_zero_padded(out_mono, a_pos, win)))
            e_b.append(_rms(_slice_zero_padded(in_mono, b_pos, win)))
            pos += hop
        if len(e_mix) < 4:
            return {"b_gain_db": -120.0, "env_corr_b": 0.0}
        # Center envelopes for correlation and solve 2x2 least squares on power envelopes (E^2)
        p_mix = [v * v for v in e_mix]
        p_a = [v * v for v in e_a]
        p_b = [v * v for v in e_b]
        dec_p = _decompose_two_decks(p_mix, p_a, p_b)
        g_b_amp = math.sqrt(max(0.0, dec_p["g_b"]))
        # Residual mix envelope after removing deck A's fitted power contribution
        g_a_pow = max(0.0, dec_p["g_a"])
        res_b = [math.sqrt(max(0.0, pm - g_a_pow * pa)) for pm, pa in zip(p_mix, p_a)]
        # Mean-subtracted Pearson correlation between residual envelope and warped deck B envelope
        m_r = sum(res_b) / len(res_b)
        m_b = sum(e_b) / len(e_b)
        env_corr = _norm_corr_direct([x - m_r for x in res_b], [x - m_b for x in e_b])
        return {
            "b_gain_db": round(_db(g_b_amp), 3),
            "env_corr_b": round(env_corr, 6),
        }

    def _window_metrics(t_start_sec: float, t_end_sec: float) -> Dict[str, float]:
        s0 = max(0, min(tr_frames, int(round(t_start_sec * sr))))
        s1 = max(s0, min(tr_frames, int(round(t_end_sec * sr))))
        length = s1 - s0
        if length <= 0:
            return {
                "mix_rms_db": -120.0,
                "a_gain_db": -120.0,
                "b_gain_db": -120.0,
                "a_contrib_db": -120.0,
                "b_contrib_db": -120.0,
                "corr_a": 0.0,
                "corr_b": 0.0,
                "a_group_delay_ms": 0.0,
                "b_group_delay_ms": 0.0,
            }
        mix_win = tr_mono[s0:s1]
        a_src_sec = _interp_deck_sec(out_geom, t_start_sec, out_start_sec, sr)
        b_src_sec = _interp_deck_sec(in_geom, t_start_sec, in_start_sec, sr)
        a_base = int(round(a_src_sec * sr))
        b_base = int(round(b_src_sec * sr))
        # IIR crossovers/filters add bounded group delay; search a tight +/-6 ms
        # positive-polarity lag when solving the 2x2 projection so a phase-shifted
        # deck does not land on a 90-degree zero crossing at hardcoded lag=0.
        group_delay_bound = int(round(0.006 * sr))
        _, a_lag = _best_positive_lag(mix_win, out_mono, a_base, group_delay_bound, sr)
        _, b_lag = _best_positive_lag(mix_win, in_mono, b_base, group_delay_bound, sr)
        a_win = _slice_zero_padded(out_mono, a_base + a_lag, length)
        b_win = _slice_zero_padded(in_mono, b_base + b_lag, length)
        dec = _decompose_two_decks(mix_win, a_win, b_win)
        # Direct decks: negative polarity contributes zero (never converted to +dB).
        # Stretched decks: phase vocoder may invert phase, so use gain magnitude.
        a_mag = abs(dec["g_a"]) if a_stretched else max(0.0, dec["g_a"])
        b_mag = abs(dec["g_b"]) if b_stretched else max(0.0, dec["g_b"])
        a_contrib = dec["rms_a_src"] * a_mag
        b_contrib = dec["rms_b_src"] * b_mag
        return {
            "mix_rms_db": round(_db(_rms(mix_win)), 3),
            "a_gain_db": round(_db(a_mag), 3),
            "b_gain_db": round(_db(b_mag), 3),
            "a_contrib_db": round(_db(a_contrib), 3),
            "b_contrib_db": round(_db(b_contrib), 3),
            "corr_a": round(dec["corr_a"], 6),
            "corr_b": round(dec["corr_b"], 6),
            "a_group_delay_ms": round(a_lag * 1000.0 / sr, 3),
            "b_group_delay_ms": round(b_lag * 1000.0 / sr, 3),
        }

    early_end = min(0.5, max(0.1, release_sec * 0.25))
    early = _window_metrics(0.0, early_end)

    pre_h_start = max(0.0, min(release_sec * 0.65, tr_dur_sec - 0.1))
    pre_h_end = max(pre_h_start + 0.05, min(release_sec * 0.98, tr_dur_sec))
    pre_handover = _window_metrics(pre_h_start, pre_h_end)
    if (
        pre_handover["b_gain_db"] < tol["min_b_gain_before_handover_db"]
        and (_is_stretched(in_geom, pre_h_start, pre_h_end, in_start_sec)
             or _is_stretched(out_geom, pre_h_start, pre_h_end, out_start_sec))
    ):
        warped = _warped_envelope_b_presence(pre_h_start, pre_h_end)
        if warped["env_corr_b"] >= 0.30 and warped["b_gain_db"] > pre_handover["b_gain_db"]:
            pre_handover["b_gain_db"] = warped["b_gain_db"]
            pre_handover["b_contrib_db"] = round(warped["b_gain_db"] + _db(_rms(tr_mono[int(pre_h_start * sr):int(pre_h_end * sr)])), 3)
            pre_handover["stretched_env_corr_b"] = warped["env_corr_b"]

    post_release_sec = tr_dur_sec - release_sec
    if post_release_sec >= 0.25:
        late_start = release_sec + min(0.1, post_release_sec * 0.1)
        late_end = min(tr_dur_sec, late_start + min(1.0, tr_dur_sec - late_start))
    else:
        late_start = max(0.0, min(release_sec * 0.85, tr_dur_sec - 0.1))
        late_end = tr_dur_sec
    late = _window_metrics(late_start, late_end)

    # Also test whether Deck A stuck around at handover (even if transition.wav ends at handover).
    late_b_vs_a_db = round(late["b_contrib_db"] - late["a_contrib_db"], 3)

    # Evaluate pass/fail rules cleanly without masking true failures.
    if not ambiguous_reasons:
        # Rule 1: Outgoing alignment & onset lag.
        if out_align["corr"] < tol["min_out_corr"]:
            if "OUTGOING_MISSING_OR_MISMATCH" not in reasons:
                reasons.append("OUTGOING_MISSING_OR_MISMATCH")
        elif abs(out_align["lag_ms"]) > tol["max_onset_lag_ms"]:
            reasons.append("ONSET_LAG_EXCEEDED")

        # Rule 2: Incoming alignment, handover lag & wrong-deck check.
        a_stuck_at_handover = (
            late["a_gain_db"] > tol["max_a_residual_after_handover_rel_db"]
            or (
                late["a_contrib_db"] > tol["silence_rms_dbfs"]
                and late_b_vs_a_db < tol["min_late_b_vs_a_db"]
            )
        )
        if in_align["target_silent"]:
            if a_stuck_at_handover:
                reasons.append("HANDOVER_WRONG_DECK")
            else:
                reasons.append("INCOMING_MISSING_OR_MISMATCH")
        elif in_align["corr"] < tol["min_in_corr"]:
            if a_stuck_at_handover and late["corr_a"] >= tol["min_out_corr"]:
                reasons.append("HANDOVER_WRONG_DECK")
            else:
                reasons.append("INCOMING_MISSING_OR_MISMATCH")
        elif abs(in_align["lag_ms"]) > tol["max_handover_lag_ms"]:
            reasons.append("HANDOVER_LAG_EXCEEDED")

        # Rule 3: Audible overlap & handover dominance.
        if pre_handover["b_gain_db"] < tol["min_b_gain_before_handover_db"]:
            if "INCOMING_MISSING_OR_MISMATCH" not in reasons:
                reasons.append("INCOMING_MISSING_OR_MISMATCH")
        if a_stuck_at_handover and "HANDOVER_WRONG_DECK" not in reasons:
            reasons.append("HANDOVER_WRONG_DECK")

    # Rule 4: Peak clipping & energy envelope / clicks (always checked for finite/audible PCM).
    if peak_info["peak_dbfs"] > tol["max_peak_dbfs"] or peak_info["clipped_samples"] > 0:
        reasons.append("CLIPPING_DETECTED")
    if not ambiguous_reasons:
        if env["dip_db"] > tol["max_dip_db"]:
            reasons.append("ENERGY_DIP_EXCEEDED")
        if env["spike_db"] > tol["max_spike_db"]:
            reasons.append("ENERGY_SPIKE_EXCEEDED")
        if (
            peak_info["max_sample_delta"] > tol["max_splice_delta"]
            and peak_info["splice_discontinuity_ratio"] > tol["max_splice_ratio"]
        ):
            reasons.append("SPLICE_CLICK_DETECTED")

    if reasons:
        status = "FAIL"
    elif ambiguous_reasons:
        status = "AMBIGUOUS"
    else:
        status = "PASS"

    return {
        "status": status,
        "environment": ENVIRONMENT_LABEL,
        "reference_route": route,
        "plan_id": plan.get("planId"),
        "generation": plan.get("generation"),
        "reasons": reasons,
        "ambiguous_reasons": ambiguous_reasons,
        "sample_rate": sr,
        "channels": tr_channels_count,
        "transition_duration_sec": round(tr_dur_sec, 4),
        "planned_timings": {k: round(v, 4) for k, v in timings.items()},
        "tolerances": tol,
        "metrics": {
            "out_corr": out_align["corr"],
            "out_corr_full_slice": out_align.get("full_slice_corr", out_align["corr"]),
            "out_corr_subwindow_median": out_align.get("subwindow_median_corr"),
            "out_corr_subwindow_count": out_align.get("subwindow_count", 0),
            "out_lag_ms": out_align["lag_ms"],
            "out_ambiguous": out_align["target_silent"] or out_align["ref_silent"],
            "out_target_rms_db": out_align["target_rms_db"],
            "out_ref_rms_db": out_align["ref_rms_db"],
            "in_corr": in_align["corr"],
            "in_lag_ms": in_align["lag_ms"],
            "in_ambiguous": in_align["target_silent"] or in_align["ref_silent"],
            "in_target_rms_db": in_align["target_rms_db"],
            "in_ref_rms_db": in_align["ref_rms_db"],
            "early_a_rms_db": early["a_contrib_db"],
            "early_b_leak_db": early["b_contrib_db"],
            "b_presence_before_handover_db": pre_handover["b_contrib_db"],
            "b_gain_before_handover_db": pre_handover["b_gain_db"],
            "b_corr_before_handover": pre_handover["corr_b"],
            "a_group_delay_before_handover_ms": pre_handover.get("a_group_delay_ms"),
            "b_group_delay_before_handover_ms": pre_handover.get("b_group_delay_ms"),
            "a_residual_after_handover_db": late["a_contrib_db"],
            "a_gain_after_handover_rel_db": late["a_gain_db"],
            "late_b_rms_db": late["b_contrib_db"],
            "late_b_vs_a_db": late_b_vs_a_db,
            "sample_peak_dbfs": peak_info["sample_peak_dbfs"],
            "peak_dbfs": peak_info["peak_dbfs"],
            "clipped_samples": peak_info["clipped_samples"],
            "non_finite_count": peak_info["non_finite_count"],
            "dip_db": env["dip_db"],
            "spike_db": env["spike_db"],
            "overlap_rms_min_db": env["min_db"],
            "overlap_rms_max_db": env["max_db"],
            "overlap_rms_median_db": env["median_db"],
            "max_sample_delta": peak_info["max_sample_delta"],
            "max_delta_ms": peak_info["max_delta_ms"],
            "splice_discontinuity_ratio": peak_info["splice_discontinuity_ratio"],
        },
    }


def _load_json(path: Optional[str | Path]) -> Optional[Dict[str, Any]]:
    if path is None:
        return None
    return json.loads(Path(path).read_text(encoding="utf-8"))


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Independent source-vs-rendered WAV verifier for BitChord automix transitions."
    )
    parser.add_argument("--out-wav", required=True, help="Raw outgoing track WAV")
    parser.add_argument("--in-wav", required=True, help="Raw incoming track WAV")
    parser.add_argument("--transition-wav", required=True, help="Rendered transition WAV")
    parser.add_argument("--plan", required=True, help="Path to plan.json")
    parser.add_argument("--geometry", default=None, help="Optional path to geometry.json")
    parser.add_argument("--route", choices=("dry", "speaker"), default="dry",
                        help="speaker: the transition is a phone speaker capture")
    parser.add_argument("--json-out", default=None, help="Optional output path for JSON report")
    args = parser.parse_args(argv)

    plan = _load_json(args.plan) or {}
    geometry = _load_json(args.geometry)
    report = verify_transition(
        out_wav=args.out_wav,
        in_wav=args.in_wav,
        transition_wav=args.transition_wav,
        plan=plan,
        geometry=geometry,
        route=args.route,
    )
    rendered = json.dumps(report, indent=2, sort_keys=False)
    if args.json_out:
        Path(args.json_out).write_text(rendered + "\n", encoding="utf-8")
    print(rendered)
    return 0 if report["status"] == "PASS" else (2 if report["status"] == "AMBIGUOUS" else 1)


if __name__ == "__main__":
    sys.exit(main())
