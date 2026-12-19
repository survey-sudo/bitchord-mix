"""Check synthetic post-handover *master* contains B. The host has no live BitChord player."""
from pathlib import Path
import json
import sys
import wave

import numpy as np


def ratio(script_path, wave_path):
    sc = json.loads(script_path.read_text())
    sr = sc["sampleRateHz"]
    geo = sc["renderGeometry"]
    n = sr // 2
    offset = 1.25  # deliberately beyond the 25 ms native/player transfer
    with wave.open(str(wave_path), "rb") as w:
        if (w.getsampwidth(), w.getnchannels(), w.getframerate()) != (2, 2, sr):
            raise ValueError("unexpected physical WAV format")
        w.setpos(round((geo["handoverMixSec"] + offset) * sr))
        actual = np.frombuffer(w.readframes(n), dtype="<i2").astype(float) / 32768.
    pcm = np.memmap(sc["inRegion"]["pcmPath"], mode="r", dtype="<f4").reshape(-1, 2)
    pos = round((geo["handoverTrackSec"] + offset - geo["inbound"]["regionStartSec"]) * sr)
    ref = pcm[pos:pos + n]
    if actual.size != 2*n or ref.size != 2*n:
        raise ValueError("incomplete synthetic player evidence")
    source = np.sqrt(np.mean(ref.astype(float)**2))
    if source < 1e-3:
        raise ValueError("fixture must supply audible B for a continuity control")
    return np.sqrt(np.mean(actual**2)) / source


def main(script_dir, render_dir):
    rows = sorted(script_dir.glob("pair*_*.script.json"))
    if not rows:
        raise ValueError("no fixtures")
    bad = []
    for sc in rows:
        wav = render_dir / (sc.name.removesuffix(".script.json") + ".wav")
        value = ratio(sc, wav)
        # A conservative open interval around unity, not a substitute for MixQ or listening.
        if not .5 <= value <= 2.:
            bad.append(f"{wav.name}: master/source RMS {value:.5f}")
    if bad:
        raise ValueError("synthetic player continuation failed: " + "; ".join(bad))
    print(f"{len(rows)}/{len(rows)} WAVs carry incoming audio after the native handover")


if __name__ == "__main__":
    main(Path(sys.argv[1]), Path(sys.argv[2]))
