#!/usr/bin/env python3
"""Unit tests for tools/automix_scorecard.py (BitChord Mix vc103 Phase 3A)."""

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
from typing import Any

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
    dj_level: str | None = None,
    grid_conf: float | None = None,
    genre: str | None = None,
    musical_key: str | None = "8A",
    beatmatched: bool | None = None,
    is_last_resort: bool = False,
    out_energy: float | None = None,
    intro_energy: float | None = None,
    buildup_energy: float | None = None,
    entry_energy: float | None = None,
    entry_sec: float | None = None,
    intro_start_sec: float = 0.0,
    bar_ms: float = 2000.0,
    buildup_start_sec: float | None = None,
    max_entry_skip_sec: float | None = None,
    landed_on_buildup: bool | None = None,
    snare_roll: float | None = None,
    gate_fx: bool = False,
) -> dict[str, Path]:
    swap_sec = 0.5 * (o_start + o_end)
    plan = {
        "schema": 1,
        "planId": f"plan-{prefix}",
        "generation": 1,
        "outTrackId": "track-out",
        "inTrackId": "track-in",
        "djLevel": dj_level or ("FESTIVAL" if recipe_id.startswith("F") else "CLUB"),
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
    if gate_fx and "gate" not in fx_params:
        fx_params["gate"] = {"enabled": True, "deck": "OUT"}
    if snare_roll is not None:
        fx_params["includeSnareRoll"] = snare_roll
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

    # --- vc103 Phase 3A gate metadata -------------------------------------
    plan["isLastResort"] = is_last_resort
    meta["isLastResort"] = is_last_resort
    plan["barDurationMs"] = bar_ms
    meta["barMs"] = bar_ms
    meta["introStartSec"] = intro_start_sec
    if grid_conf is not None:
        plan["gridConfidence"] = grid_conf
        meta["gridConf"] = grid_conf
    if genre is not None:
        meta["genre"] = genre
    if musical_key is not None:
        meta["musicalKey"] = musical_key
        analysis_out["key"] = musical_key
    if beatmatched is not None:
        plan["beatmatched"] = beatmatched
        meta["beatmatched"] = beatmatched
        script["beatmatched"] = beatmatched
    if out_energy is not None:
        meta["outEnergy"] = out_energy
        meta["exitEnergy"] = out_energy
        analysis_out["exitEnergy"] = out_energy
    if intro_energy is not None:
        analysis_in["introEnergy"] = intro_energy
        meta["introEnergy"] = intro_energy
    if buildup_energy is not None:
        analysis_in["buildupEnergy"] = buildup_energy
        meta["buildupEnergy"] = buildup_energy
    if entry_energy is not None:
        meta["entryEnergy"] = entry_energy
        plan["entryEnergy"] = entry_energy
    if entry_sec is not None:
        plan["frozenEntryMs"] = int(round(entry_sec * 1000.0))
        meta["entrySec"] = entry_sec
    if buildup_start_sec is not None:
        meta["buildupStartSec"] = buildup_start_sec
    if max_entry_skip_sec is not None:
        meta["maxEntrySkipSec"] = max_entry_skip_sec
    if landed_on_buildup is not None:
        meta["landedOnBuildup"] = landed_on_buildup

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
        self.assertIn("BitChord Mix vc103 Automix Scorecard", md_out.read_text(encoding="utf-8"))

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
            ("unbeatmatched_f12_bpm", {"recipe_id": "F12", "bpm_out": 128.0, "bpm_in": 147.2}),  # 15% delta > 12%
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

        # Positive F12 (beatmatched, delta <= 12% with stretched knots) and F1
        # (with drops) must PASS. The 6.52% case reproduces the vc103 golden-run
        # false positive that the old 6% limit produced.
        for label, kwargs in [
            ("valid_f12", {"recipe_id": "F12", "bpm_out": 128.0, "bpm_in": 124.0}),
            ("valid_f12_6p52", {"recipe_id": "F12", "bpm_out": 128.0, "bpm_in": 136.3456}),
            ("valid_f12_near_12pct", {"recipe_id": "F12", "bpm_out": 128.0, "bpm_in": 143.35}),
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


    # --- vc103 Phase 3A gates -------------------------------------------------

    @staticmethod
    def _kick_train(shift_ms: float = 0.0, sr: int = SR, dur_sec: float = 8.0, beat_sec: float = 0.5) -> np.ndarray:
        """Synthesize a <150 Hz kick-on-every-beat deck clip, optionally delayed."""
        n = int(round(dur_sec * sr))
        mono = np.zeros(n, dtype=np.float64)
        for kick_t in np.arange(0.05, dur_sec - 0.15, beat_sec) + shift_ms / 1000.0:
            i0 = int(round(float(kick_t) * sr))
            length = min(int(0.30 * sr), n - i0)
            if length <= 0:
                continue
            idx = np.arange(length, dtype=np.float64)
            env = np.exp(-idx / (0.035 * sr))
            mono[i0 : i0 + length] += 0.55 * env * np.sin(2.0 * math.pi * 60.0 * idx / sr)
        peak = float(np.max(np.abs(mono))) or 1.0
        mono *= 0.85 / peak
        return np.stack([mono, mono], axis=1)

    def _write_vc103_pair(
        self,
        pdir: Path,
        prefix: str,
        stereo: np.ndarray,
        o_start: float,
        o_end: float,
        **opts: Any,
    ) -> Path:
        pdir.mkdir(parents=True, exist_ok=True)
        wav = pdir / f"{prefix}.wav"
        sc.write_wav_pcm16(wav, stereo, SR)
        defaults: dict[str, Any] = dict(recipe_id="C1", beatmatched=True)
        defaults.update(opts)
        _write_clean_metadata(pdir, prefix, o_start=o_start, o_end=o_end, **defaults)
        return wav

    def _run_suite(self, suite: Path, label: str) -> tuple[int, dict[str, Any], str]:
        json_out = self.root / f"{label}.json"
        code, _, stderr = self._run_cli([str(suite), "--json-out", str(json_out)])
        rep = json.loads(json_out.read_text(encoding="utf-8"))
        return code, rep, stderr

    def test_9_gate6_flags_gate_fx_and_positive_snare_roll(self) -> None:
        stereo, o_start, o_end = _make_clean_transition(pre_sec=1.0, overlap_sec=4.0, post_sec=1.0)
        cases = [
            ("gate_fx", {"gate_fx": True}, "gate_fx_enabled"),
            ("snare_roll", {"snare_roll": 1.0}, "snare_roll_positive"),
            ("loop_roll", {"extra_fx": {"loopRoll": {"enabled": True}}}, "loopRoll_enabled"),
        ]
        for label, kwargs, marker in cases:
            with self.subTest(case=label):
                case_dir = self.root / label
                case_dir.mkdir()
                wav = self._write_vc103_pair(case_dir, label, stereo, o_start, o_end, **kwargs)
                json_out = case_dir / "out.json"
                code, _, _ = self._run_cli(["--wav", str(wav), "--json-out", str(json_out)])
                rep = json.loads(json_out.read_text(encoding="utf-8"))
                self.assertEqual(1, code, label)
                self.assertFalse(rep["gates"]["contractHygiene"]["pass"], label)
                violations = rep["pairs"][0]["metrics"]["hygieneViolations"]
                self.assertTrue(any(marker in v for v in violations), f"{label}: {violations}")

        # Zero snare roll / no GATE FX must remain clean.
        case_dir = self.root / "gate_clean"
        wav = self._write_vc103_pair(case_dir, "gate_clean", stereo, o_start, o_end, snare_roll=0.0)
        code, _, _ = self._run_cli(["--wav", str(wav)])
        self.assertEqual(0, code)

    def test_10_gate7_anti_cowardice(self) -> None:
        stereo, o_start, o_end = _make_clean_transition(pre_sec=1.0, overlap_sec=4.0, post_sec=1.0)
        beatmatchable = dict(dj_level="CLUB", grid_conf=0.85, genre="HOUSE", beatmatched=True)

        def build(name: str, specs: list[dict[str, Any]]) -> Path:
            suite = self.root / name
            for i, spec in enumerate(specs):
                opts = dict(beatmatchable)
                opts.update(spec)
                self._write_vc103_pair(suite / f"p{i:02d}", f"p{i:02d}", stereo, o_start, o_end, **opts)
            return suite

        # Reject: S5 Simple Fade on a beatmatchable CLUB pair.
        code, rep, _ = self._run_suite(build("g7_s5", [{"recipe_id": "S5", "beatmatched": False}]), "g7_s5")
        g7 = rep["gates"]["antiCowardice"]
        self.assertEqual(1, code)
        self.assertFalse(g7["pass"])
        self.assertEqual(1, g7["s5Count"])

        # Reject: unbeatmatched C2 Filter Wash.
        code, rep, _ = self._run_suite(build("g7_c2", [{"recipe_id": "C2", "beatmatched": False}]), "g7_c2")
        g7 = rep["gates"]["antiCowardice"]
        self.assertEqual(1, code)
        self.assertFalse(g7["pass"])
        self.assertEqual(1, g7["unbeatmatchedC2Count"])

        # Reject: more than one last-resort exit.
        code, rep, _ = self._run_suite(
            build("g7_last", [{"is_last_resort": True}, {"is_last_resort": True}, {}]), "g7_last"
        )
        g7 = rep["gates"]["antiCowardice"]
        self.assertEqual(1, code)
        self.assertFalse(g7["pass"])
        self.assertEqual(2, g7["lastResortCount"])

        # Reject: < 90% beatmatched rate (1/10 = 10%).
        specs = [{}] + [{"beatmatched": False, "recipe_id": "C3"} for _ in range(9)]
        code, rep, _ = self._run_suite(build("g7_rate", specs), "g7_rate")
        g7 = rep["gates"]["antiCowardice"]
        self.assertEqual(1, code)
        self.assertFalse(g7["pass"])
        self.assertAlmostEqual(0.10, g7["beatmatchedRate"], places=3)

        # Pass: 10/10 beatmatched, no S5/C2, exactly one last-resort exit.
        specs = [{"is_last_resort": True}] + [{} for _ in range(9)]
        code, rep, _ = self._run_suite(build("g7_pass", specs), "g7_pass")
        g7 = rep["gates"]["antiCowardice"]
        self.assertEqual(0, code)
        self.assertTrue(g7["pass"])
        self.assertEqual(1.0, g7["beatmatchedRate"])
        self.assertEqual(0, g7["s5Count"])
        self.assertEqual(0, g7["unbeatmatchedC2Count"])
        self.assertEqual(1, g7["lastResortCount"])

    def test_11_gate8_mellow_intro_cliff(self) -> None:
        stereo, o_start, o_end = _make_clean_transition(pre_sec=1.0, overlap_sec=4.0, post_sec=1.0)
        base = dict(
            dj_level="CLUB", grid_conf=0.85, genre="HOUSE", beatmatched=True,
            out_energy=0.72, intro_energy=0.30, buildup_energy=0.75,
            intro_start_sec=0.0, bar_ms=2000.0, buildup_start_sec=8.0, max_entry_skip_sec=16.0,
        )

        def build(name: str, extras: list[dict[str, Any]]) -> Path:
            suite = self.root / name
            for i, extra in enumerate(extras):
                opts = dict(base)
                opts.update(extra)
                self._write_vc103_pair(suite / f"p{i}", f"p{i}", stereo, o_start, o_end, **opts)
            return suite

        # Reject: high-energy exit lands on the mellow intro (cliff).
        code, rep, _ = self._run_suite(
            build("g8_cliff", [{"entry_energy": 0.30, "entry_sec": 4.0}]), "g8_cliff"
        )
        g8 = rep["gates"]["antiMellowIntroCliff"]
        self.assertEqual(1, code)
        self.assertFalse(g8["pass"])
        self.assertEqual(1, g8["cliffCount"])
        self.assertTrue(rep["pairs"][0]["mellowIntroCliff"]["cliff"])

        # Pass: entry energy on the buildup/groove (>= 0.48).
        code, rep, _ = self._run_suite(
            build("g8_energy", [{"entry_energy": 0.62, "entry_sec": 4.0}]), "g8_energy"
        )
        g8 = rep["gates"]["antiMellowIntroCliff"]
        self.assertEqual(0, code)
        self.assertTrue(g8["pass"])
        self.assertEqual(1, g8["landedCount"])
        self.assertEqual(0, g8["cliffCount"])

        # Pass: entryMs skips past the mellow intro onto the buildup.
        code, rep, _ = self._run_suite(build("g8_skip", [{"entry_sec": 9.0}]), "g8_skip")
        g8 = rep["gates"]["antiMellowIntroCliff"]
        self.assertEqual(0, code)
        self.assertTrue(g8["pass"])
        self.assertEqual(1, g8["landedCount"])

    def test_phase_envelope_measures_attack_not_sustained_bass(self) -> None:
        time = np.arange(SR) / SR
        tone = np.sin(2 * np.pi * 75 * time) * (time >= 0.2)
        envelope = sc._phase_envelope(tone, SR, 150)
        attack = max(envelope[int(0.18 * SR):int(0.24 * SR)])
        sustain = max(envelope[int(0.26 * SR):int(0.32 * SR)])
        self.assertGreater(attack, 0)
        self.assertLess(sustain, attack * 0.1)

    def test_12_gate9_beat_phase_lock(self) -> None:
        kick_a = self._kick_train(0.0)
        kick_aligned = self._kick_train(0.0)
        kick_shifted = self._kick_train(25.0)

        aligned_lag = sc.compute_beat_phase_lag_ms(kick_a, SR, kick_aligned, SR, bpm=120)
        shifted_lag = sc.compute_beat_phase_lag_ms(kick_a, SR, kick_shifted, SR, bpm=120)
        self.assertIsNotNone(aligned_lag)
        self.assertIsNotNone(shifted_lag)
        self.assertLessEqual(abs(aligned_lag), 3.0)
        self.assertAlmostEqual(25.0, shifted_lag, delta=3.0)

        stereo, o_start, o_end = _make_clean_transition(pre_sec=1.0, overlap_sec=4.0, post_sec=1.0)

        def build(name: str, shifts: list[float]) -> Path:
            suite = self.root / name
            for i, shift in enumerate(shifts):
                pdir = suite / f"p{i}"
                self._write_vc103_pair(
                    pdir, f"p{i}", stereo, o_start, o_end,
                    recipe_id="C1", beatmatched=True, bpm_out=120.0, bpm_in=120.0,
                )
                sc.write_wav_pcm16(pdir / "deck_a_overlap.wav", kick_a, SR)
                sc.write_wav_pcm16(pdir / "deck_b_overlap.wav", self._kick_train(shift), SR)
            return suite

        # Two aligned beatmatched pairs -> median |lag| ~0 -> PASS.
        code, rep, _ = self._run_suite(build("g9_pass", [0.0, 0.0]), "g9_pass")
        g9 = rep["gates"]["beatPhaseLock"]
        self.assertEqual(0, code)
        self.assertTrue(g9["pass"])
        self.assertLessEqual(g9["medianAbsLagMs"], sc.BEAT_LAG_MAX_MS)
        for pair in rep["pairs"]:
            self.assertIn("beatLagMs", pair["metrics"])
            self.assertLessEqual(abs(pair["metrics"]["beatLagMs"]), 3.0)

        # One aligned + one 25 ms shifted -> median 12.5 ms > 12 -> FAIL.
        code, rep, _ = self._run_suite(build("g9_fail", [0.0, 25.0]), "g9_fail")
        g9 = rep["gates"]["beatPhaseLock"]
        self.assertEqual(1, code)
        self.assertFalse(g9["pass"])
        self.assertGreater(g9["medianAbsLagMs"], sc.BEAT_LAG_MAX_MS)
        lags = [pair["metrics"]["beatLagMs"] for pair in rep["pairs"]]
        self.assertLessEqual(abs(min(lags, key=abs)), 3.0)
        self.assertAlmostEqual(25.0, max(lags, key=abs), delta=3.0)

    def test_13_report_exposes_all_vc103_stop_rule_columns(self) -> None:
        stereo, o_start, o_end = _make_clean_transition(pre_sec=1.0, overlap_sec=4.0, post_sec=1.0)
        case_dir = self.root / "columns"
        wav = self._write_vc103_pair(
            case_dir, "columns", stereo, o_start, o_end,
            dj_level="FESTIVAL", grid_conf=0.9, genre="EDM", musical_key="5A",
            beatmatched=True, is_last_resort=False, out_energy=0.71,
            intro_energy=0.30, buildup_energy=0.74, entry_energy=0.66,
            entry_sec=9.0, buildup_start_sec=8.0,
        )
        json_out = case_dir / "out.json"
        md_out = case_dir / "out.md"
        code, _, _ = self._run_cli(["--wav", str(wav), "--json-out", str(json_out), "--markdown-out", str(md_out)])
        self.assertEqual(0, code)
        rep = json.loads(json_out.read_text(encoding="utf-8"))
        metrics = rep["pairs"][0]["metrics"]
        for key in (
            "mode", "deltaBpmPct", "musicalKey", "beatmatched", "lastResort",
            "entrySec", "outEnergy", "inEnergy", "beatLagMs",
            "truePeakDb", "stepClickCount", "subSurgeDb", "exitRatio",
        ):
            self.assertIn(key, metrics, key)
        md = md_out.read_text(encoding="utf-8")
        for column in (
            "Pair", "Mode", "ΔBPM", "Key", "Recipe", "Beatmatched?", "LastResort?",
            "ExitRatio", "EntrySec", "OutEnergy->InEnergy", "BeatLagMs",
            "TruePeak", "Clicks", "SubSurge",
        ):
            self.assertIn(column, md, column)


if __name__ == "__main__":
    unittest.main()
