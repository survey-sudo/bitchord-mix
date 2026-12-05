# Audit C — shared/smart + djmix-render + module seams

Scope: shared/src/commonMain/.../playback/smart, shared/src/jvmSharedMain/.../smart,
djmix-render/src, djmix-core <-> app/shared seams. No edits/builds.

Boundary note: djmix-core commonMain imports no java.*/I/O (only jvmMain CLI);
shared never imports app. Problems are duplicated knowledge and dead seams, not
inverted imports.

## 1. HIDDEN LINKS

**C-H1 — Flag bundle schema defined twice, writer vs reader, no shared type.**
app/.../djmix/diagnostics/DiagnosticsBundler.kt:180-218 writes entry names,
DiagnosticsManifest (:75), BundleEntryStatus (:65), AnalysisSummary (:37);
djmix-render/.../FlagBundleReader.kt:16-25 re-declares entry-name set, byte limits,
sha regex; RenderContract.kt:19,23,41 re-declares FlagEntryStatus/FlagManifest/
CapturedFlags field-for-field vs BundleEntryStatus/DiagnosticsManifest/
FlagsSnapshot (app/.../diagnostics/DjmixFlags.kt:49); BundleReplayEngine.kt:243-264
hard-codes analysis_summary.json fields; limits triplicated (FlagBundleReader.kt:
22-24, NativeRenderBackend.kt:14-15, BundleReplayEngine.kt:126). Rename in writer =
runtime INVALID_JSON/MISSING_ENTRY, no compile error.

**C-H2 — Recipe catalog exists five times; two disagree on the same id.**
BundledRecipesJson.kt embeds 28 JSON strings; djmix-core resources/recipes/*.json;
app/src/main/assets/recipes/*.json (synced only by RecipeThreeWayParityTest);
BuiltInRecipeCatalog.kt is a fourth descriptor model; shared/.../choreo/Recipes.kt:98
is a fifth independent catalog used live by ChoreoScriptBuilder. Same id, different
data: Recipes.kt:102 S1.stretchCap = 0.03 vs resources/recipes/S1.json maxTempoGap
0.12. Parity test does not cover the choreo catalog.

**C-H3 — Core contract enums re-declared in shared/smart with manual "must match".**
contracts/EngineVersion.kt:19-45 vs choreo/AutomixV2Choreo.kt:21-47: DjLevel
duplicated incl. values/maxStretch, comment says must match core planner.
DeckTarget duplicated EngineVersion.kt:49 vs choreo/RecipeModels.kt:53; StemKind
EngineVersion.kt:59 vs Stems.kt:30.

**C-H4 — BUILD/DROP section detection implemented three times with diverging gates.**
SongMaps.kt:60-93, SongSections.kt:251-309, StructureAnalyzer.kt:810-835 use the
same threshold family (0.16/0.9/1.15/0.12/1.05) but StructureAnalyzer uses
delta >= 0.08 while the others use >= 0.05; SongMaps comments that it matches
paintBuildDrop. Plan cues and summaries can disagree.

**C-H5 — Vocal-bar measurement copied; gate mirrored as a literal.**
SongMaps.kt:310-334, :360-430 (gate 0.22, mean > 0.08, above >= 2, peak >= 0.35)
reproduced in SongMapEnrichment.kt:46-71; gate copied as
VOCAL_BAR_GATE = 0.22f at shared/.../djmix/store/TrackAnalysisV3Mapper.kt:59-60
(comment: mirrored from SongMaps internal).

**C-H6 — Plan reason/policyReasons used as an untyped control channel.**
DjMix.kt:281,361,395,402 branch on reason.endsWith(":catch-up") and
reason.contains("decline-to-mix"); LocalBlendAdmission.MARKER embedded in
policyReasons at TransitionPlanner.kt:786-788 and queried at DjMix.kt:283,396 /
TransitionPlanner.kt:452; vocal-collision boundary 0.18 duplicated DjMix.kt:123 vs
LocalBlendAdmission.kt:126.

**C-H7 — Model identity (filename + SHA-256) declared twice across modules.**
StemModelStore.kt:83-84,130-131 pins scnet.int8.onnx / vocals_umxhq_int8.onnx with
SHAs; app/.../smart/AutomixModels.kt:111-119 re-declares filenames + identical SHAs;
VocalTracker.kt:514 and VocalPresence.kt:237 keep MODEL_ASSET names separately.

**C-H8 — Device/stem RAM gate copy-pasted with only the setting name changed.**
StemAvailability.kt:376-388 (canUseV2Stems) and :401-414 (canUseWindowedStems) have
byte-identical isLowRamDevice + 6 GB / memoryClass >= 256 bodies; only the
AppSettings flag differs.

## 2. NEEDLESS LINKS

**C-N1 — NpuSession.open ignores five of nine parameters, every caller threads them.**
NpuSession.kt:194-205 accepts config, vendor, backendPath, cacheDir, socModel,
acceptsFixedShape but only uses modelPath, threads, allowUnverifiedNnapi (:207).
Each engine carries the same four provider lambdas: VocalTracker.kt:237-240,
VocalPresence.kt:46-49, OrtStemEngine.kt:87-90,301-304, BeatTracker.kt:62-65, then
passes them at VocalTracker.kt:257, VocalPresence.kt:77, OrtStemEngine.kt:228-230,
BeatTracker.kt:133-136.

**C-N2 — Stable plan concretization depends on experimental choreo subsystem and shares its package with app.**
shared/.../djmix/PlaybackPlanConcretizer.kt:23-25,211,229 imports choreo.DjLevel,
choreo.RecipeId, choreo.PlaybackChoreoPreparation from "AUTOMIX-V2(E)". Package
com.music.bitchord.playback.djmix spans modules (StraightRatePolicy.kt,
CanonicalGeometryBuilder.kt, PlaybackPlanConcretizer.kt, store/... in shared;
TransitionPlanSelector.kt, ChoreoScriptBuilder.kt, StraightMixGeometry.kt in app),
so internal visibility/test access do not follow module boundaries.

## 3. SURPLUS

**C-S1 — Legacy QNN option/self-test API and GPU-probe path have no production caller.**
NpuSupport.kt:46-86 (shouldAttemptQnn, shouldAttempt, resolveProvider,
defaultProvider, qnnProviderOptions, qnnSessionConfig) referenced only by
NpuSupportTest; NpuRuntime.kt:161-196,245-276 test-only; runtimeEnabled() (:31-32)
unused; NpuSession.kt:131-175 GPU probe/blacklist test-only; openQnn/
openQnnDiagnostic (:314-336) always refuse.

**C-S2 — Dead config: 19 unused PhraseConfig constants, unreachable tempo policy branch, 10 stem flags unbound.**
PhraseConfig.kt:15,24-25,35-36,91,108-110,152,155,157,159,170-171,174-178 unused
(grep-verified list in audit); PhrasePlanner.kt:66,960 branch on
TEMPO_POLICY == "b" where it is const "b" (PhraseConfig.kt:65), so "a" unreachable;
Stems.kt:77-117 declares 12 @Volatile flags, only AutomixV2Stems.enabled written
(AppSettings.kt:1102,1484); rest test-only.

**C-S3 — Dead production code kept "for later": ReleaseSplice, write-only TransitionEvidenceCache, pass-through replayReducer.**
ReleaseSplice.kt:17 only ReleaseSpliceTest (app mention is a comment in
LoopMixSession.kt:1099). TransitionEvidence.kt:103-110 recent/recentJson read only
by tests; planner only writes (TransitionPlanner.kt:389,826,849); doc claim that
evidence reaches automix-telemetry.jsonl is false. RenderContract.kt:109-110
replayReducer aliases MixMachine.replay, used only by a test.

## 4. SPECIAL CASES

**C-X1 — Two parallel NPU gate stacks and two self-test verdict systems, both permanently off.**
NpuRuntime.kt:37 (RUNTIME_AVAILABLE=false) and NpuSupport.kt:14 (QNN_ENABLED=false)
gate stack 1 installed by app/.../smart/NpuAndroid.kt:66-81 with NpuPolicy/
NpuVerdict (NpuPolicy.kt:7-118); stack 2 in StemAvailability.kt:175-257 +
OrchardNpuBridge/ModelRegistry/NpuSelfTestRunner with own retry/backoff
(StemAvailability.kt:146-165,416-424) and verdict record. Both read
automixNpuEnabled and npu_qnn kill switch; productionQnnAllowed() bridges them
(InferenceBackend.kt:142-146). NpuRuntime.kt:410,413 identical five-element list
under two names.

**C-X2 — Hard-coded per-SoC / per-model ids and swallowed failures.**
NpuRuntime.kt:114-120 special-cases SM8635 -> HtpTarget(73,68), SM8550/QCS8550 ->
(73,null), else null. NpuSession.kt:180 pins VERIFIED_CPU_MODELS =
["nirovi_int8.ort","syvenu.ort"] for 2-thread cap. StemAvailability.kt:265-302
special-cases role "beat"/"vocal" against literal ids nirovi-cpu/syvenu-cpu/
nirovi-qnn/syvenu-qnn and backend qnn-v73. Swallowed failures:
NpuSession.kt:352-359 warnSafely; StemAvailability.kt:217-221 catch->retry
forever; SongMapEnrichment.kt:116-118 runCatching keeps unrefreshed map silently.

## Comments that restate code
- NpuSession.kt:275 (close narrates itself)
- NpuPolicy.kt:120 (reset)
- NpuSupport.kt:58 (QNN EP options summary)

## Tests that cannot fail
- djmix-render/.../BundleReplayTest.kt:107-109 — replayReducer is MixMachine.replay;
  both assertions are f(x)==f(x).
- app/.../DiagnosticsBundlerCompletenessTest.kt:60-66 — hard-codes bundle entry
  names (third copy of C-H1 schema), checks writer against a copy of writer.
- shared/.../Djmix17QualityTest.kt:102 — duplicates literal provenance string that
  AnalysisStore.kt:401 stores instead of reading the constant.
