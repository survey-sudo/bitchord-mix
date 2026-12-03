#!/usr/bin/env python3
"""Run the ten real-audio vc104 comparisons and fail on any missing or red gate."""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import shutil
import statistics
import subprocess
import tempfile
import wave
from pathlib import Path

import numpy as np

import automix_scorecard as score
import run_vc103_golden_suite as capture

REPO = Path(__file__).resolve().parents[1]
SPEC = Path("/home/boxes/handoff/vc104-spec")
SCNET = Path("/home/boxes/handoff/vc104/models/scnet.int8.onnx")
HOST_NATIVE = REPO / "djmix-analysis/build/host-native"
EXPORTER = REPO / "djmix-analysis/build/install/djmix-analysis/bin/djmix-analysis"
STEMS = {"BASS", "DRUMS", "OTHER", "VOCALS"}
SHOWPIECES = {"F_LOOP_CARRY", "F1", "F8", "F3", "F4", "C3"}
ROUTINE = {"S1", "S2", "S3", "S4", "S5", "C2"}
MAX_STRETCH = {"CLUB": 9.0, "FESTIVAL": 12.0}
BAN = {"gate", "roll", "looproll", "brake", "tapestop", "spinback", "builduproll"}


def read_json(path):
    return json.loads(path.read_text())


def write_json(path, data):
    path.write_text(json.dumps(data, indent=2, allow_nan=False) + "\n")


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def load_pairs(path):
    manifest = read_json(path)
    anchors = {row["pairId"]: row for row in manifest["five_mandatory_anchor_pairs"]}
    rows = []
    for entry in manifest["golden_suite_10_pairs"]:
        if entry in anchors:
            rows.append(anchors[entry])
            continue
        pair_id, outgoing, incoming, style = re.fullmatch(
            r"(g\d\d_\w+) \((\w+)->(\w+), (CLUB|FESTIVAL)\)", entry
        ).groups()
        rows.append({"pairId": pair_id, "out": outgoing, "in": incoming, "style": style})
    ids = [row["pairId"] for row in rows]
    if len(set(ids)) != 10 or not all(re.fullmatch(r"[a-z0-9_]+", name) for name in ids):
        raise ValueError("Corpus must contain exactly ten distinct canonical pair IDs")
    if len(anchors) != 5 or set(ids[:5]) != set(anchors):
        raise ValueError("The first five pairs must be the five mandatory anchors")
    return rows


def normalized(name):
    return re.sub(r"[^a-z0-9]", "", name.lower())


def stutter_paths(obj, path=""):
    if isinstance(obj, dict):
        for key, value in obj.items():
            current = f"{path}.{key}"
            token = normalized(key)
            active = bool(value) and not (isinstance(value, dict) and value.get("enabled") is False)
            if token in BAN and active:
                yield current
            elif token == "includesnareroll" and value is not None and float(value) > 0:
                yield current
            elif token not in {"description", "name", "label"}:
                yield from stutter_paths(value, current)
    elif isinstance(obj, list):
        for index, value in enumerate(obj):
            yield from stutter_paths(value, f"{path}[{index}]")
    elif isinstance(obj, str) and normalized(obj) in BAN:
        yield f"{path}={obj}"


def scan_recipes():
    sources = []
    for folder in (REPO / "app/src/main/assets/recipes", REPO / "djmix-core/src/commonMain/resources/recipes"):
        sources.append((str(folder.relative_to(REPO)), [(str(path.relative_to(folder)), read_json(path))
                                                       for path in sorted(folder.rglob("*.json"))]))
    bundled = REPO / "djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/BundledRecipesJson.kt"
    text = bundled.read_text()
    listing = re.findall(r'"([^"\n]+)"\s+to\s+"""(.*?)"""', text, re.S)
    if text.count('"""') != 2 * len(listing):
        raise ValueError("Unparsed Kotlin recipe literal")
    sources.append((bundled.name, [(name, json.loads(payload)) for name, payload in listing]))
    violations, counts = [], {}
    for source, entries in sources:
        enabled = [(name, recipe) for name, recipe in entries if recipe.get("enabled", True)]
        counts[source] = len(enabled)
        if not enabled:
            violations.append(f"{source}: no enabled recipes found")
        for name, recipe in enabled:
            violations.extend(f"{source}/{name}{path}" for path in stutter_paths(recipe))
    return counts, violations


def executed_loop(plan, script):
    if plan.get("geometry") != "LOOP":
        return False
    for deck_name, key in (("OUT", "out"), ("IN", "inbound")):
        deck = script.get("renderGeometry", {}).get(key)
        if not deck:
            continue
        start, end = deck.get("loopStartFrame"), deck.get("loopEndFrame")
        if start is None or end is None or not 0 <= start < end <= deck["frameCount"]:
            continue
        limit = min(deck["stopAtMixSec"], plan["overlapDurationMs"] / 1000)
        for lane in script.get("envelopes", []):
            if lane["deck"] == deck_name and lane["kind"] == "GAIN" and lane["values"][-1] == 0:
                limit = min(limit, lane["timesSec"][-1])
        final_position = np.interp(limit * script["sampleRateHz"], deck["knotFrames"], deck["knotPositions"])
        release = deck.get("releaseAtFrame")
        if final_position > end and (release is None or release > end):
            return True
    return False


def native_beatmatch(plan, script, outgoing, incoming, recipe):
    out_bpm, in_bpm = outgoing["bpm"], incoming["bpm"]
    geometry = script["renderGeometry"]
    deck = geometry["inbound"]
    frames = np.asarray(deck["knotFrames"], dtype=float)
    positions = np.asarray(deck["knotPositions"], dtype=float)
    start = geometry["incomingStartMixSec"] * capture.SR
    end = plan["overlapDurationMs"] * capture.SR / 1000
    active = (frames[:-1] >= start) & (frames[1:] <= end) & (np.diff(frames) > 0)
    if not np.any(active):
        return False, None
    rate = float(np.median(np.diff(positions)[active] / np.diff(frames)[active]))
    expected = out_bpm * capture.aligned_fold(out_bpm, in_bpm) / in_bpm
    requires_lock = recipe.get("requirements", {}).get("requiresBeatMatch") is True
    nontrivial_lock = abs(rate - 1.0) >= 0.002 and abs(expected - 1.0) > 0.005
    return (requires_lock or nontrivial_lock) and abs(rate - expected) / expected <= 0.03, rate


def verified_build_ride(plan, outgoing, incoming):
    if "outgoing build rides into incoming drop" not in plan["placementReasons"]:
        return False
    exit_ms, entry_ms, bar = plan["frozenExitMs"], plan["frozenEntryMs"], plan["barDurationMs"]
    build = any(section["type"] in {"BUILD", "PRE_CHORUS"} and section["startMs"] <= exit_ms <= section["endMs"]
                for section in outgoing["structure"]["sections"])
    drop = any(section["type"] == "DROP" and -bar / 2 <= section["startMs"] - entry_ms <= plan["overlapDurationMs"]
               for section in incoming["structure"]["sections"])
    return build and drop


def exit_landmark(plan, outgoing, incoming, real_loop, build_ride):
    exit_ms, bar = plan["frozenExitMs"], plan["barDurationMs"]
    sections = outgoing["structure"]["sections"]
    if build_ride:
        return "outgoing build and incoming drop verified in analysis"
    if real_loop and any(abs(beat - exit_ms) <= 25 for beat in outgoing["downbeatsMs"]):
        if any(section["type"] == "OUTRO" and section["startMs"] <= exit_ms <= section["endMs"]
               for section in sections):
            return "native loop on a measured outro downbeat"
    peak = {"CHORUS", "POST_CHORUS", "HOOK", "DROP"}
    for section in sections:
        if section["type"] in peak and abs(section["endMs"] - exit_ms) <= bar / 2:
            return f"{section['type']} end at {section['endMs']} ms"
    reasons = " ".join(plan.get("placementReasons", [])).lower()
    if "build-to-drop" in reasons or "climax handoff" in reasons:
        if any(section["type"] in peak | {"BUILD", "BRIDGE"}
               and min(abs(section["startMs"] - exit_ms), abs(section["endMs"] - exit_ms)) <= bar
               for section in sections):
            return "planner handoff corroborated by an outgoing section boundary"
    if plan["recipeId"] == "F8" and any(
        section["type"] == "DROP" and abs(section["startMs"] - plan["frozenEntryMs"]) <= bar / 2
        for section in incoming["structure"]["sections"]
    ):
        return "incoming drop corroborates the F8 exit"
    return None


def verify_stems(plan, script, manifests, model_hash):
    if script.get("stemMode") != "scnet" or not plan.get("requiredStems"):
        return False
    required_decks = {requirement["deck"] for requirement in plan["requiredStems"]}
    checked = set()
    for asset in script["stems"]:
        deck = asset["deck"]
        manifest = manifests.get(deck)
        if not manifest or not manifest["available"] or manifest["modelSha256"] != model_hash:
            return False
        setup = script["renderGeometry"]["out" if deck == "OUT" else "inbound"]
        first = round(setup["regionStartSec"] * capture.SR)
        count = setup["frameCount"]
        source = next((stem for stem in manifest["stems"] if stem["stem"] == asset["stem"]), None)
        if not source or asset["trackId"] != manifest["trackId"] or not (
            manifest["windowFirstFrame"] <= first and first + count <= manifest["windowEndFrame"]
        ):
            return False
        bound = Path(asset["pcmPath"])
        if bound.suffix != ".f32" or bound.stat().st_size != count * 8 or sha256(bound) != script["assetHashes"].get(str(bound)):
            return False
        with Path(source["pcmPath"]).open("rb") as stream:
            stream.seek(first * 8)
            if hashlib.sha256(stream.read(count * 8)).hexdigest() != script["assetHashes"][str(bound)]:
                return False
        checked.add((deck, asset["stem"]))
    return checked == {(deck, stem) for deck in required_decks for stem in STEMS}


def f1_drop_evidence(plan, script, incoming):
    if plan["recipeId"] != "F1" or script["recipeId"] != "F1" or plan["recipeParams"]["overlapBars"] != 16:
        return None
    if plan["overlapDurationMs"] != plan["barDurationMs"] * 16:
        return None
    impact = script["fxParams"].get("impact") or {}
    if impact.get("enabled") is not True or impact.get("deck") != "IN":
        return None
    deck = script["renderGeometry"]["inbound"]
    sample_rate = script["sampleRateHz"]
    mix_sec = impact["triggerMixSec"]
    source = np.interp(mix_sec * sample_rate, deck["knotFrames"], deck["knotPositions"])
    source_ms = (float(source) / sample_rate + deck["regionStartSec"]) * 1000
    return next(({"impactMixSec": mix_sec, "sourceMs": source_ms, "sectionStartMs": section["startMs"]}
                 for section in incoming["structure"]["sections"] if section["type"] == "DROP"
                 and section["startMs"] <= source_ms < section["endMs"]), None)


def playable_wav(path):
    try:
        with wave.open(str(path), "rb") as stream:
            if stream.getnchannels() != 2 or stream.getframerate() != capture.SR or stream.getnframes() < capture.SR:
                return False
            stream.setpos(stream.getnframes() - 1)
            return len(stream.readframes(1)) == stream.getnchannels() * stream.getsampwidth()
    except (OSError, EOFError, wave.Error):
        return False


def finite(value):
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value)


def evaluate_gates(rows, hygiene, scan_errors, audition_count):
    rendered = [row for row in rows if row["status"] == "rendered"]
    complete = len(rendered) == len(rows) == 10 and len({row["pairId"] for row in rows}) == 10
    gates = {}

    def gate(gate_id, criterion, observed, passed):
        gates[gate_id] = {"criterion": criterion, "observed": observed, "pass": bool(passed)}

    def metric(gate_id, key, criterion, accept, aggregate=None):
        values = [(row["pairId"], row.get(aggregate, row["metrics"].get(key))) for row in rendered]
        failed = {name: value for name, value in values if not finite(value) or not accept(value)}
        available = [value for _, value in values if finite(value)]
        worst = max(available, default=None)
        gate(gate_id, criterion, {"worst": worst, "failed": failed, "measured": len(available)}, complete and not failed)

    metric("G1", "truePeakDb", "Every native render and capture ≤ −0.90 dBTP (8×)",
           lambda value: value <= -0.90, "worstTruePeakDb")
    metric("G2", "stepClickCount", "Zero clicks in every native render and overlap capture",
           lambda value: value == 0, "worstClickCount")
    metric("G3", "lufsStabilityStdLu", "Every render < 1.8 LU", lambda value: value < 1.8)
    metric("G4", "subSurgeDb", "Every render < 2.5 dB below 120 Hz", lambda value: value < 2.5)
    early = [row for row in rendered if finite(row.get("exitRatio")) and row["exitRatio"] < 0.80]
    invalid = [row["pairId"] for row in rendered if not finite(row.get("exitRatio")) or (
        row["exitRatio"] < 0.80 and (row["exitRatio"] < 0.65 or row["recipe"] in ROUTINE
        or not (row["recipe"] in SHOWPIECES or row.get("verifiedBuildRide")) or not row["landmark"])
    )]
    gate("G5", "Routine ≥ 0.80; early 0.65–<0.80 only for landmark showpieces",
         {"early": [row["pairId"] for row in early], "failed": invalid}, complete and not invalid)
    gate("G6", "Zero prohibited stutter/FX in enabled recipes or native scripts",
         {"violations": hygiene, "scanErrors": scan_errors}, not hygiene and not scan_errors)
    stemmed = {row["pairId"]: row["recipe"] for row in rendered if row["realStems"]}
    gate("G7", "≥4 real SCNet four-stem pairs, including a stem showpiece",
         stemmed, len(stemmed) >= 4 and bool(set(stemmed.values()) & (SHOWPIECES | {"C4"})))
    loops = [row["pairId"] for row in rendered if row["realLoop"]]
    gate("G8", "≥2 native LOOP pairs with active loop spans", loops, len(loops) >= 2)
    f1 = {row["pairId"]: row["f1Drop"] for row in rendered if row.get("f1Drop")}
    gate("G9", "≥1 native 16-bar F1 with its impact in an analyzed drop", f1, bool(f1))
    eligible = [row for row in rendered if row["beatmatchable"]]
    matched = [row for row in eligible if row["beatmatched"]]
    weak = [row["pairId"] for row in eligible if row["recipe"] in {"S4", "S5"} or (
        row["recipe"] == "C2" and not row["beatmatched"]
    )]
    share = len(matched) / len(eligible) if eligible else 0
    gate("G10", "≥90% native beatmatch; no S4, S5 or unbeatmatched C2 among eligible pairs",
         {"matched": len(matched), "eligible": len(eligible), "weak": weak}, complete and share >= 0.90 and not weak)
    locked = [row for row in rendered if row["beatmatched"]]
    missing = [row["pairId"] for row in locked if not finite(row["beatLagMs"])]
    lags = [abs(row["beatLagMs"]) for row in locked if finite(row["beatLagMs"])]
    median = statistics.median(lags) if lags else None
    gate("G11", "Median absolute dry native kick lag ≤10 ms, all beatmatched pairs measured",
         {"medianMs": median, "measured": len(lags), "missing": missing},
         complete and not missing and median is not None and median <= 10)
    gate("G12", "Five playable comparisons; documented vc103 refusal for anchor 2",
         {"verifiedComparisons": audition_count}, audition_count == 5)
    return gates


class Runner:
    def __init__(self, spec, work, model, reuse):
        self.spec, self.work, self.model = spec, work, model
        self.reuse = reuse
        self.renderer = spec / "bin/loop_mix_renderer_ab_main"
        self.model_hash = sha256(model)
        self.env = dict(os.environ, JAVA_HOME="/usr/lib/jvm/java-17-openjdk-amd64")
        sdk = "/home/boxes/android-sdk"
        self.env["PATH"] = f"{self.env['JAVA_HOME']}/bin:{sdk}/cmake/3.22.1/bin:{sdk}/platform-tools:{os.environ['PATH']}"
        self.env["JAVA_OPTS"] = f"{os.environ.get('JAVA_OPTS', '')} -Djava.library.path={HOST_NATIVE}"

    def command(self, command, log):
        args = list(map(str, command))
        result = subprocess.run(args, env=self.env, capture_output=True, text=True)
        log.append({"args": args, "returncode": result.returncode, "stdout": result.stdout[-5000:],
                    "stderr": result.stderr[-5000:]})
        return result

    def pair(self, row):
        directory = self.work / row["pairId"]
        directory.mkdir()
        row["evidence"] = str(directory)
        log = []
        try:
            self.render(row, directory, log)
        except (ValueError, RuntimeError, OSError, KeyError, TypeError) as error:
            row.update(status="failed", error=str(error))
        finally:
            write_json(directory / "commands.json", log)
            write_json(directory / "result.json", row)

    def render(self, row, directory, log):
        analysis = {deck: self.spec / "analyses" / f"{row[deck]}.analysis.json" for deck in ("out", "in")}
        pcm = {deck: self.spec / "f32" / f"{row[deck]}.f32" for deck in ("out", "in")}
        outgoing, incoming = (read_json(analysis[deck]) for deck in ("out", "in"))
        delta = capture.tempo_delta_pct(outgoing["bpm"], incoming["bpm"])
        grid = min(outgoing["gridConfidence"], incoming["gridConfidence"])
        row.update(deltaPct=delta, gridConf=grid, beatmatchable=delta <= MAX_STRETCH[row["style"]] and grid >= 0.35)
        driver = [EXPORTER, "--audition-plan-driver", "--out-analysis", analysis["out"], "--in-analysis", analysis["in"],
                  "--out-pcm", pcm["out"], "--in-pcm", pcm["in"], "--style", row["style"], "--recipe", "AUTO",
                  "--seed", "1", "--position-ms", "0", "--model-dir", self.spec / "models-stage", "--scnet-model", self.model]
        manifests = {}
        manifest_paths = {}
        old_directory = self.reuse / row["pairId"] if self.reuse else None
        old_commands = read_json(old_directory / "commands.json") if old_directory and (old_directory / "commands.json").is_file() else []

        def separation_inputs(args):
            return [argument for index, argument in enumerate(args)
                    if index == 0 or args[index - 1] not in {"--out", "--out-stems"}]

        def execute(extra, label):
            prefix = f"{label}." if label else ""
            return self.command(driver + ["--out", directory / f"{prefix}script.json",
                                          "--out-plan", directory / f"{prefix}plan.json",
                                          "--out-meta", directory / f"{prefix}meta.json", *extra], log)

        def separate(deck, start, end, padding=0):
            manifest_path = directory / f"stems_{deck}.json"
            command = [EXPORTER, "--input", pcm[deck], "--input-format", "pcm_f32", "--sample-rate", "48000",
                       "--channels", "2", "--out", directory / f"{deck}.stem-analysis.json", "--track-id", row[deck],
                       "--stems", "--stems-only", "--out-stems", manifest_path, "--scnet-model", self.model,
                       "--model-dir", self.spec / "models-stage", "--window-start-ms", start,
                       "--window-end-ms", end, "--window-padding-ms", padding, "--required-stems", ",".join(sorted(STEMS))]
            if old_directory:
                previous = old_directory / manifest_path.name
                receipt = next((entry for entry in reversed(old_commands) if "--out-stems" in entry.get("args", [])
                                and entry["args"][entry["args"].index("--out-stems") + 1] == str(previous)), None)
                if receipt and not receipt["returncode"] and previous.is_file() and (
                    separation_inputs(receipt["args"]) == separation_inputs(list(map(str, command)))
                ):
                    manifest = read_json(previous)
                    if manifest["available"] and manifest["modelSha256"] == self.model_hash and {
                        stem["stem"] for stem in manifest["stems"] if Path(stem["pcmPath"]).is_file()
                    } == STEMS:
                        manifests[deck.upper()], manifest_paths[deck] = manifest, previous
                        return
            result = self.command(command, log)
            if result.returncode:
                raise RuntimeError(f"{deck} separation: {result.stderr.strip()[-1600:]}")
            manifest = read_json(manifest_path)
            if not manifest["available"] or {stem["stem"] for stem in manifest["stems"]} != STEMS:
                raise RuntimeError(f"{deck} SCNet: {manifest.get('reason') or 'four stems not available'}")
            manifests[deck.upper()], manifest_paths[deck] = manifest, manifest_path

        result = execute(["--plan-only", "--assume-stems"], "probe")
        if result.returncode:
            raise RuntimeError(f"AUTO probe: {result.stderr.strip()[-1600:]}")
        probe = read_json(directory / "probe.plan.json")
        row["probeRecipe"] = probe["recipeId"]
        decks = sorted({requirement["deck"].lower() for requirement in probe["requiredStems"]})
        for deck in decks:
            source = outgoing if deck == "out" else incoming
            cue = probe["frozenExitMs" if deck == "out" else "frozenEntryMs"]
            start = max(0, cue - 4000)
            end = min(source["durationMs"], start + 48000)
            separate(deck, start, end, probe["barDurationMs"])

        for attempt in range(4):
            stem_args = ["--require-stems"] if decks else []
            for deck, manifest_path in manifest_paths.items():
                stem_args.extend((f"--{deck}-stems", manifest_path))
            result = execute(stem_args, "")
            if result.returncode == 0:
                break
            error = result.stderr.strip() or result.stdout.strip()
            missing_window = re.search(r"(OUT|IN)/[A-Z]+ requires prepared source frames \[(\d+),(\d+)\)", error)
            if not missing_window or attempt == 3:
                raise RuntimeError(f"AUTO execution: {error[-2400:]}")
            deck, first, end = missing_window.groups()
            separate(deck.lower(), int(first) // 48, math.ceil(int(end) / 48), probe["barDurationMs"])

        plan_path, script_path, meta_path = (directory / name for name in ("plan.json", "script.json", "meta.json"))
        plan, script = read_json(plan_path), read_json(script_path)
        recipe_id = plan["recipeId"]
        if recipe_id != probe["recipeId"]:
            raise RuntimeError(f"AUTO probe selected {probe['recipeId']}, execution changed to {recipe_id}")
        recipe = read_json(REPO / "djmix-core/src/commonMain/resources/recipes" / f"{recipe_id}.json")
        beatmatched, rate = native_beatmatch(plan, script, outgoing, incoming, recipe)
        real_stems = verify_stems(plan, script, manifests, self.model_hash)
        if decks and not real_stems:
            raise RuntimeError("Native script failed SCNet inventory or bound PCM verification")
        real_loop = executed_loop(plan, script)
        build_ride = verified_build_ride(plan, outgoing, incoming)
        landmark = exit_landmark(plan, outgoing, incoming, real_loop, build_ride)
        row.update(recipe=recipe_id, geometry=plan["geometry"], stemMode=script["stemMode"], realStems=real_stems,
                   realLoop=real_loop, overlapBars=plan["recipeParams"]["overlapBars"], beatmatched=beatmatched,
                   nativeRate=rate, landmark=landmark, verifiedBuildRide=build_ride, placementReasons=plan["placementReasons"],
                   stemManifests={deck: str(path) for deck, path in manifest_paths.items()},
                   f1Drop=f1_drop_evidence(plan, script, incoming),
                   exitRatio=plan["frozenExitMs"] / outgoing["audibleEndMs"],
                   hygiene=list(stutter_paths(recipe)) + list(stutter_paths(script)))
        raw = directory / "raw_render.wav"
        result = self.command([self.renderer, "--render", script_path, "--out", raw], log)
        if result.returncode or not playable_wav(raw):
            raise RuntimeError(f"Native render failed or did not write playable audio: {result.stderr[-1600:]}")
        timing = capture.assemble_continuous_capture(raw, pcm["out"], pcm["in"], plan, script, directory)
        write_json(meta_path, {**read_json(meta_path), **timing, "beatmatched": beatmatched})
        solos = capture.render_overlap_solos(directory, script, self.renderer, plan, preserve_loop_seam=True) if beatmatched else {}
        row["phaseEvidence"] = solos
        row["metrics"] = score.evaluate_pair(score.PairSpec(
            row["pairId"], directory / "mix_capture.wav", plan_path, script_path, analysis["out"], analysis["in"],
            meta_path=meta_path, solo_out_path=directory / "solo_out.wav", solo_in_path=directory / "solo_in.wav",
            deck_a_overlap_path=directory / "deck_a_overlap.wav" if solos.get("available") else None,
            deck_b_overlap_path=directory / "deck_b_overlap.wav" if solos.get("available") else None,
        ))["metrics"]
        raw_rate, raw_audio = score.read_wav(raw)
        raw_peak = score.compute_true_peak_dbtp(raw_audio)
        capture_peak = row["metrics"]["truePeakDb"]
        row["nativeTruePeakDb"] = raw_peak if finite(raw_peak) else None
        row["worstTruePeakDb"] = max(raw_peak, capture_peak) if finite(raw_peak) and finite(capture_peak) else None
        row["nativeClickCount"] = score.detect_step_clicks(raw_audio, raw_rate)["count"]
        row["worstClickCount"] = max(row["nativeClickCount"], row["metrics"]["stepClickCount"])
        row["beatLagMs"] = row["metrics"]["beatLagMs"] if solos.get("available") else None
        row["status"] = "rendered"


def audition(rows, destination, baseline):
    destination.mkdir(parents=True, exist_ok=True)
    manifest = ["# vc104 real-audio A/B audition", "", "The same source pair is used for each comparison. "
                "Anchor 2 has no vc103 audio because AUTO refused the pair. The refusal is not a substitute render.",
                "", "| Pair | vc103 baseline | vc104 AUTO |", "| --- | --- | --- |"]
    verified = 0
    for number, row in enumerate(rows[:5], 1):
        prior = row["vc103"]
        old_name = f"pair{number}_vc103_baseline.wav"
        current_name = f"pair{number}_vc104_auto.wav"
        old_ok = current_ok = False
        if number == 2 and prior.get("status") in {"probe_refused", "execution_refused"}:
            old_name = "pair2_vc103_baseline_REFUSED.txt"
            reason = prior.get("exec_error") or prior.get("probe_error")
            if reason:
                (destination / old_name).write_text(f"vc103 AUTO refused {row['pairId']}.\n\n{reason}\n")
                old_ok = True
        elif prior.get("status") == "rendered":
            source = baseline / row["pairId"] / "mix_capture.wav"
            if playable_wav(source):
                shutil.copyfile(source, destination / old_name)
                old_ok = playable_wav(destination / old_name)
        if number == 2 and row.get("f1Drop"):
            current_name = "pair2_vc104_auto_F1_16bar.wav"
        if row["status"] == "rendered":
            source = Path(row["evidence"]) / "mix_capture.wav"
            if playable_wav(source):
                shutil.copyfile(source, destination / current_name)
                current_ok = playable_wav(destination / current_name)
        row["audition"] = {"vc103": str(destination / old_name) if old_ok else None,
                           "vc104": str(destination / current_name) if current_ok else None}
        verified += old_ok and current_ok and (number != 2 or current_name == "pair2_vc104_auto_F1_16bar.wav")
        old_cell = f"[{prior.get('recipe', 'refused')}]({old_name})" if old_ok else "Unavailable"
        current_cell = f"[{row.get('recipe')}]({current_name})" if current_ok else "Unavailable"
        manifest.append(f"| {number}: {row['out']} → {row['in']} | {old_cell} | {current_cell} |")
    (destination / "README.md").write_text("\n".join(manifest) + "\n")
    return verified


def scorecard_markdown(report):
    gates, rows = report["gates"], report["pairs"]
    lines = ["# vc104 real-audio and real-stem scorecard", "",
             f"**{sum(gate['pass'] for gate in gates.values())}/12 gates pass.** "
             "Automated host-render evidence; listening and Android device acceptance are separate.", "",
             "| Gate | Requirement | Observed | Verdict |", "| --- | --- | --- | --- |"]
    for name, gate in gates.items():
        observed = json.dumps(gate["observed"], ensure_ascii=False).replace("|", "\\|")
        lines.append(f"| {name} | {gate['criterion']} | {observed} | {'PASS' if gate['pass'] else 'FAIL'} |")
    lines += ["", "Metric cells are vc103 → vc104. vc104 lag measures low-frequency attacks on pre-stem native deck renders. "
              "Signs are incoming relative to outgoing. vc103 lag uses the retained envelope measurement.", "",
              "| Pair | Mode | Recipe / geometry / stems (vc104 bars) | Exit | dBTP | Clicks | LU std | Sub dB | Lag ms |",
              "| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |"]
    for row in rows:
        prior = row["vc103"]
        metrics = (prior.get("metrics") or {}, row.get("metrics") or {})
        values = [" → ".join(str(metric[key]) if metric.get(key) is not None else "—" for metric in metrics)
                  for key in ("exitRatio", "truePeakDb", "stepClickCount", "lufsStabilityStdLu", "subSurgeDb", "beatLagMs")]
        recipe_old = (f"{prior['recipe']}/{prior.get('geometry', '—')}/{prior.get('stemMode', '—')}"
                      if prior.get("status") == "rendered" else "Refused/unavailable")
        recipe_new = (f"{row['recipe']}/{row['geometry']}/{row['stemMode']} ({row['overlapBars']:g})"
                      if row["status"] == "rendered" else "Failed")
        lines.append(f"| {row['pairId'].split('_', 1)[0]}: {row['out']} → {row['in']} | {row['style']} | "
                     f"{recipe_old} → {recipe_new} | {' | '.join(values)} |")
    for row in rows:
        if row.get("error"):
            lines += ["", f"**{row['pairId']}**: `{row['error'].replace(chr(10), ' ')}`"]
    lines += ["", f"Native evidence directory: `{report['evidence']}`."]
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--spec", type=Path, default=SPEC, help="Corpus and output parent; baseline is read-only")
    parser.add_argument("--reuse-stems-from", type=Path, help="Reuse verified SCNet separation from an earlier run; replan and render all ten pairs")
    args = parser.parse_args()
    spec = args.spec.resolve()
    baseline = spec / "baseline_vc103"
    output = spec / "vc104_golden_run"
    destination = spec / "audition_pack"
    for target in (output, destination):
        if target.resolve().parent != spec or target.resolve().name != target.name:
            parser.error(f"Refusing noncanonical output directory: {target}")
    reuse = args.reuse_stems_from.resolve() if args.reuse_stems_from else None
    if reuse and (reuse.parent != output or not reuse.name.startswith("run-") or not reuse.is_dir()):
        parser.error("--reuse-stems-from must name an existing run-* directory inside vc104_golden_run")
    rows = load_pairs(spec / "ANCHOR_PAIRS.json")
    output.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="run-", dir=output))
    runner = Runner(spec, work, SCNET, reuse)
    for row in rows:
        print(f"{row['pairId']}: {row['out']} → {row['in']} ({row['style']})", flush=True)
        runner.pair(row)
        prior = baseline / f"{row['pairId']}.result.json"
        data = read_json(prior) if prior.is_file() else {}
        row["vc103"] = {key: data[key] for key in ("status", "recipe", "stemMode", "metrics", "exec_error", "probe_error") if key in data}
        old_plan_path = baseline / row["pairId"] / "plan.json"
        if data.get("status") == "rendered" and old_plan_path.is_file():
            old_plan = read_json(old_plan_path)
            row["vc103"].update(geometry=old_plan.get("geometry"), overlapBars=old_plan.get("recipeParams", {}).get("overlapBars"))
        print(f"  {row['status']}: {row.get('recipe') or row.get('error')}", flush=True)
    scan_errors = []
    try:
        counts, violations = scan_recipes()
    except (OSError, ValueError, TypeError) as error:
        counts, violations = {}, []
        scan_errors.append(str(error))
    violations.extend(f"{row['pairId']}{path}" for row in rows for path in row.get("hygiene", []))
    gates = evaluate_gates(rows, violations, scan_errors, audition(rows, destination, baseline))
    report = {"evidence": str(work), "reusedStemEvidence": str(reuse) if reuse else None,
              "modelSha256": runner.model_hash, "rendererSha256": sha256(runner.renderer),
              "recipeCounts": counts, "gates": gates, "pairs": rows}
    write_json(output / "scorecard_vc104.json", report)
    (output / "scorecard_vc104.md").write_text(scorecard_markdown(report))
    for name, gate in gates.items():
        print(f"{name} {'PASS' if gate['pass'] else 'FAIL'}: {gate['observed']}")
    return 0 if all(gate["pass"] for gate in gates.values()) else 1


if __name__ == "__main__":
    raise SystemExit(main())
