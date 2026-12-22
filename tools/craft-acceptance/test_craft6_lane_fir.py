#!/usr/bin/env python3
"""Synthetic lane-processed LTI/FIR tests for the Craft 6 HOOK_BUILD_DROP detector.

These tests model the rendered lane domain: the outgoing deck A passes through
a static causal FIR colouration, then per-band post-strike gains attenuate it.
B is present quietly before the strike and loudly after.  No rendered audio,
engine binary or network is used.

Covered controls (all thresholds unchanged: drop >= 12 dB, |latency| <= 20 ms,
residual gate <= -20 dB, per-band full/low/mid, fail-closed):
  * clean (A absent post-strike) -> PASS
  * small (all-band -20 dB lane leak) -> PASS with recovered ~20 dB
  * mixed (low x1, mid x0.1) -> FAIL on low band (no shape exemption)
  * bass-only (low x1, mid x0) -> FAIL on low band
  * late re-onset (A returns at +40 ms) -> FAIL wide
  * delayed40 (cut at +40 ms) -> FAIL narrow/latency
  * early-cut (cut at -40 ms) -> FAIL latency while narrow drop passes
  * pre-fit fail-closed (pre window too short for the FIR) -> inconclusive FAIL
  * FIR template vs dry-template option under strong LTI colouration

Run with:
    python3 tools/craft-acceptance/test_craft6_lane_fir.py
or:
    python3 -m pytest -q tools/craft-acceptance/test_craft6_lane_fir.py
"""
from __future__ import annotations

import math
import os
import sys
from pathlib import Path

import numpy as np

TOOLS_DIR = os.environ.get("CRAFT_ACCEPTANCE_DIR", str(Path(__file__).resolve().parent))
if TOOLS_DIR not in sys.path:
    sys.path.insert(0, TOOLS_DIR)

import craft_acceptance as ca  # noqa: E402
import craft_pcm as cp  # noqa: E402

SR = 48_000
STRIKE = 1.0
OVERLAP = 1.0
DURATION = 1.9

_CACHE: dict = {}


def _lane_fixture(seed: int = 2025, b_post_rms: float = 0.06) -> dict:
    key = (seed, b_post_rms)
    if key in _CACHE:
        return _CACHE[key]
    rng = np.random.default_rng(seed)
    n = int(round(DURATION * SR))
    sf = int(round(STRIKE * SR))
    t = np.arange(n, dtype=np.float64) / SR
    a_low = cp.bandpass(rng.standard_normal(n), SR, 20.0, 120.0).astype(np.float64)
    a_low *= 0.12 / math.sqrt(float(np.mean(a_low * a_low)))
    a_mid = cp.bandpass(rng.standard_normal(n), SR, 300.0, 3000.0).astype(np.float64)
    a_mid *= 0.12 / math.sqrt(float(np.mean(a_mid * a_mid)))
    # Static causal LTI lane colouration (strong enough that a dry template is
    # visibly biased; the 128-tap pre-fit FIR learns it exactly).
    h = (0.82 ** np.arange(24)).astype(np.float64)
    h /= math.sqrt(float(np.sum(h * h)))
    colored_low = np.convolve(a_low, h, "full")[:n]
    colored_mid = np.convolve(a_mid, h, "full")[:n]
    b_pre = cp.bandpass(rng.standard_normal(n), SR, 500.0, 2500.0).astype(np.float64)
    b_pre *= 0.0005 / math.sqrt(float(np.mean(b_pre * b_pre)))
    b_after = cp.bandpass(rng.standard_normal(n - sf), SR, 40.0, 3000.0).astype(np.float64)
    b_after *= b_post_rms / math.sqrt(float(np.mean(b_after * b_after)))
    b_mono = b_pre.copy()
    b_mono[sf:] += b_after
    geom = {
        "out": {"knotFrames": [0.0, float(n + 1000)], "knotPositions": [0.0, float(n + 1000)],
                "regionStartSec": 0.0},
        "in": {"knotFrames": [0.0, float(n + 1000)], "knotPositions": [0.0, float(n + 1000)],
               "regionStartSec": 0.0},
    }
    fx = {
        "n": n, "sf": sf, "t": t,
        "a_mono": a_low + a_mid,
        "colored_low": colored_low,
        "colored_mid": colored_mid,
        "b_mono": b_mono,
        "geom": geom,
        "g_pre": 0.5,
        "h": h,
    }
    _CACHE[key] = fx
    return fx


def _mix(fx: dict, gain_low: float, gain_mid: float, *,
         cut_delay: float = 0.0, early_cut: float = 0.0,
         reonset_after: float | None = None) -> np.ndarray:
    """Build a lane-processed mix with optional cut timing / re-onset.

    ``gain_low``/``gain_mid`` are the settled post-strike band gains.  A
    ``cut_delay`` keeps A at pre gain until strike+cut_delay; ``early_cut``
    attenuates A from strike-early_cut; ``reonset_after`` restores A to pre
    gain from strike+reonset_after onward.
    """
    t = fx["t"]
    sf = fx["sf"]
    n = fx["n"]
    pre_mask = np.ones(n, dtype=np.float64)
    if early_cut > 0.0:
        cut_t = STRIKE - early_cut
        pre_mask = (t < cut_t).astype(np.float64)
        post_low = 1.0 - pre_mask
    elif cut_delay > 0.0:
        cut_t = STRIKE + cut_delay
        pre_mask = (t < cut_t).astype(np.float64)
        post_low = 1.0 - pre_mask
    else:
        post_low = (t >= STRIKE).astype(np.float64)
        pre_mask = 1.0 - post_low
    if reonset_after is not None:
        re_t = STRIKE + reonset_after
        re_mask = (t >= re_t).astype(np.float64)
        post_low = post_low * (1.0 - re_mask)
        pre_mask = 1.0 - post_low
    # For a delayed cut the pre gain holds through the delay; early cut drops
    # before the strike and stays attenuated.
    g_pre = fx["g_pre"]
    a_low = fx["colored_low"]
    a_mid = fx["colored_mid"]
    low_gain_t = np.where(post_low > 0, gain_low, 1.0)
    mid_gain_t = np.where(post_low > 0, gain_mid, 1.0)
    if reonset_after is not None:
        re_t = STRIKE + reonset_after
        re_mask = (t >= re_t).astype(np.float64)
        low_gain_t = low_gain_t * (1.0 - re_mask) + re_mask
        mid_gain_t = mid_gain_t * (1.0 - re_mask) + re_mask
    return g_pre * (a_low * low_gain_t + a_mid * mid_gain_t) + fx["b_mono"]


def _run(fx: dict, mix: np.ndarray, **kwargs) -> dict:
    return ca.measure_a_cut(
        mix, fx["a_mono"], fx["b_mono"], fx["geom"], SR, STRIKE, OVERLAP, **kwargs)


def _guard(res: dict) -> bool:
    narrow = bool(
        not res["narrow_inconclusive"]
        and res["post_a_drop_db"] is not None
        and res["post_a_drop_db"] >= 12.0
        and res["cut_latency_ms_after_drop_downbeat"] is not None
        and abs(res["cut_latency_ms_after_drop_downbeat"]) <= 20.0
    )
    return bool(narrow and res["wide_all_pass"] and not res["wide_inconclusive"])


def _drops(res: dict):
    return tuple(res["wide"][b]["drop_db"] for b in ("full", "low", "mid"))


def test_lane_clean_passes_with_lti_fir():
    fx = _lane_fixture()
    res = _run(fx, _mix(fx, 0.0, 0.0))
    assert res["template_kind"] == "lti_fir"
    assert res["wide_inconclusive"] is False, res["wide_inconclusive_reasons"]
    assert res["wide_all_pass"] is True
    assert _guard(res) is True
    # A is absent post-strike; floor-limited bands report 240 dB and are
    # still model-valid (residuals well below the -20 dB gate).
    for b in ("full", "low", "mid"):
        assert res["wide"][b]["drop_db"] >= 12.0
        assert res["wide"][b]["resid_db_vs_mix"] <= -20.0
        assert res["wide"][b]["template_kind"] == "lti_fir"
    assert res["wide"]["full"]["floor_limited"] is True
    assert res["wide"]["mid"]["floor_limited"] is True


def test_lane_small_minus20db_all_bands_passes():
    fx = _lane_fixture()
    res = _run(fx, _mix(fx, 0.1, 0.1))
    assert res["wide_inconclusive"] is False, res["wide_inconclusive_reasons"]
    assert res["wide_all_pass"] is True
    assert _guard(res) is True
    full, low, mid = _drops(res)
    assert all(d is not None and d >= 12.0 for d in (full, low, mid)), (full, low, mid)
    assert abs(full - 20.0) < 2.5, full
    assert abs(mid - 20.0) < 2.5, mid
    # FIR learns the lane colouration, so the post fit residual is valid.
    for b in ("full", "low", "mid"):
        assert res["wide"][b]["resid_db_vs_mix"] <= -20.0, (b, res["wide"][b]["resid_db_vs_mix"])
        assert res["wide"][b]["pre_fit_resid_db"] is not None
        assert res["wide"][b]["pre_fit_resid_db"] <= -20.0, (b, res["wide"][b]["pre_fit_resid_db"])


def test_lane_mixed_low_mid_fails_low_no_shape_exemption():
    fx = _lane_fixture()
    res = _run(fx, _mix(fx, 1.0, 0.1))
    low_drop = res["wide"]["low"]["drop_db"]
    mid_drop = res["wide"]["mid"]["drop_db"]
    assert low_drop is not None and low_drop < 12.0, low_drop
    assert low_drop <= 3.0, low_drop
    assert mid_drop is not None and mid_drop >= 12.0, mid_drop
    assert res["wide_low_pass"] is False
    assert res["wide_all_pass"] is False
    assert _guard(res) is False
    assert "low_dominated" not in res["wide"]
    assert all("low_dominated" not in res["wide"][b] for b in ("full", "low", "mid"))


def test_lane_bass_only_leak_fails_low():
    fx = _lane_fixture()
    res = _run(fx, _mix(fx, 1.0, 0.0))
    low_drop = res["wide"]["low"]["drop_db"]
    assert low_drop is not None and low_drop < 12.0, low_drop
    assert low_drop <= 3.0, low_drop
    mid_drop = res["wide"]["mid"]["drop_db"]
    assert mid_drop is not None and mid_drop >= 12.0, mid_drop
    assert res["wide_low_pass"] is False
    # With only the low band at pre level the full-band scalar gain model is
    # no longer LTI; the residual gate must fail closed (never excuse it).
    assert res["wide_inconclusive"] is True
    assert res["wide_mid_pass"] is False
    assert res["wide_all_pass"] is False
    assert _guard(res) is False


def test_lane_late_reonset_at_plus_40ms_fails_wide():
    fx = _lane_fixture()
    res = _run(fx, _mix(fx, 0.0, 0.0, reonset_after=0.040))
    # Narrow sees the on-time cut; the wide post window catches the re-onset.
    assert res["post_a_drop_db"] is not None and res["post_a_drop_db"] >= 12.0
    assert res["cut_latency_ms_after_drop_downbeat"] is not None
    assert abs(res["cut_latency_ms_after_drop_downbeat"]) <= 20.0
    low_drop = res["wide"]["low"]["drop_db"]
    mid_drop = res["wide"]["mid"]["drop_db"]
    assert low_drop is not None and low_drop < 12.0, low_drop
    assert mid_drop is not None and mid_drop < 12.0, mid_drop
    assert res["wide_all_pass"] is False
    assert _guard(res) is False


def test_lane_delayed40_cut_fails_narrow_and_latency():
    fx = _lane_fixture()
    res = _run(fx, _mix(fx, 0.0, 0.0, cut_delay=0.040))
    assert res["post_a_drop_db"] is not None and res["post_a_drop_db"] < 12.0
    lat = res["cut_latency_ms_after_drop_downbeat"]
    assert lat is not None and lat > 20.0, lat
    assert res["wide_all_pass"] is True  # wide window starts after the +40 ms cut
    assert _guard(res) is False


def test_lane_early_cut_fails_latency_while_narrow_drop_passes():
    fx = _lane_fixture()
    res = _run(fx, _mix(fx, 0.0, 0.0, early_cut=0.040))
    assert res["post_a_drop_db"] is not None and res["post_a_drop_db"] >= 12.0
    lat = res["cut_latency_ms_after_drop_downbeat"]
    assert lat is not None and lat < -20.0, lat
    assert res["wide_all_pass"] is True
    assert _guard(res) is False


def test_lane_pre_fit_fail_closed_when_pre_window_too_short():
    fx = _lane_fixture()
    mix = _mix(fx, 0.0, 0.0)
    # A 5 ms pre window (240 samples) is shorter than 2 * 128 taps (256
    # samples), so every band's pre-fit fails closed.
    res = _run(fx, mix, fir_pre_sec=0.035, fir_pre_end_sec=0.030)
    assert res["wide_inconclusive"] is True
    reasons = res["wide_inconclusive_reasons"]
    for band in ("full", "low", "mid"):
        assert f"lti_pre_fit_failed_{band}" in reasons, (band, reasons)
        assert res["wide"][band]["drop_db"] is None
    assert res["wide_full_pass"] is False
    assert res["wide_low_pass"] is False
    assert res["wide_mid_pass"] is False
    assert res["wide_all_pass"] is False
    assert _guard(res) is False
    # The thresholds themselves are unchanged.
    assert res["drop_threshold_db"] == 12.0
    assert res["residual_gate_db"] == -20.0


def test_lane_fir_beats_dry_template_on_coloured_lane():
    fx = _lane_fixture()
    mix = _mix(fx, 0.1, 0.1)
    res_fir = _run(fx, mix)
    res_raw = _run(fx, mix, lti_template=False)
    assert res_fir["template_kind"] == "lti_fir"
    assert res_raw["template_kind"] == "dry_joint"
    assert res_fir["wide_all_pass"] is True
    full_f, low_f, mid_f = _drops(res_fir)
    full_r, low_r, mid_r = _drops(res_raw)
    assert all(d is not None and abs(d - 20.0) < 2.5 for d in (full_f, low_f, mid_f))
    # The dry template is visibly biased by the FIR colouration while the
    # pre-learned FIR recovers ~20 dB on every band.
    assert max(abs(full_r - 20.0), abs(mid_r - 20.0)) > 0.5, (full_r, mid_r)
    assert abs(full_f - 20.0) < abs(full_r - 20.0), (full_f, full_r)
    assert abs(mid_f - 20.0) < abs(mid_r - 20.0), (mid_f, mid_r)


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
