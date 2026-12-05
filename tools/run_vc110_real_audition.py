#!/usr/bin/env python3
"""vc110 real-music audition: the 14 cases the masterplan ships on, nothing else.

Real owner recordings first, in minutes rather than hours:

  * 12 owner track cases -- Key Beats, Saucin', OXY, BURNING UP cycling
    ``0->1, 1->2, 2->3, 3->0`` across SUBTLE, CLUB and FESTIVAL. The four
    consecutive FESTIVAL transitions carry ``recentTechniques`` forward so the
    diversity cooldown is exercised naturally instead of being bypassed.
  * 2 wide-BPM real bridge cases -- a real 86 BPM deck into a real 126 BPM deck
    (owner material, tempo-shifted with FFmpeg, re-analysed), CLUB and FESTIVAL.

Every rendered WAV is judged against the vc110 ship criteria (see
``CRITERIA``); FFmpeg EBU R128 is the independent loudness/peak authority.

No APK, no version bump, no synthetic fixtures. Raw ``.f32`` slices are removed;
all rendered ``transition.wav`` files and their evidence are retained.

Requires numpy/scipy (the DVB audition venv supplies both).
"""
import argparse
from datetime import datetime, timezone
import json
import math
import os
from pathlib import Path
import subprocess
import sys
import wave

if __package__:
    from .run_vc109_golden_suite import energy_audit, run_to_log, write_json
else:
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from run_vc109_golden_suite import energy_audit, run_to_log, write_json

ROOT = Path(__file__).resolve().parents[1]
FFMPEG = "/usr/bin/ffmpeg"
OWNER_AUDIO = Path("/home/boxes/handoff/vc104/m0/source-audio")
DEFAULT_OUT = Path("/tmp/vc110-real-audition")

# Real owner tracks, in playlist order (sorted directory names A..D).
OWNER_TRACKS = [
    ("A", "Key Beats"),
    ("B", "Saucin'"),
    ("C", "OXY"),
    ("D", "BURNING UP"),
]
OWNER_CYCLE = [(0, 1), (1, 2), (2, 3), (3, 0)]
MODES = ("SUBTLE", "CLUB", "FESTIVAL")
WIDE_BPM_TARGETS = (86.0, 126.0)

# Families/techniques the masterplan refuses to ship on this material.
CLEAN_MODES = {"CLEAN_PHRASE_HANDOVER", "BREATH_CROSSFADE"}
CLEAN_FAMILY = "CLEAN_PHRASE_HANDOVER"
LAZY_ECHO = {"DUB_ECHO_FREEZE"}
LAZY_RECIPES = {"S4"}            # S4 = "Echo out"
WIDE_BPM_MOVES = {"LOOP_ROLL_DROP_SLAM", "RATIO_TEMPO_BRIDGE", "POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE"}

# Independent loudness flow envelope: a musical breath may reach -7.5 LU and a
# drop punch +4.0 LU; a natural pre-drop breath of -5.5 LU and a +3.5 LU punch
# are expected, not flagged.
DIP_LIMIT_LU = -7.5
SPIKE_LIMIT_LU = 4.0
TRUE_PEAK_LIMIT_DBTP = -0.95


def owner_sources():
    """The four real recordings, in playlist order; never modified in place."""
    found = {}
    for path in sorted(OWNER_AUDIO.glob("*/*.mp3")):
        found[path.parent.name] = path
    return [(label, name, found[label]) for label, name in OWNER_TRACKS if label in found]


def decode_wav(source, wav):
    run_to_log([FFMPEG, "-nostdin", "-hide_banner", "-y", "-i", str(source),
                "-ar", "48000", "-ac", "2", str(wav)], wav.parent / "decode.log")
    with wave.open(str(wav), "rb") as stream:
        if stream.getnchannels() != 2 or stream.getsampwidth() != 2 or stream.getframerate() != 48000:
            raise ValueError(f"Expected PCM16 stereo 48 kHz WAV: {wav}")


def analyze(cli, wav, analysis, track_id, env, model_dir):
    run_to_log([str(cli), "--input", str(wav), "--track-id", track_id, "--out", str(analysis),
                "--model-dir", str(model_dir)], analysis.parent / "analysis.log", env=env)
    data = json.loads(analysis.read_text())
    return data


def tempo_variant(track, target_bpm, directory, label, cli, env, model_dir):
    """A real recording moved to ``target_bpm`` with FFmpeg, then re-analysed."""
    measured = float(track["analysisData"].get("bpm") or 0.0)
    if measured <= 0.0:
        raise ValueError(f"{label}: source BPM unavailable, cannot build a wide-BPM bridge")
    ratio = target_bpm / measured
    if not 0.5 <= ratio <= 2.0:
        raise ValueError(f"{label}: atempo {ratio:.3f} outside FFmpeg's 0.5..2.0 range")
    directory.mkdir(parents=True, exist_ok=True)
    wav = directory / "source.wav"
    run_to_log([FFMPEG, "-nostdin", "-hide_banner", "-y", "-i", str(track["wav"]),
                "-filter:a", f"atempo={ratio:.6f}", "-ar", "48000", "-ac", "2", str(wav)],
               directory / "atempo.log")
    analysis = directory / "analysis.json"
    data = analyze(cli, wav, analysis, label, env, model_dir)
    return {"wav": wav, "analysis": analysis, "analysisData": data, "genre": track["genre"]}


def run_case(cli, renderer, directory, pair, mode, tracks, generation, env, recent=()):
    """Runs one real audition case and keeps its rendered WAV plus evidence."""
    directory.mkdir(parents=True, exist_ok=True)
    command = [str(cli), "--audition-plan-driver", "--vc108", "--pair-id", pair, "--style", mode,
               "--out-dir", str(directory), "--renderer", str(renderer), "--generation", str(generation)]
    if recent:
        command.extend(("--recent-techniques", ",".join(recent[-3:])))
    for side, track in zip(("out", "in"), tracks):
        command.extend((f"--{side}-analysis", str(track["analysis"]), f"--{side}-wav", str(track["wav"]),
                        f"--{side}-genre", track["genre"]))
    write_json(directory / "command.json", {"argv": command})
    row = {"pairId": pair, "djLevel": mode, "artifacts": str(directory)}
    try:
        run_to_log(command, directory / "cli.log", env=env)
        row.update(json.loads((directory / "scorecard.json").read_text()))
        row["rendered"] = (directory / "transition.wav").exists()
        if row["rendered"]:
            try:
                row["independentEnergy"] = energy_audit(directory, row, tracks)
            except (RuntimeError, subprocess.SubprocessError, OSError, ValueError) as failure:
                row["error"] = f"independentEnergy: {failure}"
    except (RuntimeError, subprocess.SubprocessError, OSError, ValueError) as failure:
        row["error"] = str(failure)
        row["rendered"] = False
    finally:
        for scratch in directory.rglob("*.f32"):
            scratch.unlink()
    return row


def is_rendered(row):
    """A case counts as rendered only when the CLI produced its transition WAV."""
    return row.get("rendered") is True


def benchmark(row):
    """The four masterplan bars for one rendered case: safety, then character."""
    failures = []
    energy = row.get("independentEnergy") or {}
    audio = row.get("renderedAudioMetrics") or {}
    evidence = row.get("acousticVerification") or {}
    if not is_rendered(row):
        failures.append("not rendered")
        return failures
    if row.get("error"):
        failures.append(f"audit error: {row['error']}")
    if energy.get("finiteSamples") is not True:
        failures.append("non-finite PCM")
    peak = energy.get("truePeakDbtp", math.inf)
    if peak > TRUE_PEAK_LIMIT_DBTP or audio.get("true_peak_dbtp", math.inf) > TRUE_PEAK_LIMIT_DBTP:
        failures.append(f"true peak {peak:.2f} dBTP")
    if audio.get("safety_admitted") is False:
        failures.append("native safety admission")
    if energy.get("spikeLu", math.inf) > SPIKE_LIMIT_LU:
        failures.append(f"volume jump {energy['spikeLu']:+.2f} LU")
    if energy.get("dipLu", -math.inf) < DIP_LIMIT_LU:
        failures.append(f"dead hole {energy['dipLu']:+.2f} LU")
    if evidence.get("admitted") is False and "acousticVerification" in row:
        failures.append(f"native admission {evidence.get('verdict')}")
    technique = row.get("archetypeTechnique")
    family = row.get("archetypeFamily")
    if row.get("djLevel") in ("CLUB", "FESTIVAL"):
        if technique in CLEAN_MODES or family == CLEAN_FAMILY:
            failures.append(f"clean phrase handover: {technique}")
        if row.get("classicFallback") is True:
            failures.append("classic fallback")
    if row.get("djLevel") == "FESTIVAL":
        if technique in LAZY_ECHO:
            failures.append(f"lazy echo out: {technique}")
        if row.get("selectedRecipeId") in LAZY_RECIPES:
            failures.append(f"lazy echo recipe: {row.get('selectedRecipeId')}")
    return failures


def wide_bridge_benchmark(row):
    failures = benchmark(row)
    if not is_rendered(row):
        return failures
    technique = row.get("archetypeTechnique")
    if technique not in WIDE_BPM_MOVES:
        failures.append(f"wide-BPM move: {technique}")
    script = json.loads((Path(row["artifacts"]) / "script.json").read_text())
    outgoing, incoming = (script.get("vc108Rack") or {}).get("decks", [{}, {}])
    if incoming.get("filterMode") != "LPF24" or not any(
        lane["deck"] == "IN" and lane["kind"] == "LOW_PASS_HZ" and
        lane["values"][0] <= 850 and lane["values"][-1] >= 18000 for lane in script["envelopes"]
    ):
        failures.append("missing incoming muffle and filter open")
    if not outgoing.get("riserImpactEnabled") or outgoing.get("riserImpactFrame", -1) <= 0 or not any(
        lane["kind"] == "HARMONIC_RISER_LEVEL" and max(lane["values"]) > 0 for lane in outgoing.get("lanes", [])
    ):
        failures.append("missing build riser and drop impact")
    if row.get("classicFallback") is True:
        failures.append("wide-BPM classic fallback")
    if technique in LAZY_ECHO:
        failures.append("bare echo-out on a wide bridge")
    overlap = row.get("overlapDurationMs") or 0
    if overlap < 1_200:
        failures.append(f"wide-BPM overlap {overlap} ms")
    return failures


def folded_bpm_gap(bpm_a, bpm_b):
    a, b = float(bpm_a or 0.0), float(bpm_b or 0.0)
    if a <= 0.0 or b <= 0.0:
        return 0.0
    return min(abs(a - b), abs(a - 2 * b), abs(2 * a - b)) / max(a, b)


def report_table(rows, failures):
    lines = ["| Pair | Mode | Technique | Family | Trim dB | Overlap ms | Native dBTP | FFmpeg dBTP | Dip LU | Spike LU | Verdict |",
             "|---|---|---|---|---:|---:|---:|---:|---:|---:|---|"]
    for row in rows:
        audio, energy = row.get("renderedAudioMetrics") or {}, row.get("independentEnergy") or {}
        number = lambda source, key, spec=".2f": f"{source[key]:{spec}}" if isinstance(source.get(key), (int, float)) else "—"
        failed = failures[id(row)]
        lines.append(
            f"| {row.get('pairId', '—')} | {row.get('djLevel', '—')} | {row.get('archetypeTechnique', '—')} | "
            f"{row.get('archetypeFamily', '—')} | {number(row, 'deckBAutoTrimDb')} | {row.get('overlapDurationMs', '—')} | "
            f"{number(audio, 'true_peak_dbtp')} | {number(energy, 'truePeakDbtp')} | "
            f"{number(energy, 'dipLu')} | {number(energy, 'spikeLu')} | "
            f"{'PASS' if not failed else 'FAIL: ' + '; '.join(failed)} |")
    return lines


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--out", "--out-dir", type=Path, default=DEFAULT_OUT)
    parser.add_argument("--skip-build", action="store_true",
                        help="Reuse the existing host renderer and djmix-analysis install")
    parser.add_argument("--renderer", type=Path, default=Path("/tmp/loopmix_ab"))
    parser.add_argument("--model-dir", type=Path, default=ROOT / "app/src/main/assets")
    parser.add_argument("--case", help="Optional pair-id substring for focused diagnosis; a partial run cannot pass")
    args = parser.parse_args()

    out = args.out.resolve()
    if out.is_relative_to(ROOT):
        parser.error("Output must be outside the checkout")
    out.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ, ANDROID_HOME=os.environ.get("ANDROID_HOME", "/home/boxes/android-sdk"))
    env["JAVA_OPTS"] = "-Xmx1536m -Djava.library.path=" + str(ROOT / "djmix-analysis/build/host-native")

    if not args.skip_build:
        run_to_log([str(ROOT / "tools/audition/build_host_renderer.sh"), "-o", str(args.renderer)],
                   out / "build-native.log")
        run_to_log([str(ROOT / "gradlew"), ":djmix-analysis:installDist", ":djmix-analysis:buildHostAnalysis",
                    "--no-daemon", "--max-workers=1", "-Dorg.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=384m",
                    "-Dkotlin.daemon.jvm.options=-Xmx768m"], out / "build-jvm.log", env=env)
    cli = ROOT / "djmix-analysis/build/install/djmix-analysis/bin/djmix-analysis"
    if not cli.exists():
        raise SystemExit(f"Audition CLI missing: {cli} (run without --skip-build)")
    if not args.renderer.exists():
        raise SystemExit(f"Host renderer missing: {args.renderer} (run without --skip-build)")

    sources = owner_sources()
    if len(sources) < 4:
        raise SystemExit(f"Need all four real owner recordings in {OWNER_AUDIO}, found {len(sources)}")

    started = datetime.now(timezone.utc)
    tracks = []
    for index, (label, name, source) in enumerate(sources):
        directory = out / "sources" / label
        directory.mkdir(parents=True, exist_ok=True)
        wav = directory / "source.wav"
        decode_wav(source, wav)
        analysis = directory / "analysis.json"
        data = analyze(cli, wav, analysis, f"owner-{label.lower()}", env, args.model_dir)
        tracks.append({"label": label, "name": name, "wav": wav, "analysis": analysis,
                       "analysisData": data, "genre": "POP"})
        print(f"analysed {name}: {data.get('bpm')} BPM, {data.get('loudSectionP90Lufs')} LUFS p90", flush=True)

    rows, failures, recent_festival = [], {}, []
    for mode in MODES:
        for a, b in OWNER_CYCLE:
            pair = f"{tracks[a]['label']}-to-{tracks[b]['label']}"
            if args.case and args.case not in f"{pair}/{mode}":
                continue
            directory = out / "owner" / pair / mode
            recent = recent_festival if mode == "FESTIVAL" else ()
            row = run_case(cli, args.renderer, directory, pair, mode, (tracks[a], tracks[b]),
                           len(rows) + 1, env, recent)
            rows.append(row)
            if mode == "FESTIVAL" and row.get("archetypeTechnique"):
                recent_festival.append(row["archetypeTechnique"])
            print(f"{pair}/{mode}: {'rendered' if is_rendered(row) else 'REFUSED'} "
                  f"{row.get('archetypeTechnique')} {row.get('error', '')}", flush=True)

    wide_rows = []
    if not args.case or "wide" in args.case:
        slow = tempo_variant(tracks[1], WIDE_BPM_TARGETS[0], out / "sources" / "wide-86", "wide-86",
                             cli, env, args.model_dir)
        fast = tempo_variant(tracks[3], WIDE_BPM_TARGETS[1], out / "sources" / "wide-126", "wide-126",
                             cli, env, args.model_dir)
        gap = folded_bpm_gap(slow["analysisData"].get("bpm"), fast["analysisData"].get("bpm"))
        print(f"wide bridge: {slow['analysisData'].get('bpm')} -> {fast['analysisData'].get('bpm')} BPM "
              f"(folded gap {gap:.2%})", flush=True)
        for mode in ("CLUB", "FESTIVAL"):
            directory = out / "wide" / "86-to-126" / mode
            row = run_case(cli, args.renderer, directory, "wide-86-to-126", mode, (slow, fast),
                           len(rows) + len(wide_rows) + 1, env,
                           recent_festival if mode == "FESTIVAL" else ())
            row["wideBpmGap"] = gap
            wide_rows.append(row)
            print(f"wide-86-to-126/{mode}: {'rendered' if is_rendered(row) else 'REFUSED'} "
                  f"{row.get('archetypeTechnique')} {row.get('error', '')}", flush=True)

    for row in rows:
        failures[id(row)] = benchmark(row)
    for row in wide_rows:
        failures[id(row)] = wide_bridge_benchmark(row)

    rendered_owner = sum(is_rendered(row) for row in rows)
    refused = [row["pairId"] + "/" + row["djLevel"] for row in rows if not is_rendered(row)]
    festival_owner = [row for row in rows if row.get("djLevel") == "FESTIVAL"]
    festival_moves = {row.get("archetypeTechnique") for row in festival_owner if row.get("archetypeTechnique")}
    clean_modes = [row["pairId"] + "/" + row["djLevel"] for row in rows
                   if row.get("djLevel") in ("CLUB", "FESTIVAL")
                   and (row.get("archetypeTechnique") in CLEAN_MODES or row.get("archetypeFamily") == CLEAN_FAMILY)]
    lazy_festival = [row["pairId"] for row in festival_owner
                     if row.get("archetypeTechnique") in LAZY_ECHO or row.get("selectedRecipeId") in LAZY_RECIPES]
    wide_ok = all(not failures[id(row)] for row in wide_rows) if wide_rows else False
    partial = bool(args.case)

    criteria = [
        {"id": "owner_rendered", "required": "12/12 rendered, 0 refused",
         "actual": f"{rendered_owner}/{len(rows)} rendered" + (f", refused {refused}" if refused else ""),
         "pass": len(rows) == 12 and rendered_owner == 12},
        {"id": "no_clean_handover", "required": "0% CLEAN_PHRASE_HANDOVER / BREATH_CROSSFADE in Club & Festival",
         "actual": f"{len(clean_modes)} case(s): {clean_modes}" if clean_modes else "0 clean handovers",
         "pass": not clean_modes},
        {"id": "no_lazy_echo", "required": "0% DUB_ECHO_FREEZE / S4 echo-out in Festival",
         "actual": f"{len(lazy_festival)} case(s): {lazy_festival}" if lazy_festival else "0 lazy echo-outs",
         "pass": not lazy_festival},
        {"id": "festival_diversity", "required": "4 distinct creative moves across the 4 Festival real-track transitions",
         "actual": f"{len(festival_moves)}: {sorted(festival_moves)}",
         "pass": len(festival_moves) == 4},
        {"id": "wide_bpm_bridge", "required": "86->126 Club & Festival execute a loop-roll or ratio bridge with muffle, riser and impact",
         "actual": (f"{[row.get('archetypeTechnique') for row in wide_rows]}"
                    f" (folded BPM gap {wide_rows[0].get('wideBpmGap', 0.0):.0%})") if wide_rows else "not run",
         "pass": wide_ok},
        {"id": "loudness_safety", "required": f"finite PCM, true peak <= {TRUE_PEAK_LIMIT_DBTP} dBTP, "
                                             f"no jump > {SPIKE_LIMIT_LU:+.1f} LU, no hole < {DIP_LIMIT_LU:+.1f} LU",
         "actual": "independent FFmpeg EBU R128 per case (see table)",
         "pass": all(not failures[id(row)] for row in rows + wide_rows)},
    ]
    passed = (not partial) and all(criterion["pass"] for criterion in criteria)

    payload = {
        "passed": passed,
        "partialRun": partial,
        "startedAt": started.isoformat(),
        "finishedAt": datetime.now(timezone.utc).isoformat(),
        "limits": {"truePeakDbtp": TRUE_PEAK_LIMIT_DBTP, "jumpLu": SPIKE_LIMIT_LU, "holeLu": DIP_LIMIT_LU},
        "criteria": criteria,
        "ownerSources": [{"label": track["label"], "name": track["name"], "bpm": track["analysisData"].get("bpm"),
                          "p90Lufs": track["analysisData"].get("loudSectionP90Lufs")} for track in tracks],
        "cases": rows,
        "wideBridgeCases": wide_rows,
    }
    write_json(out / "scorecard.json", payload)

    lines = ["# vc110 Real-Music Audition", "",
             f"Overall: {'PASS' if passed else 'FAIL'}", "",
             "Real owner recordings only. Independent loudness and peak evidence is FFmpeg EBU R128 "
             "(momentary 400 ms and short-term 3 s) against actual local source pre/post PCM; the native "
             "verdict is the renderer's own measured probe.", "",
             "## Ship criteria", "", "| Criterion | Required | Actual | Result |", "|---|---|---|---|"]
    for criterion in criteria:
        lines.append(f"| {criterion['id']} | {criterion['required']} | {criterion['actual']} | "
                     f"{'PASS' if criterion['pass'] else 'FAIL'} |")
    lines += ["", "## Owner real-track cases", "", *report_table(rows, failures),
              "", "## Wide-BPM real-bridge cases", "", *report_table(wide_rows, failures),
              "", "## Retained renders", "",
              *[f"- {path.relative_to(out)}" for path in sorted(out.rglob("transition.wav"))],
              "", "Temporary `.f32` region scratch is deleted; rendered WAVs, geometry, scripts, probes and "
                  "logs are retained for re-audit.", ""]
    (out / "index.md").write_text("\n".join(lines))
    print("\n".join(lines), flush=True)
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
