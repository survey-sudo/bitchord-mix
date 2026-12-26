#!/usr/bin/env python3
"""Tests for run_regression.py and dataset_splits.json (stdlib unittest, no third-party deps).

Run with:  python3 tools/automix-regression/test_regression_harness.py
"""
import copy
import io
import json
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stdout, redirect_stderr
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import run_regression as rr  # noqa: E402

MANIFEST = HERE / "dataset_splits.json"
TRACKS = ["babymonster", "bloom", "breaktime", "chainreaktion", "f1a", "f1b"]
FAKE_ARGS = "--render-dir {dir}"
BANNER = "ANDROID_HOST_REGRESSION (physical Android hardware & human listening unverified)"


def plan(overlap=20000.0, total=0.6, fit=0.55, out_loop=0.0, technique="PHRASE_BLEND", **parts):
    base = {"outLoop": out_loop, "inLoop": 0.0, "acoustic": 0.6, "dualVocalClashSec": 0.1,
            "dualBassClashSec": 0.1, "highMidHoleSec": 0.0}
    base.update(parts)
    return {"technique": technique, "recipe": "S2", "total": total, "fit": fit, "exitMs": 1000,
            "entryMs": 500, "overlapMs": overlap, "parts": base}


def survey(overrides=None, tracks=TRACKS):
    """Ordered pairs over `tracks`; overrides maps (out, in) -> row fields or 'REFUSE'."""
    overrides = overrides or {}
    rows = []
    for out in tracks:
        for inc in tracks:
            if out == inc:
                continue
            spec = overrides.get((out, inc), {})
            if spec == "REFUSE":
                row = {"out": out, "in": inc, "refusal": "NO_PLACEMENT", "rows": []}
            else:
                row = {"out": out, "in": inc, "outBpm": 100.0, "inBpm": 120.0, "refusal": None, "rows": [plan(**spec)]}
            rows.append(row)
    return rows


def write_jsonl(path, rows):
    Path(path).write_text("".join(json.dumps(r) + "\n" for r in rows), encoding="utf-8")


def run_main(argv):
    out, err = io.StringIO(), io.StringIO()
    with redirect_stdout(out), redirect_stderr(err):
        code = rr.main(argv)
    return code, out.getvalue(), err.getvalue()


class ManifestTests(unittest.TestCase):
    def setUp(self):
        self.doc = json.loads(MANIFEST.read_text())

    def test_real_manifest_valid_and_disjoint(self):
        result = rr.validate_splits(self.doc)
        self.assertTrue(result["ok"], result["errors"])
        self.assertEqual(result["leaks"], [])
        members = rr.split_members(self.doc)
        for a in rr.SPLIT_NAMES:
            for b in rr.SPLIT_NAMES:
                if a < b:
                    self.assertEqual(members[a] & members[b], set(), (a, b))
        self.assertEqual(result["counts"], {"development": 194, "regression": 27, "unseen_holdout": 12})

    def test_real_manifest_policy_flags(self):
        splits = self.doc["splits"]
        self.assertEqual(self.doc["schema_version"], 1)
        self.assertIs(splits["regression"]["regression_only"], True)
        self.assertIs(splits["regression"]["holdout"], False)
        self.assertIs(splits["unseen_holdout"]["tuning_forbidden"], True)
        self.assertIs(splits["unseen_holdout"]["holdout"], True)
        self.assertEqual(splits["unseen_holdout"]["purpose"], "truly_unseen_holdout")
        self.assertEqual(splits["development"]["purpose"], "model_and_planner_development")
        self.assertIn("1124", rr.split_members(self.doc)["unseen_holdout"])
        text = json.dumps(self.doc["policy"]).lower()
        for needle in ("android", "disjoint", "tuning", "423"):
            self.assertIn(needle, text)
        for split in splits.values():
            for source in split["sources"]:
                self.assertTrue(source["source_dataset"])

    def test_negative_control_leakage_detected(self):
        bad = copy.deepcopy(self.doc)
        bad["splits"]["unseen_holdout"]["sources"][0]["track_ids"].append("voltaic")
        bad["splits"]["unseen_holdout"]["sources"][0]["count"] += 1
        result = rr.validate_splits(bad)
        self.assertFalse(result["ok"])
        self.assertTrue(any(e.startswith("LEAKAGE") and "regression" in e and "unseen_holdout" in e for e in result["errors"]), result["errors"])
        self.assertEqual(result["leaks"][0]["track_ids"], ["voltaic"])

    def test_leakage_development_vs_holdout_detected(self):
        bad = copy.deepcopy(self.doc)
        bad["splits"]["development"]["sources"][0]["track_ids"].append("1124")
        bad["splits"]["development"]["sources"][0]["count"] += 1
        self.assertTrue(any("LEAKAGE" in e for e in rr.validate_splits(bad)["errors"]))

    def test_policy_flag_violations_detected(self):
        bad = copy.deepcopy(self.doc)
        bad["splits"]["regression"]["regression_only"] = False
        bad["splits"]["unseen_holdout"]["tuning_forbidden"] = False
        errors = rr.validate_splits(bad)["errors"]
        self.assertTrue(any("regression_only" in e for e in errors))
        self.assertTrue(any("tuning_forbidden" in e for e in errors))

    def test_cli_leakage_exit_code_two(self):
        bad = copy.deepcopy(self.doc)
        bad["splits"]["regression"]["sources"][0]["track_ids"].append("1124")
        bad["splits"]["regression"]["sources"][0]["count"] += 1
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "splits.json"
            path.write_text(json.dumps(bad))
            code, _, _ = run_main(["--splits", str(path)])
        self.assertEqual(code, rr.EXIT_INVALID)

    def test_real_manifest_covers_known_survey_tracks(self):
        env_path = os.environ.get("BITCHORD_V166_SURVEY")
        if not env_path:
            self.skipTest("BITCHORD_V166_SURVEY not set (CI)")
        survey_path = Path(env_path)
        if not survey_path.is_file():
            self.skipTest("local v166 survey not available")
        rows = rr.load_survey(survey_path)
        ids = {r[s] for r in rows for s in ("out", "in")}
        self.assertEqual(ids, rr.split_members(self.doc)["regression"])
        self.assertEqual(len(rows), 423)


class PercentileTests(unittest.TestCase):
    def test_percentiles(self):
        self.assertEqual(rr.percentile([1, 2, 3, 4, 5], 50), 3.0)
        self.assertAlmostEqual(rr.percentile([0, 10], 95), 9.5)
        stats = rr.tail_stats([1, 2, 3, 4, 100])
        self.assertEqual((stats["min"], stats["max"], stats["p50"]), (1.0, 100.0, 3.0))
        self.assertIsNone(rr.tail_stats([]))


class ComparisonTests(unittest.TestCase):
    def setUp(self):
        self.base_rows = survey({("babymonster", "bloom"): {"out_loop": 1.0}, ("bloom", "breaktime"): {"out_loop": 1.0},
                                 ("breaktime", "bloom"): {"out_loop": 1.0}})

    def test_identical_surveys_pass(self):
        result = rr.compare_surveys(self.base_rows, copy.deepcopy(self.base_rows), controls={"f1a", "f1b"})
        self.assertEqual(result["failed"], [])

    def test_negative_control_regression_detected(self):
        collapse = {(o, i): {"overlap": 1000.0} for o, i in [("bloom", "babymonster"), ("breaktime", "babymonster"),
                                                           ("chainreaktion", "babymonster"), ("bloom", "chainreaktion"),
                                                           ("breaktime", "chainreaktion")]}
        spike = {("babymonster", t): {"out_loop": 1.0} for t in ("breaktime", "chainreaktion", "f1a", "f1b")}
        spike[("babymonster", "bloom")] = {"out_loop": 1.0}
        overrides = {**collapse, **spike, ("f1a", "f1b"): "REFUSE", ("bloom", "breaktime"): {"out_loop": 1.0},
                     ("breaktime", "bloom"): {"out_loop": 1.0}}
        candidate = survey(overrides)
        result = rr.compare_surveys(self.base_rows, candidate, controls={"f1a", "f1b"})
        kinds = {f["kind"] for f in result["flags"]}
        self.assertIn("NEW_REFUSAL", kinds)
        self.assertIn("OVERLAP_COLLAPSE", kinds)
        self.assertIn("ALOOP_GAINED", kinds)
        self.assertIn("ALOOP_TRACK_INCREASE", kinds)
        self.assertIn("CONTROL_REGRESSION", kinds)
        refusal = [f for f in result["flags"] if f["kind"] == "NEW_REFUSAL"]
        self.assertEqual([f["pair"] for f in refusal], ["f1a--f1b"])
        for gate_id in ("no_new_refusals", "aloop_total", "aloop_per_track", "overlap_collapse", "worst_tails", "controls"):
            self.assertIn(gate_id, result["failed"], gate_id)
        with tempfile.TemporaryDirectory() as tmp:
            base, cand = Path(tmp) / "b.jsonl", Path(tmp) / "c.jsonl"
            write_jsonl(base, self.base_rows)
            write_jsonl(cand, candidate)
            for extra in ([], ["--strict"]):
                code, _, _ = run_main(["--baseline", str(base), "--candidate", str(cand), *extra])
                self.assertEqual(code, rr.EXIT_GATE, extra)

    def test_missing_pair_is_flagged(self):
        result = rr.compare_surveys(self.base_rows, self.base_rows[:-1])
        self.assertIn("pair_coverage", result["failed"])
        self.assertIn("MISSING_PAIR", {f["kind"] for f in result["flags"]})

    def test_positive_control_improvement_passes(self):
        candidate = survey({("babymonster", "bloom"): {"overlap": 24000.0, "total": 0.65, "fit": 0.6},
                            ("bloom", "breaktime"): {"overlap": 21000.0}})  # two A-loops removed, one kept off
        candidate[0]["rows"][0]["parts"]["outLoop"] = 0.0
        result = rr.compare_surveys(self.base_rows, candidate, controls={"f1a", "f1b"})
        self.assertEqual(result["failed"], [], result["gates"])
        self.assertLess(result["candidate"]["a_loops"]["total"], result["baseline"]["a_loops"]["total"])
        self.assertEqual(result["a_loop_delta_per_track"]["babymonster"]["delta"], -1)

    def test_positive_control_cli_emits_reports(self):
        candidate = survey({("babymonster", "bloom"): {"overlap": 24000.0}})
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            write_jsonl(tmp / "b.jsonl", self.base_rows)
            write_jsonl(tmp / "c.jsonl", candidate)
            code, stdout, _ = run_main(["--baseline", str(tmp / "b.jsonl"), "--candidate", str(tmp / "c.jsonl"), "--strict",
                                        "--out-json", str(tmp / "r.json"), "--out-md", str(tmp / "r.md")])
            report = json.loads((tmp / "r.json").read_text())
            markdown = (tmp / "r.md").read_text()
        self.assertEqual(code, 0, stdout)
        self.assertEqual(report["scope"], BANNER)
        self.assertEqual(report["verdict"], "PASS")
        self.assertEqual(report["unseen_holdout_status"], "MANIFEST_DEFINED_NOT_RUN_IN_THIS_INVOCATION")
        self.assertIn(BANNER, markdown)
        self.assertIn("unseen_holdout_status", markdown)
        self.assertIn("A-loop delta per track", markdown)
        self.assertIn(BANNER, stdout)

    def test_survey_outside_regression_split_fails(self):
        rows = survey(tracks=["babymonster", "1124"])
        with tempfile.TemporaryDirectory() as tmp:
            write_jsonl(Path(tmp) / "b.jsonl", rows)
            code, _, _ = run_main(["--baseline", str(Path(tmp) / "b.jsonl"), "--candidate", str(Path(tmp) / "b.jsonl")])
        self.assertEqual(code, rr.EXIT_INVALID)  # holdout track smuggled into regression evidence


class EmptyReasonCodeTests(unittest.TestCase):
    """Typed E_* codes for non-planned rows (reporting only; gates read none of this)."""

    def row(self, **fields):
        base = {"out": "f1a", "in": "f1b", "refusal": None, "rows": []}
        base.update(fields)
        return base

    def test_planned_row_has_no_code(self):
        self.assertIsNone(rr.empty_reason_code(self.row(rows=[plan()])))

    def test_missing_analysis_code(self):
        # PlanSurveyCli writes this refusal (rows []) when an analysis file is absent.
        row = self.row(refusal="WAITING_ON_ANALYSIS")
        self.assertEqual(rr.plan_status(row)[0], "REFUSED")
        self.assertEqual(rr.empty_reason_code(row), "E_MISSING_ANALYSIS")

    def test_all_candidates_pruned_code(self):
        row = self.row(refusal="CHOREOGRAPHY_UNAVAILABLE:all scored out", generated=7)
        self.assertEqual(rr.empty_reason_code(row), "E_ALL_CANDIDATES_PRUNED")

    def test_no_candidates_generated_code(self):
        self.assertEqual(rr.empty_reason_code(self.row(generated=0)), "E_NO_CANDIDATES_GENERATED")

    def test_survey_error_code(self):
        row = self.row(error="java.lang.IllegalStateException: boom")
        self.assertEqual(rr.plan_status(row)[0], "EMPTY")
        self.assertEqual(rr.empty_reason_code(row), "E_SURVEY_ERROR")

    def test_none_plan_and_refusal_head_codes(self):
        self.assertEqual(rr.empty_reason_code(self.row(rows=[plan(technique="NONE")])), "E_NONE_PLAN")
        self.assertEqual(rr.empty_reason_code(self.row(refusal="LOW_GRID_CONFIDENCE:0.31 < 0.50")),
                         "E_REFUSED_LOW_GRID_CONFIDENCE")
        self.assertEqual(rr.empty_reason_code(self.row()), "E_EMPTY_NO_DETAIL")

    def test_summary_counts_codes(self):
        rows = [self.row(rows=[plan()]),
                {"out": "f1a", "in": "bloom", "refusal": "WAITING_ON_ANALYSIS", "rows": []},
                {"out": "bloom", "in": "f1b", "refusal": None, "generated": 3, "rows": []},
                {"out": "bloom", "in": "f1a", "error": "boom"}]
        summary = rr.summarize_survey(rows)
        self.assertEqual(summary["empty_reason_codes"],
                         {"E_ALL_CANDIDATES_PRUNED": 1, "E_MISSING_ANALYSIS": 1, "E_SURVEY_ERROR": 1})

    def test_new_refusal_flag_carries_code_without_gate_change(self):
        base = survey()
        candidate = copy.deepcopy(base)
        target = next(r for r in candidate if (r["out"], r["in"]) == ("f1a", "f1b"))
        target.update({"refusal": "WAITING_ON_ANALYSIS", "rows": []})
        result = rr.compare_surveys(base, candidate)
        flags = [f for f in result["flags"] if f["kind"] == "NEW_REFUSAL"]
        self.assertEqual([(f["pair"], f["reason_code"]) for f in flags], [("f1a--f1b", "E_MISSING_ANALYSIS")])
        self.assertIn("no_new_refusals", result["failed"])  # unchanged gate behaviour

    def test_holdout_codes_and_untyped_gate_semantics_unchanged(self):
        members = rr.split_members(json.loads(MANIFEST.read_text()))
        rows = [{"out": "1124", "in": "1380", "refusal": "waiting_on_analysis", "rows": []},
                {"out": "1380", "in": "1124", "refusal": "WAITING_ON_ANALYSIS", "rows": []}]
        holdout = rr.evaluate_holdout(rows, members)
        self.assertTrue(holdout["leakage_free"])
        self.assertEqual(holdout["empty_reason_codes"], {"E_MISSING_ANALYSIS": 2})
        # The lowercase refusal is still untyped for the (unchanged) holdout_verdicts gate.
        self.assertEqual(holdout["untyped_empty"], 1)
        self.assertEqual(holdout["abstain_reasons"], {"WAITING_ON_ANALYSIS": 1})


class HoldoutTests(unittest.TestCase):
    def test_holdout_clean_survey_reported_separately(self):
        rows = survey(tracks=["1124", "1380", "1382"])
        with tempfile.TemporaryDirectory() as tmp:
            write_jsonl(Path(tmp) / "h.jsonl", rows)
            code, _, _ = run_main(["--holdout-survey", str(Path(tmp) / "h.jsonl"), "--out-json", str(Path(tmp) / "r.json")])
            report = json.loads((Path(tmp) / "r.json").read_text())
        self.assertEqual(code, 0)
        self.assertEqual(report["unseen_holdout_status"], "EVALUATED")
        self.assertTrue(report["unseen_holdout"]["leakage_free"])
        self.assertEqual(report["unseen_holdout"]["coverage"]["planned"], 6)
        self.assertNotIn("comparison", report)

    def test_holdout_leakage_from_regression_or_development_fails(self):
        for stray in ("voltaic", "1000", "0024_billionaire", "9999"):
            rows = survey(tracks=["1124", stray])
            with tempfile.TemporaryDirectory() as tmp:
                write_jsonl(Path(tmp) / "h.jsonl", rows)
                code, _, _ = run_main(["--holdout-survey", str(Path(tmp) / "h.jsonl")])
            self.assertEqual(code, rr.EXIT_INVALID, stray)

    def test_holdout_status_when_omitted(self):
        code, stdout, _ = run_main([])
        self.assertEqual(code, 0)
        self.assertIn("MANIFEST_DEFINED_NOT_RUN_IN_THIS_INVOCATION", stdout)


class RenderTests(unittest.TestCase):
    def make_render(self, root, name, native, wav=True):
        directory = Path(root) / name
        directory.mkdir()
        (directory / "plan.json").write_text(json.dumps({"acousticVerification": native}))
        (directory / "geometry.json").write_text("{}")
        if wav:
            (directory / "transition.wav").write_bytes(b"RIFF")
        return directory

    GOOD = {"verdict": "PASSED", "energyDipLu": -1.0, "energySpikeLu": 1.0, "truePeakDbtp": -1.5, "kickLagMs": 4.0}

    def fake_verifier(self, root, verdict, lag=3.0, residual=0.2, code=0):
        script = Path(root) / "fake_verifier.py"
        script.write_text("import json,sys\nprint('log line')\n"
                          f"print(json.dumps({{'verdict': {verdict!r}, 'worstOnsetLagMs': {lag}, 'worstResidual': {residual}}}))\n"
                          f"sys.exit({code})\n")
        return script

    def test_clean_renders_with_independent_verifier(self):
        with tempfile.TemporaryDirectory() as tmp:
            renders = Path(tmp) / "renders"
            renders.mkdir()
            self.make_render(renders, "babymonster--bloom", self.GOOD)
            self.make_render(renders, "bloom--breaktime", {**self.GOOD, "kickLagMs": 9.0})
            verifier = self.fake_verifier(tmp, "PASS")
            result = rr.audit_renders(renders, None, rr.split_members(json.loads(MANIFEST.read_text())), verifier=verifier, verifier_args=FAKE_ARGS)
        self.assertEqual(result["failed"], [])
        agg = result["by_split"]["regression"]
        self.assertEqual(agg["renders"], 2)
        self.assertEqual(agg["independent_verdicts"], {"PASS": 2})
        self.assertEqual(agg["kickLagMs"]["max"], 9.0)
        self.assertEqual(agg["independentWorstOnsetLagMs"]["max"], 3.0)
        self.assertEqual(agg["truePeakDbtp"]["p95"], -1.5)

    def test_failures_detected(self):
        bad = {"verdict": "REJECTED", "energyDipLu": -4.5, "energySpikeLu": 3.0, "truePeakDbtp": 0.2}
        with tempfile.TemporaryDirectory() as tmp:
            renders = Path(tmp) / "renders"
            renders.mkdir()
            self.make_render(renders, "babymonster--bloom", bad)
            result = rr.audit_renders(renders, None, None, verifier=self.fake_verifier(tmp, "FAIL", code=1), verifier_args=FAKE_ARGS)
        for kind in ("TRUE_PEAK", "ENERGY_DIP", "ENERGY_SPIKE", "NATIVE_VERDICT", "PCM_VERIFIER_FAIL"):
            self.assertIn(kind, result["failed"])

    def test_ambiguous_is_warning_and_strict_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            renders = Path(tmp) / "renders"
            renders.mkdir()
            self.make_render(renders, "babymonster--bloom", self.GOOD)
            verifier = self.fake_verifier(tmp, "AMBIGUOUS")
            args = ["--renders-dir", str(renders), "--verifier", str(verifier), f"--verifier-args={FAKE_ARGS}"]
            self.assertEqual(run_main(args)[0], 0)
            self.assertEqual(run_main(args + ["--strict"])[0], rr.EXIT_GATE)

    def test_missing_verifier_is_unavailable_not_pass(self):
        with tempfile.TemporaryDirectory() as tmp:
            renders = Path(tmp) / "renders"
            renders.mkdir()
            self.make_render(renders, "babymonster--bloom", self.GOOD)
            result = rr.audit_renders(renders, None, None, verifier=Path(tmp) / "absent.py")
        self.assertEqual(result["entries"][0]["independent"]["status"], "UNAVAILABLE")
        self.assertIn("PCM_VERIFIER_UNAVAILABLE", result["warnings"])

    def test_cross_split_render_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            renders = Path(tmp) / "renders"
            renders.mkdir()
            self.make_render(renders, "babymonster--1124", self.GOOD)
            code, _, _ = run_main(["--renders-dir", str(renders), "--no-verifier"])
        self.assertEqual(code, rr.EXIT_INVALID)

    def write_wav(self, path, seconds=1.0, rate=8000, tone=False):
        import math
        import struct
        import wave
        frames = b"".join(struct.pack("<hh", *(2 * [int(8000 * math.sin(i * 0.05)) if tone else 0])) for i in range(int(rate * seconds)))
        with wave.open(str(path), "wb") as handle:
            handle.setnchannels(2)
            handle.setsampwidth(2)
            handle.setframerate(rate)
            handle.writeframes(frames)

    def test_default_template_matches_real_verifier_cli(self):
        """Run the real verify_pcm_independent.py through the default argument template."""
        if not rr.DEFAULT_VERIFIER.is_file():
            self.skipTest("verify_pcm_independent.py not present")
        with tempfile.TemporaryDirectory() as tmp:
            wavs, renders = Path(tmp) / "wav", Path(tmp) / "renders"
            wavs.mkdir()
            renders.mkdir()
            self.write_wav(wavs / "babymonster.wav", tone=True)
            self.write_wav(wavs / "bloom.wav", tone=True)
            directory = self.make_render(renders, "babymonster--bloom", self.GOOD)
            self.write_wav(directory / "transition.wav", tone=True)
            (directory / "plan.json").write_text("{}")
            (directory / "geometry.json").unlink()  # optional input must be dropped, not fail
            verdict = rr.run_independent_verifier(directory, wavs)
            self.assertIn(verdict["status"], {"PASS", "FAIL", "AMBIGUOUS"}, verdict)
            missing = rr.run_independent_verifier(directory, None)
            self.assertEqual(missing["status"], "UNAVAILABLE")  # needs --wav-dir

    def test_verifier_output_interpretation(self):
        out = 'noise\n{"results":[{"verdict":"PASS","worstOnsetLagMs":-5.5,"worstResidualMs":1.5}]}\n'
        parsed = rr.interpret_verifier_output(out, 0)
        self.assertEqual((parsed["status"], parsed["worstOnsetLagMs"], parsed["worstResidual"]), ("PASS", 5.5, 1.5))
        real = json.dumps({"status": "FAIL", "tolerances": {"max_onset_lag_ms": 50.0},
                           "metrics": {"out_lag_ms": -12.0, "in_lag_ms": 3.0, "a_residual_after_handover_db": -31.5}})
        parsed = rr.interpret_verifier_output(real, 1)
        self.assertEqual((parsed["status"], parsed["worstOnsetLagMs"], parsed["worstResidual"]), ("FAIL", 12.0, -31.5))
        self.assertEqual(rr.interpret_verifier_output("not json", 1)["status"], "FAIL")
        self.assertEqual(rr.interpret_verifier_output("not json", 3)["status"], "ERROR")


if __name__ == "__main__":
    unittest.main(verbosity=2)
