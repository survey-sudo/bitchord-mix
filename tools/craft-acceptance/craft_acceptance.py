#!/usr/bin/env python3
"""Repeatable host acceptance checks for Craft steps 1, 2, 3, 5 and 6.

Runs on cursor-pc against the real host CLI (`djmix-analysis`) and native renderer.
Real-corpus checks use the existing ~/gate/data WAV + an-craft analyses; controlled
clash/loop/drop fixtures are synthesized deterministically at runtime and driven
through the same real `--add-craft`, planner, compiler and native renderer.
No media models, no downloads, no audio written into git.
"""
from __future__ import annotations

import argparse
import copy
import hashlib
import json
import math
import os
import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

import craft_pcm as cp
import fixtures as fx


# ---------------------------------------------------------------------------
# Generic helpers
# ---------------------------------------------------------------------------

def clean_json(obj: Any) -> Any:
    if isinstance(obj, dict):
        return {str(k): clean_json(v) for k, v in obj.items()}
    if isinstance(obj, (list, tuple)):
        return [clean_json(v) for v in obj]
    if isinstance(obj, (np.floating, np.integer)):
        return obj.item()
    if isinstance(obj, float):
        if not math.isfinite(obj):
            return None
        return round(obj, 6)
    if isinstance(obj, Path):
        return str(obj)
    return obj


def write_json(path: Path, obj: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(clean_json(obj), indent=2, sort_keys=False), encoding="utf-8")


def run_cmd(cmd: Sequence[str], env: Dict[str, str], log_path: Path,
            timeout: int = 300) -> Tuple[int, str, str, float]:
    t0 = time.time()
    proc = subprocess.run([str(c) for c in cmd], env=env, text=True,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
    dt = time.time() - t0
    log_path.parent.mkdir(parents=True, exist_ok=True)
    log_path.write_text(
        "$ " + " ".join(str(c) for c in cmd) + "\n"
        + f"exit={proc.returncode} elapsed={dt:.2f}s\n--- stdout ---\n{proc.stdout}\n--- stderr ---\n{proc.stderr}\n",
        encoding="utf-8",
    )
    return proc.returncode, proc.stdout, proc.stderr, dt


def parse_add_craft_ms(stdout: str) -> Optional[int]:
    tokens = stdout.strip().split()
    for tok in reversed(tokens):
        if tok.endswith("ms"):
            try:
                return int(tok[:-2])
            except ValueError:
                return None
    return None


def add_craft(bin_path: Path, env: Dict[str, str], base_json: Path, wav: Path,
              out_json: Path, log_path: Path) -> Dict[str, Any]:
    rc, out, err, dt = run_cmd(
        [bin_path, "--add-craft", "--analysis", base_json, "--wav", wav, "--out", out_json],
        env, log_path, timeout=300,
    )
    ms = parse_add_craft_ms(out)
    result = {
        "rc": rc, "elapsed_sec": round(dt, 3), "extract_ms": ms,
        "stdout": out.strip(), "stderr": err.strip(), "out_json": str(out_json),
    }
    if rc != 0 or not out_json.is_file():
        result["error"] = "add-craft failed"
        return result
    craft = json.loads(out_json.read_text(encoding="utf-8")).get("craft")
    result["craft"] = craft
    return result


def render_pair(bin_path: Path, env: Dict[str, str], renderer: Path,
                out_json: Path, in_json: Path, out_wav: Path, in_wav: Path,
                out_dir: Path, pair_id: str, log_path: Path,
                candidate_rank: int = 1, mix_energy: int = 55) -> Dict[str, Any]:
    out_dir.mkdir(parents=True, exist_ok=True)
    cmd = [
        bin_path, "--audition-plan-driver", "--vc108", "--pair-id", pair_id,
        "--mix-energy", str(mix_energy), "--position-ms", "0",
        "--out-analysis", out_json, "--in-analysis", in_json,
        "--out-wav", out_wav, "--in-wav", in_wav,
        "--out-dir", out_dir, "--renderer", renderer,
        "--candidate-rank", str(candidate_rank),
    ]
    rc, out, err, dt = run_cmd(cmd, env, log_path, timeout=420)
    return {"rc": rc, "elapsed_sec": round(dt, 3), "stdout": out.strip(), "stderr": err.strip(),
            "out_dir": str(out_dir)}


def load_render_bundle(out_dir: Path) -> Dict[str, Any]:
    b: Dict[str, Any] = {"dir": str(out_dir)}
    for key, fname in [
        ("plan", "plan.json"), ("portfolio", "portfolio.json"), ("script", "script.json"),
        ("geometry", "geometry.json"), ("scorecard", "scorecard.json"), ("probe", "probe.json"),
    ]:
        p = out_dir / fname
        b[key] = json.loads(p.read_text(encoding="utf-8")) if p.is_file() else None
    return b


def render_expected_move(bin_path: Path, env: Dict[str, str], renderer: Path,
                         fixture: Dict[str, Any], out_json: Path, in_json: Path,
                         work_dir: Path, expected_move: Optional[str]) -> Dict[str, Any]:
    out_dir = work_dir / "render"
    pair_id = f"{fixture['out_id']}-{fixture['in_id']}"
    res = render_pair(bin_path, env, renderer, out_json, in_json,
                      fixture["out_wav"], fixture["in_wav"], out_dir, pair_id,
                      work_dir / "render-rank1.log", candidate_rank=1)
    if res["rc"] != 0:
        return {"render": res, "auto_selected": False, "selected_rank": None}
    plan = json.loads((out_dir / "plan.json").read_text(encoding="utf-8"))
    move = ((plan.get("choreography") or {}).get("craft") or {}).get("move")
    auto_selected = True if expected_move is None else (move == expected_move)
    selected_rank = 1
    if not auto_selected and expected_move is not None:
        portfolio = json.loads((out_dir / "portfolio.json").read_text(encoding="utf-8"))
        rank = None
        for i, cand in enumerate(portfolio.get("candidates") or []):
            m = ((cand.get("choreography") or {}).get("craft") or {}).get("move")
            if m == expected_move:
                rank = i + 1
                break
        if rank is not None:
            res = render_pair(bin_path, env, renderer, out_json, in_json,
                              fixture["out_wav"], fixture["in_wav"], out_dir, pair_id,
                              work_dir / f"render-rank{rank}.log", candidate_rank=rank)
            selected_rank = rank
    return {"render": res, "auto_selected": auto_selected, "selected_rank": selected_rank}


def craft_of(plan: Optional[Dict[str, Any]]) -> Optional[Dict[str, Any]]:
    if not plan:
        return None
    return (plan.get("choreography") or {}).get("craft")


def native_verifier_summary(scorecard: Optional[Dict[str, Any]]) -> Dict[str, Any]:
    if not scorecard:
        return {}
    av = scorecard.get("acousticVerification") or {}
    native = av.get("nativeVerifier") or {}
    metrics = native.get("metrics") or {}
    keep = {k: v for k, v in metrics.items() if k.startswith("craft") or k in (
        "dualVocalMs", "dualBassViolationMs", "energyDipLu", "energySpikeLu",
        "kickLagMs", "truePeakDbtp", "subBassDeltaDb", "localExcessRiseLu", "localExcessFallLu",
    )}
    return {
        "craftChecks": av.get("craftChecks"),
        "verdict": av.get("verdict"),
        "metrics": keep,
        "renderedAudioMetrics": scorecard.get("renderedAudioMetrics"),
    }


def beat_jitter_ms(analysis: Dict[str, Any], start_ms: float, end_ms: float) -> Optional[float]:
    beats = [float(b) for b in analysis.get("beatsMs") or [] if (start_ms - 10.0) <= float(b) <= (end_ms + 10.0)]
    if len(beats) < 4:
        return None
    gaps = [b - a for a, b in zip(beats, beats[1:])]
    med = sorted(gaps)[len(gaps) // 2]
    return max(abs(g - med) for g in gaps)


def audit_loop(loop: Dict[str, Any], analysis: Dict[str, Any]) -> Dict[str, Any]:
    craft = analysis.get("craft") or {}
    bars = int(loop.get("bars", 0))
    start_bar = int(loop.get("startBar", 0))
    start_ms = float(loop.get("startMs", 0))
    end_ms = float(loop.get("endMs", 0))
    phrase = int(craft.get("phraseOffset", 0))
    bpm = float(analysis.get("bpm", 0))
    duration_error = abs((end_ms - start_ms) - (240000.0 * bars / bpm)) if bpm > 1 else None
    jitter = beat_jitter_ms(analysis, start_ms, end_ms)
    beat_offset = int(loop.get("startBeatInBar", 0) or 0)
    beats_ms = analysis.get("beatsMs") or []
    half_beat_ms = min(240.0, 30000.0 / bpm) if bpm > 1 else 240.0
    beat_aligned = beat_offset > 0 and any(
        abs(float(b) - start_ms) <= 15.0 or 0.0 <= start_ms - float(b) <= half_beat_ms
        for b in beats_ms)
    checks = {
        "whole_bars_1_or_2": bars in (1, 2),
        "phrase_mod2": ((start_bar - phrase) % 2) == 0,
        "phrase_mod4_start": ((start_bar - phrase) % 4) == 0,
        "beat_aligned": beat_aligned,
        "vocal_closure_ge_0_65": float(loop.get("vocalClosure", 0)) >= 0.65,
        "beat_jitter_le_15ms": jitter is not None and jitter <= 15.0,
        "duration_within_15ms": duration_error is not None and duration_error <= 15.0,
    }
    return {
        "loop": loop,
        "phrase_offset": phrase,
        "beat_jitter_ms": jitter,
        "duration_error_ms": duration_error,
        "checks": checks,
        "pass_spec_boundary": checks["whole_bars_1_or_2"] and (checks["phrase_mod2"] or checks["beat_aligned"]) and
            checks["vocal_closure_ge_0_65"] and checks["beat_jitter_le_15ms"],
    }


def vocal_at_ms(vocal50: Sequence[float], ms: float) -> float:
    if not vocal50:
        return 0.0
    idx = int(math.floor(ms / 20.0))
    idx = max(0, min(len(vocal50) - 1, idx))
    return float(vocal50[idx])


def _load_wrap_seam_reference(out_dir: Path, wrap_times: Sequence[float],
                              sr: int) -> Optional[Dict[str, Any]]:
    """Load a straight-continuation seam reference emitted with the render.

    Preferred renderer/harness artifact: ``seam_reference.json`` with either
    per-wrap ``reference_transitions`` or ``wraps`` entries carrying
    ``reference_transition`` or a ``(prev, curr)`` pair; or an aligned
    straight-continuation reference waveform ``seam_reference.wav`` /
    ``transition_seam_ref.wav``.  An independent code path must generate it so
    a systematic seam bug cannot cancel itself.  Missing artifact stays None
    and the Craft 5 check fails closed.
    """
    for name in ("seam_reference.json", "wrap_seam_reference.json"):
        p = out_dir / name
        if not p.is_file():
            continue
        try:
            data = json.loads(p.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return None
        if not isinstance(data, dict):
            return None
        if isinstance(data.get("reference_transitions"), list):
            try:
                return {"reference_transitions": [float(v) for v in data["reference_transitions"]]}
            except (TypeError, ValueError):
                return None
        wraps = data.get("wraps")
        if isinstance(wraps, list):
            by_frame = {}
            by_time = {}
            try:
                for item in wraps:
                    if not isinstance(item, dict):
                        continue
                    if "frame" in item:
                        by_frame[int(item["frame"])] = item
                    if "time_sec" in item:
                        by_time[round(float(item["time_sec"]), 6)] = item
                transitions = []
                for t in wrap_times:
                    c = int(round(float(t) * sr))
                    item = by_frame.get(c) or by_time.get(round(float(t), 6))
                    if item is None:
                        return None
                    if item.get("reference_transition") is not None:
                        transitions.append(float(item["reference_transition"]))
                    elif item.get("prev") is not None and item.get("curr") is not None:
                        transitions.append(float(item["curr"]) - float(item["prev"]))
                    else:
                        return None
            except (TypeError, ValueError):
                return None
            return {"reference_transitions": transitions}
        if isinstance(data.get("reference_pairs"), list):
            return {"reference_pairs": data["reference_pairs"]}
        if data.get("straight_ref_wav"):
            wav_p = Path(str(data["straight_ref_wav"]))
            if not wav_p.is_absolute():
                wav_p = out_dir / wav_p
            if wav_p.is_file():
                try:
                    sr_r, ref_mono = cp.read_wav_mono(wav_p)
                except (OSError, ValueError):
                    return None
                if sr_r == sr:
                    return {"straight_ref": ref_mono.astype(np.float64)}
    for name in ("seam_reference.wav", "transition_seam_ref.wav"):
        p = out_dir / name
        if p.is_file():
            try:
                sr_r, ref_mono = cp.read_wav_mono(p)
            except (OSError, ValueError):
                return None
            if sr_r == sr:
                return {"straight_ref": ref_mono.astype(np.float64)}
    return None


def _wrap_splice_metrics(signal: np.ndarray, sr: int, wraps: Sequence[float],
                         seam_reference: Optional[Any] = None,
                         out_dir: Optional[Path] = None) -> Dict[str, Any]:
    ref_args: Optional[Dict[str, Any]] = None
    if isinstance(seam_reference, dict):
        ref_args = seam_reference
    elif seam_reference is not None:
        if isinstance(seam_reference, np.ndarray):
            ref_args = {"straight_ref": seam_reference}
        elif isinstance(seam_reference, (list, tuple)):
            ref_args = {"reference_transitions": list(seam_reference)}
    if ref_args is None and out_dir is not None:
        ref_args = _load_wrap_seam_reference(out_dir, wraps, sr)
    if ref_args is None:
        return cp.wrap_splice_discontinuity_metrics(signal, sr, wraps)
    return cp.wrap_splice_discontinuity_metrics(signal, sr, wraps, **ref_args)


def analyze_render(out_dir: Path, out_wav_path: Path, in_wav_path: Path,
                   out_analysis_path: Path, in_analysis_path: Path,
                   seam_reference: Optional[Any] = None) -> Dict[str, Any]:
    bundle = load_render_bundle(out_dir)
    plan = bundle["plan"]
    geometry = bundle["geometry"]
    script = bundle["script"]
    probe = bundle["probe"]
    result: Dict[str, Any] = {
        "plan_summary": {
            "recipeId": (plan or {}).get("recipeId"),
            "technique": ((plan or {}).get("choreography") or {}).get("technique"),
            "beatMatched": ((plan or {}).get("choreography") or {}).get("beatMatched"),
            "craft": craft_of(plan),
            "frozenExitMs": (plan or {}).get("frozenExitMs"),
            "frozenEntryMs": (plan or {}).get("frozenEntryMs"),
            "swapDownbeatMs": (plan or {}).get("swapDownbeatMs"),
            "overlapDurationMs": (plan or {}).get("overlapDurationMs"),
            "barDurationMs": (plan or {}).get("barDurationMs"),
            "outgoingLoopStartSec": ((plan or {}).get("choreography") or {}).get("outgoingLoopStartSec"),
            "outgoingLoopEndSec": ((plan or {}).get("choreography") or {}).get("outgoingLoopEndSec"),
        },
        "native": native_verifier_summary(bundle["scorecard"]),
        "bundle": bundle,
    }
    if not plan or not (out_dir / "transition.wav").is_file():
        result["error"] = "render missing plan or transition.wav"
        return result
    sr_t, tr_st = cp.read_wav_stereo(out_dir / "transition.wav")
    if sr_t != 48000:
        result["error"] = f"unexpected transition sample rate {sr_t}"
        return result
    tr_mono = (tr_st[:, 0].astype(np.float64) + tr_st[:, 1].astype(np.float64)) * 0.5
    overlap_sec = float(plan.get("overlapDurationMs", 0)) / 1000.0
    strike_sec = (float(plan.get("swapDownbeatMs", 0)) - float(plan.get("frozenExitMs", 0))) / 1000.0
    bar_sec = float(plan.get("barDurationMs", 0)) / 1000.0
    result["overlap_sec"] = overlap_sec
    result["strike_sec"] = strike_sec
    result["bar_sec"] = bar_sec
    result["pcm_loudness"] = cp.loudness_span_db(tr_mono, sr_t, 0.0, overlap_sec)
    if probe:
        result["probe_dual_bass_sec"] = cp.probe_dual_bass_sec(probe, sr_t, overlap_sec)
        result["probe_loudness_span_db"] = cp.probe_loudness_span_db(probe, sr_t, overlap_sec)
    result["pcm_landing_energy_step"] = cp.landing_energy_step_db(tr_mono, sr_t, strike_sec, bars=2.0, bar_sec=bar_sec)
    result["wraps"] = cp.loop_wrap_times(plan, geometry, sr_t)
    if result["wraps"]:
        result["wrap_clicks"] = cp.wrap_click_metrics(tr_mono, sr_t, result["wraps"])
        result["wrap_splice"] = _wrap_splice_metrics(
            tr_mono, sr_t, result["wraps"], seam_reference=seam_reference, out_dir=out_dir)
    result["out_analysis"] = json.loads(out_analysis_path.read_text(encoding="utf-8"))
    result["in_analysis"] = json.loads(in_analysis_path.read_text(encoding="utf-8"))
    result["out_wav_path"] = str(out_wav_path)
    result["in_wav_path"] = str(in_wav_path)
    return result


# ---------------------------------------------------------------------------
# Checks
# ---------------------------------------------------------------------------

def check_craft1_extractor(args, env, fixtures, work: Path) -> Dict[str, Any]:
    report: Dict[str, Any] = {"real_tracks": [], "fixture_4min": None}
    # Exact 4-minute synthetic fixture.
    f = fixtures["extractor_4min"]
    fixture_runs = 6
    base_dir = work / "real_extractor"
    base_dir.mkdir(parents=True, exist_ok=True)
    # Prepare stripped real-corpus analyses (same corpus as the cursor-pc gate).
    real_entries: List[Dict[str, Any]] = []
    real_dir = args.real_data
    wav_dir = real_dir / "wav"
    analysis_dirs = [real_dir / "reg" / "an-craft", real_dir / "holdout" / "an-craft", real_dir / "an-craft"]
    for wav in sorted(wav_dir.glob("*.wav")):
        tid = wav.stem
        an_path = next((d / f"{tid}.json" for d in analysis_dirs if (d / f"{tid}.json").is_file()), None)
        if an_path is None:
            continue
        data = json.loads(an_path.read_text(encoding="utf-8"))
        if data.get("craft") is None:
            continue
        data.pop("craft", None)
        base_path = base_dir / f"{tid}.base.json"
        base_path.write_text(json.dumps(data, separators=(",", ":")), encoding="utf-8")
        real_entries.append({
            "track": tid, "duration_ms": data.get("durationMs"), "bpm": data.get("bpm"),
            "base": base_path, "wav": wav, "out": base_dir / f"{tid}.craft.json",
        })
    # Single cold JVM call on the 4-minute fixture (reports cold first-call cost).
    cold_out = work / "extractor_4min" / "cold.json"
    cold_res = add_craft(args.bin, env, f["base"], f["wav"], cold_out,
                         work / "logs" / "add-craft-4min-cold.log")
    # One batch JVM: first job still pays JIT warm-up, later jobs measure warmed per-track cost.
    batch_jobs: List[Tuple[Path, Path, Path]] = []
    for i in range(fixture_runs):
        batch_jobs.append((f["base"], f["wav"], work / "extractor_4min" / f"batch{i}.json"))
    for e in real_entries:
        batch_jobs.append((e["base"], e["wav"], e["out"]))
    batch_file = work / "logs" / "add-craft-batch.txt"
    batch_file.parent.mkdir(parents=True, exist_ok=True)
    batch_file.write_text("\n".join(f"{a} {w} {o}" for a, w, o in batch_jobs) + "\n", encoding="utf-8")
    rc, out, err, dt = run_cmd([args.bin, "--add-craft", "--batch", batch_file], env,
                               work / "logs" / "add-craft-batch.log", timeout=600)
    lines = [ln for ln in out.splitlines() if ln.strip()]
    batch_results: List[Dict[str, Any]] = []
    for i, (base, wav, out_json) in enumerate(batch_jobs):
        line = lines[i] if i < len(lines) else ""
        ms = parse_add_craft_ms(line)
        craft = json.loads(out_json.read_text(encoding="utf-8")).get("craft") if out_json.is_file() else None
        batch_results.append({"index": i, "line": line, "extract_ms": ms, "craft": craft, "rc": rc})
    fixture_batch = batch_results[:fixture_runs]
    real_batch = batch_results[fixture_runs:]
    runs = []
    for i, r in enumerate(fixture_batch):
        craft = r.get("craft") or {}
        payoffs = craft.get("payoffs") or []
        drop_bars = [p["bar"] for p in payoffs if p.get("kind") == "DROP"]
        runs.append({
            "job_index": i,
            "extract_ms": r.get("extract_ms"),
            "bars": len(craft.get("barStartMs") or []),
            "drop_bars": drop_bars,
            "expected_drop_bar": f["drop_bar"],
            "drop_bar_match": f["drop_bar"] in drop_bars,
            "loops": len(craft.get("loops") or []),
            "payoffs": payoffs,
        })
    warm_ms = [r["extract_ms"] for r in runs[1:] if isinstance(r["extract_ms"], int)]
    cold_ms = runs[0]["extract_ms"] if runs else None
    report["fixture_4min"] = {
        "kind": "FIXTURE (synthetic 4:00, 124 BPM, ground-truth drop at bar 45)",
        "duration_ms": f["duration_ms"],
        "single_cold_jvm_extract_ms": cold_res.get("extract_ms"),
        "batch_jvm_runs": runs,
        "cold_first_batch_extract_ms": cold_ms,
        "warmed_median_extract_ms": sorted(warm_ms)[len(warm_ms) // 2] if warm_ms else None,
        "threshold_ms": 10,
        "cost_pass": bool(warm_ms) and all(v < 10 for v in warm_ms),
        "drop_bar_pass": all(r["drop_bar_match"] for r in runs) and
            f["drop_bar"] in [p["bar"] for p in ((cold_res.get("craft") or {}).get("payoffs") or [])
                              if p.get("kind") == "DROP"],
        "batch_rc": rc,
    }
    for e, r in zip(real_entries, real_batch):
        craft = r.get("craft") or {}
        report["real_tracks"].append({
            "track": e["track"], "duration_ms": e["duration_ms"], "bpm": e["bpm"],
            "extract_ms": r.get("extract_ms"), "rc": r.get("rc"),
            "bars": len(craft.get("barStartMs") or []),
            "loops": len(craft.get("loops") or []),
            "payoffs": craft.get("payoffs") or [],
        })
    real_ms = [r["extract_ms"] for r in report["real_tracks"] if isinstance(r["extract_ms"], int)]
    report["real_summary"] = {
        "count": len(report["real_tracks"]),
        "max_extract_ms": max(real_ms) if real_ms else None,
        "median_extract_ms": sorted(real_ms)[len(real_ms) // 2] if real_ms else None,
        "all_under_10ms": bool(real_ms) and all(v < 10 for v in real_ms),
        "batch_rc": rc,
    }
    report["status"] = "PASS" if (report["fixture_4min"]["cost_pass"] and
                                  report["fixture_4min"]["drop_bar_pass"] and
                                  report["real_summary"]["all_under_10ms"]) else "FAIL"
    return report


def select_real_pairs(real_data: Path) -> Tuple[List[Tuple[str, str, float]], Dict[str, Dict[str, Any]]]:
    wav_dir = real_data / "wav"
    analysis_dirs = [real_data / "reg" / "an-craft", real_data / "holdout" / "an-craft", real_data / "an-craft"]
    meta: Dict[str, Dict[str, Any]] = {}
    for wav in sorted(wav_dir.glob("*.wav")):
        tid = wav.stem
        an_path = next((d / f"{tid}.json" for d in analysis_dirs if (d / f"{tid}.json").is_file()), None)
        if an_path is None:
            continue
        d = json.loads(an_path.read_text(encoding="utf-8"))
        if d.get("craft") is None:
            continue
        meta[tid] = {"analysis": an_path, "wav": wav, "bpm": float(d.get("bpm", 0.0))}
    pairs: List[Tuple[float, str, str]] = []
    for a in sorted(meta):
        for b in sorted(meta):
            if a == b:
                continue
            out_bpm, in_bpm = meta[a]["bpm"], meta[b]["bpm"]
            ratio = min((in_bpm * f / out_bpm for f in (1.0, 2.0, 0.5)), key=lambda x: abs(math.log(x)))
            gap = abs(math.log(ratio))
            if gap <= 0.001:
                pairs.append((gap, a, b))
    pairs.sort(key=lambda x: (x[0], x[1], x[2]))
    chosen = [(a, b, gap) for gap, a, b in pairs[:10]]
    return chosen, meta


def check_craft2_pairs(args, env, work: Path) -> Dict[str, Any]:
    pairs, meta = select_real_pairs(args.real_data)
    report: Dict[str, Any] = {
        "kind": "REAL corpus (existing ~/gate/data WAV + an-craft analyses)",
        "selection_rule": "ordered real pairs, octave-folded log tempo gap <= 0.001, sorted by (gap, out, in), first 10",
        "pairs_selected": [{"out": a, "in": b, "gap": g} for a, b, g in pairs],
        "pairs": [],
    }
    if len(pairs) < 10:
        report["status"] = "MISSING_INPUT"
        report["error"] = f"only {len(pairs)} beat-matchable real pairs available"
        return report
    all_pass = True
    for idx, (a, b, gap) in enumerate(pairs):
        pdir = work / "craft2" / f"{idx:02d}_{a}--{b}"
        res = render_pair(args.bin, env, args.renderer,
                          meta[a]["analysis"], meta[b]["analysis"], meta[a]["wav"], meta[b]["wav"],
                          pdir, f"{a}-{b}", work / "logs" / f"craft2-{a}-{b}.log",
                          candidate_rank=1, mix_energy=55)
        entry: Dict[str, Any] = {"out": a, "in": b, "gap": gap, "render": res}
        if res["rc"] != 0:
            entry["error"] = "render failed"
            entry["pass"] = False
            all_pass = False
            report["pairs"].append(entry)
            continue
        ar = analyze_render(pdir, meta[a]["wav"], meta[b]["wav"], meta[a]["analysis"], meta[b]["analysis"])
        plan = ar["bundle"]["plan"]
        craft = craft_of(plan) or {}
        out_analysis = ar["out_analysis"]
        bar_ms = float(plan.get("barDurationMs", 0))
        exit_ms = float(plan.get("frozenExitMs", 0))
        safe_end = min(float(out_analysis.get("audibleEndMs", out_analysis.get("durationMs", 0))),
                       float(out_analysis.get("durationMs", 0))) - 60.0
        runway_for_8 = (safe_end - exit_ms) >= (8 + int(craft.get("carryBars", 0))) * bar_ms
        pcm_loud = ar["pcm_loudness"]["span_db"]
        dual_sec = ar.get("probe_dual_bass_sec")
        engine_dual_ms = (ar["native"].get("metrics") or {}).get("craftDualBassMs")
        checks = {
            "has_craft_blend": bool(craft),
            "beat_matched": bool(((plan.get("choreography") or {}).get("beatMatched"))),
            "tease_ge_4_bars": int(craft.get("teaseBars", 0)) >= 4,
            "tease_8_when_runway_allows": (int(craft.get("teaseBars", 0)) >= 8) or not runway_for_8,
            "loudness_span_le_2_2": pcm_loud <= 2.2,
            "dual_bass_le_0_35": dual_sec is not None and dual_sec <= 0.35,
        }
        entry.update({
            "plan": ar["plan_summary"],
            "pcm_loudness": ar["pcm_loudness"],
            "probe_loudness_span_db": ar.get("probe_loudness_span_db"),
            "probe_dual_bass_sec": dual_sec,
            "engine_craftDualBassMs": engine_dual_ms,
            "pcm_landing_energy_step": ar["pcm_landing_energy_step"],
            "native": ar["native"],
            "runway_for_8_tease": runway_for_8,
            "checks": checks,
            "pass": all(checks.values()),
        })
        all_pass = all_pass and entry["pass"]
        report["pairs"].append(entry)
    report["pass_count"] = sum(1 for p in report["pairs"] if p.get("pass"))
    report["status"] = "PASS" if all_pass else "FAIL"
    return report


def band_measurement(ar: Dict[str, Any], lo: Optional[float], hi: Optional[float],
                     t0: float, t1: float, win_sec: float = 0.25, hop_sec: float = 0.125) -> Dict[str, Any]:
    sr = 48000
    sr_m, tr_st = cp.read_wav_stereo(Path(ar["bundle"]["dir"]) / "transition.wav")
    mix_mono = (tr_st[:, 0].astype(np.float64) + tr_st[:, 1].astype(np.float64)) * 0.5
    sr_a, a_st = cp.read_wav_stereo(ar["out_wav_path"])
    sr_b, b_st = cp.read_wav_stereo(ar["in_wav_path"])
    a_mono = (a_st[:, 0].astype(np.float64) + a_st[:, 1].astype(np.float64)) * 0.5
    b_mono = (b_st[:, 0].astype(np.float64) + b_st[:, 1].astype(np.float64)) * 0.5
    mix_bp = cp.bandpass(mix_mono, sr, lo, hi)
    a_bp = cp.bandpass(a_mono, sr, lo, hi)
    b_bp = cp.bandpass(b_mono, sr, lo, hi)
    dec = cp.BandDecomposer(mix_bp, a_bp, b_bp, ar["bundle"]["geometry"], sr)
    windows = dec.windows(t0, t1, win_sec=win_sec, hop_sec=hop_sec)
    attenuation = cp.energy_weighted_attenuation_db(windows, "b")
    med_b_minus_a = None
    if windows:
        diffs = sorted(w["b_level_db"] - w["a_level_db"] for w in windows)
        med_b_minus_a = diffs[len(diffs) // 2]
    return {
        "band_hz": [lo, hi], "t0": t0, "t1": t1, "window_count": len(windows),
        "b_attenuation_vs_source_db": attenuation,
        "median_b_minus_a_level_db": med_b_minus_a,
        "lag_a_ms": dec.lag_a * 1000.0 / sr,
        "lag_b_ms": dec.lag_b * 1000.0 / sr,
        "windows_sample": windows[:4] + windows[-2:] if len(windows) > 6 else windows,
    }


def check_craft3_masks(args, env, fixtures, work: Path) -> Dict[str, Any]:
    report: Dict[str, Any] = {"fixtures": {}}
    all_pass = True
    for name in ("key_clash", "groove_clash", "vocal_clash"):
        f = fixtures[name]
        fdir = work / "craft3" / name
        fdir.mkdir(parents=True, exist_ok=True)
        out_craft = add_craft(args.bin, env, f["out_base"], f["out_wav"], fdir / f"{f['out_id']}.json",
                              work / "logs" / f"craft3-{name}-out-addcraft.log")
        in_craft = add_craft(args.bin, env, f["in_base"], f["in_wav"], fdir / f"{f['in_id']}.json",
                             work / "logs" / f"craft3-{name}-in-addcraft.log")
        entry: Dict[str, Any] = {
            "kind": "FIXTURE (synthetic controlled clash pair)",
            "add_craft": {"out_rc": out_craft.get("rc"), "in_rc": in_craft.get("rc"),
                          "out_extract_ms": out_craft.get("extract_ms"), "in_extract_ms": in_craft.get("extract_ms")},
        }
        if out_craft.get("rc") != 0 or in_craft.get("rc") != 0:
            entry["error"] = "add-craft failed"
            entry["pass"] = False
            all_pass = False
            report["fixtures"][name] = entry
            continue
        out_json = Path(out_craft["out_json"])
        in_json = Path(in_craft["out_json"])
        out_data = json.loads(out_json.read_text(encoding="utf-8"))
        in_data = json.loads(in_json.read_text(encoding="utf-8"))
        entry["extracted"] = {
            "out_swing": (out_data.get("craft") or {}).get("swing"),
            "out_hats16": (out_data.get("craft") or {}).get("hats16"),
            "in_swing": (in_data.get("craft") or {}).get("swing"),
            "in_hats16": (in_data.get("craft") or {}).get("hats16"),
            "out_percussive": (out_data.get("craft") or {}).get("percussive"),
            "in_percussive": (in_data.get("craft") or {}).get("percussive"),
            "out_loops": len((out_data.get("craft") or {}).get("loops") or []),
            "in_payoffs": (in_data.get("craft") or {}).get("payoffs"),
        }
        r = render_expected_move(args.bin, env, args.renderer, f, out_json, in_json, fdir, "MARRIED")
        entry["render"] = r
        if r["render"]["rc"] != 0:
            entry["error"] = "render failed"
            entry["pass"] = False
            all_pass = False
            report["fixtures"][name] = entry
            continue
        ar = analyze_render(fdir / "render", f["out_wav"], f["in_wav"], out_json, in_json)
        plan = ar["bundle"]["plan"]
        craft = craft_of(plan) or {}
        mask = craft.get("mask") or {}
        entry["plan"] = ar["plan_summary"]
        entry["native"] = ar["native"]
        strike = ar["strike_sec"]
        overlap = ar["overlap_sec"]
        bar_sec = ar["bar_sec"]
        if name == "key_clash":
            full = band_measurement(ar, 150.0, 3500.0, 0.0, strike, win_sec=0.25, hop_sec=0.125)
            core_end = max(0.0, strike - 0.5 * bar_sec)
            core = band_measurement(ar, 150.0, 3500.0, 0.0, core_end, win_sec=0.25, hop_sec=0.125) if core_end > 0.5 else None
            entry["pcm"] = {"tease_150_3500_full": full, "tease_150_3500_core": core}
            checks = {
                "mask_keyClash": bool(mask.get("keyClash")),
                "b_150_3500_attenuation_ge_12db": full["b_attenuation_vs_source_db"] >= 12.0,
            }
            entry["checks"] = checks
            entry["pass"] = all(checks.values())
        elif name == "groove_clash":
            air = band_measurement(ar, 4000.0, None, 0.0, strike, win_sec=0.25, hop_sec=0.125)
            entry["pcm"] = {"tease_gt_4k": air}
            in_filter = cp.script_envelopes(ar["bundle"]["script"], "IN", "LOW_PASS_HZ")
            entry["script_audit"] = {
                "in_lowpass_lanes": len(in_filter),
                "in_lowpass_at_0": cp.eval_envelope(in_filter[0], 0.0) if in_filter else None,
                "in_lowpass_before_strike": cp.eval_envelope(in_filter[0], max(0.0, strike - 0.02)) if in_filter else None,
                "in_lowpass_after_strike": cp.eval_envelope(in_filter[0], min(overlap, strike + 0.03)) if in_filter else None,
            }
            checks = {
                "mask_grooveClash": bool(mask.get("grooveClash")),
                "b_gt_4k_attenuation_ge_12db": air["b_attenuation_vs_source_db"] >= 12.0,
            }
            entry["checks"] = checks
            entry["pass"] = all(checks.values())
        else:
            # Vocal clarity: seconds where both vocal presences > 0.45 and 1-4 kHz levels within 6 dB.
            sr = 48000
            sr_m, tr_st = cp.read_wav_stereo(fdir / "render" / "transition.wav")
            mix_mono = (tr_st[:, 0].astype(np.float64) + tr_st[:, 1].astype(np.float64)) * 0.5
            sr_a, a_st = cp.read_wav_stereo(f["out_wav"])
            sr_b, b_st = cp.read_wav_stereo(f["in_wav"])
            a_mono = (a_st[:, 0].astype(np.float64) + a_st[:, 1].astype(np.float64)) * 0.5
            b_mono = (b_st[:, 0].astype(np.float64) + b_st[:, 1].astype(np.float64)) * 0.5
            mix_bp = cp.bandpass(mix_mono, sr, 1000.0, 4000.0)
            a_bp = cp.bandpass(a_mono, sr, 1000.0, 4000.0)
            b_bp = cp.bandpass(b_mono, sr, 1000.0, 4000.0)
            dec = cp.BandDecomposer(mix_bp, a_bp, b_bp, ar["bundle"]["geometry"], sr)
            dec.calibrate(min(0.5, overlap * 0.1), min(overlap, 1.0))
            out_geom = cp._deck_geom(ar["bundle"]["geometry"], "out")
            in_geom = cp._deck_geom(ar["bundle"]["geometry"], "in")
            vocal_a = (ar["out_analysis"].get("vocalPresence50fps") or [])
            vocal_b = (ar["in_analysis"].get("vocalPresence50fps") or [])
            win = 0.10
            step = 0.02
            t = 0.0
            clash_sec = 0.0
            frames_checked = 0
            frames_both_vocal = 0
            frames_within_6db = 0
            while t + win <= overlap + 1e-9:
                w = dec.window(t, t + win, calibrate=False)
                center = t + win * 0.5
                fr = np.array([center * sr], dtype=np.float64)
                pa = float(cp.deck_source_positions(out_geom, sr, fr)[0]) * 1000.0 / sr
                pb = float(cp.deck_source_positions(in_geom, sr, fr)[0]) * 1000.0 / sr
                va = vocal_at_ms(vocal_a, pa)
                vb = vocal_at_ms(vocal_b, pb)
                frames_checked += 1
                if va > 0.45 and vb > 0.45:
                    frames_both_vocal += 1
                    if w is not None and abs(w["a_level_db"] - w["b_level_db"]) <= 6.0:
                        frames_within_6db += 1
                        clash_sec += step
                t += step
            entry["pcm"] = {
                "band_hz": [1000.0, 4000.0],
                "frames_checked": frames_checked,
                "frames_both_vocal_gt_0_45": frames_both_vocal,
                "frames_within_6db": frames_within_6db,
                "unmasked_vocal_clash_sec": clash_sec,
                "window_sec": win, "step_sec": step,
            }
            checks = {
                "mask_vocalClash": bool(mask.get("vocalClash")),
                "unmasked_vocal_clash_le_1_5s": clash_sec <= 1.5,
            }
            entry["checks"] = checks
            entry["pass"] = all(checks.values())
        all_pass = all_pass and entry["pass"]
        report["fixtures"][name] = entry
    report["status"] = "PASS" if all_pass else "FAIL"
    return report


CRAFT5_SEAM_REFERENCE_STALE = (
    "seam_reference.json", "wrap_seam_reference.json",
    "seam_reference.wav", "wrap_seam_reference.wav", "transition_seam_ref.wav",
    "seam_reference_script.json", "seam_reference_out.f32",
)


def _craft5_seam_samples(script: Dict[str, Any], out_geom: Dict[str, Any], sr: int) -> int:
    """Loop seam width used by the renderer for the outgoing deck."""
    loop_start = float(out_geom.get("loopStartFrame", 0) or 0)
    loop_end = float(out_geom.get("loopEndFrame", 0) or 0)
    loop_active = loop_end > loop_start
    rack = script.get("vc108Rack") if isinstance(script.get("vc108Rack"), dict) else None
    if rack is not None:
        micro_ms = 5.0
        decks = rack.get("decks") or []
        if decks and isinstance(decks[0], dict):
            val = decks[0].get("microCrossfadeMs")
            if isinstance(val, (int, float)) and math.isfinite(float(val)):
                micro_ms = float(val)
        if loop_active and micro_ms > 0.0:
            safe_ms = min(500.0, max(5.0, micro_ms))
            return max(1, int(round(safe_ms * 0.001 * sr)))
    seam_ms = 12.0
    fx = script.get("fxParams") if isinstance(script.get("fxParams"), dict) else {}
    loop_fx = fx.get("loop") if isinstance(fx, dict) else None
    if isinstance(loop_fx, dict) and loop_fx.get("enabled"):
        val = loop_fx.get("seamCrossfadeMs")
        if isinstance(val, (int, float)) and math.isfinite(float(val)):
            seam_ms = float(val)
    safe_ms = min(32.0, max(12.0, seam_ms))
    return max(1, int(round(safe_ms * 0.001 * sr)))


def _remove_craft5_seam_reference_artifacts(out_dir: Path) -> None:
    for name in CRAFT5_SEAM_REFERENCE_STALE:
        try:
            (out_dir / name).unlink(missing_ok=True)
        except OSError:
            pass


def generate_craft5_seam_reference(out_dir: Path, renderer: Path,
                                   env: Optional[Dict[str, str]] = None,
                                   timeout: int = 600) -> Dict[str, Any]:
    """Render an independent, aligned straight-continuation seam reference.

    The outgoing deck's source PCM is unrolled through the analytic clean loop
    read (loop body, seam crossfade, released tail).  The reference script
    keeps active (but unreachable) loop bounds so the deck stays on the same
    stretcher transport path as the looped render, while the wrap is bypassed
    and the unrolled straight continuation feeds the identical script, lanes,
    incoming deck and master.  The reference transition at each exact wrap
    destination is then ``ref[c] - ref[c-1]`` for the full mix.  Missing/corrupt
    artifacts or any failure leave no reference behind so the detector fails
    closed.
    """
    out_dir = Path(out_dir)
    info: Dict[str, Any] = {"generated": False, "wraps": [], "reference_file": None}
    _remove_craft5_seam_reference_artifacts(out_dir)
    ref_f32 = out_dir / "seam_reference_out.f32"
    ref_script = out_dir / "seam_reference_script.json"
    ref_wav = out_dir / "wrap_seam_reference.wav"
    try:
        plan = json.loads((out_dir / "plan.json").read_text(encoding="utf-8"))
        geometry = json.loads((out_dir / "geometry.json").read_text(encoding="utf-8"))
        script = json.loads((out_dir / "script.json").read_text(encoding="utf-8"))
        sr = int(script.get("sampleRateHz", 48000))
        if sr != 48000:
            info["reason"] = f"unsupported_sample_rate:{sr}"
            return info
        wraps = cp.loop_wrap_times(plan, geometry, sr)
        out_geom = cp._deck_geom(geometry, "out")
        loop_start = int(round(float(out_geom.get("loopStartFrame", 0) or 0)))
        loop_end = int(round(float(out_geom.get("loopEndFrame", 0) or 0)))
        if not wraps or loop_end <= loop_start:
            info["reason"] = "no_loop_wraps"
            return info
        if not (out_dir / "transition.wav").is_file():
            info["reason"] = "missing_transition_wav"
            return info
        out_region = script.get("outRegion") if isinstance(script.get("outRegion"), dict) else {}
        src_raw = out_region.get("pcmPath")
        if not src_raw:
            info["reason"] = "missing_out_pcm_path"
            return info
        src_path = Path(str(src_raw))
        if not src_path.is_absolute():
            src_path = out_dir / src_path
        if not src_path.is_file():
            info["reason"] = "missing_source_pcm"
            return info
        source = cp.read_f32_stereo(src_path)
        release = out_geom.get("releaseAtFrame")
        release_at = float(release) if release is not None else 1e18
        seam_samples = _craft5_seam_samples(script, out_geom, sr)
        rg = script.get("renderGeometry") if isinstance(script.get("renderGeometry"), dict) else {}
        out_setup = rg.get("out") if isinstance(rg.get("out"), dict) else {}
        in_setup = rg.get("inbound") if isinstance(rg.get("inbound"), dict) else (rg.get("in") or {})
        kp = [float(v) for v in (out_setup.get("knotPositions") or [])]
        kf = [float(v) for v in (out_setup.get("knotFrames") or [])]
        in_kf = [float(v) for v in (in_setup.get("knotFrames") or [])]
        if len(kp) < 2 or len(kf) < 2:
            info["reason"] = "missing_knot_geometry"
            return info
        max_knot = max(kp)
        duration_frames = max(
            float(out_setup.get("stopAtMixSec", 0.0)) * sr,
            float(in_setup.get("stopAtMixSec", 0.0)) * sr,
            kf[-1],
            in_kf[-1] if in_kf else 0.0,
        )
        rack = script.get("vc108Rack") if isinstance(script.get("vc108Rack"), dict) else {}
        vrel = rack.get("vocalReleaseEndFrame") if isinstance(rack, dict) else None
        if isinstance(vrel, (int, float)) and math.isfinite(float(vrel)) and float(vrel) >= 0:
            duration_frames = max(duration_frames, float(vrel) + 0.450 * sr)
        # Cover every canonical position the reference script validation and
        # erased loop playback can address (with generous tail margin).
        end_pos = float(cp._unwrapped_relative_frames(
            out_geom, sr, np.array([duration_frames], dtype=np.float64))[0])
        n_ref = int(math.ceil(max(max_knot, end_pos, float(duration_frames)))) + 8192
        n_ref = ((n_ref + 47) // 48) * 48
        clean = cp.clean_loop_unrolled_source(
            source, loop_start, loop_end, release_at, seam_samples, n_ref)
        clean.astype("<f4").tofile(ref_f32)
        s2 = copy.deepcopy(script)
        s2["outRegion"]["pcmPath"] = str(ref_f32.resolve())
        region_start = float(out_setup.get("regionStartSec", 0.0))
        s2["outRegion"]["endMs"] = int(round((region_start + n_ref / float(sr)) * 1000.0))
        s2["renderGeometry"]["out"]["frameCount"] = n_ref
        # Keep active loop bounds (loopEnd > loopStart) so the renderer selects
        # the same stretcher transport as the observed looped render, but place
        # them past every addressed unwrapped position so no wrap or seam runs.
        dummy_end = n_ref - 2048
        s2["renderGeometry"]["out"]["loopStartFrame"] = 0
        s2["renderGeometry"]["out"]["loopEndFrame"] = int(dummy_end)
        s2["renderGeometry"]["out"]["releaseAtFrame"] = float(dummy_end + 10000)
        ref_script.write_text(json.dumps(s2), encoding="utf-8")
        renderer_p = Path(renderer)
        if not renderer_p.is_file():
            info["reason"] = "missing_renderer"
            return info
        r_env = env if env is not None else os.environ.copy()
        cmd = [str(renderer_p), "--render", str(ref_script), "--out", str(ref_wav)]
        proc = subprocess.run(cmd, env=r_env, text=True, stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT, timeout=timeout)
        (out_dir / "seam_reference_render.log").write_text(
            "$ " + " ".join(cmd) + f"\nexit={proc.returncode}\n--- output ---\n{proc.stdout}\n",
            encoding="utf-8")
        if proc.returncode != 0 or not ref_wav.is_file():
            info["reason"] = f"reference_render_failed:{proc.returncode}"
            return info
        sr_r, ref_st = cp.read_wav_stereo(ref_wav)
        if sr_r != sr:
            info["reason"] = f"reference_sample_rate_mismatch:{sr_r}"
            return info
        ref_mono = (ref_st[:, 0].astype(np.float64) + ref_st[:, 1].astype(np.float64)) * 0.5
        if not np.all(np.isfinite(ref_mono)):
            info["reason"] = "reference_non_finite"
            return info
        transitions: List[float] = []
        items: List[Dict[str, Any]] = []
        for t in wraps:
            c = int(round(float(t) * sr))
            if c < 1 or c >= ref_mono.shape[0]:
                info["reason"] = f"reference_wrap_out_of_range:{c}"
                return info
            prev = float(ref_mono[c - 1])
            curr = float(ref_mono[c])
            trans = curr - prev
            if not (math.isfinite(prev) and math.isfinite(curr) and math.isfinite(trans)):
                info["reason"] = f"reference_transition_non_finite:{c}"
                return info
            transitions.append(trans)
            items.append({
                "time_sec": round(float(t), 6),
                "frame": c,
                "prev": prev,
                "curr": curr,
                "reference_transition": trans,
            })
        payload = {
            "kind": "craft5_unrolled_clean_seam_reference",
            "generator": "tools/craft-acceptance/craft_acceptance.py:generate_craft5_seam_reference",
            "sample_rate": sr,
            "seam_samples": int(seam_samples),
            "loop_start_frame": loop_start,
            "loop_end_frame": loop_end,
            "release_at_frame": release if release is not None else None,
            "reference_wav": "wrap_seam_reference.wav",
            "straight_ref_wav": "wrap_seam_reference.wav",
            "reference_wav_sha256": hashlib.sha256(ref_wav.read_bytes()).hexdigest(),
            "wraps": items,
            "reference_transitions": transitions,
        }
        (out_dir / "wrap_seam_reference.json").write_text(
            json.dumps(payload, indent=2), encoding="utf-8")
        info.update({
            "generated": True,
            "reference_file": str(out_dir / "wrap_seam_reference.json"),
            "reference_wav": str(ref_wav),
            "seam_samples": int(seam_samples),
            "wraps": items,
            "max_abs_reference_transition": max((abs(v) for v in transitions), default=None),
        })
        return info
    except subprocess.TimeoutExpired:
        info["reason"] = "reference_render_timeout"
        return info
    except Exception as exc:  # noqa: BLE001 - fail closed on any generator failure
        info["reason"] = f"error:{type(exc).__name__}:{exc}"
        return info
    finally:
        for p in (ref_f32, ref_script):
            try:
                p.unlink(missing_ok=True)
            except OSError:
                pass


def check_craft5_loops(args, env, fixtures, work: Path) -> Dict[str, Any]:
    report: Dict[str, Any] = {"real_loops": [], "fixture": None}
    # Audit every extracted loop in the real corpus.
    real_dir = args.real_data
    analysis_dirs = [real_dir / "reg" / "an-craft", real_dir / "holdout" / "an-craft", real_dir / "an-craft"]
    seen = set()
    real_loop_audits = []
    for d in analysis_dirs:
        if not d.is_dir():
            continue
        for p in sorted(d.glob("*.json")):
            if p.name.endswith(".execution.json") or p in seen:
                continue
            seen.add(p)
            data = json.loads(p.read_text(encoding="utf-8"))
            craft = data.get("craft")
            if not craft:
                continue
            for loop in craft.get("loops") or []:
                a = audit_loop(loop, data)
                a["track"] = data.get("trackId") or p.stem
                real_loop_audits.append(a)
    report["real_loops"] = real_loop_audits
    report["real_summary"] = {
        "loop_count": len(real_loop_audits),
        "pass_spec_boundary": sum(1 for a in real_loop_audits if a["pass_spec_boundary"]),
        "failures": [
            {"track": a["track"], "startBar": a["loop"].get("startBar"), "bars": a["loop"].get("bars"),
             "checks": a["checks"], "beat_jitter_ms": a["beat_jitter_ms"],
             "duration_error_ms": a["duration_error_ms"]}
            for a in real_loop_audits if not a["pass_spec_boundary"]
        ],
    }
    # Synthetic 2-bar pop vocal loop pair.
    f = fixtures["loop_pair"]
    fdir = work / "craft5" / "loop_pair"
    fdir.mkdir(parents=True, exist_ok=True)
    out_craft = add_craft(args.bin, env, f["out_base"], f["out_wav"] if "out_wav" in f else f["out_wav"],
                          fdir / f"{f['out_id']}.json", work / "logs" / "craft5-out-addcraft.log")
    in_craft = add_craft(args.bin, env, f["in_base"], f["in_wav"],
                         fdir / f"{f['in_id']}.json", work / "logs" / "craft5-in-addcraft.log")
    entry: Dict[str, Any] = {"kind": "FIXTURE (synthetic 2-bar pop vocal loop pair)"}
    if out_craft.get("rc") != 0 or in_craft.get("rc") != 0:
        entry["error"] = "add-craft failed"
        entry["pass"] = False
        report["fixture"] = entry
        report["status"] = "FAIL"
        return report
    out_json = Path(out_craft["out_json"])
    in_json = Path(in_craft["out_json"])
    out_data = json.loads(out_json.read_text(encoding="utf-8"))
    in_data = json.loads(in_json.read_text(encoding="utf-8"))
    loops = (out_data.get("craft") or {}).get("loops") or []
    entry["extracted_loops"] = loops
    entry["extracted_phrase_offset"] = (out_data.get("craft") or {}).get("phraseOffset")
    entry["extracted_hats16"] = (out_data.get("craft") or {}).get("hats16")
    entry["extracted_swing"] = (out_data.get("craft") or {}).get("swing")
    entry["extracted_percussive"] = (out_data.get("craft") or {}).get("percussive")
    r = render_expected_move(args.bin, env, args.renderer, f, out_json, in_json, fdir, f["expected_move"])
    entry["render"] = r
    if r["render"]["rc"] != 0:
        entry["error"] = "render failed"
        entry["pass"] = False
        report["fixture"] = entry
        report["status"] = "FAIL"
        return report
    seam_ref = generate_craft5_seam_reference(fdir / "render", args.renderer, env=env)
    entry["seam_reference"] = seam_ref
    ar = analyze_render(fdir / "render", f["out_wav"], f["in_wav"], out_json, in_json)
    plan = ar["bundle"]["plan"]
    craft = craft_of(plan) or {}
    entry["plan"] = ar["plan_summary"]
    entry["native"] = ar["native"]
    entry["auto_selected_expected_move"] = r["auto_selected"]
    entry["selected_rank"] = r["selected_rank"]
    # Match selected loop bounds to an extracted HookLoop.
    loop_start_ms = float(plan.get("choreography", {}).get("outgoingLoopStartSec") or -1) * 1000.0
    loop_end_ms = float(plan.get("choreography", {}).get("outgoingLoopEndSec") or -1) * 1000.0
    matched = None
    for lp in loops:
        if abs(float(lp.get("startMs", -1)) - loop_start_ms) <= 2.0 and abs(float(lp.get("endMs", -1)) - loop_end_ms) <= 2.0:
            matched = lp
            break
    entry["selected_loop"] = matched
    loop_audit = audit_loop(matched, out_data) if matched else None
    entry["selected_loop_audit"] = loop_audit
    wraps = ar.get("wraps") or []
    tr_mono_for_wrap = None
    if wraps:
        _sr_w, _tr_st = cp.read_wav_stereo(fdir / "render" / "transition.wav")
        tr_mono_for_wrap = (_tr_st[:, 0].astype(np.float64) + _tr_st[:, 1].astype(np.float64)) * 0.5
    clicks = ar.get("wrap_clicks") or (
        cp.wrap_click_metrics(tr_mono_for_wrap, 48000, wraps)
        if wraps and tr_mono_for_wrap is not None else None)
    splice = ar.get("wrap_splice")
    if wraps and splice is None and tr_mono_for_wrap is not None:
        splice = _wrap_splice_metrics(tr_mono_for_wrap, 48000, wraps,
                                      out_dir=fdir / "render")
    entry["wraps"] = wraps
    entry["wrap_clicks"] = clicks
    entry["wrap_splice"] = splice
    checks = {
        "move_PHRASE_LOOP_CARRY": craft.get("move") == "PHRASE_LOOP_CARRY",
        "auto_selected": bool(r["auto_selected"]),
        "selected_loop_is_2_bars": bool(matched and int(matched.get("bars", 0)) == 2),
        "loop_score_ge_0_72": bool(matched and float(matched.get("score", 0)) >= 0.72),
        "loop_boundary_spec": bool(loop_audit and loop_audit["pass_spec_boundary"]),
        "loop_planner_phrase_start": bool(loop_audit and loop_audit["checks"]["phrase_mod4_start"]),
        "wrap_observed": len(wraps) >= 1,
        "wrap_splice_reference_available": bool(
            wraps and splice and splice.get("reference_available")
            and not splice.get("inconclusive")),
        "wrap_splice_discontinuity_lt_0_08": bool(
            wraps and splice and splice.get("pass")),
    }
    entry["checks"] = checks
    entry["pass"] = all(checks.values())
    report["fixture"] = entry
    report["status"] = "PASS" if entry["pass"] and not report["real_summary"]["failures"] else "FAIL"
    return report


def _joint_wide_fit(mix_bp, src_a_bp, src_b_bp, geometry, sr: int,
                    t0: float, t1: float) -> Dict[str, Any]:
    """Joint-lag 2-deck fit on one window (both lags searched on the window itself).

    Used only on the wide post-strike window, where renderer lanes have settled
    and a constant-gain model is valid; recovery of injected gains there is exact.
    """
    s0 = max(0, int(round(t0 * sr)))
    s1 = min(mix_bp.shape[0], int(round(t1 * sr)))
    mix = mix_bp[s0:s1].astype(np.float64)
    fr = np.arange(s0, s1, dtype=np.float64)
    pa = cp.deck_source_positions(cp._deck_geom(geometry, "out"), sr, fr)
    pb = cp.deck_source_positions(cp._deck_geom(geometry, "in"), sr, fr)
    lags = cp._lag_candidates(sr, 6.0, 4)
    amat = np.stack([cp._sample_source(src_a_bp, pa + lag) for lag in lags])
    bmat = np.stack([cp._sample_source(src_b_bp, pb + lag) for lag in lags])
    aa = np.einsum("ij,ij->i", amat, amat)
    bb = np.einsum("ij,ij->i", bmat, bmat)
    ab = amat @ bmat.T
    ya = amat @ mix
    yb = bmat @ mix
    det = aa[:, None] * bb[None, :] - ab * ab
    ok = np.abs(det) > 1e-12 * aa[:, None] * bb[None, :]
    safe_det = np.where(det == 0, 1.0, det)
    ga = np.where(ok, (bb[None, :] * ya[:, None] - ab * yb[None, :]) / safe_det, 0.0)
    gb = np.where(ok, (aa[:, None] * yb[None, :] - ab * ya[:, None]) / safe_det, 0.0)
    yy = float(np.dot(mix, mix))
    resid2 = np.maximum(yy - (ga * ya[:, None] + gb * yb[None, :]), 0.0)
    i, j = np.unravel_index(int(np.argmin(resid2)), resid2.shape)
    n = max(1, s1 - s0)
    rms_a = float(np.sqrt(aa[i] / n))
    rms_mix = float(np.sqrt(yy / n))
    rho = float(ab[i, j] / math.sqrt(aa[i] * bb[j])) if aa[i] > 0 and bb[j] > 0 else 0.0
    return {
        "g_a": float(ga[i, j]), "g_b": float(gb[i, j]),
        "lag_a": int(lags[i]), "lag_b": int(lags[j]), "rho_ab": rho,
        "resid_db_vs_mix": float(20.0 * math.log10(max(math.sqrt(float(resid2[i, j]) / n), 1e-12) / max(rms_mix, 1e-12))),
        "a_level_db": float(20.0 * math.log10(max(abs(float(ga[i, j])) * rms_a, 1e-12))),
    }


def _sample_source_linear(src: np.ndarray, positions: np.ndarray) -> np.ndarray:
    """Linear source lookup identical to ``np.interp`` without a full-source x axis.

    ``cp._sample_source`` rebuilds an ``arange(source_length)`` on every lag
    trial, which is very expensive for multi-minute real tracks.  Positions are
    clamped at both ends exactly as ``np.interp`` does; non-finite inputs fall
    back to the reference implementation.
    """
    xp = np.asarray(positions, dtype=np.float64)
    s = np.asarray(src, dtype=np.float64)
    n = s.shape[0]
    if n == 0:
        return np.zeros(xp.shape, dtype=np.float64)
    if not np.all(np.isfinite(xp)):
        return cp._sample_source(src, positions)
    xp = np.clip(xp, 0.0, float(n - 1))
    i0 = np.floor(xp).astype(np.intp)
    i1 = np.minimum(i0 + 1, n - 1)
    frac = xp - i0
    return s[i0] * (1.0 - frac) + s[i1] * frac


def _fir_windows(x_ext: np.ndarray, taps: int) -> np.ndarray:
    """Causal FIR design rows: row j = [x[t], x[t-1], ..., x[t-taps+1]]."""
    if taps <= 0 or x_ext.shape[0] < taps:
        return np.empty((0, max(taps, 0)), dtype=np.float64)
    return np.lib.stride_tricks.sliding_window_view(
        np.asarray(x_ext, dtype=np.float64), taps)[:, ::-1]


def _fit_pre_lti_fir(mix_seg: np.ndarray, src_bp: np.ndarray, src_b_bp: np.ndarray,
                     deck_geom: Dict[str, Any], in_geom: Dict[str, Any],
                     sr: int, s0: int, s1: int, lags: np.ndarray,
                     taps: int, ridge: float) -> Optional[Dict[str, Any]]:
    """Learn a per-band pre-gain-inclusive FIR h_b with h_b * a_pre,b ~= mix_pre,b.

    The pre-strike reference window validates B as at least 12 dB below the
    mix, but that still permits a B component up to ~25 % in amplitude; on a
    real pair with a quiet-but-present incoming build, omitting B leaves that
    component in the residual and biases the learned A colouration.  The fit
    therefore projects a geometry-mapped B template (best lag selected on the
    A-only residual) out of both the mix and the FIR design rows before the
    ridge regression.  A static per-band LTI lane colouration (HPF/LR4 gains,
    filter phase, settled flanger state) is captured by the FIR; the lag is
    selected on this same window and the FIR absorbs sub-tap alignment.
    """
    seg = np.asarray(mix_seg, dtype=np.float64)
    if seg.size < taps * 2 or seg.size == 0:
        return None
    frames = np.arange(s0, s1, dtype=np.float64)
    pos = cp.deck_source_positions(deck_geom, sr, frames)
    best_lag: Optional[int] = None
    best_score = -1.0
    seg_norm = float(np.sqrt(np.dot(seg, seg)))
    if seg_norm <= 1e-15:
        return None
    for lag in lags:
        vals = _sample_source_linear(src_bp, pos + int(lag))
        den = float(np.sqrt(np.dot(vals, vals)))
        if den <= 1e-12:
            continue
        score = abs(float(np.dot(seg, vals))) / den
        if score > best_score:
            best_score = score
            best_lag = int(lag)
    if best_lag is None:
        return None
    frames_ext = np.arange(s0 - taps + 1, s1, dtype=np.float64)
    pos_ext = cp.deck_source_positions(deck_geom, sr, frames_ext)
    a_ext = _sample_source_linear(src_bp, pos_ext + best_lag)
    X = _fir_windows(a_ext, taps)
    if X.shape[0] != seg.size:
        return None
    G = X.T @ X
    trace = float(np.trace(G))
    if not math.isfinite(trace) or trace <= 1e-18:
        return None
    lam = max(float(ridge), 0.0) * trace / float(taps)
    if lam <= 0.0:
        lam = 1e-15 * trace / float(taps)
    try:
        h0 = np.linalg.solve(G + lam * np.eye(taps), X.T @ seg)
    except np.linalg.LinAlgError:
        h0 = np.linalg.lstsq(G + lam * np.eye(taps), X.T @ seg, rcond=None)[0]
    resid0 = seg - X @ h0
    # Select the incoming-deck lag that best explains the A-only residual.
    pos_b_full = cp.deck_source_positions(in_geom, sr, frames_ext)
    best_bl: Optional[int] = None
    best_bscore = -1.0
    for lag in lags:
        b_try = _sample_source_linear(src_b_bp, pos_b_full + int(lag))[taps - 1:taps - 1 + seg.size]
        bn = float(np.sqrt(np.dot(b_try, b_try)))
        if bn <= 1e-12:
            continue
        score = abs(float(np.dot(resid0, b_try))) / bn
        if score > best_bscore:
            best_bscore = score
            best_bl = int(lag)
    if best_bl is None:
        b = np.zeros_like(seg)
    else:
        b = _sample_source_linear(src_b_bp, pos_b_full + best_bl)[taps - 1:taps - 1 + seg.size]
    bb = float(np.dot(b, b))
    bX = X.T @ b
    if bb > 1e-24:
        seg_p = seg - b * (float(np.dot(seg, b)) / bb)
        Xp = X - np.outer(b, bX / bb)
    else:
        seg_p, Xp = seg, X
    Gp = Xp.T @ Xp
    trace_p = float(np.trace(Gp))
    if not math.isfinite(trace_p) or trace_p <= 1e-18:
        return None
    lam_p = max(float(ridge), 0.0) * trace_p / float(taps)
    if lam_p <= 0.0:
        lam_p = 1e-15 * trace_p / float(taps)
    try:
        h = np.linalg.solve(Gp + lam_p * np.eye(taps), Xp.T @ seg_p)
    except np.linalg.LinAlgError:
        h = np.linalg.lstsq(Gp + lam_p * np.eye(taps), Xp.T @ seg_p, rcond=None)[0]
    if not np.all(np.isfinite(h)) or float(np.dot(h, h)) <= 1e-24:
        return None
    g_b_pre = ((float(np.dot(seg, b)) - float(np.dot(h, bX))) / bb) if bb > 1e-24 else 0.0
    resid = seg - X @ h - g_b_pre * b
    resid_db = float(20.0 * math.log10(
        max(float(np.sqrt(np.mean(resid * resid))), 1e-12) /
        max(float(np.sqrt(np.mean(seg * seg))), 1e-12)))
    return {
        "h": h.astype(np.float64),
        "lag_a": int(best_lag),
        "lag_b_pre": int(best_bl) if best_bl is not None else None,
        "g_b_pre": float(g_b_pre),
        "pre_fit_resid_db": resid_db,
        "taps": int(taps),
    }


def _render_lti_template(src_bp: np.ndarray, deck_geom: Dict[str, Any], sr: int,
                         w0: int, w1: int, h: np.ndarray, lag_a: int) -> np.ndarray:
    taps = int(h.shape[0])
    frames_ext = np.arange(w0 - taps + 1, w1, dtype=np.float64)
    pos_ext = cp.deck_source_positions(deck_geom, sr, frames_ext)
    a_ext = _sample_source_linear(src_bp, pos_ext + int(lag_a))
    X = _fir_windows(a_ext, taps)
    if X.shape[0] == 0:
        return np.empty((0,), dtype=np.float64)
    return X @ h


def _fit_post_lti(mix_post: np.ndarray, u_post: np.ndarray, src_b_bp: np.ndarray,
                  in_geom: Dict[str, Any], sr: int, w0: int, w1: int,
                  lags: np.ndarray, collinear_eps: float = 1e-8) -> Optional[Dict[str, Any]]:
    """Fit post mix jointly to the coloured A template u and a B template.

    A is orthogonalised against B (equivalently solved with a small
    collinearity guard) so the low-band A/B conditioning floor does not bias
    the A coefficient.  The B lag is selected on the post window itself.
    """
    y = np.asarray(mix_post, dtype=np.float64)
    u = np.asarray(u_post, dtype=np.float64)
    n = y.size
    if n == 0 or u.size != n:
        return None
    uu = float(np.dot(u, u))
    yy = float(np.dot(y, y))
    yu = float(np.dot(y, u))
    if not (math.isfinite(uu) and math.isfinite(yy) and math.isfinite(yu)) or uu <= 1e-24 or yy <= 1e-24:
        return None
    frames = np.arange(w0, w1, dtype=np.float64)
    pos_b = cp.deck_source_positions(in_geom, sr, frames)
    best: Optional[Dict[str, Any]] = None
    for lag in lags:
        b = _sample_source_linear(src_b_bp, pos_b + int(lag))
        bb = float(np.dot(b, b))
        yb = float(np.dot(y, b))
        ub = float(np.dot(u, b))
        if not (math.isfinite(bb) and math.isfinite(yb) and math.isfinite(ub)):
            continue
        if bb > 1e-18:
            c = yb / bb
            denom = uu - ub * ub / bb
            num = yu - ub * yb / bb
            if denom > collinear_eps * uu:
                g_rel = num / denom
                u_perp2 = denom
            else:
                # Collinearity guard: tiny ridge keeps the A coefficient
                # finite without re-introducing the conditioning floor.
                denom_eff = max(denom, 0.0) + collinear_eps * uu
                g_rel = num / denom_eff
                u_perp2 = denom_eff
            g_b = c - g_rel * ub / bb
        else:
            g_rel = yu / uu
            g_b = 0.0
            ub = 0.0
            u_perp2 = uu
        if not (math.isfinite(g_rel) and math.isfinite(g_b)):
            continue
        resid2 = (yy - 2.0 * (g_rel * yu + g_b * yb)
                  + g_rel * g_rel * uu + 2.0 * g_rel * g_b * ub + g_b * g_b * bb)
        resid2 = max(0.0, float(resid2))
        if best is None or resid2 < best["resid2"]:
            best = {
                "resid2": resid2, "g_rel": float(g_rel), "g_b": float(g_b),
                "lag_b": int(lag), "bb": bb, "ub": ub, "u_perp2": float(u_perp2),
            }
    if best is None:
        return None
    b = _sample_source_linear(src_b_bp, pos_b + int(best["lag_b"]))
    resid = y - best["g_rel"] * u - best["g_b"] * b
    rms_mix = float(np.sqrt(np.mean(y * y)))
    rms_resid = float(np.sqrt(np.mean(resid * resid)))
    rho = 0.0
    if best["bb"] > 1e-18:
        rho = float(best["ub"] / math.sqrt(max(uu * best["bb"], 1e-30)))
    rms_u = float(np.sqrt(uu / n))
    return {
        "g_a": float(best["g_rel"]),
        "g_b": float(best["g_b"]),
        "lag_b": int(best["lag_b"]),
        "resid_db_vs_mix": float(20.0 * math.log10(max(rms_resid, 1e-12) / max(rms_mix, 1e-12))),
        "a_b_collinearity": rho,
        "u_perp_norm2": float(best["u_perp2"]),
        "rms_u": rms_u,
        "rms_mix": rms_mix,
        "rms_resid": rms_resid,
    }


def measure_a_cut(mix_mono, a_mono, b_mono, geometry, sr: int,
                  strike: float, overlap: float, *,
                  lti_template: bool = True,
                  use_lti_template: Optional[bool] = None,
                  fir_taps: int = 128,
                  fir_ridge: float = 1e-3,
                  fir_pre_sec: float = 0.08,
                  fir_pre_end_sec: float = 0.03,
                  floor_guard: bool = True,
                  floor_level_db: Optional[Dict[str, float]] = None,
                  drop_threshold_db: float = 12.0,
                  residual_gate_db: float = -20.0) -> Dict[str, Any]:
    """HOOK_BUILD_DROP A-cut measurement: shipped narrow legs, corrected.

    Narrow 150-3500 Hz held-lag drop/latency windows and the 12 dB / 20 ms
    values are unchanged. Latency now requires a sustained crossing (firing
    window plus the next two) and the scan starts 60 ms before the strike so
    an early cut reports < -20 ms instead of clamping at the -20 ms boundary.
    Three wide post-strike per-band legs (full, low, mid) each compare that
    band ONLY to its own pre-strike reference and each must drop >= 12 dB.
    There is no cross-band absolute-level shape exemption: a low leak can no
    longer evade behind a louder mid post level.  By default (LTI template
    option) a per-band pre-learned causal FIR h_b is identified on a settled
    late pre-strike sub-window ``[strike - 0.08, strike - 0.03]`` s with 128
    taps and ridge 1e-3 (the pre-fit sweep winner that separates all three
    Garuda lane controls: clean/small pass, mixed fails)
    (h_b * a_pre,b ~= mix_pre,b, pre gain folded
    in, with a geometry-mapped B template projected out so a quiet incoming
    build does not bias h_b) and the post window is fitted to
    u_post,b = h_b * a_post,b jointly with the B template after
    orthogonalising A against B; the relative drop is -20 log10 |g_rel,b|
    (gain ratio post/pre, invariant to static LTI lane colouration and
    source-segment RMS).  The optional floor guard subtracts measured residual
    estimator power and reports floor-limited bands separately.  Setting
    lti_template=False keeps the older dry-template joint-lag fit, still
    under the per-band >=12 dB rule.
    Wide fit residual above -20 dB, a failed reference validation, or a
    degenerate/non-finite template or fit marks the wide legs inconclusive,
    distinct from a measured failure; inconclusive fails closed. The -20 dB
    gate is a model-validity gate, not an acceptance threshold: across every
    probe and band on the HOOK fixture the settled-lane post fit residual
    clusters at -37..-51 dB (model explains >=99.98% of mix energy), so -20 dB
    leaves >=17 dB of margin and fires only on model breakdown. Non-LTI or
    time-varying lane state in the post window makes the FIR residual exceed
    the gate and fails closed, never exempted.
    """
    if use_lti_template is not None:
        lti_template = bool(use_lti_template)
    mix_bp = cp.bandpass(mix_mono, sr, 150.0, 3500.0)
    a_bp = cp.bandpass(a_mono, sr, 150.0, 3500.0)
    b_bp = cp.bandpass(b_mono, sr, 150.0, 3500.0)
    dec = cp.BandDecomposer(mix_bp, a_bp, b_bp, geometry, sr)
    dec.calibrate(min(overlap, strike * 0.25), min(overlap, strike * 0.55))
    pre_w = dec.window(max(0.0, strike - 0.20), max(0.0, strike - 0.02), calibrate=False)
    post_w = dec.window(min(overlap, strike + 0.005), min(overlap + 0.2, strike + 0.03), calibrate=False)
    def _level_ok(w: Any) -> bool:
        return bool(w and np.isfinite(w["a_level_db"])
                    and np.isfinite(w.get("rms_a_src", 0.0)) and w.get("rms_a_src", 0.0) > 0
                    and np.isfinite(w.get("rms_b_src", 0.0)) and w.get("rms_b_src", 0.0) > 0)
    # Zero-energy or non-finite templates make fitted levels meaningless
    # (floored at -240 dB); that reads inconclusive, never as a pass.
    narrow_inconclusive = not (_level_ok(pre_w) and _level_ok(post_w))
    pre_a = pre_w["a_level_db"] if pre_w else None
    post_a = post_w["a_level_db"] if post_w else None
    # Sustained-crossing latency scan: 10 ms windows, 5 ms hop, from -60 ms
    # (earliest reportable -55 ms) with two confirmation windows after firing.
    # Every stepped window is recorded (level None when the fit is missing), so
    # a crossing can never be assembled across a skipped window.
    scan: List[Dict[str, Any]] = []
    latency = None
    latency_status = "inconclusive_degenerate_template" if narrow_inconclusive else "no_pre_window"
    if pre_a is not None:
        if not narrow_inconclusive:
            latency_status = "no_sustained_crossing"
        t = strike - 0.060
        while t <= strike + 0.055 + 1e-12:
            g = dec.window(max(0.0, t), min(overlap + 0.2, t + 0.010), calibrate=False)
            lvl = float(g["a_level_db"]) if (g is not None and np.isfinite(g["a_level_db"])) else None
            scan.append({"t_offset_ms": round((t - strike) * 1000.0, 1), "a_level_db": lvl})
            t += 0.005
        thr = pre_a - 12.0
        if not narrow_inconclusive:
            for k in range(len(scan) - 2):
                trip = scan[k:k + 3]
                if any(s["a_level_db"] is None for s in trip):
                    continue
                if any(abs((trip[m + 1]["t_offset_ms"] - trip[m]["t_offset_ms"]) - 5.0) > 0.11 for m in range(2)):
                    continue
                if all(s["a_level_db"] <= thr for s in trip):
                    latency = trip[0]["t_offset_ms"] + 5.0
                    latency_status = "sustained_crossing"
                    break
    # Wide post-strike per-band legs (full / low / mid: each against its own pre reference).
    mix_len_sec = mix_mono.shape[0] / sr
    post_end = min(strike + 0.50, mix_len_sec - 0.02)
    pre0, pre1 = max(0.0, strike - 0.20), max(0.0, strike - 0.02)
    out_geom = cp._deck_geom(geometry, "out")
    in_geom = cp._deck_geom(geometry, "in")
    lags = cp._lag_candidates(sr, 6.0, 4)
    wide: Dict[str, Any] = {}
    reasons: List[str] = []
    bands = {"full": (None, None), "low": (None, 150.0), "mid": (150.0, 3500.0)}
    posts: Dict[str, Dict[str, Any]] = {}
    for tag, (lo, hi) in bands.items():
        if tag == "mid":
            mbp, abp, bbp = mix_bp, a_bp, b_bp
        elif tag == "full":
            mbp = mix_mono.astype(np.float32)
            abp = a_mono.astype(np.float32)
            bbp = b_mono.astype(np.float32)
        else:
            mbp = cp.bandpass(mix_mono, sr, lo, hi)
            abp = cp.bandpass(a_mono, sr, lo, hi)
            bbp = cp.bandpass(b_mono, sr, lo, hi)
        s0 = max(0, int(round(pre0 * sr)))
        s1 = min(mbp.shape[0], int(round(pre1 * sr)))
        seg = mbp[s0:s1].astype(np.float64)
        ref_db = float(20.0 * math.log10(max(float(np.sqrt(np.mean(seg * seg))), 1e-12))) if seg.size else None
        fr = np.arange(s0, s1, dtype=np.float64)
        pos_b = cp.deck_source_positions(cp._deck_geom(geometry, "in"), sr, fr)
        b_tpl = cp._sample_source(bbp, pos_b)
        b_tpl_db = float(20.0 * math.log10(max(float(np.sqrt(np.mean(b_tpl * b_tpl))), 1e-12))) if b_tpl.size else None
        ref_valid = bool(ref_db is not None and (b_tpl_db is None or b_tpl_db <= ref_db - 12.0))
        if not ref_valid:
            reasons.append(f"reference_not_validated_{tag}")
        # Degenerate-template guard: zero-energy deck templates or a silent
        # post window make the fitted A level meaningless (floored), which
        # must read inconclusive, never as an absent-A pass.
        def _rms(x: np.ndarray) -> float:
            return float(np.sqrt(np.mean(x * x))) if x.size else 0.0
        w0 = max(0, int(round((strike + 0.05) * sr)))
        w1 = min(mbp.shape[0], int(round(post_end * sr)))
        frw = np.arange(w0, w1, dtype=np.float64)
        ta = cp._sample_source(abp, cp.deck_source_positions(cp._deck_geom(geometry, "out"), sr, frw))
        tb = cp._sample_source(bbp, cp.deck_source_positions(cp._deck_geom(geometry, "in"), sr, frw))
        mw = mbp[w0:w1].astype(np.float64)
        degenerate = not (np.isfinite(_rms(ta)) and _rms(ta) > 0 and np.isfinite(_rms(tb)) and _rms(tb) > 0
                          and np.isfinite(_rms(mw)) and _rms(mw) > 0)
        if degenerate:
            reasons.append(f"degenerate_template_{tag}")
            posts[tag] = {"a_level_db": None, "resid_db_vs_mix": None, "g_a": None,
                          "template_kind": "lti_fir" if lti_template else "dry_joint"}
        elif post_end - (strike + 0.05) < 0.10:
            reasons.append(f"wide_window_too_short_{tag}")
            posts[tag] = {"a_level_db": None, "resid_db_vs_mix": None, "g_a": None,
                          "template_kind": "lti_fir" if lti_template else "dry_joint"}
        elif not lti_template:
            fit = _joint_wide_fit(mbp, abp, bbp, geometry, sr, strike + 0.05, post_end)
            if not all(np.isfinite(fit[k]) for k in ("g_a", "g_b", "resid_db_vs_mix", "a_level_db")):
                reasons.append(f"nonfinite_fit_{tag}")
                posts[tag] = {"a_level_db": None, "resid_db_vs_mix": None, "g_a": None,
                              "template_kind": "dry_joint"}
            else:
                fit["template_kind"] = "dry_joint"
                fit["post_level_db"] = fit["a_level_db"]
                fit["floor_limited"] = False
                fit["drop_raw_db"] = None
                fit["drop_db"] = None
                posts[tag] = fit
                if fit["resid_db_vs_mix"] > residual_gate_db:
                    reasons.append(f"wide_resid_{tag}:{fit['resid_db_vs_mix']:.1f}dB")
        else:
            fs0 = max(0, int(round(max(0.0, strike - float(fir_pre_sec)) * sr)))
            fs1 = min(mbp.shape[0], int(round(max(0.0, strike - float(fir_pre_end_sec)) * sr)))
            fit_seg = mbp[fs0:fs1].astype(np.float64)
            lti = _fit_pre_lti_fir(fit_seg, abp, bbp, out_geom, in_geom, sr,
                                   fs0, fs1, lags, int(fir_taps), float(fir_ridge))
            if lti is None:
                reasons.append(f"lti_pre_fit_failed_{tag}")
                posts[tag] = {"a_level_db": None, "resid_db_vs_mix": None, "g_a": None,
                              "template_kind": "lti_fir"}
                lvl = None
            else:
                u_post = _render_lti_template(abp, out_geom, sr, w0, w1,
                                              lti["h"], lti["lag_a"])
                fit = _fit_post_lti(mw, u_post, bbp, in_geom, sr, w0, w1, lags)
                if fit is None or not all(
                        np.isfinite(fit[k]) for k in ("g_a", "g_b", "resid_db_vs_mix", "rms_u")):
                    reasons.append(f"nonfinite_fit_{tag}")
                    posts[tag] = {"a_level_db": None, "resid_db_vs_mix": None, "g_a": None,
                                  "template_kind": "lti_fir"}
                    lvl = None
                else:
                    g_rel = float(fit["g_a"])
                    rms_u = max(float(fit["rms_u"]), 1e-12)
                    drop_raw = min(240.0, float(-20.0 * math.log10(max(abs(g_rel), 1e-12))))
                    mean_u2 = rms_u * rms_u
                    p_post = abs(g_rel) * abs(g_rel) * mean_u2
                    floor_limited = False
                    floor_power: Optional[float] = None
                    drop_db = drop_raw
                    if floor_guard:
                        explicit = None
                        if floor_level_db is not None and tag in floor_level_db:
                            val = floor_level_db.get(tag)
                            if val is not None and math.isfinite(float(val)):
                                explicit = float(val)
                        if explicit is not None:
                            floor_power = 10.0 ** (explicit / 10.0)
                        else:
                            denom_u = float(fit.get("u_perp_norm2", mean_u2))
                            sigma2 = float(fit["rms_resid"]) ** 2
                            if denom_u > 1e-30 and sigma2 > 0.0:
                                floor_power = (sigma2 / denom_u) * mean_u2
                            else:
                                floor_power = 0.0
                        p_corr = p_post - float(floor_power)
                        if p_corr <= max(1e-30, 1e-18 * mean_u2):
                            floor_limited = True
                            drop_db = 240.0
                        else:
                            drop_db = min(240.0, float(-10.0 * math.log10(p_corr / mean_u2)))
                    post_level_db = float(20.0 * math.log10(max(abs(g_rel) * rms_u, 1e-12)))
                    ref_template_db = float(20.0 * math.log10(rms_u))
                    rec = {
                        "template_kind": "lti_fir",
                        "a_level_db": post_level_db,
                        "post_level_db": post_level_db,
                        "ref_template_db": ref_template_db,
                        "drop_db": drop_db,
                        "drop_raw_db": drop_raw,
                        "floor_limited": bool(floor_limited),
                        "floor_power_db": (float(10.0 * math.log10(max(float(floor_power), 1e-24)))
                                           if floor_power is not None else None),
                        "post_g_a": g_rel,
                        "post_g_b": fit["g_b"],
                        "g_a": g_rel,
                        "g_b": fit["g_b"],
                        "lag_a": lti["lag_a"],
                        "lag_b": fit["lag_b"],
                        "rho_ab": fit.get("a_b_collinearity", 0.0),
                        "a_b_collinearity": fit.get("a_b_collinearity", 0.0),
                        "pre_fit_resid_db": lti["pre_fit_resid_db"],
                        "width_taps": lti["taps"],
                        "resid_db_vs_mix": fit["resid_db_vs_mix"],
                        "rms_u": rms_u,
                    }
                    posts[tag] = rec
                    lvl = post_level_db
                    if fit["resid_db_vs_mix"] > residual_gate_db:
                        reasons.append(f"wide_resid_{tag}:{fit['resid_db_vs_mix']:.1f}dB")
        if lti_template and posts[tag].get("template_kind") == "lti_fir":
            lvl = posts[tag].get("post_level_db")
            drop = posts[tag].get("drop_db")
            wide[tag] = {
                "ref_level_db": ref_db,
                "b_tpl_level_db": b_tpl_db,
                "ref_valid": ref_valid,
                "ref_template_db": posts[tag].get("ref_template_db"),
                "post_level_db": lvl,
                "resid_db_vs_mix": posts[tag].get("resid_db_vs_mix"),
                "post_g_a": posts[tag].get("g_a"),
                "post_g_b": posts[tag].get("g_b"),
                "drop_db": drop,
                "drop_raw_db": posts[tag].get("drop_raw_db"),
                "floor_limited": bool(posts[tag].get("floor_limited", False)),
                "floor_power_db": posts[tag].get("floor_power_db"),
                "pre_fit_resid_db": posts[tag].get("pre_fit_resid_db"),
                "lag_a_ms": (float(posts[tag]["lag_a"]) * 1000.0 / sr
                             if posts[tag].get("lag_a") is not None else None),
                "lag_b_ms": (float(posts[tag]["lag_b"]) * 1000.0 / sr
                             if posts[tag].get("lag_b") is not None else None),
                "a_b_collinearity": posts[tag].get("a_b_collinearity"),
                "template_kind": "lti_fir",
            }
        else:
            p = posts[tag]
            lvl = p.get("a_level_db")
            drop = float(ref_db - lvl) if (ref_db is not None and lvl is not None) else None
            wide[tag] = {
                "ref_level_db": ref_db, "b_tpl_level_db": b_tpl_db, "ref_valid": ref_valid,
                "post_level_db": lvl, "resid_db_vs_mix": p.get("resid_db_vs_mix"),
                "post_g_a": p.get("g_a"), "post_g_b": p.get("g_b"),
                "drop_db": drop,
                "drop_raw_db": drop,
                "floor_limited": bool(p.get("floor_limited", False)),
                "floor_power_db": p.get("floor_power_db"),
                "lag_a_ms": (float(p["lag_a"]) * 1000.0 / sr if p.get("lag_a") is not None else None),
                "lag_b_ms": (float(p["lag_b"]) * 1000.0 / sr if p.get("lag_b") is not None else None),
                "a_b_collinearity": p.get("rho_ab"),
                "template_kind": "dry_joint",
            }
    inconclusive = bool(reasons)
    full_pass = bool(not inconclusive and wide["full"]["drop_db"] is not None
                     and wide["full"]["drop_db"] >= drop_threshold_db)
    low_pass = bool(not inconclusive and wide["low"]["drop_db"] is not None
                    and wide["low"]["drop_db"] >= drop_threshold_db)
    mid_pass = bool(not inconclusive and wide["mid"]["drop_db"] is not None
                    and wide["mid"]["drop_db"] >= drop_threshold_db)
    all_pass = bool(full_pass and low_pass and mid_pass)
    return {
        "pre_a_contrib_db": float(pre_a) if pre_a is not None else None,
        "post_a_contrib_db": float(post_a) if post_a is not None else None,
        "post_a_drop_db": float(pre_a - post_a) if (pre_a is not None and post_a is not None) else None,
        "cut_latency_ms_after_drop_downbeat": float(latency) if latency is not None else None,
        "narrow_inconclusive": bool(narrow_inconclusive),
        "latency_status": latency_status,
        "latency_scan_start_offset_ms": -60.0,
        "latency_scan": scan,
        "band_hz": [150.0, 3500.0],
        "lag_a_ms": dec.lag_a * 1000.0 / sr,
        "lag_b_ms": dec.lag_b * 1000.0 / sr,
        "wide": wide,
        "wide_full_pass": full_pass,
        "wide_low_pass": low_pass,
        "wide_mid_pass": mid_pass,
        "wide_all_pass": all_pass,
        "wide_inconclusive": inconclusive,
        "wide_inconclusive_reasons": reasons,
        "drop_threshold_db": float(drop_threshold_db),
        "residual_gate_db": float(residual_gate_db),
        "template_kind": "lti_fir" if lti_template else "dry_joint",
    }


def check_craft6_hook(args, env, fixtures, work: Path) -> Dict[str, Any]:
    report: Dict[str, Any] = {"fixture": None, "real_one_kiss": None}
    f = fixtures["hook_build_drop"]
    fdir = work / "craft6" / "hook_build_drop"
    fdir.mkdir(parents=True, exist_ok=True)
    out_craft = add_craft(args.bin, env, f["out_base"], f["out_wav"],
                          fdir / f"{f['out_id']}.json", work / "logs" / "craft6-out-addcraft.log")
    in_craft = add_craft(args.bin, env, f["in_base"], f["in_wav"],
                         fdir / f"{f['in_id']}.json", work / "logs" / "craft6-in-addcraft.log")
    entry: Dict[str, Any] = {"kind": "FIXTURE (synthetic 2-bar hook + 8-bar build into drop at bar 16)"}
    if out_craft.get("rc") != 0 or in_craft.get("rc") != 0:
        entry["error"] = "add-craft failed"
        entry["pass"] = False
        report["fixture"] = entry
        report["status"] = "FAIL"
        return report
    out_json = Path(out_craft["out_json"])
    in_json = Path(in_craft["out_json"])
    out_data = json.loads(out_json.read_text(encoding="utf-8"))
    in_data = json.loads(in_json.read_text(encoding="utf-8"))
    out_loops = (out_data.get("craft") or {}).get("loops") or []
    in_payoffs = (in_data.get("craft") or {}).get("payoffs") or []
    entry["extracted"] = {
        "out_loops": out_loops,
        "out_phrase_offset": (out_data.get("craft") or {}).get("phraseOffset"),
        "out_percussive": (out_data.get("craft") or {}).get("percussive"),
        "in_payoffs": in_payoffs,
        "in_percussive": (in_data.get("craft") or {}).get("percussive"),
        "in_swing": (in_data.get("craft") or {}).get("swing"),
    }
    drop_bar = f["drop_bar"]
    drop_payoff = next((p for p in in_payoffs if p.get("kind") == "DROP" and int(p.get("bar", -1)) == drop_bar), None)
    r = render_expected_move(args.bin, env, args.renderer, f, out_json, in_json, fdir, f["expected_move"])
    entry["render"] = r
    if r["render"]["rc"] != 0:
        entry["error"] = "render failed"
        entry["pass"] = False
        report["fixture"] = entry
        report["status"] = "FAIL"
        return report
    ar = analyze_render(fdir / "render", f["out_wav"], f["in_wav"], out_json, in_json)
    plan = ar["bundle"]["plan"]
    script = ar["bundle"]["script"]
    geometry = ar["bundle"]["geometry"]
    craft = craft_of(plan) or {}
    entry["plan"] = ar["plan_summary"]
    entry["native"] = ar["native"]
    entry["auto_selected_expected_move"] = r["auto_selected"]
    entry["selected_rank"] = r["selected_rank"]
    strike = ar["strike_sec"]
    overlap = ar["overlap_sec"]
    bar_sec = ar["bar_sec"]
    # Match selected hook loop.
    loop_start_ms = float((plan.get("choreography") or {}).get("outgoingLoopStartSec") or -1) * 1000.0
    loop_end_ms = float((plan.get("choreography") or {}).get("outgoingLoopEndSec") or -1) * 1000.0
    matched = None
    for lp in out_loops:
        if abs(float(lp.get("startMs", -1)) - loop_start_ms) <= 2.0 and abs(float(lp.get("endMs", -1)) - loop_end_ms) <= 2.0:
            matched = lp
            break
    loop_audit = audit_loop(matched, out_data) if matched else None
    entry["selected_loop"] = matched
    entry["selected_loop_audit"] = loop_audit
    # Downbeat error: map strike mix frame to B source ms via frozen geometry.
    sr = 48000
    in_geom = cp._deck_geom(geometry, "in")
    strike_frame = np.array([strike * sr], dtype=np.float64)
    b_src_ms = float(cp.deck_source_positions(in_geom, sr, strike_frame)[0]) * 1000.0 / sr
    downbeat_err_ms = abs(b_src_ms - float(f["drop_time_ms"]))
    entry["landing"] = {
        "strike_mix_sec": strike,
        "b_source_at_strike_ms": b_src_ms,
        "fixture_drop_time_ms": f["drop_time_ms"],
        "downbeat_error_ms": downbeat_err_ms,
        "pcm_landing_energy_step_2bars": ar["pcm_landing_energy_step"],
        "native_craftLandingStepLu": (ar["native"].get("metrics") or {}).get("craftLandingStepLu"),
    }
    # A-cut proof from rendered PCM (see measure_a_cut): narrow held-lag drop and
    # sustained-crossing latency, plus wide full/low/mid per-band post-strike legs. Thresholds
    # (>=12 dB drop, |latency| <= 20 ms) unchanged from the previous measurement.
    sr_m, tr_st = cp.read_wav_stereo(fdir / "render" / "transition.wav")
    tr_mono = (tr_st[:, 0].astype(np.float64) + tr_st[:, 1].astype(np.float64)) * 0.5
    sr_a, a_st = cp.read_wav_stereo(f["out_wav"])
    sr_b, b_st = cp.read_wav_stereo(f["in_wav"])
    a_mono = (a_st[:, 0].astype(np.float64) + a_st[:, 1].astype(np.float64)) * 0.5
    b_mono = (b_st[:, 0].astype(np.float64) + b_st[:, 1].astype(np.float64)) * 0.5
    a_cut = measure_a_cut(tr_mono, a_mono, b_mono, geometry, sr, strike, overlap)
    entry["a_cut"] = a_cut
    pre = {"a_contrib_db": a_cut["pre_a_contrib_db"]} if a_cut["pre_a_contrib_db"] is not None else None
    post = {"a_contrib_db": a_cut["post_a_contrib_db"]} if a_cut["post_a_contrib_db"] is not None else None
    cut_latency = a_cut["cut_latency_ms_after_drop_downbeat"]
    # Script lane audit: flanger and B LPF.
    flanger = {}
    for kind in ("FLANGER_LANE_WET", "FLANGER_LANE_FEEDBACK", "FLANGER_LANE_PERIOD"):
        lanes = cp.rack_lanes(script, 0, kind)
        in_lanes = cp.rack_lanes(script, 1, kind)
        lane = lanes[0] if lanes else None
        vals = {}
        if lane:
            for label, t in [("t0", 0.0), ("quarter", strike * 0.25), ("half", strike * 0.5),
                             ("late", strike * 0.9375), ("strike", strike)]:
                vals[label] = cp.eval_lane(lane, t)
        flanger[kind] = {
            "out_lane_count": len(lanes), "in_lane_count": len(in_lanes),
            "min": min(lane["values"]) if lane else None,
            "max": max(lane["values"]) if lane else None,
            "values": vals,
        }
    in_lpf_envs = cp.script_envelopes(script, "IN", "LOW_PASS_HZ")
    lpf_vals = {}
    if in_lpf_envs:
        env = in_lpf_envs[0]
        for label, t in [("t0", 0.0), ("quarter", strike * 0.25), ("half", strike * 0.5),
                         ("pre_strike_30ms", max(0.0, strike - 0.03)),
                         ("strike", min(overlap, strike)),
                         ("strike_plus_25ms", min(overlap, strike + 0.025)),
                         ("end", overlap)]:
            lpf_vals[label] = cp.eval_envelope(env, t)
    in_rack = ((script.get("vc108Rack") or {}).get("decks") or [{}, {}])[1]
    entry["script_audit"] = {
        "flanger": flanger,
        "in_lowpass_lane_count": len(in_lpf_envs),
        "in_lowpass_values": lpf_vals,
        "in_filter_mode": in_rack.get("filterMode"),
    }
    # PCM muffle evidence: B >4 kHz attenuation during tease.
    muffle = band_measurement(ar, 4000.0, None, 0.0, strike, win_sec=0.25, hop_sec=0.125)
    entry["pcm_b_muffle_gt4k"] = muffle
    checks = {
        "add_craft_drop_payoff_bar": bool(drop_payoff and drop_payoff.get("score", 0) >= 0.70 and
                                          drop_payoff.get("buildTension", 0) >= 0.5 and
                                          drop_payoff.get("subRiseDb", 0) >= 5.6),
        "auto_selected_HOOK_BUILD_DROP": bool(r["auto_selected"] and craft.get("move") == "HOOK_BUILD_DROP"),
        "move_shape_8_0": int(craft.get("teaseBars", 0)) == 8 and int(craft.get("carryBars", 1)) == 0,
        "hook_loop_valid": bool(matched and float(matched.get("score", 0)) >= 0.75 and
                                float(matched.get("vocalClosure", 0)) >= 0.65 and
                                float(matched.get("hookSalience", 0)) >= 0.5 and
                                loop_audit is not None and loop_audit["pass_spec_boundary"]),
        "downbeat_error_le_20ms": downbeat_err_ms <= 20.0,
        "landing_energy_step_in_drop_range": -1.5 <= ar["pcm_landing_energy_step"]["step_db"] <= 5.5,
        "a_cut_within_20ms": bool(not a_cut["narrow_inconclusive"] and cut_latency is not None and abs(cut_latency) <= 20.0),
        "a_cut_at_least_12db": bool(not a_cut["narrow_inconclusive"] and pre and post and (pre["a_contrib_db"] - post["a_contrib_db"]) >= 12.0),
        "a_cut_wide_full_ge_12db": bool(a_cut["wide_full_pass"]),
        "a_cut_wide_no_bass_leak": bool(a_cut["wide_low_pass"]),
        "a_cut_wide_mid_ge_12db": bool(a_cut["wide_mid_pass"]),
        "a_cut_wide_all_bands_ge_12db": bool(a_cut["wide_all_pass"]),
        "flanger_lanes_present_only_on_A": all(
            flanger[k]["out_lane_count"] >= 1 and flanger[k]["in_lane_count"] == 0 for k in flanger
        ),
        "flanger_wet_curve": bool(flanger["FLANGER_LANE_WET"]["values"] and
                                  abs(flanger["FLANGER_LANE_WET"]["values"].get("t0", 1.0)) <= 0.02 and
                                  abs(flanger["FLANGER_LANE_WET"]["values"].get("strike", 1.0)) <= 0.02 and
                                  0.50 <= (flanger["FLANGER_LANE_WET"]["max"] or 0.0) <= 0.55),
        "flanger_feedback_curve": bool(flanger["FLANGER_LANE_FEEDBACK"]["values"] and
                                       abs(flanger["FLANGER_LANE_FEEDBACK"]["values"].get("t0", 0.0) - 0.45) <= 0.02 and
                                       abs(flanger["FLANGER_LANE_FEEDBACK"]["values"].get("strike", 0.0) - 0.72) <= 0.02),
        "flanger_period_curve": bool(flanger["FLANGER_LANE_PERIOD"]["values"] and
                                     abs(flanger["FLANGER_LANE_PERIOD"]["values"].get("t0", 0.0) - 4.0 * bar_sec) <= 0.05 and
                                     abs(flanger["FLANGER_LANE_PERIOD"]["values"].get("half", 0.0) - 2.0 * bar_sec) <= 0.05),
        "b_lpf_950_to_1800_then_opens": bool(
            lpf_vals and abs(lpf_vals.get("t0", 0.0) - 950.0) <= 100.0 and
            abs(lpf_vals.get("half", 0.0) - 1375.0) <= 350.0 and
            max(lpf_vals.get("pre_strike_30ms", 0.0), lpf_vals.get("strike", 0.0)) >= 1700.0 and
            lpf_vals.get("strike_plus_25ms", 0.0) >= 19000.0
        ),
    }
    entry["checks"] = checks
    entry["pass"] = all(checks.values())
    report["fixture"] = entry

    # Real One Kiss -> This Is What You Came For: only if local raw audio exists.
    one_dir = Path(args.onekiss_dir) if args.onekiss_dir else None
    candidates = []
    if one_dir and one_dir.is_dir():
        for a_name, b_name in [("one-kiss.wav", "this-is-what-you-came-for.wav"),
                               ("one_kiss.wav", "tiwycf.wav"),
                               ("onekiss.wav", "tiwycf.wav")]:
            if (one_dir / a_name).is_file() and (one_dir / b_name).is_file():
                candidates.append((one_dir / a_name, one_dir / b_name))
    if not candidates:
        report["real_one_kiss"] = {
            "status": "MISSING_INPUT",
            "detail": "Raw One Kiss and This Is What You Came For audio are not present locally; "
                      "no download or media model was used. Craft 6 real-track replication was NOT run.",
            "searched_dir": str(one_dir) if one_dir else None,
        }
    else:
        a_wav, b_wav = candidates[0]
        report["real_one_kiss"] = {
            "status": "INPUT_FOUND_BUT_NOT_RUN",
            "detail": "Audio pair found locally, but the real-track analysis/render pipeline requires "
                      "the production models; this acceptance harness never runs media models. "
                      "Use the documented production analysis commands separately.",
            "out_wav": str(a_wav), "in_wav": str(b_wav),
        }
    report["status"] = "PASS_WITH_MISSING_REAL_INPUT" if entry["pass"] else "FAIL"
    return report


# ---------------------------------------------------------------------------
# Markdown summary
# ---------------------------------------------------------------------------

def write_summary_md(path: Path, report: Dict[str, Any]) -> None:
    lines: List[str] = []
    lines.append("# Craft host acceptance — measured results\n")
    lines.append(f"- Base commit: `{report.get('base_commit')}`")
    lines.append(f"- Host: `{report.get('host')}`")
    lines.append(f"- Engine binary: `{report.get('bin')}`")
    lines.append(f"- Renderer: `{report.get('renderer')}`")
    lines.append(f"- Timestamp UTC: {report.get('timestamp_utc')}\n")
    lines.append("Fixture checks are synthetic host fixtures driven through the real engine; "
                 "real checks use existing cursor-pc gate WAV/analysis fixtures. "
                 "The raw One Kiss pair is explicitly reported as missing if absent.\n")
    for key in ("craft1_extractor", "craft2_pairs", "craft3_masks", "craft5_loops", "craft6_hook_drop"):
        sec = report.get(key) or {}
        lines.append(f"## {key} — {sec.get('status')}\n")
        if key == "craft1_extractor":
            f = sec.get("fixture_4min") or {}
            lines.append(f"- Fixture 4:00: single cold JVM {f.get('single_cold_jvm_extract_ms')} ms, "
                         f"batch cold-first {f.get('cold_first_batch_extract_ms')} ms, "
                         f"warmed median {f.get('warmed_median_extract_ms')} ms, "
                         f"cost_pass={f.get('cost_pass')}, drop_bar_pass={f.get('drop_bar_pass')}")
            for r in f.get("batch_jvm_runs") or []:
                lines.append(f"  - batch run {r.get('job_index')}: {r.get('extract_ms')} ms, "
                             f"bars={r.get('bars')}, drop_bars={r.get('drop_bars')}")
            rs = sec.get("real_summary") or {}
            lines.append(f"- Real tracks: n={rs.get('count')}, median {rs.get('median_extract_ms')} ms, "
                         f"max {rs.get('max_extract_ms')} ms, all<10ms={rs.get('all_under_10ms')}")
            for r in sec.get("real_tracks") or []:
                lines.append(f"  - {r['track']}: {r.get('extract_ms')} ms, {r.get('duration_ms')} ms, "
                             f"bars={r.get('bars')}, loops={r.get('loops')}")
        elif key == "craft2_pairs":
            lines.append(f"- Selected pairs: {len(sec.get('pairs_selected') or [])}; "
                         f"pass {sec.get('pass_count')}/{len(sec.get('pairs') or [])}")
            for p in sec.get("pairs") or []:
                craft = (p.get("plan") or {}).get("craft") or {}
                lines.append(
                    f"  - {p['out']}→{p['in']} gap={p['gap']:.5f} move={craft.get('move')} "
                    f"tease={craft.get('teaseBars')} carry={craft.get('carryBars')} "
                    f"mask={craft.get('mask')} loudSpan={p.get('pcm_loudness', {}).get('span_db')} dB "
                    f"dualBass={p.get('probe_dual_bass_sec')} s (engine {p.get('engine_craftDualBassMs')} ms) "
                    f"checks={p.get('checks')} pass={p.get('pass')}"
                )
                if not p.get("pass"):
                    lines.append(f"    - failure detail: render_rc={p.get('render', {}).get('rc')} "
                                 f"error={p.get('error')}")
        elif key == "craft3_masks":
            for name, e in (sec.get("fixtures") or {}).items():
                lines.append(f"- {name}: pass={e.get('pass')} checks={e.get('checks')}")
                if name == "key_clash":
                    p = e.get("pcm") or {}
                    lines.append(f"  - full 150-3500: atten {p.get('tease_150_3500_full', {}).get('b_attenuation_vs_source_db')} dB; "
                                 f"core: {p.get('tease_150_3500_core', {}).get('b_attenuation_vs_source_db') if p.get('tease_150_3500_core') else None} dB")
                elif name == "groove_clash":
                    p = e.get("pcm") or {}
                    lines.append(f"  - >4k: atten {p.get('tease_gt_4k', {}).get('b_attenuation_vs_source_db')} dB; "
                                 f"script={e.get('script_audit')}")
                else:
                    p = e.get("pcm") or {}
                    lines.append(f"  - unmaskedVocalClashSec={p.get('unmasked_vocal_clash_sec')} "
                                 f"(frames both vocal {p.get('frames_both_vocal_gt_0_45')}, within6dB {p.get('frames_within_6db')})")
                lines.append(f"  - plan={e.get('plan')}")
        elif key == "craft5_loops":
            rs = sec.get("real_summary") or {}
            lines.append(f"- Real corpus loops: {rs.get('pass_spec_boundary')}/{rs.get('loop_count')} pass; failures={rs.get('failures')}")
            e = sec.get("fixture") or {}
            lines.append(f"- Fixture 2-bar vocal loop pair: pass={e.get('pass')} auto={e.get('auto_selected_expected_move')} "
                         f"rank={e.get('selected_rank')} checks={e.get('checks')}")
            lines.append(f"  - selected_loop={e.get('selected_loop')} audit={e.get('selected_loop_audit')}")
            lines.append(f"  - wraps={e.get('wraps')} splice={e.get('wrap_splice')} "
                         f"clicks_legacy={e.get('wrap_clicks')} seam_reference={e.get('seam_reference')}")
        elif key == "craft6_hook_drop":
            e = sec.get("fixture") or {}
            lines.append(f"- Fixture HOOK_BUILD_DROP: pass={e.get('pass')} auto={e.get('auto_selected_expected_move')} "
                         f"rank={e.get('selected_rank')} checks={e.get('checks')}")
            lines.append(f"  - landing={e.get('landing')}")
            lines.append(f"  - a_cut={e.get('a_cut')}")
            lines.append(f"  - script_audit={e.get('script_audit')}")
            lines.append(f"  - pcm_b_muffle_gt4k={e.get('pcm_b_muffle_gt4k')}")
            lines.append(f"- Real One Kiss pair: {sec.get('real_one_kiss')}")
        lines.append("")
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------

def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--bin", required=True, type=Path, help="djmix-analysis launcher")
    ap.add_argument("--renderer", required=True, type=Path, help="loop_mix_renderer_ab_main")
    ap.add_argument("--native-lib", type=Path, default=None, help="dir containing libbitchord_analysis.so")
    ap.add_argument("--real-data", required=True, type=Path, help="gate data dir (wav/, reg/an-craft/)")
    ap.add_argument("--work", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--onekiss-dir", default=None, help="optional local dir with one-kiss.wav and this-is-what-you-came-for.wav")
    ap.add_argument("--base-commit", default=None)
    ap.add_argument("--only", default=None, help="comma list: craft1,craft2,craft3,craft5,craft6")
    args = ap.parse_args(argv)
    args.bin = args.bin.resolve()
    args.renderer = args.renderer.resolve()
    args.real_data = args.real_data.resolve()
    args.work = args.work.resolve()
    args.out = args.out.resolve()
    args.out.mkdir(parents=True, exist_ok=True)
    args.work.mkdir(parents=True, exist_ok=True)
    env = os.environ.copy()
    if args.native_lib is not None:
        env["JAVA_OPTS"] = f"-Djava.library.path={args.native_lib.resolve()} -Xmx1500m"
    only = set((args.only or "craft1,craft2,craft3,craft5,craft6").split(","))
    report: Dict[str, Any] = {
        "base_commit": args.base_commit,
        "host": os.uname().nodename,
        "bin": str(args.bin),
        "renderer": str(args.renderer),
        "real_data": str(args.real_data),
        "timestamp_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
    }
    fixtures = fx.generate_all(args.work / "fixtures")
    write_json(args.out / "fixtures.json", {
        k: {kk: (str(vv) if isinstance(vv, Path) else vv) for kk, vv in v.items()}
        for k, v in fixtures.items()
    })
    if "craft1" in only:
        print("[craft-acceptance] craft1 extractor cost", flush=True)
        report["craft1_extractor"] = check_craft1_extractor(args, env, fixtures, args.work)
        write_json(args.out / "report.json", report)
    if "craft2" in only:
        print("[craft-acceptance] craft2 ten real pairs", flush=True)
        report["craft2_pairs"] = check_craft2_pairs(args, env, args.work)
        write_json(args.out / "report.json", report)
    if "craft3" in only:
        print("[craft-acceptance] craft3 clash masks", flush=True)
        report["craft3_masks"] = check_craft3_masks(args, env, fixtures, args.work)
        write_json(args.out / "report.json", report)
    if "craft5" in only:
        print("[craft-acceptance] craft5 loops", flush=True)
        report["craft5_loops"] = check_craft5_loops(args, env, fixtures, args.work)
        write_json(args.out / "report.json", report)
    if "craft6" in only:
        print("[craft-acceptance] craft6 hook build drop", flush=True)
        report["craft6_hook_drop"] = check_craft6_hook(args, env, fixtures, args.work)
        write_json(args.out / "report.json", report)
    write_json(args.out / "report.json", report)
    write_summary_md(args.out / "report.md", report)
    statuses = {k: (report.get(k) or {}).get("status") for k in (
        "craft1_extractor", "craft2_pairs", "craft3_masks", "craft5_loops", "craft6_hook_drop") if k in report}
    print(json.dumps(statuses, indent=2), flush=True)
    ok = all(v in ("PASS", "PASS_WITH_MISSING_REAL_INPUT") for v in statuses.values())
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
