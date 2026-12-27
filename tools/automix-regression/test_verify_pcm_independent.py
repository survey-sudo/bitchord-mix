#!/usr/bin/env python3
"""Unit tests and mandatory negative controls for verify_pcm_independent.py.

Runs under standard Python 3 (stdlib only, zero third-party packages required).
"""

from __future__ import annotations

import array
import math
import shutil
import struct
import subprocess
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


def _synth_broadband_track(
    duration_sec: float,
    seed: int,
    sr: int = SAMPLE_RATE,
    amp: float = 0.35,
    smooth_samples: int = 0,
) -> tuple[list[float], list[float]]:
    """Deterministic aperiodic broadband stereo track with low autocorrelation sidelobes.

    Polarity inversions cannot masquerade as a small time shift on this material, so it
    is suitable for negative-polarity controls and sliding-delay tests. Optional
    smooth_samples applies a moving-average low-pass (positive triangular autocorrelation
    with finite support), allowing local delay tracking while keeping whole-slice
    correlation low under a sliding group delay.
    """
    n = int(round(duration_sec * sr))
    left = [0.0] * n
    right = [0.0] * n
    state = seed & 0xFFFFFFFF
    raw_len = n + max(0, smooth_samples)
    raw_l = [0.0] * raw_len
    raw_r = [0.0] * raw_len
    for i in range(raw_len):
        state = (1664525 * state + 1013904223) & 0xFFFFFFFF
        raw_l[i] = (state / 2147483648.0) - 1.0
        state = (1664525 * state + 1013904223) & 0xFFFFFFFF
        raw_r[i] = (state / 2147483648.0) - 1.0
    if smooth_samples > 1:
        acc_l = sum(raw_l[:smooth_samples])
        acc_r = sum(raw_r[:smooth_samples])
        for i in range(n):
            t = i / float(sr)
            env = 0.65 + 0.35 * math.sin(TWO_PI * 0.31 * t + seed * 0.001)
            left[i] = amp * env * (acc_l / smooth_samples)
            right[i] = amp * env * (acc_r / smooth_samples)
            acc_l += raw_l[i + smooth_samples] - raw_l[i]
            acc_r += raw_r[i + smooth_samples] - raw_r[i]
    else:
        for i in range(n):
            t = i / float(sr)
            env = 0.65 + 0.35 * math.sin(TWO_PI * 0.31 * t + seed * 0.001)
            left[i] = amp * env * raw_l[i]
            right[i] = amp * env * raw_r[i]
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
    b_delay_ms: float = 0.0,
    out_delay_ms_fn=None,
    invert_out: bool = False,
    invert_b: bool = False,
) -> tuple[list[float], list[float]]:
    out_l, out_r = out_sig
    in_l, in_r = in_sig
    total_frames = int(round((overlap_sec + post_sec) * sr))
    ov_frames = int(round(overlap_sec * sr))
    out_s0 = int(round((out_start_sec + shift_ms / 1000.0) * sr))
    in_s0 = int(round((in_start_sec + shift_ms / 1000.0) * sr))
    b_delay_frames = int(round(b_delay_ms / 1000.0 * sr))
    out_sign = -1.0 if invert_out else 1.0
    in_sign = -1.0 if invert_b else 1.0
    tr_l = [0.0] * total_frames
    tr_r = [0.0] * total_frames

    def _out_sample(idx: int) -> tuple[float, float]:
        if 0 <= idx < len(out_l):
            return out_l[idx], out_r[idx]
        return 0.0, 0.0

    for i in range(total_frames):
        oi = out_s0 + i
        ii = in_s0 + i - b_delay_frames
        if out_delay_ms_fn is not None:
            delay_frames = out_delay_ms_fn(i / float(sr)) * 0.001 * sr
            pos = oi - delay_frames
            i0 = int(math.floor(pos))
            frac = pos - i0
            l0, r0 = _out_sample(i0)
            l1, r1 = _out_sample(i0 + 1)
            al = l0 + (l1 - l0) * frac
            ar = r0 + (r1 - r0) * frac
        else:
            al, ar = _out_sample(oi)
        bl = in_l[ii] if 0 <= ii < len(in_l) else 0.0
        br = in_r[ii] if 0 <= ii < len(in_r) else 0.0
        if i < ov_frames:
            u = i / float(max(1, ov_frames - 1))
            ga = 1.0 if stick_a else math.cos(u * HALF_PI)
            gb = 0.0 if (mute_b or stick_a) else math.sin(u * HALF_PI)
        else:
            ga = 1.0 if stick_a else 0.0
            gb = 0.0 if (mute_b or stick_a) else 1.0
        vl = (ga * out_sign * al + gb * in_sign * bl) * gain_scale
        vr = (ga * out_sign * ar + gb * in_sign * br) * gain_scale
        if hard_clip:
            vl = max(-1.0, min(1.0, vl))
            vr = max(-1.0, min(1.0, vr))
        tr_l[i] = vl
        tr_r[i] = vr
    return tr_l, tr_r


class VerifyPcmFixture(unittest.TestCase):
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


class VerifyPcmIndependentTest(VerifyPcmFixture):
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

    def _run_with_sources(
        self,
        name: str,
        out_sig: tuple[list[float], list[float]],
        in_sig: tuple[list[float], list[float]],
        tr_sig: tuple[list[float], list[float]],
    ) -> dict:
        out_path = self.dir / f"{name}_out.wav"
        in_path = self.dir / f"{name}_in.wav"
        tr_path = self.dir / f"{name}_tr.wav"
        _write_wav_pcm16(out_path, *out_sig)
        _write_wav_pcm16(in_path, *in_sig)
        _write_wav_pcm16(tr_path, *tr_sig)
        return vpi.verify_transition(
            out_wav=out_path,
            in_wav=in_path,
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

    def test_positive_control_iir_group_delay_incoming_within_6ms_passes(self) -> None:
        # Incoming deck delayed by 4 ms (within the +/-6 ms IIR group-delay bound):
        # the overlap projection must search positive-polarity lag instead of lag=0.
        out_sig = _synth_broadband_track(8.0, seed=101)
        in_sig = _synth_broadband_track(8.0, seed=202)
        tr = _render_equal_power(
            out_sig,
            in_sig,
            self.out_start_sec,
            self.in_start_sec,
            self.overlap_sec,
            self.post_sec,
            b_delay_ms=4.0,
        )
        res = self._run_with_sources("pos_group_delay_b", out_sig, in_sig, tr)
        self.assertEqual("PASS", res["status"], res)
        self.assertGreater(res["metrics"]["b_gain_before_handover_db"], -15.0)
        self.assertAlmostEqual(
            -4.0, res["metrics"]["b_group_delay_before_handover_ms"], delta=0.5
        )

    def test_positive_control_sliding_group_delay_opening_passes(self) -> None:
        # Opening slice experiences a sliding filter group delay (+0.3 -> -3.8 -> +1.3 ms),
        # which destroys whole-slice correlation while every 200 ms sub-window tracks the
        # outgoing source within +/-6 ms. The sub-window median must rescue out_align.
        out_sig = _synth_broadband_track(8.0, seed=303, smooth_samples=32)
        in_sig = _synth_broadband_track(8.0, seed=404, smooth_samples=32)

        def delay_ms(t: float) -> float:
            if t <= 0.5:
                return 0.3 + (-3.8 - 0.3) * (t / 0.5)
            return -3.8 + (1.3 - (-3.8)) * ((t - 0.5) / 0.5)

        tr = _render_equal_power(
            out_sig,
            in_sig,
            self.out_start_sec,
            self.in_start_sec,
            self.overlap_sec,
            self.post_sec,
            out_delay_ms_fn=delay_ms,
        )
        res = self._run_with_sources("pos_sliding_group_delay", out_sig, in_sig, tr)
        self.assertEqual("PASS", res["status"], res)
        self.assertLess(res["metrics"]["out_corr_full_slice"], 0.50)
        self.assertGreaterEqual(res["metrics"]["out_corr"], 0.50)
        self.assertGreater(res["metrics"]["out_corr_subwindow_count"], 0)

    def test_negative_control_6_inverted_incoming_polarity_fails(self) -> None:
        out_sig = _synth_broadband_track(8.0, seed=505)
        in_sig = _synth_broadband_track(8.0, seed=606)
        tr = _render_equal_power(
            out_sig,
            in_sig,
            self.out_start_sec,
            self.in_start_sec,
            self.overlap_sec,
            self.post_sec,
            invert_b=True,
        )
        res = self._run_with_sources("neg_inverted_b", out_sig, in_sig, tr)
        self.assertEqual("FAIL", res["status"], res)
        self.assertIn("INCOMING_MISSING_OR_MISMATCH", res["reasons"], res)
        # Straight (non-stretched) deck B: negative polarity must never become positive dB.
        self.assertLess(res["metrics"]["b_gain_before_handover_db"], -15.0)

    def test_negative_control_7_inverted_outgoing_polarity_fails(self) -> None:
        out_sig = _synth_broadband_track(8.0, seed=707)
        in_sig = _synth_broadband_track(8.0, seed=808)
        tr = _render_equal_power(
            out_sig,
            in_sig,
            self.out_start_sec,
            self.in_start_sec,
            self.overlap_sec,
            self.post_sec,
            invert_out=True,
        )
        res = self._run_with_sources("neg_inverted_out", out_sig, in_sig, tr)
        self.assertEqual("FAIL", res["status"], res)
        self.assertIn("OUTGOING_MISSING_OR_MISMATCH", res["reasons"], res)
        self.assertLess(res["metrics"]["out_corr"], 0.50)

    def test_negative_control_8_periodic_material_inverted_polarity_fails(self) -> None:
        # Periodic/tonal material can align a polarity inversion to a periodic lobe
        # (e.g. a half-cycle time shift); polarity checks must still reject it.
        tr_b = _render_equal_power(
            self.out_sig,
            self.in_sig,
            self.out_start_sec,
            self.in_start_sec,
            self.overlap_sec,
            self.post_sec,
            invert_b=True,
        )
        res_b = self._run_case("neg_periodic_inverted_b", tr_b)
        self.assertEqual("FAIL", res_b["status"], res_b)
        self.assertIn("INCOMING_MISSING_OR_MISMATCH", res_b["reasons"], res_b)
        self.assertLess(res_b["metrics"]["b_gain_before_handover_db"], -15.0)

        tr_out = _render_equal_power(
            self.out_sig,
            self.in_sig,
            self.out_start_sec,
            self.in_start_sec,
            self.overlap_sec,
            self.post_sec,
            invert_out=True,
        )
        res_out = self._run_case("neg_periodic_inverted_out", tr_out)
        self.assertEqual("FAIL", res_out["status"], res_out)
        self.assertIn("OUTGOING_MISSING_OR_MISMATCH", res_out["reasons"], res_out)
        self.assertLess(res_out["metrics"]["out_corr"], 0.50)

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


@unittest.skipUnless(shutil.which("g++"), "needs g++ to run the app's own speaker filters")
class SpeakerRouteTest(VerifyPcmFixture):
    """A phone speaker capture is taken after the app's speaker filters. The capture here goes through
    those very filters (club_dsp_rack.h), so the reference cannot simply agree with its own model."""

    NATIVE = """
#include "loopmix/club_dsp_rack.h"
#include <cstdio>
#include <cstdlib>
int main(int, char** arg) {
  using namespace bitchord::loopmix::vc108;
  TransducerBusTrim trim; TransducerHighPass high; const double rate = std::atof(arg[1]);
  trim.prepare(rate); high.prepare(rate); trim.setMonoBass(true); high.setTarget(160.f);
  if (std::atoi(arg[2])) { trim.setPresenceDb(1.5f); trim.setMidDipDb(-1.5f); }
  Stereo x;
  while (std::fread(&x, sizeof x, 1, stdin) == 1) { x = high.process(trim.process(x)); std::fwrite(&x, sizeof x, 1, stdout); }
}
"""

    @classmethod
    def setUpClass(cls) -> None:
        cls._build = tempfile.TemporaryDirectory(prefix="speaker_path_")
        native = Path(__file__).resolve().parents[2] / "native"
        source = Path(cls._build.name) / "path.cpp"
        source.write_text(cls.NATIVE, encoding="utf-8")
        cls.binary = str(source.with_suffix(""))
        subprocess.run(["g++", "-std=c++20", "-O2", "-I", str(native), str(source), "-o", cls.binary], check=True)

    @classmethod
    def tearDownClass(cls) -> None:
        cls._build.cleanup()

    def _speaker(self, sig: tuple[list[float], list[float]], trims: bool = True) -> tuple[list[float], list[float]]:
        raw = array.array("f", [v for pair in zip(*sig) for v in pair]).tobytes()
        done = subprocess.run([self.binary, str(SAMPLE_RATE), "1" if trims else "0"], input=raw,
                              stdout=subprocess.PIPE, check=True)
        out = array.array("f", done.stdout)
        return list(out[0::2]), list(out[1::2])

    def _mix(self, **kwargs) -> tuple[list[float], list[float]]:
        return _render_equal_power(self.out_sig, self.in_sig, self.out_start_sec, self.in_start_sec,
                                   self.overlap_sec, self.post_sec, **kwargs)

    def _capture(self, sig: tuple[list[float], list[float]], route: str, swap: bool = False) -> dict:
        path = self.dir / "capture.wav"
        _write_wav_float32(path, *self._speaker(sig))
        songs = (self.in_wav, self.out_wav) if swap else (self.out_wav, self.in_wav)
        return vpi.verify_transition(*songs, path, self.plan, self.geometry, route=route)

    def test_the_reference_matches_the_native_filters(self) -> None:
        left, right = self.out_sig
        native = [0.5 * (a + b) for a, b in zip(*self._speaker(self.out_sig, trims=False))]
        model = vpi._speaker_path([0.5 * (a + b) for a, b in zip(left, right)], SAMPLE_RATE)
        settled = SAMPLE_RATE // 10  # The native path fades in over its first 20 ms.
        worst = max(abs(a - b) for a, b in zip(native[settled:], model[settled:]))
        self.assertLess(worst, 1e-4)

    def test_a_correct_speaker_capture_fails_dry_and_passes_with_its_route(self) -> None:
        dry = self._capture(self._mix(), "dry")
        self.assertEqual("FAIL", dry["status"], dry["metrics"])
        self.assertTrue({"OUTGOING_MISSING_OR_MISMATCH", "INCOMING_MISSING_OR_MISMATCH"} & set(dry["reasons"]), dry)
        res = self._capture(self._mix(), "speaker")
        self.assertEqual("PASS", res["status"], res)
        self.assertEqual("speaker", res["reference_route"])
        self.assertEqual(dry["tolerances"], res["tolerances"])

    def test_real_faults_still_fail_on_the_speaker_route(self) -> None:
        for name, sig, swap, reason in (
            ("incoming song missing", self._mix(mute_b=True), False, "INCOMING_MISSING_OR_MISMATCH"),
            ("late by 180 ms", self._mix(shift_ms=180.0), False, "ONSET_LAG_EXCEEDED"),
            ("other songs", self._mix(), True, "OUTGOING_MISSING_OR_MISMATCH"),
        ):
            with self.subTest(name):
                res = self._capture(sig, "speaker", swap)
                self.assertEqual("FAIL", res["status"], res)
                self.assertIn(reason, res["reasons"], res)


if __name__ == "__main__":
    unittest.main(verbosity=2)
