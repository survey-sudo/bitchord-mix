# Audit B — playback / djmix / loopmix / smart / ui-djmix

Scope: app/src/main/java/com/music/bitchord/playback/{djmix,loopmix,smart} +
app/src/main/java/com/music/bitchord/ui/djmix, with cross-module evidence where
coupling lives. Claims verified by reading surrounding code and grepping usages.

## 1. HIDDEN LINKS

### 1.1 MixViewPublisher.kt:189 — AppSettings used as the Automix UI event bus
Playback writes shared AppSettings MutableStateFlows directly from 8+ files /
~52 call sites: smartMixView/smartMixPreview (MixViewPublisher.kt:281-282,375,472,
503; VisualFeedPublisher.kt:368,381), smartMixInProgress (VisualFeedPublisher.kt:
169; LoopArmDriver.kt:1103; FadeExecutionDriver.kt:664; BailFallbackHandler.kt:
630,794), smartTransitionWindow (LoopArmDriver.kt:902,1102; PrepCoordinator.kt:
210,848; BailFallbackHandler.kt:227,441,477; TickEngine.kt:414),
automixStatus/automixDetail (MixStatusDescriber.kt:123-125), smartMixBlend
(MixViewPublisher.kt:189; LoopMixDriver.kt:249), smartMixProgress
(MixViewPublisher.kt:466; FadeExecutionDriver.kt:957), smartAnalysis
(PrepAnalysisCoordinator.kt:189). UI reads via AndroidPlayerHost.kt:477-486 and
MiniPlayer.kt:546. Lifecycle of one visual state is split across 8 writers with
no single owner; clearing requires touching MixViewPublisher, BailFallbackHandler,
FadeExecutionDriver, LoopArmDriver, TickEngine together.

### 1.2 LoopQualification.kt:58 — planner/decode reads process-wide AutomixV2Choreo singleton through default arguments
AutomixV2Choreo (shared/.../smart/choreo/AutomixV2Choreo.kt:52-80) is a mutable
object (enabled, level, useStems, retimeEntry, overridePhraseScripts, seed,
minScore, history). Set from AppSettings.kt:1100 and :1478; read implicitly where
callers omit params: LoopQualification.decodeRequirements/
preparedCoverageRefusal (LoopQualification.kt:58,66), DeckKnotBuilder.
buildDeckKnots (DeckKnotBuilder.kt:67), LoopMixSession (LoopMixSession.kt:329,
382,394), StemWindowPlanner.kt:986, ChoreoSessionGlue.kt:96-105,302,
Choreographer.kt:475,544, MoveCatalog.kt:174,326-329. A frozen plan can be
decoded/covered at the current global level instead of the level it was frozen
at. Tests must reset the singleton (RecipesTest.kt:27-30, ChoreographerTest.kt:
22-25) — the tell.

### 1.3 MixStatusDescriber.kt:38 — recipe display metadata duplicated and divergent
vc105MoveProfile hard-codes a second recipe→name table for all 28 ids
(MixStatusDescriber.kt:47-77). Already drifted from BuiltInRecipeCatalog.kt:
32-147: S1 "Velvet Blend" vs "Smooth blend"; S4 "FDN Freeze Exit" vs "Echo out";
F1 "Buildup to Drop" vs "Riser drop"; F5 "Tunnel Wash" vs "Tunnel"; F10 "Echo
Freeze" vs "Polyrhythmic Drop Bridge". Related hard-coded metadata in
PairPreparer.kt:2039-2041 (falls back to "S1"/"Smooth blend") and
PairPreparer.kt:2272 (ABRUPT_RECIPE_IDS = F2,F7,F9 duplicating catalog
abruptness; used at :602). Test MixExecutorPolicyAndSafetyTest.kt:126-131 asserts
the duplicate table, so drift passes.

### 1.4 MixStatusDescriber.kt:342 — "Clean Handover" recomputed by five predicates
MixStatusDescriber.kt:342-344 (mixSummary/clean_handover/overlap 0..350),
:381 (threshold only), :424-425 (recipeName/placementReasons),
VisualFeedPublisher.kt:427-428 and PairPreparer.kt:216-217 (name/reason only);
canonical rule in shared/.../CommittedExecutionDescriptor.kt:91,117. Same inputs,
different answers per screen.

### 1.5 MixStatusDescriber.kt:396 — committedFacts projection copied into VisualFeedPublisher
MixStatusDescriber.committedFacts (:396-451) and VisualFeedPublisher.
committedFactsFor (:395-439) are near-identical builders of
CommittedExecutionFacts: same usingNoStem when-chain over MixState, rendererTier/
heroUpgradeOpen chains, requiredStems, placementCleanHandover predicate, defaults.
Every new MixState variant/field must be added twice.

### 1.6 ui/djmix/AutomixUiFormatting.kt:7 — player chip/readiness copy implemented twice (app vs sharedUi) + duplicated helpers
App: chipTextFor (:7-33), readinessText/readinessContentDescription (:41-64),
formatMmSs (:36-39), MOVED_VISIBLE_MS = 3_000 (:73). Shared/live:
sharedUi/.../player/AutomixUiFormatting.kt:45-70 (automixChipLabel), :73-100
(inspectorReadinessText/...ContentDescription), AutomixMotion.kt:39
(MOVED_NOTICE_DURATION_MS = 3_000). formatMmSs (:36) is byte-identical to
formatCountdownMmSs (MixStatusDescriber.kt:32-35).

### 1.7 TransitionPlanSelector.kt:272 — two DjLevel enums with hand-written mappers
djmix-core contracts.DjLevel (EngineVersion.kt:19) and shared smart.choreo.DjLevel
(AutomixV2Choreo.kt:21). Mapping hand-written at TransitionPlanSelector.kt:
272-276 (used PairPreparer.kt:2315), PrepCoordinator.kt:159-172 (both ways), plus
display names in DjmixDeveloperSettingsSheet.kt:248-251 and
AutomixFirstRunDialog.kt:130-132.

### 1.8 MixExecutor.kt:151 — flag snapshot read through three paths with inconsistent fail-closed defaults
MixExecutor.flagsProvider default flags?.flags?.value ?: FlagsSnapshot.defaults()
(:151) fail-open; MixExecutor.flagsSnapshot() fallback safeMode=true (:753-754)
and policyRefusal fallback (:468-469) fail-closed; DjmixServices.
processFlagsSnapshot() fallback defaults() (:714-715) fail-open (used by
StemAvailability.kt:125, PairPreparer.kt:1904); DjmixServices.flags/flagsSource
default (:158). Missing flag source can allow a Festival recipe or force safe
mode depending on entry point. PairPreparer mixes retainedMixOwner?.
flagsSnapshot() with processFlagsSnapshot().

## 2. NEEDLESS LINKS

### 2.1 CrossfadeController.kt:470 — one anonymous object implements 7 host interfaces over the controller's whole internal state
object : BailFallbackHandlerHost, FadeExecutionDriverHost, TickEngineHost,
VisualFeedPublisherHost, PrepCoordinatorHost, PrepAnalysisCoordinatorHost,
CoordinatorBindingsHost, backed by CoordinatorBindingsHost (~124 mutable members,
CoordinatorBindings.kt:28-151) and CoordinatorCallbacks (~100 methods,
CoordinatorCallbacks.kt:24-126). CoordinatorBindings re-exposes all of it as 5
more hosts (:157-656) that mostly forward 1:1. Every coordinator is tied to the
controller's entire mutable surface; CrossfadeController also has dozens of
one-line delegations (:160-302,1298-1811).

### 2.2 LoopQualification.kt:11 — one-line forwarding facade over PlaybackGeometryQualification
Every public member delegates 1:1 (LoopQualification.kt:13-87). Only own logic:
geometryFailureClass global (:19-24) and default AutomixV2Choreo.level args. A
shallow facade; shared signature changes require editing both; LoopMixSession
call sites depend on it.

## 3. SURPLUS

### 3.1 ui/djmix/MixInspectorSheetV3.kt:89 — entire Inspector sheet and player chip are unreachable
MixInspectorSheetV3 (and MixInspectorContent :127) has no reference outside its
own file; AutomixStatusChip (AutomixStatusChip.kt:40) has none either. Live
equivalents: sharedUi/.../player/MixViewPopup.kt:227 and AutomixMotion.kt
(rememberAutomixChipLabel). chipTextFor, readinessText,
readinessContentDescription, formatMmSs, MOVED_VISIBLE_MS and the
inspectorTasteBadge/inspectorWhyText wrappers are production-dead.

### 3.2 shared/.../smart/NpuRuntime.kt:37 — NPU subsystem gated by const RUNTIME_AVAILABLE = false
Compile-time false, so every guarded branch is dead: DjmixDeveloperSettingsSheet.
kt:184-199 (self-test), AppSettings.kt:314,1103,1490, InferenceBackend.kt:142-146,
StemAvailability.kt:183,339 / OrchardNpuBridge / NpuSelfTestRunner.
NpuSupport.QNN_ENABLED also const false (NpuSupport.kt:14). Whole
playback/djmix/npu surface, installedPolicy (NpuRuntime.kt:41-49) and NPU settings
UI exist for behaviour that can never vary.

### 3.3 CoordinatorTiming.kt:55 — dead HARD_LOOP_REFUSALS; loopBail overloads duplicated
HARD_LOOP_REFUSALS (:55-65) has no reader (only definition + doc mention in
MixOutcome.kt:42); refusal strings produced inline in LoopArmDriver.kt:296-303,
318,353, PrepCoordinator.kt:187-190, MixEventRouter.kt:266. loopBail declared
twice at each layer: CoordinatorCallbacks.kt:75-76, LoopMixDriver.kt:415-428,
CrossfadeController.kt:2131-2145. The 4-arg overload is 5-arg(force=true).

## 4. SPECIAL CASES

### 4.1 TransitionPlanSelector.kt:111 — mode/recipe carve-outs that bypass the planner
input.preferStraight && missing analysis returns straight fallback for SUBTLE/CLUB
but refuses for FESTIVAL (:111-114) — FESTIVAL never reaches PairPlanner.
CLUB + S5 returns forbidden_mode_move:CLUB:S5 (:120-121). S1/S5 semantics
re-stated in DjmixFlags.SAFE_MODE_RECIPE_IDS (DjmixFlags.kt:112), selector CLUB
rule (:120), UI strings (DjmixDeveloperSettingsSheet.kt:168,220;
SettingsSheet.kt:1197), Choreographer.kt:56-62,230.

### 4.2 LoopMixSession.kt:622 — swallowed parallel-decode failure with serial retry
Two-way parallel decode wrapped in try/catch { decode(OUT) to decode(IN) }
(:622-625): first exception dropped, work redone serially, fallback error reported
as generic decode_*_unavailable (:628-629). Hides cause, doubles decode work, no
telemetry for "parallel failed".

## Comments that only restate the code
- diagnostics/DjmixFlags.kt:59,63,66,69,72 — "/** True when ... is killed */" over
  one-line isKilled.
- ui/djmix/DjmixDeveloperSettingsSheet.kt:91 ("// Force level."), :114
  ("// Force recipe."), :156 ("// Switches."), :175 ("// Actions.").
- playback/djmix/DjmixFlags.kt:87 — "/** Effective DJ level after the forceLevel
  pin. */" over forceLevel ?: current.

## Tests that cannot fail / only repeat the implementation
- LyricsLookupKeyTest.kt:19 — assertEquals(key(), key()).
- AutomixStatusChipTest.kt and MixInspectorFormattingTest.kt — target the
  production-dead chip/readiness helpers; MixInspectorFormattingTest.kt:61-62
  asserts pass-through wrappers equal shared functions.
- MixExecutorPolicyAndSafetyTest.kt:126-131 — asserts duplicate vc105MoveProfile
  name table, so catalog drift passes silently.

## Verification note
MixStatusDescriber.kt:32 formatCountdownMmSs and AutomixUiFormatting.kt:36
formatMmSs are identical; MOVED_VISIBLE_MS (AutomixUiFormatting.kt:73) and
MOVED_NOTICE_DURATION_MS (AutomixMotion.kt:39) both 3_000L.
