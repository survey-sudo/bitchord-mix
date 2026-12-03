That Gate A report is **pure gold**—look at what those 15 minutes of actual measurement just saved you from:

1. **`StructureV2` (FR-001): CLEARED.** R8 staticized/merged it into `kotlin.text.RegexKt.analyze`, and the live call chain survives. **Zero time wasted on ProGuard keep rules.**
2. **`StemSeparator` Resampler (FR-002): CLEARED.** Peak lag is **`0` frames** across all 6 cases (`sum = 0.99999996`, mixture error `0.0`). **Zero time wasted rewriting resampling.**
3. **NNAPI on POCO F6 / Android 16 (FR-004): MASSIVE SMOKING GUN PROVEN.**
   - `nirovi_int8.ort` on **CPU**: **`37.6 ms`** (105 CPU nodes — **800× faster than real-time!**)
   - `nirovi_int8.ort` on **NNAPI+FP16** (what `vc101` forces!): **`97.7 ms` (`2.60× SLOWER!`)**, fragmented into `61 CPU + 12 NNAPI` partitions on `nnapi-reference` (CPU emulation!), with **`±0.235` raw beat/downbeat logit corruption**!
   - `syvenu.ort` on **NNAPI**: **0 NNAPI nodes** (`87` CPU nodes, pure wasted overhead).
   - **Verdict:** Turning off NNAPI immediately makes beat analysis **2.6× faster** AND eliminates `±0.235` logit drift on Android 16!

We do **NOT** need to stay stuck on Gate A HOLD waiting for an old `vc101` F1 Flag zip—all of the defects below are already statically proven or device-measured.

---

# Exact Handoff Kit for Your Local Agent (`vc102` Build Spec)

Save the **4 documents below** into `/home/boxes/handoff/vc102-spec/` and instruct your agent:
> *"Execute `/home/boxes/handoff/vc102-spec/00_ORCHESTRATOR_RULES.md` strictly in order, one PR at a time. Do not deviate, do not add unrequested features, and stop for verification after every PR."*

---

## Document 1: `00_ORCHESTRATOR_RULES.md`

```markdown
# BitChord Mix vc102 — Orchestrator Contract & Anti-Drift Rules

## Context Baseline
- Repo: `/home/boxes/bitchord-mix` (branch `mix/1`, starting from HEAD `c0b9d7f7fab7bf37d011753f6c2cdb1bfe2f4726`).
- Gate A Findings (FINAL — DO NOT RE-INVESTIGATE):
  - `StructureV2` survives R8 (inlined/merged into `RegexKt.analyze`). Do NOT touch `proguard-rules.pro`.
  - `StemSeparator` 48k→44.1k→48k resampler has 0-frame peak lag. Do NOT rewrite `resampler.cpp`.
  - On POCO F6 (API 36), NNAPI+FP16 makes `nirovi_int8.ort` 2.60x SLOWER (97.7ms vs 37.6ms) with ±0.235 logit drift, and runs 0 nodes for `syvenu.ort`.

## Hard Engineering Rules (Violation = Reject PR)
1. **Strict PR Isolation:** Execute PR-1 through PR-7 strictly in sequence. ONE commit per PR. Never bundle DSP, transport, and planner changes in the same commit.
2. **Zero Open-Ended Invention:** Implement ONLY the exact formulas, thresholds, and state transitions specified in `01_VC102_BUGFIX_WORK_ORDERS.md` and `02_VC102_MUSICAL_ENGINE_SPEC.md`. Do NOT invent new recipes, new FX types, or ad-hoc bonus constants.
3. **No Synthetic-Only Victory Claims:** Unit tests prove logic invariants; they do NOT prove audible quality. No PR is marked DONE until its exact verification command(s) pass AND `03_VC102_ACCEPTANCE_HARNESS.md` passes at PR-7.
4. **Preserve App Data:** Never uninstall the app or clear device caches. Replacement APK install only (and only AFTER PR-7 passes all automated gates).
5. **Single Source of Truth:** Maintain one file `/home/boxes/handoff/vc102-spec/CURRENT_TRUTH.md` containing ONLY a 7-row status table (`PR-1..PR-7`, commit SHA, exact command run, raw numeric metrics). Ignore all pre-vc101 restart briefs and old ADRs.

## Forbidden Actions
- Do NOT re-enable `BRAKE`, `TAPE_STOP`, or `SPINBACK` (`ForbiddenFxGuard` stays intact).
- Do NOT re-add `LOOP_ROLL` / `ROLL` (1/16th beat stutter) or synthetic white-noise risers to default transitions.
- Do NOT re-enable NNAPI unless an on-device benchmark proves `nnapi_ms < 0.75 * cpu_ms` AND `max_abs_diff < 0.02`.
```

---

## Document 2: `01_VC102_BUGFIX_WORK_ORDERS.md` (PR-1 to PR-4: Zero-Speculation Fixes)

```markdown
# Work Orders: PR-1 through PR-4 (Core Reliability, DSP & Perception)

---

## PR-1 — Kill Proven NNAPI Regression + Explicit Beat Output-Domain Contract
**Target files:**
- `shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/NpuSession.kt`
- `app/src/main/assets/models.json`
- `shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/BeatTracker.kt`

**Exact changes:**
1. In `NpuSession.kt`:
   - Change `isNnapiEligible(...)` to return `false` by default (respecting `models.json` `"backends": ["cpu-ort"]`), gated behind an explicit `allowUnverifiedNnapi: Boolean = false` flag.
   - Use `openCpu(modelPath, threads = 4)` for `nirovi_int8.ort` and `syvenu.ort` (Gate A measured 37.6 ms and 34.7 ms at 4 intra-op threads on POCO F6).
   - Never log `"NNAPI (Android NPU/DSP delegate; FP16)"` when CPU EP is used; log `"CPU (ORT 4T; verified)"`.
2. In `models.json`:
   - Add `"outputDomain": "logits"` to `nirovi-cpu`, `nirovi-qnn`, and `beat-this-q8`.
3. In `BeatTracker.kt`:
   - Replace `convertProbabilitiesToLogitsIfNeeded(values)` numeric range-sniffing (`minVal >= 0f && maxVal <= 1f`) with explicit branching on the model's `outputDomain` contract (`"logits"` → pass-through; `"probabilities"` → `ln(p / (1 - p))` with `p.coerceIn(1e-6f, 1f - 1e-6f)`).

**Required Tests & Verification:**
- Unit test `NpuSessionNnapiTest`: assert `nirovi_int8.ort` and `syvenu.ort` open CPU EP by default on Android runtime.
- Unit test `BeatTrackerOutputDomainTest`: feed all-positive logits `[0.1f, 0.8f, 0.2f]` with `outputDomain = "logits"` → assert values are NOT distorted by `ln(p/(1-p))`; feed `[0.01f, 1.0001f]` with `outputDomain = "probabilities"` → assert clamping + logit conversion still executes.
- Run Gradle unit tests for `:shared` and `:app` smart tests. Commit.

---

## PR-2 — Fix `Renderer::limitTruePeak` Clicks, Callback-Edge Blindness & Foldback Bug
**Target files:**
- `native/loopmix/loop_mix_renderer.cpp` (and its header `.h`)
- `app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixSession.kt`
- New native C++ test: `native/loopmix/true_peak_limiter_test.cpp`

**Exact changes:**
1. In `Renderer` (`loop_mix_renderer.cpp:2200–2255`):
   - Add a persistent circular lookahead delay buffer (`tpDelayL_`, `tpDelayR_`, `tpDelayHead_`) of length:
     `D = std::max(v2::TruePeakFir::kHistory, int(std::lround(0.003 * sampleRate_)))` (144 frames = 3.0 ms at 48 kHz; strictly `D >= H = 6`).
   - Also maintain a circular `tpPeakRing_` of length `D` and an O(1) sliding-window maximum (monotonic deque) over the `D` lookahead samples.
   - Per input sample `i`:
     a. Push `mixLeft_[i]` and `mixRight_[i]` (sanitizing non-finite to `0.0f`) into `tpBufL_/tpBufR_` after the `H` history samples.
     b. Because output is delayed by `D >= H`, evaluate `tpFir_.peakAt` on sample `i - H` (which ALWAYS has `H` real past AND `H` real future samples across every callback boundary — ZERO held-sample approximation!).
     c. Compute `windowMax = max` of `tpPeak` over the `D`-sample lookahead window.
     d. Compute `target`:
        - If `windowMax > kCeiling`: `target = kCeiling / windowMax`
        - Else if `windowMax > kKnee`: `over = (windowMax - kKnee) / (kCeiling - kKnee); target = 1.0f - over * over * 0.08f`
        - Else: `target = 1.0f`
     e. **Smooth attack (kill 0-sample step jump!) + smooth release:**
        - `attackCoeff = 1.0f - std::exp(-4.6f / float(D))` (reaches 99% attenuation smoothly across the 3.0 ms lookahead!)
        - `releaseCoeff = 1.0f - std::exp(-1.0f / (0.08f * float(sampleRate_)))`
        - `if (target < limitGain_) limitGain_ += (target - limitGain_) * attackCoeff;`
        - `else limitGain_ += (target - limitGain_) * releaseCoeff;`
     f. Read delayed audio `(dL, dR)` from `tpDelayL_/tpDelayR_` (from `D` samples ago), multiply by `limitGain_`, and apply **monotonic** safety clamp:
        `mixLeft_[i] = std::clamp(dL * limitGain_, -kCeiling, kCeiling);`
        `mixRight_[i] = std::clamp(dR * limitGain_, -kCeiling, kCeiling);`
        (Flush denormals `< 1e-20f` to `0.0f`).
   - Expose `nativeLimiterLatencyFrames()` returning `D` (0 if true-peak limiter disabled) and add `D / sampleRate` to `LoopMixSession` alignment latency so Deck B ExoPlayer stays sample-accurate.

**Required Tests & Verification (`true_peak_limiter_test.cpp`):**
1. **Block-size invariance:** Render 1 second of summed hot kicks + 10 kHz sines using block sizes `64, 128, 256, 512, 1024`. Assert max sample-by-sample difference across all block sizes `< 1e-6f`.
2. **Ceiling conformance:** Independently 8x-oversample the rendered output (sinc/FIR interpolation). Assert max true peak `<= kCeiling + 0.005f` (<= -0.95 dBTP when ceiling = -1.0 dBTP).
3. **Zero step-click check:** On a 100 Hz sine jumping from `-6 dBFS` to `+3 dBFS`, assert max sample-to-sample gain step `|limitGain[n] - limitGain[n-1]| < 0.03f` (vs `> 0.35f` in old step code).
4. **Monotonicity:** Assert output never exceeds `kCeiling` for any finite input in `[-10.0f, +10.0f]`.
Compile and run native test binary; record exact numbers in `CURRENT_TRUTH.md`. Commit.

---

## PR-3 — Fix Mix-Clock Adoption Math, Pre-Release `inPort` Recovery & Atomic Shadow Upgrades
**Target files:**
- `shared/src/commonMain/kotlin/com/music/bitchord/playback/djmix/PlaybackPlanConcretizer.kt`
- `shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/LoopMix.kt`
- `app/src/main/java/com/music/bitchord/playback/djmix/LoopMixDriver.kt`
- `app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt`
- `djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt`

**Exact changes:**
1. **True Mix-Clock Swap Mapping (`PlaybackPlanConcretizer.kt:309–317`):**
   - Replace `(v1.swapDownbeatMs - v1.frozenExitMs) / 1000.0` with beat-domain lookup on `defaultClock.beatTimes`:
     ```kotlin
     val swapBeats = ((v1.swapDownbeatMs - v1.frozenExitMs).toDouble() / (plan.out.beatSec * 1000.0))
         .coerceIn(0.0, defaultClock.beats.toDouble())
     val k = swapBeats.toInt().coerceIn(0, defaultClock.beats - 1)
     val frac = swapBeats - k
     val swapMixSec = defaultClock.beatTimes[k] + frac * (defaultClock.beatTimes[k + 1] - defaultClock.beatTimes[k])
     ```
   - If `swapMixSec >= defaultClock.releaseAt - 2.0`, set `adoptionAtOverrideSec = defaultClock.releaseAt` (never adopt/switch session player right on a late drop transient!).
   - Otherwise, if `swapMixSec > defaultClock.handoffAt + 0.5`, set `adoptionAtOverrideSec = swapMixSec.coerceIn(defaultClock.handoffAt, defaultClock.releaseAt)`.
2. **Pre-Release `inPort` Resilience (`LoopMixDriver.kt:107–117`):**
   - While `m < session.clock.releaseAt`, `outPort` (native single-clock renderer) owns 100% of audible output.
   - Change line `108` from `if (host.handedOff || m >= session.clock.releaseAt) return loopBail(...)` to:
     - If `m < session.clock.releaseAt`: log `mix.inport.interrupted.pre_release`, clear `session.inPort?.interrupted = false`, cancel & restart `loopAlignJob` so `into` cleanly re-syncs before `releaseAt` — **NEVER call `loopBail` before `releaseAt`!**
     - Only bail on `inPort.interrupted` if `m >= session.clock.releaseAt` AND `into` is not `STATE_READY` within `250 ms`.
3. **Atomic Shadow Prepare for `Ready -> FULL` Upgrades (`PairPreparer.kt`, `MixMachine.kt`):**
   - Add `MixEvent.PlanUpgradeReady(val previousPlanId: String, val plan: TransitionPlanV1, val generation: Long)` to `MixMachine`.
   - In `MixMachine.reduce`: when `state is MixState.Ready && state.plan.planId == event.previousPlanId && state.lastPositionMs < fullUpgradeDeadlineMs(state.plan, event.plan, config)`, transition **directly `Ready(old) -> Ready(new)`** without ever passing through `Preparing`!
   - Remove the `MixState.Ready` downgrade branch from `MixMachine.onPlanFrozen` (`E18:232–249`).
   - In `PairPreparer.reprepareReadyPair`: build the replacement plan, decode regions, optional stems (skip if `thermal >= MODERATE`), and `LoopMixSession` completely in a local shadow variable. ONLY after `shadowSession` is prepared and validated, atomically replace `_state`, dispatch `PlanUpgradeReady`, and THEN call `sessionManager.closeSessionAsync(oldSession)`. On ANY failure/timeout/abort in shadow prep, close `shadowSession` only and leave `Ready(old)` 100% intact!
4. **Clamp `fullStructureWaitMs` (`PairPreparer.kt:1097–1148`):**
   - Track `generationStartedElapsedMs` in `PairPreparer`.
   - Compute `remainingPlanlessMs = (planlessPrepDeadlineMs - (nowMs() - generationStartedElapsedMs)).coerceAtLeast(0L)`.
   - Only wait for FULL if `remainingPlanlessMs > 10_000L`, and clamp wait duration to `minOf(fullStructureWaitMs, remainingPlanlessMs - 8_000L)`.

**Required Tests & Verification:**
- `PlaybackPlanConcretizerDropAndLoopTest`: `120 → 129.6 BPM` (+8%) 16-bar F1 swap at bar 15 → assert `adoptionAt` equals `beatTimes[60]` (or `releaseAt`), NOT raw `30.0 s`.
- `LoopMixDriverTest`: `inPort.interrupted = true` at `m = swap + 0.2s` with `handedOff = true` and `m < releaseAt` → assert ZERO `loopBail`, alignment restarts.
- `PairPreparerTest`: shadow stem/renderer failure during `Ready -> FULL` upgrade → assert `MixState` remains `Ready(old)` and `oldSession` is NEVER closed.
- `PairPreparerTest`: cold track usable at `elapsed = 26s` → assert FULL wait clamps to `1s`, never triggers `35s` timeout.
Run full `:djmix-core`, `:shared`, `:app` unit tests. Commit.

---

## PR-4 — True BS.1770-4 LUFS, Explicit Vocal Coverage, Relative Vocal SNR & DP Bar-Phase
**Target files:**
- `native/analyzer/audio_analysis.cpp`
- `djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/TrackAnalysisV3.kt`
- `app/src/main/java/com/music/bitchord/playback/smart/WholeTrackPipeline.kt`
- `djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PlacementEvaluator.kt`
- `shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/BeatTracker.kt`
- `djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PlannerInput.kt`

**Exact changes:**
1. **ITU-R BS.1770-4 K-Weighted Gated Integrated LUFS (`audio_analysis.cpp:725–743`):**
   - Implement exact 2-stage biquad K-weighting filter computed via bilinear transform for arbitrary `sample_rate`:
     - Stage 1 (pre-filter shelf): analog prototype $f_0 = 1681.974450955533\text{ Hz}$, $G = +3.999843853973347\text{ dB}$, $Q = 0.7071752369554196$.
     - Stage 2 (RLB high-pass): $f_0 = 38.13547087602444\text{ Hz}$, $Q = 0.5003270373238773$.
   - Partition K-weighted samples into `400 ms` blocks with `75%` overlap (`100 ms` hop). Compute block mean-square $z_j$ and loudness $l_j = -0.691 + 10 \log_{10}(z_j)$.
   - Absolute gate: keep $J_a = \{j : l_j > -70.0\}$. Compute $\Gamma_r = -0.691 + 10\log_{10}(\text{mean}_{j \in J_a} z_j) - 10.0$.
   - Relative gate: keep $J_r = \{j \in J_a : l_j > \Gamma_r\}$. Final `integrated_lufs = -0.691 + 10*log10(mean_{j in J_r} z_j)` (clamp to `[-70.0, 0.0]`, fallback `-70.0` if $J_r$ empty).
2. **Explicit Vocal Coverage & Long-Track Preservation (`WholeTrackPipeline.kt`, `TrackAnalysisV3.kt`, `PlacementEvaluator.kt`):**
   - Add `val vocalCoverageMs: List<TimeRangeMs> = emptyList()` and `val beatsPerBar: Int = 4` to `TrackAnalysisV3` (backward-compatible defaults, keep `schema = 3`).
   - On `> 480 s` tracks (`E08:478–498`), populate `vocalCoverageMs` from `vocalWindows` AND map head/tail `vocalWindows` into `TrackAnalysisV3` (so head/tail overlap windows still have real 50-fps measurements!).
   - In `PlacementEvaluator.measureVocalOverlapSec`: if `totalSamples == 0` (either side unmeasured over the overlap window), return `null` (or a `VocalOverlapMeasurement(overlapSec, measuredFraction)`) instead of `0.0`. When `measuredFraction < 0.5`, apply conservative uncertainty penalty `0.25` and tag `"vocal unmeasured"` — NEVER `"no vocal overlap"`!
3. **Mixture-Relative SCNet Vocal SNR (`WholeTrackPipeline.kt:61–83`):**
   - Pass dry stereo region `(dryL, dryR)` alongside `stems` into `measure(stems, dryL, dryR)`.
   - Per 50-fps bin: compute `rmsVocal` and `rmsMix`. If `rmsVocal < 0.005` (`-46 dBFS`), output `0f`.
   - Otherwise compute `snrDb = 20.0 * log10(rmsVocal / (rmsMix + 1e-4))` and map via calibrated sigmoid:
     `score = (1.0 / (1.0 + exp(-0.35 * (snrDb + 14.0)))).toFloat()`
     (`-28 dB` EDM bleed → `0.007`; `-14 dB` threshold → `0.50`; `-4 dB` clear vocal → `0.97`).
4. **DP Bar-Phase Tracker (`BeatTracker.kt`) + Meter Propagation (`PlannerInput.kt`):**
   - Replace independent downbeat-to-nearest-beat snapping with a Viterbi/DP bar-phase tracker testing meter $m \in \{4, 3\}$ across beat indices $i = 0 \dots N-1$:
     - State = beat position in bar $p \in \{0..m-1\}$.
     - Emission at state $p = 0$: `+downbeatLogit[beatFrame[i]]`; at $p \neq 0$: `-0.5 * max(0, downbeatLogit[beatFrame[i]])`.
     - Normal cyclic transition $(p \to (p+1) \bmod m)$: cost `0.0`.
     - Phase-jump transition (any other next state): penalty `-6.0` (eliminates isolated single-bar flips/skips while permitting real meter/phrase resets!).
     - Prefer $m = 4$ unless $m = 3$ beats $m = 4$ by `> 15%` normalized log-score.
   - Store winning `beatsPerBar` (`3` or `4`) in `TrackAnalysisV3`; update `TrackSignalOps.barDurationMs` to `(60_000.0 * track.beatsPerBar / track.bpm).roundToLong()`.

**Required Tests & Verification:**
- Native C++ test: `997 Hz` sine at `0 dBFS` → `-3.01 ± 0.15 LUFS`; `50 Hz` sine at `0 dBFS` → attenuated vs `997 Hz` per RLB curve; 50% silence + 50% `-10 dBFS` sine → gated LUFS equals continuous `-10 dBFS` sine within `±0.2 LU` (proving gating works!).
- Kotlin tests:
  - `loudEdmBleedAtMinus34dbfsScoresBelow0Point1` and `quietBalladVocalScoresAbove0Point7`.
  - `unmeasuredLongTrackInteriorNeverLabelsNoVocalOverlap`.
  - `dpBarPhaseFixesSingleFalseDownbeatOnBeat3` and `threeFourTrackSetsBeatsPerBarTo3`.
Run tests and record exact outputs in `CURRENT_TRUTH.md`. Commit.
```

---

## Document 3: `02_VC102_MUSICAL_ENGINE_SPEC.md` (PR-5 to PR-6: Apple-Beating Musical Craft)

```markdown
# Work Orders: PR-5 through PR-6 (Apple-Calibrated Craft & Pocket-Pair Planner)

---

## PR-5 — Recipe Hygiene, 7-Archetype Focus & Native Wet-Path High-Pass Calibration
**Target files:**
- `app/src/main/assets/recipes/*.json` + `djmix-core/src/commonMain/resources/recipes/*.json` + `BundledRecipesJson.kt`
- `native/loopmix/loop_mix_renderer.cpp`

**Exact changes:**
1. **Fix Broken Shipped Recipe Contracts:**
   - **`F12` ("Bass trade"):** Change `"requiresBeatMatch": true`, `"maxTempoGap": 0.06`.
   - **`F1` ("Riser drop") & `F11` ("Riser + impact cut"):**
     - Change `"requiresDrops": true`.
     - Remove `"LOOP_ROLL"` and `"ROLL"` from `normal_fx_configurations` and `no_stem_fx_configurations` (zero machine-gun beat-repeat stutter!).
     - Remove synthetic white-noise sweep + synthetic snare-roll from `F1` default steps; replace with clean **OUT HPF sweep (`20 Hz -> 1800 Hz`, gentle `Q = 0.95`) + subtle reverse-reverb swell (max wet `0.35`, HPF `300 Hz`)** leading into Track B's REAL drop! Cap active simultaneous FX `<= 2`.
   - **`C7` ("Drop on the beat"):** Remove `"LOOP_ROLL"` and `"ROLL"` stutters; use clean phrase-locked HPF/bass handover onto Track B's drop.
2. **Prune Noisy / Redundant Default Recipes (Set `"enabled": false` in default catalog):**
   - Disable `F5` (Tunnel), `F6` (Pump rider), `F10` (Echo freeze), `C6` (Phaser dissolve), `C8` (Loop roll out), `C9` (Filter ping-pong) in default AutoMix selection.
   - Active AutoMix catalog becomes the **8 ultra-clean, distinct archetypes**:
     - `S1` (Smooth pocket blend), `S2` (Bass swap), `S3` (Muffle-in HPF/LPF), `S4` (Dotted-eighth Echo out), `S5` (Simple fade / ballad segue), `S6` (Breakdown blend),
     - `C1` (Stem Drum-Swap — key-clash solver!), `C2` (Reverb wash + echo), `C3` (Acapella / Vocal-Hook ride), `C4` (Instrumental Groove Carry — Apple Video 7 style!), `C5` (Musical 1-bar/2-beat Hook-Loop + warm flanger), `C7` (Drop on the beat),
     - `F1` (Clean Drop-to-Drop HPF/Reverb build — real drops only!), `F3` (Stem shuffle), `F4` (Acapella mashup), `F8` (Double drop), `F12` (Beatmatched bass trade).
3. **Native Wet-Path Audio Polish (`loop_mix_renderer.cpp`):**
   - Insert a 2nd-order Butterworth High-Pass Filter at **`250 Hz`** on the wet send inputs of **Flanger, Phaser, Echo, and Reverb** so sub-bass NEVER enters modulation/delay feedback loops!
   - Clamp Flanger wet `<= 0.38`, feedback `<= 0.35`; enforce loop seam crossfade `>= 12 ms` (`nativeSetLoopSeamMs`) whenever a loop is active.
   - Keep `BundledRecipesJson.kt`, `djmix-core/.../resources/recipes/*.json`, and `app/src/main/assets/recipes/*.json` 100% semantically identical (verify with existing `RecipeRepresentation` parity test!).

**Required Tests & Verification:**
- `f12RefusesUnbeatmatchedPair`, `f1RefusesDropFreeTrack`, `noActiveRecipeUses16thRollStutter`, `wetFxPathsAttenuate60HzByAtLeast20dB` (native C++ test feeding 60 Hz sine into wet-only Flanger/Echo/Reverb).
Run tests and commit.

---

## PR-6 — Pocket-Pair-First Planner: Local Chroma Consonance, Vocal-Pocket Seam Solver & Earned-Value Tax
**Target files:**
- `djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/TrackAnalysisV3.kt`
- `app/src/main/java/com/music/bitchord/playback/smart/WholeTrackPipeline.kt` (+ `TrackAnalysisV3Mapper.kt`)
- `djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PlannerInput.kt`
- `djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/CandidateGenerator.kt`
- `djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PlacementEvaluator.kt`
- `djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PairPlanner.kt`

**Exact changes (implement these exact equations — no guesswork):**

1. **Local Overlap Psychoacoustic Consonance (`S_local_harm`):**
   - Add `val barChroma12: List<List<Float>> = emptyList()` (or flattened `FloatArray`, 12 floats per bar) to `SongStructureV3` in `TrackAnalysisV3`, populated directly from `StructureV2`'s existing `V2Bar.chroma` (`E09:106`).
   - Define circular interval consonance weights `w[d]` for semitone distance `d = (j - i + 12) % 12`:
     `w = [1.00, -0.60, 0.15, 0.75, 0.75, 1.00, -0.60, 1.00, 0.75, 0.75, 0.15, -0.60]`
     (Unison/4th/5th = +1.00; 3rds/6ths = +0.75; 2nd/m7 = +0.15; m2/Tritone/M7 = -0.60).
   - Over overlap bars `k = 0 until L`:
     `barCons(cA, cB) = (sum_{i,j} cA[i] * w[(j-i+12)%12] * cB[j]) / (norm2(cA) * norm2(cB) + 1e-6)`
     Normalize to `[0, 1]`: `localHarm = ((mean(barCons) + 0.60) / 1.60).coerceIn(0.0, 1.0)`.
   - Blend with global Camelot score when `barChroma12` exists: `effectiveHarmony = 0.65 * localHarm + 0.35 * camelotScore` (fallback to `camelotScore` if `barChroma12` empty).
   - **Key-Clash Solver Rule:** When `effectiveHarmony < 0.35`:
     - Apply `-0.40` penalty to unfiltered harmonic blends (`S1, S2, S3, C3, C4, C5, F1, F4, F8`).
     - Apply `+0.30` bonus to **Drum-Only Bridge (`C1`, when 4-stems available)** and **Echo-Out (`S4`) / Reverb Wash (`C2`)** — cleanly solving key clashes!

2. **Vocal-Pocket Seam Solver (Replicating Apple Clips 1A, 1C, 3, 4, 5, 7):**
   - Add `TrackSignalOps.firstLeadVocalMs(track)`: first timestamp where 1-bar rolling mean of `vocalPresence50fps` exceeds `0.50` (within first `45 s`).
   - Add `TrackSignalOps.vocalPhraseEndAnchors(track, fromMs, toMs)`: downbeats/beats where mean vocal in `[t - 2 beats, t]` > `0.45` and `[t, t + 2 beats]` < `0.20`.
   - In `CandidateGenerator.collectEntryAnchors`:
     - Generate `entry_vocal_runway`: for `runwayBars in listOf(4, 8, 16)`, if `firstLeadVocalMs` exists, add candidate `entryMs = snapToDownbeat(firstLeadVocalMs - runwayBars * inBarMs)` (when `>= firstIntroDownbeat`).
     - **Unlock Drop & Pre-Chorus Entries (`PlannerInput.kt:207–212`):** Remove the hard `if (verse != null && entryMs > maxOf(intro, verse)) return false` veto when `djLevel != SUBTLE` AND the anchor is a verified `DROP` (`strength >= 0.65`), `BUILD`, or `PRE_CHORUS` within `level.maxEntrySkipSec` (never skip *past* Drop 1 / Chorus 1).
   - In `PlacementEvaluator`:
     - Reward exact **Vocal-Pocket Handover (`+0.32`)** when Track A's vocal ends within `[-2 beats, 0 beats]` of `firstLeadVocalMs` (or when `C4` Instrumental Groove Carry mutes Track A's `VOCALS` stem before `firstLeadVocalMs` while carrying `DRUMS + OTHER` underneath!).

3. **Earned-Value Tax & Balanced Objective (`PlacementEvaluator.kt`, `PairPlanner.kt`):**
   - **Hard Safety Floor:** `frozenExitMs` (NOT just `swapMs`!) MUST be `>= max(0.62 * safeOutEnd, earliestExitMs)` on tracks `>= 90 s` (kills 51% truncation bug `D3`!).
   - **Remove unconditional 65% stem bypass (`E14:1021`):** Routine `S2` bass swaps no longer get the highlight floor just for having stems.
   - **Graduated Earned-Value Taxes:**
     - `earlyExitTax`:
       - `0.00` if `exitMs >= finalChorusEndMs` (or `>= 0.78 * safeOutEnd`).
       - `0.28` if `exitMs in [0.62 * safeOutEnd, finalChorusEndMs)` AND `exitMs` lands on a verified `CHORUS_END | CLIMAX | DROP_END | REPEATABLE_HOOK` landmark.
       - Hard reject (`NO_ELIGIBLE_BOUNDARY`) if `exitMs < 0.75 * safeOutEnd` and NOT on a verified landmark.
     - `introSkipTax`:
       - `0.00` if `entryMs <= firstIntroDownbeat + 2 * inBarMs`.
       - `0.06` if skipping only low-energy (`< 0.35`) vocal-free intro into first groove.
       - `0.25` (CLUB/FESTIVAL) / `0.90` (SUBTLE) if skipping past Verse 1 into a verified Pre-Chorus / Build / Drop-1 pre-roll.
   - **Rebalance `PairPlanner.scoreRecipe()` (`E13`):**
     - Cap `levelMatchBonus` to `0.12` (down from `0.35`).
     - Remove `-0.15` penalty on `S1`/`S5` inside `festivalCraftBonus`; cap `festivalCraftBonus` to `0.10` (only when `effectiveHarmony >= 0.60 && vocalClash == 0`).
     - Increase `harmScore` weight to `0.55 * (effectiveHarmony - 0.50)` (swing = `0.55`, up from `0.165`!).
     - Increase `vocalPenalty` to `0.45 * min(effectiveVocalOverlapSec, 3.0)` (hard reject if `effectiveVocalOverlapSec > 2.0s` when a vocal-clean candidate exists!).

**Required Tests & Verification:**
- `localChromaClashRoutesToDrumBridgeC1OrEchoS4`
- `vocalPocketAlignsOutVocalEndDirectlyBeforeInLeadVocal`
- `earnedSkipAllowsPreChorusEntryWhenSynergyHighButBlocksForPlainFade`
- `neverExitsAt50PercentEvenOn16BarDropRide`
- `tritoneClashPlusVocalOverlapNeverOutscoresCleanBlendInFestivalMode`
Run full test suite (`:djmix-core`, `:shared`, `:app`). Record in `CURRENT_TRUTH.md`. Commit.
```

---

## Document 4: `03_VC102_ACCEPTANCE_HARNESS.md` (PR-7: Objective Audio Gate Before APK Ship)

```markdown
# Work Order: PR-7 — Automated Objective Audio Scorecard & vc102 Release Gate

**Rule:** Do NOT bump `versionCode` to `102` or declare the build ready until this harness executes on real audio and passes ALL 6 numeric gates.

## 1. Build/Run Deterministic Offline Audio Scorecard (`tools/automix_scorecard.py`)
Write a standalone Python 3 (`numpy` / `scipy` / `wave`) evaluator that accepts any directory of rendered transition `.wav` clips + their paired `plan.json` / `script.json` / `analysis_out.json` / `analysis_in.json` and computes:

| Metric | Measurement Method | PASS Gate |
| :--- | :--- | :--- |
| **1. True Peak (8× oversampled)** | `scipy.signal.resample_poly(audio, 8, 1)` max abs dBFS | **`<= -0.90 dBTP`** (Hard fail if clipped) |
| **2. Step-Click / Discontinuity Count** | High-pass (`> 8 kHz`) 1st-difference transient outlier ratio `> 12 sigma` at swap/release/block seams | **`0` unmusical clicks** |
| **3. Short-Term LUFS Stability** | 1.0 s K-weighted RMS across `[start - 5s, end + 5s]`; std-dev relative to linear interpolation between Track A & B means | **`< 1.8 LU`** (No crossfade dip/spike) |
| **4. Dual Sub-Bass Clash (`< 120 Hz`)** | 4th-order Butterworth LPF @ 120 Hz on Track A & B stem/deck contributions (or peak-to-mean surge `> +3.5 dB` vs solo tracks during overlap) | **`< 2.5 dB` sub surge** |
| **5. Song-Arc Respect** | `frozenExitMs / audibleEndMs` across all pairs | **Median `>= 0.72`**, **Min `>= 0.62`** |
| **6. No-Stutter / Contract Hygiene** | Inspect compiled `script.json` across all pairs | **`0` `ROLL`/`LOOP_ROLL` stutters; `0` unbeatmatched `F12`; `0` drop-free `F1`** |

## 2. Golden 10-Pair Verification Suite (Real Tracks via Host Audition Seam or Device Capture)
Run the planner + native renderer on **10 ordered real track pairs** covering:
1. Same-BPM K-Pop / Pop (clean vocal pocket)
2. Tech House / EDM (16-bar club blend)
3. Vocal-heavy A → Vocal-heavy B (tests `C4` Instrumental Groove Carry / vocal clearance)
4. Compatible-BPM **Tritone Key Clash** (must pick `C1` Drum-Swap or `S4`/`C2`, NEVER unfiltered blend)
5. **Drop-aligned** EDM pair with Verse 1 before Drop 1 (tests unlocked drop pre-roll)
6. **Drop-free** Pop pair in `FESTIVAL` mode (must NOT pick `F1`/`F11`)
7. **Large BPM Jump (`> 14%`)** (must NOT pick `F12` or stretched blend; must pick `S4`/`C2`)
8. **Tempo Glide (`7–10%` delta)** (verifies fixed mix-clock `adoptionAt` & smooth beat lock)
9. **Ballad / Low Grid Confidence** (must pick `S5` / `C2`)
10. **Long Track (`> 8 min`)** (verifies explicit vocal coverage & zero `QUALITY_FULL` silence lie)

## 3. On-Device Smoke Check on POCO F6 (After `vc102` APK Build)
1. Install `vc102` with `adb install -r` (preserving app data — NEVER uninstall).
2. Verify in logcat:
   - `nirovi_int8.ort` and `syvenu.ort` run on `CPU (ORT 4T; verified)` with median chunk latency `< 45 ms`.
   - Zero `loopBail("a sink was flushed")` during `m < releaseAt`.
   - Zero `Ready -> Preparing` demotions on FULL upgrade.
3. Flag **2 real transitions** (1 `CLUB`, 1 `FESTIVAL`) via the app's Flag button, pull the resulting `djmix-reports/*.zip`, run `tools/automix_scorecard.py` on `mix_capture.wav`, and attach the full scorecard table to `CURRENT_TRUTH.md`.
```

---

### How to Run This With Your Agent So It Stays Razor-Sharp
1. Drop all 4 docs into `/home/boxes/handoff/vc102-spec/`.
2. Start the agent with **PR-1 and PR-2 ONLY** first (`"Execute 00_ORCHESTRATOR_RULES.md → PR-1 and PR-2 from 01_VC102_BUGFIX_WORK_ORDERS.md, update CURRENT_TRUTH.md, and stop."`).
3. Paste its `CURRENT_TRUTH.md` table (or any tricky diff) right back here between phases if you want me to audit it before it moves to PR-3/4 and PR-5/6.

With these exact equations, contracts, and numeric gates, the agent **cannot drift into vibes or reactive hacks**—and `vc102` will fix every single proven defect in `vc101` while baking in the exact musical principles from those 7 Apple Music clips + your SCNet stem superpower.
