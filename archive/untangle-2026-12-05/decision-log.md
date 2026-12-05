# Untangle decision log — AutoMix path

Date: 2026-12-05. Scope: `app/.../playback`, `app/.../ui/djmix`, `djmix-core/src`,
`djmix-render/src`, `shared/.../playback/smart`. Options: structural untangle +
comments cleanup + tests cleanup. Source of method: `untangle-codebase` skill.

No code changes are made until the problem list below is complete and the
redesign is agreed. Evidence is file:line; claims are verified by reading code
and grepping usages.

## Git evidence (last 400 commits touching the AutoMix path, 321 analyzed)

Top coupled pairs (changed in the same commit):

| Commits | Pair |
|---|---|
| 16 | `PlaybackService.kt` ↔ `CrossfadeController.kt` |
| 10 | `CrossfadeController.kt` ↔ `loopmix/LoopMixSession.kt` |
| 10 | `PlaybackService.kt` ↔ `PlayerConnection.kt` |
| 8 | `CrossfadeController.kt` ↔ `smart/TrackAnalyzer.kt` |
| 7 | `PlaybackService.kt` ↔ `smart/TrackAnalyzer.kt` |
| 7 | `PlaybackService.kt` ↔ `AudioCache.kt` |
| 6 | `CrossfadeController.kt` ↔ `djmix/PairPreparer.kt` |
| 6 | `PairPreparer.kt` ↔ `djmix/PrepCoordinator.kt` |
| 6 | `PairPreparer.kt` ↔ `smart/TrackAnalyzer.kt` |
| 6 | `planner/CandidateGenerator.kt` ↔ `planner/PairPlanner.kt` |

Top churn files: `PlaybackService.kt` (108), `CrossfadeController.kt` (46),
`smart/TrackAnalyzer.kt` (23), `playback/AutoMixVisualState.kt` (18),
`PlayerConnection.kt` (18), `djmix/PairPreparer.kt` (16),
`loopmix/LoopMixSession.kt` (16).

Read: the transition feature is split across a 108-change service, a 46-change
controller, the loopmix session and the pair preparer. That is the strongest
"pieces that change together are not together" signal in the path.

## Findings

Full fragments: [audit-core.md](audit-core.md), [audit-playback.md](audit-playback.md).
IDs below are stable references for the fix batches.

### Hidden links

- H1 recipe catalog exists three times (JSON assets, BundledRecipesJson strings,
  BuiltInRecipeCatalog descriptors); device and audition derive different
  pre-roll/overlap values. [core]
- H2 one recipe spans five id-keyed tables (catalog, choreographer technique map,
  DjTechnique chains, interpreter rack table, planner sets). [core]
- H3 CLUB/FESTIVAL bypass PairPlanner.rank; its level rules are dead. [core]
- H4 tempo-stretch formula copied 6×; commit lead defined twice. [core]
- H5 planner re-implements interpreter anchor maths and disagrees. [core]
- H6 "finished material"/last peak computed in 3-4 places; twin lyric span types. [core]
- H7 MixState repeats 8 env fields 11×; PrepFields mirror + 4 when-chains. [core]
- H8 no-stem degradation block written 4×; readiness predicate 5×. [core]
- H9 bass-swap schedule computed in planner and curve compiler. [core]
- P1 AppSettings used as the Automix UI event bus (8 writers, ~52 sites). [playback]
- P2 AutomixV2Choreo singleton read through default args in planner/decode. [playback]
- P3 recipe display names duplicated in MixStatusDescriber + PairPreparer. [playback]
- P4 "Clean Handover" recomputed by 5 predicates. [playback]
- P5 committedFacts projection copied into VisualFeedPublisher. [playback]
- P6 chip/readiness copy implemented twice (app dead vs sharedUi live). [playback]
- P7 two DjLevel enums + hand-written mappers. [playback]
- P8 flag snapshots read through three paths with inconsistent fail-closed defaults. [playback]

### Needless links

- N1 scoring branches on display strings produced by the generator. [core]
- N2 taste cap defined in TasteModel and PairPlanner. [core]
- N3 TempoBridgePlanner hardcodes level stretch tolerances instead of DjLevel. [core]
- P9 one anonymous host implements 7 interfaces over the whole controller state. [playback]
- P10 LoopQualification is a 1:1 forwarding facade. [playback]

### Surplus

- S1 PlannerRequest.deferAcousticVerification never read (documented as behaviour). [core]
- S2 MixMachineConfig config object has no production configuration. [core]
- S3 refusal codes with zero emitters. [core]
- S4 roll/gate machinery only reachable through a disabled recipe; forbidden
  recipes kept solely to be refused. [core]
- S5 micro-wrappers/duplicate helpers. [core]
- P11 dead Inspector sheet + AutomixStatusChip + app-side formatting. [playback]
- P12 NPU subsystem behind compile-time false gates. [playback]
- P13 dead HARD_LOOP_REFUSALS; duplicate loopBail overloads. [playback]

### Special cases

- X1 per-recipe-id scoring tables instead of catalog traits. [core]
- X2 "S5 does not swap bass" implemented 4×. [core]
- X3 unreachable CLUB S5 branch + third policy copy in last-resort. [core]
- X4 level allowlists as literal id sets in ForbiddenFxGuard. [core]
- X5 per-id rack tuning inside the interpreter. [core]
- P14 TransitionPlanSelector mode/recipe carve-outs that bypass the planner. [playback]
- P15 swallowed parallel-decode failure with serial retry. [playback]

### Comments that only restate the code

See audit fragments. Highest-count: EngineVersion KDocs, DjmixFlags "killed"
KDocs, developer-sheet section comments, MixContract discriminator KDocs.

### Tests that cannot fail / repeat the implementation

See audit fragments: MixMachinePropertyTest (mirrors canFireAt),
RecipeThreeWayParityTest (omits derived traits), FxCoverageAndInvariantsTest
(third FX derivation), LyricsLookupKeyTest (tautology), dead-UI tests,
MixExecutorPolicyAndSafetyTest (asserts the duplicate name table).

## Redesign (one fix above several problems)

Full fragments: audit-core.md, audit-playback.md, audit-shared-render.md.

**R1 — One recipe definition (biggest lever).** Extend the recipe JSON with the
traits now hand-written elsewhere: `moveName` (the DJ-move label currently in
MixStatusDescriber), planner pre-roll/overlap bounds, `isCut`/`isDropRecipe`,
allowed levels, technique id and rack profile/tuning. Generate `BundledRecipesJson`
from the JSON assets with a checked-in sync script + test; derive
`BuiltInRecipeCatalog.entries` from that bundle; make the choreo catalog,
interpreter rack, planner id sets, status labels and UI read the same descriptor.
Solves A-H1/H2, B-P3, C-H2, A-X1/X4/X5, part of A-X2.
Tradeoff: additive JSON fields (schema stays 2), one generated file, one sync test.
Behavior preserved by encoding today's device-side trait values, not today's
audition-derived ones.

**R2 — One planning context (no mutable globals).** Pass an explicit
`PlanContext(level, flags, frozenLevel)` through selection/prep/decode; remove
`AutomixV2Choreo` default-arg reads and the dual DjLevel enum; one mapper; one
flags provider with a fail-closed default. Solves B-P2/P7/P8, C-H3, N2 seam.
Tradeoff: many call sites; missing flags now fail closed (safety fix).

**R3 — One planner route (decision D1).** `PairPlanner.planPortfolio` silently
returns ClubEngine output for CLUB/FESTIVAL, so its level rules never run. Either
port the intended rules into ClubEnginePlanner (behavior change; needs audition)
or delete the dead rules and keep ClubEngine as the only CLUB/FESTIVAL planner.
Also fold the selector's FESTIVAL/S5 carve-outs into the router. Solves A-H3,
B-P14, A-X3.

**R4 — One execution projection and UI sink.** `CommittedExecutionDescriptor` is
the only clean-handover/facts rule; one facts builder; one command/event sink
replaces the 8 direct AppSettings writers; only `sharedUi` formats player copy.
Solves B-P1/P4/P5/P6, deletes B-P11.
Tradeoff: UI event plumbing; keep Compose state compatible.

**R5 — One timing/anchor module.** Own stretch window, commit lead, taste cap,
anchor resolution and "finished material" in one place shared by planner and
interpreter; make TempoBridgePlanner use `DjLevel.maxStretch`. Solves A-H4/H5/H6,
N2/N3. Behavior-sensitive: anchor and stretch corrections change candidate
scores; needs audition evidence.

**R6 — Delete surplus / consolidate state.** Remove S1-S5, B-P12/P13, C-S1/S3
(decision D2 for the NPU surface); collapse MixState env into one field group and
one no-stem degradation path. Solves A-H7/H8, C-X1.

**R7 — Comments and tests last.** Remove restating comments; replace mirror tests
with behavior tests; delete tautologies and dead-UI tests.

### Decisions needed

- **D1 (R3):** port the dead CLUB/FESTIVAL rules into ClubEnginePlanner, or delete
  them and keep ClubEngine authoritative? Both change what the product can claim;
  porting needs comparative audition.
- **D2 (R6):** delete the unreachable NPU scaffolding (two gate stacks, GPU probe,
  test-only API) or keep it for a future signed add-on and only remove the dead UI
  surface?
- **D3 (R5):** are behavior-affecting corrections (anchor semantics, CLUB stretch
  cap 12%→9%) allowed as bug fixes, or must they wait for an audition comparison?

### Safe wave (no musical-selection change)

Started first, independent of D1-D3:
- delete unreachable inspector/chip UI and their tests;
- remove unused planner flag, dead refusal codes, dead `HARD_LOOP_REFUSALS`,
  duplicate `loopBail` overloads, pass-through `replayReducer`;
- single-source taste cap, `formatMmSs`, and clean-handover/facts predicates;
- remove restating comments in touched files.

Verification: focused unit tests (`:djmix-core:jvmTest`, app unit tests) and a
compile; release build/audition on the boxes arena once provisioning completes.

## Fix batches (small, verified)

_(to fill; each batch: problem ids, change, verification)_

## Final check

- Special cases remaining: _(count and why each survives)_
- A typical change lands in: _(places)_
- Dependency direction: _(verified)_
- Subagent re-audit: _(dry?)_
- Behaviour: _(tests/audition evidence)_
