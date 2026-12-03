import unittest

from tools.run_vc108_golden_suite import acceptance, canonical_cases


class GoldenSuiteTest(unittest.TestCase):
    def test_matrix_covers_all_levels_for_all_seven_pairs(self):
        cases = canonical_cases()
        self.assertEqual(21, len(cases))
        self.assertEqual(7, len({pair for pair, _ in cases}))
        for pair, _ in cases:
            self.assertEqual({"SUBTLE", "CLUB", "FESTIVAL"}, {level for name, level in cases if pair == name})

    def test_missing_rows_cannot_make_a_partial_suite_pass(self):
        self.assertFalse(all(check["passed"] for check in acceptance([]).values()))

    def test_a_safe_wav_does_not_hide_a_classic_fallback(self):
        rows = []
        for pair, level in canonical_cases():
            rows.append({
                "pairId": pair, "djLevel": level, "archetypeFamily": "TEMPO_BRIDGE",
                "archetypeTechnique": "POLYRHYTHMIC_ECHO_LOCK", "hasVc108Rack": True,
                "classicFallback": False, "frozenExitMs": 10_000, "minSafeExitMs": 9_000,
                "acousticVerification": {"verdict": "INCOMPLETE_EVIDENCE", "gates": {"G4_ENERGY": True}},
                "renderedAudioMetrics": {"finite_samples": True, "zero_clip": True, "exit_gate_violations": 0,
                                         "true_peak_dbtp": -1.1, "wav_true_peak_dbtp": -1.1},
            })
        self.assertTrue(all(check["passed"] for check in acceptance(rows).values()))
        rows[0]["classicFallback"] = True
        self.assertFalse(acceptance(rows)["owner_family_6_zero_fallback"]["passed"])
        rows[1]["renderedAudioMetrics"]["true_peak_dbtp"] = -0.94
        self.assertFalse(acceptance(rows)["all_rendered_audio_clean"]["passed"])
        rows[2]["renderedAudioMetrics"]["true_peak_dbtp"] = float("nan")
        self.assertFalse(acceptance(rows)["all_rendered_audio_clean"]["passed"])
        rows[3]["acousticVerification"]["gates"]["G4_ENERGY"] = False
        self.assertFalse(acceptance(rows)["observed_native_acoustic_gates"]["passed"])
