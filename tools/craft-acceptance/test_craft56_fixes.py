#!/usr/bin/env python3
"""Standalone regression tests for the Craft 5/6 detector + decision-rule fixes.

Synthetic 48 kHz fixtures only; no rendered audio, no network, no engine binary.
Covers every positive / negative control matrix from
``scratch/CRAFT5-6-DETECTOR-DESIGN.md``:

* Craft 6: clean, intended small leak (-20 dB lane-processed), bass-only,
  mid-only, mixed low+mid, dry bypass controls (leak_m6, leak_m20,
  bass_validated, mixed_low_mid), delayed / early / on-time cuts, re-onset,
  residual-gate fail-closed and degenerate B fail-closed.
* Craft 5: exact-wrap splice-discontinuity residual on the retained-render
  geometry (wraps 4/8/12/16/20 s; release 24 s excluded), natural-kick
  1.034027 @ +14 / 0.478806 @ +5 false-alarm controls, +0.08 / +0.30 / +1.50
  injections at 20 s and at any wrap, out-of-scope edge / non-wrap controls,
  quiet synthetic controls, stereo per-channel 0.08, missing-reference
  fail-closed.

The tests import ``craft_acceptance`` / ``craft_pcm`` from the worktree under
test (override with ``CRAFT_ACCEPTANCE_DIR``).  Run with:

    python3 -m pytest -q test_craft56_fixes.py
or:

    python3 test_craft56_fixes.py
"""
from __future__ import annotations

import atexit
import math
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

import numpy as np

TOOLS_DIR = os.environ.get(
    "CRAFT_ACCEPTANCE_DIR",
    str(Path(__file__).resolve().parent),
)
PATCH_FILE = Path(os.environ.get("CRAFT56_PATCH", ""))


def _sources_patched(tools_dir: str) -> bool:
    try:
        ca_text = (Path(tools_dir) / "craft_acceptance.py").read_text(encoding="utf-8")
        cp_text = (Path(tools_dir) / "craft_pcm.py").read_text(encoding="utf-8")
    except OSError:
        return False
    return ("lti_template" in ca_text) and ("wrap_splice_discontinuity_metrics" in cp_text)


if not _sources_patched(TOOLS_DIR) and str(PATCH_FILE) and PATCH_FILE.is_file():
    # The worktree is kept clean after verification; when run against a clean
    # checkout, apply the saved patch to a scratch copy and test that copy.
    _tmp = Path(tempfile.mkdtemp(prefix="craft56-test-patched-"))
    atexit.register(shutil.rmtree, str(_tmp), True)
    _dst = _tmp / "tools" / "craft-acceptance"
    shutil.copytree(TOOLS_DIR, _dst)
    _proc = subprocess.run(
        ["patch", "-p1", "-d", str(_tmp), "-i", str(PATCH_FILE)],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
    )
    if _proc.returncode == 0 and _sources_patched(str(_dst)):
        TOOLS_DIR = str(_dst)

if TOOLS_DIR not in sys.path:
    sys.path.insert(0, TOOLS_DIR)

import craft_acceptance as ca  # noqa: E402
import craft_pcm as cp  # noqa: E402

SR = 48_000
STRIKE = 1.0
OVERLAP = 1.0


# ---------------------------------------------------------------------------
# Craft 6 synthetic fixture (band-split scalar lane colouration)
# ---------------------------------------------------------------------------

_CRAFT6_CACHE = {}


def craft6_fixture(seed: int = 12345, b_post_rms: float = 0.06) -> dict:
    """2.2 s synthetic A/B pair with pre-strike lane HPF colouration.

    A source is disjoint low (20-120 Hz) + mid (300-3000 Hz) noise; the
    rendered pre mix applies per-band lane gains G_PRE * H_LOW / H_MID.  B has
    a quiet validated pre component (for held-lag calibration and reference
    validation at <= ref-12 dB) plus a loud post-strike drop.
    """
    key = (seed, b_post_rms)
    if key in _CRAFT6_CACHE:
        return _CRAFT6_CACHE[key]
    rng = np.random.default_rng(seed)
    duration = 2.2
    n = int(duration * SR)
    sf = int(round(STRIKE * SR))
    a_low = cp.bandpass(rng.standard_normal(n), SR, 20.0, 120.0).astype(np.float64)
    a_low *= 0.12 / math.sqrt(float(np.mean(a_low * a_low)))
    a_mid = cp.bandpass(rng.standard_normal(n), SR, 300.0, 3000.0).astype(np.float64)
    a_mid *= 0.12 / math.sqrt(float(np.mean(a_mid * a_mid)))
    a_mono = a_low + a_mid
    b_pre = cp.bandpass(rng.standard_normal(n), SR, 500.0, 2500.0).astype(np.float64)
    b_pre *= 0.0005 / math.sqrt(float(np.mean(b_pre * b_pre)))
    b_after = cp.bandpass(rng.standard_normal(n - sf), SR, 40.0, 3000.0).astype(np.float64)
    b_after *= b_post_rms / math.sqrt(float(np.mean(b_after * b_after)))
    b_mono = b_pre.copy()
    b_mono[sf:] += b_after
    geom = {
        "out": {
            "knotFrames": [0.0, float(n + 1000)],
            "knotPositions": [0.0, float(n + 1000)],
            "regionStartSec": 0.0,
        },
        "in": {
            "knotFrames": [0.0, float(n + 1000)],
            "knotPositions": [0.0, float(n + 1000)],
            "regionStartSec": 0.0,
        },
    }
    g_pre, h_low, h_mid = 0.5, 0.02, 0.8
    fx = {
        "n": n,
        "sf": sf,
        "t": np.arange(n, dtype=np.float64) / SR,
        "a_low": a_low,
        "a_mid": a_mid,
        "a_mono": a_mono,
        "b_mono": b_mono,
        "geom": geom,
        "g_pre": g_pre,
        "h_low": h_low,
        "h_mid": h_mid,
        "base_low": g_pre * h_low * a_low,
        "base_mid": g_pre * h_mid * a_mid,
    }
    _CRAFT6_CACHE[key] = fx
    return fx


def _standard_masks(fx: dict, gain_low: float, gain_mid: float):
    pre = (fx["t"] < STRIKE).astype(np.float64)
    post = 1.0 - pre
    mask_low = pre + gain_low * post
    mask_mid = pre + gain_mid * post
    return mask_low, mask_mid


def craft6_mix(fx: dict, gain_low: float, gain_mid: float,
               mask_low: np.ndarray | None = None,
               mask_mid: np.ndarray | None = None,
               b_scale: float = 1.0) -> np.ndarray:
    if mask_low is None or mask_mid is None:
        mask_low, mask_mid = _standard_masks(fx, gain_low, gain_mid)
    return (fx["base_low"] * mask_low + fx["base_mid"] * mask_mid
            + fx["b_mono"] * b_scale)


def craft6_dry_mix(fx: dict, dry_scale: float = 0.0,
                   dry_low_scale: float = 0.0,
                   dry_mid_scale: float = 0.0) -> np.ndarray:
    """Clean lane render plus post-strike dry A injected without lane colour."""
    pre = (fx["t"] < STRIKE).astype(np.float64)
    post = 1.0 - pre
    mix = fx["base_low"] * pre + fx["base_mid"] * pre + fx["b_mono"]
    dry = np.zeros(fx["n"], dtype=np.float64)
    sl = slice(fx["sf"], fx["n"])
    dry[sl] = fx["g_pre"] * (
        dry_scale * fx["a_mono"][sl]
        + dry_low_scale * fx["a_low"][sl]
        + dry_mid_scale * fx["a_mid"][sl]
    )
    return mix + dry * post


def run_craft6(fx: dict, mix: np.ndarray, **kwargs) -> dict:
    return ca.measure_a_cut(
        mix, fx["a_mono"], fx["b_mono"], fx["geom"], SR, STRIKE, OVERLAP, **kwargs)


def guard_craft6(res: dict) -> bool:
    """Full Craft 6 A-cut decision including the 12 dB / 20 ms narrow bar
    and the three per-band wide bars (fail-closed on inconclusive)."""
    narrow = bool(
        not res["narrow_inconclusive"]
        and res["post_a_drop_db"] is not None
        and res["post_a_drop_db"] >= 12.0
        and res["cut_latency_ms_after_drop_downbeat"] is not None
        and abs(res["cut_latency_ms_after_drop_downbeat"]) <= 20.0
    )
    return bool(narrow and res["wide_all_pass"] and not res["wide_inconclusive"])


def _drops(res: dict):
    return tuple(res["wide"][band]["drop_db"] for band in ("full", "low", "mid"))


# ---------------------------------------------------------------------------
# Craft 6 tests
# ---------------------------------------------------------------------------

def test_craft6_clean_passes_with_floor_limited_reporting():
    fx = craft6_fixture()
    res = run_craft6(fx, craft6_mix(fx, 0.0, 0.0))
    assert not res["narrow_inconclusive"]
    assert res["post_a_drop_db"] >= 12.0
    assert res["cut_latency_ms_after_drop_downbeat"] == 5.0
    assert res["wide_full_pass"] is True
    assert res["wide_low_pass"] is True
    assert res["wide_mid_pass"] is True
    assert res["wide_all_pass"] is True
    assert res["wide_inconclusive"] is False
    assert res["wide_inconclusive_reasons"] == []
    drops = _drops(res)
    assert all(d is not None and d >= 12.0 for d in drops), drops
    # Shape exemption is gone entirely from the result contract.
    assert "low_dominated" not in res["wide"]
    assert all("low_dominated" not in res["wide"][b] for b in ("full", "low", "mid"))
    assert res["template_kind"] == "lti_fir"
    assert all(res["wide"][b]["template_kind"] == "lti_fir" for b in ("full", "low", "mid"))
    # Clean floor bands are reported separately (never as exceptions to an invalid fit).
    assert res["wide"]["full"]["floor_limited"] is True
    assert res["wide"]["mid"]["floor_limited"] is True
    assert res["drop_threshold_db"] == 12.0
    assert res["residual_gate_db"] == -20.0
    assert guard_craft6(res)


def test_craft6_intended_small_leak_passes_and_fir_recovers_20db():
    fx = craft6_fixture()
    mix = craft6_mix(fx, 0.1, 0.1)
    res = run_craft6(fx, mix)
    assert not res["narrow_inconclusive"]
    assert res["post_a_drop_db"] >= 12.0
    assert abs(res["cut_latency_ms_after_drop_downbeat"]) <= 20.0
    assert res["wide_full_pass"] is True
    assert res["wide_low_pass"] is True
    assert res["wide_mid_pass"] is True
    assert res["wide_all_pass"] is True
    assert res["wide_inconclusive"] is False
    full, low, mid = _drops(res)
    # Intended -20 dB leak; FIR removes dry-template/collinearity bias.
    assert abs(full - 20.0) < 1.0, full
    assert abs(low - 20.0) < 1.0, low
    assert abs(mid - 20.0) < 1.0, mid
    assert res["wide"]["low"]["resid_db_vs_mix"] <= -30.0
    assert res["wide"]["mid"]["resid_db_vs_mix"] <= -30.0
    assert res["wide"]["full"]["resid_db_vs_mix"] <= -20.0
    assert all(res["wide"][b]["floor_limited"] is False for b in ("full", "low", "mid"))
    assert guard_craft6(res)


def test_craft6_fir_template_corrects_lti_coloration_vs_raw_option():
    """A strongly coloured LTI lane (boxcar FIR) biases the dry-template fit but
    the pre-learned per-band FIR template recovers the true gain change."""
    n = int(2.2 * SR)
    sf = int(round(STRIKE * SR))
    rng = np.random.default_rng(99)
    a_low = cp.bandpass(rng.standard_normal(n), SR, 20.0, 120.0).astype(np.float64)
    a_low *= 0.12 / math.sqrt(float(np.mean(a_low * a_low)))
    a_mid = cp.bandpass(rng.standard_normal(n), SR, 300.0, 3000.0).astype(np.float64)
    a_mid *= 0.12 / math.sqrt(float(np.mean(a_mid * a_mid)))
    a_mono = a_low + a_mid
    b_pre = cp.bandpass(rng.standard_normal(n), SR, 500.0, 2500.0).astype(np.float64)
    b_pre *= 0.0005 / math.sqrt(float(np.mean(b_pre * b_pre)))
    b_after = cp.bandpass(rng.standard_normal(n - sf), SR, 40.0, 3000.0).astype(np.float64)
    b_after *= 0.06 / math.sqrt(float(np.mean(b_after * b_after)))
    b_mono = b_pre.copy()
    b_mono[sf:] += b_after
    geom = {
        "out": {"knotFrames": [0.0, float(n + 1000)], "knotPositions": [0.0, float(n + 1000)],
                "regionStartSec": 0.0},
        "in": {"knotFrames": [0.0, float(n + 1000)], "knotPositions": [0.0, float(n + 1000)],
               "regionStartSec": 0.0},
    }
    h = np.ones(32, dtype=np.float64) / 32.0
    colored = np.convolve(a_mono, h, "full")[:n]
    g_pre = 0.5
    mix = np.zeros(n, dtype=np.float64)
    mix[:sf] = g_pre * colored[:sf]
    mix[sf:] = 0.1 * g_pre * colored[sf:]
    mix += b_mono

    res_fir = ca.measure_a_cut(mix, a_mono, b_mono, geom, SR, STRIKE, OVERLAP)
    res_raw = ca.measure_a_cut(mix, a_mono, b_mono, geom, SR, STRIKE, OVERLAP,
                               lti_template=False)
    res_alias = ca.measure_a_cut(mix, a_mono, b_mono, geom, SR, STRIKE, OVERLAP,
                                 use_lti_template=False)
    full_f, low_f, mid_f = _drops(res_fir)
    full_r, low_r, mid_r = _drops(res_raw)
    assert abs(full_f - 20.0) < 1.2, full_f
    assert abs(low_f - 20.0) < 1.2, low_f
    assert abs(mid_f - 20.0) < 1.2, mid_f
    assert res_fir["wide_all_pass"] is True
    assert res_raw["template_kind"] == "dry_joint"
    assert res_alias["template_kind"] == "dry_joint"
    # The dry template is measurably biased by the LTI colouration (design bias B_b).
    assert max(abs(full_r - 20.0), abs(mid_r - 20.0)) > 1.5, (full_r, mid_r)
    assert abs(full_r - full_f) > 1.5
    assert abs(res_alias["wide"]["full"]["drop_db"] - full_r) < 1e-9


def test_craft6_bass_only_leak_fails_low_per_band_gate():
    fx = craft6_fixture()
    res = run_craft6(fx, craft6_mix(fx, 1.0, 0.0))
    assert res["post_a_drop_db"] >= 12.0  # narrow mid sees A absent
    assert res["cut_latency_ms_after_drop_downbeat"] == 5.0
    low_drop = res["wide"]["low"]["drop_db"]
    assert low_drop is not None and low_drop < 12.0, low_drop
    assert low_drop <= 2.0  # low output stays at its own pre reference
    assert res["wide_low_pass"] is False
    assert res["wide_mid_pass"] is True
    assert res["wide_all_pass"] is False
    assert not guard_craft6(res)


def test_craft6_mid_only_leak_fails_mid_per_band_gate():
    fx = craft6_fixture()
    res = run_craft6(fx, craft6_mix(fx, 0.0, 1.0))
    mid_drop = res["wide"]["mid"]["drop_db"]
    low_drop = res["wide"]["low"]["drop_db"]
    assert mid_drop is not None and mid_drop < 12.0, mid_drop
    assert mid_drop <= 2.0
    assert low_drop is not None and low_drop >= 12.0
    assert res["wide_mid_pass"] is False
    assert res["wide_all_pass"] is False
    assert not guard_craft6(res)


def test_craft6_mixed_low_mid_fails_low_no_shape_exemption():
    """The old low_dominated shape exemption passed this leak; per-band low
    gate must reject it even when the post mid level is much louder."""
    fx = craft6_fixture()
    res = run_craft6(fx, craft6_mix(fx, 1.0, 0.1))
    assert res["post_a_drop_db"] >= 12.0  # narrow 150-3500 sees mid -20 dB
    assert res["cut_latency_ms_after_drop_downbeat"] == 5.0
    low_drop, mid_drop = res["wide"]["low"]["drop_db"], res["wide"]["mid"]["drop_db"]
    assert low_drop is not None and low_drop < 12.0, low_drop
    assert low_drop <= 2.0
    assert mid_drop is not None and mid_drop >= 12.0, mid_drop
    assert abs(mid_drop - 20.0) < 1.0
    assert res["wide_low_pass"] is False
    assert res["wide_mid_pass"] is True
    assert res["wide_all_pass"] is False
    assert "low_dominated" not in res["wide"]
    assert not guard_craft6(res)


def test_craft6_dry_leak_m20_bypassing_low_hpf_fails_low():
    """Dry -20 dB injection bypassing the lane HPF is a low-band leak under
    per-band output attenuation (design invalid-dry-positive control)."""
    fx = craft6_fixture()
    res = run_craft6(fx, craft6_dry_mix(fx, dry_scale=0.1))
    assert res["post_a_drop_db"] >= 12.0
    assert res["cut_latency_ms_after_drop_downbeat"] == 5.0
    low_drop, mid_drop = res["wide"]["low"]["drop_db"], res["wide"]["mid"]["drop_db"]
    assert low_drop is not None and low_drop < 12.0, low_drop
    assert low_drop < 0.0  # post low is louder than pre low: bypassed HPF
    assert mid_drop is not None and mid_drop >= 12.0, mid_drop
    assert res["wide_low_pass"] is False
    assert res["wide_all_pass"] is False
    assert not guard_craft6(res)


def test_craft6_dry_mixed_low_mid_evasion_is_fixed():
    fx = craft6_fixture()
    res = run_craft6(fx, craft6_dry_mix(
        fx, dry_low_scale=fx["h_low"], dry_mid_scale=0.1 * fx["h_mid"]))
    assert res["post_a_drop_db"] >= 12.0
    low_drop, mid_drop = res["wide"]["low"]["drop_db"], res["wide"]["mid"]["drop_db"]
    assert low_drop is not None and low_drop < 12.0, low_drop
    assert low_drop <= 2.0
    assert mid_drop is not None and mid_drop >= 12.0, mid_drop
    assert res["wide_low_pass"] is False
    assert res["wide_all_pass"] is False
    assert "low_dominated" not in res["wide"]
    assert not guard_craft6(res)


def test_craft6_dry_bass_validated_fails_low():
    fx = craft6_fixture()
    res = run_craft6(fx, craft6_dry_mix(fx, dry_low_scale=fx["h_low"]))
    assert res["post_a_drop_db"] >= 12.0
    assert res["cut_latency_ms_after_drop_downbeat"] == 5.0
    low_drop = res["wide"]["low"]["drop_db"]
    assert low_drop is not None and low_drop < 12.0, low_drop
    assert low_drop <= 2.0
    assert res["wide_low_pass"] is False
    assert res["wide_all_pass"] is False
    assert not guard_craft6(res)


def test_craft6_leak_m6_and_dry_leak_m6_fail():
    fx = craft6_fixture()
    # Lane-processed -6 dB broadband leak: narrow and every wide band fail.
    res_lane = run_craft6(fx, craft6_mix(fx, 10 ** (-6.0 / 20.0),
                                         10 ** (-6.0 / 20.0)))
    assert res_lane["post_a_drop_db"] < 12.0
    full, low, mid = _drops(res_lane)
    assert all(d is not None and d < 12.0 for d in (full, low, mid))
    assert res_lane["wide_all_pass"] is False
    assert not guard_craft6(res_lane)
    # Dry -6 dB injection: narrow drop ~6 dB plus low leak; fail (possibly
    # fail-closed on the full-band residual, which is still a FAIL).
    res_dry = run_craft6(fx, craft6_dry_mix(fx, dry_scale=10 ** (-6.0 / 20.0)))
    assert res_dry["post_a_drop_db"] < 12.0
    assert res_dry["wide_low_pass"] is False
    assert res_dry["wide_all_pass"] is False
    assert not guard_craft6(res_dry)


def test_craft6_delayed_cut_fails_narrow_and_latency():
    fx = craft6_fixture()
    present = (fx["t"] < STRIKE + 0.040).astype(np.float64)
    res = run_craft6(fx, craft6_mix(fx, 0.0, 0.0, present, present))
    assert res["post_a_drop_db"] < 12.0  # A still playing in narrow post window
    lat = res["cut_latency_ms_after_drop_downbeat"]
    assert lat is not None and lat > 20.0 and abs(lat - 45.0) < 6.0, lat
    assert res["wide_all_pass"] is True  # wide post window starts after +40 ms
    assert not guard_craft6(res)


def test_craft6_notch_delayed_fails_latency():
    fx = craft6_fixture()
    t = fx["t"]
    present = (t < STRIKE + 0.040).astype(np.float64)
    notch = (t >= STRIKE - 0.020) & (t < STRIKE - 0.010)
    present[notch] *= 0.1
    res = run_craft6(fx, craft6_mix(fx, 0.0, 0.0, present, present))
    assert res["post_a_drop_db"] < 12.0
    lat = res["cut_latency_ms_after_drop_downbeat"]
    assert lat is not None and lat > 20.0, lat
    assert not guard_craft6(res)


def test_craft6_early_cut_fails_latency_while_narrow_drop_passes():
    fx = craft6_fixture()
    present = (fx["t"] < STRIKE - 0.040).astype(np.float64)
    res = run_craft6(fx, craft6_mix(fx, 0.0, 0.0, present, present))
    assert res["post_a_drop_db"] >= 12.0
    lat = res["cut_latency_ms_after_drop_downbeat"]
    assert lat is not None and lat < -20.0, lat
    assert res["wide_all_pass"] is True
    assert not guard_craft6(res)


def test_craft6_on_time_notch_early_passes():
    fx = craft6_fixture()
    t = fx["t"]
    present = (t < STRIKE).astype(np.float64)
    notch = (t >= STRIKE - 0.020) & (t < STRIKE - 0.010)
    present[notch] *= 0.1
    res = run_craft6(fx, craft6_mix(fx, 0.0, 0.0, present, present))
    assert res["post_a_drop_db"] >= 12.0
    lat = res["cut_latency_ms_after_drop_downbeat"]
    assert lat is not None and abs(lat) <= 20.0 and lat == 5.0, lat
    assert res["wide_all_pass"] is True
    assert res["wide_inconclusive"] is False
    assert guard_craft6(res)


def test_craft6_reonset_at_plus_40ms_fails_wide():
    fx = craft6_fixture()
    t = fx["t"]
    present = ((t < STRIKE) | (t >= STRIKE + 0.040)).astype(np.float64)
    res = run_craft6(fx, craft6_mix(fx, 0.0, 0.0, present, present))
    # Narrow sees the on-time cut at strike; wide post window catches re-onset.
    assert res["post_a_drop_db"] >= 12.0
    lat = res["cut_latency_ms_after_drop_downbeat"]
    assert lat is not None and abs(lat) <= 20.0
    low_drop, mid_drop = res["wide"]["low"]["drop_db"], res["wide"]["mid"]["drop_db"]
    assert low_drop is not None and low_drop < 12.0, low_drop
    assert mid_drop is not None and mid_drop < 12.0, mid_drop
    assert res["wide_low_pass"] is False
    assert res["wide_mid_pass"] is False
    assert res["wide_all_pass"] is False
    assert not guard_craft6(res)


def test_craft6_degenerate_b_zero_fails_closed():
    fx = craft6_fixture()
    b_zero = np.zeros_like(fx["b_mono"])
    mix = craft6_mix(fx, 0.0, 0.0)
    res = ca.measure_a_cut(mix, fx["a_mono"], b_zero, fx["geom"], SR, STRIKE, OVERLAP)
    assert res["narrow_inconclusive"] is True
    assert res["latency_status"] == "inconclusive_degenerate_template"
    assert res["wide_inconclusive"] is True
    reasons = res["wide_inconclusive_reasons"]
    for band in ("full", "low", "mid"):
        assert f"degenerate_template_{band}" in reasons
        assert res["wide"][band]["drop_db"] is None
    assert res["wide_full_pass"] is False
    assert res["wide_low_pass"] is False
    assert res["wide_mid_pass"] is False
    assert res["wide_all_pass"] is False
    assert not guard_craft6(res)


def test_craft6_residual_gate_fails_closed_and_floor_cannot_excuse_it():
    """Time-varying post lane state: fitted gain reads ~20 dB drop, but the
    FIR residual exceeds -20 dB -> inconclusive FAIL; floor override cannot
    turn an invalid fit into a pass."""
    fx = craft6_fixture(b_post_rms=0.0008)
    t = fx["t"]
    pre = (t < STRIKE).astype(np.float64)
    post = 1.0 - pre
    mod = 0.1 * (1.0 + 0.8 * np.cos(2.0 * np.pi * 7.0 * (t - STRIKE)))
    mix = (fx["base_low"] * pre + fx["base_mid"] * pre
           + fx["base_mid"] * mod * post + fx["b_mono"])
    res = run_craft6(fx, mix, floor_guard=False)
    assert res["wide"]["full"]["drop_db"] >= 12.0
    assert res["wide"]["mid"]["drop_db"] >= 12.0
    assert res["wide"]["full"]["resid_db_vs_mix"] > -20.0
    assert res["wide"]["mid"]["resid_db_vs_mix"] > -20.0
    assert res["wide_inconclusive"] is True
    reasons = res["wide_inconclusive_reasons"]
    assert any(r.startswith("wide_resid_full:") for r in reasons), reasons
    assert any(r.startswith("wide_resid_mid:") for r in reasons), reasons
    assert res["wide_all_pass"] is False
    assert not guard_craft6(res)

    # Even forcing all bands floor-limited cannot excuse invalid residuals.
    res_floor = run_craft6(
        fx, mix, floor_level_db={"full": 0.0, "low": 0.0, "mid": 0.0})
    assert all(res_floor["wide"][b]["floor_limited"] for b in ("full", "low", "mid"))
    assert res_floor["wide"]["full"]["drop_db"] == 240.0
    assert res_floor["wide_inconclusive"] is True
    assert res_floor["wide_all_pass"] is False
    assert not guard_craft6(res_floor)


def test_craft6_thresholds_12db_and_20ms_preserved():
    fx = craft6_fixture()
    # Just above and below the unchanged 12 dB wide bar.
    pass_gain = 10 ** (-12.5 / 20.0)
    res_pass = run_craft6(fx, craft6_mix(fx, pass_gain, pass_gain))
    assert all(d is not None and d > 12.0 for d in _drops(res_pass))
    assert res_pass["wide_all_pass"] is True
    assert guard_craft6(res_pass)
    fail_gain = 10 ** (-11.0 / 20.0)
    res_fail = run_craft6(fx, craft6_mix(fx, fail_gain, fail_gain))
    assert all(d is not None and d < 12.0 for d in _drops(res_fail))
    assert res_fail["wide_all_pass"] is False
    assert not guard_craft6(res_fail)
    # Threshold constants recorded unchanged.
    assert res_pass["drop_threshold_db"] == 12.0
    assert res_pass["residual_gate_db"] == -20.0
    # Delayed +45 ms and early -35 ms cuts are outside |latency| <= 20 ms.
    assert 45.0 > 20.0 and abs(-35.0) > 20.0


# ---------------------------------------------------------------------------
# Craft 5 synthetic retained-render geometry and natural seam signal
# ---------------------------------------------------------------------------

WRAPS_FRAMES = [192_000, 384_000, 576_000, 768_000, 960_000]
RELEASE_FRAME = 1_152_000
PUBLISHED_SPLICE_DELTAS = [-0.008728, +0.001816, -0.032089, -0.000229, -0.037582]
PUBLISHED_WINDOW_MAX = [0.583359, 0.570236, 1.034027, 0.473816, 0.478806]
PUBLISHED_PEAK_OFFSET = [18, 5, 14, 14, 5]
PUBLISHED_RELEASE_DELTA = 0.083115
CRAFT5_THRESHOLD = 0.08


def craft5_geometry() -> dict:
    return {
        "out": {
            "loopStartFrame": 153_600.0,
            "loopEndFrame": 345_600.0,
            "releaseAtFrame": 1_305_599.9999999995,
            "runOn": False,
            "knotFrames": [0.0, 1_300_000.0],
            "knotPositions": [153_599.99999999945, 153_600.0 + 1_300_000.0],
            "regionStartSec": 0.0,
        },
        "in": {
            "knotFrames": [0.0, 1_300_000.0],
            "knotPositions": [0.0, 1_300_000.0],
            "regionStartSec": 0.0,
        },
    }


def craft5_plan() -> dict:
    return {"overlapDurationMs": 25_000.0}


def craft5_wraps() -> list[float]:
    return cp.loop_wrap_times(craft5_plan(), craft5_geometry(), SR)


def make_natural_retained_signal() -> np.ndarray:
    """Synthetic natural wrap/cut signal with the retained render's exact
    published transition deltas and natural in-window kick peaks (1.034027 at
    12 s dest+14, 0.478806 at 20 s dest+5, etc.), plus release 24 s raw delta
    0.083115 (must be excluded as not a wrap)."""
    n = 1_250_000
    x = np.zeros(n, dtype=np.float64)
    for c, base, off, peak in zip(
            WRAPS_FRAMES, PUBLISHED_SPLICE_DELTAS,
            PUBLISHED_PEAK_OFFSET, PUBLISHED_WINDOW_MAX):
        # x[c-1] is zero, so T_obs at c is exactly base.
        x[c] = base
        x[c + 1:c + off] = base
        x[c + off:] = base + peak
        # Smoothly clear this local region far outside the wrap/baseline windows.
        x[c + 5_000:] = 0.0
    x[RELEASE_FRAME] = PUBLISHED_RELEASE_DELTA
    x[RELEASE_FRAME + 5_000:] = 0.0
    return x


def inject_step(x: np.ndarray, frame: int, amp: float, span: int = 480) -> np.ndarray:
    y = x.copy()
    end = min(y.shape[0], frame + span)
    y[frame:end] += amp
    return y


def _window_peak_and_offset(signal: np.ndarray, c: int, half: int = 24):
    lo = max(1, c - half)
    hi = min(signal.shape[0] - 1, c + half)
    d = np.abs(np.diff(signal[lo - 1:hi + 1]))
    idx = int(np.argmax(d))
    return float(d[idx]), (lo + idx - c)


# ---------------------------------------------------------------------------
# Craft 5 tests
# ---------------------------------------------------------------------------

def test_craft5_loop_wrap_times_sample_accurate_and_release_excluded():
    wraps = craft5_wraps()
    assert wraps == [4.0, 8.0, 12.0, 16.0, 20.0], wraps
    assert 24.0 not in wraps
    x = make_natural_retained_signal()
    assert x.shape[0] > RELEASE_FRAME
    # Release raw transition would false-alarm a naive exact-transition check.
    rel_delta = x[RELEASE_FRAME] - x[RELEASE_FRAME - 1]
    assert abs(rel_delta - PUBLISHED_RELEASE_DELTA) < 1e-6
    assert abs(rel_delta) > CRAFT5_THRESHOLD


def test_craft5_clean_retained_matrix_no_false_alarm_on_natural_kick():
    wraps = craft5_wraps()
    x = make_natural_retained_signal()
    ref = make_natural_retained_signal()  # independent straight-continuation seam
    assert wraps == [4.0, 8.0, 12.0, 16.0, 20.0]
    # Published exact clean splice transitions.
    obs = [x[c] - x[c - 1] for c in WRAPS_FRAMES]
    for got, want in zip(obs, PUBLISHED_SPLICE_DELTAS):
        assert abs(got - want) < 1e-6, (got, want)
        assert abs(got) < CRAFT5_THRESHOLD
    # Natural content peaks reproduce the shipped centered 1 ms window maxima.
    legacy = cp.wrap_click_metrics(x, SR, wraps)
    assert legacy["wrap_count"] == 5
    assert abs(legacy["max_click"] - 1.034027) < 1e-5, legacy["max_click"]
    for item, want_click in zip(legacy["wraps"], PUBLISHED_WINDOW_MAX):
        assert abs(item["click"] - want_click) < 1e-5, (item, want_click)
    peak12, off12 = _window_peak_and_offset(x, 576_000)
    peak20, off20 = _window_peak_and_offset(x, 960_000)
    assert abs(peak12 - 1.034027) < 1e-5 and off12 == 14, (peak12, off12)
    assert abs(peak20 - 0.478806) < 1e-5 and off20 == 5, (peak20, off20)
    # The legacy window max false-alarms; the exact-seam residual passes.
    assert legacy["max_click"] >= CRAFT5_THRESHOLD
    new = cp.wrap_splice_discontinuity_metrics(x, SR, wraps, straight_ref=ref)
    assert new["reference_available"] is True
    assert new["inconclusive"] is False
    assert new["max_abs_residual"] is not None
    assert new["max_abs_residual"] < 1e-12
    assert new["pass"] is True
    assert new["threshold"] == CRAFT5_THRESHOLD
    assert all(abs(w["residual"]) < 1e-12 for w in new["wraps"])
    assert all(w["pass"] for w in new["wraps"])
    assert [w["frame"] for w in new["wraps"]] == WRAPS_FRAMES


def test_craft5_injection_matrix_at_20s():
    wraps = craft5_wraps()
    clean = make_natural_retained_signal()
    ref = make_natural_retained_signal()
    c20 = 960_000
    rows = [
        # (amp, expected raw T_obs, expected legacy max, expected new pass)
        (0.0, -0.037582, 0.478806, True),
        (0.08, 0.042418, 0.478806, False),
        (0.30, 0.262418, 0.478806, False),
        (1.50, 1.462418, 1.462418, False),
    ]
    for amp, want_raw, want_click, want_pass in rows:
        x = inject_step(clean, c20, amp) if amp else clean
        raw_obs = x[c20] - x[c20 - 1]
        assert abs(raw_obs - want_raw) < 1e-5, (amp, raw_obs, want_raw)
        clicks = cp.wrap_click_metrics(x, SR, wraps)
        # Old centered 1 ms window at the 20 s wrap only.
        wrap20_click = clicks["wraps"][4]["click"]
        assert abs(wrap20_click - want_click) < 1e-5, (amp, wrap20_click)
        res = cp.wrap_splice_discontinuity_metrics(x, SR, wraps, straight_ref=ref)
        assert res["pass"] is want_pass, (amp, res["max_abs_residual"])
        if amp > 0:
            worst = res["wraps"][4]
            assert abs(worst["residual"] - amp) < 1e-9, (amp, worst["residual"])
            assert worst["pass"] is False
            # Gate-scale +0.08 is caught even though raw |T_obs|=0.042418<0.08
            # and the shipped centered window is masked at 0.478806.
            if amp in (0.08, 0.30):
                assert abs(wrap20_click - 0.478806) < 1e-5
            if amp == 0.08:
                assert abs(raw_obs) < CRAFT5_THRESHOLD
        else:
            assert res["max_abs_residual"] < 1e-12


def test_craft5_plus_008_at_any_wrap_is_caught():
    wraps = craft5_wraps()
    clean = make_natural_retained_signal()
    ref = make_natural_retained_signal()
    for idx, c in enumerate(WRAPS_FRAMES):
        x = inject_step(clean, c, 0.08)
        res = cp.wrap_splice_discontinuity_metrics(x, SR, wraps, straight_ref=ref)
        assert res["pass"] is False
        item = res["wraps"][idx]
        assert abs(item["residual"] - 0.08) < 1e-9, (idx, item["residual"])
        assert item["pass"] is False
        # 4 s natural baseline -0.008728 + 0.08 = 0.071272 < 0.08: a raw
        # |T_obs| check would miss it; the residual catches it exactly.
        if idx == 0:
            assert abs(item["observed_transition"] - 0.071272) < 1e-6
            assert abs(item["observed_transition"]) < CRAFT5_THRESHOLD


def test_craft5_out_of_scope_controls_pass_exact_seam():
    wraps = craft5_wraps()
    clean = make_natural_retained_signal()
    ref = make_natural_retained_signal()
    c20 = 960_000
    # Defect at c+25, c+50, c-24, or a non-wrap 22 s+50 is not the seam transition.
    for frame, amp in [(c20 + 25, 0.30), (c20 + 50, 0.30),
                       (c20 - 24, 0.30), (int(22.0 * SR) + 50, 0.30)]:
        x = inject_step(clean, frame, amp)
        res = cp.wrap_splice_discontinuity_metrics(x, SR, wraps, straight_ref=ref)
        assert res["pass"] is True, (frame, res["max_abs_residual"])
        assert res["max_abs_residual"] < 1e-12
        assert all(abs(w["residual"]) < 1e-12 for w in res["wraps"])
    # c+25 lies just beyond the legacy centered window hi=c+24 (excluded there too).
    x25 = inject_step(clean, c20 + 25, 0.30)
    legacy25 = cp.wrap_click_metrics(x25, SR, wraps)
    assert abs(legacy25["wraps"][4]["click"] - 0.478806) < 1e-5


def test_craft5_quiet_synthetic_controls():
    n = 96_000
    wraps = [1.0]
    c = 48_000
    clean = np.zeros(n, dtype=np.float64)
    ref = np.zeros(n, dtype=np.float64)
    res_clean = cp.wrap_splice_discontinuity_metrics(clean, SR, wraps, straight_ref=ref)
    assert res_clean["pass"] is True
    assert res_clean["max_abs_residual"] == 0.0

    x = inject_step(clean, c, 0.30)
    res = cp.wrap_splice_discontinuity_metrics(x, SR, wraps, straight_ref=ref)
    assert res["pass"] is False
    assert abs(res["max_abs_residual"] - 0.30) < 1e-9
    assert abs(res["wraps"][0]["observed_transition"] - 0.30) < 1e-9

    # +0.30 at lo edge c-24: both c-1 and c shift, so the seam transition is unchanged.
    x_edge = inject_step(clean, c - 24, 0.30)
    res_edge = cp.wrap_splice_discontinuity_metrics(x_edge, SR, wraps, straight_ref=ref)
    assert res_edge["pass"] is True
    assert res_edge["max_abs_residual"] < 1e-12
    assert cp.wrap_click_metrics(x_edge, SR, wraps)["max_click"] >= 0.30 - 1e-9

    # +0.50 into c-24 (persistent step, as in the timing-fix baseline proof)
    # preserves the exact-seam pass and the legacy baseline rule.
    x_big = inject_step(clean, c - 24, 0.50, span=n - (c - 24))
    res_big = cp.wrap_splice_discontinuity_metrics(x_big, SR, wraps, straight_ref=ref)
    assert res_big["pass"] is True
    assert res_big["max_abs_residual"] < 1e-12
    legacy_big = cp.wrap_click_metrics(x_big, SR, wraps)
    assert legacy_big["max_baseline_delta"] == 0.0


def test_craft5_release_24s_excluded_from_residual_gate():
    wraps = craft5_wraps()
    x = make_natural_retained_signal()
    ref = make_natural_retained_signal()
    res = cp.wrap_splice_discontinuity_metrics(x, SR, wraps, straight_ref=ref)
    assert res["pass"] is True
    assert [w["frame"] for w in res["wraps"]] == WRAPS_FRAMES
    assert all(w["frame"] != RELEASE_FRAME for w in res["wraps"])


def test_craft5_stereo_per_channel_same_008_and_reference_apis():
    wraps = craft5_wraps()
    clean = make_natural_retained_signal()
    ref_mono = make_natural_retained_signal()
    clean_st = np.column_stack([clean, clean])
    ref_st = np.column_stack([ref_mono, ref_mono])
    clean_res = cp.wrap_splice_discontinuity_metrics(
        clean_st, SR, wraps, straight_ref=ref_st)
    assert clean_res["pass"] is True
    assert clean_res["max_abs_residual"] < 1e-12

    # +0.08 on left only at 20 s: per-channel same 0.08 threshold catches it.
    bad_st = clean_st.copy()
    c20 = 960_000
    bad_st[c20:min(bad_st.shape[0], c20 + 480), 0] += 0.08
    bad_res = cp.wrap_splice_discontinuity_metrics(
        bad_st, SR, wraps, straight_ref=ref_st)
    assert bad_res["pass"] is False
    item = bad_res["wraps"][4]
    assert abs(item["residual"][0] - 0.08) < 1e-9
    assert abs(item["residual"][1]) < 1e-12
    assert item["pass"] is False

    # Explicit per-wrap reference transitions and (prev, curr) pairs give same result.
    ref_trans = [ref_mono[c] - ref_mono[c - 1] for c in WRAPS_FRAMES]
    ref_pairs = [(ref_mono[c - 1], ref_mono[c]) for c in WRAPS_FRAMES]
    res_t = cp.wrap_splice_discontinuity_metrics(
        clean, SR, wraps, reference_transitions=ref_trans)
    res_p = cp.wrap_splice_discontinuity_metrics(
        clean, SR, wraps, reference_pairs=ref_pairs)
    assert res_t["pass"] is True and res_t["max_abs_residual"] < 1e-12
    assert res_p["pass"] is True and res_p["max_abs_residual"] < 1e-12
    # A real seam step relative to a zero reference is not cancelled.
    bad_step = inject_step(clean, c20, 0.30)
    res_zero = cp.wrap_splice_discontinuity_metrics(
        bad_step, SR, wraps, reference_transitions=[0.0] * len(wraps))
    assert res_zero["pass"] is False
    assert abs(res_zero["wraps"][4]["residual"] - 0.262418) < 1e-5


def test_craft5_missing_reference_fails_closed():
    wraps = craft5_wraps()
    x = make_natural_retained_signal()
    res = cp.wrap_splice_discontinuity_metrics(x, SR, wraps)
    assert res["reference_available"] is False
    assert res["inconclusive"] is True
    assert res["pass"] is False
    assert res["max_abs_residual"] is None
    assert any("seam_reference_unavailable" in r for r in res["reasons"])


def test_craft5_seam_reference_loader_and_wrapper():
    wraps = craft5_wraps()
    x = make_natural_retained_signal()
    ref = make_natural_retained_signal()
    ref_trans = [float(ref[c] - ref[c - 1]) for c in WRAPS_FRAMES]
    with tempfile.TemporaryDirectory() as td:
        p = Path(td)
        (p / "seam_reference.json").write_text(
            '{"reference_transitions": ' + repr(ref_trans) + "}", encoding="utf-8")
        loaded = ca._load_wrap_seam_reference(p, wraps, SR)
        assert loaded is not None
        assert loaded["reference_transitions"] == ref_trans
        res = ca._wrap_splice_metrics(x, SR, wraps, out_dir=p)
        assert res["pass"] is True
        assert res["max_abs_residual"] < 1e-12
    # Direct waveform/list/dict forms.
    assert ca._wrap_splice_metrics(x, SR, wraps, seam_reference=ref)["pass"] is True
    assert ca._wrap_splice_metrics(x, SR, wraps, seam_reference=ref_trans)["pass"] is True
    assert ca._wrap_splice_metrics(
        x, SR, wraps, seam_reference={"reference_transitions": ref_trans})["pass"] is True


if __name__ == "__main__":
    failed = 0
    passed = 0
    for name, obj in sorted(globals().items()):
        if name.startswith("test_") and callable(obj):
            try:
                obj()
            except Exception as exc:  # noqa: BLE001
                failed += 1
                print(f"FAIL {name}: {exc!r}", flush=True)
            else:
                passed += 1
                print(f"PASS {name}", flush=True)
    print(f"\nSUMMARY: {passed} passed, {failed} failed")
    raise SystemExit(1 if failed else 0)
