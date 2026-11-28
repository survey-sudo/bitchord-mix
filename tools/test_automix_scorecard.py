#!/usr/bin/env python3
"""Unit tests for tools/automix_scorecard.py (BitChord Mix vc102 PR-7)."""

from __future__ import annotations

import io
import json
import math
import sys
import tempfile
import unittest
import zipfile
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

import numpy as np
from scipy import signal

sys.path.insert(0, str(Path(__file__).resolve().parent))
import automix_scorecard as sc  # noqa: E402

SR = 48_000


def _make_clean_transition(
    *,
    sr: int = SR,
    pre_sec: float = 5.0,
    overlap_sec: float = 8.0,
    post_sec: float = 5.0,
    bass_amp: float = 0.25,
    mid_amp: float = 0.12,
    dual_inphase_bass: bool = False,
    mid_dip_db: float = 0.0,
    include_hats_and_snares: bool = True,
) -> tuple[np.ndarray, float, float]:
    """Synthesize a clean equal-power DJ transition with optional bass clash / loudness dip."""
    total_sec = pre_sec + overlap_sec + post_sec
    n = int(round(total_sec * sr))
    t = np.arange(n, dtype=np.float64) / sr
    o_start = pre_sec
    o_end = pre_sec + overlap_sec
    swap_t = o_start + overlap_sec * 0.5

    # Track A and Track B low-end (60 Hz) and mid-range (440 Hz / 554.37 Hz)
    bass_a = bass_amp * np.sin(2.0 * math.pi * 60.0 * t)
    bass_b = bass_amp * np.sin(2.0 * math.pi * 60.0 * t)
    mid_a = mid_amp * np.sin(2.0 * math.pi * 440.0 * t)
    mid_b = mid_amp * np.sin(2.0 * math.pi * 554.37 * t)

    # Equal-power mid crossfade across [o_start, o_end]
    u = np.clip((t - o_start) / overlap_sec, 0.0, 1.0)
    g_a = np.cos(0.5 * math.pi * u)
    g_b = np.sin(0.5 * math.pi * u)

    if dual_inphase_bass:
        # Unswapped: both decks keep full 60 Hz bass through the overlap -> +6 dB surge
        bg_a = np.where(t <= o_end, 1.0, 0.0)
        bg_b = np.where(t >= o_start, 1.0, 0.0)
    else:
        # Proper DJ bass swap across 250 ms centered at swap_t
        swap_w = 0.125
        su = np.clip((t - (swap_t - swap_w)) / (2.0 * swap_w), 0.0, 1.0)
        bg_a = np.cos(0.5 * math.pi * su)
        bg_b = np.sin(0.5 * math.pi * su)

    mono = bg_a * bass_a + bg_b * bass_b + g_a * mid_a + g_b * mid_b

    if include_hats_and_snares:
        rng = np.random.default_rng(42)
        hat_sos = signal.butter(4, 8000.0 / (sr / 2.0), btype="highpass", output="sos")
        hat_noise = signal.sosfilt(hat_sos, rng.standard_normal(n))
        hat_noise /= float(np.max(np.abs(hat_noise))) + 1e-9
        for ht in np.arange(0.25, total_sec - 0.1, 0.25):
            i0 = int(round(ht * sr))
            seg_n = min(int(0.025 * sr), n - i0)
            env = np.minimum(np.arange(seg_n) / (0.0008 * sr), 1.0) * np.exp(-np.arange(seg_n) / (0.006 * sr))
            mono[i0 : i0 + seg_n] += 0.18 * env * hat_noise[i0 : i0 + seg_n]

        sn_noise = rng.standard_normal(n)
        for st in np.arange(0.5, total_sec - 0.1, 1.0):
            i0 = int(round(st * sr))
            seg_n = min(int(0.08 * sr), n - i0)
            env = np.minimum(np.arange(seg_n) / (0.0005 * sr), 1.0) * np.exp(-np.arange(seg_n) / (0.020 * sr))
            mono[i0 : i0 + seg_n] += 0.22 * env * sn_noise[i0 : i0 + seg_n]

    if mid_dip_db != 0.0:
        # Smooth Gaussian dip/spike centered at swap_t across the overlap
        gain_mod = 10.0 ** ((mid_dip_db * np.exp(-0.5 * ((t - swap_t) / 2.2) ** 2)) / 20.0)
        mono = mono * gain_mod

    # Normalize safely below -0.90 dBTP unless clipping intentionally tested
    peak = float(np.max(np.abs(mono)))
    if peak > 0.70 and mid_dip_db <= 0.0 and not dual_inphase_bass:
        mono = mono * (0.65 / peak)

    stereo = np.stack([mono, mono], axis=1)
    return stereo, o_start, o_end


def _write_clean_metadata(
    root: Path,
    prefix: str,
    *,
    o_start: float,
    o_end: float,
    recipe_id: str = "C1",
    frozen_exit_ms: int = 160_000,
    audible_end_ms: int = 200_000,
    bpm_out: float = 128.0,
    bpm_in: float = 128.0,
    roll_enabled: bool = False,
    gate_stutter: bool = False,
    drop_window_ms: dict | None = None,
    drops: list | None = None,
    inbound_rate: float | None = None,
    extra_fx: dict | None = None,
    flat: bool = True,
) -> dict[str, Path]:
    swap_sec = 0.5 * (o_start + o_end)
    plan = {
        "schema": 1,
        "planId": f"plan-{prefix}",
        "generation": 1,
        "outTrackId": "track-out",
        "inTrackId": "track-in",
        "djLevel": "FESTIVAL" if recipe_id.startswith("F") else "CLUB",
        "geometry": "STRAIGHT",
        "frozenExitMs": frozen_exit_ms,
        "frozenEntryMs": 16_000,
        "swapDownbeatMs": frozen_exit_ms + int(round((swap_sec - o_start) * 1000)),
        "overlapDurationMs": int(round((o_end - o_start) * 1000)),
        "barDurationMs": 2000,
        "recipeId": recipe_id,
        "recipeName": recipe_id,
    }
    rate = inbound_rate if inbound_rate is not None else (bpm_out / bpm_in if bpm_in > 0 else 1.0)
    fx_params: dict = {}
    if roll_enabled:
        fx_params["roll"] = {"enabled": True, "deck": "OUT"}
    if gate_stutter:
        fx_params["gate"] = {"enabled": True, "deck": "OUT", "isStutter": True}
    if extra_fx:
        fx_params.update(extra_fx)

    script = {
        "schema": 1,
        "planId": f"plan-{prefix}",
        "generation": 1,
        "sampleRateHz": SR,
        "recipeId": recipe_id,
        "outRegion": {"deck": "OUT", "trackId": "track-out", "startMs": 0, "endMs": audible_end_ms},
        "inRegion": {"deck": "IN", "trackId": "track-in", "startMs": 0, "endMs": audible_end_ms},
        "fxParams": fx_params,
        "dropWindowMs": drop_window_ms,
        "renderGeometry": {
            "incomingStartMixSec": o_start,
            "handoverMixSec": o_end,
            "incomingStartTrackSec": 16.0,
            "handoverTrackSec": 16.0 + (o_end - o_start) * rate,
            "highQuality": True,
            "out": {
                "regionStartSec": 0.0,
                "frameCount": int(round((o_end + 5.0) * SR)),
                "loopStartFrame": 0,
                "loopEndFrame": 0,
                "releaseAtFrame": None,
                "knotFrames": [0.0, (o_end + 5.0) * SR],
                "knotPositions": [0.0, (o_end + 5.0) * SR],
                "runOn": False,
                "stopAtMixSec": o_end + 0.2,
                "prerollSec": 0.0,
                "levelGain": 1.0,
                "fadeOutTrackSec": None,
            },
            "inbound": {
                "regionStartSec": 0.0,
                "frameCount": int(round((o_end + 5.0) * SR)),
                "loopStartFrame": 0,
                "loopEndFrame": 0,
                "releaseAtFrame": None,
                "knotFrames": [o_start * SR, (o_end + 5.0) * SR],
                "knotPositions": [16.0 * SR, (16.0 + (o_end + 5.0 - o_start) * rate) * SR],
                "runOn": True,
                "stopAtMixSec": o_end + 5.0,
                "prerollSec": 0.0,
                "levelGain": 1.0,
                "fadeOutTrackSec": None,
            },
        },
    }
    analysis_out = {
        "schema": 3,
        "trackId": "track-out",
        "durationMs": audible_end_ms + 4000,
        "audibleEndMs": audible_end_ms,
        "bpm": bpm_out,
        "analysisLevel": "FULL",
        "beatsMs": [0, 500, 1000],
    }
    analysis_in = {
        "schema": 3,
        "trackId": "track-in",
        "durationMs": 200_000,
        "audibleEndMs": 196_000,
        "bpm": bpm_in,
        "analysisLevel": "FULL",
        "beatsMs": [0, 500, 1000],
        "structure": {
            "drops": drops if drops is not None else [{"timeMs": 64_000, "barIndex": 32, "strength": 1.0}],
        },
    }
    meta = {
        "recipeId": recipe_id,
        "transitionStartSec": o_start,
        "transitionEndSec": o_end,
        "swapSec": swap_sec,
        "bpmOut": bpm_out,
        "bpmIn": bpm_in,
    }

    if flat:
        paths = {
            "plan": root / f"{prefix}.plan.json",
            "script": root / f"{prefix}.script.json",
            "analysis_out": root / f"{prefix}.analysis_out.json",
            "analysis_in": root / f"{prefix}.analysis_in.json",
            "meta": root / f"{prefix}.meta.json",
        }
    else:
        paths = {
            "plan": root / "plan.json",
            "script": root / "script.json",
            "analysis_out": root / "analysis_out.json",
            "analysis_in": root / "analysis_in.json",
            "meta": root / "meta.json",
        }

    paths["plan"].write_text(json.dumps(plan, indent=2), encoding="utf-8")
    paths["script"].write_text(json.dumps(script, indent=2), encoding="utf-8")
    paths["analysis_out"].write_text(json.dumps(analysis_out, indent=2), encoding="utf-8")
    paths["analysis_in"].write_text(json.dumps(analysis_in, indent=2), encoding="utf-8")
    paths["meta"].write_text(json.dumps(meta, indent=2), encoding="utf-8")
    return paths


class AutomixScorecardTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def _run_cli(self, argv: list[str]) -> tuple[int, str, str]:
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = sc.main(argv)
        return code, out.getvalue(), err.getvalue()

    def test_1_clean_transition_passes_all_six_gates(self) -> None:
        stereo, o_start, o_end = _make_clean_transition()
        wav_path = self.root / "pair01_C1.wav"
        sc.write_wav_pcm16(wav_path, stereo, SR)
        _write_clean_metadata(self.root, "pair01_C1", o_start=o_start, o_end=o_end)

        json_out = self.root / "scorecard.json"
        md_out = self.root / "scorecard.md"
        code, stdout, stderr = self._run_cli(
            [str(self.root), "--json-out", str(json_out), "--markdown-out", str(md_out)]
        )
        self.assertEqual(0, code, f"stderr={stderr}\nstdout={stdout}")
        report = json.loads(json_out.read_text(encoding="utf-8"))
        self.assertTrue(report["passOverall"])
        for gate_name in ("truePeak", "stepClicks", "lufsStability", "subBassClash", "songArc", "contractHygiene"):
            self.assertTrue(report["gates"][gate_name]["pass"], gate_name)
        self.assertEqual(0, report["gates"]["stepClicks"]["totalClicks"])
        self.assertLess(report["gates"]["truePeak"]["worstDbtp"], -0.90)
        self.assertLess(report["gates"]["lufsStability"]["maxStdLu"], 1.8)
        self.assertLess(report["gates"]["subBassClash"]["maxSurgeDb"], 2.5)
        self.assertGreaterEqual(report["gates"]["songArc"]["medianExitRatio"], 0.72)
        self.assertGreaterEqual(report["gates"]["songArc"]["minExitRatio"], 0.62)
        self.assertIn("BitChord Mix vc102 Automix Scorecard", md_out.read_text(encoding="utf-8"))

    def test_2_clipped_and_intersample_peak_fail_gate_1(self) -> None:
        # 1) Direct peak above -0.90 dBTP (e.g. 0.94 -> -0.54 dBTP)
        stereo, o_start, o_end = _make_clean_transition()
        clipped = stereo * (0.95 / float(np.max(np.abs(stereo))))
        wav_direct = self.root / "clipped.wav"
        sc.write_wav_pcm16(wav_direct, clipped, SR)
        _write_clean_metadata(self.root, "clipped", o_start=o_start, o_end=o_end)

        code, _, _ = self._run_cli(["--wav", str(wav_direct)])
        self.assertEqual(1, code)

        # 2) Intersample peak test: sr/4 (12 kHz) cosine shifted by pi/4 has sample peaks at 0.93 * cos(pi/4) = 0.658 (-3.6 dBFS),
        #    while true continuous/8x peak reaches ~0.93 (-0.63 dBTP > -0.90 dBTP).
        n = SR * 2
        t = np.arange(n, dtype=np.float64) / SR
        isp = 0.93 * np.sin(2.0 * math.pi * (SR / 4.0) * t + math.pi / 4.0)
        self.assertLess(float(np.max(np.abs(isp))), 0.70)
        tp = sc.compute_true_peak_dbtp(np.stack([isp, isp], axis=1))
        self.assertGreater(tp, -0.90)

        wav_isp = self.root / "isp.wav"
        sc.write_wav_pcm16(wav_isp, np.stack([isp, isp], axis=1), SR)
        json_out = self.root / "isp.json"
        code_isp, _, _ = self._run_cli(["--wav", str(wav_isp), "--json-out", str(json_out)])
        self.assertEqual(1, code_isp)
        rep = json.loads(json_out.read_text(encoding="utf-8"))
        self.assertFalse(rep["gates"]["truePeak"]["pass"])

    def test_3_step_click_fails_gate_2_while_hats_and_snares_pass(self) -> None:
        # Clean audio WITH hi-hats and snares must have 0 clicks
        stereo_clean, o_start, o_end = _make_clean_transition(include_hats_and_snares=True)
        clean_res = sc.detect_step_clicks(
            stereo_clean, SR, seam_times_sec=[o_start + 4.0], window_start_sec=o_start, window_end_sec=o_end
        )
        self.assertEqual(0, clean_res["count"], f"False clicks on clean hi-hat/snare mix: {clean_res}")

        # Inject a 0.25 step click at a 64-sample block seam inside the overlap
        stereo_click = stereo_clean.copy()
        seam_sample = int(round((o_start + 2.0) * SR))
        seam_sample = (seam_sample // 64) * 64
        stereo_click[seam_sample:, :] += 0.25
        # Keep below true peak limit so ONLY Gate 2 fails
        stereo_click = np.clip(stereo_click, -0.85, 0.85)

        wav_click = self.root / "click_pair.wav"
        sc.write_wav_pcm16(wav_click, stereo_click, SR)
        _write_clean_metadata(self.root, "click_pair", o_start=o_start, o_end=o_end)
        json_out = self.root / "click.json"
        code, _, _ = self._run_cli(["--wav", str(wav_click), "--json-out", str(json_out)])
        self.assertEqual(1, code)
        rep = json.loads(json_out.read_text(encoding="utf-8"))
        self.assertFalse(rep["gates"]["stepClicks"]["pass"])
        self.assertGreaterEqual(rep["gates"]["stepClicks"]["totalClicks"], 1)
        self.assertTrue(rep["pairs"][0]["metrics"]["clicks"][0]["nearBlockSeam"])

    def test_4_mid_crossfade_loudness_dip_or_spike_fails_gate_3(self) -> None:
        for dip_db in (-6.0, 6.0):
            with self.subTest(dip_db=dip_db):
                stereo, o_start, o_end = _make_clean_transition(mid_dip_db=dip_db)
                stereo = stereo * (0.75 / max(float(np.max(np.abs(stereo))), 1e-6))
                wav = self.root / f"lufs_{int(dip_db)}.wav"
                sc.write_wav_pcm16(wav, stereo, SR)
                _write_clean_metadata(self.root, wav.stem, o_start=o_start, o_end=o_end)
                json_out = self.root / f"lufs_{int(dip_db)}.json"
                code, _, _ = self._run_cli(["--wav", str(wav), "--json-out", str(json_out)])
                self.assertEqual(1, code)
                rep = json.loads(json_out.read_text(encoding="utf-8"))
                self.assertFalse(rep["gates"]["lufsStability"]["pass"])
                self.assertGreaterEqual(rep["gates"]["lufsStability"]["maxStdLu"], 1.8)

    def test_5_dual_unswapped_sub_bass_fails_gate_4_while_swapped_passes(self) -> None:
        # Unswapped in-phase 60 Hz dual bass -> +6 dB surge -> FAIL Gate 4
        stereo_clash, o_start, o_end = _make_clean_transition(
            bass_amp=0.22, mid_amp=0.05, dual_inphase_bass=True, include_hats_and_snares=False
        )
        wav_clash = self.root / "sub_clash.wav"
        sc.write_wav_pcm16(wav_clash, stereo_clash, SR)
        _write_clean_metadata(self.root, "sub_clash", o_start=o_start, o_end=o_end)
        json_out = self.root / "sub_clash.json"
        code, _, _ = self._run_cli(["--wav", str(wav_clash), "--json-out", str(json_out)])
        self.assertEqual(1, code)
        rep = json.loads(json_out.read_text(encoding="utf-8"))
        self.assertFalse(rep["gates"]["subBassClash"]["pass"])
        self.assertGreater(rep["gates"]["subBassClash"]["maxSurgeDb"], 4.0)

        # Swapped bass with explicit solo_out.wav / solo_in.wav -> PASS Gate 4
        stereo_ok, o_start, o_end = _make_clean_transition(
            bass_amp=0.22, mid_amp=0.05, dual_inphase_bass=False, include_hats_and_snares=False
        )
        wav_ok = self.root / "sub_ok.wav"
        solo_a = self.root / "sub_ok.solo_out.wav"
        solo_b = self.root / "sub_ok.solo_in.wav"
        sc.write_wav_pcm16(wav_ok, stereo_ok, SR)
        sc.write_wav_pcm16(solo_a, stereo_ok[: int(o_start * SR)], SR)
        sc.write_wav_pcm16(solo_b, stereo_ok[int(o_end * SR) :], SR)
        _write_clean_metadata(self.root, "sub_ok", o_start=o_start, o_end=o_end)
        json_ok = self.root / "sub_ok.json"
        code_ok, _, _ = self._run_cli(["--wav", str(wav_ok), "--json-out", str(json_ok)])
        self.assertEqual(0, code_ok)
        rep_ok = json.loads(json_ok.read_text(encoding="utf-8"))
        self.assertTrue(rep_ok["gates"]["subBassClash"]["pass"])
        self.assertLess(rep_ok["gates"]["subBassClash"]["maxSurgeDb"], 2.5)

    def test_6_early_exit_fails_gate_5(self) -> None:
        stereo, o_start, o_end = _make_clean_transition()
        wav = self.root / "early_exit.wav"
        sc.write_wav_pcm16(wav, stereo, SR)
        _write_clean_metadata(
            self.root, "early_exit", o_start=o_start, o_end=o_end,
            frozen_exit_ms=102_000, audible_end_ms=200_000,
        )
        json_out = self.root / "arc.json"
        code, _, _ = self._run_cli(["--wav", str(wav), "--json-out", str(json_out)])
        self.assertEqual(1, code)
        rep = json.loads(json_out.read_text(encoding="utf-8"))
        self.assertFalse(rep["gates"]["songArc"]["pass"])
        self.assertAlmostEqual(0.51, rep["gates"]["songArc"]["minExitRatio"], places=3)

    def test_7_contract_hygiene_violations_fail_gate_6(self) -> None:
        stereo, o_start, o_end = _make_clean_transition()
        cases = [
            ("roll_enabled", {"roll_enabled": True}),
            ("gate_stutter", {"gate_stutter": True}),
            ("unbeatmatched_f12_bpm", {"recipe_id": "F12", "bpm_out": 128.0, "bpm_in": 138.88}),  # 8.5% delta
            ("unbeatmatched_f12_native_knots", {"recipe_id": "F12", "bpm_out": 128.0, "bpm_in": 124.0, "inbound_rate": 1.0}),
            ("drop_free_f1", {"recipe_id": "F1", "drops": [], "drop_window_ms": None}),
            ("forbidden_brake", {"extra_fx": {"brake": {"enabled": True, "deck": "OUT"}}}),
            ("forbidden_f2", {"recipe_id": "F2"}),
        ]
        for label, kwargs in cases:
            with self.subTest(case=label):
                case_dir = self.root / label
                case_dir.mkdir()
                wav = case_dir / f"{label}.wav"
                sc.write_wav_pcm16(wav, stereo, SR)
                _write_clean_metadata(case_dir, label, o_start=o_start, o_end=o_end, **kwargs)
                json_out = case_dir / "out.json"
                code, _, _ = self._run_cli(["--wav", str(wav), "--json-out", str(json_out)])
                self.assertEqual(1, code, label)
                rep = json.loads(json_out.read_text(encoding="utf-8"))
                self.assertFalse(rep["gates"]["contractHygiene"]["pass"], label)
                self.assertGreaterEqual(rep["gates"]["contractHygiene"]["totalViolations"], 1, label)

        # Positive F12 (<= 6% with beatmatched knots) and F1 (with drops) must PASS
        for label, kwargs in [
            ("valid_f12", {"recipe_id": "F12", "bpm_out": 128.0, "bpm_in": 124.0}),
            ("valid_f1", {"recipe_id": "F1", "drops": [{"timeMs": 64_000, "barIndex": 32, "strength": 1.0}]}),
        ]:
            with self.subTest(case=label):
                case_dir = self.root / label
                case_dir.mkdir()
                wav = case_dir / f"{label}.wav"
                sc.write_wav_pcm16(wav, stereo, SR)
                _write_clean_metadata(case_dir, label, o_start=o_start, o_end=o_end, **kwargs)
                code, _, _ = self._run_cli(["--wav", str(wav)])
                self.assertEqual(0, code, label)

    def test_8_directory_subdir_bundle_zip_and_cli_outputs(self) -> None:
        stereo, o_start, o_end = _make_clean_transition()

        # Subdirectory layout with 2 pairs (one 0.65 exitRatio >= 0.62, one 0.85 -> median 0.75 >= 0.72)
        suite_dir = self.root / "suite"
        for name, exit_ms in (("pair_a", 130_000), ("pair_b", 170_000)):
            pdir = suite_dir / name
            pdir.mkdir(parents=True)
            sc.write_wav_pcm16(pdir / f"{name}.wav", stereo, SR)
            _write_clean_metadata(
                pdir, name, o_start=o_start, o_end=o_end,
                frozen_exit_ms=exit_ms, audible_end_ms=200_000, flat=False,
            )

        json_out = self.root / "suite.json"
        md_out = self.root / "suite.md"
        code, stdout, stderr = self._run_cli(
            [str(suite_dir), "--json-out", str(json_out), "--markdown-out", str(md_out)]
        )
        self.assertEqual(0, code, f"stderr={stderr}\nstdout={stdout}")
        rep = json.loads(json_out.read_text(encoding="utf-8"))
        self.assertEqual(2, rep["pairCount"])
        self.assertAlmostEqual(0.75, rep["gates"]["songArc"]["medianExitRatio"], places=3)
        self.assertAlmostEqual(0.65, rep["gates"]["songArc"]["minExitRatio"], places=3)
        md_text = md_out.read_text(encoding="utf-8")
        self.assertIn("pair_a", md_text)
        self.assertIn("pair_b", md_text)

        # Extracted djmix-reports bundle layout (mix_capture.wav + plan/script/analyses) and zip archive
        bundle_dir = self.root / "extracted_report"
        bundle_dir.mkdir()
        sc.write_wav_pcm16(bundle_dir / "mix_capture.wav", stereo, SR)
        _write_clean_metadata(bundle_dir, "mix_capture", o_start=o_start, o_end=o_end, flat=False)

        code_dir, _, _ = self._run_cli([str(bundle_dir)])
        self.assertEqual(0, code_dir)

        zip_path = self.root / "report.zip"
        with zipfile.ZipFile(zip_path, "w") as zf:
            for item in bundle_dir.iterdir():
                zf.write(item, arcname=item.name)
        code_zip, _, _ = self._run_cli([str(zip_path)])
        self.assertEqual(0, code_zip)


if __name__ == "__main__":
    unittest.main()
