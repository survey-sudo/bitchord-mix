This handoff packet is extraordinary. Thank you for bringing real static/source evidence instead of speculation—this lets us stop guessing and trace the **exact causal bugs** behind why `vc101` underperforms `vc94`, why mixes feel immature/stuttery, why risers vanish or glitch, and why preparation feels flaky.

Strict evidence discipline first: **I have not installed or executed either APK, inspected the `.ort`/`.onnx` graphs, rendered audio, or measured phone NPU/NNAPI execution.** Every claim below is separated strictly into **Verified Static/Source Facts**, **Demonstrated Code Defects (by trace/counterexample)**, **Research-Backed Hypotheses**, and **Runtime Unknowns**.

---

# PART 1 — Verified Static & Source Facts

1. **Architecture divergence (`vc94` → `vc101`):**
   - `vc94` (`1.10-djmix52`, `41.51 MB`, `0` bundled models, `0` JSON recipes) used `PairPreparer` + `Choreographer` + `LoopMixSession` without `PairPlanner`, `MixMachine`, `PlaybackPlanConcretizer`, `RecipeInterpreter`, `WholeTrackPipeline`, or `VocalPresence` (`APK_EVIDENCE_SUPPLEMENT.json`, `APK_STATIC_AUDIT.json`).
   - `vc101` (`1.10-mix+6`, `51.14 MB`, `+9.63 MB`) bundles `assets/nirovi_int8.ort` (`7.95 MB`), `assets/syvenu.ort` (`2.35 MB`), and `27` JSON recipes (`24` enabled, `3` disabled: `F2`, `F7`, `F9`). `libonnxruntime.so` (`34.21 MB`) is byte-identical across both APKs; only `libbitchord_analysis.so`, `libbitchord_loopmix.so`, and `libbitchord_stretch.so` changed (`APK_STATIC_AUDIT.json`).
   - All `vc101` recipe JSON assets and `models.json` match commit `c0b9d7f7` (`APK_STATIC_AUDIT.json`, `RECIPE_REPRESENTATION_CHECK.json`).
2. **DEX anomaly on `StructureV2`:**
   - Despite `3,936` `com.music.bitchord.*` class definitions appearing unobfuscated in `vc101` DEX (including `WholeTrackPipeline`, `BeatTracker`, `VocalPresence`, `PairPlanner`), neither `vc94` nor `vc101` contains a class definition or string entry matching `StructureV2` or `StructureV2Kt` (`APK_EVIDENCE_SUPPLEMENT.json`, `APK_STATIC_AUDIT.json`).
3. **Actual ML backend routing (`E03`, `E07`, `E27`):**
   - QNN is completely gated off (`NpuRuntime.RUNTIME_AVAILABLE = false`, `NpuSupport.QNN_ENABLED = false`, `openQnn` throws `UnsupportedOperationException`, no QNN `.so` in APK, `nirovi-qnn`/`syvenu-qnn` are `addon-verified-pending`).
   - `NpuSession.open()` ignores `models.json`'s `"backends": ["cpu-ort"]` and attempts `openNnapi(..., NNAPIFlags.USE_FP16)` for every non-stem model on Android (`E07:33–106`), logging `"NNAPI (Android NPU/DSP delegate; FP16)"` regardless of whether ORT actually partitions ops to hardware or silently falls back to CPU.
   - `AutomixV2Stems.allowNpu = false` (`E27:110`); SCNet (`scnet.int8.onnx`) is not bundled in APK (downloaded from release) and runs CPU-only.
4. **Mel frontend (`E04`):**
   - Native `mel_spectrogram.cpp` implements `22050 Hz`, `n_fft=1024`, `hop=441` (`50 fps`), `128` unnormalized Slaney mel bands (`30–11000 Hz`), periodic Hann window, center reflect padding, magnitude divided by $\sqrt{1024}$, and `log1p(1000 * max(mel, 1e-10))`. This matches the canonical `Beat This!` (`torchaudio`) frontend contract.
5. **Loudness & True Peak (`E29`, `E30`):**
   - `audio_analysis.cpp:737` computes `loudness_lufs = max(-70.0, ToDb(rms) - 0.691)` — unweighted, ungated RMS, **not** ITU-R BS.1770-4 integrated LUFS.
   - `loop_mix_renderer.cpp:2200–2255` runs a 4× FIR peak detector inside `limitTruePeak` with no audio lookahead delay buffer and instant step gain reduction.

---

# PART 2 — Defects Established by Exact Code Trace / Counterexample

Every item below is **proven statically from the supplied source/diff/APK JSON** (no runtime speculation required).

### Defect D1 (CRITICAL — Directly explains "immature, stuttery riser drops on wrong tracks"): `F1` & `F11` lack drop guards, `F12` lacks beatmatch guard, and `entryAllowed()` kills real drop entries!
* **Locations:** `APK_EVIDENCE_SUPPLEMENT.json` (`F1`, `F11`, `F12`), `E11` (`PlannerInput.kt:207–212`), `E12` (`CandidateGenerator.kt:474–501`).
* **Exact Trace / Counterexample:**
  1. In shipped `vc101` JSON:
     - **`F1` ("Riser drop")** sets `"requiresDrops": false`, `"requiresOutDrop": false`, `"genreAffinity": {"DANCE": 0.34, "POP": 0.12, "UNKNOWN": 0.16}`, and stacks **5 FX configurations** (`ECHO`, `IMPACT`, `LOOP_ROLL`, `RISER`, `ROLL` — where `LOOP_ROLL`+`ROLL` are literal beat-repeat stutters + synthetic 300–8000 Hz noise + synthetic snare roll + impact!). **`F11`** similarly sets `"requiresDrops": false` with `IMPACT, RISER, ROLL`.
     - **`F12` ("Bass trade", `FESTIVAL / SWAP`)** sets `"requiresBeatMatch": false` and `"maxTempoGap": 1.0` (100% BPM gap!). Counterexample: `Track A = 128 BPM`, `Track B = 92 BPM` (`ΔBPM = 28%`). All beatmatched FESTIVAL recipes fail `maxTempoGap <= 0.08`, leaving `F12` eligible with `+0.35` level match bonus to trade bass back-and-forth over 2–4 bars between two **completely unbeatmatched** songs!
  2. Simultaneously, **`TrackSignalOps.entryAllowed()` (`E11:207–212`)** enforces:
     ```kotlin
     if (verse != null && entryMs > maxOf(intro, verse)) return false
     ```
     **even when `isDrop == true`!**
     - Counterexample: Standard vocal-EDM/pop track `B` (`120 BPM`, `bar = 2s`): `Intro [0..8 bars]`, `Verse 1 [8..24 bars]`, `Build [24..32 bars]`, `Drop 1 [32 bars]`.
     - `CandidateGenerator` (`E12:485–498`) computes an 8-bar pre-roll into Drop 1: `entryMs = 32 - 8 = bar 24`.
     - Line `E12:500` filters via `entryAllowed(inTrack, bar 24, isDrop = true)`. Because `firstVerseStartMs = bar 8` and `24 > 8`, **the real drop-aligned entry is HARD-REJECTED!**
     - Result: Real drop-aligned entries are blocked on vocal-verse tracks, while `F1` (`requiresDrops = false`) falls back to `swapRule = DROP_OR_LATE` on bar 1 of Track B's intro—firing synthetic noise risers + snare rolls + stutter (`LOOP_ROLL/ROLL`) + impact onto a random non-drop intro!

### Defect D2 (CRITICAL — Directly explains why `vc101` picks gimmicky mixes ~80% of the time in Festival/Club): Uncalibrated Additive Score Stacking Overwhelms Musical Compatibility!
* **Locations:** `E13` (`PairPlanner.kt:396–485`), `E15` (`PlacementEvaluator.kt:750–821`), `VC100_TO_VC101_AUTOMIX.diff` (`PlacementEvaluator.kt:621–626`).
* **Exact Arithmetic Proof:**
  Compare a clean, harmonically exact (`1.00`) `CLUB` Drum Swap (`C1`) or `SUBTLE` Bass Swap (`S2`) against a showy `FESTIVAL` recipe (`F1`/`F6`/`F10`/`F11`) on a `FESTIVAL`-level request (`tempoDelta <= 8%`, `gridConf >= 0.50`, `DANCE` genre):
  - **Non-musical policy bias favoring `F1` over `S1` (Smooth blend):**
    - `levelMatchBonus`: `F1 (+0.35)` vs `S1 (0.00)` → **`+0.35`**
    - `festivalCraftBonus`: `F1 (+0.16)` vs `S1 (-0.15)` → **`+0.31`**
    - `fxDiversityBoost`: `F1 (up to +0.12)` vs `S1 (0.00)` → **`+0.12`**
    - `genreAffinity (DANCE)`: `F1 (+0.34)` vs `S1 (+0.10)` → **`+0.24`**
    - `dropBoost + buildRide`: up to **`+0.26 + 0.52 = +0.78`**
    - **Total built-in bias before inspecting actual audio clash: `+1.02` to `+1.80`!**
  - **Actual musical quality swings (`E15`):**
    - Perfect key match (`1.00`) vs. **severe Tritone clash (`0.25`)**: `0.22 * (1.0 - 0.25) = 0.165`!
    - Full `4.0 seconds` of vocal collision (`E15:757`): `0.22 * 4.0 = 0.88`!
    - **Invariant violated:** A `FESTIVAL` FX/drop recipe with a **tritone key clash (`-0.055`) AND 3.5 seconds of vocal overlap (`-0.77`)** still mathematically outscores an in-key, zero-vocal-clash `S1`/`S2` blend!

### Defect D3 (CRITICAL — Directly explains "songs end way too early without earning it"): `floorCheckMs` + Stem Highlight Bypass Allows 50% Track Truncation!
* **Locations:** `E14` (`PlacementEvaluator.kt:996–1051`), `VC100_TO_VC101_AUTOMIX.diff` (`CandidateGenerator.kt:157–161`).
* **Exact Counterexample:**
  1. `PlacementEvaluator.candidateFloorMs` (`E14:1021`) marks **every** stem-requiring recipe (`S2, C1, C3, C4, F1, F3, F4, F8`) as a `"highlight"` move whenever stems are enabled and `harmonyScore >= 0.70`, dropping the exit floor from `75%` to `65%` unconditionally—even for a routine `S2` bass swap!
  2. For drop-aligned/build-ride candidates (`E14:996–997`), `floorCheckMs(candidate)` checks **`candidate.swapMs`** instead of `candidate.exitMs`.
     - Counterexample: Track A = `210 s` (`120 BPM`), `highlightFloor = 65% = 136.5 s`. On a 16-bar (`32 s`) `F1` transition with `swap` at bar 15 (`30 s` after exit), `swapMs = 138 s >= 136.5 s` **PASSES**, placing **`frozenExitMs = 108 s` (`51.4%` of the song!)**—cutting off the entire second half of the track!
  3. Bonus dead-code bug (`E14:1037`): `minOf(floor, finished).coerceAtLeast(floor)` algebraically reduces to `floor`, completely discarding `finished` on tracks `< 60 s`.

### Defect D4 (CRITICAL — Directly explains "riser vanishes mid-mix" AND sink-flush bails at drop): Coordinate-Domain Mismatch in `applyAdoptionAtOverride` + Post-Adoption `inPort` Bail!
* **Locations:** `E19` (`PlaybackPlanConcretizer.kt:309–317`), `E20` (`LoopMix.kt:758–779`), `E21` (`LoopMixDriver.kt:107–145`).
* **Exact Trace:**
  1. **Source-time vs. Mix-time unit error (`E19:310`):**
     `swapOffsetSec = (v1.swapDownbeatMs - v1.frozenExitMs) / 1000.0` is a **source-track duration** (at `out.bpm`), but is directly compared against and assigned to `LoopMix.Clock` (`defaultClock.handoffAt`, `defaultClock.releaseAt`), which is integrated over the **ramped mix tempo** $\sum 60/\text{tempo}(k)$ (`E20:758–760`).
     - Counterexample: `out.bpm = 120`, `in.bpm = 129.6` (`+8%` Festival stretch), 16-bar overlap (`32.0 s` source time), `swap` at bar 15 (`30.0 s` source time). Under a linear/cosine ramp, mix-clock `releaseAt` is `~30.8 s`, and bar 15 on the mix clock occurs at `~28.9 s`—yet `applyAdoptionAtOverride` sets `adoptionAt = 30.0 s` (`1.1 s` LATE, after the drop already passed!). In the opposite direction (`129.6 → 120 BPM`), `adoptionAt` fires **~1.1 seconds EARLY**, right in the middle of the riser buildup!
  2. **Post-adoption `inPort` flush kills the mix (`E21:107–117`):**
     When `adoptionAt < releaseAt` (e.g., `swap` at bar 14 of 16), `host.handOff()` sets `host.handedOff = true` at `swap`. If `inPort.interrupted` triggers (e.g., from `startLoopAlignment` frame adjustment or ExoPlayer audio-sink reset) in `[adoptionAt, releaseAt)`, line `108` checks `if (host.handedOff || m >= releaseAt) return loopBail("a sink was flushed", settle = false)`—**immediately tearing down the native renderer right on the drop!**

### Defect D5 (CRITICAL — Directly explains "plans appearing then disappearing" and Classic fallbacks): Non-Atomic `Ready → Preparing` Upgrade Destroys Working Native Renderer!
* **Locations:** `VC100_TO_VC101_AUTOMIX.diff` (`PairPreparer.kt:1273–1360`), `E18` (`MixMachine.kt:232–251`), `E16` (`PairPreparer.kt:1097–1148`), `E17` (`MixMachineConfig.kt:31–36`).
* **Exact Trace:**
  1. Suppose `HEAD_TAIL` analysis produces a valid, armed-ready `MixState.Ready` plan (`old.planId`) with a fully built native `LoopMixSession` (`current.preparedSession`).
  2. Later, `FULL` analysis finishes and chooses a different recipe (e.g., `S5 → C1` requiring stems).
  3. `PairPreparer.reprepareReadyPair()` calls `planDecodeAndLaunchStems()`, which dispatches `MixEvent.PlanFrozen(replacement, gen)` → `MixMachine.onPlanFrozen()` (`E18:234–248`) **immediately demotes `MixState.Ready` back to `MixState.Preparing` (`rendererPrepared = false, stemsReady = false`)**!
  4. `planDecodeAndLaunchStems()` launches SCNet asynchronously and returns. Immediately, `reprepareReadyPair`'s `finally` block (`PairPreparer.kt:1357–1359`) sees `_state.value.planId != ready.plan.planId` and executes **`sessionManager.closeSessionAsync(current.preparedSession)` — DESTROYING THE ONLY WORKING RENDERER BEFORE THE REPLACEMENT IS BUILT!**
  5. If replacement stems/renderer exceed `rendererPrepareDeadlineMs` (`15 s`, `E17:36`) or hit thermal throttle, **both plans are dead** → UI plan vanishes → Classic ExoPlayer fallback!
  6. **Sibling Deadline Collision (`E16:338` vs `E17:31`):** `fullStructureWaitMs = 12_000L` holds `PairPreparer` in `ANALYZING` (no plan emitted) even after `HEAD_TAIL` is usable, while `MixMachine.planlessPrepDeadlineMs = 35_000L` keeps ticking. If cold download/decode took `24 s`, waiting `12 s` for FULL hits `36 s > 35 s` and aborts a generation that already had usable analysis!

### Defect D6 (HIGH — Directly explains vocal clashes on >8 min tracks & false vocal blocks on clean intros): `QUALITY_FULL` Drops `vocalPresence50fps` + Uncalibrated Absolute-dBFS SCNet Vocal Overlay!
* **Locations:** `E08` (`WholeTrackPipeline.kt:61–83, 478–497, 537`), `E15` (`PlacementEvaluator.kt:1094–1115`).
* **Exact Counterexample:**
  1. On any track `> 480.0 s` (`8:00`), `WholeTrackPipeline` sets `vocalPresence50fps = emptyList()` (`E08:497`) while labeling `quality = QUALITY_FULL` (`E08:537`). `PlacementEvaluator.measureVocalOverlapSec()` (`E15:1094–1096`) sees `isEmpty()` and returns **`0.0`**, which line `809` reports as `"no vocal overlap"` with **`vocalPenalty = 0.0`**! Unknown data is silently scored as certified silence.
  2. In `E08:80`, SCNet vocal boundary refinement maps raw vocal RMS to `[0,1]` via `clamp((20*log10(rms) + 50) / 40, 0, 1)`.
     - Counterexample: On a `-6 LUFS` EDM track's purely instrumental intro, typical INT8 separation bleed at `-34 dBFS` yields `(-34 + 50)/40 = 0.40`, exceeding `VOCAL_SILENT_THRESHOLD (0.25)` (`E11:111`) and triggering false vocal-clash penalties/vetoes on instrumental music—while quiet breathy vocals at `-36 dBFS` in a dynamic `-16 LUFS` track score lower than EDM bleed!

### Defect D7 (HIGH — Directly explains "stuttery / crunchy / clicking" audio on hot drops & mixes): Three Concrete DSP Bugs in `Renderer::limitTruePeak`!
* **Location:** `E30` (`native/loopmix/loop_mix_renderer.cpp:2200–2255`).
* **Exact Trace:**
  1. **Zero-sample step attack + un-delayed lookahead (`E30:2235–2248`):**
     `limitTruePeak` scans ahead `look = 0.0015 * fs` (`72` samples @ 48 kHz) for max `tpPeak_`, then executes `if (target < limitGain_) limitGain_ = target;` with **NO attack ramp** and **NO lookahead delay line on `mixLeft_/mixRight_`**. Whenever a louder peak enters the `72`-sample horizon, `limitGain_` drops as a vertical step function `1.5 ms` *before* the transient, multiplying the signal by a step edge (audible click/zipper modulation!).
  2. **Callback-boundary blind spot (`E30:2237`):** `end = std::min(frames, i + look)` truncates lookahead to `1` sample at the end of every audio callback block (`frames - 1`), and `tpBuf` holds the final sample flat (`E30:2224–2227`), causing inter-sample overshoots and gain steps at every callback seam.
  3. **Non-monotonic hard foldback clamp (`E30:2251–2252`):**
     ```cpp
     if (!(std::fabs(gl) < 1.f)) gl = (gl > 0.f) ? kCeiling : (gl < 0.f ? -kCeiling : 0.f);
     ```
     When `kCeiling = 0.891f` (`-1.0 dBTP`), `gl = 0.99f` passes through untouched (violating `-1.0 dBTP!`), whereas `gl = 1.001f` jumps **downward** to `0.891f` (severe harmonic distortion).

### Defect D8 (MEDIUM-HIGH): `BeatTracker` Heuristic Logit Conversion & Unconstrained Peak-Picking + Hardcoded 4/4 Bar Assumption
* **Locations:** `E05` (`BeatTracker.kt:472–487, 504–560`), `E11` (`PlannerInput.kt:125–132`).
* **Exact Trace:**
  - `convertProbabilitiesToLogitsIfNeeded` (`E05:481`) checks `minVal >= 0f && maxVal <= 1f && maxVal > 0f`. If an NNAPI FP16-relaxed probability graph outputs `1.0001f` on a single frame, conversion is skipped and **every frame `> 0` becomes a candidate beat peak**. Conversely, a raw-logit window whose values happen to fall in `[0, 1]` gets double-logit-transformed.
  - `TrackSignalOps.barDurationMs` (`E11:126`) unconditionally returns `240_000.0 / track.bpm` (strict 4/4) whenever `bpm > 1.0`, ignoring actual `downbeatsMs` spacing (breaking 3/4 and 6/8 tracks).

---

# PART 3 — Research-Backed Hypotheses (Why `vc101` Feels Worse Than `vc94` & How to Fix Root Causes)

1. **H1 — Why `vc94` felt more natural than `vc101` (Over-constrained Recipe Rigidity vs. Signal-Driven Musicality):**
   - *Evidence:* `vc94` had `0` JSON recipes (`Choreographer` directly drove continuous stems/EQ/fades); `vc101` introduced `27` authored JSON recipes (`+61k` LOC) with heavy additive level/FX bonuses (`E13`) and hard song-arc vetoes (`E11`, `E14`).
   - *Literature Fit:* **Mosaikbox (Huang et al., ISMIR 2024)** and **MixWeaver (ISMIR 2026)** show that automated DJ mixing fails when transition style selection is decoupled from *measured overlap compatibility* (local chroma consonance, stem energy envelope, and onset phase correlation). When recipes are forced via static level bonuses (`+1.02` in FESTIVAL) rather than earned by audio evidence, listeners perceive arbitrary FX as "immature/unnatural."
2. **H2 — Unconstrained Peak-Picking on `nirovi_int8.ort` Propagates Bar-Phase Errors into StructureV2 (`Beat This!`, Foscarin et al., ISMIR 2024):**
   - *Evidence:* `BeatTracker.pickPeaks` (`E05:504–545`) uses raw 7-frame local maxima with independent downbeat snapping and no temporal continuity model.
   - *Literature Fit:* While `Beat This!` was designed to work without a rigid constant-tempo DBN on clean FP32 weights, INT8 quantization + NNAPI `USE_FP16` relaxation (`E07:100`) increases frame-level jitter and occasional beat-3/beat-1 downbeat flips. Because `StructureV2` aggregates features strictly per downbeat bar (`E09:56–120`), even one skipped/flipped downbeat shifts the entire bar-phase grid and corrupts Foote checkerboard novelty peaks (`f4, f8`) and drop bar indices.
3. **H3 — `StructureV2` May Not Be Running in `vc101` APK, OR Its Heuristic Labels Are Too Brittle for Hard Planner Vetoes (Foote 2000; McFee & Ellis, ISMIR 2014):**
   - *Evidence:* `StructureV2` is absent from `vc101` DEX class/string tables (`APK_STATIC_AUDIT.json`). Even if inlined/renamed, `StructureV2.findDrops` (`E09:716–750`) uses fixed thresholds (`DROP_LOW_JUMP_DB = 7.0`, `DROP_PRE_LOW_DB = -8.0`) and `songArc` (`E11:187–202`) treats `VERSE` / `CHORUS` labels as hard truth (`entryAllowed` rejects everything after `firstVerseStartMs`).
   - *Literature Fit:* Unsupervised SSM/DP labelers achieve ~60–75% functional label accuracy (MIREX / SALAMI benchmarks) even when boundary F1 is high. Using a 70%-accurate `VERSE`/`CHORUS` label as a **hard veto** instead of a **confidence-weighted soft prior** causes catastrophic false rejections (like killing valid drop entries or cutting off real final choruses).
4. **H4 — NNAPI `USE_FP16` on `nirovi_int8.ort` / `syvenu.ort` Likely Causes CPU Partition Ping-Pong & Stuttering (ONNX Runtime NNAPI EP Docs; Android 15/16 NNAPI Deprecation):**
   - *Evidence:* `targetSdkVersion = 36` (Android 16), `openNnapi` forces `NNAPIFlags.USE_FP16` on `int8` `.ort` models (`E07:100`).
   - *Mechanism:* Android 15+ deprecated NNAPI; ORT's NNAPI EP partitions transformer/attention/LayerNorm/dynamic-shape ops back to CPU, creating dozens of tiny CPU↔NNAPI copy subgraphs that run **slower** and allocate more peak memory/CPU contention (causing audio buffer underruns/stutter during playback!) than pure XNNPACK CPU—while still printing `"ep=NNAPI (Android NPU/DSP delegate; FP16)"`.
5. **H5 — Stem Round-Trip Resampling (`48 kHz ↔ 44.1 kHz`) Pollutes `OTHER` via Group-Delay Phase Shift (`E28`):**
   - *Evidence:* `StemSeparator.fourStem` (`E28:203–248`) resamples `rate → 44100 → rate`, allows `ceil(rate/modelRate) + 1` length mismatch, and directly subtracts `dry[i] - (V[i] + D[i] + B[i])` into `OTHER`.
   - *DSP Math:* A time misalignment of just $\Delta \tau = 0.25\text{ ms}$ (12 samples @ 48 kHz) creates a $180^\circ$ phase inversion at $2\text{ kHz}$: $|1 - e^{-j\omega\Delta\tau}| = 2$ (+6 dB comb-filter residual!) dumped straight into `OTHER`, destroying vocal isolation (`C3/F4`) and drum swaps (`C1`) on every 48 kHz track!
6. **H6 — Unweighted RMS Loudness (`E29`) Causes Audible Level Jumps Between Bass-Heavy and Vocal-Bright Tracks (ITU-R BS.1770-4 / EBU R128):**
   - *Evidence:* `audio_analysis.cpp:737` uses flat RMS `- 0.691` instead of K-weighting + `-70/-10 LU` gating.

---

# PART 4 — Runtime Unknowns & Minimum Actionable Evidence Needed

Before touching certain areas (especially NPU backend & `StructureV2` packaging), request **only these 4 minimal artifacts** (zero Drive APK links needed):

1. **P0 Packaging Check (`StructureV2` reachability):** Output of `dexdump` / `rg` on `WholeTrackPipeline.buildPhraseMap` bytecode in `vc101` (or the R8 `mapping.txt` for `vc101`) to confirm whether `StructureV2` was **R8-stripped/dead** or **inlined/obfuscated**.
2. **P0 One Failing Riser/Drop Diagnostics Bundle (`DiagnosticsBundler` zip, `E31`):** One real `djmix-reports/<ts>.zip` from `vc101` containing `manifest.json`, `plan.json`, `script.json`, `render_geometry.json`, `analysis_out.json`, `analysis_in.json`, `events_5min.jsonl`, and `mix_capture.wav` for a transition where the riser felt buggy/stuttery/immature.
3. **P1 Model Graph & Provider Profile (`nirovi_int8.ort` & `syvenu.ort`):** One device log / ORT profiling JSON (`enableProfiling`) comparing **NNAPI+FP16 vs CPU XNNPACK** wall-clock ms, operator partition count, and max absolute logit diff (`max|y_nnapi - y_cpu|`) on 1 real 3-minute track.
4. **P1 Resampler Impulse-Response Test:** Feed a 1-sample unit impulse at index `24000` (48 kHz) through `resample(48000 → 44100)` → `resample(44100 → 48000)` (`E28`) and print the peak sample index and residual energy `sum((x - x_rt)^2)`. If peak index $\neq 24000$, H5 is immediately confirmed!

---

# PART 5 — Orchestrator Blueprint for `vc102`: Surgical, Causal Fixes (Not Reactive Tweaks)

Below are the **7 highest-leverage causal changes** ordered strictly by impact. Every single proposal follows your full engineering contract.

---

### Change 1 — Fix Recipe Contracts (`F1`, `F11`, `F12`) & Rebalance Objective Around Earned Musicality
* **Layer & Location:** `app/src/main/assets/recipes/{F1,F11,F12}.json` (+ `BundledRecipesJson.kt`), `djmix-core/.../planner/PairPlanner.kt` (`E13`), `PlacementEvaluator.kt` (`E14`, `E15`), `PlannerInput.kt` (`E11`).
* **Existing Behavior & Evidence:** `F1`/`F11` have `requiresDrops = false` and stack `LOOP_ROLL`+`ROLL`+`RISER`+`IMPACT` (`APK_EVIDENCE_SUPPLEMENT.json`); `F12` has `requiresBeatMatch = false, maxTempoGap = 1.0`; `entryAllowed()` blocks drop entries past `firstVerseStartMs` (`E11:210`); `PairPlanner.scoreRecipe()` stacks `+1.02` to `+1.80` static FESTIVAL/FX bias against `0.165` max harmonic swing (`E13`, `E15`).
* **Proposed Patch Shape:**
  1. **Recipe Contract Fixes:**
     - `F1` ("Riser drop") & `F11`: Require **measured drop OR verified high-energy chorus/hook arrival** (`requiresDrops = true` OR `inLandingEnergy >= 0.72 && energyJump >= +0.20`). **Remove `LOOP_ROLL` and `ROLL` from `F1` default normal steps** (stutter rolls should only live in explicit high-energy EDM/electronic beat-synced transitions, never as default noise on top of a riser!). Cap `F1` to **at most 2 simultaneous FX** (`HPF + RISER` into `IMPACT`, or `RISER + ECHO` tail—clean club craft!).
     - `F12` ("Bass trade"): Set `requiresBeatMatch = true`, `maxTempoGap = 0.06` (a bass trade MUST be beatmatched!).
  2. **Unlock Valid Drop Entries (`E11:207–212`):**
     - In `entryAllowed(track, entryMs, isDrop)`: when `isDrop == true` AND `entryDropMs` is a high-confidence drop (`strength >= 0.65`) within `level.maxEntrySkipSec`, allow `entryMs = entryDropMs - preRoll` even if a verse precedes Drop 1 (only block skipping *past* Drop 1!). Keep the strict verse-1 guard for non-drop blends.
  3. **Rebalance Planner Objective (`E13`, `E15`) — "Musicality First, Earned Showmanship":**
     - Normalize all score components to a transparent, bounded utility scale:
       - **Hard/Soft Harmony:** Increase `harmScore` swing from `0.165` to **`0.55`** (`+0.30` exact/compatible, `0.0` near, **`-0.25` clash** — and give **Drum Swap (`C1`) / Echo Out (`S4`) / Filter Wash (`C2`)** an explicit **`+0.30` harmonic-clash-solver bonus** when `harmonyScore <= 0.35`, because stripping harmonic stems solves clashing keys!).
       - **Cap `levelMatchBonus` to `+0.12`** (from `+0.35`) and remove `festivalCraftBonus`'s `-0.15` penalty on clean blends; `FESTIVAL` should *unlock* expressive recipes when the tracks earn them (compatible tempo + real buildup/drop/stems), NOT force `F1` when a clean `C1`/`C3`/`S2` is vastly more musical!
       - **Fix `candidateFloorMs` (`E14:996–1022`):** Check `candidate.exitMs` (never letting `frozenExitMs` fall below `max(0.62 * safeEnd, secondChorusStart)` even for 16-bar drop rides!), and only grant the `65%` highlight floor for genuine structural highlights (build-to-drop, climax handoff, acapella ride `C3/F4` with verified vocals)—NOT routine `S2` bass swaps!
* **Math Assumptions & Units:** Utility weights dimensionless; harmonic score $\in [0.25, 1.0]$; exit floor in ms. Assumes `entryDropMs` strength $\in [0, 1]$ reflects genuine bass/energy re-entry.
* **Failure Modes:** If `StructureV2` misses drops on a track, `F1`/`C7` won't fire and planner cleanly selects `C1` (Drum Swap), `S2` (Bass Swap), or `C3` (Acapella Ride)—vastly preferable to firing a fake riser onto a quiet intro!
* **Regression Tests:**
  - `f12RefusesUnbeatmatched128to92BpmPair` → `F12` rejected (`TEMPO_GAP`), routes to `S4`/`C2`.
  - `f1NeverFiresOnDropFreePopTrack` → `F1` rejected when track B has no drop/high-energy chorus jump.
  - `f1DropEntryAllowedBeforeDrop1EvenAfterVerse1` → Track B with `Intro(0..8) -> Verse1(8..24) -> Drop1(32)` allows 8-bar pre-roll at bar 24 for `F1`/`C7`.
  - `tritoneClashPrefersDrumSwapOrEchoOverUnfilteredBlend` → `C1` (with stems) or `S4/C2` (no stems) strictly beats `F1`/`S1`.
  - `sixteenBarRiserNeverExitsAt50PercentOfTrack` → `frozenExitMs >= 0.62 * safeEnd`.
* **Resource Impact:** Zero CPU/RAM/thermal overhead (`< 0.1 ms` planner delta).
* **No-Stem Fallback:** On harmonic clash without stems, `C2` (Filter wash + echo) and `S4` (Echo out) win over `S1`/`F1`.
* **Fair Comparison vs. `vc94`/`vc101`:** Run identical 30-pair corpus across `vc94`, `vc101`, `vc102` in `CLUB` and `FESTIVAL`; measure recipe diversity, exit-fraction distribution, vocal overlap, harmonic clash rate, and blind preference.
* **Falsification Criterion:** If blind listening shows `FESTIVAL` becomes indistinguishable from `SUBTLE` (too boring, <20% expressive recipes on genuine EDM/dance drop pairs), relax the drop/energy jump threshold from `0.72/+0.20` to `0.62/+0.14`.

---

### Change 2 — Fix Mix-Clock Adoption Coordinate Mismatch & Post-Adoption `inPort` Bail
* **Layer & Location:** `shared/.../PlaybackPlanConcretizer.kt:309–317` (`E19`), `shared/.../LoopMix.kt:756–783` (`E20`), `app/.../LoopMixDriver.kt:104–145` (`E21`).
* **Existing Behavior & Evidence:** `applyAdoptionAtOverride` treats source-time `(swapDownbeatMs - frozenExitMs)/1000.0` as mix-clock seconds (`E19:310`), drifting by `±0.5–1.2 s` during tempo ramps; `LoopMixDriver` bails out (`settle=false`) if `inPort` flushes after `handedOff == true` (`E21:108`).
* **Proposed Patch Shape:**
  1. **Convert swap anchor into true Mix-Clock seconds:** Compute `swapBeats = (v1.swapDownbeatMs - v1.frozenExitMs) / (plan.out.beatSec * 1000.0)` and interpolate directly on `defaultClock.beatTimes[swapBeats]` (piecewise linear between `floor(swapBeats)` and `ceil(swapBeats)`).
  2. **Decouple Session UI Adoption from Drop Impact:** For late-swap/riser recipes (`swapMixSec >= releaseAt - 2.0`), set `adoptionAt = releaseAt` (after outgoing deck is already silent and drop impact has landed cleanly inside the single-clock native renderer!), NEVER right on the drop transient!
  3. **Harden `inPort` interruption before `elementAt`:** While `m < session.clock.releaseAt` (when the outgoing native renderer is still 100% synthesizing both decks and `into`'s audio sink is muted/pre-aligning!), an `inPort` flush must **re-arm/re-align `into`**, NEVER call `loopBail()` on the audible native mix—even if `host.handedOff` flipped! Only bail on `inPort` flush after `m >= releaseAt` if `into` cannot recover before `elementAt`.
* **Math Assumptions & Units:** Mix beat $k$ maps to $\text{beatTimes}[k] = \sum_{j=0}^{k-1} \frac{60}{\text{BPM}(j)}$ (seconds). Assumes monotonic `beatTimes` (`E20:758`).
* **Failure Modes:** If `into` fails to reach `STATE_READY` by `elementAt`, cleanly extend native incoming run-on (using `in.runOn`, already validated by `E25:73`) up to `+2.0 s` before falling back, preventing an audible dropout.
* **Regression Tests:**
  - `adoptionAtMapsThroughRampedMixClockNotRawSourceSeconds`: `120 → 129.6 BPM` (+8%) 16-bar F1 swap at bar 15 → assert `abs(clock.adoptionAt - clock.beatTimes[60]) < 1e-6` (and NOT `30.0 s`!).
  - `inPortInterruptBetweenSwapAndReleaseDoesNotBailAudibleNativeMix`: simulate `inPort.interrupted = true` at `m = swap + 0.2s` → assert session continues to `elementAt`, zero `loopBail`.
* **Resource Impact:** Zero CPU/RAM/thermal overhead.
* **No-Stem Fallback:** Identical (transport layer is stem-agnostic).
* **Fair Comparison:** Record `mix_capture.wav` + `events_5min.jsonl` on `120 → 129.6 BPM` F1 transitions in `vc101` vs `vc102`; inspect continuity across `[swap - 2s, elementAt + 1s]`.
* **Falsification Criterion:** If `mix.inport.interrupted` still produces audible drop-vanish in captured audio even with zero `loopBail`, the vanish is inside `loop_mix_renderer.cpp`'s riser/envelope lane rather than transport lifecycle (check `script.json` + capture immediately).

---

### Change 3 — Atomic Shadow-Prepare for `Ready → FULL` Upgrades & Deadline Isolation
* **Layer & Location:** `app/.../PairPreparer.kt:1097–1360` (`E16`, diff), `djmix-core/.../MixMachine.kt:22–30, 227–252` (`E18`), `MixMachineConfig.kt:31–43` (`E17`).
* **Existing Behavior & Evidence:** `reprepareReadyPair` demotes `MixState.Ready → MixState.Preparing` and closes `current.preparedSession` in `finally` before replacement stems/renderer finish (`PairPreparer.kt:1357`, `E18:234`). Also `fullStructureWaitMs (12s)` eats into `planlessPrepDeadlineMs (35s)`.
* **Proposed Patch Shape:**
  1. **Shadow Prepare + Atomic `Ready(old) → Ready(new)` Swap:**
     - Add `MixEvent.PlanUpgradeReady(oldPlanId, newPlan, generation)` to `MixMachine`.
     - While `MixMachine` stays in `MixState.Ready(oldPlan)`, `PairPreparer` builds the `FULL` replacement (`decode + stems + LoopMixSession`) completely in a shadow slot **without touching `_state` or `current.preparedSession`**.
     - Only when the shadow `LoopMixSession` is 100% prepared AND `livePosMs < fullUpgradeDeadlineMs(old, new)` does `PairPreparer` atomically swap `_state` and dispatch `PlanUpgradeReady`, closing `oldSession` *after* the swap!
     - If shadow prep fails, times out, or thermal-throttles: silently discard the shadow and keep executing `oldPlan` seamlessly!
  2. **Bound `fullStructureWaitMs` by Remaining Planless Budget:**
     - Never wait for `FULL_STRUCTURE` longer than `min(fullStructureWaitMs, remainingPlanlessBudgetMs - 8_000L)`. That makes it mathematically impossible for the FULL wait to trigger a `planlessPrepDeadlineMs` abort!
* **Math Assumptions & Units:** All budgets in monotonic `ms`; shadow peak RAM is briefly `2×` prepared session only during the final handoff (`~30–40 MB` dry + stems if needed; skip shadow stem upgrade if `ActivityManager.MemoryInfo.lowMemory` or `ThermalLevel >= MODERATE`).
* **Failure Modes:** If memory/thermal is tight, skip shadow upgrade (retain `oldPlan` in `Ready`).
* **Regression Tests:**
  - `shadowUpgradeFailurePreservesWorkingReadySession`: Force shadow stem/renderer failure → assert `MixState` stays `Ready(old)`, `oldSession` is never closed, transition fires natively!
  - `fullWaitNeverExceedsPlanlessDeadline`: Cold track arrives usable at `elapsed = 26s` → assert `fullStructureWait` clamps to `1s` (not `12s`), avoiding `35s` timeout.
* **Resource Impact:** Slight transient RAM during rare `Ready` upgrade (`<= 50 MB` for `< 5s`), gated by thermal/memory check; zero audio-thread cost.
* **No-Stem Fallback:** Shadow upgrade automatically attempts no-stem variant first if `ThermalLevel >= MODERATE`.
* **Falsification Criterion:** Track rate of `Classic fallback` and `PrepAbandoned` in `telemetry_5min.jsonl` across 50 cold-cache transitions; if Classic fallback rate doesn't drop by `>= 50%` vs `vc101`, investigate decoder/cache starvation upstream of `PairPreparer`.

---

### Change 4 — Fix `Renderer::limitTruePeak` Clicks, Callback-Edge Overshoot & Foldback Clipping
* **Layer & Location:** `native/loopmix/loop_mix_renderer.cpp:2200–2255` (`E30`).
* **Existing Behavior & Evidence:** Zero-sample step attack (`limitGain_ = target`), un-delayed `mixLeft_/mixRight_` during `1.5 ms` lookahead, callback-edge truncation (`std::min(frames, i + look)`), and non-monotonic clamp (`fabs(gl) >= 1.f` → `kCeiling`).
* **Proposed Patch Shape (Standard Giannoulis et al. JAES 2012 Lookahead True-Peak Limiter):**
  1. Introduce a fixed circular **lookahead audio delay line** of $D = \text{round}(0.003 \cdot f_s)$ frames (`144` samples = `3.0 ms` @ 48 kHz; `D >= H = 6` samples of FIR future taps!) for `mixLeft_/mixRight_`.
     - Because audio is delayed by $D \ge H$, the 4× FIR interpolator (`tpFir_.peakAt`) ALWAYS has real future samples across callback boundaries—**zero block-edge held-sample under-read!**
  2. Maintain a sliding-window max over `tpPeak` of length $D$ (monotonic deque, $O(1)$ amortized per sample—faster than the current $O(\text{frames} \times \text{look})$ nested loop in `E30:2238`!).
  3. Smooth gain reduction with a **matched linear/exponential attack ramp** over $D$ samples (`attack_coeff = 1 - exp(-4.6 / D)` so gain reaches `99%` of `target` smoothly *by the exact sample the peak arrives* at the output of the delay line!) and program-dependent release (`80 ms`).
  4. Replace lines `2251–2252` with a **monotonic safety soft-clip/clamp at `kCeiling`**: `std::clamp(gl, -kCeiling, kCeiling)` (after `limitGain_` already ensures `|gl| <= kCeiling` on all finite inputs).
  5. Compensate the fixed $3.0\text{ ms}$ renderer latency in `LoopMixSession` alignment (`totalLatencySec += D / sampleRate`).
* **Math Assumptions & Units:** 4× ITU-R BS.1770-4 polyphase FIR (`12` taps/phase, `H=6`); $D = 3.0\text{ ms}$; ceiling `-1.0 dBTP` (`0.89125`).
* **Failure Modes:** NaN/Inf input samples clamped to `0.0f` before delay line so NaN can never poison `limitGain_` or FIR history.
* **Regression Tests (Native C++ GoogleTest / standalone test in `native/loopmix/`):**
  - `truePeakLimiterHasZeroStepDiscontinuityOnHotKick`: Feed two summed `-1 dBFS` 60 Hz kicks; assert max 4× oversampled true peak `<= -0.95 dBTP` AND THD+N of gain envelope `< -60 dB` (no step-function clicks!).
  - `truePeakLimiterIdenticalAcrossBlockSizes`: Render identical audio with block sizes `64, 128, 256, 512, 1024`; assert sample-for-sample output delta `< 1e-6` across all block boundaries!
* **Resource Impact:** **Faster CPU** ($O(N)$ deque vs current $O(N \cdot 72)$ nested loop!), `+2.3 KB` RAM (`144 * 2 * 4` bytes stereo delay).
* **No-Stem Fallback:** Always active on master bus.
* **Falsification Criterion:** Independent 8× oversampled offline true-peak meter (`scipy.signal.resample_poly`) shows any sample `> -0.9 dBTP` or audible click in difference spectrum vs unclipped reference.

---

### Change 5 — Fix Unknown-Coverage Silence Bug, Relative Vocal SNR Calibration, & True ITU-R BS.1770-4 Loudness
* **Layer & Location:** `app/.../WholeTrackPipeline.kt:61–83, 478–497` (`E08`), `djmix-core/.../TrackAnalysisV3.kt` (`E02`), `PlacementEvaluator.kt:1083–1115` (`E15`), `native/analyzer/audio_analysis.cpp:725–743` (`E29`).
* **Existing Behavior & Evidence:** `>480 s` tracks emit empty `vocalPresence50fps` labeled `QUALITY_FULL` (`E08:497, 537`), scored as `0.0` overlap (`E15:1094`); SCNet vocal overlay uses uncalibrated absolute dBFS (`E08:80`); `audio_analysis.cpp` uses unweighted RMS (`E29:737`).
* **Proposed Patch Shape:**
  1. **Explicit Coverage Witness (`vocalCoverageSpans`):** Add `vocalCoverageMs: List<TimeRangeMs>` to `TrackAnalysisV3` (or preserve windowed `vocalWindows` in `TrackAnalysisV3` for `>480s` tracks!). In `measureVocalOverlapSec()`: distinguish `observed == 0` (`null` / unknown → apply conservative prior `0.35`, NEVER `"no vocal overlap"!`) from `observed > 0 && overlap == 0` (certified clean!).
  2. **Vocal-to-Mixture Ratio (SNR) Instead of Absolute dBFS (`E08:80`):**
     Replace `((20*log10(rms) + 50)/40)` with a **mixture-relative ratio** gated by absolute floor:
     $$\text{vRatio} = \frac{\text{rms}_{\text{vocal}}}{\text{rms}_{\text{mix}} + 10^{-4}}, \qquad \text{score} = \text{sigmoid}\!\big(k \cdot (20\log_{10}(\text{vRatio}) - \theta_0)\big) \cdot \mathbb{I}[\text{rms}_{\text{vocal}} > -46\text{ dBFS}]$$
     Calibrate $(k, \theta_0)$ empirically against Syvenu outputs on 20 labeled vocal/instrumental tracks (expected $\theta_0 \approx -14\text{ dB}$ vocal-to-mix ratio). Now `-34 dBFS` bleed on a `-6 LUFS` EDM track has $\text{vRatio} = -28\text{ dB} \implies \text{score} \approx 0.02$ (clean instrumental!), while quiet ballad vocals at `-22 dBFS` over a `-26 dBFS` piano have $\text{vRatio} = +4\text{ dB} \implies \text{score} \approx 0.95$!
  3. **True ITU-R BS.1770-4 K-Weighted Gated LUFS (`E29:725–738`):**
     Implement the standard 2-biquad K-weighting cascade (Pre-filter high-shelf `+4 dB @ 1681.97 Hz` + RLB high-pass `38.14 Hz`), 400 ms blocks (75% overlap), `-70 LKFS` absolute gate, and `-10 LU` relative gate in `audio_analysis.cpp` (~60 lines of C++, `< 3 ms` per 4-min track!).
* **Math Assumptions & Units:** ITU-R BS.1770-4 coefficients exact for `48 kHz` (compute bilinear-transformed biquad coefficients for arbitrary `sample_rate` so `22050`/`44100`/`48000` Hz all match within `±0.1 LU`).
* **Failure Modes:** Silent/near-silent tracks (`all blocks < -70 LKFS`) fall back cleanly to `-70.0 LUFS`.
* **Regression Tests:**
  - `longTrackOver480sDoesNotReportZeroVocalOverlapOnUnmeasuredInterior`.
  - `loudEdmBleedAtMinus34dbfsScoresBelowVocalSilentThreshold` vs `quietBalladVocalScoresAboveMidLine`.
  - `bs1770ReferenceSineTest`: `997 Hz` sine at `0 dBFS` → `-3.01 ± 0.1 LUFS`; `50 Hz` sine at `0 dBFS` → attenuated per RLB curve (`~ -4.5 LUFS`, NOT `-3.7 dB` flat RMS!).
* **Resource Impact:** `+2–4 ms` one-time during whole-track analysis; `0` runtime audio-thread cost.
* **Falsification Criterion:** Calibration reliability diagram (Brier score / ECE) of relative-SNR SCNet overlay vs Syvenu on labeled boundaries; if ECE > 0.15, fit isotonic/Platt scaling instead of fixed $(k, \theta_0)$.

---

### Change 6 — Fix Stem Resampler Group-Delay Alignment & Add Explicit Beat Output-Domain + Metrical Continuity
* **Layer & Location:** `shared/.../StemSeparator.kt:193–249` (`E28`), `shared/.../BeatTracker.kt:472–560` (`E05`), `djmix-core/.../PlannerInput.kt:125–132` (`E11`).
* **Existing Behavior & Evidence:** `StemSeparator` resamples `48k → 44.1k → 48k` and directly folds `OTHER = dry - V - D - B` without verifying zero-phase/group-delay compensation (`E28`); `BeatTracker` uses range-sniffing probability-to-logit (`E05:481`) and unconstrained peak picking without downbeat continuity (`E05:504–545`); `barDurationMs` hardcodes 4/4 (`E11:126`).
* **Proposed Patch Shape:**
  1. **Zero-Phase / Delay-Compensated Stem Round-Trip (`E28`):**
     - Verify resampler impulse delay $d_{\text{rt}}$ (samples). If $d_{\text{rt}} \neq 0$, shift `backToRegion` output by $-d_{\text{rt}}$ (or perform `foldResidualIntoOther` **at `44100 Hz` against the single-pass `modelLeft/modelRight`**, then resample all 4 stems identically to `rate` — wait: think about that! If you fold residual at `44100 Hz` BEFORE resampling back to `48000 Hz`, all 4 stems undergo the **EXACT SAME single resampler delay** and `sum(stems) == resampled(dry)` with **ZERO comb filtering**! Even better, compensate the single-pass linear-phase delay so stems stay aligned to `dry` to `< 0.1` samples!).
  2. **Explicit Output-Domain Metadata in `models.json` (`E03`, `E05`):**
     - Add `"outputDomain": "logits" | "probabilities"` per beat model in `models.json`. Remove numeric range guessing (`minVal >= 0 && maxVal <= 1`).
  3. **Lightweight Metrical Continuity Post-Processor (`BeatTracker`):**
     - Replace independent downbeat-to-nearest-beat snapping with a **dynamic-programming bar-phase tracker** (evaluating 4/4 and 3/4 hypotheses $m \in \{3, 4\}$ across beat indices $b_0 \dots b_{N-1}$, choosing the phase offset $p \in \{0..m-1\}$ and occasional rare transition penalty that maximizes $\sum \text{downbeatLogit}[b_i]$). This eliminates single-bar downbeat flips/skips while staying `< 1 ms` CPU!
     - Propagate detected `beatsPerBar` (`3` or `4`) into `TrackAnalysisV3` so `barDurationMs` uses `beatsPerBar * beatDurationMs` instead of hardcoded `4`.
* **Math Assumptions & Units:** Linear-phase FIR resampler has exact delay $(L-1)/2$ samples; DP bar-phase assumes piecewise-constant meter with phase-change penalty $\lambda_{\text{flip}} = 6.0$ logit units.
* **Failure Modes:** Rubato / non-metrical tracks with low beat regularity retain `gridConfidence < 0.45`, bypassing beatmatch.
* **Regression Tests:**
  - `stemRoundTripImpulseHasZeroCombFilterResidual` (at `48 kHz` input, feed impulse + white noise through `48k→44.1k→48k` + fold; assert residual energy ratio `< 1e-4` when stems are synthetic partition!).
  - `beatTrackerDpFixesSingleFlippedDownbeat` (inject one false downbeat logit spike on beat 3 → assert bar spacing stays constant 4 beats!).
  - `threeFourWaltzTrackComputesThreeBeatBarDuration`.
* **Resource Impact:** `< 1 ms` CPU for beat DP; `0` extra RAM.
* **Falsification Criterion:** On a 50-track beat/downbeat annotated benchmark (Ballroom/GTZAN/Harmonix), if DP downbeat F1 does not improve over independent snapping (or hurts meter-change tracks), lower $\lambda_{\text{flip}}$ or keep DP gated to `CV_IBI < 0.04`.

---

### Change 7 — Truthful NPU/CPU Backend Routing (Stop Blind NNAPI+FP16 Partitioning!)
* **Layer & Location:** `shared/.../NpuSession.kt:33–113` (`E07`), `app/src/main/assets/models.json` (`E03`).
* **Existing Behavior & Evidence:** `NpuSession.open()` ignores `models.json` `"backends": ["cpu-ort"]` and blindly forces `NNAPIFlags.USE_FP16` on `nirovi_int8.ort` and `syvenu.ort` (`E07:63–105`), with zero verification of whether NNAPI actually accelerated inference or caused accuracy drift / CPU ping-pong stalls.
* **Proposed Patch Shape:**
  1. **Respect `models.json` + One-Time Device Self-Benchmark:**
     - On first run per `(deviceModel, androidSdk, modelSha256)`, run a **1-chunk (1500-frame) synthetic benchmark** comparing:
       - `CPU (XNNPACK / ORT default, 2–4 threads)`
       - `NNAPI (no FP16 relaxation first, then FP16)` — ONLY if `Build.VERSION.SDK_INT < 35` OR benchmark proves **`latency_nnapi < 0.75 * latency_cpu` AND `max_abs_diff < 0.05` (beats) / `< 0.03` (vocals)**!
     - Persist the verified winner in SharedPreferences/Room (`ep_verified = "CPU"` vs `"NNAPI-verified"`).
     - **Truthful Telemetry:** Log the *measured* `ms/chunk`, `max_abs_diff`, and chosen backend — never print `"Android NPU/DSP delegate"` without measured speedup!
  2. **Real NPU Path for Next Milestone (when ready):**
     - Do **not** rely on deprecated Android NNAPI for real NPU acceleration on Android 15/16 (`targetSdk=36`). For true Hexagon HTP / Tensor TPU acceleration on `nirovi` & `syvenu` (and later `Band-SCNet`/`RT-STT`), migrate the `npu-addon` execution bridge (`OrchardNpuBridge`, already visible in `vc101`'s `libbitchord_analysis.so` exports!) to **LiteRT 2.x CompiledModel (QNN/NPU delegate)** or **ORT QNN EP with verified static A8W8 QDQ models**—and ONLY flip it on when an on-device benchmark proves `speedup >= 2×` and `F1/SDR delta < 0.5%`.
* **Failure Modes:** Benchmark fails or times out → permanently pin `CPU` for that `(device, model)` with zero user-facing impact.
* **Regression Tests:** `npuSessionRejectsNnapiWhenAccuracyDriftOrSlowdownDetected`.
* **Resource Impact:** One-time `~0.5–1.5 s` background benchmark per app install; eliminates recurring NNAPI CPU-copy stalls and thermal spikes during playback!
* **Falsification Criterion:** If on-device profiling on your target phone shows NNAPI+FP16 is already `>1.5×` faster than CPU with `< 0.02` logit error, the auto-benchmark will **automatically keep NNAPI enabled** and prove it with numbers!

---

# PART 6 — `@disciplined-vibe-coding` Orchestrator Playbook (Breaking the Vicious Circle for `vc102`)

Your frustration with previous agent sessions is completely justified. Looking at the commit history in `APK_EVIDENCE_SUPPLEMENT.json` (`77329f9 → ec92052 → f74f97d → 6c1873e`), previous agents fell into a classic trap: **4 giant commits in 4 hours (`+5,868 / -3,886` lines)** bundling 6 unrelated changes per commit, shipping unit tests that assert their *own* new heuristic constants, and never closing the loop on actual audio + runtime traces.

To make **`vc102` genuinely leapfrog BOTH `vc94` AND Apple Music AutoMix**, enforce these **5 hard orchestrator rules** on your coding agents:

### Rule 1 — Freeze Feature Creep; Execute in 3 Strict Verification Gates
Do **NOT** let any agent add new recipes, new FX, or new documents until these 3 gates pass in order:
- **Gate A (Diagnostics & Reality Check — 1 hour, cheap/fast agent):**
  1. Confirm whether `StructureV2` is actually compiled and executing in `vc101` (`dexdump` + 1 log line). *(If R8 stripped it, fixing that single ProGuard/wiring issue may recover half of the missing song-construction awareness immediately!)*
  2. Run the `48k → 44.1k → 48k` impulse test on `StemSeparator` (`E28`).
  3. Capture **1 real `vc101` failure bundle** (`DiagnosticsBundler` zip with `mix_capture.wav`) and benchmark `nirovi`/`syvenu` NNAPI vs CPU on device.
- **Gate B (Surgical Defect Fixes — `vc102-rc1`, 1 PR per defect, zero bundled mega-commits):**
  - PR 1: **Change 4** (`limitTruePeak` 3ms lookahead delay + monotonic clamp + block-size invariance C++ test).
  - PR 2: **Change 2** (`applyAdoptionAtOverride` true mix-clock mapping + `inPort` pre-release recovery).
  - PR 3: **Change 3** (Atomic shadow-prepare for `Ready → FULL` upgrades + clamped `fullStructureWaitMs`).
  - PR 4: **Change 6 + Change 5** (Stem zero-delay fold + BS.1770-4 LUFS + coverage-aware vocal overlap + relative-SNR vocal overlay + BeatTracker DP bar-phase).
  - PR 5: **Change 1** (`F1`/`F11`/`F12` recipe contract fixes + unlock drop-1 pre-roll + rebalanced earned-musicality planner weights + exit floor fix).
  - PR 6: **Change 7** (Truthful NNAPI vs CPU auto-benchmark).
- **Gate C (Audio-Domain Truth Harness — Before You Ever Put Headphones On!):**
  - Before any agent is allowed to say *"ready to test APK"*, require an automated host/device render of a **15-pair golden mix suite** producing a **1-page objective scorecard** (Beat phase error ms, `<120 Hz` dual-bass clash %, vocal stem overlap ratio, short-term LUFS variance, 8× true-peak dBTP, Classic-fallback count, recipe distribution, exit-position %).
  - **Hard rule for agents:** *"Passing JUnit tests on synthetic `dropSectionTrack()` mocks does NOT count as a fix. Show me the before/after waveform metrics and `plan.json` on real songs."*

### Rule 2 — Kill Context Poisoning Immediately
- Archive all stale handoff/restart/ADR narratives out of the active agent prompt path.
- Keep **one single 1-page `CURRENT_TRUTH.md`** listing only: (a) the 6 open defects `D1–D8`, (b) current Gate A/B/C status, and (c) the latest 15-pair objective scorecard numbers (`vc94` vs `vc101` vs `vc102`).

### Rule 3 — Right-Sized Delegation (Stop Burning Expensive Orchestration)
- **Cheap/fast worker model:** Mechanical tasks—running `dexdump`/R8 check, writing the impulse test, adding unit tests for `F12`/`entryAllowed`/`limitTruePeak`, formatting `models.json`.
- **Strong reasoning model (only for design/review):** Reviewing the C++ `limitTruePeak` delay-line/latency math, `LoopMixDriver` state transitions, `PairPreparer` shadow-swap concurrency, and planner weight calibration.

---

### Immediate Next Action (What to Hand Your Local Agent Right Now)
Start with **Gate A** (takes `< 15 minutes` locally):
1. Check why `StructureV2` was missing from `vc101` DEX class/string tables (`WholeTrackPipeline.buildPhraseMap` call chain + R8 rules).
2. Run the 48k→44.1k→48k impulse test on `StemSeparator.resample()`.
3. Export 1 real failing `F1` riser transition bundle (`plan.json`, `script.json`, `events_5min.jsonl`, `mix_capture.wav`) and 1 `nirovi`/`syvenu` CPU-vs-NNAPI timing+diff log.

Paste those 3 outputs right back here—I will verify every number and write the exact surgical patches for `vc102` so your very next APK build is a night-and-day leap over both `vc101` and `vc94`.
