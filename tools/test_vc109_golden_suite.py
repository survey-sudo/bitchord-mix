"""Fail-closed checks for the independent audit (no planner grid is supplied)."""
import unittest
import json
from pathlib import Path
import tempfile
from unittest.mock import patch
import numpy as np
import run_vc109_golden_suite as suite


class GoldenAuditTest(unittest.TestCase):
    def test_sparse_completed_inference_is_only_descriptive_for_nonbeatmatched_audio(self):
        with tempfile.TemporaryDirectory(dir="/tmp/opencode") as temporary:
            directory = Path(temporary)
            model = {"gridUsable": False, "beatLockApplicable": False, "beatsSec": [.4, .9],
                     "modelSha256": "measured-model-hash", "inputFrames": 200, "coveredFrames": 200}
            (directory / "beat-this.json").write_text(json.dumps(model))
            with patch.object(suite, "run_to_log"):
                result = suite.beat_audit(Path("/unused-cli"), directory, {}, beat_matched=False)
                self.assertFalse(result["gridUsable"])
                self.assertNotIn("maxDiscontinuityMs", result)
                with self.assertRaises(ValueError):
                    suite.beat_audit(Path("/unused-cli"), directory, {}, beat_matched=True)
                model["coveredFrames"] = 199
                (directory / "beat-this.json").write_text(json.dumps(model))
                with self.assertRaises(ValueError):
                    suite.beat_audit(Path("/unused-cli"), directory, {}, beat_matched=False)
        failure = suite.verdict({"beatMatched": True, "independentBeat": dict(result,
            maxDiscontinuityMs=0, onsetMatchedFraction=1)})
        self.assertIn("independent beat lock", failure)

    def test_ffmpeg_measures_a_real_ten_lu_rendered_energy_hole(self):
        with tempfile.TemporaryDirectory(dir="/tmp/opencode") as temporary:
            directory = Path(temporary)
            time = np.arange(16 * 48000) / 48000
            source = np.repeat((.1*np.sin(2*np.pi*1000*time))[:, None], 2, axis=1)
            wav = directory / "source.wav"
            suite.write_wave(wav, source)
            setup = {"regionStartSec": 0, "knotFrames": [0, 96000],
                     "knotPositions": [192000, 288000], "runOn": True}
            (directory / "script.json").write_text(json.dumps({"renderGeometry": {"out": setup, "inbound": setup}}))
            tracks = ({"wav": wav}, {"wav": wav})
            suite.write_wave(directory / "transition.wav", source[:96000])
            clean = suite.energy_audit(directory, {}, tracks)
            self.assertGreater(clean["dipLu"], -.1)
            self.assertLess(clean["spikeLu"], .1)
            suite.write_wave(directory / "transition.wav", source[:96000] * .3)
            broken = suite.energy_audit(directory, {}, tracks)
            self.assertLess(broken["dipLu"], -10)
            self.assertGreater(broken["dipLu"], -11)

    def test_independent_audio_refinement_exposes_a_40ms_phase_jump(self):
        beats = np.arange(.5, 10, .5)
        delayed = beats.copy()
        delayed[len(delayed)//2:] += .04

        def audio(times):
            pcm = np.zeros((11 * 48000, 2))
            t = np.arange(4800) / 48000
            kick = np.sin(2*np.pi*70*t) * np.minimum(1, t/.005) * np.exp(-t/.025)
            for time in times:
                at = round(time * 48000)
                pcm[at:at+len(kick)] += kick[:, None] * .3
            return pcm

        clean = suite.onset_audit(audio(beats), beats)
        broken = suite.onset_audit(audio(delayed), beats)
        self.assertLessEqual(clean["maxDiscontinuityMs"], 1)
        self.assertGreater(broken["maxDiscontinuityMs"], 18)

    def test_inventory_is_exact_and_missing_evidence_fails(self):
        cases = suite.canonical_cases()
        self.assertEqual(27, len(cases))
        self.assertEqual(27, len(set(cases)))
        self.assertEqual(6, sum(stems for _, _, stems in cases))
        failure = suite.verdict({"djLevel": "FESTIVAL"})
        self.assertIn("native G1-G6", failure)
        self.assertIn("independent beat lock", failure)
        self.assertIn("FFmpeg energy", failure)
        self.assertIn("Festival character", failure)

    def test_carrier_changes_are_not_beat_discontinuities(self):
        beats = np.arange(.5, 10, .5)
        pcm = np.zeros((11 * 48000, 2))
        t = np.arange(24000) / 48000
        for index, beat in enumerate(beats):
            kick = np.sin(2*np.pi*(52*t + 2*(1-np.exp(-t/.021))))
            kick *= np.minimum(1, t/.008) * np.exp(-t/.035)
            bass = np.sin(2*np.pi*(55, 73, 98)[index % 3]*t)
            bass *= np.minimum(1, t/.012) * np.exp(-t/.2)
            at = round(beat * 48000)
            pcm[at:at+len(t)] += (.2*kick + .15*bass)[:, None]
        clean = suite.onset_audit(pcm, beats)
        self.assertEqual(1, clean["onsetMatchedFraction"])
        self.assertLessEqual(clean["maxDiscontinuityMs"], 18)
        cut = round((beats[8] + beats[9]) / 2 * 48000)
        shifted = np.concatenate((pcm[:cut], np.zeros((1920, 2)), pcm[cut:]))
        self.assertGreater(suite.onset_audit(shifted, beats)["maxDiscontinuityMs"], 18)

    def test_missing_and_doubled_model_beats_are_not_discarded(self):
        beats = np.arange(.5, 10, .5)
        pcm = np.zeros((11 * 48000, 2))
        t = np.arange(4800) / 48000
        kick = np.sin(2*np.pi*70*t) * np.minimum(1, t/.005) * np.exp(-t/.025)
        for beat in beats:
            at = round(beat * 48000)
            pcm[at:at+len(kick)] += kick[:, None] * .3
        for changed in (np.delete(beats, 9), np.insert(beats, 9, 4.75)):
            audit = suite.onset_audit(pcm, changed)
            self.assertEqual(len(changed) - 1, len(audit["spacingResidualMs"]))
            self.assertGreater(audit["maxDiscontinuityMs"], 18)


if __name__ == "__main__":
    unittest.main()
