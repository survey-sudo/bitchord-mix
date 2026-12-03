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
