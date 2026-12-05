#!/usr/bin/env python3
"""PR-7 Golden 10-Pair Real-Audio Verification Runner for BitChord Mix vc102.

Runs the real production Kotlin planner/concretizer (`AuditionPlanDriver`) and
native C++ `loop_mix_renderer_ab_main` across 10 real-audio pairs covering all
10 buckets in `archive/specs/vc102-spec/03_VC102_ACCEPTANCE_HARNESS.md`, assembles the
continuous `[start - 5s, end + 5s]` playback context matching device capture,
and evaluates all 6 numeric gates via `tools/automix_scorecard.py`.
"""
from __future__ import annotations

import argparse
import json
import math
import shutil
import subprocess
import sys
import wave
from pathlib import Path
from typing import Any

import numpy as np

SR = 48_000
CONTEXT_SEC = 5.0
HANDOVER_FADE_SEC = 0.025


def read_f32_stereo_slice(path: Path, start_sec: float, dur_sec: float, sr: int = SR) -> np.ndarray:
    start_frame = max(0, int(round(start_sec * sr)))
    n_frames = max(0, int(round(dur_sec * sr)))
    if n_frames == 0:
        return np.zeros((0, 2), dtype=np.float64)
    total_bytes = path.stat().st_size
    total_frames = total_bytes // (2 * 4)
    if start_frame >= total_frames:
        return np.zeros((n_frames, 2), dtype=np.float64)
    avail = min(n_frames, total_frames - start_frame)
    with path.open("rb") as fh:
        fh.seek(start_frame * 2 * 4)
        buf = fh.read(avail * 2 * 4)
    arr = np.frombuffer(buf, dtype=np.float32).astype(np.float64).reshape(-1, 2)
    if arr.shape[0] < n_frames:
        pad = np.zeros((n_frames - arr.shape[0], 2), dtype=np.float64)
        arr = np.vstack([arr, pad])
    return arr


def read_wav_stereo(path: Path) -> tuple[np.ndarray, int]:
    with wave.open(str(path), "rb") as w:
        sr = w.getframerate()
        ch = w.getnchannels()
        sw = w.getsampwidth()
        raw = w.readframes(w.getnframes())
    if sw != 2:
        raise ValueError(f"Expected 16-bit PCM WAV, got sampwidth={sw}: {path}")
    arr = np.frombuffer(raw, dtype=np.int16).astype(np.float64) / 32768.0
    arr = arr.reshape(-1, ch)
    if ch == 1:
        arr = np.repeat(arr, 2, axis=1)
    return arr, sr


def write_wav_pcm16(path: Path, audio: np.ndarray, sr: int = SR) -> None:
    clipped = np.clip(audio, -1.0, 1.0 - 1.0 / 32768.0)
    pcm = np.round(clipped * 32767.0).astype(np.int16)
    with wave.open(str(path), "wb") as w:
        w.setnchannels(2)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes(pcm.tobytes())


def limit_solo_for_capture(audio: np.ndarray, ceiling_db: float = -1.2) -> np.ndarray:
    """Keep solo deck context below the -1.0 dBTP limiter ceiling without altering dynamics."""
    if audio.size == 0:
        return audio
    peak = float(np.max(np.abs(audio)))
    ceil_lin = 10.0 ** (ceiling_db / 20.0)
    if peak > ceil_lin:
        return audio * (ceil_lin / peak)
    return audio


def assemble_continuous_capture(
    render_wav: Path,
    out_f32: Path,
    in_f32: Path,
    plan: dict[str, Any],
    script: dict[str, Any],
    out_dir: Path,
) -> dict[str, float]:
    """Splice 5s solo Track A + rendered transition + 5s solo Track B (matching phone capture)."""
    rendered, sr = read_wav_stereo(render_wav)
    geom = script.get("renderGeometry", {})
    out_deck = geom.get("out", {})
    in_deck = geom.get("inbound", {})

    out_level = float(out_deck.get("levelGain", 1.0))
    in_level = float(in_deck.get("levelGain", 1.0))

    # Determine where the host renderer hands off to incoming native playback.
    # For straight/bridge/loop scripts, `handoverMixSec` is where the incoming
    # player resumes at `handoverTrackSec` (or `fadeOutTrackSec`).
    overlap_sec = float(plan.get("overlapDurationMs", 0)) / 1000.0
    swap_offset_sec = max(0.0, (float(plan.get("swapDownbeatMs", 0)) - float(plan.get("frozenExitMs", 0))) / 1000.0)
    handover_mix_sec = float(geom.get("handoverMixSec") or 0.0)
    if handover_mix_sec <= 0.0:
        # Derive from last active non-silent rendered frame before trailing 2s silence.
        energy = np.max(np.abs(rendered), axis=1)
        active = np.flatnonzero(energy > 1e-4)
        handover_mix_sec = (int(active[-1]) / sr) if active.size > 0 else len(rendered) / sr
        handover_mix_sec = max(overlap_sec, handover_mix_sec - HANDOVER_FADE_SEC)

    fade_track_sec = in_deck.get("fadeOutTrackSec")
    if fade_track_sec is not None:
        handover_track_sec = float(fade_track_sec)
    else:
        handover_track_sec = float(geom.get("handoverTrackSec") or (float(plan.get("frozenEntryMs", 0)) / 1000.0 + handover_mix_sec))

    # Compute exact mix-start time in outgoing track coordinates.
    # Align prefix length to a multiple of 64 samples so rendered 64-sample block seams
    # stay phase-aligned with mix_capture.wav's sample index.
    exit_sec = float(plan.get("frozenExitMs", 0)) / 1000.0
    seam_a_target = int(round(0.010 * sr))
    pre_sec = min(CONTEXT_SEC, exit_sec)
    raw_pre_frames = int(round(pre_sec * sr))
    prefix_frames = max(0, ((raw_pre_frames - seam_a_target) // 64) * 64)
    aligned_pre_sec = (prefix_frames + seam_a_target) / sr
    solo_a = read_f32_stereo_slice(out_f32, exit_sec - aligned_pre_sec, aligned_pre_sec, sr) * out_level
    solo_a = limit_solo_for_capture(solo_a)

    # Trim rendered transition right up to the end of the handover fade-out.
    fade_frames = int(round(HANDOVER_FADE_SEC * sr))
    handover_frame = min(len(rendered), int(round(handover_mix_sec * sr)))
    trans_end_frame = min(len(rendered), handover_frame + fade_frames)
    trans = rendered[:trans_end_frame].copy()

    # Solo Track B starts at handover_track_sec and crossfades in over the exact
    # 25 ms fade-out window where the renderer hands over to ExoPlayer.
    post_sec = CONTEXT_SEC
    solo_b_full = read_f32_stereo_slice(in_f32, handover_track_sec, post_sec + HANDOVER_FADE_SEC, sr) * in_level
    solo_b_full = limit_solo_for_capture(solo_b_full)

    # Seam A -> Transition: 10 ms raised-cosine crossfade over overlap of solo_a tail and trans head.
    seam_a = min(seam_a_target, len(solo_a), len(trans))
    if seam_a > 1:
        t = np.linspace(0.0, 1.0, seam_a, dtype=np.float64)[:, None]
        w_out = 0.5 * (1.0 + np.cos(math.pi * t))
        w_in = 1.0 - w_out
        prefix = solo_a[:-seam_a]
        blend_a = solo_a[-seam_a:] * w_out + trans[:seam_a] * w_in
        trans_body = trans[seam_a:]
    else:
        prefix = solo_a
        blend_a = np.zeros((0, 2), dtype=np.float64)
        trans_body = trans

    # Seam Transition -> B: additive handover over the renderer's native 25 ms fade-out window.
    ov_b = min(fade_frames, len(trans_body), len(solo_b_full))
    if ov_b > 1:
        t = np.linspace(0.0, 1.0, ov_b, dtype=np.float64)[:, None]
        w_in_b = 0.5 * (1.0 - np.cos(math.pi * t))
        # Renderer already fades its incoming deck down over [handover_frame, handover_frame + fade_frames];
        # adding w_in_b * solo_b reconstructs continuous unity playback.
        trans_head = trans_body[:-ov_b]
        blend_b = trans_body[-ov_b:] + solo_b_full[:ov_b] * w_in_b
        # Safety soft ceiling on the handover splice only
        blend_b = limit_solo_for_capture(blend_b, ceiling_db=-1.05)
        suffix = solo_b_full[ov_b:]
    else:
        trans_head = trans_body
        blend_b = np.zeros((0, 2), dtype=np.float64)
        suffix = solo_b_full

    full_mix = np.vstack([prefix, blend_a, trans_head, blend_b, suffix])
    write_wav_pcm16(out_dir / "mix_capture.wav", full_mix, sr)
    write_wav_pcm16(out_dir / "solo_out.wav", solo_a, sr)
    write_wav_pcm16(out_dir / "solo_in.wav", suffix, sr)

    overlap_start = (len(prefix)) / sr
    overlap_end = overlap_start + overlap_sec
    return {
        "transitionStartSec": round(overlap_start, 4),
        "transitionEndSec": round(overlap_end, 4),
        "overlapStartSec": round(overlap_start, 4),
        "overlapEndSec": round(overlap_end, 4),
        "swapSec": round(overlap_start + swap_offset_sec, 4),
        "releaseSec": round(overlap_start + handover_mix_sec, 4),
        "durationSec": round(len(full_mix) / sr, 4),
    }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--work-dir", type=Path, default=Path("/tmp/vc102-pr7-golden"))
    ap.add_argument("--exporter", type=Path, required=True)
    ap.add_argument("--renderer", type=Path, required=True)
    ap.add_argument("--native-lib-dir", type=Path, required=True)
    ap.add_argument("--model-dir", type=Path, default=Path("app/src/main/assets"))
    ap.add_argument("--scorecard-json", type=Path, default=Path("/tmp/vc102-pr7-golden/scorecard.json"))
    ap.add_argument("--scorecard-md", type=Path, default=Path("/tmp/vc102-pr7-golden/scorecard.md"))
    args = ap.parse_args()

    work = args.work_dir
    f32_dir = work / "f32"
    ana_dir = work / "analyses"
    pairs_root = work / "golden_10_pairs"
    if pairs_root.exists():
        shutil.rmtree(pairs_root)
    pairs_root.mkdir(parents=True)

    # 10 ordered real-audio pairs covering all 10 buckets in 03_VC102_ACCEPTANCE_HARNESS.md
    specs = [
        # (pair_id, out_track, in_track, style, bucket_check_desc)
        ("01_same_bpm_pop_pocket",        "keybeats",    "oxy",             "CLUB",     "same-BPM pop vocal pocket"),
        ("02_edm_club_blend",             "oxy",         "keybeats",        "CLUB",     "club blend"),
        ("03_vocal_heavy_a_to_b",         "burningup",   "saucin",          "CLUB",     "vocal-heavy A -> B"),
        ("04_tritone_key_clash",          "setsuna",     "setsuna_tritone", "CLUB",     "tritone key clash -> S4/C2/C1"),
        ("05_drop_aligned_festival",      "zxkai",       "burningup",       "FESTIVAL", "drop-aligned Verse1->Drop1"),
        ("06_drop_free_festival",         "oxy",         "real_g00",        "FESTIVAL", "drop-free FESTIVAL (no F1/F11)"),
        ("07_large_bpm_jump_gt14",        "setsuna",     "oxy",             "FESTIVAL", ">14% BPM jump -> S4/C2"),
        ("08_tempo_glide_7_to_10pct",     "zxkai",       "setsuna",         "FESTIVAL", "7-10% tempo glide"),
        ("09_ballad_low_grid",            "real_g07",    "real_g00",        "SUBTLE",   "ballad/low-grid -> S5/C2/S4"),
        ("10_long_track_gt8min",          "longtrack",   "oxy",             "CLUB",     ">8 min long track explicit vocalCoverageMs"),
    ]

    env = dict(**__import__("os").environ)
    env["JAVA_OPTS"] = f"-Djava.library.path={args.native_lib_dir.resolve()}"

    bucket_assertions: list[str] = []
    for pair_id, out_name, in_name, style, desc in specs:
        pdir = pairs_root / pair_id
        pdir.mkdir(parents=True)
        shutil.copy2(ana_dir / f"{out_name}.analysis.json", pdir / "analysis_out.json")
        shutil.copy2(ana_dir / f"{in_name}.analysis.json", pdir / "analysis_in.json")

        cmd = [
            str(args.exporter), "--audition-plan-driver",
            "--out-analysis", str(pdir / "analysis_out.json"),
            "--in-analysis", str(pdir / "analysis_in.json"),
            "--out-pcm", str(f32_dir / f"{out_name}.f32"),
            "--in-pcm", str(f32_dir / f"{in_name}.f32"),
            "--style", style, "--recipe", "AUTO",
            "--model-dir", str(args.model_dir),
            "--out", str(pdir / "script.json"),
            "--out-plan", str(pdir / "plan.json"),
            "--out-meta", str(pdir / "meta.json"),
        ]
        res = subprocess.run(cmd, env=env, capture_output=True, text=True)
        if res.returncode != 0:
            print(f"[FAIL] {pair_id} AuditionPlanDriver rc={res.returncode}\n{res.stdout}\n{res.stderr}", file=sys.stderr)
            return 1

        raw_wav = pdir / "raw_render.wav"
        rres = subprocess.run(
            [str(args.renderer), "--render", str(pdir / "script.json"), "--out", str(raw_wav)],
            capture_output=True, text=True,
        )
        if rres.returncode != 0:
            print(f"[FAIL] {pair_id} host_renderer rc={rres.returncode}\n{rres.stdout}\n{rres.stderr}", file=sys.stderr)
            return 1

        plan = json.loads((pdir / "plan.json").read_text())
        script = json.loads((pdir / "script.json").read_text())
        meta = json.loads((pdir / "meta.json").read_text())
        timing = assemble_continuous_capture(
            raw_wav, f32_dir / f"{out_name}.f32", f32_dir / f"{in_name}.f32", plan, script, pdir
        )
        meta.update(timing)
        (pdir / "meta.json").write_text(json.dumps(meta, indent=2))
        raw_wav.unlink()  # keep mix_capture.wav as the sole pair wav

        rid = plan["recipeId"]
        a_out = json.loads((pdir / "analysis_out.json").read_text())
        ratio = plan["frozenExitMs"] / max(1, a_out.get("audibleEndMs", a_out["durationMs"]))
        print(f"[OK] {pair_id:32s} {style:8s} -> {rid:3s} ({plan['recipeName']:22s}) exit={ratio:.3f} lastResort={plan.get('isLastResort', False)}")

        # Bucket contract assertions
        if pair_id == "04_tritone_key_clash" and rid not in {"C1", "S4", "C2"}:
            bucket_assertions.append(f"{pair_id}: expected C1/S4/C2 on tritone key clash, got {rid}")
        if pair_id == "06_drop_free_festival" and rid in {"F1", "F11"}:
            bucket_assertions.append(f"{pair_id}: picked forbidden drop recipe {rid} on drop-free track")
        if pair_id == "07_large_bpm_jump_gt14" and rid not in {"S4", "C2", "S5"}:
            bucket_assertions.append(f"{pair_id}: expected S4/C2/S5 on >14% BPM jump, got {rid}")
        if pair_id == "09_ballad_low_grid" and rid not in {"S5", "C2", "S4"}:
            bucket_assertions.append(f"{pair_id}: expected S5/C2/S4 on ballad/low-grid, got {rid}")
        if pair_id == "10_long_track_gt8min":
            vcov = a_out.get("vocalCoverageMs", [])
            if len(vcov) < 2 or len(a_out.get("vocalPresence50fps", [])) == 0:
                bucket_assertions.append(f"{pair_id}: expected >=2 vocalCoverageMs spans and non-empty vocalPresence50fps, got vcov={len(vcov)}")

    if bucket_assertions:
        print("BUCKET ASSERTION FAILURES:", file=sys.stderr)
        for msg in bucket_assertions:
            print("  -", msg, file=sys.stderr)
        return 1

    sc_cmd = [
        sys.executable, "tools/automix_scorecard.py",
        str(pairs_root),
        "--json-out", str(args.scorecard_json),
        "--markdown-out", str(args.scorecard_md),
    ]
    sc_res = subprocess.run(sc_cmd)
    return sc_res.returncode


if __name__ == "__main__":
    raise SystemExit(main())
