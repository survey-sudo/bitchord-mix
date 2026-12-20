#!/usr/bin/env python3
"""Unit tests and mandatory negative controls for verify_pcm_independent.py.

Runs under standard Python 3 (stdlib only, zero third-party packages required).
"""

from __future__ import annotations

import math
import struct
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import verify_pcm_independent as vpi  # noqa: E402

SAMPLE_RATE = 24000
TWO_PI = 2.0 * math.pi
HALF_PI = 0.5 * math.pi


def _write_wav_pcm16(path: Path, left: list[float], right: list[float], sr: int = SAMPLE_RATE) -> None:
    n = min(len(left), len(right))
    frames = bytearray(n * 4)
    for i in range(n):
        l_val = max(-32768, min(32767, int(round(left[i] * 32767.0))))
        r_val = max(-32768, min(32767, int(round(right[i] * 32767.0))))
        struct.pack_into("<hh", frames, i * 4, l_val, r_val)
    data_size = len(frames)
    header = struct.pack(
        "<4sI4s4sIHHIIHH4sI",
        b"RIFF",
        36 + data_size,
        b"WAVE",
        b"fmt ",
        16,
        1,  # PCM
        2,  # stereo
        sr,
        sr * 4,
        4,
        16,
        b"data",
        data_size,
    )
    path.write_bytes(header + frames)


def _write_wav_float32(path: Path, left: list[float], right: list[float], sr: int = SAMPLE_RATE) -> None:
    n = min(len(left), len(right))
    frames = bytearray(n * 8)
    for i in range(n):
        struct.pack_into("<ff", frames, i * 8, float(left[i]), float(right[i]))
    data_size = len(frames)
    header = struct.pack(
        "<4sI4s4sIHHIIHH4sI",
        b"RIFF",
        36 + data_size,
        b"WAVE",
        b"fmt ",
        16,
        3,  # IEEE float
        2,  # stereo
        sr,
        sr * 8,
        8,
        32,
        b"data",
        data_size,
    )
    path.write_bytes(header + frames)


def _synth_track(
    duration_sec: float,
    base_hz: float,
    chord_hz: float,
    bpm: float,
    phase: float,
    sr: int = SAMPLE_RATE,
    amp: float = 0.50,
) -> tuple[list[float], list[float]]:
    """Distinct rhythmic + harmonic stereo synthetic track with low autocorrelation sidelobes."""
    n = int(round(duration_sec * sr))
    left = [0.0] * n
    right = [0.0] * n
    beat_sec = 60.0 / bpm
    for i in range(n):
        t = i / sr
        beat_phase = t % beat_sec
        kick_env = math.exp(-beat_phase * 14.0)
        kick_freq = 50.0 + 70.0 * math.exp(-beat_phase * 25.0)
        kick = 0.35 * kick_env * math.sin(TWO_PI * kick_freq * beat_phase + phase)
        bass = 0.25 * math.sin(TWO_PI * base_hz * t + phase)
        # Slowly frequency-modulated lead tone breaks periodicity so cross-correlation peaks uniquely at 0 lag.
        fm = 0.18 * math.sin(TWO_PI * chord_hz * t + 3.2 * math.sin(TWO_PI * 0.73 * t + phase))
        hi = 0.12 * math.sin(TWO_PI * (chord_hz * 1.498) * t + 2.1 * math.sin(TWO_PI * 1.17 * t + phase))
        left[i] = amp * (kick + bass + fm + hi)
        right[i] = amp * (kick + bass + 0.92 * fm - 0.85 * hi)
    return left, right


def _render_equal_power(
    out_sig: tuple[list[float], list[float]],
    in_sig: tuple[list[float], list[float]],
    out_start_sec: float,
    in_start_sec: float,
    overlap_sec: float,
    post_sec: float = 1.0,
    sr: int = SAMPLE_RATE,
    mute_b: bool = False,
    stick_a: bool = False,
    shift_ms: float = 0.0,
    gain_scale: float = 1.0,
    hard_clip: bool = False,
) -> tuple[list[float], list[float]]:
    out_l, out_r = out_sig
    in_l, in_r = in_sig
    total_frames = int(round((overlap_sec + post_sec) * sr))
    ov_frames = int(round(overlap_sec * sr))
    out_s0 = int(round((out_start_sec + shift_ms / 1000.0) * sr))
    in_s0 = int(round((in_start_sec + shift_ms / 1000.0) * sr))
    tr_l = [0.0] * total_frames
    tr_r = [0.0] * total_frames
    for i in range(total_frames):
        oi = out_s0 + i
        ii = in_s0 + i
        al = out_l[oi] if 0 <= oi < len(out_l) else 0.0
        ar = out_r[oi] if 0 <= oi < len(out_r) else 0.0
        bl = in_l[ii] if 0 <= ii < len(in_l) else 0.0
        br = in_r[ii] if 0 <= ii < len(in_r) else 0.0
        if i < ov_frames:
            u = i / float(max(1, ov_frames - 1))
            ga = 1.0 if stick_a else math.cos(u * HALF_PI)
            gb = 0.0 if (mute_b or stick_a) else math.sin(u * HALF_PI)
        else:
            ga = 1.0 if stick_a else 0.0
            gb = 0.0 if (mute_b or stick_a) else 1.0
        vl = (ga * al + gb * bl) * gain_scale
        vr = (ga * ar + gb * br) * gain_scale
        if hard_clip:
            vl = max(-1.0, min(1.0, vl))
            vr = max(-1.0, min(1.0, vr))
        tr_l[i] = vl
        tr_r[i] = vr
    return tr_l, tr_r


class VerifyPcmIndependentTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory(prefix="verify_pcm_ind_")
        self.dir = Path(self._tmp.name)
        self.out_sig = _synth_track(duration_sec=8.0, base_hz=82.4, chord_hz=261.6, bpm=120.0, phase=0.1)
        self.in_sig = _synth_track(duration_sec=8.0, base_hz=110.0, chord_hz=392.0, bpm=128.0, phase=1.3)
        self.out_wav = self.dir / "out.wav"
        self.in_wav = self.dir / "in.wav"
        _write_wav_pcm16(self.out_wav, *self.out_sig)
        _write_wav_pcm16(self.in_wav, *self.in_sig)

        self.out_start_sec = 2.0
        self.in_start_sec = 1.0
        self.overlap_sec = 4.0
        self.post_sec = 1.0
        ov_frames = int(round(self.overlap_sec * SAMPLE_RATE))
        self.plan = {
            "planId": "plan-test-S2",
            "generation": 12,
            "frozenExitMs": int(round(self.out_start_sec * 1000)),
            "frozenEntryMs": int(round(self.in_start_sec * 1000)),
            "overlapDurationMs": int(round(self.overlap_sec * 1000)),
        }
        self.geometry = {
            "out": {
                "regionStartSec": self.out_start_sec,
                "knotPositions": [0.0, float(ov_frames)],
            },
            "inbound": {
                "regionStartSec": self.in_start_sec,
                "knotPositions": [0.0, float(ov_frames)],
            },
            "handoverMixSec": self.overlap_sec,
            "handoverTrackSec": self.in_start_sec + self.overlap_sec,
        }

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _run_case(self, name: str, tr_sig: tuple[list[float], list[float]], float_wav: bool = False) -> dict:
        tr_path = self.dir / f"{name}.wav"
        if float_wav:
            _write_wav_float32(tr_path, *tr_sig)
        else:
            _write_wav_pcm16(tr_path, *tr_sig)
        return vpi.verify_transition(
            out_wav=self.out_wav,
            in_wav=self.in_wav,
            transition_wav=tr_path,
            plan=self.plan,
            geometry=self.geometry,
        )

    def test_positive_control_clean_equal_power_mix_passes(self) -> None:
        tr = _render_equal_power(
            self.out_sig, self.in_sig, self.out_start_sec, self.in_start_sec, self.overlap_sec, self.post_sec
        )
        res = self._run_case("positive", tr)
        self.assertEqual("PASS", res["status"], res)
        self.assertEqual(vpi.ENVIRONMENT_LABEL, res["environment"])
        self.assertAlmostEqual(0.0, res["metrics"]["out_lag_ms"], delta=1.0)
        self.assertAlmostEqual(0.0, res["metrics"]["in_lag_ms"], delta=1.0)
        self.assertGreater(res["metrics"]["out_corr"], 0.90)
        self.assertGreater(res["metrics"]["in_corr"], 0.95)
        self.assertLessEqual(res["metrics"]["peak_dbfs"], -0.5)
        self.assertGreater(res["metrics"]["late_b_vs_a_db"], 20.0)
        self.assertIn("max_onset_lag_ms", res["tolerances"])

    def test_negative_control_1_onset_shift_180ms_fails(self) -> None:
        tr = _render_equal_power(
            self.out_sig,
            self.in_sig,
            self.out_start_sec,
            self.in_start_sec,
            self.overlap_sec,
            self.post_sec,
            shift_ms=180.0,
        )
        res = self._run_case("neg_shift_180ms", tr)
        self.assertEqual("FAIL", res["status"], res)
        self.assertIn("ONSET_LAG_EXCEEDED", res["reasons"], res)
        self.assertAlmostEqual(180.0, res["metrics"]["out_lag_ms"], delta=2.0)

    def test_negative_control_2_muted_deck_b_fails(self) -> None:
        tr = _render_equal_power(
            self.out_sig,
            self.in_sig,
            self.out_start_sec,
            self.in_start_sec,
            self.overlap_sec,
            self.post_sec,
            mute_b=True,
        )
        res = self._run_case("neg_muted_b", tr)
        self.assertEqual("FAIL", res["status"], res)
        self.assertIn("INCOMING_MISSING_OR_MISMATCH", res["reasons"], res)

    def test_negative_control_3_stuck_deck_a_past_handover_fails(self) -> None:
        tr = _render_equal_power(
            self.out_sig,
            self.in_sig,
            self.out_start_sec,
            self.in_start_sec,
            self.overlap_sec,
            self.post_sec,
            stick_a=True,
        )
        res = self._run_case("neg_stuck_a", tr)
        self.assertEqual("FAIL", res["status"], res)
        self.assertIn("HANDOVER_WRONG_DECK", res["reasons"], res)

    def test_negative_control_4_clipped_peak_plus_3db_fails(self) -> None:
        # Use float32 WAV so +3 dB peak above 0 dBFS is also directly measurable, and test hard clip too.
        tr = _render_equal_power(
            self.out_sig,
            self.in_sig,
            self.out_start_sec,
            self.in_start_sec,
            self.overlap_sec,
            self.post_sec,
            gain_scale=4.0,
            hard_clip=True,
        )
        res = self._run_case("neg_clipped_float", tr, float_wav=True)
        self.assertEqual("FAIL", res["status"], res)
        self.assertIn("CLIPPING_DETECTED", res["reasons"], res)
        self.assertGreater(res["metrics"]["clipped_samples"], 0)

        tr_over = _render_equal_power(
            self.out_sig,
            self.in_sig,
            self.out_start_sec,
            self.in_start_sec,
            self.overlap_sec,
            self.post_sec,
            gain_scale=3.2,  # > +3 dB peak without hard clipping
            hard_clip=False,
        )
        res_over = self._run_case("neg_over_0dbfs_float", tr_over, float_wav=True)
        self.assertEqual("FAIL", res_over["status"], res_over)
        self.assertIn("CLIPPING_DETECTED", res_over["reasons"], res_over)
        self.assertGreater(res_over["metrics"]["peak_dbfs"], 0.0)

    def test_negative_control_5_silent_sources_return_ambiguous(self) -> None:
        zeros = [0.0] * (SAMPLE_RATE * 6)
        silent_out = self.dir / "silent_out.wav"
        silent_in = self.dir / "silent_in.wav"
        silent_tr = self.dir / "silent_tr.wav"
        _write_wav_pcm16(silent_out, zeros, zeros)
        _write_wav_pcm16(silent_in, zeros, zeros)
        _write_wav_pcm16(silent_tr, zeros, zeros)
        res = vpi.verify_transition(
            out_wav=silent_out,
            in_wav=silent_in,
            transition_wav=silent_tr,
            plan=self.plan,
            geometry=self.geometry,
        )
        self.assertEqual("AMBIGUOUS", res["status"], res)
        self.assertIn("SILENT_OUT_SOURCE", res["ambiguous_reasons"])
        self.assertIn("SILENT_IN_SOURCE", res["ambiguous_reasons"])
        self.assertTrue(res["metrics"]["out_ambiguous"])
        self.assertTrue(res["metrics"]["in_ambiguous"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
