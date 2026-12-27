#!/usr/bin/env python3
"""Repeatable non-release Android-host automix regression command (stdlib only).

What it does
  1. Validates tools/automix-regression/dataset_splits.json: the `development`,
     `regression` and `unseen_holdout` splits must be pairwise disjoint by track
     id and carry their policy flags.  Any overlap is a hard failure (exit 2).
  2. Optionally compares a baseline and a candidate planner survey (JSONL, one
     object per ordered out/in pair, as in v166/s-b.jsonl and s-d.jsonl) with
     general invariants only: coverage, new refusals / NONE plans, A-loop count
     and per-track delta, worst-tail statistics, overlap collapse and control
     pairs.  Non-planned rows also carry a typed E_* empty-reason code
     (`empty_reason_code`, reporting only).  There are no song-specific rules.
  3. Optionally audits rendered `<out>--<in>/` directories (plan.json,
     geometry.json, transition.wav): worst-tail statistics over the native
     acoustic metrics and the independent PCM verifier verdicts.
  4. Optionally evaluates an unseen-holdout survey separately and proves that
     every track in it belongs to `unseen_holdout` only.

Exit codes: 0 all gates pass; 1 a gate failed (or, with --strict, a warning);
2 split leakage / invalid manifest / unreadable input.

Scope: this is ANDROID HOST regression.  It says nothing about physical Android
hardware or human listening, and every report carries that banner.
"""
from __future__ import annotations

import argparse
import itertools
import json
import math
import re
import shlex
import subprocess
import sys
from pathlib import Path

SCOPE_BANNER = "ANDROID_HOST_REGRESSION (physical Android hardware & human listening unverified)"
HOLDOUT_NOT_RUN = "MANIFEST_DEFINED_NOT_RUN_IN_THIS_INVOCATION"
SCHEMA_VERSION = 1
SPLIT_NAMES = ("development", "regression", "unseen_holdout")
HERE = Path(__file__).resolve().parent
DEFAULT_SPLITS = HERE / "dataset_splits.json"
DEFAULT_VERIFIER = HERE / "verify_pcm_independent.py"
DEFAULT_VERIFIER_ARGS = ("--out-wav {outwav} --in-wav {inwav} --transition-wav {wav} "
                         "--plan {plan} --geometry {geometry}")

EXIT_OK, EXIT_GATE, EXIT_INVALID = 0, 1, 2

# Defaults mirror tools/run_vc109_golden_suite.py limits.
DEFAULT_LIMITS = {"dipLu": -3.0, "spikeLu": 2.5, "truePeakDbtp": -0.95}
PASS_VERDICTS = {"PASS", "PASSED", "REPAIRED", "ADMITTED", "OK"}
NO_PLAN_TECHNIQUES = {"", "NONE", "NULL"}

DEFAULT_TOLERANCES = {
    "aloop_total": 0,            # candidate total A-loops may exceed baseline by this many pairs
    "aloop_track": 2,            # ...and any one outgoing track may gain this many
    "collapse_ratio": 0.5,       # overlap collapsed when candidate <= ratio * baseline ...
    "collapse_min_drop_ms": 8000.0,   # ... and it dropped by at least this much
    "collapse_max_fraction": 0.10,    # collapsed pairs / compared pairs allowed
    "long_sweep_ms": 40000.0,    # baseline overlap at/above this is a long-sweep control
}
# metric -> (direction in which it is worse, tolerance kind, tolerance)
TAIL_METRICS = {
    "overlapMs": ("lower", "rel", 0.25),
    "total": ("lower", "abs", 0.05),
    "fit": ("lower", "abs", 0.05),
    "outLoop": ("higher", "abs", None),
    "acoustic": ("lower", None, None),
    "audibleOverlapSec": ("lower", None, None),
    "bothAudibleBars": ("lower", None, None),
    "dualVocalClashSec": ("higher", "abs", 1.0),
    "dualBassClashSec": ("higher", "abs", 1.0),
    "highMidHoleSec": ("higher", "abs", 1.0),
}


class InputError(Exception):
    """Unreadable or malformed input; maps to exit code 2."""


# --------------------------------------------------------------------------- math

def percentile(values, q):
    """Linear-interpolated percentile (q in 0..100) of a non-empty list."""
    ordered = sorted(values)
    if not ordered:
        raise ValueError("percentile of empty sequence")
    if len(ordered) == 1:
        return float(ordered[0])
    pos = (len(ordered) - 1) * q / 100.0
    low = math.floor(pos)
    high = math.ceil(pos)
    return float(ordered[low] + (ordered[high] - ordered[low]) * (pos - low))


def tail_stats(values):
    values = [float(v) for v in values if isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v)]
    if not values:
        return None
    return {"n": len(values), "min": min(values), "p05": percentile(values, 5), "p10": percentile(values, 10),
            "p50": percentile(values, 50), "p90": percentile(values, 90), "p95": percentile(values, 95),
            "max": max(values), "mean": sum(values) / len(values)}


def worst_tail(stats, direction):
    """The tail that matters: p95/max for higher-is-worse, p05/min for lower-is-worse."""
    if stats is None:
        return None
    return stats["p95"] if direction == "higher" else stats["p05"]


# --------------------------------------------------------------------------- splits

def load_json(path):
    try:
        with open(path, "r", encoding="utf-8") as handle:
            return json.load(handle)
    except (OSError, ValueError) as error:
        raise InputError(f"cannot read JSON {path}: {error}") from error


def split_track_ids(split):
    ids = []
    for source in split.get("sources", []):
        ids.extend(source.get("track_ids", []))
    return ids


def validate_splits(doc):
    """Validate the manifest.  Returns {"ok", "errors", "leaks", "counts"}."""
    errors, leaks, counts = [], [], {}
    if not isinstance(doc, dict):
        return {"ok": False, "errors": ["SCHEMA: manifest is not an object"], "leaks": [], "counts": {}}
    if doc.get("schema_version") != SCHEMA_VERSION:
        errors.append(f"SCHEMA: schema_version must be {SCHEMA_VERSION}, got {doc.get('schema_version')!r}")
    if not isinstance(doc.get("policy"), dict) or not doc.get("policy"):
        errors.append("SCHEMA: policy block is missing")
    splits = doc.get("splits")
    if not isinstance(splits, dict):
        errors.append("SCHEMA: splits block is missing")
        return {"ok": False, "errors": errors, "leaks": leaks, "counts": counts}
    for name in SPLIT_NAMES:
        if name not in splits:
            errors.append(f"SCHEMA: split {name!r} is missing")
    for name in splits:
        if name not in SPLIT_NAMES:
            errors.append(f"SCHEMA: unexpected split {name!r}")
    members = {}
    for name in SPLIT_NAMES:
        split = splits.get(name)
        if not isinstance(split, dict):
            continue
        ids = []
        for source in split.get("sources", []):
            tag = source.get("source_dataset")
            track_ids = source.get("track_ids")
            if not tag:
                errors.append(f"SCHEMA: {name} has a source without source_dataset")
            if not isinstance(track_ids, list):
                errors.append(f"SCHEMA: {name}/{tag} has no track_ids list")
                continue
            if source.get("count") != len(track_ids):
                errors.append(f"SCHEMA: {name}/{tag} count {source.get('count')!r} != {len(track_ids)} track_ids")
            ids.extend(track_ids)
        bad = [t for t in ids if not isinstance(t, str) or not t]
        if bad:
            errors.append(f"SCHEMA: {name} has non-string or empty track ids {bad[:3]!r}")
        duplicates = sorted({t for t in ids if ids.count(t) > 1}) if len(ids) < 5000 else []
        if duplicates:
            errors.append(f"SCHEMA: {name} lists track ids more than once: {duplicates[:5]}")
        if not ids:
            errors.append(f"SCHEMA: {name} has no tracks")
        members[name] = set(t for t in ids if isinstance(t, str))
        counts[name] = len(ids)
    flags = {
        "development": {"holdout": False},
        "regression": {"holdout": False, "regression_only": True},
        "unseen_holdout": {"holdout": True, "tuning_forbidden": True},
    }
    for name, required in flags.items():
        split = splits.get(name)
        if not isinstance(split, dict):
            continue
        for key, value in required.items():
            if split.get(key) is not value:
                errors.append(f"POLICY: {name}.{key} must be {value}, got {split.get(key)!r}")
    if isinstance(splits.get("unseen_holdout"), dict) and splits["unseen_holdout"].get("purpose") != "truly_unseen_holdout":
        errors.append("POLICY: unseen_holdout.purpose must be 'truly_unseen_holdout'")
    for a, b in itertools.combinations(SPLIT_NAMES, 2):
        if a in members and b in members:
            shared = sorted(members[a] & members[b])
            if shared:
                leaks.append({"splits": [a, b], "track_ids": shared})
                errors.append(f"LEAKAGE: {len(shared)} track id(s) in both {a} and {b}: {shared[:8]}")
    return {"ok": not errors, "errors": errors, "leaks": leaks, "counts": counts}


def split_members(doc):
    return {name: set(split_track_ids(doc["splits"][name])) for name in SPLIT_NAMES}


def control_tracks(doc):
    """Synthetic fixture tracks (flat / chord-decay style controls) from the manifest."""
    out = set()
    for source in doc.get("splits", {}).get("regression", {}).get("sources", []):
        if source.get("source_dataset") == "legacy_fixture":
            out.update(source.get("track_ids", []))
    return out


# --------------------------------------------------------------------------- surveys

def load_survey(path):
    rows = []
    try:
        handle = open(path, "r", encoding="utf-8")
    except OSError as error:
        raise InputError(f"cannot read survey {path}: {error}") from error
    with handle:
        for number, line in enumerate(handle, 1):
            if not line.strip():
                continue
            try:
                row = json.loads(line)
            except ValueError as error:
                raise InputError(f"{path}:{number}: invalid JSON: {error}") from error
            if not isinstance(row, dict) or "out" not in row or "in" not in row:
                raise InputError(f"{path}:{number}: survey row needs 'out' and 'in'")
            rows.append(row)
    return rows


def index_survey(rows):
    index = {}
    for row in rows:
        key = (row["out"], row["in"])
        if key in index:
            raise InputError(f"duplicate survey pair {key[0]}--{key[1]}")
        index[key] = row
    return index


def chosen(row):
    """The selected plan is the first candidate row."""
    plans = row.get("rows") or []
    return plans[0] if plans else None


def plan_status(row):
    """('PLANNED'|'REFUSED'|'EMPTY'|'NONE', chosen)."""
    if row.get("refusal"):
        return "REFUSED", chosen(row)
    plan = chosen(row)
    if plan is None:
        return "EMPTY", None
    if str(plan.get("technique") or "").upper() in NO_PLAN_TECHNIQUES:
        return "NONE", plan
    return "PLANNED", plan


def empty_reason_code(row):
    """Typed E_* reason for a non-PLANNED survey row; None when planned. Reporting only:
    no gate or threshold reads this. Derived from the survey producer's own fields
    (PlanSurveyCli/PlanSurvey): `error` rows, the WAITING_ON_ANALYSIS refusal written for a
    missing analysis file, `generated` vs admitted `rows` (generated > 0 with no admitted row
    means every candidate was pruned in scoring), a NONE/empty technique row, and the refusal
    reason head otherwise. Head matching upper-cases first, so a lowercase refusal still gets
    a code here while the holdout `untyped_empty` count keeps its case-sensitive rule."""
    status, _plan = plan_status(row)
    if status == "PLANNED":
        return None
    if row.get("error"):
        return "E_SURVEY_ERROR"
    head = str(row.get("refusal") or "").split(":")[0].strip().upper()
    if head == "WAITING_ON_ANALYSIS":
        return "E_MISSING_ANALYSIS"
    if status == "NONE":
        return "E_NONE_PLAN"
    if not (row.get("rows") or []):
        generated = number(row.get("generated"))
        if generated is not None and generated > 0:
            return "E_ALL_CANDIDATES_PRUNED"
        if generated is not None:
            return "E_NO_CANDIDATES_GENERATED"
        if re.fullmatch(r"[A-Z][A-Z_0-9]*", head):
            return f"E_REFUSED_{head}"
        return "E_EMPTY_NO_DETAIL"
    if re.fullmatch(r"[A-Z][A-Z_0-9]*", head):
        return f"E_REFUSED_{head}"
    return "E_REFUSED_NO_DETAIL"


def number(value):
    return float(value) if isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value) else None


def metric_value(plan, name):
    if name in ("overlapMs", "total", "fit"):
        return number(plan.get(name))
    return number((plan.get("parts") or {}).get(name))


def is_aloop(plan):
    return plan is not None and (number((plan.get("parts") or {}).get("outLoop")) or 0.0) >= 0.5


def summarize_survey(rows):
    techniques, status_counts = {}, {}
    empty_reasons = {}
    aloops_by_track, bloops = {}, 0
    values = {name: [] for name in TAIL_METRICS}
    planned = 0
    for row in rows:
        status, plan = plan_status(row)
        status_counts[status] = status_counts.get(status, 0) + 1
        code = empty_reason_code(row)
        if code is not None:
            empty_reasons[code] = empty_reasons.get(code, 0) + 1
        if status != "PLANNED":
            continue
        planned += 1
        technique = str(plan.get("technique"))
        techniques[technique] = techniques.get(technique, 0) + 1
        if is_aloop(plan):
            aloops_by_track.setdefault(row["out"], []).append(row["in"])
        if (number((plan.get("parts") or {}).get("inLoop")) or 0.0) >= 0.5:
            bloops += 1
        for name in TAIL_METRICS:
            value = metric_value(plan, name)
            if value is not None:
                values[name].append(value)
    tails = {}
    for name, (direction, _, _) in TAIL_METRICS.items():
        stats = tail_stats(values[name])
        if stats is not None:
            tails[name] = {"direction_worse": direction, "worst_tail": worst_tail(stats, direction), **stats}
    total = len(rows)
    return {
        "coverage": {"planned": planned, "total": total, "ratio": (planned / total) if total else 0.0,
                     "refused": status_counts.get("REFUSED", 0), "empty": status_counts.get("EMPTY", 0),
                     "none": status_counts.get("NONE", 0)},
        "empty_reason_codes": dict(sorted(empty_reasons.items())),
        "technique_distribution": dict(sorted(techniques.items(), key=lambda kv: (-kv[1], kv[0]))),
        "a_loops": {"total": sum(len(v) for v in aloops_by_track.values()),
                    "by_track": {k: len(v) for k, v in sorted(aloops_by_track.items())}, "b_loops_info": bloops},
        "tails": tails,
    }


def is_long_sweep(plan, threshold_ms):
    if plan is None:
        return False
    tag = " ".join(str(plan.get(k, "")) for k in ("technique", "recipe", "kind", "tags")).lower()
    if "longsweep" in tag or "long_sweep" in tag:
        return True
    overlap = number(plan.get("overlapMs"))
    return overlap is not None and overlap >= threshold_ms


def compare_surveys(baseline_rows, candidate_rows, tolerances=None, controls=None, long_sweep_ms=None):
    """General-invariant comparison.  Returns {"flags", "gates", "failed", "warnings", ...}.

    flags: pair/track level findings (severity FAIL|WARN).  gates: aggregate
    pass/fail decisions.  controls: set of control track ids (synthetic fixtures).
    """
    tol = dict(DEFAULT_TOLERANCES)
    tol.update(tolerances or {})
    controls = set(controls or ())
    long_sweep_ms = tol["long_sweep_ms"] if long_sweep_ms is None else long_sweep_ms
    base, cand = index_survey(baseline_rows), index_survey(candidate_rows)
    flags = []

    def flag(kind, severity, detail, **extra):
        flags.append({"kind": kind, "severity": severity, "detail": detail, **extra})

    compared = new_refusals = collapses = control_pairs = sweep_pairs = control_viol = 0
    for key in sorted(base):
        b_row = base[key]
        pair = f"{key[0]}--{key[1]}"
        c_row = cand.get(key)
        b_status, b_plan = plan_status(b_row)
        if c_row is None:
            flag("MISSING_PAIR", "FAIL", f"{pair} is absent from the candidate survey", pair=pair)
            continue
        c_status, c_plan = plan_status(c_row)
        compared += 1
        is_control = key[0] in controls or key[1] in controls
        is_sweep = b_status == "PLANNED" and is_long_sweep(b_plan, long_sweep_ms)
        control_pairs += is_control
        sweep_pairs += is_sweep
        if b_status == "PLANNED" and c_status != "PLANNED":
            new_refusals += 1
            why = c_row.get("refusal") or c_status
            flag("NEW_REFUSAL", "FAIL", f"{pair} was planned and is now {c_status} ({why})", pair=pair,
                 reason_code=empty_reason_code(c_row))
            control_viol += is_control or is_sweep
            continue
        if b_status != "PLANNED" or c_status != "PLANNED":
            continue
        gained_aloop = is_aloop(c_plan) and not is_aloop(b_plan)
        if gained_aloop:
            flag("ALOOP_GAINED", "WARN", f"{pair} gained an A-loop", pair=pair)
        b_ov, c_ov = number(b_plan.get("overlapMs")), number(c_plan.get("overlapMs"))
        collapsed = (b_ov is not None and c_ov is not None and c_ov <= tol["collapse_ratio"] * b_ov
                     and b_ov - c_ov >= tol["collapse_min_drop_ms"])
        if collapsed:
            collapses += 1
            flag("OVERLAP_COLLAPSE", "WARN", f"{pair} overlap {b_ov:.0f} -> {c_ov:.0f} ms", pair=pair,
                 baseline_ms=b_ov, candidate_ms=c_ov)
        if is_control or is_sweep:
            problems = []
            if gained_aloop:
                problems.append("gained an A-loop")
            if collapsed:
                problems.append("overlap collapsed")
            if problems:
                control_viol += 1
                flag("CONTROL_REGRESSION", "FAIL",
                     f"{'long-sweep' if is_sweep else 'fixture'} control {pair}: {', '.join(problems)}", pair=pair)

    extra_pairs = sorted(set(cand) - set(base))
    base_sum, cand_sum = summarize_survey(baseline_rows), summarize_survey(candidate_rows)
    gates = []

    def gate(gate_id, passed, detail, severity="FAIL"):
        gates.append({"id": gate_id, "status": "PASS" if passed else severity, "detail": detail})

    missing = sum(1 for f in flags if f["kind"] == "MISSING_PAIR")
    gate("pair_coverage", missing == 0, f"{compared}/{len(base)} baseline pairs present in candidate"
         + (f"; {len(extra_pairs)} extra candidate pairs" if extra_pairs else ""))
    gate("coverage_not_reduced", cand_sum["coverage"]["planned"] >= base_sum["coverage"]["planned"],
         f"planned {base_sum['coverage']['planned']} -> {cand_sum['coverage']['planned']} of {cand_sum['coverage']['total']}")
    gate("no_new_refusals", new_refusals == 0, f"{new_refusals} pair(s) planned in baseline but refused/empty/NONE in candidate")
    b_al, c_al = base_sum["a_loops"]["total"], cand_sum["a_loops"]["total"]
    gate("aloop_total", c_al <= b_al + tol["aloop_total"],
         f"A-loops {b_al} -> {c_al} (tolerance +{tol['aloop_total']})")
    per_track = {}
    for track in sorted(set(base_sum["a_loops"]["by_track"]) | set(cand_sum["a_loops"]["by_track"])):
        before = base_sum["a_loops"]["by_track"].get(track, 0)
        after = cand_sum["a_loops"]["by_track"].get(track, 0)
        per_track[track] = {"baseline": before, "candidate": after, "delta": after - before}
        if after - before > tol["aloop_track"]:
            flag("ALOOP_TRACK_INCREASE", "FAIL", f"track {track} A-loops {before} -> {after} (tolerance +{tol['aloop_track']})", track=track)
    bad_tracks = [t for t, v in per_track.items() if v["delta"] > tol["aloop_track"]]
    gate("aloop_per_track", not bad_tracks, f"{len(bad_tracks)} track(s) over +{tol['aloop_track']}: {bad_tracks[:6]}")
    fraction = collapses / compared if compared else 0.0
    gate("overlap_collapse", fraction <= tol["collapse_max_fraction"],
         f"{collapses}/{compared} pairs collapsed ({fraction:.1%}; allowed {tol['collapse_max_fraction']:.0%})")
    tail_delta, tail_bad = {}, []
    for name, (direction, kind, limit) in TAIL_METRICS.items():
        if kind is None or limit is None or name not in base_sum["tails"] or name not in cand_sum["tails"]:
            continue
        b_t, c_t = base_sum["tails"][name], cand_sum["tails"][name]
        for label, b_val, c_val in (("p50", b_t["p50"], c_t["p50"]), ("worst_tail", b_t["worst_tail"], c_t["worst_tail"])):
            worse_by = (b_val - c_val) if direction == "lower" else (c_val - b_val)
            allowed = limit * abs(b_val) if kind == "rel" else limit
            tail_delta[f"{name}.{label}"] = {"baseline": b_val, "candidate": c_val, "worse_by": worse_by, "allowed": allowed}
            if worse_by > allowed + 1e-12:
                tail_bad.append(f"{name}.{label} {b_val:.4g} -> {c_val:.4g}")
                flag("TAIL_REGRESSION", "FAIL", f"{name} {label} worsened {b_val:.4g} -> {c_val:.4g} (allowed {allowed:.4g})", metric=name)
    gate("worst_tails", not tail_bad, "; ".join(tail_bad) if tail_bad else "p50 and worst-tail within tolerance")
    if control_pairs + sweep_pairs == 0:
        gates.append({"id": "controls", "status": "WARN", "detail": "no fixture or long-sweep control pairs in this survey"})
    else:
        gate("controls", control_viol == 0,
             f"{control_viol} violation(s) over {control_pairs} fixture-control and {sweep_pairs} long-sweep pairs")
    failed = [g["id"] for g in gates if g["status"] == "FAIL"]
    warnings = [g["id"] for g in gates if g["status"] == "WARN"]
    return {
        "compared_pairs": compared, "baseline": base_sum, "candidate": cand_sum,
        "a_loop_delta_per_track": per_track, "tail_delta": tail_delta,
        "flags": flags, "gates": gates, "failed": failed, "warnings": warnings,
        "tolerances": tol, "extra_candidate_pairs": len(extra_pairs),
    }


# --------------------------------------------------------------------------- renders

def norm_key(key):
    return re.sub(r"[^a-z0-9]", "", str(key).lower())


def collect_numbers(obj, wanted):
    """All finite numbers under keys whose normalised name is in `wanted`, at any depth."""
    found = []
    if isinstance(obj, dict):
        for key, value in obj.items():
            if norm_key(key) in wanted:
                if number(value) is not None:
                    found.append(float(value))
                    continue
                if isinstance(value, list):
                    found.extend(float(v) for v in value if number(v) is not None)
                    continue
            found.extend(collect_numbers(value, wanted))
    elif isinstance(obj, list):
        for item in obj:
            found.extend(collect_numbers(item, wanted))
    return found


def collect_strings(obj, wanted):
    found = []
    if isinstance(obj, dict):
        for key, value in obj.items():
            if norm_key(key) in wanted and isinstance(value, str):
                found.append(value)
            else:
                found.extend(collect_strings(value, wanted))
    elif isinstance(obj, list):
        for item in obj:
            found.extend(collect_strings(item, wanted))
    return found


def read_native_metrics(render_dir):
    """Native acoustic metrics from plan.json's final acousticVerification (fallback: other non-verifier JSONs)."""
    plan_path = render_dir / "plan.json"
    if plan_path.is_file():
        try:
            plan_doc = json.loads(plan_path.read_text(encoding="utf-8"))
            av = plan_doc.get("acousticVerification") if isinstance(plan_doc, dict) else None
            if isinstance(av, dict) and isinstance(av.get("metrics"), dict):
                m = av["metrics"]
                dip_v = number(m.get("energyDipLu"))
                spike_v = number(m.get("energySpikeLu"))
                peak_v = number(m.get("truePeakDbtp"))
                kick_v = number(m.get("kickLagMs"))
                verdict_v = av.get("verdict")
                return {
                    "energyDipLu": dip_v,
                    "energySpikeLu": spike_v,
                    "truePeakDbtp": peak_v,
                    "kickLagMs": kick_v,
                    "verdict": verdict_v.upper() if isinstance(verdict_v, str) else None,
                }
        except ValueError:
            pass
    names = ["plan.json", "geometry.json"]
    names += sorted(p.name for p in render_dir.glob("*.json") if p.name not in names and "verif" not in p.name.lower())
    docs = []
    for name in names:
        path = render_dir / name
        if path.is_file():
            try:
                docs.append(json.loads(path.read_text(encoding="utf-8")))
            except ValueError:
                continue
    dip = [v for d in docs for v in collect_numbers(d, {"energydiplu", "diplu"})]
    spike = [v for d in docs for v in collect_numbers(d, {"energyspikelu", "spikelu"})]
    peak = [v for d in docs for v in collect_numbers(d, {"truepeakdbtp", "mastertruepeakdbtp"})]
    kick = [v for d in docs for v in collect_numbers(d, {"kicklagms"})]
    verdicts = [s for d in docs for s in collect_strings(d, {"verdict"})]
    return {
        "energyDipLu": min(dip) if dip else None,
        "energySpikeLu": max(spike) if spike else None,
        "truePeakDbtp": max(peak) if peak else None,
        "kickLagMs": max(kick, key=abs) if kick else None,
        "verdict": verdicts[0].upper() if verdicts else None,
    }


def parse_json_tail(text):
    """The last top-level JSON object in `text` (verifiers may log before it)."""
    for start in [m.start() for m in re.finditer(r"^\{", text, re.M)][::-1]:
        try:
            value = json.loads(text[start:])
            if isinstance(value, dict):
                return value
        except ValueError:
            continue
    try:
        value = json.loads(text)
        return value if isinstance(value, dict) else None
    except ValueError:
        return None


def run_independent_verifier(render_dir, wav_dir=None, verifier=DEFAULT_VERIFIER, args_template=DEFAULT_VERIFIER_ARGS, timeout=600):
    """Run verify_pcm_independent.py on one `<out>--<in>` render directory.

    The default template matches its CLI (--out-wav --in-wav --transition-wav
    --plan [--geometry]); source WAVs come from `<wav_dir>/<id>.wav`.  It prints
    one JSON report with a `status` of PASS/FAIL/AMBIGUOUS (exit 0/1/2) and
    `metrics` holding out/in lag in ms and the post-handover A residual in dB.
    --verifier-args overrides the template; placeholders: {dir} {wav} {plan}
    {geometry} {wavdir} {outwav} {inwav}.  Returns {"status": PASS|FAIL|AMBIGUOUS|
    UNAVAILABLE|ERROR, "worstOnsetLagMs", "worstResidual"}.
    """
    render_dir, verifier = Path(render_dir), Path(verifier)
    unavailable = {"status": "UNAVAILABLE", "worstOnsetLagMs": None, "worstResidual": None}
    if not verifier.is_file():
        return {**unavailable, "detail": f"{verifier.name} not found"}
    out_id, _, in_id = render_dir.name.partition("--")
    mapping = {"dir": str(render_dir), "wav": str(render_dir / "transition.wav"), "plan": str(render_dir / "plan.json"),
               "geometry": str(render_dir / "geometry.json"), "wavdir": str(wav_dir or ""),
               "outwav": str(Path(wav_dir or ".") / f"{out_id}.wav"), "inwav": str(Path(wav_dir or ".") / f"{in_id}.wav")}
    if ("{outwav}" in args_template or "{inwav}" in args_template) and not wav_dir:
        return {**unavailable, "detail": "verifier needs the source wavs: pass --wav-dir"}
    try:
        args = [part.format(**mapping) for part in shlex.split(args_template)]
    except (KeyError, IndexError, ValueError) as error:
        return {**unavailable, "status": "ERROR", "detail": f"bad --verifier-args: {error}"}
    for flag in ("--geometry",):  # optional input: drop it when the render has none
        if flag in args and args.index(flag) + 1 < len(args) and not Path(args[args.index(flag) + 1]).is_file():
            at = args.index(flag)
            del args[at:at + 2]
    needed = [Path(a) for f, a in zip(args, args[1:]) if f in ("--out-wav", "--in-wav", "--transition-wav", "--plan")]
    absent = [str(p) for p in needed if not p.is_file()]
    if absent:
        return {**unavailable, "detail": f"missing verifier inputs: {absent}"}
    try:
        proc = subprocess.run([sys.executable, str(verifier), *args], capture_output=True, text=True, timeout=timeout, check=False)
    except (OSError, subprocess.SubprocessError) as error:
        return {**unavailable, "status": "ERROR", "detail": str(error)}
    return interpret_verifier_output(proc.stdout, proc.returncode, proc.stderr)


def interpret_verifier_output(stdout, returncode, stderr=""):
    payload = parse_json_tail(stdout)
    result = {"status": "ERROR", "worstOnsetLagMs": None, "worstResidual": None}
    if payload is None:
        result["detail"] = (stderr or stdout or "no JSON output").strip()[:200]
        if returncode == 1:
            result["status"] = "FAIL"
        return result
    verdicts = collect_strings(payload, {"verdict", "status", "result", "overallverdict"})
    verdict = next((v.upper() for v in verdicts if v.upper() in {"PASS", "PASSED", "FAIL", "FAILED", "AMBIGUOUS"}), None)
    if verdict is not None:
        result["status"] = {"PASSED": "PASS", "FAILED": "FAIL"}.get(verdict, verdict)
    elif returncode == 0:
        result["status"] = "PASS"
    elif returncode == 1:
        result["status"] = "FAIL"
    onset, residual = [], []

    def walk(obj):
        if isinstance(obj, dict):
            for key, value in obj.items():
                name = norm_key(key)
                if name in ("tolerances", "reasons", "ambiguousreasons"):
                    continue  # limits and prose, not measurements
                if number(value) is not None:
                    if "lag" in name and name.endswith("ms"):  # out_lag_ms, in_lag_ms, worstOnsetLagMs ...
                        onset.append(abs(float(value)))
                    elif "residual" in name:  # dB (higher is worse) or ms
                        residual.append(float(value))
                else:
                    walk(value)
        elif isinstance(obj, list):
            for item in obj:
                walk(item)

    walk(payload)
    result["worstOnsetLagMs"] = max(onset) if onset else None
    result["worstResidual"] = max(residual) if residual else None
    return result


def classify_render(out_id, in_id, members):
    names = []
    for name in SPLIT_NAMES:
        hit = [t in members[name] for t in (out_id, in_id)]
        if all(hit):
            names.append(name)
        elif any(hit):
            names.append("mixed:" + name)
    if len(names) == 1 and not names[0].startswith("mixed:"):
        return names[0]
    if not names:
        return "unknown"
    return "mixed"


def audit_renders(renders_dir, wav_dir=None, members=None, limits=None, verifier=DEFAULT_VERIFIER,
                  verifier_args=DEFAULT_VERIFIER_ARGS, max_kick_lag_ms=None, run_verifier=True):
    limits = {**DEFAULT_LIMITS, **(limits or {})}
    root = Path(renders_dir)
    if not root.is_dir():
        raise InputError(f"renders dir not found: {root}")
    members = members or {name: set() for name in SPLIT_NAMES}
    entries, flags = [], []
    for directory in sorted(p for p in root.iterdir() if p.is_dir() and "--" in p.name):
        out_id, in_id = directory.name.split("--", 1)
        entry = {"pair": directory.name, "split": classify_render(out_id, in_id, members),
                 "has_wav": (directory / "transition.wav").is_file(), "has_plan": (directory / "plan.json").is_file(),
                 "has_geometry": (directory / "geometry.json").is_file()}
        entry["native"] = read_native_metrics(directory)
        if wav_dir:
            missing = [t for t in (out_id, in_id) if not (Path(wav_dir) / f"{t}.wav").is_file()]
            if missing:
                entry["missing_source_wav"] = missing
                flags.append({"kind": "SOURCE_WAV_MISSING", "severity": "WARN", "pair": directory.name, "detail": f"missing {missing}"})
        if entry["has_wav"] and run_verifier:
            entry["independent"] = run_independent_verifier(directory, wav_dir, verifier, verifier_args)
        entries.append(entry)

        def bad(kind, detail, severity="FAIL"):
            flags.append({"kind": kind, "severity": severity, "pair": directory.name, "detail": detail})

        if not entry["has_wav"]:
            bad("RENDER_INCOMPLETE", "transition.wav missing")
        native = entry["native"]
        if native["truePeakDbtp"] is not None and native["truePeakDbtp"] > limits["truePeakDbtp"]:
            bad("TRUE_PEAK", f"{native['truePeakDbtp']:.2f} dBTP > {limits['truePeakDbtp']}")
        if native["energyDipLu"] is not None and native["energyDipLu"] < limits["dipLu"]:
            bad("ENERGY_DIP", f"{native['energyDipLu']:+.2f} LU < {limits['dipLu']}")
        if native["energySpikeLu"] is not None and native["energySpikeLu"] > limits["spikeLu"]:
            bad("ENERGY_SPIKE", f"{native['energySpikeLu']:+.2f} LU > {limits['spikeLu']}")
        if max_kick_lag_ms is not None and native["kickLagMs"] is not None and abs(native["kickLagMs"]) > max_kick_lag_ms:
            bad("KICK_LAG", f"{native['kickLagMs']:.1f} ms > {max_kick_lag_ms}")
        if native["verdict"] is None:
            bad("NATIVE_VERDICT_MISSING", "no native verdict recorded", "WARN")
        elif native["verdict"] not in PASS_VERDICTS:
            bad("NATIVE_VERDICT", f"native verdict {native['verdict']}")
        independent = entry.get("independent")
        if independent:
            if independent["status"] == "FAIL":
                bad("PCM_VERIFIER_FAIL", "independent PCM verifier FAIL")
            elif independent["status"] == "AMBIGUOUS":
                bad("PCM_VERIFIER_AMBIGUOUS", "independent PCM verifier AMBIGUOUS", "WARN")
            elif independent["status"] in ("ERROR", "UNAVAILABLE"):
                bad("PCM_VERIFIER_" + independent["status"], independent.get("detail", ""), "WARN")
        if entry["split"] == "mixed":
            bad("SPLIT_MIXED", "render pairs tracks from different splits", "FAIL")

    def aggregate(subset):
        out = {"renders": len(subset)}
        for label, getter in (("energyDipLu", lambda e: e["native"]["energyDipLu"]), ("energySpikeLu", lambda e: e["native"]["energySpikeLu"]),
                              ("truePeakDbtp", lambda e: e["native"]["truePeakDbtp"]), ("kickLagMs", lambda e: e["native"]["kickLagMs"]),
                              ("independentWorstOnsetLagMs", lambda e: (e.get("independent") or {}).get("worstOnsetLagMs")),
                              ("independentWorstResidual", lambda e: (e.get("independent") or {}).get("worstResidual"))):
            values = [getter(e) for e in subset]
            if label == "kickLagMs":
                values = [abs(v) for v in values if v is not None]
            stats = tail_stats([v for v in values if v is not None])
            if stats:
                out[label] = stats
        verdicts, native_verdicts = {}, {}
        for e in subset:
            key = (e.get("independent") or {}).get("status", "NOT_RUN")
            verdicts[key] = verdicts.get(key, 0) + 1
            nv = e["native"]["verdict"] or "UNKNOWN"
            native_verdicts[nv] = native_verdicts.get(nv, 0) + 1
        out["independent_verdicts"] = dict(sorted(verdicts.items()))
        out["native_verdicts"] = dict(sorted(native_verdicts.items()))
        return out

    by_split = {}
    for name in sorted({e["split"] for e in entries}):
        by_split[name] = aggregate([e for e in entries if e["split"] == name])
    return {"renders_dir": str(root), "count": len(entries), "limits": limits, "overall": aggregate(entries),
            "by_split": by_split, "flags": flags, "entries": entries,
            "failed": sorted({f["kind"] for f in flags if f["severity"] == "FAIL"}),
            "warnings": sorted({f["kind"] for f in flags if f["severity"] == "WARN"})}


# --------------------------------------------------------------------------- holdout

def evaluate_holdout(rows, members):
    """Separate unseen-holdout evaluation.  Leakage -> hard failure."""
    holdout = members["unseen_holdout"]
    leaks = []
    for row in rows:
        for side in ("out", "in"):
            track = row[side]
            if track in members["regression"] or track in members["development"]:
                leaks.append({"pair": f"{row['out']}--{row['in']}", "track": track, "found_in": [
                    n for n in ("regression", "development") if track in members[n]]})
            elif track not in holdout:
                leaks.append({"pair": f"{row['out']}--{row['in']}", "track": track, "found_in": ["not_in_unseen_holdout"]})
    summary = summarize_survey(rows)
    cov = summary["coverage"]
    # Reasons only: a holdout pair must never be named in a report someone could tune against.
    reasons = {}
    untyped = 0
    for row in rows:
        if plan_status(row)[0] == "PLANNED":
            continue
        reason = str(row.get("refusal") or "").split(":")[0].strip()
        if re.fullmatch(r"[A-Z][A-Z_]+", reason):
            reasons[reason] = reasons.get(reason, 0) + 1
        else:
            untyped += 1
    return {"status": "EVALUATED", "abstain_reasons": dict(sorted(reasons.items())), "untyped_empty": untyped,
            "pairs": len(rows), "tracks": sorted({r[s] for r in rows for s in ("out", "in")}),
            "leaks": leaks, "leakage_free": not leaks, "tuning_forbidden": True,
            "refusals_or_empty": cov["refused"] + cov["empty"] + cov["none"], **summary}


# --------------------------------------------------------------------------- orchestration

def build_report(args_ns):
    """Run everything requested and return (report, exit_code)."""
    report = {"scope": SCOPE_BANNER, "tool": "run_regression.py", "schema_version": SCHEMA_VERSION, "gates": []}
    gates = report["gates"]
    exit_code = EXIT_OK

    def gate(gate_id, status, detail):
        gates.append({"id": gate_id, "status": status, "detail": detail})

    splits_doc = load_json(args_ns.splits)
    validation = validate_splits(splits_doc)
    report["splits"] = {"path": str(args_ns.splits), "ok": validation["ok"], "counts": validation["counts"],
                        "errors": validation["errors"], "leaks": validation["leaks"]}
    if not validation["ok"]:
        gate("split_disjointness", "FAIL", "; ".join(validation["errors"][:4]))
        report["unseen_holdout_status"] = "BLOCKED_BY_INVALID_MANIFEST"
        report["verdict"] = "FAIL"
        report["exit_code"] = EXIT_INVALID
        return report, EXIT_INVALID
    gate("split_disjointness", "PASS", f"development/regression/unseen_holdout pairwise disjoint; counts {validation['counts']}")
    members = split_members(splits_doc)
    controls = control_tracks(splits_doc)

    tolerances = {k: v for k, v in {
        "aloop_total": args_ns.aloop_tolerance_total, "aloop_track": args_ns.aloop_tolerance_track,
        "collapse_max_fraction": args_ns.collapse_max_fraction}.items() if v is not None}

    if args_ns.candidate and not args_ns.baseline:
        raise InputError("--candidate needs --baseline")
    if args_ns.baseline and not args_ns.candidate:
        raise InputError("--baseline needs --candidate")
    if args_ns.baseline:
        base_rows, cand_rows = load_survey(args_ns.baseline), load_survey(args_ns.candidate)
        regression_ids = members["regression"]
        stray = sorted({r[s] for r in base_rows + cand_rows for s in ("out", "in")} - regression_ids)
        if stray:
            # Surveys of other splits must not be passed off as regression evidence.
            report["splits"]["survey_tracks_outside_regression_split"] = stray
            gate("survey_in_regression_split", "FAIL", f"{len(stray)} survey track(s) not in the regression split: {stray[:6]}")
            exit_code = max(exit_code, EXIT_INVALID if set(stray) & members["unseen_holdout"] else EXIT_GATE)
        comparison = compare_surveys(base_rows, cand_rows, tolerances, controls)
        report["comparison"] = comparison
        gates.extend(comparison["gates"])
    if args_ns.renders_dir:
        renders = audit_renders(args_ns.renders_dir, args_ns.wav_dir, members, verifier=args_ns.verifier,
                                verifier_args=args_ns.verifier_args, max_kick_lag_ms=args_ns.max_kick_lag_ms,
                                run_verifier=not args_ns.no_verifier)
        report["renders"] = renders
        gate("render_safety", "FAIL" if renders["failed"] else "PASS",
             f"{renders['count']} renders; failing kinds {renders['failed']}" if renders["failed"] else f"{renders['count']} renders within limits")
        if renders["warnings"]:
            gate("render_warnings", "WARN", f"warning kinds {renders['warnings']}")
        if renders["count"] == 0:
            gate("render_presence", "WARN", "renders dir holds no <out>--<in> subdirectories")
        if "SPLIT_MIXED" in renders["failed"] and any(
                e["split"] == "mixed" for e in renders["entries"]):
            exit_code = max(exit_code, EXIT_INVALID)
    elif args_ns.wav_dir:
        gate("wav_dir_unused", "WARN", "--wav-dir given without --renders-dir")
    if args_ns.holdout_survey:
        holdout = evaluate_holdout(load_survey(args_ns.holdout_survey), members)
        report["unseen_holdout"] = holdout
        report["unseen_holdout_status"] = "EVALUATED" if holdout["leakage_free"] else "LEAKAGE_DETECTED"
        if not holdout["leakage_free"]:
            gate("holdout_leakage", "FAIL", f"{len(holdout['leaks'])} holdout survey track(s) outside unseen_holdout")
            exit_code = EXIT_INVALID
        else:
            gate("holdout_leakage", "PASS", "every holdout survey track belongs to unseen_holdout only")
        gate("holdout_verdicts", "PASS" if holdout["untyped_empty"] == 0 else "FAIL",
             f"{holdout['coverage']['planned']}/{holdout['coverage']['total']} holdout pairs planned, "
             f"abstained {holdout['abstain_reasons'] or 'none'}, without a reason {holdout['untyped_empty']}")
    else:
        report["unseen_holdout_status"] = HOLDOUT_NOT_RUN
    return finalize(report, exit_code, args_ns.strict)


def finalize(report, exit_code, strict=False):
    statuses = [g["status"] for g in report["gates"]]
    failed = "FAIL" in statuses or (strict and "WARN" in statuses)
    if failed and exit_code == EXIT_OK:
        exit_code = EXIT_GATE
    report["strict"] = bool(strict)
    report["verdict"] = "PASS" if exit_code == EXIT_OK else "FAIL"
    report["exit_code"] = exit_code
    return report, exit_code


def fmt(value, digits=3):
    if value is None:
        return "-"
    if isinstance(value, float):
        return f"{value:.{digits}g}"
    return str(value)


def tail_table(tails):
    lines = ["| metric | n | min | p05 | p50 | p90 | p95 | max | worse when |", "|---|---|---|---|---|---|---|---|---|"]
    for name, s in tails.items():
        lines.append(f"| {name} | {s['n']} | {fmt(s['min'])} | {fmt(s['p05'])} | {fmt(s['p50'])} | {fmt(s['p90'])} | "
                     f"{fmt(s['p95'])} | {fmt(s['max'])} | {s['direction_worse']} |")
    return lines


def survey_md(title, summary):
    cov = summary["coverage"]
    reasons = summary.get("empty_reason_codes") or {}
    reasons_text = f"; empty reasons {', '.join(f'{k} {v}' for k, v in reasons.items())}" if reasons else ""
    lines = [f"### {title}", "",
             f"- Coverage: **{cov['planned']}/{cov['total']}** planned ({cov['ratio']:.1%}); refused {cov['refused']}, "
             f"empty {cov['empty']}, NONE {cov['none']}{reasons_text}",
             f"- A-loops: **{summary['a_loops']['total']}** (B-loops, info: {summary['a_loops']['b_loops_info']})",
             "- Techniques: " + (", ".join(f"{k} {v}" for k, v in summary["technique_distribution"].items()) or "-"), ""]
    lines += tail_table(summary["tails"]) if summary["tails"] else ["(no tail metrics)"]
    return lines + [""]


def render_markdown(report):
    lines = ["# Android automix regression report", "", f"> **Scope: {report['scope']}**", "",
             f"**Verdict: {report['verdict']}** (exit {report['exit_code']}{', strict' if report.get('strict') else ''})", "",
             "## Gates", "", "| gate | status | detail |", "|---|---|---|"]
    for g in report["gates"]:
        lines.append(f"| {g['id']} | {g['status']} | {str(g['detail']).replace('|', '/')} |")
    split = report["splits"]
    lines += ["", "## Dataset splits", "", f"- Manifest: `{split['path']}` ok={split['ok']} counts={split['counts']}"]
    for error in split["errors"]:
        lines.append(f"- ERROR: {error}")
    lines.append(f"- unseen_holdout_status: `{report['unseen_holdout_status']}`")
    comparison = report.get("comparison")
    if comparison:
        lines += ["", "## Regression survey (regression-only; NOT unseen holdout)", ""]
        lines += survey_md("Baseline", comparison["baseline"]) + survey_md("Candidate", comparison["candidate"])
        lines += ["### A-loop delta per track (baseline -> candidate)", ""]
        moved = {t: v for t, v in comparison["a_loop_delta_per_track"].items() if v["delta"]}
        lines += [f"- {t}: {v['baseline']} -> {v['candidate']} ({v['delta']:+d})" for t, v in moved.items()] or ["- no per-track change"]
        lines += ["", "### Pair flags", ""]
        shown = comparison["flags"][:60]
        lines += [f"- {f['severity']} {f['kind']}: {f['detail']}" for f in shown] or ["- none"]
        if len(comparison["flags"]) > len(shown):
            lines.append(f"- ... {len(comparison['flags']) - len(shown)} more in the JSON report")
    renders = report.get("renders")
    if renders:
        lines += ["", "## Renders", "", f"- `{renders['renders_dir']}`: {renders['count']} render(s)"]
        for name, agg in renders["by_split"].items():
            lines += [f"- split `{name}`: {agg['renders']} renders; independent {agg['independent_verdicts']}; native {agg['native_verdicts']}"]
            for label in ("energyDipLu", "energySpikeLu", "truePeakDbtp", "kickLagMs", "independentWorstOnsetLagMs", "independentWorstResidual"):
                if label in agg:
                    s = agg[label]
                    lines.append(f"  - {label}: p50 {fmt(s['p50'])}, p90 {fmt(s['p90'])}, p95 {fmt(s['p95'])}, min {fmt(s['min'])}, max {fmt(s['max'])}")
        lines += [f"- {f['severity']} {f['kind']} {f['pair']}: {f['detail']}" for f in renders["flags"][:40]]
    holdout = report.get("unseen_holdout")
    lines += ["", "## Unseen holdout (separate; tuning forbidden)", ""]
    if holdout:
        lines += [f"- leakage-free: {holdout['leakage_free']}; pairs {holdout['pairs']}; tracks {len(holdout['tracks'])}", ""]
        lines += survey_md("Holdout survey", holdout)
    else:
        lines.append(f"- status: `{report['unseen_holdout_status']}`")
    lines += ["", f"_{report['scope']}_", ""]
    return "\n".join(lines)


def parse_args(argv):
    parser = argparse.ArgumentParser(description="Android-host automix regression (stdlib only).")
    parser.add_argument("--splits", default=str(DEFAULT_SPLITS), help="dataset_splits.json manifest")
    parser.add_argument("--baseline", help="baseline survey JSONL (423-pair format)")
    parser.add_argument("--candidate", help="candidate survey JSONL")
    parser.add_argument("--renders-dir", help="directory of <out>--<in>/ renders")
    parser.add_argument("--wav-dir", help="source wav directory (<id>.wav)")
    parser.add_argument("--holdout-survey", help="unseen-holdout survey JSONL, evaluated separately")
    parser.add_argument("--out-json", help="write the machine-readable report here")
    parser.add_argument("--out-md", help="write the Markdown report here")
    parser.add_argument("--strict", action="store_true", help="CI mode: warnings also fail")
    parser.add_argument("--verifier", default=str(DEFAULT_VERIFIER), help="verify_pcm_independent.py path")
    parser.add_argument("--verifier-args", default=DEFAULT_VERIFIER_ARGS,
                        help="verifier argument template; placeholders {dir} {wav} {plan} {geometry} {wavdir}")
    parser.add_argument("--no-verifier", action="store_true", help="skip the independent PCM verifier")
    parser.add_argument("--max-kick-lag-ms", type=float, help="optional absolute kickLagMs gate (report-only otherwise)")
    parser.add_argument("--aloop-tolerance-total", type=int)
    parser.add_argument("--aloop-tolerance-track", type=int)
    parser.add_argument("--collapse-max-fraction", type=float)
    return parser.parse_args(argv)


def main(argv=None):
    args_ns = parse_args(sys.argv[1:] if argv is None else argv)
    try:
        report, code = build_report(args_ns)
    except InputError as error:
        print(f"run_regression: {error}", file=sys.stderr)
        return EXIT_INVALID
    if args_ns.out_json:
        Path(args_ns.out_json).write_text(json.dumps(report, indent=1, sort_keys=True) + "\n", encoding="utf-8")
    markdown = render_markdown(report)
    if args_ns.out_md:
        Path(args_ns.out_md).write_text(markdown, encoding="utf-8")
    print(f"{report['scope']}\nverdict={report['verdict']} exit={code} unseen_holdout_status={report['unseen_holdout_status']}")
    for g in report["gates"]:
        if g["status"] != "PASS" or args_ns.out_md is None:
            print(f"  [{g['status']}] {g['id']}: {g['detail']}")
    return code


if __name__ == "__main__":
    sys.exit(main())
