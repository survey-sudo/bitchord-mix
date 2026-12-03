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
