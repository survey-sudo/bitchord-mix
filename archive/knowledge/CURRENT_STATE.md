# Current evidence snapshot

Source observed: `08647ea2f3ee41679bce7d8d4f4f537e1edb82d7`, branch `mix/1`.
Bookkeeping date: November 28, 2026. This is a scoped source/artifact review, not a
new build, benchmark, listening acceptance, or device-stability certification.

## Identity and scope

- `build.gradle.kts` declares versionCode `103`, versionName `1.10-mix+8`.
- The canonical remote is `https://github.com/survey-sudo/bitchord-mix.git`.
  `ae3` is the repository's default integration branch; `mix/1` is this observed
  working branch. These statements are compatible; never switch/reset implicitly.
- vc94 remains the owner's preferred, imperfect listening reference across broad
  mainstream genres. That preference does not certify every vc94 implementation
  path or identify the source of every remembered good transition.
- The owner allocated V4-and-beyond proposals and unresolved satisfaction work to
  vc104. A final engine choice or complete new release plan is not established by
  this documentation cleanup.

## Source facts that correct recurring stale narratives

| Finding | Evidence and practical limit |
| --- | --- |
| Production QNN execution is unfinished and disabled. | `shared/.../NpuRuntime.kt` has `RUNTIME_AVAILABLE = false`; `NpuSupport.kt` has `QNN_ENABLED = false`; JVM `NpuSession.openQnn()` throws after checking those gates. This says nothing about successful execution of a future runtime. |
| Verified CPU model policy uses two threads. | `shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/NpuSession.kt`, `ExecutionPlan(false, 2, ...)`. Older 4T work orders are historical. |
| Song-section understanding still uses heuristic structure; the optional learned hook is unassigned. | `shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/structure/AutomixV2Structure.kt`, `model: StructureModel? = null`. A hook is not an integrated neural model. |
| The planner evaluates recipe-and-placement combinations. | `djmix-core/.../planner/PairPlanner.kt`; the blanket description that it chooses one recipe before considering all placements is inaccurate. |
| Festival can consider lower-level recipes. | `request.djLevel.atLeast(recipe.level)` in `PairPlanner.kt`. The current beatmatch-feasibility rule also excludes outgoing `BALLAD` classifications. This affects eligibility, not proof of what a particular device run selected. |
| C4's full variant and no-stem variant differ materially. | `app/src/main/assets/recipes/C4.json`: four OUT stems plus IN drums in the requirements; a no-stem EQ/filter version also exists. C4 selection alone is not evidence of vocal removal. |
| The database implementation is SQLiteOpenHelper. | `app/src/main/java/com/music/bitchord/playback/djmix/store/DjmixDatabase.kt`. ADR 0006's addendum says this explicitly; older prose calling it a Room implementation is misleading. |
| Brake and spinback families are forbidden by current guard code. | `djmix-core/.../recipes/ForbiddenFxGuard.kt` bans BRAKE, TAPE_STOP, SPINBACK. ADR 0010's earlier rationing policy is historical. |

## Verification coverage that must travel with reported numbers

The raw vc102/vc103 implementation ledger is preserved at
`/home/boxes/handoff/archive/context-cleanup-20261128T143103Z/repo/CURRENT_TRUTH.ledger.md`.
It contains reported commands, results, and a short device smoke observation. Its
DONE/PASS labels are retained as historical claims, not silently promoted to
current musical acceptance.

The saved vc103 suite under `/tmp/vc103-golden-run/golden_10_pairs/` contains ten
`script.json` files. Copies of those scripts and three scorecards are now retained
with SHA-256 receipts under
`/home/boxes/handoff/archive/context-cleanup-20261128T143103Z/evidence/vc103-golden-run/`;
this preserves metadata only, not source audio, PCM assets, or a self-contained
reproduction pack. At this review, all ten declared `stemMode: no-stem` and zero
stem assets. This includes C4. The suite exercised native dry/EQ transitions;
it did not prove real SCNet isolation, full-stem instrumental carry, or their
on-device preparation behaviour.

The retained scorecard/ledger reports median beat lag `10.5 ms` over eight pairs,
including individual estimates `21.0 ms` and `40.1 ms`. Passing that median gate
does not establish a per-pair 12 ms bound. These are harness estimates, not fresh
independent beat annotations. Host-capture construction and analyzer-derived
landing checks also limit what the suite proves about live transport and true
musical arrivals.

The older [Gate A report](/home/boxes/handoff/gate-a-vc101/GATE_A_REPORT.md) remains
useful scoped evidence: StructureV2's logic survives R8; the Linux/JVM resampler
probe had zero-frame peak lag; Android-shell ORT CPU/NNAPI comparisons used seeded
non-audio tensors. The missing same-run F1 capture remains missing in that report.
Its timings do not establish whole-song performance, NPU placement, musical F1,
or audible logit corruption. Preserve those limits when citing it.

## vc94 comparison: what is known and what remains open

The retained Git snapshot `b3408283` declares vc94. Comparison with the observed
vc103 source shows a same-level choreography pool in the older path, two-stem C4
eligibility, older vocal-processing paths, and a loop/phrase/bridge/straight
selection ladder. The newer principal path freezes canonical plans and changes
how straight and no-stem recovery are reached. Exact correspondence between that
source snapshot and the owner's APK is not established. These differences are
mechanisms to investigate, not a proven cause of every listening preference.

Preserve the successful audible behaviours while evaluating changes. A fallback
can be musically intentional, and a native recipe can be a degraded approximation.
Neither label establishes quality. Global beatmatch quotas or blanket bans on
simple transitions are not substitutes for musical evidence.

## Pending decisions and evidence

- Independently compare mainstream musical results, including instrumental carry,
  natural acoustic blends, buildup arrivals, bass ownership, and mode character.
  Preserve known successful results and check material regressions per pair.
- Establish full-stem and no-stem coverage separately; do not infer either from
  recipe names. Device stability/performance requires appropriately scoped runs.
- Verify any external engine/model's current code, license, integration seam, and
  device results. AI Studio's earlier repository rankings are historical claims.
- Recent QNN support evolves: do not repeat a universal claim that LSTMs cannot
  run on HTP. Likewise, proposed SCNet GPU latency on the F6 is unmeasured here.
- Connect or self-host knowledge sync separately from engine work. Local notes
  already work without paid Obsidian Sync; no vault or server is connected yet.
