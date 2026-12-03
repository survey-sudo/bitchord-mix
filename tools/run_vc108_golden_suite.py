#!/usr/bin/env python3
"""Build and audit the production vc108 JVM planner and native host renderer."""

import argparse
import json
import math
import os
from pathlib import Path
import shutil
import subprocess
import sys

if __package__:
    from .audition import generate_synthetic_pairs as fixtures
else:
    sys.path.insert(0, str(Path(__file__).resolve().parent / "audition"))
    import generate_synthetic_pairs as fixtures


ROOT = Path(__file__).resolve().parents[1]
LEVELS = ("SUBTLE", "CLUB", "FESTIVAL")
OWNER = fixtures.VC108_OWNER_PAIR
FESTIVAL = {"edm_peak_128_to_128", "house_groove_124_to_126", "dubstep_futurebass_140_to_150", "pop_vocal_118_to_120"}
ORGANIC = {"rnb_smooth_92_to_94", "acoustic_ballad_78_to_80"}
BRIDGES = {"POLYRHYTHMIC_ECHO_LOCK", "DUB_ECHO_FREEZE"}
SIMPLE = {"VELVET_BLEND", "BREATH_CROSSFADE", None}
PEAK_LIMIT = -0.95


def canonical_cases():
    return [(pair, level) for pair in fixtures.VC108_PAIR_SPECS for level in LEVELS]


def clean_audio(row):
    metrics = row.get("renderedAudioMetrics") or {}
    return (not row.get("error") and metrics.get("finite_samples") is True and metrics.get("zero_clip") is True
            and metrics.get("exit_gate_violations") == 0 and all(
                isinstance(metrics.get(name), (int, float)) and math.isfinite(metrics[name]) and metrics[name] <= PEAK_LIMIT
                for name in ("true_peak_dbtp", "wav_true_peak_dbtp")))


def acceptance(rows):
    by_case = {(row["pairId"], row["djLevel"]): row for row in rows}
    required = canonical_cases()
    audio_failures = [f"{pair}/{level}" for pair, level in required if not clean_audio(by_case.get((pair, level), {}))]
    native_failures = []
    for pair, level in required:
        evidence = by_case.get((pair, level), {}).get("acousticVerification", {})
        if evidence.get("verdict") not in {"PASSED", "INCOMPLETE_EVIDENCE"} or any(
            result is False for result in evidence.get("gates", {}).values()
        ):
            native_failures.append(f"{pair}/{level}")
    owner_rows = [by_case.get((OWNER, level), {}) for level in LEVELS]
    owner_passes = sum(clean_audio(row) and row.get("archetypeFamily") == "TEMPO_BRIDGE"
                       and row.get("archetypeTechnique") in BRIDGES and row.get("classicFallback") is False
                       and row.get("hasVc108Rack") is True for row in owner_rows)
    festival_rows = [by_case.get((pair, "FESTIVAL"), {}) for pair in sorted(FESTIVAL)]
    bold = sum(not row.get("error") and row.get("archetypeTechnique") not in SIMPLE and row.get("classicFallback") is False
               and row.get("hasVc108Rack") is True for row in festival_rows)
    organic_rows = [by_case.get((pair, "SUBTLE"), {}) for pair in sorted(ORGANIC)]
    preserved = sum(clean_audio(row) and row.get("frozenExitMs", -1) >= row.get("minSafeExitMs", 0) > 0
                    for row in organic_rows)
    return {
        "all_rendered_audio_clean": {"passed": not audio_failures and len(rows) == len(by_case) == len(required),
                                     "failedCases": audio_failures, "peakLimitDbtp": PEAK_LIMIT},
        "owner_family_6_zero_fallback": {"passed": owner_passes == len(LEVELS), "passing": owner_passes, "total": len(LEVELS)},
        "festival_non_subtle": {"passed": bold / len(festival_rows) >= .90, "passing": bold, "total": len(festival_rows)},
        "subtle_organic_no_early_exit": {"passed": preserved == len(ORGANIC), "passing": preserved, "total": len(ORGANIC)},
        "observed_native_acoustic_gates": {"passed": not native_failures, "failedCases": native_failures},
    }


def write_json(path, payload):
    path.write_text(json.dumps(payload, indent=2, allow_nan=False) + "\n")


def run_to_log(command, log, **kwargs):
    with log.open("w") as stream:
        stream.write(repr([str(part) for part in command]) + "\n")
        stream.flush()
        result = subprocess.run(command, cwd=ROOT, stdout=stream, stderr=subprocess.STDOUT, **kwargs)
    if result.returncode:
        tail = log.read_text().splitlines()[1:][-8:]
        raise RuntimeError(f"{Path(command[0]).name} exited {result.returncode}; {log}: {'; '.join(tail)}")


def run_case(cli, renderer, directory, pair, level, tracks):
    directory.mkdir(parents=True, exist_ok=True)
    outgoing, incoming = tracks
    command = [str(cli), "--audition-plan-driver", "--vc108", "--pair-id", pair, "--style", level,
               "--out-dir", str(directory), "--renderer", str(renderer)]
    for side, track in (("out", outgoing), ("in", incoming)):
        command.extend((f"--{side}-analysis", str(track["analysis"]), f"--{side}-wav", str(track["wav"]),
                        f"--{side}-genre", track["genre"]))
    row = {"pairId": pair, "djLevel": level}
    try:
        run_to_log(command, directory / "cli.log")
        row = json.loads((directory / "scorecard.json").read_text())
        metrics = row["renderedAudioMetrics"]
        wave = directory / "transition.wav"
        integrated, true_peak = fixtures.vc108_wav_loudness(wave)
        sub_peak, sub_floor = fixtures.vc108_wav_sub_bass(wave, row["overlapDurationMs"])
        metrics.update(wav_integrated_lufs=integrated, wav_true_peak_dbtp=true_peak,
                       wav_sub_bass_peak_dbfs=sub_peak, wav_sub_bass_floor_dbfs=sub_floor,
                       wav_sub_bass_peak_to_floor_db=sub_peak - sub_floor)
    except (RuntimeError, subprocess.SubprocessError, OSError, ValueError) as failure:
        row["error"] = " ".join(str(failure).split())
    row["artifacts"] = f"pairs/{pair}/{level}"
    write_json(directory / "scorecard.json", row)
    return row


def report_table(rows):
    lines = ["| Pair | Level | Recipe | Executed technique | Portfolio | Native dBTP | WAV dBTP | LU dip / spike | Native evidence | WAV |",
             "|---|---|---|---|---:|---:|---:|---:|---|---|"]
    for row in rows:
        metrics = row.get("renderedAudioMetrics") or {}

        def number(key):
            value = metrics.get(key)
            return "—" if value is None else f"{value:.2f}"

        acoustic = row.get("acousticVerification", {}).get("verdict", "—")
        location = f"[{row['djLevel']}]({row['artifacts']}/)"
        lines.append(f"| {row['pairId']} | {location} | {row.get('selectedRecipeId', '—')} | "
                     f"{row.get('archetypeTechnique') or '—'} | {row.get('portfolioCandidateCount', '—')} | "
                     f"{number('true_peak_dbtp')} | {number('wav_true_peak_dbtp')} | "
                     f"{number('lufs_dip_db')} / {number('lufs_spike_db')} | {acoustic} | "
                     f"{'PASS' if clean_audio(row) else 'FAIL'} |")
    return lines


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=Path("/tmp/vc108-golden-audition"))
    args = parser.parse_args()
    out = args.out.resolve()
    if out.is_relative_to(ROOT):
        parser.error("--out must be outside the source checkout")
    if not shutil.which("ffmpeg"):
        parser.error("ffmpeg is required to measure emitted WAVs independently (EBU R128)")
    out.mkdir(parents=True, exist_ok=True)
    renderer = out / "loop_mix_renderer_ab_main"
    env = dict(os.environ)
    env.setdefault("ANDROID_HOME", "/home/boxes/android-sdk")
    run_to_log([str(ROOT / "tools/audition/build_host_renderer.sh"), "-o", str(renderer)], out / "build-native.log")
    run_to_log([str(ROOT / "gradlew"), ":djmix-analysis:installDist", "--no-daemon", "--max-workers=1",
                "-Dorg.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=384m", "-Dkotlin.daemon.jvm.options=-Xmx768m"],
               out / "build-jvm.log", env=env)
    cli = ROOT / "djmix-analysis/build/install/djmix-analysis/bin/djmix-analysis"
    rows = []
    for pair in fixtures.VC108_PAIR_SPECS:
        tracks = fixtures.generate_vc108_pair(out / "sources" / pair, pair)
        for level in LEVELS:
            row = run_case(cli, renderer, out / "pairs" / pair / level, pair, level, tracks)
            rows.append(row)
            print(f"{pair}/{level}: {row.get('error') or row.get('archetypeTechnique')}", flush=True)
    checks = acceptance(rows)
    passed = all(check["passed"] for check in checks.values())
    write_json(out / "scorecard.json", {"passed": passed, "acceptance": checks, "cases": rows})
    table = report_table(rows)
    overview = ["# vc108 Golden Audition", "", f"Acceptance: **{'PASS' if passed else 'FAIL'}**", ""]
    gates = [f"- {name}: {'PASS' if check['passed'] else 'FAIL'}" for name, check in checks.items()]
    failures = [f"- {row['pairId']}/{row['djLevel']}: {row['error']}" for row in rows if row.get("error")]
    note = ("Native evidence is separate from the simulated planner report. Dry native probes have no isolated vocals, "
            "summed bass against deck taps, kick lag, harmonic roughness or pre-transition baseline. WAV sub-bass "
            "is 100 ms windowed master level, not the verifier's G3 comparison. The WAV column checks integrity and "
            "peak safety only; it does not imply that the acoustic verifier passed or that SCNet/device playback was tested.")
    (out / "index.md").write_text("\n".join(overview + gates + ["", note, ""] + table + [""] + failures) + "\n")
    print("\n".join(table + [""] + gates))
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
