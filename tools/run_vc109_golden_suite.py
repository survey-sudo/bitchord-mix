#!/usr/bin/env python3
"""Production JVM/native audition, fail-closed independent WAV energy/beat audits.

Requires numpy/scipy (the DVB audition venv supplies both). No APK/version work.
Raw model beats, PCM onset times and FFmpeg metadata are retained per case.
"""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import re
import subprocess
import sys
import wave

import numpy as np
from scipy import ndimage, signal

if __package__:
    from .audition import generate_synthetic_pairs as fixtures
    from .run_vc108_golden_suite import run_to_log, write_json
else:
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from audition import generate_synthetic_pairs as fixtures
    from run_vc108_golden_suite import run_to_log, write_json

ROOT = Path(__file__).resolve().parents[1]
FFMPEG = "/usr/bin/ffmpeg"
MODEL = ROOT / "web/app/public/models/beat_this_final0_q8.onnx"
STEM_CASES = [("edm_peak_128_to_128", "FESTIVAL"), ("edm_peak_128_to_128", "CLUB"),
              ("pop_vocal_118_to_120", "FESTIVAL"), ("pop_vocal_118_to_120", "CLUB"),
              ("dubstep_futurebass_140_to_150", "FESTIVAL"), ("rnb_smooth_92_to_94", "SUBTLE")]
FLAGSHIP = {"DROP_SWAP", "DOUBLE_DROP", "STEM_MASHUP_VOCAL_OVER", "LOOP_ROLL_DROP_SLAM",
            "CALL_RESPONSE_BASS_DRUM_TRADE", "SPLIT_TIMELINE_LOOP_CARRY_V2", "STAGGERED_STEM_SHUFFLE",
            "POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE"}
GATES = {"G1_PHRASE", "G2_DUAL_VOCAL", "G3_SUB_BASS", "G4_ENERGY", "G5_KICK_LOCK", "G6_HARMONY"}


def canonical_cases():
    return [(pair, mode, False) for pair in fixtures.VC108_PAIR_SPECS for mode in ("SUBTLE", "CLUB", "FESTIVAL")] + [
        (pair, mode, True) for pair, mode in STEM_CASES]


def read_wave(path):
    with wave.open(str(path), "rb") as stream:
        if stream.getnchannels() != 2 or stream.getsampwidth() != 2 or stream.getframerate() != 48000:
            raise ValueError(f"Expected PCM16 stereo 48 kHz WAV: {path}")
        return np.frombuffer(stream.readframes(stream.getnframes()), dtype="<i2").reshape(-1, 2).astype(np.float64) / 32768


def write_wave(path, pcm):
    with wave.open(str(path), "wb") as stream:
        stream.setparams((2, 2, 48000, 0, "NONE", "not compressed"))
        stream.writeframes(np.rint(pcm * 32768).clip(-32768, 32767).astype("<i2").tobytes())


def ebur128(path, directory, label):
    metadata = directory / f"{label}.ebur128.txt"
    command = [FFMPEG, "-nostdin", "-hide_banner", "-y", "-i", str(path), "-af",
               f"ebur128=metadata=1:peak=true,ametadata=print:file={metadata}", "-f", "null", "-"]
    run_to_log(command, directory / f"{label}.ffmpeg.log")
    records, now = [], None
    for line in metadata.read_text().splitlines():
        if line.startswith("frame:"):
            now = {"time": float(line.split("pts_time:")[1]) + .1}
            records.append(now)
        elif now is not None and line.startswith("lavfi.r128."):
            key, value = line.split("=", 1)
            now[key.removeprefix("lavfi.r128.")] = float(value)
    if not records or any("M" not in record or "S" not in record for record in records):
        raise ValueError("Missing independent FFmpeg rolling loudness")
    peaks = [value for record in records for key, value in record.items() if key == "true_peak" or key.startswith("true_peaks_ch")]
    if not peaks or max(peaks) <= 0:
        raise ValueError("Missing independent FFmpeg true peak")
    # FFmpeg prints linear true peaks to three decimals. Use the upper rounding
    # edge so metadata rounding cannot admit a sample just above -0.95 dBTP.
    return records, 20 * math.log10(max(peaks) + .0005)


def energy_audit(directory, row, tracks):
    script = json.loads((directory / "script.json").read_text())
    rendered = read_wave(directory / "transition.wav")
    outgoing, incoming = (read_wave(track["wav"]) for track in tracks)
    geometry = script["renderGeometry"]
    a, b = geometry["out"], geometry["inbound"]
    def physical(deck, position):
        loop_start, loop_end = deck["loopStartFrame"], deck["loopEndFrame"]
        release = deck.get("releaseAtFrame")
        if loop_end > loop_start and position >= loop_end:
            if release is None or position < release:
                position = loop_start + (position - loop_start) % (loop_end - loop_start)
            else:
                position = loop_end + position - release
        return round(deck["regionStartSec"] * 48000 + position)
    a_at = physical(a, np.interp(0, a["knotFrames"], a["knotPositions"]))
    last = len(rendered)
    b_at = physical(b, np.interp(last, b["knotFrames"], b["knotPositions"]) +
                 max(0, last - b["knotFrames"][-1]) * (1 if b["runOn"] else
                     (b["knotPositions"][-1] - b["knotPositions"][-2]) / (b["knotFrames"][-1] - b["knotFrames"][-2])))
    # Three complete short-term windows need >=3s of source, plus one
    # FFmpeg metadata cadence when the render length is not a 100ms multiple.
    context_seconds = 3.2
    context = round(context_seconds * 48000)
    if a_at < context or b_at < 0 or b_at + context > len(incoming):
        raise ValueError(f"Insufficient real pre/post context: pre={a_at}, post={len(incoming)-b_at}")
    # Context is actual source PCM, with no planner loudness or native measured values.
    audit_wave = directory / "audit-context.wav"
    write_wave(audit_wave, np.concatenate((outgoing[a_at-context:a_at], rendered, incoming[b_at:b_at+context])))
    records, _ = ebur128(audit_wave, directory, "context")
    _, peak = ebur128(directory / "transition.wav", directory, "transition")
    deltas = {"M": [], "S": []}
    baselines = {}
    for key, window in (("M", .4), ("S", 3.0)):
        end = context_seconds + len(rendered) / 48000
        # Average only fully formed windows contained in actual source context;
        # a single beat trough must not become the entire local M baseline.
        pre = [r[key] for r in records if window <= r["time"] <= context_seconds + .001 and r[key] > -70]
        post = [r[key] for r in records if end + window <= r["time"] <= end + context_seconds + .001 and r[key] > -70]
        if not pre or not post:
            raise ValueError(f"No finite FFmpeg {key} local baseline")
        mean_power = lambda values: 10 * math.log10(float(np.mean(10 ** (np.array(values) / 10))))
        baseline_a, baseline_b = mean_power(pre), mean_power(post)
        baselines[key] = {"preLufs": baseline_a, "postLufs": baseline_b}
        for record in records:
            center = record["time"] - window / 2 - context_seconds
            # Require positive overlap: a window ending exactly at mix start
            # contains only unmodified source context, not rendered audio.
            if record["time"] > context_seconds + 1e-6 and record["time"] - window < end - 1e-6:
                progress = np.clip(center / (len(rendered) / 48000), 0, 1)
                reference = baseline_a + (baseline_b - baseline_a) * progress
                deltas[key].append({"centerSec": float(center), "deltaLu": float(record[key] - reference)})
    values = [item["deltaLu"] for series in deltas.values() for item in series]
    if not values or not all(math.isfinite(value) for value in values):
        raise ValueError("FFmpeg reported non-finite rolling energy; inspect context.ebur128.txt for silent output")
    result = {"source": "FFMPEG_EBUR128", "baseline": baselines, "rolling": deltas,
              "dipLu": min(values), "spikeLu": max(values), "truePeakDbtp": peak,
              "finiteSamples": bool(np.isfinite(rendered).all()), "wavSha256": hashlib.sha256((directory / "transition.wav").read_bytes()).hexdigest()}
    write_json(directory / "independent-energy.json", result)
    return result


def onset_audit(pcm, model_beats):
    """Refine independent model beats with coincident measured attack times.

    The period comes only from model/audio; no source grid, tempo or planned knot is an input.
    All intervals are retained, including missed/spurious beats. No outlier removal for grading.
    """
    mono = pcm.mean(axis=1)
    rises = []
    for band in ((35, 180), (40, 10000)):
        samples = signal.sosfilt(signal.butter(3, band, btype="bandpass", fs=48000, output="sos"), mono)
        samples = samples[:len(samples)//48*48].reshape(-1, 48)
        power = np.mean(samples*samples, axis=1)
        # A 1ms RMS window resolves the bass carrier, not its attack envelope.
        # Smooth power over 10ms while retaining a 1ms timestamp cadence.
        env = np.sqrt(np.maximum(0, ndimage.uniform_filter1d(power, 10)))
        previous = np.roll(env, 8)
        rise = np.maximum(0, env - previous) / np.maximum(
            np.maximum(env, previous) + .01 * np.percentile(env, 95), 1e-12)
        rise[:8] = 0
        rises.append(rise)
    # Require simultaneous low-band and broadband growth: sustained bass lobes,
    # vocal vibrato and a loud late snare are not interchangeable kick attacks.
    attack = rises[0] * rises[1]
    beat_ms = np.array(model_beats) * 1000
    if len(beat_ms) < 8:
        raise ValueError("Independent model returned fewer than 8 beats")
    period = float(np.median(np.diff(beat_ms)))
    if not 200 <= period <= 1600:
        raise ValueError("Independent beat period outside auditable range")
    peaks, _ = signal.find_peaks(attack, distance=10, prominence=.01)
    refined = []
    matched = []
    for beat in beat_ms:
        candidates = peaks[np.abs(peaks - beat) <= min(100, period * .22)]
        if not len(candidates):
            refined.append(float(beat)); matched.append(False)
        else:
            # The independent model supplies a soft association prior, never a
            # replacement timestamp. A remote, loud note must not steal a real
            # nearby onset. This 50ms scale is independent of the 18ms gate;
            # measured phase jumps and missing/doubled intervals remain visible.
            association = attack[candidates] / (1 + ((candidates - beat) / 50)**2)
            peak = int(candidates[np.argmax(association)])
            refined.append(float(peak)); matched.append(True)
    spacing = np.diff(refined)
    # Compare each spacing to an independently estimated local tempo, preserving model gaps.
    residuals = [float(abs(value - np.median(spacing[max(0,i-4):min(len(spacing),i+5)]))) for i, value in enumerate(spacing)]
    return {"method": "Beat This final0 + coincident relative-energy attacks (10ms RMS, 1ms cadence)", "periodMs": period,
            "modelBeatsMs": beat_ms.tolist(), "associationScaleMs": 50,
            "onsetPeaksMs": peaks.tolist(), "refinedBeatsMs": refined, "matched": matched,
            "spacingMs": spacing.tolist(), "spacingResidualMs": residuals,
            "maxDiscontinuityMs": max(residuals), "onsetMatchedFraction": sum(matched)/len(matched)}


def beat_audit(cli, directory, env, beat_matched=True):
    command = [str(cli), "--rendered-beat-audit", "--wav", str(directory / "transition.wav"), "--model", str(MODEL),
               "--out", str(directory / "beat-this.json")]
    if not beat_matched:
        command.append("--non-beatmatched")
    run_to_log(command, directory / "beat-this.log", env=env)
    model = json.loads((directory / "beat-this.json").read_text())
    if model["inputFrames"] <= 0 or model["coveredFrames"] != model["inputFrames"]:
        raise ValueError("Independent inference did not cover the rendered audio")
    if not model.get("gridUsable", True):
        if beat_matched or model.get("beatLockApplicable") is not False:
            raise ValueError("Beatmatched render has no usable independent grid")
        result = {"method": "Completed final0 inference; insufficient peaks for a usable grid",
                  "beatLockApplicable": False, "gridUsable": False, "rawBeatsSec": model["beatsSec"]}
    else:
        result = onset_audit(read_wave(directory / "transition.wav"), model["beatsSec"])
    result.update(source="RENDERED_WAV_BEAT_THIS_AND_ONSETS", modelSha256=model["modelSha256"],
                  inputFrames=model["inputFrames"], coveredFrames=model["coveredFrames"])
    write_json(directory / "independent-beat.json", result)
    return result


def verdict(row):
    failures = []
    evidence = row.get("acousticVerification", {})
    native = evidence.get("nativeVerifier") or {}
    if native.get("source") != "NATIVE_PCM" or evidence.get("unavailableEvidence") != [] or set(evidence.get("gates", {})) != GATES or any(
            value is not True for value in evidence.get("gates", {}).values()) or evidence.get("verdict") not in {"PASSED", "REPAIRED"}:
        failures.append("native G1-G6")
    audio = row.get("renderedAudioMetrics") or {}
    energy = row.get("independentEnergy") or {}
    if not energy or energy.get("dipLu", -math.inf) < -3 or energy.get("spikeLu", math.inf) > 2.5:
        failures.append("FFmpeg energy")
    if energy.get("finiteSamples") is not True or audio.get("exit_gate_violations") != 0 or energy.get("truePeakDbtp", math.inf) > -.95 or audio.get("true_peak_dbtp", math.inf) > -.95:
        failures.append("peak/exit/finite")
    beat = row.get("independentBeat") or {}
    if not beat or (row.get("beatMatched") and (beat.get("beatLockApplicable") is False or beat.get("gridUsable") is False or
            beat.get("maxDiscontinuityMs", math.inf) > 18 or beat.get("onsetMatchedFraction", 0) < .75)):
        failures.append("independent beat lock")
    if row.get("djLevel") == "FESTIVAL" and (row.get("archetypeTechnique") not in FLAGSHIP or row.get("classicFallback") is not False):
        failures.append("Festival character")
    if row.get("stemsEnabled") and row.get("stemCount", 0) != 8:
        failures.append("stem binding")
    if row.get("error"):
        failures.append("execution error")
    return failures


def run_case(cli, renderer, directory, pair, mode, stems, tracks, generation, env, history=None, recent_techniques=()):
    if directory.exists() and history is not None:
        archive = history / pair / directory.name
        archive.parent.mkdir(parents=True, exist_ok=True)
        directory.rename(archive)
        # Completed/failed WAVs and evidence survive; raw regions can be
        # regenerated from source WAVs and the retained geometry/hashes.
        for scratch in archive.rglob("*.f32"):
            scratch.unlink()
    directory.mkdir(parents=True, exist_ok=True)
    command = [str(cli), "--audition-plan-driver", "--vc108", "--pair-id", pair, "--style", mode,
               "--out-dir", str(directory), "--renderer", str(renderer), "--generation", str(generation)]
    if recent_techniques:
        command.extend(("--recent-techniques", ",".join(recent_techniques[-3:])))
    for side, track in zip(("out", "in"), tracks):
        command.extend((f"--{side}-analysis", str(track["analysis"]), f"--{side}-wav", str(track["wav"]), f"--{side}-genre", track["genre"]))
        if stems:
            command.extend((f"--{side}-synthetic-stems", str(track["stems"])))
    write_json(directory / "command.json", {"argv": command})
    row = {"pairId": pair, "djLevel": mode}
    try:
        run_to_log(command, directory / "cli.log", env=env)
        row = json.loads((directory / "scorecard.json").read_text())
        # Audit each surviving rendered WAV even when another audit fails.
        errors = []
        for name, audit in (("independentEnergy", lambda: energy_audit(directory, row, tracks)),
                            ("independentBeat", lambda: beat_audit(cli, directory, env, row.get("beatMatched", True)))):
            try:
                row[name] = audit()
            except (RuntimeError, subprocess.SubprocessError, OSError, ValueError) as failure:
                errors.append(f"{name}: {failure}")
        if errors:
            row["error"] = "; ".join(errors)
    except (RuntimeError, subprocess.SubprocessError, OSError, ValueError) as failure:
        row["error"] = str(failure)
    finally:
        # WAVs, source identities, geometry and receipts are the evidence. Raw
        # prepared slices can be reproduced and must not accumulate on failure.
        for scratch in directory.rglob("*.f32"):
            scratch.unlink()
    row.update(stemsEnabled=stems, artifacts=str(directory))
    row["failedGates"] = verdict(row)
    row["overallVerdict"] = "FAILED" if row["failedGates"] else "PASS"
    write_json(directory / "scorecard.json", row)
    return row


def report_table(rows):
    lines = ["| Pair | Mode | Stems | Technique | Native dBTP | FFmpeg dBTP | Dip LU | Spike LU | Beat ms | Native | Overall |",
             "|---|---|---|---|---:|---:|---:|---:|---:|---|---|"]
    for row in rows:
        audio, energy, beat = (row.get(key) or {} for key in ("renderedAudioMetrics", "independentEnergy", "independentBeat"))
        number = lambda source, key: f"{source[key]:.2f}" if isinstance(source.get(key), (int, float)) else "—"
        lines.append(f"| {row['pairId']} | {row['djLevel']} | {row.get('stemsEnabled', False)} | {row.get('archetypeTechnique','—')} | "
                     f"{number(audio,'true_peak_dbtp')} | {number(energy,'truePeakDbtp')} | {number(energy,'dipLu')} | {number(energy,'spikeLu')} | "
                     f"{number(beat,'maxDiscontinuityMs')} | {row.get('acousticVerification',{}).get('verdict','—')} | {row['overallVerdict']} |")
    return lines


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", "--out-dir", type=Path, default=Path("/tmp/vc109-golden-audition"))
    parser.add_argument("--skip-build", action="store_true")
    parser.add_argument("--case", help="Optional pair substring for focused diagnosis; partial runs cannot pass the suite")
    parser.add_argument("--skip-owner", action="store_true", help="Focused diagnosis only; real owner files are still inventoried")
    parser.add_argument("--model-dir", type=Path, default=ROOT / "app/src/main/assets",
                        help="Directory containing pinned production nirovi/Syvenu models for real owner analysis")
    args = parser.parse_args()
    out = args.out.resolve()
    if out.is_relative_to(ROOT):
        parser.error("Output must be outside the checkout")
    out.mkdir(parents=True, exist_ok=True)
    history = out.parent / (out.name + "-history") / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
    renderer = Path("/tmp/loopmix_ab")
    env = dict(os.environ, ANDROID_HOME=os.environ.get("ANDROID_HOME", "/home/boxes/android-sdk"))
    env["JAVA_OPTS"] = "-Xmx1536m -Djava.library.path=" + str(ROOT / "djmix-analysis/build/host-native")
    if not args.skip_build:
        run_to_log([str(ROOT / "tools/audition/build_host_renderer.sh"), "-o", str(renderer)], out / "build-native.log")
        run_to_log([str(ROOT / "gradlew"), ":djmix-analysis:installDist", ":djmix-analysis:buildHostAnalysis", "--no-daemon", "--max-workers=1",
                    "-Dorg.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=384m", "-Dkotlin.daemon.jvm.options=-Xmx768m"], out / "build-jvm.log", env=env)
    cli = ROOT / "djmix-analysis/build/install/djmix-analysis/bin/djmix-analysis"
    rows, source_cache, recent_festival = [], {}, []
    for index, (pair, mode, stems) in enumerate(canonical_cases()):
        if args.case and args.case not in f"{pair}/{mode}/{'stems' if stems else 'dry'}":
            continue
        if pair not in source_cache:
            source_cache[pair] = fixtures.generate_vc108_pair(out / "sources" / pair, pair, separated=True, extra_body_bars=32)
        directory = out / "pairs" / pair / (mode + ("-stems" if stems else ""))
        # Stem scenarios continue a synthetic playlist after the three big
        # non-stem moves; the production recency rule must select real layering.
        recent = ["DROP_SWAP", "DOUBLE_DROP", "CALL_RESPONSE_BASS_DRUM_TRADE"] if stems and mode == "FESTIVAL" else recent_festival
        row = run_case(cli, renderer, directory, pair, mode, stems, source_cache[pair], index + 1, env, history,
                       recent if mode == "FESTIVAL" else ())
        rows.append(row)
        if mode == "FESTIVAL" and row.get("archetypeTechnique"):
            recent_festival.append(row["archetypeTechnique"])
        print(f"{pair}/{mode}/stems={stems}: {row['overallVerdict']} {row['failedGates']} {row.get('error','')}", flush=True)
        write_json(out / "scorecard.partial.json", {"cases": rows})
    owner_files = sorted(Path("/home/boxes/handoff/vc104/m0/source-audio").glob("*/*.mp3"))
    owner = {"files": [str(path) for path in owner_files], "available": len(owner_files) >= 4, "cases": []}
    if owner_files and not args.skip_owner:
        try:
            owner["cases"] = run_owner(cli, renderer, out, owner_files, env, history, args.model_dir)
        except (RuntimeError, ValueError, OSError) as failure:
            owner["error"] = str(failure)
    elif owner_files:
        owner["limitation"] = "Owner bonus renders skipped for focused diagnosis"
    else:
        owner["limitation"] = "Only synthetic + stem-enabled fixtures found on DVB"
    passed = len(rows) == 27 and all(row["overallVerdict"] == "PASS" for row in rows) and not args.skip_owner
    if owner["available"]:
        passed = passed and bool(owner["cases"]) and all(row["overallVerdict"] == "PASS" for row in owner["cases"])
    payload = {"passed": passed, "passing": sum(row["overallVerdict"] == "PASS" for row in rows), "required": 27,
               "limits": {"dipLu": -3, "spikeLu": 2.5, "truePeakDbtp": -.95, "beatDiscontinuityMs": 18}, "cases": rows, "ownerAudition": owner}
    write_json(out / "scorecard.json", payload)
    write_json(out / "owner-scorecard.json", owner)
    table = report_table(rows)
    (out / "index.md").write_text("\n".join(["# vc109 Golden Audition", "", f"Overall: {'PASS' if passed else 'FAIL'} ({payload['passing']}/27)", "",
        "Independent energy: FFmpeg EBU R128 momentary (400ms) and short-term (3s), actual local source pre/post PCM. Beat audit: independent final0 inference and measured WAV attacks; no planner beat-grid input.", "",
        *table, "", "## Owner bonus auditions", "", *report_table(owner["cases"]), "", "## WAV pack inventory", "",
         *[f"- {path.relative_to(out)}" for path in sorted(out.rglob("transition.wav"))], "",
         json.dumps(owner.get("error") or owner.get("limitation", "")), ""]) + "\n")
    print("\n".join(table), flush=True)
    return 0 if passed else 1


def run_owner(cli, renderer, out, files, env, history=None, model_dir=None):
    """Run all four owner recordings as a four-track chain, without touching originals."""
    tracks = []
    for index, source in enumerate(files):
        directory = out / "owner-sources" / str(index)
        directory.mkdir(parents=True, exist_ok=True)
        wav = directory / "source.wav"
        run_to_log([FFMPEG, "-nostdin", "-hide_banner", "-y", "-i", str(source), "-ar", "48000", "-ac", "2", str(wav)], directory / "decode.log")
        analysis = directory / "analysis.json"
        run_to_log([str(cli), "--input", str(wav), "--track-id", f"owner-{index}", "--out", str(analysis),
                     "--model-dir", str(model_dir or ROOT / "app/src/main/assets")], directory / "analysis.log", env=env)
        tracks.append({"wav": wav, "analysis": analysis, "genre": "POP"})
    return [run_case(cli, renderer, out / "owner" / f"{index}-to-{(index+1)%len(tracks)}" / mode,
                     f"owner-{index}-to-{(index+1)%len(tracks)}", mode, False,
                      (track, tracks[(index+1)%len(tracks)]), index+1, env, history)
            for index, track in enumerate(tracks) for mode in ("SUBTLE", "CLUB", "FESTIVAL")]


if __name__ == "__main__":
    raise SystemExit(main())
