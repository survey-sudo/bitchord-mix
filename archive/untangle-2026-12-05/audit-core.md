# Audit A — djmix-core (verbatim subagent findings)

Scope: djmix-core/src/commonMain (contracts, machine, planner, recipes, learning).
15 findings, ordered by leverage inside each category. Claims verified against
source and grepped for consumers.

## 1. HIDDEN LINKS

**H1 — The recipe catalog exists twice and the two copies are already divergent.**
`planner/BuiltInRecipeCatalog.kt:32-672` hand-writes 28 `RecipeCatalogEntry`
descriptors in Kotlin; `commonMain/resources/recipes/*.json` (parsed by
`recipes/RecipeRegistry.kt:27-33`) is the same 28 recipes as `RecipeV2`.
`BuiltInRecipeCatalog.kt:669-680` splices JSON lanes into the Kotlin descriptors,
and `BuiltInRecipeCatalog.kt:687-747` derives a second descriptor from JSON.
Which one is live depends on the caller: the device plans with the hand-written
list (`PairPlanner.plan/planPortfolio` default `BuiltInRecipeCatalog.entries`,
`PairPlanner.kt:75,86`; app call sites `app/.../PairPreparer.kt:877,1080` pass no
catalog), while the audition/rendering path
(`djmix-analysis/.../Vc108AuditionCli.kt:102`, `AuditionPlanDriver.kt:122`) plans
with `BuiltInRecipeCatalog.mergeOverrides(RecipeRegistry.all())`, i.e. the
JSON-derived descriptors.
The divergence is not theoretical: for every id, `mergeOverrides` replaces the
Kotlin entry (`BuiltInRecipeCatalog.kt:783-789`), and `fromRecipeV2` derives
`minPreRollBars = lengthOptionsBars.min()` (`:708,724`) and
`maxPreRollBars = max(minBars, lengthOptionsBars.max())` (`:709,725`). JSON
`lenOpts` are `[8,16]`/`[16,8]` (`C2.json`, `C4.json`, `S1.json`, `F1.json`), so
audition yields `minPreRollBars = 8` where the device says `4`
(`BuiltInRecipeCatalog.kt:101,234,45`), and `maxPreRollBars = 16` where the device
says `64` for F1/F8/F11 (`:368,530,595`). Pre-roll caps drive drop anchor
generation (`CandidateGenerator.kt:534,554`) and the incoming pre-roll gate
(`PlacementEvaluator.kt:435-448`).
Change together: any recipe edit must touch JSON **and** Kotlin; a semantic change
to pre-roll/overlap must be made twice *and* the audit tool re-run to confirm the
two catalogs agree.

**H2 — A recipe is spread over five id-keyed tables in five files.**
Adding or retuning one recipe means editing: JSON + `BuiltInRecipeCatalog` (H1),
`planner/ArchetypeChoreographer.kt:25-37` (`recipeTechniques` map),
`contracts/Vc108Contracts.kt:54-88` (`DjTechnique.festivalRecipeId` /
`trueDjRecipeId` string chains), `recipes/RecipeInterpreter.kt:1618-1690` (per-id
vc105 `profile` + `RackTuning` table, `else -> return null` at `:1626` means an
unknown id silently loses its rack), and the per-id sets inside the planner
(`PairPlanner.kt:32,714,729-730`; `PlacementEvaluator.kt:63,66,69,78,164-166,179`;
`CandidateGenerator.kt:72,199,845-847`; `RecipeLinter.kt:53`). Nothing in the type
system links them: ids are string literals on both sides.
Visible symptom: `DjTechnique.trueDjRecipeId` maps `MUFFLE_FILTER_OPEN -> "S2"`
(`Vc108Contracts.kt:79-80`) while `festivalRecipeId` maps
`STEM_MASHUP_VOCAL_OVER -> "F4"` (`:57`), so the technique → recipe relation is
partly arbitrary and must be read, not derived.
Change together: recipe authoring, linting, choreography and rack profiling.

**H3 — Two planning engines, and the older one is reachable only at SUBTLE.**
`PairPlanner.planPortfolio` calls `ClubEnginePlanner.portfolio` first and returns
whatever it produces (`PairPlanner.kt:91`); `ClubEnginePlanner.portfolio` only
returns `null` in one SUBTLE case (`ClubEnginePlanner.kt:37,105`), otherwise it
always returns a (possibly empty) portfolio (`:106`). `ArchetypeChoreographer.
portfolio` repeats that call for every non-SUBTLE level (`ArchetypeChoreographer.
kt:67-69`), and `PairPlanner.kt:97` calls it a third time.
Consequence: `PairPlanner.rank` (`:101`), `PairPlanner.scoreRecipe` (`:610`),
`PlacementEvaluator.evaluate` (`:104`, single call site `PairPlanner.kt:197`) and
`CandidateGenerator.generateForRecipe` (`:156`, single call site
`PairPlanner.kt:175`) never execute for CLUB/FESTIVAL. That means the
CLUB/FESTIVAL-specific rules written there — S5 hard ban (`:516-527`), abrupt
cooldown (`:540-556`), Law-2 earned-payoff (`:328-353`,`:1314-1365`), festival
craft/audacity bonuses (`PairPlanner.kt:696-741`) — are dead at the levels they
were designed for, and a FESTIVAL pair that `rank` would accept is still refused
if the club engine finds nothing.
Change together: any change to CLUB/FESTIVAL musical selection belongs in
`ClubEnginePlanner`; any change to recipe scoring/gating semantics only affects
SUBTLE. This is not visible from either file's API.

**H4 — The tempo-stretch formula is copied six times, and its window is copied a seventh.**
The fold → `foldedIn / out.bpm` → `coerceIn(0.75, 1.35)` idiom appears at
`PlacementEvaluator.kt:157-162`, `:419-424`, `:546-552`, `:746-748`,
`CandidateGenerator.kt:810-815`, `PairPlanner.kt:460-465`, `:1034-1038`.
`PlacementEvaluator.kt:58-60` defines `MIN_STRETCH_RATE/MAX_STRETCH_RATE` and
`recipes/ScriptExecutionGuard.kt:18-19` defines the same pair again
(`MIN_RATE/MAX_RATE`), while five of the planner sites use bare literals.
`PairPlanner.kt:1034` even derives the rate from `targetBpm` instead of the
incoming bpm, i.e. one copy already differs.
Separately the commit lead is defined twice: `planner/PlannerInput.kt:135-136,511`
(`MIN_COMMIT_LEAD_MS = 6_000`, `COMMIT_LEAD_BARS = 4`) and
`machine/MixMachineConfig.kt:12-14,72-73` (same numbers). Planning uses the first,
arming uses the second.
Change together: the renderer rate window and the commit lead are single product
invariants expressed in five files.

**H5 — The planner re-implements the interpreter's anchor maths and already disagrees with it.**
`PlacementEvaluator.authoredGainKnots` (`:608-677`) resolves `RecipeAnchor` → mix
milliseconds and expands equal-power curves so the planner can judge vocal
mitigation. `RecipeInterpreter` does the same in `AnchorCtx.rawAnchor/resolve`
(`:479-507`) and `expandShape` (`:1356-1389`) — same `2..32` step clamp, same
`0.005`/`1e-4` tolerances. The two are not equivalent: `PRE_FRAC` is `p * s` in the
evaluator (`PlacementEvaluator.kt:621`) but `aSec + p*(s - aSec)` in the
interpreter (`RecipeInterpreter.kt:485`), `A_PLUS_CAPPED_S` is `min(s, p*bar)` vs
`min(s, aSec + p*bar)` (`:624` vs `:488`), and `OUT_STOP`, `VOCAL_ENTRY`,
`FADE_START` are unsupported in the evaluator (`else -> null`, `:628`) so those
lanes score as "no mitigation" while they do execute.
Change together: every anchor semantics change or new anchor must land in both
files, or the planner scores a lane the renderer will not play.

**H6 — "Finished material" and "last peak" are recomputed in three places, and lyric spans have twin types.**
The last CHORUS/POST_CHORUS/HOOK/DROP end is recomputed at
`PlacementEvaluator.kt:778-783`, `:1619-1624` (`finishedMaterialFromMs`) and
`CandidateGenerator.kt:410-415` (exit-anchor reserve);
`TrackSignalOps.songArc.finalChorus` (`PlannerInput.kt:213-216`) is a fourth view
of the same fact used by `PlacementEvaluator.kt:811-816,1564-1572`.
`PairPlanner.kt:996-1029` then re-derives release/vocal-phrase ends from lyrics
separately.
`planner/PlannerInput.kt:28-37` `LyricSpanMs` and
`contracts/PerceptionContracts.kt:61-72` `LyricPhraseSpan` are identical value
types; conversion is manual at `AcousticMixVerifier.kt:98`, `:263-264` and app-side
at `app/.../TransitionPlanSelector.kt:352-357`.
Change together: any redefinition of "the track is finished" or of lyric-phrase
geometry.

**H7 — Machine state carries the same 8 fields 11 times, mirrored by a third copy.**
Each `MixState` subclass repeats
`pair/generation/djLevel/btLatencyMs/thermalLevel/backgrounded/userPaused` plus
`isPlaying/focusPaused` (`machine/MixContract.kt:113-402`).
`MixMachine.PrepFields` (`:89-152`) is a full mirror with hand-written
`asPrep`/`toState` mapping (`:154-174`), and four parallel `when`-chains each
enumerate the same states: `updateEnv` (`:1278-1295`), `applyPauseFlags`
(`:1260-1272`), `statePositionMs` (`:1338-1347`), `stateIsPlaying`/
`stateFocusPaused` (`:1349-1368`). `MixStateKind` (`MixContract.kt:37-49`) and
`MixUiPhase` (`contracts/MixUiState.kt:7-19`) duplicate the sealed hierarchy as
enums.
Adding one field to one state today means touching up to 7 sites; forgetting one
produces a silent "field not carried" bug (e.g. `Moved` at `:998-1003` omits
`planlessSinceMs/rendererSinceMs/prepSinceMs`).
Change together: any new state field or new state.

**H8 — The no-stem degradation block is written four times.**
The same `copy(usingNoStemVariant = true, preferNoStemVariant = true,
stemsRequired = 0, rendererSinceMs = null, buildStartMs = null)` +
`PrepareRenderer(useNoStemVariant = true)` appears at `MixMachine.kt:784-795`
(wall-clock deadline), `:819-829` (6 s before commit), `:979-986`
(`handleMissedCommit`), `:1234-1241` (`applyStemDegradation`). A fifth copy of the
readiness predicate `stemsReady || usingNoStemVariant || requiredStems.isEmpty()`
sits at `:589-590`, `:602`, `:623` and `MixUiProjection.kt:20,33`.
Change together: stem-degradation policy and readiness semantics.

**H9 — Bass-swap schedule is computed in the planner and again in the curve compiler.**
`ClubEnginePlanner.harmonicAndBass` (`:341-358`) writes `bassEdges` from a
per-technique table (`approach + 16*beat`, `+24*beat`, `thirdStage`, `swap`);
`recipes/ClubEngineCurves.kt:41-52` recomputes the same table when
`move.bassEdges` is null (`:74`). Two sources for the same automation instants, so
a repair pass that edits one can leave the other stale.
Change together: any change to bass-handover timing.

## 2. NEEDLESS LINKS

**N1 — Scoring reads display strings produced by the generator.**
`TransitionCandidate.exitReasonTag/entryReasonTag` (`CandidateGenerator.kt:29-30`)
are written as human text (`"Exit at section climax"`,
`"Entry on incoming buildup"`, `"entry_vocal_runway"`,
`CandidateGenerator.kt:52-57,219,459,533`) and also printed to the user
(`PlacementEvaluator.kt:1133`). Scoring then branches on those strings:
`PairPlanner.kt:229` (`"mellow-intro cliff penalty" !in verdict.reasons`),
`:718,:791,:793` (`entryReasonTag == ENTRY_BUILDUP_TAG`),
`PlacementEvaluator.kt:919` (`entryTag.contains("before vocal")`), `:948`,
`ClubEnginePlanner.kt:307-308`. A copy edit to a tag silently changes ranking, and
`structuredEntryTags` (`CandidateGenerator.kt:57`) is the only thing keeping the
protocol honest.
Change together: any tag wording change and every scoring branch.

**N2 — Learning is capped twice, in two modules that never reference each other.**
`learning/TasteModel.kt:220` (`MAX_WEIGHT = 0.3`) and `PairPlanner.kt:31`
(`TASTE_WEIGHT_CAP = 0.30`). `TasteModel` is the only producer,
`PairPlanner.tasteAdjustment` (`:34-35`) the only consumer, plus a decorative sort
key at `ClubEnginePlanner.kt:98`. Changing the cap requires editing both, and the
planner path silently re-clamps.
Also `TasteModel.deltaFor` (`:244-250`) is a second switch over `TasteSignal`
alongside the constants it returns.

**N3 — Mode/stretch tolerances are re-invented inside `TempoBridgePlanner` instead of using `DjLevel`.**
`TempoBridgePlanner.sharedGlide` (`:16-28`) hardcodes `.04`/`.03`/`.12` while
`DjLevel.maxStretch` is `.04`/`.09`/`.12` (`EngineVersion.kt:31-33`);
`isWideGap` uses `.18` (`:13-14`), `candidates` uses `.06`, `.045`, `.18`
(`:35,45,60,74`). CLUB can therefore glide at 12 % while the level's own cap is
9 %, and `PlacementEvaluator` will judge the same pair with the 9 % window.

## 3. SURPLUS

**S1 — `PlannerRequest.deferAcousticVerification` is never read.**
Declared at `planner/PlannerInput.kt:67`, set to `true` by every production caller
(`app/.../TransitionPlanSelector.kt:147`, `PairPreparer.kt:892,1094,1777`), never
consumed anywhere in the repo (verified by repo-wide grep). Meanwhile
`ClubEnginePlanner.kt:88` and `ArchetypeChoreographer.kt:120` always run
`verifyWithRepair`, and `docs/reference/VC112_APP_SPEC.md:553` and
`VC111_APP_SPEC.md:545` document the flag as a real behaviour. Delete the field or
implement it; today it is a documented lie.

**S2 — `MixMachineConfig` is a configuration object with no production configuration.**
All ten knobs (`machine/MixMachineConfig.kt:10-54`) are only ever used at
`DEFAULT` (`MixMachine.kt:30,38,70,84`); the single non-default construction is a
test (`MixPrepLifecycleTest.kt:243`). The values belong where they are enforced,
not in an injectable object.

**S3 — Refusal taxonomy carries codes nothing can emit.**
`contracts/MixOutcome.kt:46-196`: `WAITING_ON_LYRICS`, `MUSIC_VIDEO_EXCLUDED`,
`PLAYBACK_SPEED_NOT_ONE`, `SKIP_SILENCE_ENABLED`, `SLEEP_TIMER_ACTIVE`,
`SOURCE_BACKED_ANALYSIS`, `OUTPUT_UNSUPPORTED`, `NO_STANDBY_SINK`, `SUNG_VETO`,
`CROWN_RAMP_BUDGET`, `STALE_LOOP_START_PASSED` have zero references in the whole
Kotlin tree, while every consumer switch/badge has to account for them.

**S4 — Disabled-recipe machinery stays live.**
`RecipeFxType.ROLL`, `LOOP_ROLL` and `GATE` only occur in `C8.json` (which is
`enabled:false`) and nowhere else in the catalog;
`RecipeLinter.checkForbiddenRollStutter` (`:127-161`) turns any enabled occurrence
into an ERROR. Yet `CandidateGenerator.selectGeometries` (`:836-840`),
`isLoopEligible` (`:895-897`) and the whole `GateFxParams` / `GATE_DEPTH` /
`CAP_STUTTER` plumbing (`TransitionScriptV1.kt:398-407`;
`ScriptExecutionGuard.kt:320,333,341,354,382,490`) exist to run it. Same shape:
`F2/F7/F9` stay in the catalog and lint report purely to be refused.

**S5 — Micro-wrappers with no behaviour of their own.**
`MixMachine.uiStateFor` (`:84-85`) is a pass-through to `MixUiProjection`;
`AcousticProbeWindow.masterShortTermLufs` / `masterTruePeakDbtp`
(`AcousticMixVerifier.kt:47-48`) are unused aliases; `Double?.orDefault` is
defined twice (`ClubEnginePlanner.kt:403`, `AcousticMixVerifier.kt:502`);
`round3` (`PairPlanner.kt:1136`) truncates while the rest of the module rounds.

## 4. SPECIAL CASES

**X1 — A per-recipe-id scoring table stands where catalog traits belong.**
`PairPlanner.scoreRecipe` (`:769-807`) hand-tunes craft bonuses for `C3/F4`, `C4`,
`C1`, `F3`, `F12`, `C7`, `F1`, `F8`, `C5`, `F_LOOP_CARRY`, plus
`EXPRESSIVE_FESTIVAL_IDS` (`:32`), a 16-bar craft set (`:713-716`) and a bold-move
set (`:727-730`). Because of H3 they only affect SUBTLE.

**X2 — One rule, four implementations: "S5 does not swap bass".**
`RecipeInterpreter.kt:464`, `recipes/ChoreoGuard.kt:136` and `:209`, and
`ScriptExecutionGuard.kt:61`, plus `PairPlanner.kt:145,516-527` and
`ForbiddenFxGuard.kt:67,69`. The catalog already carries `swapsBass`
(`PlannerInput.kt:105`, `S5` sets `swapsBass = false` at
`BuiltInRecipeCatalog.kt:125`), but the id comparison is what the execution path
trusts.

**X3 — `PairPlanner.kt:145` makes the CLUB S5 branch unreachable.**
`rank()` skips `S5` at CLUB before eligibility (`:145`), yet
`checkRecipeEligibility` still contains a full CLUB S5 refusal with a different
condition (`:520-527`), so that branch can never run. `selectLastResortRecipe.
law3Allowed` (`:871-881`) is a third copy of the same S5/S4/C2 policy.

**X4 — Level allowlists live in the guard as literal id sets.**
`ForbiddenFxGuard.modeRefusal` (`:66-72`) encodes per-level recipe policy as
`id !in setOf(null, "S1", "S4", "S5", "S6")` (FESTIVAL) and
`id !in setOf(null, "S4", "S5", "C2", "F5")` (CLUB), plus
`id == move?.trueDjRecipeId`. Queried from six sites, each passing `null` for
`move` and therefore taking a different branch.

**X5 — Per-id rack tuning inside the compiler.**
`RecipeInterpreter.kt:1619-1627` maps ids to five `profile` strings and
`:1654-1691` hardcodes hall/echo/wash/unmask values per profile with per-id
exceptions (`F4`, `C4`, `F11`, `C7`, `S2`, `S1/S5`, `F_LOOP_CARRY`). An id outside
the table gets `null` rack (`:1626`).

## Comments that only restate the code

- `contracts/EngineVersion.kt:8-15` — KDoc restating constant names.
- `contracts/RecipeV2.kt:56,68` — doc over `StepTimeV2`/`WaypointV2`.
- `machine/MixContract.kt:408-409,83-84` — "Exact state/event category discriminator."
- `machine/MixMachineConfig.kt:76-77` — doc above `val DEFAULT = MixMachineConfig()`.
- `learning/TasteModel.kt:156-160` — "Raw per-recipe weights (defensive copy)."
- `planner/PairPlanner.kt:913` — restates `inEarnedPayoffBand`.

## Tests that cannot fail (or only mirror the implementation)

- `commonTest/.../machine/MixMachinePropertyTest.kt:30-34,762-777`: harness
  "mirror[s] that exact condition" of `MixMachine.canFireAt`; asserts the reducer
  agrees with a copy of its own predicate.
- `jvmTest/.../recipes/RecipeThreeWayParityTest.kt:44-48`: "3-way parity" compares
  only `enabled`, `name`, `description`, `fxTags`; not the derived
  `minPreRollBars`, `maxPreRollBars`, `isDropRecipe`, `isCut`, `swapsBass`,
  `requiresInDrop`.
- `commonTest/.../recipes/FxCoverageAndInvariantsTest.kt:52-66`: `directFx` is a
  third copy of the FX derivation, then asserts the three copies are equal.
- Tautologies: `FxCoverageAndInvariantsTest.kt:39` (`assertEquals(28, ...)`) and
  `DjRecipeCatalogPolishTest.kt:69` ("the two catalogs were edited together").
