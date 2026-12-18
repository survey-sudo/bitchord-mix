#!/usr/bin/env python3
"""Inbound knot origin for synthetic fixture scripts."""

from __future__ import annotations

from copy import deepcopy
from pathlib import Path
import sys
import unittest

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import host_script_invariants as host  # noqa: E402
from synthetic_script import build_fixture_script  # noqa: E402


def _pair() -> dict:
    root = Path("/tmp/bitchord-synthetic-knots")
    return {
        "pairId": "origin", "synthetic": True, "bpmOut": 120.0, "bpmIn": 120.0,
        "outDurationSec": 8.0, "inDurationSec": 8.0, "outTrackId": "out", "inTrackId": "in",
        "outF32": str(root / "out.f32"), "inF32": str(root / "in.f32"),
        "exitSec": 4.0, "entrySec": 0.5, "fadeSec": 2.0,
    }


class SyntheticKnotOriginTest(unittest.TestCase):
    def test_valid_two_map_starts_at_render_frame_zero_and_passes_host_invariants(self):
        script = build_fixture_script(_pair(), "S1", {}, 1.0)
        geometry = script["renderGeometry"]
        for name in ("out", "inbound"):
            setup = geometry[name]
            self.assertEqual(0.0, setup["knotFrames"][0], name)
            self.assertLess(setup["knotPositions"][0], setup["frameCount"], name)
            self.assertGreaterEqual(len(setup["knotFrames"]), 2)
        host.validate_host_script(script)

    def test_recipe_swap_is_the_fixed_outgoing_grid_not_a_grader_fitted_offset(self):
        from recipe_catalog import resolve_recipe
        from synthetic_script import fixture_geometry
        for a, b in ((105, 128), (134, 96), (100, 101)):
            for rid in ("S1", "C2", "F1"):
                pair = dict(_pair(), bpmOut=a, bpmIn=b, entrySec=0., exitSec=12 * 60 / a,
                            fadeSec=4 * 60 / a, outDurationSec=24., inDurationSec=24.)
                ratio = a / b if abs(a - b) / a <= .08 else 1.
                script = build_fixture_script(pair, rid, {}, ratio)
                start, length, swap, _ = fixture_geometry(pair, resolve_recipe(rid, {})[1])
                self.assertAlmostEqual(pair["exitSec"], start + swap)  # predetermined A beat 12
                g = script["renderGeometry"]
                self.assertAlmostEqual(start + length, g["handoverMixSec"])
                source_b = (start + swap - g["incomingStartMixSec"]) * ratio
                self.assertAlmostEqual(round(source_b * b / 60), source_b * b / 60, places=6)
                self.assertEqual(0., g["inbound"]["knotPositions"][0])  # retain B intro
                self.assertTrue(script["standaloneAudition"])
                host.validate_host_script(script)

    def test_inbound_origin_other_than_zero_is_rejected(self):
        script = build_fixture_script(_pair(), "S1", {}, 1.0)
        invalid = deepcopy(script)
        invalid["renderGeometry"]["inbound"]["knotFrames"][0] = 1.0
        self.assertNotEqual(0.0, invalid["renderGeometry"]["inbound"]["knotFrames"][0])
        with self.assertRaises(ValueError) as caught:
            host.validate_host_script(invalid)
        self.assertIn("knot map must start at mix frame 0 inside the decoded region", str(caught.exception))
        self.assertIn("inbound", str(caught.exception))


if __name__ == "__main__":
    unittest.main()
