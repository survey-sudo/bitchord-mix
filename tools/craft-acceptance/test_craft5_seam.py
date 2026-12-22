#!/usr/bin/env python3
"""Standalone regression tests for the Craft 5 exact-boundary seam detector.

Synthetic 48 kHz fixtures only; no rendered audio, no network, no engine binary.
Covers the Craft 5 controls from scratch/CRAFT5-6-DETECTOR-DESIGN.md plus the
independent seam-reference generator helpers and fail-closed loader contracts.
Run with:

    python3 tools/craft-acceptance/test_craft5_seam.py
or:
    python3 -m pytest -q tools/craft-acceptance/test_craft5_seam.py
"""
from __future__ import annotations

import json
import math
import sys
import tempfile
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

import craft_acceptance as ca  # noqa: E402
import craft_pcm as cp  # noqa: E402

SR = 48_000
WRAPS_FRAMES = [192_000, 384_000, 576_000, 768_000, 960_000]
RELEASE_FRAME = 1_152_000
PUBLISHED_SPLICE_DELTAS = [-0.008728, +0.001816, -0.032089, -0.000229, -0.037582]
PUBLISHED_WINDOW_MAX = [0.583359, 0.570236, 1.034027, 0.473816, 0.478806]
PUBLISHED_PEAK_OFFSET = [18, 5, 14, 14, 5]
PUBLISHED_RELEASE_DELTA = 0.083115
CRAFT5_THRESHOLD = 0.08


# ---------------------------------------------------------------------------
# Synthetic retained-render geometry and natural seam signal
# ---------------------------------------------------------------------------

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
        x[c] = base
        x[c + 1:c + off] = base
        x[c + off:] = base + peak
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
# Detector tests
# ---------------------------------------------------------------------------

def test_craft5_loop_wrap_times_sample_accurate_and_release_excluded():
    wraps = craft5_wraps()
    assert wraps == [4.0, 8.0, 12.0, 16.0, 20.0], wraps
    assert 24.0 not in wraps
    x = make_natural_retained_signal()
    assert x.shape[0] > RELEASE_FRAME
    rel_delta = x[RELEASE_FRAME] - x[RELEASE_FRAME - 1]
    assert abs(rel_delta - PUBLISHED_RELEASE_DELTA) < 1e-6
    assert abs(rel_delta) > CRAFT5_THRESHOLD


def test_craft5_clean_retained_matrix_no_false_alarm_on_natural_kick():
    wraps = craft5_wraps()
    x = make_natural_retained_signal()
    ref = make_natural_retained_signal()
    obs = [x[c] - x[c - 1] for c in WRAPS_FRAMES]
    for got, want in zip(obs, PUBLISHED_SPLICE_DELTAS):
        assert abs(got - want) < 1e-6, (got, want)
        assert abs(got) < CRAFT5_THRESHOLD
    legacy = cp.wrap_click_metrics(x, SR, wraps)
    assert legacy["wrap_count"] == 5
    assert abs(legacy["max_click"] - 1.034027) < 1e-5, legacy["max_click"]
    for item, want_click in zip(legacy["wraps"], PUBLISHED_WINDOW_MAX):
        assert abs(item["click"] - want_click) < 1e-5, (item, want_click)
    peak12, off12 = _window_peak_and_offset(x, 576_000)
    peak20, off20 = _window_peak_and_offset(x, 960_000)
    assert abs(peak12 - 1.034027) < 1e-5 and off12 == 14, (peak12, off12)
    assert abs(peak20 - 0.478806) < 1e-5 and off20 == 5, (peak20, off20)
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
        wrap20_click = clicks["wraps"][4]["click"]
        assert abs(wrap20_click - want_click) < 1e-5, (amp, wrap20_click)
        res = cp.wrap_splice_discontinuity_metrics(x, SR, wraps, straight_ref=ref)
        assert res["pass"] is want_pass, (amp, res["max_abs_residual"])
        if amp > 0:
            worst = res["wraps"][4]
            assert abs(worst["residual"] - amp) < 1e-9, (amp, worst["residual"])
            assert worst["pass"] is False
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
        if idx == 0:
            assert abs(item["observed_transition"] - 0.071272) < 1e-6
            assert abs(item["observed_transition"]) < CRAFT5_THRESHOLD


def test_craft5_out_of_scope_controls_pass_exact_seam():
    wraps = craft5_wraps()
    clean = make_natural_retained_signal()
    ref = make_natural_retained_signal()
    c20 = 960_000
    for frame, amp in [(c20 + 25, 0.30), (c20 + 50, 0.30),
                       (c20 - 24, 0.30), (int(22.0 * SR) + 50, 0.30)]:
        x = inject_step(clean, frame, amp)
        res = cp.wrap_splice_discontinuity_metrics(x, SR, wraps, straight_ref=ref)
        assert res["pass"] is True, (frame, res["max_abs_residual"])
        assert res["max_abs_residual"] < 1e-12
        assert all(abs(w["residual"]) < 1e-12 for w in res["wraps"])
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

    x_edge = inject_step(clean, c - 24, 0.30)
    res_edge = cp.wrap_splice_discontinuity_metrics(x_edge, SR, wraps, straight_ref=ref)
    assert res_edge["pass"] is True
    assert res_edge["max_abs_residual"] < 1e-12
    assert cp.wrap_click_metrics(x_edge, SR, wraps)["max_click"] >= 0.30 - 1e-9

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

    ref_trans = [ref_mono[c] - ref_mono[c - 1] for c in WRAPS_FRAMES]
    ref_pairs = [(ref_mono[c - 1], ref_mono[c]) for c in WRAPS_FRAMES]
    res_t = cp.wrap_splice_discontinuity_metrics(
        clean, SR, wraps, reference_transitions=ref_trans)
    res_p = cp.wrap_splice_discontinuity_metrics(
        clean, SR, wraps, reference_pairs=ref_pairs)
    assert res_t["pass"] is True and res_t["max_abs_residual"] < 1e-12
    assert res_p["pass"] is True and res_p["max_abs_residual"] < 1e-12
    bad_step = inject_step(clean, c20, 0.30)
    res_zero = cp.wrap_splice_discontinuity_metrics(
        bad_step, SR, wraps, reference_transitions=[0.0] * len(wraps))
    assert res_zero["pass"] is False
    assert abs(res_zero["wraps"][4]["residual"] - 0.262418) < 1e-5


def test_craft5_float32_pcm_roundtrip_plus_008_is_caught():
    """Gate-scale +0.08 written to float32 PCM must still fail: float32
    quantisation can put the measured step a few 1e-9 below 0.08, so the
    detector's comparison guard must cover PCM roundoff, not just float64
    cancellation noise. A sub-threshold residual well below 0.08 still passes."""
    wraps = craft5_wraps()
    clean = make_natural_retained_signal()
    ref = make_natural_retained_signal()
    c = WRAPS_FRAMES[-1]
    n = clean.shape[0]
    stereo = np.column_stack([clean, clean]).astype(np.float32)
    bad = stereo.copy()
    bad[c:min(n, c + 480), :] += np.float32(0.08)
    # Simulate f32 WAV write/read exactly (no file needed).
    bad32 = bad.astype("<f4").astype(np.float32)
    mono_bad = (bad32[:, 0].astype(np.float64) + bad32[:, 1].astype(np.float64)) * 0.5
    res = cp.wrap_splice_discontinuity_metrics(mono_bad, SR, wraps, straight_ref=ref)
    assert res["pass"] is False, res["max_abs_residual"]
    assert abs(res["max_abs_residual"] - 0.08) < 1e-6, res["max_abs_residual"]
    # Just-below-threshold residual still passes (gate not meaningfully moved).
    near = clean.copy()
    near[c:min(n, c + 480)] += 0.079
    res_near = cp.wrap_splice_discontinuity_metrics(near, SR, wraps, straight_ref=ref)
    assert res_near["pass"] is True, res_near["max_abs_residual"]
    assert res_near["max_abs_residual"] < CRAFT5_THRESHOLD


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
    assert ca._wrap_splice_metrics(x, SR, wraps, seam_reference=ref)["pass"] is True
    assert ca._wrap_splice_metrics(x, SR, wraps, seam_reference=ref_trans)["pass"] is True
    assert ca._wrap_splice_metrics(
        x, SR, wraps, seam_reference={"reference_transitions": ref_trans})["pass"] is True


def test_craft5_corrupt_or_mismatched_reference_fails_closed():
    wraps = craft5_wraps()
    x = make_natural_retained_signal()
    ref = make_natural_retained_signal()
    ref_trans = [float(ref[c] - ref[c - 1]) for c in WRAPS_FRAMES]
    with tempfile.TemporaryDirectory() as td:
        p = Path(td)
        # Corrupt JSON -> loader None, detector fail closed.
        (p / "wrap_seam_reference.json").write_text("{not valid json", encoding="utf-8")
        assert ca._load_wrap_seam_reference(p, wraps, SR) is None
        bad = ca._wrap_splice_metrics(x, SR, wraps, out_dir=p)
        assert bad["pass"] is False
        assert bad["reference_available"] is False
        assert bad["inconclusive"] is True
        # Wrong count -> fail closed.
        (p / "wrap_seam_reference.json").write_text(
            json.dumps({"reference_transitions": ref_trans[:-1]}), encoding="utf-8")
        bad_len = ca._wrap_splice_metrics(x, SR, wraps, out_dir=p)
        assert bad_len["pass"] is False
        assert bad_len["reference_available"] is False
        assert any("reference_count_mismatch" in r for r in bad_len["reasons"])
        # Non-finite transition -> fail closed.
        (p / "wrap_seam_reference.json").write_text(
            json.dumps({"reference_transitions": [float("nan")] + ref_trans[1:]}),
            encoding="utf-8")
        bad_nan = ca._wrap_splice_metrics(x, SR, wraps, out_dir=p)
        assert bad_nan["pass"] is False
        assert bad_nan["reference_available"] is False
        assert any("invalid_reference_or_signal" in r for r in bad_nan["reasons"])
        # Missing straight_ref_wav with no transitions/pairs -> fail closed.
        (p / "wrap_seam_reference.json").write_text(
            json.dumps({"straight_ref_wav": "missing.wav"}), encoding="utf-8")
        assert ca._load_wrap_seam_reference(p, wraps, SR) is None
        # Valid wraps-entry schema loads and passes.
        items = [{"frame": WRAPS_FRAMES[i], "time_sec": round(wraps[i], 6),
                  "prev": float(ref[WRAPS_FRAMES[i] - 1]), "curr": float(ref[WRAPS_FRAMES[i]])}
                 for i in range(len(wraps))]
        (p / "wrap_seam_reference.json").write_text(
            json.dumps({"wraps": items}), encoding="utf-8")
        good = ca._wrap_splice_metrics(x, SR, wraps, out_dir=p)
        assert good["pass"] is True
        assert good["reference_available"] is True
        assert good["threshold"] == CRAFT5_THRESHOLD


# ---------------------------------------------------------------------------
# Independent seam reference generator helpers
# ---------------------------------------------------------------------------

def test_craft5_seam_samples_matches_renderer_rules():
    geom = {"loopStartFrame": 153600.0, "loopEndFrame": 345600.0}
    assert ca._craft5_seam_samples({"vc108Rack": {"decks": [{}]}}, geom, SR) == 240
    assert ca._craft5_seam_samples(
        {"vc108Rack": {"decks": [{"microCrossfadeMs": 8.0}]}}, geom, SR) == 384
    assert ca._craft5_seam_samples({"vc108Rack": {}}, geom, SR) == 240
    assert ca._craft5_seam_samples({}, geom, SR) == 576
    assert ca._craft5_seam_samples(
        {"fxParams": {"loop": {"enabled": True, "seamCrossfadeMs": 20.0}}}, geom, SR) == 960


def test_craft5_clean_loop_unrolled_source_analytic_seam():
    # Source = distinct stereo values per frame so every tap is identifiable.
    src = np.zeros((50, 2), dtype=np.float32)
    for i in range(50):
        src[i, 0] = float(i + 1)
        src[i, 1] = -float(i + 1)
    loop_start, loop_end, seam = 10, 20, 4
    out = cp.clean_loop_unrolled_source(src, loop_start, loop_end, None, seam, 40)
    assert out.shape == (40, 2)
    # Before the loop end: straight source.
    for p in range(0, loop_end):
        assert np.allclose(out[p], src[p]), p
    # p == loop_end: pos=0, pure tail (loopEnd + 0).
    assert np.allclose(out[20], src[20])
    # p=21..23: sin/cos micro-seam blend head(11..13) + tail(21..23).
    for k in range(1, seam):
        u = k / float(seam)
        w_in, w_tail = math.sin(u * math.pi / 2.0), math.cos(u * math.pi / 2.0)
        want = (src[loop_start + k] * w_in + src[loop_end + k] * w_tail)
        assert np.allclose(out[20 + k], want, atol=1e-6), (k, out[20 + k], want)
    # After the seam: pure loop head; next wrap at p=30 repeats pos=0 tail.
    for k in range(seam, 10):
        assert np.allclose(out[20 + k], src[loop_start + k]), k
    assert np.allclose(out[30], src[20])
    # Released tail after release_at maps loop_end + (p - trunc(release)).
    rel_out = cp.clean_loop_unrolled_source(src, loop_start, loop_end, 32.0, seam, 40)
    assert np.allclose(rel_out[32], src[20])
    assert np.allclose(rel_out[35], src[23])
    # Missing tail samples read as silence, never garbage (head remains).
    short = np.ones((16, 2), dtype=np.float32)
    out_short = cp.clean_loop_unrolled_source(short, 10, 15, None, 4, 20)
    assert np.all(out_short[15] == 1.0)
    # p=16: seamEff=min(4, 5//2)=2; tail index 16 is missing -> head*sin(pi/4).
    assert np.allclose(out_short[16], math.sin(math.pi / 4.0), atol=1e-6)
    # No-loop geometry passes the source through.
    straight = cp.clean_loop_unrolled_source(src, 0, 0, None, 0, 10)
    assert np.allclose(straight, src[:10])


def test_craft5_generator_fails_closed_and_clears_stale_reference():
    with tempfile.TemporaryDirectory() as td:
        p = Path(td)
        # Stale artifacts must be removed even if generation cannot proceed.
        (p / "wrap_seam_reference.json").write_text(json.dumps(
            {"reference_transitions": [0.0, 0.0, 0.0, 0.0, 0.0]}), encoding="utf-8")
        (p / "seam_reference.json").write_text("{}", encoding="utf-8")
        (p / "seam_reference.wav").write_bytes(b"stale")
        geom = craft5_geometry()
        plan = craft5_plan()
        script = {
            "sampleRateHz": SR,
            "outRegion": {"pcmPath": str(p / "missing.f32"), "startMs": 0, "endMs": 25000},
            "renderGeometry": {
                "out": {"regionStartSec": 0.0, "stopAtMixSec": 25.0,
                        "frameCount": 1250000, "loopStartFrame": 153600,
                        "loopEndFrame": 345600, "releaseAtFrame": 1305599.9999999995,
                        "knotFrames": geom["out"]["knotFrames"],
                        "knotPositions": geom["out"]["knotPositions"]},
                "inbound": {"stopAtMixSec": 25.0},
            },
            "vc108Rack": {"decks": [{}]},
            "fxParams": {},
        }
        (p / "geometry.json").write_text(json.dumps(geom), encoding="utf-8")
        (p / "plan.json").write_text(json.dumps(plan), encoding="utf-8")
        (p / "script.json").write_text(json.dumps(script), encoding="utf-8")
        (p / "transition.wav").write_bytes(b"placeholder")
        info = ca.generate_craft5_seam_reference(p, Path("/nonexistent/renderer"))
        assert info["generated"] is False
        assert info["reason"] == "missing_source_pcm"
        assert not (p / "wrap_seam_reference.json").exists()
        assert not (p / "seam_reference.json").exists()
        assert not (p / "seam_reference.wav").exists()
        assert ca._load_wrap_seam_reference(p, craft5_wraps(), SR) is None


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
