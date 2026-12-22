# Craft host acceptance (steps 1, 2, 3, 5, 6)

Repeatable host checks driven through the real host CLI (`--add-craft`,
`--audition-plan-driver --vc108`) and the native loopmix renderer. No media models,
no downloads, no audio or private data in git.

## Run (cursor-pc, under the shared build lock)

Build the host CLI/native lib/renderer first (same steps as the cursor-pc gate), then:

```sh
python3 tools/craft-acceptance/craft_acceptance.py \
  --bin <repo>/djmix-analysis/build/install/djmix-analysis/bin/djmix-analysis \
  --native-lib <repo>/djmix-analysis/build/host-native \
  --renderer <path>/loop_mix_renderer_ab_main \
  --real-data ~/gate/data \
  --work <scratch>/craft-acceptance-work \
  --out <scratch>/craft-acceptance-out
```

Requires `numpy` (installed on cursor-pc). Results are written to
`<out>/report.json` and `<out>/report.md`.

## What is checked (thresholds preserved from the craft spec)

- **Craft 1** — `--add-craft` wall time of `CraftFeatureExtractor.extract` on an
  exact 4:00 synthetic fixture (3 runs) and on every real gate track available
  (`< 10 ms` per 4-min track); fixture drop downbeat at bar 45 (`±0 bars`).
  The real This Is What You Came For drop cannot be checked because its audio is
  not available locally.
- **Craft 2** — first 10 deterministic ordered beat-matchable real pairs
  (octave-folded log tempo gap `<= 0.001`, sorted by `(gap, out, in)`) rendered
  with the real engine. Checks per pair: craft blend present + beat-matched,
  `teaseBars >= 4` (`8` when runway allows), rendered composite loudness span
  `<= 2.2 dB` (400 ms RMS over the overlap), `dualBassOverlapSec <= 0.35 s` from
  the native probe windows (cross-checked with engine `craftDualBassMs`).
- **Craft 3** — synthetic controlled clash pairs through `--add-craft`, planner,
  compiler and renderer:
  - key clash (Camelot distance 3 + semitone roughness): plan mask `keyClash`,
    PCM band-limited 2-deck least-squares attenuation of B's 150–3500 Hz tease
    energy `>= 12 dB`;
  - groove clash (straight vs offbeat hats): plan mask `grooveClash`, B's
    `> 4 kHz` tease energy attenuated `>= 12 dB` (plus script LPF audit);
  - vocal clash (both vocal presences `> 0.45`): plan mask `vocalClash`,
    `unmaskedVocalClashSec <= 1.5 s` (both presences `> 0.45` and 1–4 kHz deck
    levels within 6 dB).
- **Craft 5** — every extracted loop in the real gate corpus audited for whole
  bars (1/2), `(b_loop - phraseOffset) % 2 == 0`, `vocalClosure >= 0.65`, beat
  jitter `<= 15 ms`, duration within 15 ms of whole bars; synthetic 2-bar pop
  vocal loop pair rendered with `PHRASE_LOOP_CARRY`, selected loop audited, and
  exact-wrap splice-discontinuity residual `max_k |(x[c_k]-x[c_k-1]) -
  (ref[c_k]-ref[c_k-1])| < 0.08` against a straight-continuation seam reference
  emitted by the harness (`wrap_seam_reference.json` /
  `wrap_seam_reference.wav`, unrolled clean loop source rendered on the same
  transport path with the wrap bypassed; fail-closed if the reference is
  unavailable or corrupt; natural in-window kick/attack content is not
  sampled).
- **Craft 6** — synthetic 2-bar hook + 8-bar build into a verified drop at bar
  16 rendered with the real engine: automatic `HOOK_BUILD_DROP` selection,
  hook loop gates (`score >= 0.75`, `closure >= 0.65`, `salience >= 0.5`),
  landing downbeat error `<= 20 ms`, landing energy step in `[-1.5, +5.5] dB`,
  A cut within `<= 20 ms` and at least 12 dB down, compiled flanger lanes on A
  only (wet 0→0.55→0, feedback 0.45→0.72, period 4→2 bars), B LPF lane
  950→1800 Hz opening to 20 kHz; wide full/low/mid legs each compare that band
  only to its own pre-strike reference via a pre-learned per-band 128-tap LTI
  FIR (pre window `[strike-0.08, strike-0.03]` s, ridge `1e-3`) and each must
  drop `>= 12 dB` (no cross-band shape exemption, residual gate `<= -20 dB`
  fail-closed; pre-fit/structural failures fail closed). Raw One Kiss → This Is What You Came For is
  reported `MISSING_INPUT` unless local raw audio is supplied; no model runs.

Fixture results are labelled `FIXTURE` and never presented as real-track
verification.
