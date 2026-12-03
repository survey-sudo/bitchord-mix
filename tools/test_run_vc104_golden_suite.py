import tempfile
import unittest
from pathlib import Path

import run_vc104_golden_suite as suite


class GoldenSuiteTest(unittest.TestCase):
    def setUp(self):
        self.rows = [
            dict(pairId=f"p{index}", status="rendered", recipe="F1", exitRatio=0.85,
                 landmark=None, overlapBars=16, realStems=True, realLoop=index < 2,
                 beatmatched=True, beatmatchable=True, beatLagMs=9,
                 f1Drop={"impactMixSec": 12} if index == 0 else None,
                 metrics=dict(truePeakDb=-0.90, stepClickCount=0,
                              lufsStabilityStdLu=1.79, subSurgeDb=2.49))
            for index in range(10)
        ]

    def gates(self):
        return suite.evaluate_gates(self.rows, [], [], 5)

    def test_all_gates_pass_with_complete_evidence(self):
        self.assertTrue(all(gate["pass"] for gate in self.gates().values()))

    def test_absent_render_and_absent_lag_fail_closed(self):
        self.rows[0]["beatLagMs"] = None
        self.assertFalse(self.gates()["G11"]["pass"])
        self.rows.pop()
        self.assertFalse(self.gates()["G1"]["pass"])
        self.assertFalse(self.gates()["G10"]["pass"])

    def test_gate_limits_and_early_exit_requirements(self):
        row = self.rows[0]
        row["metrics"].update(lufsStabilityStdLu=1.8, subSurgeDb=2.5)
        row.update(exitRatio=0.6686, recipe="F_LOOP_CARRY")
        self.assertFalse(self.gates()["G3"]["pass"])
        self.assertFalse(self.gates()["G4"]["pass"])
        self.assertFalse(self.gates()["G5"]["pass"])
        row["landmark"] = "loop starts on an analysis downbeat"
        self.assertTrue(self.gates()["G5"]["pass"])
        row["recipe"] = "S4"
        self.assertFalse(self.gates()["G5"]["pass"])
        self.assertFalse(self.gates()["G10"]["pass"])

    def test_recipe_hygiene_checks_nested_and_no_stem_steps(self):
        recipe = {"steps": [{"fx": "LOOP"}], "noStemSteps": [
            {"fx": "TA PE_STOP"}, {"fx": "LOOP_ROLL"}, {"includeSnareRoll": 0.1},
            {"buildupRoll": {"wet": 0.3}}, {"fx": "ROLL"}, {"fx": "SPINBACK"},
        ]}
        self.assertEqual(len(list(suite.stutter_paths(recipe))), 6)
        self.assertEqual(list(suite.stutter_paths({"gate": None, "roll": None,
                                                  "includeSnareRoll": 0, "fx": "LOOP"})), [])

    def test_loop_label_alone_is_not_a_native_loop(self):
        plan = {"geometry": "LOOP", "overlapDurationMs": 1000}
        deck = {"frameCount": 200, "loopStartFrame": 10, "loopEndFrame": 30,
                "knotFrames": [0, 48_000], "knotPositions": [10, 100], "stopAtMixSec": 1}
        script = {"renderGeometry": {"out": deck}, "sampleRateHz": 48_000}
        self.assertTrue(suite.executed_loop(plan, script))
        deck["stopAtMixSec"] = 0.1
        self.assertFalse(suite.executed_loop(plan, script))
        deck["stopAtMixSec"] = 1
        deck["knotPositions"] = [10, 28]
        self.assertFalse(suite.executed_loop(plan, script))
        del deck["loopEndFrame"]
        self.assertFalse(suite.executed_loop(plan, script))

    def test_empty_or_truncated_wav_is_not_playable(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "empty.wav"
            path.write_bytes(b"RIFF")
            self.assertFalse(suite.playable_wav(path))

    def test_f1_name_and_bars_do_not_prove_a_drop(self):
        self.rows[0]["f1Drop"] = None
        self.assertFalse(self.gates()["G9"]["pass"])


if __name__ == "__main__":
    unittest.main()
