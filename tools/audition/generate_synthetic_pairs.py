#!/usr/bin/env python3
"""Synthetic test-pair generator for CI/host audition (Part A section 9, B6.3, B6.6).

Generates 10 diverse synthetic stereo 48 kHz test pairs (EDM 128->128, house
124->126, pop vocal->vocal, hip-hop 92->95, pop 105->EDM 128 genre jump,
ballad 74->76, techno, R&B, and two cross-genre pairs) with beat kicks,
basslines, harmonic pads and vocal-band formants, plus ``script.json``
descriptors compatible with ``TransitionScriptV1`` (``djmix-core/contracts``)
so CI and host tests can render and gate the engine without copyrighted
audio.

Each pair writes:
    pair<N>_out.wav / pair<N>_in.wav          (PCM16 48 kHz stereo, listening)
    pair<N>_out.f32 / pair<N>_in.f32          (raw f32 stereo 48 kHz, script PCM)
    pair<N>_<RECIPE>.script.json              (TransitionScriptV1 schema=1)
    pairs.json                                (manifest for audition_render.py)
    <pair>_<recipe>.meta.json                 (mixq metadata: transition span,
                                                swap, bpm, Syvenu-like vocal curves)
    AE3-build.html                            (via mixq report, after audition_render)

Tracks are structured so placements are clean by construction: the outgoing
track's vocal exits at the 75% phrase boundary (exit) and the incoming track
plays a clean instrumental intro from bar 1 (entry), so vocal overlap is ~0
and placement violations are 0. Bass is thinned in the outro/intro so dual-
deck bass clash stays well under 1 beat.

Usage:
    generate_synthetic_pairs.py --out DIR [--bars 16] [--no-f32]

Deterministic: every track is seeded from (pair index, deck), so CI golden
renders are reproducible.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import subprocess
import sys
import wave

try:
    import numpy as np
except ImportError:  # pragma: no cover - environment guard
    sys.stderr.write("requires numpy (python3 -c 'import numpy')\n")
    raise

from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "mixq"))
from mixq import write_wav_pcm16  # noqa: E402

SR = 48000
VOCAL_FPS = 50.0

# Load every descriptor from the same 26 RecipeV2 JSONs as the app.
if __package__:
    from .recipe_catalog import CATALOG, RECIPE_IDS, requested_recipes, resolve_recipe
else:
    from recipe_catalog import CATALOG, RECIPE_IDS, requested_recipes, resolve_recipe

RECIPES = {rid: dict(recipe, desc=recipe["description"]) for rid, recipe in CATALOG.items()}
# Deterministic fixture controls only. Real AUTO selections come from the JVM planner.
AUTO_PICKS = {"SUBTLE": "S1", "CLUB": "C2", "FESTIVAL": "F1"}
DEFAULT_RECIPES = list(RECIPE_IDS)

# ---------------------------------------------------------------------------
# Pair specs: (genre_out, bpm_out, genre_in, bpm_in, root_out, root_in, note)
# Roots are MIDI note numbers (A minor = 69-based dance keys simplified).
# ---------------------------------------------------------------------------
PAIR_SPECS = [
    {"name": "EDM 128 -> 128", "genreOut": "EDM", "bpmOut": 128.0, "genreIn": "EDM", "bpmIn": 128.0,
     "rootOut": 45, "rootIn": 43, "energy": 0.9, "kind": "dance"},
    {"name": "House 124 -> 126", "genreOut": "House", "bpmOut": 124.0, "genreIn": "House", "bpmIn": 126.0,
     "rootOut": 41, "rootIn": 41, "energy": 0.75, "kind": "dance"},
    {"name": "Pop vocal -> vocal", "genreOut": "Pop", "bpmOut": 104.0, "genreIn": "Pop", "bpmIn": 106.0,
     "rootOut": 53, "rootIn": 53, "energy": 0.6, "kind": "pop"},
    {"name": "Hip-hop 92 -> 95", "genreOut": "Hip-hop", "bpmOut": 92.0, "genreIn": "Hip-hop", "bpmIn": 95.0,
     "rootOut": 43, "rootIn": 41, "energy": 0.55, "kind": "hiphop"},
    {"name": "Pop 105 -> EDM 128 (genre jump)", "genreOut": "Pop", "bpmOut": 105.0, "genreIn": "EDM", "bpmIn": 128.0,
     "rootOut": 48, "rootIn": 45, "energy": 0.8, "kind": "jump", "genreJump": True},
    {"name": "Ballad 74 -> 76", "genreOut": "Ballad", "bpmOut": 74.0, "genreIn": "Ballad", "bpmIn": 76.0,
     "rootOut": 50, "rootIn": 48, "energy": 0.35, "kind": "ballad"},
    {"name": "Techno 130 -> 132", "genreOut": "Techno", "bpmOut": 130.0, "genreIn": "Techno", "bpmIn": 132.0,
     "rootOut": 40, "rootIn": 40, "energy": 0.95, "kind": "dance"},
    {"name": "R&B 88 -> 90", "genreOut": "R&B", "bpmOut": 88.0, "genreIn": "R&B", "bpmIn": 90.0,
     "rootOut": 46, "rootIn": 46, "energy": 0.5, "kind": "rnb"},
    {"name": "EDM 126 -> House 122", "genreOut": "EDM", "bpmOut": 126.0, "genreIn": "House", "bpmIn": 122.0,
     "rootOut": 45, "rootIn": 43, "energy": 0.85, "kind": "jump", "genreJump": True},
    {"name": "House 118 -> 120 (drop)", "genreOut": "House", "bpmOut": 118.0, "genreIn": "House", "bpmIn": 120.0,
     "rootOut": 43, "rootIn": 45, "energy": 0.9, "kind": "dance", "dropPair": True},
]

VC108_OWNER_PAIR = "pair_86_emaj_to_126_csmaj"
VC108_PAIR_SPECS = {
    VC108_OWNER_PAIR: ((86, "12B", 40, "POP", .62, .76, True), (126, "3B", 37, "EDM", .91, 1., False)),
    "edm_peak_128_to_128": ((128, "8A", 45, "EDM", .93, 1., False), (128, "8A", 45, "EDM", .96, 1., False)),
    "house_groove_124_to_126": ((124, "9A", 40, "HOUSE", .75, 1., False), (126, "10A", 35, "HOUSE", .79, 1., False)),
    "dubstep_futurebass_140_to_150": ((140, "6A", 43, "DUBSTEP", .87, 1., False), (150, "7A", 38, "DUBSTEP", .90, .91, False)),
    "pop_vocal_118_to_120": ((118, "11B", 45, "POP", .69, .66, True), (120, "11B", 45, "POP", .72, .72, True)),
    "rnb_smooth_92_to_94": ((92, "4A", 41, "RNB", .49, .88, True), (94, "5A", 36, "RNB", .52, .13, True)),
    "acoustic_ballad_78_to_80": ((78, "2B", 42, "BALLAD", .35, .30, True), (80, "2B", 42, "BALLAD", .38, .25, True)),
}


def _vc108_structure(genre, vocal, incoming):
    intro = (0, 4, "INTRO_PERCUSSIVE" if genre in {"EDM", "HOUSE", "DUBSTEP"} else "INTRO_SPARSE")
    body = "CHORUS_VOCAL" if vocal else "DROP_PEAK" if genre in {"EDM", "DUBSTEP"} else "OUTRO_GROOVE"
    if genre == "EDM" and not incoming:
        return [intro, (4, 12, body), (12, 20, "BREAKDOWN_BEATLESS"), (20, 28, "BUILDUP_RISING"), (28, 32, "OUTRO_GROOVE")]
    tail = "OUTRO_FADING" if genre == "BALLAD" else "OUTRO_GROOVE"
    return [intro, (4, 16, body), (16, 24, "VERSE_VOCAL" if vocal else body), (24, 32, tail)]


def vc108_sub_bass_dbfs(pcm, rate):
    """Hann-windowed RMS below 120 Hz, without DC, from stereo PCM16."""
    samples = pcm.astype(np.float64) / 32768
    taper = np.hanning(len(samples))
    weighted = (samples - np.mean(samples, axis=0)) * taper[:, None]
    spectrum = np.fft.rfft(weighted, axis=0)
    sub = spectrum[1:math.ceil(120 * len(samples) / rate)]
    power = 2 * np.mean(np.sum(np.abs(sub) ** 2, axis=0)) / (len(samples) * np.sum(taper ** 2))
    return 10 * math.log10(max(power, 1e-12))


def _vc108_track(directory, track_id, spec, incoming, seed, separated=False, extra_body_bars=0):
    bpm, key, root, genre, energy, bass_scale, vocal = spec
    light_rnb = genre == "RNB" and bass_scale < .2
    keys_gain = 1.55 if light_rnb else 1.
    keys_decay = .60 if light_rnb else 1.
    beat_seconds = 60 / bpm
    frame_at = lambda beat: round(beat * beat_seconds * SR)
    ms_at = lambda beat: round(frame_at(beat) * 1000 / SR)
    beat_count = 128 + extra_body_bars * 4
    duration = ms_at(beat_count)
    sections = _vc108_structure(genre, vocal, incoming)
    if extra_body_bars:
        # Extend the musical body, retaining the original intro and full outro.
        # Eight-bar Festival transitions cannot fit after bar24 of a 32-bar clip
        # plus source/post-roll safety. Production-length fixtures need real runway.
        sections = [sections[0], (sections[1][0], sections[1][1] + extra_body_bars, sections[1][2])] + [
            (first + extra_body_bars, end + extra_body_bars, role) for first, end, role in sections[2:]]
    lyrics = [(4, 7), (9, 12), (14, 17), (20, 22)] if vocal else []
    if vocal and not incoming and genre == "POP":
        lyrics += [(24, 26.5), (27, 29.5)]
    if extra_body_bars:
        lyrics += [(first + extra_body_bars, end + extra_body_bars) for first, end in list(lyrics)]
    lyric_spans = [{"startMs": ms_at(first * 4), "endMs": ms_at(last * 4)} for first, last in lyrics]
    wav_path = directory / f"{track_id}.wav"
    digest = hashlib.sha256()
    energy_curve, bass_curve, chroma = [], [], []
    rng = np.random.default_rng(seed)
    minor = key.endswith("A")
    progression = (0, 8, 3, 10) if minor else (0, 7, 9, 5)
    thirds = (3, 4, 4, 4) if minor else (4, 4, 3, 4)
    stem_paths = {kind: directory / f"{track_id}.{kind.lower()}.f32" for kind in ("VOCALS", "DRUMS", "BASS", "OTHER")} if separated else {}
    stem_files = {kind: path.open("wb") for kind, path in stem_paths.items()}
    stem_chroma = []
    bar_power = {kind: 0.0 for kind in ("VOCALS", "BASS", "OTHER")}
    bar_chroma = {kind: np.zeros(12) for kind in bar_power}
    bar_samples = 0
    with wave.open(str(wav_path), "wb") as wav:
        wav.setparams((2, 2, SR, 0, "NONE", "not compressed"))
        for beat in range(beat_count):
            bar = beat / 4
            role = next(role for first, end, role in sections if first <= bar < end)
            t = np.arange(frame_at(beat + 1) - frame_at(beat)) / SR
            on = np.minimum(1., t / .007)
            off = np.minimum(1., (beat_seconds - t) / .014).clip(0.)
            envelope = on * off
            chord_index = int(bar) // 2 % 4
            chord_root = root + progression[chord_index]
            bass_note = chord_root - 12 if chord_root > 47 else chord_root
            pitched = role != "INTRO_PERCUSSIVE"
            bed = role != "BREAKDOWN_BEATLESS"
            section_start = next(first for first, end, label in sections if first <= bar < end)
            swell = .70 + .30 * (bar - section_start) / 8 if role == "BUILDUP_RISING" else 1.
            if role == "OUTRO_FADING":
                swell *= max(.12, 1. - .102 * (bar - section_start))
            noise = rng.standard_normal(t.size)
            kick = np.zeros(t.size)
            if bed and genre != "BALLAD" and (genre not in {"RNB", "DUBSTEP"} or beat % 4 in (0, 2)):
                kick = .38 * (0.55 + .45 * energy) * np.sin(2 * np.pi * (52 * t + 2 * (1 - np.exp(-t / .021)))) * np.exp(-t / .035) * on
                if light_rnb:
                    kick *= .2
            snare = .055 * noise * np.exp(-t / .031) * on if bed and beat % 4 in ((2,) if genre == "DUBSTEP" else (1, 3)) else 0.
            hat_time = np.mod(t, beat_seconds / (4 if role == "BUILDUP_RISING" else 2))
            hat = .016 * noise * np.exp(-hat_time / .014) * np.minimum(1., hat_time / .0015) if bed and genre != "BALLAD" else 0.
            sub = np.zeros(t.size)
            if pitched and bed:
                sub = (.13 * bass_scale * np.sin(2 * np.pi * midi_to_freq(bass_note) * t) * envelope
                       * (.68 + .32 * np.sin(2 * np.pi * t / beat_seconds) ** 2))
                if genre == "DUBSTEP":
                    sub *= .65 + .35 * np.sin(2 * np.pi * t * (3 if beat % 4 < 2 else 6))
            left = swell * (kick + sub + snare + hat)
            right = swell * (kick + sub + snare - .55 * hat)
            drums = swell * np.column_stack((kick + snare + hat, kick + snare - .55 * hat))
            bass = swell * np.column_stack((sub, sub))
            vocals = np.zeros((t.size, 2))
            bins = np.zeros(12)
            if pitched:
                for voice, interval in enumerate((0, thirds[chord_index], 7)):
                    note = chord_root + 12 + interval
                    hz = midi_to_freq(note)
                    pluck = np.exp(-t * (3.5 + voice) * keys_decay) if genre in {"BALLAD", "RNB"} else .70 + .30 * np.sin(np.pi * t / beat_seconds) ** 2
                    tone = (.077 * keys_gain / (1 + voice * .28) * (np.sin(2 * np.pi * hz * t)
                            + .23 * np.sin(4 * np.pi * hz * t)) * pluck * envelope * swell)
                    left += tone * (1. - .17 * voice)
                    right += tone * (.63 + .16 * voice)
                    bins[note % 12] += 1. / (1 + .4 * voice)
            other_bins = bins.copy()
            vocal_bins, bass_bins = np.zeros(12), np.zeros(12)
            if np.any(sub):
                bass_bins[bass_note % 12] = 1
            if any(first <= bar < end for first, end in lyrics):
                lead = chord_root + (24 if beat % 4 < 2 else 24 + thirds[chord_index])
                phase = 2 * np.pi * (midi_to_freq(lead) * t + .20 * np.sin(2 * np.pi * 5 * t))
                voice = (.104 * np.sin(phase) + .056 * np.sin(3 * phase) + .026 * np.sin(5 * phase)) * envelope
                voice *= swell * (.55 + .45 * np.sin(np.pi * t / beat_seconds) ** 2)
                if extra_body_bars and incoming:
                    # A genuinely quieter source singer exercises vocal-level
                    # matching; this changes the full source and separated stem.
                    voice *= .65
                left += voice
                right += voice * .92
                vocals = np.column_stack((voice, voice * .92))
                bins[lead % 12] += .6
                vocal_bins[lead % 12] = 1
            pcm16 = np.rint(np.column_stack((left, right)) * 32768).clip(-32768, 32767).astype("<i2")
            wav.writeframesraw(pcm16.tobytes())
            if separated:
                original = pcm16.astype(np.float32) / np.float32(32768)
                parts = {"VOCALS": vocals.astype(np.float32), "DRUMS": drums.astype(np.float32), "BASS": bass.astype(np.float32)}
                parts["OTHER"] = original - parts["VOCALS"] - parts["DRUMS"] - parts["BASS"]
                for kind, part in parts.items():
                    stem_files[kind].write(part.astype("<f4").tobytes())
                for kind in bar_power:
                    bar_power[kind] += float(np.sum(parts[kind].astype(np.float64)**2))
                    bar_chroma[kind] += {"VOCALS": vocal_bins, "BASS": bass_bins, "OTHER": other_bins}[kind]
                bar_samples += len(t) * 2
                if beat % 4 == 3:
                    feature = {}
                    for kind, field in (("VOCALS", "vocal"), ("BASS", "bass"), ("OTHER", "other")):
                        feature[field] = (bar_chroma[kind] / max(1e-12, np.linalg.norm(bar_chroma[kind]))).tolist()
                        feature[field + "Db"] = 10 * math.log10(max(1e-9, bar_power[kind] / bar_samples))
                        bar_power[kind] = 0.0
                        bar_chroma[kind].fill(0)
                    stem_chroma.append(feature)
                    bar_samples = 0
            digest.update((pcm16.astype("<f4") / np.float32(32768)).tobytes())
            bass_curve.append(round(vc108_sub_bass_dbfs(pcm16, SR), 3))
            energy_curve.append(round(float(np.sqrt(np.mean((left * left + right * right) / 2))), 5))
            chroma.append(np.round(bins / max(1e-9, np.linalg.norm(bins)), 5).tolist())

    for stream in stem_files.values():
        stream.close()
    interval = lambda first, end: {"startMs": ms_at(first * 4), "endMs": ms_at(end * 4)}
    types = {"INTRO_PERCUSSIVE": "INTRO", "INTRO_SPARSE": "INTRO", "CHORUS_VOCAL": "CHORUS",
             "VERSE_VOCAL": "VERSE", "DROP_PEAK": "DROP", "BUILDUP_RISING": "BUILD",
             "BREAKDOWN_BEATLESS": "BREAKDOWN", "OUTRO_GROOVE": "OUTRO", "OUTRO_FADING": "FADE_OUT"}
    spans = [dict(interval(first, end), startBar=first, endBar=end, role=role, confidence=.98)
             for first, end, role in sections]
    labels = [dict(interval(first, end), startBar=first, endBar=end, type=types[role], confidence=.98,
                   energy=float(np.mean(energy_curve[first * 4:end * 4])) * 6, bass=bass_scale if role != "INTRO_PERCUSSIVE" else 0.,
                   vocal=.8 if "VOCAL" in role else 0., loopable=role in {"INTRO_PERCUSSIVE", "OUTRO_GROOVE", "DROP_PEAK"})
              for first, end, role in sections]
    integrated_lufs, _ = vc108_wav_loudness(wav_path)
    analysis = {
        "trackId": track_id, "contentHash": digest.hexdigest(), "durationMs": duration, "analysisLevel": "FULL",
        "bpm": bpm, "gridConfidence": .98, "beatsMs": [ms_at(beat) for beat in range(beat_count)],
        "downbeatsMs": [ms_at(beat) for beat in range(0, beat_count, 4)], "keyCamelot": key, "keyConfidence": .98,
        "integratedLufs": integrated_lufs, "energyCurve": [min(1., value * 6) for value in energy_curve],
        "vocalPresence50fps": [.94 if any(span["startMs"] <= tick * 20 < span["endMs"] for span in lyric_spans) else .02
                               for tick in range(math.ceil(duration / 20))],
        "vocalCoverageMs": [{"startMs": 0, "endMs": duration}],
        "perBeatSubBassRmsDb": bass_curve, "perBeatChroma": chroma, "phraseSpans": spans, "lyricSpans": lyric_spans,
        "minSafeExitMs": ms_at(24 * 4), "recommendedCueInMs": ms_at(4 * 4) if extra_body_bars else 0, "beatsPerBar": 4,
        "modelVersions": {"source": "vc108-golden-synth-v1"},
        "structure": {"sections": labels, "phrases": [{"timeMs": ms_at(bar * 4), "barIndex": bar} for bar in range(0, beat_count // 4, 4)],
                      "phraseLenBars": 4, "phraseConfidence": .98, "labelConfidence": .98,
                      "drops": [{"timeMs": ms_at(first * 4), "barIndex": first} for first, _, role in sections if role == "DROP_PEAK"],
                      "builds": [interval(first, end) for first, end, role in sections if role == "BUILDUP_RISING"],
                      "breakdowns": [interval(first, end) for first, end, role in sections if role == "BREAKDOWN_BEATLESS"],
                       "mode": "minor" if minor else "major", "stemBarChroma": stem_chroma},
    }
    analysis_path = wav_path.with_suffix(".analysis.json")
    analysis_path.write_text(json.dumps(analysis, allow_nan=False) + "\n")
    if lyric_spans:
        def stamp(ms):
            return f"{ms // 60000:02d}:{ms // 1000 % 60:02d}.{ms % 1000:03d}"

        wav_path.with_suffix(".lrc").write_text("".join(
            f"[{stamp(span['startMs'])}]Synthetic vocal phrase {index}\n[{stamp(span['endMs'])}]\n"
            for index, span in enumerate(lyric_spans, 1)))
    if separated:
        manifest = directory / f"{track_id}.synthetic-stems.json"
        manifest.write_text(json.dumps({"sourcePcmSha256": digest.hexdigest(), "trackId": track_id,
            "frameCount": frame_at(beat_count), "sampleRateHz": SR, "fixture": "synthetic-separated-components",
            "stems": {kind: str(path.resolve()) for kind, path in stem_paths.items()}}) + "\n")
    return {"wav": wav_path, "analysis": analysis_path, "genre": genre,
            **({"stems": manifest} if separated else {})}


def vc108_wav_loudness(path):
    result = subprocess.run(["ffmpeg", "-nostdin", "-hide_banner", "-i", str(path),
                             "-af", "ebur128=peak=true:framelog=verbose", "-f", "null", "-"],
                            capture_output=True, text=True, check=True)
    summary = result.stderr.rsplit("Summary:", 1)[-1]
    integrated = re.search(r"\bI:\s+(-?\d+(?:\.\d+)?)\s+LUFS", summary)
    peak = re.search(r"\bPeak:\s+(-?\d+(?:\.\d+)?)\s+dBFS", summary)
    if not integrated or not peak:
        raise ValueError(f"No finite EBU R128 integrated loudness/true peak for {path}")
    return float(integrated[1]), float(peak[1])


def vc108_wav_sub_bass(path, overlap_ms):
    with wave.open(str(path), "rb") as wav:
        rate = wav.getframerate()
        if wav.getsampwidth() != 2 or wav.getnchannels() != 2:
            raise ValueError(f"Expected stereo PCM16: {path}")
        block = rate // 10
        count = min(wav.getnframes(), round(overlap_ms * rate / 1000)) // block
        if count == 0:
            raise ValueError(f"No full sub-bass window in overlap of {path}")
        windows = [vc108_sub_bass_dbfs(np.frombuffer(wav.readframes(block), dtype="<i2").reshape(-1, 2), rate)
                   for _ in range(count)]
    return max(windows), min(windows)


def generate_vc108_pair(directory, pair_id, separated=False, extra_body_bars=0):
    directory.mkdir(parents=True, exist_ok=True)
    seed = int.from_bytes(hashlib.sha256(pair_id.encode()).digest()[:8], "big")
    return tuple(_vc108_track(directory, side, spec, index == 1, seed + index, separated=separated, extra_body_bars=extra_body_bars)
                 for index, (side, spec) in enumerate(zip(("a", "b"), VC108_PAIR_SPECS[pair_id])))


def midi_to_freq(m: float) -> float:
    return 440.0 * (2.0 ** ((m - 69.0) / 12.0))


def chord_roots(root: int, bar: int) -> list[int]:
    """I-V-vi-IV motion in the given root (relative semitone offsets)."""
    prog = [0, 7, 9, 5]
    return [root + prog[(bar) % 4] + 12, root + prog[(bar) % 4] + 12, root + prog[(bar) % 4] + 12]


class TrackSynth:
    """Deterministic mini-band: kicks, snares, hats, bass, pads, vocal formants."""

    def __init__(self, bpm: float, root: int, kind: str, energy: float, rng: np.random.Generator):
        self.bpm = bpm
        self.root = root
        self.kind = kind
        self.energy = energy
        self.rng = rng
        self.beat_sec = 60.0 / bpm
        self.bar_sec = 4 * self.beat_sec

    def synth(self, duration_sec: float) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
        n = int(round(duration_sec * SR))
        left = np.zeros(n, dtype=np.float64)
        right = np.zeros(n, dtype=np.float64)
        dur_bars = duration_sec / self.bar_sec
        # Structure: intro 0-25% instrumental, main 25-75% full (+vocal),
        # outro 75-100% vocal-free, bass-thinned (exit zone).
        t = np.arange(n, dtype=np.float64) / SR
        bar_pos = t / self.bar_sec

        def place(pos_times: np.ndarray, env: np.ndarray, out_l: np.ndarray, out_r: np.ndarray, pan: float = 0.0):
            """Add a mono event burst at fractional sample positions (pan: -0.5..0.5)."""
            for pt in pos_times:
                idx = int(round(pt * SR))
                m = len(env)
                if idx < 0 or idx >= n:
                    continue
                end = min(n, idx + m)
                seg = env[: end - idx]
                gl = math.cos((pan + 1.0) * math.pi / 4.0)
                gr = math.sin((pan + 1.0) * math.pi / 4.0)
                out_l[idx:end] += seg * gl
                out_r[idx:end] += seg * gr

        def noise_burst(dur_sec: float, hp: bool = True, seed_off: int = 0) -> np.ndarray:
            m = int(round(dur_sec * SR))
            noise = self.rng.standard_normal(m + seed_off)
            noise = noise[seed_off : seed_off + m]
            if hp:
                # crude high-pass: difference + doubling back
                noise = np.diff(noise, prepend=0.0) * 0.6
            return noise

        # --- kick: 4-on-floor (dance/pop), beats 1/3 + ghost (hiphop/rnb_ballad)
        beat_times = np.arange(0.0, duration_sec, self.beat_sec)
        kick_env = self._kick_env(0.14)
        if self.kind in ("dance", "pop", "jump"):
            kick_times = beat_times
            kick_gain = 0.62 * (0.55 + 0.45 * self.energy)
        elif self.kind == "hiphop":
            kick_times = beat_times[::2].tolist() + (beat_times[1::4] + self.beat_sec * 1.75).tolist()
            kick_gain = 0.6
        elif self.kind == "ballad":
            kick_times = beat_times[::2]
            kick_gain = 0.42
        else:  # rnb
            kick_times = beat_times
            kick_gain = 0.5
        place(np.asarray(kick_times), kick_env * kick_gain, left, right, 0.0)

        # --- snare: beats 2 & 4 (offbeat for dance) ---
        if self.kind in ("dance", "jump"):
            snare_times = beat_times[1::2] + self.beat_sec * 0.5
            snare_gain = 0.30 * (0.6 + 0.4 * self.energy)
        elif self.kind in ("hiphop", "rnb"):
            snare_times = beat_times[1::2]
            snare_gain = 0.34
        elif self.kind == "pop":
            snare_times = beat_times[1::2]
            snare_gain = 0.3
        else:  # ballad
            snare_times = beat_times[1::4]
            snare_gain = 0.2
        snare_env = noise_burst(0.13) * 0.5
        tone_part = self._tone(190.0, 0.12) * 0.35
        snare_env[: len(tone_part)] += tone_part
        place(np.asarray(snare_times), snare_env, left, right, 0.0)
        # scale snare layer
        # (placed at fixed gain above; energy scaling applied via second
        # quieter pass for dance energy — keeps levels predictable)

        # --- hats: 8ths / 16ths ---
        if self.kind in ("dance", "jump"):
            hat_times = beat_times + self.beat_sec * 0.5
            hat_gain = 0.16
        elif self.kind == "hiphop":
            hat_times = np.concatenate([beat_times + self.beat_sec * d for d in (0.0, 0.25, 0.5, 0.75)])
            hat_gain = 0.12
        elif self.kind == "ballad":
            hat_times = beat_times[::2] + self.beat_sec
            hat_gain = 0.06
        else:  # rnb
            hat_times = beat_times + self.beat_sec * 0.5
            hat_gain = 0.1
        for k, pt in enumerate(np.asarray(hat_times)):
            place([pt], noise_burst(0.045 + 0.01 * (k % 3)) * hat_gain, left, right, pan=-0.3 if (k % 2 == 0) else 0.3)

        # --- bassline: per-bar chord root, pattern by kind, thinned in outro ---
        bass = np.zeros(n, dtype=np.float64)
        n_bars = int(math.ceil(duration_sec / self.bar_sec))
        for bar in range(n_bars):
            bar_start = bar * self.bar_sec
            roots = chord_roots(self.root, bar)
            chord_root = roots[0]
            in_outro = (bar_start + self.bar_sec) / duration_sec > 0.75
            thin = 0.35 if in_outro else 1.0  # bass thinning -> no clash in overlap
            if self.kind in ("dance", "jump"):
                # offbeat 8ths
                pat = [self.beat_sec * 0.5 + k * self.beat_sec for k in range(4)]
                notes = [chord_root, chord_root, chord_root + 12 if bar % 2 == 0 else chord_root, chord_root]
            elif self.kind == "hiphop":
                pat = [0.0, self.beat_sec * 1.75, self.beat_sec * 2.5 * 0 + self.beat_sec * 1.5]
                notes = [chord_root, chord_root, chord_root + 5]
            elif self.kind == "ballad":
                pat = [0.0, self.beat_sec * 2.0]
                notes = [chord_root, chord_root + 7]
            elif self.kind == "pop":
                pat = [k * self.beat_sec for k in range(4)]
                notes = [chord_root, chord_root, chord_root + 7, chord_root]
            else:  # rnb
                pat = [0.0, self.beat_sec * 0.75, self.beat_sec * 2.0, self.beat_sec * 2.75]
                notes = [chord_root, chord_root + 12, chord_root, chord_root + 7]
            for dt_off, note in zip(pat, notes):
                t0 = bar_start + dt_off
                if t0 >= duration_sec:
                    continue
                idx = int(round(t0 * SR))
                dur = self.beat_sec * (1.6 if self.kind in ("ballad", "rnb") else 0.9)
                m = int(round(dur * SR))
                seg_t = np.arange(min(m, n - idx), dtype=np.float64) / SR
                f0 = midi_to_freq(note)
                seg = np.sin(2 * np.pi * f0 * seg_t) * 0.7 + np.sin(2 * np.pi * 2 * f0 * seg_t) * 0.25
                env = np.exp(-seg_t * (2.2 if self.kind == "ballad" else 4.5))
                # crude low-pass (moving average) keeps it bassy
                seg = env * seg
                kernel = max(1, int(SR / 400))
                seg = np.convolve(seg, np.ones(kernel) / kernel, mode="same")
                end = idx + len(seg)
                bass[idx:end] += seg * thin * (0.32 * (0.5 + 0.5 * self.energy))
        left += bass * 0.9
        right += bass * 0.9

        # --- pads / keys: soft chord tones per bar ---
        pad = np.zeros(n, dtype=np.float64)
        for bar in range(n_bars):
            bar_start = bar * self.bar_sec
            if bar_start >= duration_sec:
                continue
            idx = int(round(bar_start * SR))
            m = min(int(round(self.bar_sec * SR)), n - idx)
            seg_t = np.arange(m, dtype=np.float64) / SR
            for member in chord_roots(self.root, bar):
                for det in (0.0, 3.0, -3.0):
                    # Place pad an octave above the bass root (>250 Hz) so its
                    # 80 ms slow attack on bar downbeats doesn't mask kick peaks.
                    f0 = midi_to_freq(member + 12) * (1.0 + det / 1200.0)
                    pad[idx : idx + m] += np.sin(2 * np.pi * f0 * seg_t) * (0.045 + 0.02 * self.energy)
            # slow attack/release per bar
            attack = int(round(min(0.08, self.bar_sec * 0.15) * SR))
            env_seg = np.ones(m)
            env_seg[:attack] = np.linspace(0.0, 1.0, attack)
            env_seg[-attack:] *= np.linspace(1.0, 0.0, attack)
            pad[idx : idx + m] *= np.minimum(1.0, env_seg * 2.0)
        left += pad
        right += pad * 0.97

        # --- vocal: harmonic stacks with formant emphasis in 25-75% ---
        vocal = np.zeros(n, dtype=np.float64)
        mel_scale = [0, 3, 5, 7, 10, 12, 15, 12]
        vocal_off = duration_sec * 0.25
        vocal_end = duration_sec * 0.75
        phrase = 0
        vt = vocal_off
        while vt < vocal_end:
            bar = int((vt / self.bar_sec) % 4)
            chord = chord_roots(self.root, bar)
            note = chord[0] + 12 + mel_scale[phrase % len(mel_scale)]
            f0 = midi_to_freq(note)
            dur = self.beat_sec * 2.0
            idx = int(round(vt * SR))
            m = min(int(round(dur * SR)), n - idx)
            if m > 0:
                seg_t = np.arange(m, dtype=np.float64) / SR
                vibr = 1.0 + 0.006 * np.sin(2 * np.pi * 5.0 * seg_t)
                seg = np.zeros(m)
                for h in range(1, 14):
                    fh = f0 * h * (1.0 + (vibr - 1.0) * 0.5)
                    # formant boost near 500/1000/2500 Hz (simple gaussians)
                    boost = 1.0 + 0.9 * np.exp(-(((fh - 550.0) / 350.0) ** 2)) + 0.7 * np.exp(-(((fh - 1000.0) / 500.0) ** 2)) + 0.5 * np.exp(-(((fh - 2600.0) / 800.0) ** 2))
                    seg += (0.5 / h) * boost * np.sin(2 * np.pi * fh * seg_t)
                seg *= np.exp(-seg_t * 1.2) * 0.5
                ad = min(int(0.04 * SR), m // 2)
                seg[:ad] *= np.linspace(0.0, 1.0, ad)
                seg[-ad:] *= np.linspace(1.0, 0.0, ad)
                vocal[idx : idx + m] += seg
            vt += dur
            phrase += 1
        # vocal gentle stereo spread (predominant center, slight chorus feel)
        left += vocal * 0.85
        right += vocal * 0.85

        # --- gentle master glue + headroom normalisation ---
        # Final peak normalise to -7 dBFS so equal-power crossfades stay
        # under -1 dBTP after the renderer's true-peak guard.
        mix_l = left
        mix_r = right
        peak = max(float(np.max(np.abs(mix_l))), float(np.max(np.abs(mix_r))), 1e-9)
        target = 10.0 ** (-7.0 / 20.0)
        gain = target / peak
        mix_l = mix_l * gain
        mix_r = mix_r * gain

        # Syvenu-like vocal activity curve (50 fps) for mixq metadata.
        frames = int(math.ceil(duration_sec * VOCAL_FPS))
        ft = np.arange(frames, dtype=np.float64) / VOCAL_FPS
        voice = np.zeros(frames, dtype=np.float64)
        for i, ts in enumerate(ft):
            if vocal_off <= ts < vocal_end:
                pos = (ts - vocal_off) / (vocal_end - vocal_off)
                voice[i] = 0.55 + 0.45 * math.sin(2 * math.pi * pos * 4.0) ** 2
                voice[i] = float(np.clip(voice[i], 0.0, 1.0))
        return mix_l, mix_r, voice

    def _kick_env(self, dur: float) -> np.ndarray:
        m = int(round(dur * SR))
        seg_t = np.arange(m, dtype=np.float64) / SR
        freq = 45.0 + 90.0 * np.exp(-seg_t * 22.0)
        phase = 2 * np.pi * np.cumsum(freq) / SR
        env = np.exp(-seg_t * 9.0)
        return np.sin(phase) * env * 0.9

    def _tone(self, freq: float, dur: float) -> np.ndarray:
        m = int(round(dur * SR))
        seg_t = np.arange(m, dtype=np.float64) / SR
        return np.sin(2 * np.pi * freq * seg_t) * np.exp(-seg_t * 18.0)


def effective_in_tempo(bpm_out: float, bpm_in: float, genre_jump: bool) -> tuple[float, float, bool]:
    """ADR 0010 beatmatch rule: time-stretch IN to bpm_out within 8% (genre jump) / 10%."""
    max_pct = 8.0 if genre_jump else 10.0
    if bpm_out > 0.0 and bpm_in > 0.0 and abs(bpm_in - bpm_out) / bpm_out * 100.0 <= max_pct:
        return bpm_out / bpm_in, bpm_out, True
    return 1.0, bpm_in, False


def build_script(pair: dict, recipe_id: str) -> dict:
    """Build a synthetic fixture; real audio uses canonical JVM exports."""
    from synthetic_script import build_fixture_script
    rate, _, _ = effective_in_tempo(pair["bpmOut"], pair["bpmIn"], bool(pair.get("genreJump", False)))
    return build_fixture_script(pair, recipe_id, pair.get("autoPicks", AUTO_PICKS), rate)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--out", required=True, help="Output directory")
    ap.add_argument("--bars", type=int, default=16, help="Bars per track")
    ap.add_argument("--no-f32", action="store_true", help="Write source WAVs/metadata only; audition decodes raw PCM before script export")
    ap.add_argument("--recipes", default=",".join(DEFAULT_RECIPES), help="ALL or comma-separated canonical IDs / AUTO-SUBTLE, AUTO-CLUB, AUTO-FESTIVAL")
    args = ap.parse_args()

    try:
        recipes = requested_recipes(args.recipes)
    except ValueError as exc:
        ap.error(str(exc))
    if args.bars < 4:
        ap.error("--bars must be at least 4")
    out_dir = Path(args.out).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    manifest_pairs = []

    for idx, spec in enumerate(PAIR_SPECS, start=1):
        pair_id = f"pair{idx}"
        bpm_out, bpm_in = spec["bpmOut"], spec["bpmIn"]
        dur_out = args.bars * 4 * (60.0 / bpm_out)
        dur_in = args.bars * 4 * (60.0 / bpm_in)
        exit_sec = dur_out * 0.75  # post-chorus outro boundary
        entry_sec = 0.0  # intro bar 1, before first vocal entry
        fade_sec = min(8.0, 4 * 60.0 / bpm_out)
        swap_sec = exit_sec
        drop_window = None
        if spec.get("dropPair"):
            drop_window = (round(exit_sec, 3), round(exit_sec + 2.0, 3))

        tracks: dict[str, dict] = {}
        for deck, (bpm, root, dur) in enumerate(
            [(bpm_out, spec["rootOut"], dur_out), (bpm_in, spec["rootIn"], dur_in)]
        ):
            is_out = deck == 0
            rng = np.random.default_rng(1000 * idx + (1 if is_out else 2))
            synth = TrackSynth(bpm, root, spec["kind"], spec["energy"], rng)
            left, right, voice = synth.synth(dur)
            wav_name = f"{pair_id}_{'out' if is_out else 'in'}.wav"
            f32_name = f"{pair_id}_{'out' if is_out else 'in'}.f32"
            wav_path = out_dir / wav_name
            write_wav_pcm16(str(wav_path), left, right, SR)
            if args.no_f32:
                f32_path = None
            else:
                f32_path = out_dir / f32_name
                inter = np.empty((len(left), 2), dtype=np.float32)
                inter[:, 0] = left.astype(np.float32)
                inter[:, 1] = right.astype(np.float32)
                inter.tofile(str(f32_path))
            tracks["out" if is_out else "in"] = {
                "wav": str(wav_path),
                "f32": str(f32_path) if f32_path is not None else None,
                "durationSec": len(left) / SR,
                "frameCount": len(left),
                "voice": voice.tolist(),
                "voiceTimes": None,  # implicit 50 fps
            }

        pair = {
            "pairId": pair_id,
            "synthetic": True,
            "autoPicks": AUTO_PICKS,
            "name": spec["name"],
            "genreOut": spec["genreOut"], "genreIn": spec["genreIn"],
            "bpmOut": bpm_out, "bpmIn": bpm_in,
            "genreJump": bool(spec.get("genreJump", False)),
            "tempoJumpPct": round(abs(bpm_in - bpm_out) / bpm_out * 100.0, 2),
            "outTrackId": f"{pair_id}-out",
            "inTrackId": f"{pair_id}-in",
            "outDurationSec": tracks["out"]["durationSec"],
            "inDurationSec": tracks["in"]["durationSec"],
            "outFrameCount": tracks["out"]["frameCount"], "inFrameCount": tracks["in"]["frameCount"],
            "outWav": tracks["out"]["wav"], "inWav": tracks["in"]["wav"],
            "outF32": tracks["out"]["f32"], "inF32": tracks["in"]["f32"],
            "exitSec": round(exit_sec, 3), "entrySec": entry_sec,
            "fadeSec": round(fade_sec, 3), "swapSec": round(swap_sec, 3),
            "dropWindowSec": list(drop_window) if drop_window else None,
            "recipes": recipes,
            "vocalOut": tracks["out"]["voice"], "vocalIn": tracks["in"]["voice"],
            "vocalFps": VOCAL_FPS,
            "placementRulesHit": ["exit-after-final-chorus", "entry-at-intro-bar-1", "no-vocal-overlap"],
            "reason": "Exit after final chorus · Entry at intro bar 1 · no vocal overlap",
        }
        # Per-recipe scripts + meta (TransitionScriptV1 + mixq metadata).
        _, bpm_in_eff, _ = effective_in_tempo(bpm_out, bpm_in, pair["genreJump"])
        for rid in recipes:
            if not args.no_f32:
                script = build_script(pair, rid)
                script_path = out_dir / f"{pair_id}_{rid}.script.json"
                with open(script_path, "w", encoding="utf-8") as f:
                    json.dump(script, f, indent=2, allow_nan=False)
            resolved_id, recipe_meta = resolve_recipe(rid, AUTO_PICKS)
            from synthetic_script import fixture_geometry
            mix_start, mix_fade, mix_swap, _ = fixture_geometry(pair, recipe_meta)
            meta = {
                "file": f"{pair_id}_{rid}.wav",
                "transitionStartSec": round(mix_start, 3),
                "transitionEndSec": round(mix_start + mix_fade, 3),
                "swapSec": round(mix_start + mix_swap, 3),
                # Planned, independent of the rendered WAV. At handover the native host's
                # run-on player advances B at its physical BPM, not its temporary stretch.
                "syntheticPlayerRunOnSec": round(mix_start + mix_fade, 3),
                "bpmOut": bpm_out, "bpmIn": round(bpm_in_eff, 3), "bpmInNative": bpm_in,
                "level": recipe_meta["level"],
                "abruptness": recipe_meta["abruptness"],
                "recipeId": resolved_id,
                "requestedRecipeId": rid,
                "recipeName": recipe_meta["name"], "description": recipe_meta["description"],
                "provenance": "synthetic-fixture; no production analysis, scoring or separated stems",
                "genreJump": pair["genreJump"],
                "tempoJumpPct": pair["tempoJumpPct"],
                "exitSec": round(exit_sec, 3), "entrySec": entry_sec,
                "vocalOut": pair["vocalOut"], "vocalIn": pair["vocalIn"],
                "vocalFps": VOCAL_FPS,
                "bassOverlapBeats": 0.0,
                "placementViolations": 0,
                "dropWindow": list(drop_window) if drop_window else None,
            }
            meta_path = out_dir / f"{pair_id}_{rid}.meta.json"
            with open(meta_path, "w", encoding="utf-8") as f:
                json.dump(meta, f, indent=2)
        manifest_pairs.append(pair)
        print(f"[{pair_id}] {spec['name']}: out {bpm_out:.0f}bpm {dur_out:.1f}s -> in {bpm_in:.0f}bpm {dur_in:.1f}s  exit@{exit_sec:.1f}s")

    manifest = {
        "tool": "generate_synthetic_pairs",
        "schema": 1,
        "pairs": manifest_pairs,
        "recipes": recipes,
        "autoPicks": AUTO_PICKS,
        "bars": args.bars,
    }
    with open(out_dir / "pairs.json", "w", encoding="utf-8") as f:
        json.dump(manifest, f, indent=2)
    print(f"wrote {out_dir / 'pairs.json'} ({len(manifest_pairs)} pairs x {len(recipes)} recipes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
