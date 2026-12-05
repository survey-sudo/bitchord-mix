#!/usr/bin/env python3
"""Render a Maestro Live plan (JSON from `djmix-analysis --live-preview`) to a stereo 48 kHz WAV.

A plays from its own timeline. B is time-stretched with pitch preserved (librubberband, offline, driven by a key-frame
map) so that B's source position follows the plan's `targetB` over the blend and then continues at `speedB`. Per deck:
high-pass, 150 Hz LR4 bass split (bass 0..1), gain, and a beat-synced echo send; then a -1 dBFS lookahead limiter.
Controls are interpolated per sample. This is a listening preview, not production DSP.

    render.py PLAN.json OUT.wav --a A.mp3 --b B.mp3 [--target fixed|planner] [--keyframe-sec 0.5]
    render.py --index OUT_DIR        # rebuild index.md from the *.check.json files
    render.py --selftest             # renderer placement check on a synthetic click train

Needs numpy, scipy, ffmpeg and librubberband.so.2 (the C library, loaded through ctypes).
"""
import argparse
import ctypes
import json
import math
import re
import subprocess
import sys
import wave
from pathlib import Path

import numpy as np
from scipy import signal
from scipy.ndimage import minimum_filter1d, uniform_filter1d

SR = 48000
LOUDNESS_TARGET_LUFS = -16.0
CEILING = 10 ** (-1.0 / 20.0)
CROSSOVER_HZ = 150.0
ECHO_FEEDBACK, ECHO_WET, ECHO_LP_HZ = 0.55, 0.7, 3500.0


# --------------------------------------------------------------------------------------------- audio I/O

def decode(path):
    raw = subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-i", str(path), "-f", "f32le", "-ar", str(SR), "-ac", "2", "-"],
                         capture_output=True, check=True).stdout
    return np.frombuffer(raw, np.float32).reshape(-1, 2).T.copy()


def integrated_lufs(path):
    err = subprocess.run(["ffmpeg", "-nostdin", "-hide_banner", "-i", str(path), "-af", "ebur128", "-f", "null", "-"],
                         capture_output=True, text=True).stderr
    hits = re.findall(r"\bI:\s+(-?\d+(?:\.\d+)?) LUFS", err)
    return float(hits[-1]) if hits else None


def slice_pad(x, start, stop):
    """x[:, start:stop] with zeros outside the signal (start may be negative)."""
    out = np.zeros((x.shape[0], stop - start), np.float32)
    lo, hi = max(start, 0), min(stop, x.shape[1])
    if hi > lo:
        out[:, lo - start:hi - start] = x[:, lo:hi]
    return out


def write_wav(path, y):
    rng = np.random.default_rng(0)
    dither = (rng.random(y.shape) - rng.random(y.shape)) / 32768.0  # TPDF, +-1 LSB
    pcm = np.clip(np.round((y + dither) * 32767.0), -32767, 32767).astype("<i2")
    with wave.open(str(path), "wb") as w:
        w.setnchannels(2), w.setsampwidth(2), w.setframerate(SR)
        w.writeframes(pcm.T.tobytes())


# --------------------------------------------------------------------------------------------- librubberband

_rb = None


def _lib():
    global _rb
    if _rb is None:
        lib = ctypes.CDLL("librubberband.so.2")
        fp = ctypes.POINTER(ctypes.POINTER(ctypes.c_float))
        lib.rubberband_new.restype = ctypes.c_void_p
        lib.rubberband_new.argtypes = [ctypes.c_uint, ctypes.c_uint, ctypes.c_int, ctypes.c_double, ctypes.c_double]
        for name in ("study", "process"):
            getattr(lib, "rubberband_" + name).argtypes = [ctypes.c_void_p, fp, ctypes.c_uint, ctypes.c_int]
        lib.rubberband_retrieve.argtypes = [ctypes.c_void_p, fp, ctypes.c_uint]
        lib.rubberband_retrieve.restype = ctypes.c_uint
        lib.rubberband_available.argtypes = [ctypes.c_void_p]
        lib.rubberband_available.restype = ctypes.c_int
        up = ctypes.POINTER(ctypes.c_uint)
        lib.rubberband_set_key_frame_map.argtypes = [ctypes.c_void_p, ctypes.c_uint, up, up]
        lib.rubberband_set_expected_input_duration.argtypes = [ctypes.c_void_p, ctypes.c_uint]
        lib.rubberband_delete.argtypes = [ctypes.c_void_p]
        _rb = lib
    return _rb


def _planes(chunks):
    return (ctypes.POINTER(ctypes.c_float) * len(chunks))(*[c.ctypes.data_as(ctypes.POINTER(ctypes.c_float)) for c in chunks])


def stretch_with_map(x, src, dst):
    """Pitch-preserving stretch of x (ch, n) so source frame src[k] lands on output frame dst[k] (offline, key-frame map)."""
    lib = _lib()
    ch, n = x.shape
    assert src[0] == 0 and dst[0] == 0 and src[-1] <= n
    options = 0x10000000  # offline, elastic, crisp transients, channels together
    st = lib.rubberband_new(SR, ch, options, dst[-1] / src[-1], 1.0)
    lib.rubberband_set_expected_input_duration(st, int(src[-1]))
    s = np.ascontiguousarray(src, np.uint32)
    d = np.ascontiguousarray(dst, np.uint32)
    lib.rubberband_set_key_frame_map(st, len(s), s.ctypes.data_as(ctypes.POINTER(ctypes.c_uint)), d.ctypes.data_as(ctypes.POINTER(ctypes.c_uint)))
    x = np.ascontiguousarray(x[:, :src[-1]])
    block = 1 << 16
    for study in (True, False):
        for a in range(0, x.shape[1], block):
            piece = [np.ascontiguousarray(x[c, a:a + block]) for c in range(ch)]
            final = int(a + block >= x.shape[1])
            (lib.rubberband_study if study else lib.rubberband_process)(st, _planes(piece), piece[0].size, final)
    out = []
    while True:
        avail = lib.rubberband_available(st)
        if avail <= 0:
            break
        buf = [np.zeros(avail, np.float32) for _ in range(ch)]
        got = lib.rubberband_retrieve(st, _planes(buf), avail)
        out.append(np.stack([b[:got] for b in buf]))
    lib.rubberband_delete(st)
    y = np.concatenate(out, axis=1)
    return y[:, :dst[-1]] if y.shape[1] >= dst[-1] else np.pad(y, ((0, 0), (0, dst[-1] - y.shape[1])))


# --------------------------------------------------------------------------------------------- B placement

def b_position(t, target, speed, end_a):
    """B source position (B seconds) for every control time t: `target` through the blend, then the integral of speedB."""
    pos = target.copy()
    valid = np.flatnonzero(~np.isnan(target))
    last = valid[-1]
    slope = (target[last] - target[last - 1]) / (t[last] - t[last - 1])
    p_end = target[last] + slope * (end_a - t[last])
    ts = np.concatenate([[end_a], t[last + 1:]])
    sp = np.concatenate([[speed[last]], speed[last + 1:]])
    steps = np.diff(ts) * 0.5 * (sp[1:] + sp[:-1])
    pos[last + 1:] = p_end + np.cumsum(steps)
    return pos


def place_b(b_audio, t, pos, t_from, keyframe_sec):
    """Stretch B so that at A time t[i] it is at source position pos[i]. Returns (audio, A-time of its first sample)."""
    t0 = t[0] if t_from is None else max(t_from, t[0])
    t1 = t[-1]
    keys = np.unique(np.concatenate([np.arange(t0, t1, keyframe_sec), [t1]]))
    keys_pos = np.interp(keys, t, pos)
    s0 = int(round(keys_pos[0] * SR))
    src = np.round(keys_pos * SR).astype(np.int64) - s0
    dst = np.round((keys - t0) * SR).astype(np.int64)
    keep = np.concatenate([[True], (np.diff(src) > 0) & (np.diff(dst) > 0)])
    src, dst = src[keep], dst[keep]
    seg = slice_pad(b_audio, s0, s0 + int(src[-1]))
    return stretch_with_map(seg, src, dst), t0


# --------------------------------------------------------------------------------------------- deck DSP

def _hp_biquad(fc):
    w0, q = 2 * math.pi * fc / SR, 1 / math.sqrt(2)
    cw, alpha = math.cos(w0), math.sin(w0) / (2 * q)
    b = np.array([(1 + cw) / 2, -(1 + cw), (1 + cw) / 2]) / (1 + alpha)
    a = np.array([1.0, -2 * cw / (1 + alpha), (1 - alpha) / (1 + alpha)])
    return b, a


def highpass_varying(x, hp_hz, chunk=480):
    """Two cascaded Butterworth high-pass biquads, cutoff updated every 10 ms; 0 Hz bypasses."""
    if not np.any(hp_hz > 0):
        return x
    out = x.copy()
    zi = None
    for a in range(0, x.shape[1], chunk):
        fc = float(np.mean(hp_hz[a:a + chunk]))
        if fc <= 0:
            zi = None
            continue
        b, den = _hp_biquad(fc)
        seg = x[:, a:a + chunk]
        if zi is None:
            zi = [signal.lfilter_zi(b, den)[None, :] * seg[:, :1] for _ in range(2)]
        for k in range(2):
            seg, zi[k] = signal.lfilter(b, den, seg, axis=-1, zi=zi[k])
        out[:, a:a + chunk] = seg
    return out


_LR4 = None


def bass_control(x, bass):
    """Linkwitz-Riley 4 split at 150 Hz: out = high + bass * low (bass 1 = unchanged all-pass, 0 = bass killed)."""
    global _LR4
    if _LR4 is None:
        lp = signal.butter(2, CROSSOVER_HZ, "low", fs=SR, output="sos")
        hp = signal.butter(2, CROSSOVER_HZ, "high", fs=SR, output="sos")
        _LR4 = (np.vstack([lp, lp]), np.vstack([hp, hp]))
    if np.all(bass >= 0.9999):
        return x
    return signal.sosfilt(_LR4[1], x, axis=-1) + signal.sosfilt(_LR4[0], x, axis=-1) * bass


def echo(feed, delay_samples):
    """Feedback delay with a darkening low-pass in the loop; returns only the repeats (wet)."""
    n = feed.shape[1]
    d = int(delay_samples)
    b, a = signal.butter(1, ECHO_LP_HZ, "low", fs=SR)
    zi = np.zeros((feed.shape[0], 1))
    prev_u = np.zeros((feed.shape[0], d), np.float32)
    wet = np.zeros_like(feed)
    for k in range(math.ceil(n / d)):
        lo, hi = k * d, min(n, (k + 1) * d)
        w, zi = signal.lfilter(b, a, prev_u[:, :hi - lo], axis=-1, zi=zi) if k else (np.zeros((feed.shape[0], hi - lo)), zi)
        wet[:, lo:hi] = w
        u = np.zeros((feed.shape[0], d), np.float32)
        u[:, :hi - lo] = feed[:, lo:hi] + ECHO_FEEDBACK * w
        prev_u = u
    return wet * ECHO_WET


def deck(x, gain, bass, hp_hz, send, beat_sec):
    y = bass_control(highpass_varying(x, hp_hz), bass)
    y = y * gain
    if np.any(send > 0):
        y = y + echo(y * send, round(beat_sec * SR))
    return y


def limiter(y, look_ms=5.0, release_ms=120.0):
    """Lookahead peak limiter to CEILING: min-filter, exponential release, then a smoothing window no wider than the lookahead."""
    look = int(SR * look_ms / 1000)
    need = np.minimum(1.0, CEILING / np.maximum(np.abs(y).max(axis=0), 1e-9))
    g = minimum_filter1d(need, size=2 * look + 1)
    c = 1.0 - math.exp(-1.0 / (SR * release_ms / 1000))
    prev = 1.0
    gl = g.tolist()
    for i, v in enumerate(gl):
        prev = v if v < prev + (1.0 - prev) * c else prev + (1.0 - prev) * c
        gl[i] = prev
    g = uniform_filter1d(np.array(gl), size=2 * look + 1)
    return (y * g).astype(np.float32), float(-20 * np.log10(max(g.min(), 1e-9)))


# --------------------------------------------------------------------------------------------- self-checks

def gain_steps(plan_ctl):
    """Largest gain change between consecutive 10 ms control samples, in dB. Pairs where either gain is below -30 dB are
    skipped: a fade from silence cannot meet a dB-per-10-ms limit (any linear ramp starts at an infinite ratio)."""
    floor = 10 ** (-30 / 20)
    out = {}
    for k in ("gainA", "gainB"):
        g = np.asarray(plan_ctl[k], np.float64)
        ok = (g[1:] >= floor) & (g[:-1] >= floor)
        out[k] = float(np.max(np.abs(20 * np.log10(g[1:][ok] / g[:-1][ok])))) if ok.any() else 0.0
        out[k + "_linear_max_step"] = float(np.max(np.abs(np.diff(g))))
        out[k + "_hard_cuts"] = int(np.sum(np.abs(np.diff(g)) > 0.25))  # >0.25 linear in 10 ms: a planned cut, not a fade
    return out


def _env_full(x, hop=96, nfft=1024):
    """Broadband onset strength: half-wave rectified log-spectral flux, 100 Hz..10 kHz."""
    win = np.hanning(nfft).astype(np.float32)
    lo, hi = int(100 * nfft / SR), int(10000 * nfft / SR)
    frames = (len(x) - nfft) // hop
    env = np.zeros(frames)
    prev = None
    for a in range(0, frames, 2048):
        idx = np.arange(a, min(frames, a + 2048))[:, None] * hop + np.arange(nfft)[None, :]
        mag = np.log1p(30 * np.abs(np.fft.rfft(x[idx] * win, axis=1))[:, lo:hi])
        d = np.diff(mag, axis=0, prepend=mag[:1] if prev is None else prev[None])
        env[a:a + len(idx)] = np.maximum(d, 0).sum(axis=1)
        prev = mag[-1]
    return env  # frame i is centred at (i * hop + nfft / 2) / SR


def _env_kick(x, hop=96):
    """Kick onset strength: 35..150 Hz band envelope, smoothed 8 ms, positive derivative."""
    sos = signal.butter(4, [35, 150], "band", fs=SR, output="sos")
    e = uniform_filter1d(np.abs(signal.sosfilt(sos, x)), size=int(0.008 * SR))
    e = e[: len(e) // hop * hop].reshape(-1, hop).mean(axis=1)
    return np.maximum(np.diff(e, prepend=e[0]), 0)  # frame i covers [i*hop, (i+1)*hop)


def _offset_ms(ea, eb, hop_s, bar_s, t_from, t_to, max_lag_ms=100, min_corr=0.15):
    """Per 1-bar window: lag (ms) of B's onsets relative to A's (positive = B late). Returns (lags, total_windows)."""
    w, K = int(round(bar_s / hop_s)), int(round(max_lag_ms / 1000 / hop_s))
    lags, total = [], 0
    for s in np.arange(t_from, t_to - bar_s + 1e-9, bar_s):
        total += 1
        i = int(round(s / hop_s))
        a = ea[i:i + w]
        if len(a) < w or i - K < 0 or i + w + K > len(eb) or a.std() < 1e-9:
            continue
        a = (a - a.mean()) / (a.std() * w)
        c = np.empty(2 * K + 1)
        for j, k in enumerate(range(-K, K + 1)):
            b = eb[i + k:i + k + w]
            c[j] = float(np.dot(a, (b - b.mean()) / max(b.std(), 1e-9)))
        j = int(np.argmax(c))
        if c[j] < min_corr:
            continue
        frac = 0.0
        if 0 < j < 2 * K:
            den = c[j - 1] - 2 * c[j] + c[j + 1]
            frac = 0.5 * (c[j - 1] - c[j + 1]) / den if den else 0.0
        lags.append((j - K + frac) * hop_s * 1000)
    return np.array(lags), total


def alignment(a_raw, b_raw, t_origin, start_a, end_a, bar_s):
    """Median B-vs-A onset offset over the blend, from the pre-EQ, pre-gain decks on the common timeline."""
    i0, i1 = int((start_a - t_origin) * SR), int((end_a - t_origin) * SR)
    pad = int(0.2 * SR)
    lo = max(0, i0 - pad)
    am, bm = a_raw[:, lo:i1 + pad].mean(axis=0), b_raw[:, lo:i1 + pad].mean(axis=0)
    t_lo = lo / SR
    res = {}
    for name, fn, hop, nfft in (("onset", _env_full, 96, 1024), ("kick", _env_kick, 96, 0)):
        ea = fn(am, hop) if nfft == 0 else fn(am, hop, nfft)
        eb = fn(bm, hop) if nfft == 0 else fn(bm, hop, nfft)
        shift = (nfft / 2) / hop * (hop / SR) if nfft else 0.0  # frame centre offset, same for both decks
        lags, total = _offset_ms(ea, eb, hop / SR, bar_s, start_a - t_origin - t_lo, end_a - t_origin - t_lo)
        res[name] = {"windows": int(total), "valid": int(len(lags)),
                     "median_ms": float(np.median(lags)) if len(lags) else None,
                     "median_abs_ms": float(np.median(np.abs(lags))) if len(lags) else None,
                     "within_15ms": float(np.mean(np.abs(lags) <= 15)) if len(lags) else None,
                     "lags_ms": [round(float(v), 1) for v in lags]}
    return res


def grid_residual(x, beats, t_from, t_to, hop=96):
    """Offset (ms) of each grid beat inside [t_from, t_to] to the nearest kick-band onset within +-60 ms: bias and jitter."""
    e = _env_kick(x.mean(axis=0) if x.ndim == 2 else x, hop)
    res = []
    for b in beats:
        if not (t_from <= b <= t_to):
            continue
        c = int(b * SR / hop)
        lo, hi = max(0, c - int(0.06 * SR / hop)), c + int(0.06 * SR / hop) + 1
        win = e[lo:hi]
        if len(win) and win.max() > 0:
            res.append(((lo + int(np.argmax(win))) * hop / SR - b) * 1000)
    if not res:
        return None
    r = np.array(res)
    return {"beats": len(r), "bias_ms": float(np.median(r)), "jitter_mad_ms": float(np.median(np.abs(r - np.median(r))))}


# --------------------------------------------------------------------------------------------- render

def render(plan_path, out_path, a_path, b_path, target, keyframe_sec, loudness_match=True):
    d = json.loads(Path(plan_path).read_text())
    plan, ctl = d["plan"], d["controls"]
    col = {k: np.array([c[k] for c in ctl], np.float64) for k in ctl[0]}
    t = col["aTime"]
    blend = plan["style"] == "BLEND"
    fold_fix = target == "fixed"

    a = decode(a_path)
    b = decode(b_path)
    trim = {}
    if loudness_match:
        for name, path, x in (("a", a_path, a), ("b", b_path, b)):
            lufs = integrated_lufs(path)
            trim[name] = float(np.clip(LOUDNESS_TARGET_LUFS - lufs, -12, 12)) if lufs is not None else 0.0
            x *= 10 ** (trim[name] / 20)

    t_origin = round(t[0] * SR) / SR
    n = int(round((t[-1] - t_origin) * SR)) + 1
    a_raw = slice_pad(a, int(round(t_origin * SR)), int(round(t_origin * SR)) + n)

    # B on the same timeline.
    b_raw = np.zeros_like(a_raw)
    first_b = int(np.argmax(col["gainB"] > 0))
    if blend:
        pos = b_position(t, col["targetBFixed" if fold_fix else "targetB"], col["speedB"], plan["endA"])
        stretched, t0 = place_b(b, t, pos, t[first_b] - 1.0, keyframe_sec)
        off = int(round((t0 - t_origin) * SR))
    else:  # echo cut: B starts untouched at its cue when A leaves
        t0 = plan["endA"]
        off = int(round((t0 - t_origin) * SR))
        stretched = slice_pad(b, int(round(plan["cueB"] * SR)), int(round(plan["cueB"] * SR)) + n - off)
    m = min(stretched.shape[1], n - off)
    b_raw[:, off:off + m] = stretched[:, :m]

    tau = t_origin + np.arange(n) / SR
    c = {k: np.interp(tau, t, col[k]).astype(np.float32) for k in ("gainA", "bassA", "hpA", "echoA", "gainB", "bassB", "hpB", "echoB")}
    beat_a = 60.0 / d["trackA"]["bpm"]
    mix = deck(a_raw, c["gainA"], c["bassA"], c["hpA"], c["echoA"], beat_a) + deck(b_raw, c["gainB"], c["bassB"], c["hpB"], c["echoB"], beat_a)
    pre_peak = float(np.abs(mix).max())
    y, max_gr = limiter(mix)
    write_wav(out_path, y)

    # --- self-check on what was written
    with wave.open(str(out_path), "rb") as w:
        pcm = np.frombuffer(w.readframes(w.getnframes()), "<i2").astype(np.float64) / 32768.0
    check = {
        "wav": str(out_path), "duration_sec": n / SR, "target": target if blend else "n/a (echo cut)",
        "loudness_trim_db": trim, "pre_limiter_peak_dbfs": 20 * math.log10(max(pre_peak, 1e-9)),
        "limiter_max_reduction_db": max_gr,
        "peak_dbfs": 20 * math.log10(max(np.abs(pcm).max(), 1e-9)),
        "samples_at_full_scale": int((np.abs(pcm) >= 32767 / 32768).sum()),
        "gain_steps": gain_steps(col), "plan": plan,
    }
    if blend:
        bar_s = 4 * float(np.median(np.diff(d["trackA"]["beatsSec"])))
        check["alignment"] = alignment(a_raw, b_raw, t_origin, plan["startA"], plan["endA"], bar_s)
        ta, tb = d["trackA"], d["trackB"]
        check["grid_vs_audio"] = {
            "A": grid_residual(a, ta["beatsSec"], plan["startA"], plan["endA"]),
            "B": grid_residual(b, tb["beatsSec"], plan["cueB"], float(np.nanmax(pos[t <= plan["endA"]]))),
        }
    check_path = Path(out_path).with_suffix(".check.json")
    check_path.write_text(json.dumps(check, indent=1))
    return check


# --------------------------------------------------------------------------------------------- index / selftest

def write_index(out_dir):
    out_dir = Path(out_dir)
    lines = ["# Maestro Live previews", "",
             "One line per pair: style, bars, B speed ratio, planner reason, startA / endA (A track s), cueB (B track s); "
             "then the median B-vs-A onset offset over the blend (positive = B late) and the check results. "
             "B follows the fold-corrected reference (B beats per A beat = 1/fold) because plan.targetPositionB advances B at "
             "fold^2 x the tempo ratio when fold != 1; identical to the planner's value when fold == 1.", ""]
    for f in sorted(out_dir.glob("*.check.json")):
        c = json.loads(f.read_text())
        p = c["plan"]
        name = Path(c["wav"]).name
        al = c.get("alignment")
        off = "no overlap (cut)" if not al else "offset kick/onset median {}/{} ms (onset: {}/{} bars valid)".format(
            *(("n/a" if al[k]["median_ms"] is None else f"{al[k]['median_ms']:+.1f}") for k in ("kick", "onset")), al["onset"]["valid"], al["onset"]["windows"])
        gs = c["gain_steps"]
        cuts = gs["gainA_hard_cuts"] + gs["gainB_hard_cuts"]
        steps = f"hard cut (planned, {cuts} gain jumps in one 10 ms step)" if cuts else f"max gain step {max(gs['gainA'], gs['gainB']):.2f} dB/10 ms"
        lines.append(f"- [{name}]({name}): {p['style']}, {p['bars']} bars, ratio {p['ratio']:.4f}, {p['reason']}; "
                     f"startA {p['startA']:.2f} / endA {p['endA']:.2f} / cueB {p['cueB']:.2f}; {off}; "
                     f"peak {c['peak_dbfs']:.2f} dBFS, {steps}")
    (out_dir / "index.md").write_text("\n".join(lines) + "\n")
    print(f"wrote {out_dir / 'index.md'}")


def selftest():
    """Place a synthetic click train through the same key-frame path and compare click times with the requested positions."""
    n = SR * 60
    x = np.zeros((2, n), np.float32)
    burst = (np.random.default_rng(1).standard_normal(240) * np.hanning(240)).astype(np.float32)
    for k in range(120):
        x[:, k * SR // 2:k * SR // 2 + 240] += burst
    t = np.arange(0, 30, 0.01)
    pos = 5.0 + 1.0456 * t + 0.01 * np.sin(2 * np.pi * t / 7)  # slightly wavy, like a real grid
    y, t0 = place_b(x, t, pos, None, 0.5)
    env = y[0] ** 2
    errs = []
    for k in range(10, 55):  # clicks fully inside the placed range
        src_t = k * 0.5 + 240 / 2 / SR
        a_t = np.interp(src_t, pos, t)
        if not (t0 + 1 < a_t < t[-1] - 1):
            continue
        c = int(round((a_t - t0) * SR))
        win = env[c - 480:c + 480]
        errs.append((float((win * np.arange(-480, 480)).sum() / win.sum())) / SR * 1000)
    errs = np.array(errs)
    print(f"selftest: {len(errs)} clicks, placement error median {np.median(errs):+.2f} ms, max |err| {np.abs(errs).max():.2f} ms")
    return float(np.abs(errs).max())


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("plan", nargs="?")
    ap.add_argument("out", nargs="?")
    ap.add_argument("--a")
    ap.add_argument("--b")
    ap.add_argument("--target", choices=["fixed", "planner"], default="fixed",
                    help="B reference: 'planner' = plan.targetPositionB verbatim; 'fixed' = same with B beats per A beat = 1/fold "
                         "(identical when fold == 1; see the fold bug note)")
    ap.add_argument("--keyframe-sec", type=float, default=0.5)
    ap.add_argument("--no-loudness-match", action="store_true")
    ap.add_argument("--index")
    ap.add_argument("--selftest", action="store_true")
    args = ap.parse_args()
    if args.selftest:
        sys.exit(0 if selftest() < 5.0 else 1)
    if args.index:
        return write_index(args.index)
    if not (args.plan and args.out and args.a and args.b):
        ap.error("PLAN.json OUT.wav --a A --b B are required")
    c = render(args.plan, args.out, args.a, args.b, args.target, args.keyframe_sec, not args.no_loudness_match)
    al = c.get("alignment")
    print(f"{Path(args.out).name}: peak {c['peak_dbfs']:.2f} dBFS, limiter max {c['limiter_max_reduction_db']:.2f} dB, "
          f"gain step {max(c['gain_steps']['gainA'], c['gain_steps']['gainB']):.2f} dB"
          + (f", offset kick {al['kick']['median_ms']} onset {al['onset']['median_ms']} ms" if al else ""))


if __name__ == "__main__":
    main()
