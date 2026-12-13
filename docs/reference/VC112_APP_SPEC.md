# BitChord Mix vc112 — version-bound application and AutoMix specification

> **Historical release snapshot (2026-12-05):** Bound to `vc112` (`1.10.1-mix+17`); superseded as current state and plan of record by [`/home/boxes/handoff/automix-mixer-is-the-player-spec-20261212.md`](/home/boxes/handoff/automix-mixer-is-the-player-spec-20261212.md) and `ship-integration`.

**Artifact:** `bitchord-mix-vc112-prod-release.apk`  
**Version:** `1.10.1-mix+17` / Android versionCode `112`  
**Application ID:** `com.music.bitchord.loopfix`  
**APK SHA-256:** `f95a57352742d57ca60c7f7745751dc0f9445ff8a0f83f92a62c536bbf62c41a`  
**Reference inspection:** 2026-12-05 UTC  
**Audience:** an external agentic researcher, reviewer, or maintainer who cannot inspect this machine and needs to understand the release before suggesting changes.

This document describes the selected APK and the current dirty source snapshot, with the boundary between them made explicit. It covers the player around AutoMix, musical evidence, planning, PCM and stems, compilation, native execution, lifecycle, failures, UI, and persistence. It is a release reference, not an implementation request, redesign, acceptance certificate, or continuation of a historical plan.

No vc112 real-device or listening acceptance was established in this inspection. The vc111 reference quotes the owner describing that earlier selected APK as “far from perfect but working.” That statement is not transferred to vc112. A signed package, successful host tests, admitted native session, and musically rewarding transition are separate findings.

## Contents

1. [Identity, provenance, and evidence rules](#identity)
2. [What changed from vc111](#changes)
3. [Product and user-facing application](#product)
4. [Repository and runtime architecture](#architecture)
5. [Startup, service, UI, and queue ownership](#ownership)
6. [Sources, stream resolution, and recording identity](#sources)
7. [Ordinary playback and audio outputs](#audio-output)
8. [AutoMix eligibility and configuration](#eligibility)
9. [Contracts, identifiers, units, and clocks](#contracts)
10. [Track analysis and musical perception](#analysis)
11. [Models: bundled, downloaded, staged, and dormant](#models)
12. [Planner routing: which engine actually decides](#planner-routing)
13. [ClubEngine musical construction and ranking](#clubengine)
14. [Catalog-ranking and Subtle routes](#catalog-planner)
15. [Recipe inventory, compilation, and DSP](#recipes)
16. [Pair preparation, PCM coverage, and stems](#preparation)
17. [Native verification and actual admission](#verification)
18. [MixMachine lifecycle and deadlines](#machine)
19. [Progress stages and countdown semantics](#progress)
20. [Native takeover, live clocks, and handover](#native-playback)
21. [Concurrency, resource budgets, and cancellation](#concurrency)
22. [Seeking, remixes, upgrades, and interruption](#interaction)
23. [Failures, decoder handling, retries, and fallbacks](#recovery)
24. [Visuals, Inspector, diagnostics, and learning](#inspection)
25. [Persistence, downloads, integrations, and backup](#persistence)
26. [Verification evidence and limits](#evidence)
27. [Reproduction commands and reviewer reading path](#reviewer)
28. [APK payload appendix](#payload)
29. [Source snapshot and glossary](#appendix)

<a id="identity"></a>
## 1. Identity, provenance, and evidence rules

### 1.1 Exact artifact

The checksum identifies this release reference. A filename or versionCode alone would not distinguish a rebuilt APK that reused the same version settings.

| Property | Inspected value | Evidence |
|---|---|---|
| APK | [bitchord-mix-vc112-prod-release.apk](/home/boxes/bitchord-mix/app/build/outputs/apk/prod/release/bitchord-mix-vc112-prod-release.apk) | Local selected file |
| File size | `51,516,270` bytes | APK/stat |
| SHA-256 | `f95a57352742d57ca60c7f7745751dc0f9445ff8a0f83f92a62c536bbf62c41a` | APK bytes |
| Application ID | `com.music.bitchord.loopfix` | APK badging/manifest |
| Version | `112` / `1.10.1-mix+17` | APK badging |
| Minimum / target SDK | `26` / `36` | APK badging |
| Compile SDK reported by package | `36` | APK badging; distinct from target SDK |
| Native ABI | `arm64-v8a` only | APK library paths and badging |
| DEX | `classes.dex`, `classes2.dex`; `22,093,984` uncompressed bytes combined | ZIP inventory |
| Native libraries | `14`, all under `lib/arm64-v8a/` | ZIP inventory |
| Recipe JSONs | `28`, with `20` enabled and `8` disabled | Parsed APK assets |
| Bundled weights | `nirovi_int8.ort`, `syvenu.ort` | APK assets and hashes |
| Other model weights | No `.onnx` or `.tflite` weights under assets | APK inventory, not a phone-private file inventory |
| Embedded companion APKs | None | APK inventory |
| APK signature | One signer; v2 and v3 verify; v1, v3.1, v4 and SourceStamp not verified as present | Fresh `apksigner verify` |
| Signer | `CN=BitChord loop fix, O=BitChord loop fix, C=US` | Certificate |
| Signer certificate SHA-256 | `20c66ad6ab1a1d1f14f4b31966e8cb0cc591e39356687006989a6f2172e3fe4c` | Certificate |
| ZIP alignment | `zipalign -c -P 16 4` succeeded | Fresh read-only command |
| ELF alignment | Packaged load segments meet the structural audit's 16 KiB checks | Fresh structural audit; also retained full-audit report |
| Build metadata | `appMetadataVersion=1.1`, Android Gradle Plugin `8.13.1` | `META-INF/com/android/build/gradle/app-metadata.properties` |

The supplied provenance says the APK was built on this box from the dirty working tree at approximately `2026-12-05 11:43 UTC`. The selected file's modification time is `2026-12-05T11:43:55.156793Z`. A retained successful release log ends with `:app:assembleProdRelease`, `BUILD SUCCESSFUL in 8m 37s`, and `141 actionable tasks: 17 executed, 124 up-to-date`. File timestamps and a successful build log support that account; neither is a cryptographic source-to-binary attestation.

The retained full audit at `/tmp/opencode/bitchord-vc112-apk-audit.log` identifies the same checksum and ends `APK OK`, including signature and alignment checks. This documentation inspection freshly ran structural mode and individual read-only package/signature/alignment checks. Structural mode deliberately exits `3` and does not assert `APK OK`; that exit is not a failed payload check or a full release approval.

### 1.2 Source identity and build limits

| Source property at initial inspection | Observed value |
|---|---|
| Repository | `https://github.com/survey-sudo/bitchord-mix.git` |
| Checkout | `/home/boxes/bitchord-mix` |
| Branch | `vc110` |
| Initial HEAD | `db8452845ec34453905bd09f0eac48a6db6466f5` |
| Root version settings | versionCode `112`, versionName `1.10.1-mix+17`, upstream base `v1.10.1` |
| Existing tracked modifications | `28` files before this document was created |
| Tracked working-tree diff SHA-256 | `f46e45f0b75fdae05eb01772cdc1c3930f38e3157ce2a1f1ce2b8ae80f32180f` |
| Diff calculation | SHA-256 of `git diff --no-ext-diff --binary`, read on 2026-12-05 |

At the initial inspection HEAD was the vc110-era base; checking out that commit would omit the behavioral changes discussed here and would not reconstruct vc111 or vc112. The tracked diff digest excludes untracked files, ignored build inputs, local environment, dependencies, signing state, and this initially untracked reference. It identifies the inspected tracked delta, not an independently reproducible release tag. A concurrent integration commit later advanced the same branch during documentation; section 29.2 records that separate closing checkpoint.

APK recipes have stronger correspondence: all `28` packaged recipe JSONs match current app recipe assets byte-for-byte, and match the embedded `BundledRecipesJson` definitions semantically. The two packaged model hashes match the current pinned descriptors. Native-library hashes and DEX strings provide additional package evidence. This inspection did not decompile and compare every optimized method with the checkout. A preserved full source/input snapshot plus a controlled rebuild and payload comparison would settle that broader correspondence.

Sources: [build.gradle.kts:48](/home/boxes/bitchord-mix/build.gradle.kts:48), [BundledRecipesJson.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/BundledRecipesJson.kt), [APK output metadata](/home/boxes/bitchord-mix/app/build/outputs/apk/prod/release/output-metadata.json), [audit-apk.sh](/home/boxes/bitchord-mix/tools/audit-apk.sh).

### 1.3 Evidence vocabulary

| Label | Meaning and limit |
|---|---|
| **Verified from APK** | Direct observation of the selected bytes: identity, manifest, signature, strings, assets, library inventory and hashes. A string's presence is not proof its branch executed. |
| **Verified from source** | An executable branch and relevant callers in the inspected dirty tree. Unless explicitly labeled otherwise, behavioral explanations below use this category. |
| **Retained execution evidence** | Existing build/audit logs or test XML inspected now. No implication that the work was rerun for this document. |
| **Document comparison** | Difference from claims in `VC111_APP_SPEC.md`; the earlier APK is unavailable for a fresh binary comparison. |
| **Inference** | A stated consequence of the code/evidence, rather than an observation of device execution. |
| **Not established** | A fact requiring missing source provenance, runtime traces, network access, hardware, comparative audio, or owner judgment. The evidence section names the check that would settle it. |

Comments are useful context but do not override executable conditions. For example, some native-preparation comments still say a missing probe refuses admission; the shared admission function admits a null report. Similarly, a retry predicate is not evidence of a timer that invokes it. These distinctions are consequential in this release.

No Anytype access or synchronization was requested or performed. This reference is **not synced to Anytype**. It does not depend on unseen knowledge-base pages, archived plans, or private device state.

<a id="changes"></a>
## 2. What changed from vc111

This section is bounded to the selected vc112 package and the inspected current implementation compared with the existing vc111 reference. The vc111 APK is no longer present. Its recorded sizes/hashes/claims are comparison evidence; this is not an entry-by-entry two-APK diff or a reconstructed vc111 source tree. Where the earlier document omits a behavior, the omission alone cannot date its introduction.

### 2.1 Definite package differences against recorded vc111 evidence

| Item | vc111 reference | vc112 observation | What follows |
|---|---|---|---|
| Android version | `111`, `1.10.1-mix+16` | `112`, `1.10.1-mix+17` | New package identity within the same application ID |
| APK bytes | `51,515,799` | `51,516,270` | `471` bytes larger; size is not a quality measure |
| APK SHA-256 | `558aba9214cf322cab169809977a0c41b1a119fc07f76dc41dcb3acbed922e22` | `f95a57352742d57ca60c7f7745751dc0f9445ff8a0f83f92a62c536bbf62c41a` | Different selected binaries |
| Combined DEX bytes | `22,093,056` | `22,093,984` | `928` uncompressed bytes larger; no method-level diff inferred |
| `libbitchord_loopmix.so` | `609,760` bytes; `fc3ffb3ca526aac9930ae899ace4bf9170885f5791232612f60c56e9d158ba39` | `609,840` bytes; `71c012c1fc4e395a907c5a6671f64a79ca802a54be2a50f7df9ff907dc679f2f` | Native renderer payload changed |
| Analysis library | `3bffd99f7316ef602bcfef98ca0271b43ee53fc2ca2cd1ba73456660db5ab7e4` | Same inspected hash | This native analysis payload matches the recorded baseline |
| ONNX Runtime core and Java bridge | Recorded hashes in vc111 | Both match vc112 | No corresponding runtime-library upgrade is established |
| Model and recipe inventory | Two CPU `.ort` assets; 28 recipes; disabled set specified | Same hashes/count/flags/steps as recorded | No model-pack or catalog expansion is established |
| Signer, SDKs, ABI | Fork signer; min26/target36; arm64 | Same observed values | No migration to a new app ID, ABI set, or SDK target |

### 2.2 Current behavioral differences from the vc111 description

| Area | Current vc112-source behavior | Difference and evidence boundary |
|---|---|---|
| Failed-pair re-entry | After its predicate admits retry, `notifyPairPreparer` dispatches `MixEvent.NextKnown` with live pair/position/level/playing state. The reducer increments generation and emits `StartPrepare`. | Replaces the vc111 document's “re-enters track-start preparation” account. A bare preparer restart cannot promote a machine left in `Failed`, because `asPrep(Failed)` is null. Source-observed correction; not a full vc111-binary disassembly. |
| Plan replacement | A different `PlanFrozen` clears old regions/stem readiness and completed-stem count, as well as renderer state/timing. | Old PCM or stems no longer count as readiness for a different plan merely because generation is unchanged. New focused core regression exists and has retained passing XML. |
| Commit without PCM | A no-stem-capable plan is not queued for renderer preparation until its regions exist. If no later phrase exists but the frozen exit is still ahead, preparation can await its own PCM/build instead of requesting an impossible renderer early. | Refines vc111's generic “ask for a no-stem build” account. Real decoding/build budgets and the final target still constrain it. |
| Final later phrase | A last-phrase hint leaving full commit lead uses the same move mechanism as another later phrase: cancel old prep, increment generation, clear plan/readiness, `StartPrepare(minExitMs=target)`. | Replaces the described last-resort state that could reuse the old anchored plan. Fresh selection, geometry, PCM and readiness are required at the new source time. |
| EOF coverage | Loop outgoing coverage can accept an unavailable exit tail only when decoded end is close enough to the physical source end; it does not globally waive truncated PCM. | The source explicitly handles known-duration EOF within `2 s` and certain requested-end coverage cases. The retained test accepts a `0.3 s` end shortfall and refuses a `3 s` truncation. See section 16 for the actual predicate. |
| Incoming teaser clock | Plan analysis mapping and `freezeVc108DeckRates` account for quantized full loop traversals, source progression after teaser release, and physical run-on from loop end. | Aligns planning/verification/handover with native loop semantics. The release is not treated as a fresh restart at the frozen entry cue. |
| Drop placement | Beatmatched `DROP_SWAP` can use a measured incoming drop; hold is recomputed so run-on after a teaser reaches that drop at the swap. | Retained acoustic-repair test checks the source coordinate at the swap. It establishes clock arithmetic, not perceptual drop recognition on every song. |
| Drop faders and melody | Incoming buildup begins at the actual teaser start when present; it does not insert an extra zero at teaser release. Outgoing high-mid melody remains until the muffle opens at the strike, then trades ownership. | Focused rack-compiler tests cover teaser/no-teaser and native/beatmatched shapes. These are automated envelope assertions, not a listening preference result. |
| LR4 bypass return | The reconstructed/phase-shifted isolator path fades toward dry through a `20 ms` wet transition when neutral. | Current native source avoids the immediate phase switch. Native regression source checks the return at 44.1/48 kHz; no fresh native test was run here. |
| Riser/impact gain | The synthesizer reserves bounded layer headroom before output and scales with reference level, rather than normalizing each sample peak. | Current native regression source checks linear scaling at a quarter-level reference and no flat cap samples. The changed `.so` hash supports a changed native payload, not independent proof of each source instruction in it. |

Sources: [PrepCoordinator.kt:1183](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:1183), [MixMachine.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt), [PlaybackGeometryQualification.kt](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/loopmix/PlaybackGeometryQualification.kt), [AcousticMixVerifier.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/AcousticMixVerifier.kt), [ClubEnginePlanner.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt), [RecipeInterpreter.kt:72](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/RecipeInterpreter.kt:72), [ClubEngineCurves.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/ClubEngineCurves.kt), [club_dsp_rack.h](/home/boxes/bitchord-mix/native/loopmix/club_dsp_rack.h).

### 2.3 Retained behavior and corrected interpretation

The negative-leading-PTS stereo decoder fix is present, but the vc111 specification already describes it and the retained helper tests predate vc112. It is retained behavior, not evidence of a newly introduced vc112 codec repair. The EOF-tail admission change is a separate geometry/coverage change.

Ordinary native acoustic admission still refuses measured non-finite PCM and clipping only. A null/no-probe report and advisory energy, vocal, phrase, harmony or kick failures do not by themselves veto a normal built session. The vc111 document already states that rule; describing vc112 as newly “turning off all gates” would be wrong. Geometry, PCM, identity, resource and compiler checks remain independent.

Festival still refuses non-native classic/emergency substitution and may allow ordinary queue progression when native preparation fails. The current last-phrase recovery change does not create a universal Festival fade or a new guaranteed echo-out.

The current source and APK contain `Mix unavailable: ` through `VisualFeedPublisher`'s failure-message path. The player chip still suppresses FAILED text. The vc111 document explains the hidden chip but omits that message path; without its APK or exact source snapshot this is a corrected coverage point, not a confidently dated vc112 introduction.

The failed-pair cooldown is checked on notifications, not a scheduled eight-second timer. Direct callers of `notifyPairPreparer` are track-change, playlist-change, seek-related and forced-remix paths. `TickEngine` separately retries a `WAITING_ON_ANALYSIS` failure once when both analyses become usable and at least `18 s` remain. This inspection found no general periodic failed-pair timer invoking the new notification retry. The exact check to establish recurring general recovery is a runtime trace of a non-analysis terminal failure, later notifications, generations and `StartPrepare` effects.

<a id="product"></a>
## 3. Product and user-facing application

BitChord Mix is a consumer Android music player with browsing, source resolution, a persistent queue, library/downloads, lyrics, artwork, audio-output choices, listening history and integrations. AutoMix is an optional transition subsystem within that player. It has to cooperate with media-session ownership and normal playback rather than becoming an independent queue or transport authority.

The repository's product goal is audible musical judgment: phrase placement, useful cue selection, sustained blends, layering, buildup/payoff, stems and tasteful FX. Smooth transport and fidelity are prerequisites. Festival is intended to reach competent club-level DJing or better. Passive fades, routine Subtle moves and emergency handovers do not establish that goal. The owner's vc94 baseline is a listening reference, not a request to restore an old code tree.

### 3.1 Main surfaces

| Surface | Function |
|---|---|
| Home / Explore | Browse recommendations, shelves, releases and mood/activity material |
| Mixes / radio | Browse mix/radio destinations; not a guarantee every pair is an AutoMix execution |
| Library / Search | Saved/local/remote catalog views and search sources |
| Album / artist / playlist details | Loaded by the view model's detail stack |
| Shared player | Current track, transport, seek bar, responsive portrait/landscape presentation, lyrics, queue and artwork/Canvas |
| Settings | Appearance, quality, normalization, PCM/output, crossfade, AutoMix, models/performance/learning, sources and integrations |
| Mix Inspector | Retained/current transition information, readiness, technique, why, alternatives and diagnostic actions |
| Other routes | Account/scrobbling, Sources, Listen Together, Wear OS, Equalizer/presets, Replay, History, Discord, Spotify, Downloads, Drive backup/devices |

A route or preference is an offered interface, not evidence that its remote API, optional model or physical device worked in this inspection. Ordinary playback remains meaningful with AutoMix disabled or a remote integration unavailable.

### 3.2 Navigation and Android entry points

`MainActivity` is exported and `singleTask`. Its manifest handles launcher/music-app requests, media play-from-search, supported YouTube/YouTube Music/short links, shared text, local audio opens and Listen Together invitations. Alternative launcher icons are activity aliases pointing at this activity. They do not create separate playback processes or audio engines.

`AppNavigator` interleaves route entries with detail-stack depth. Back removes the destination opened last, including a release page above a route. Detail pages remain owned by the view model because their stack also carries loaded data. The activity declares handled configuration changes but deliberately allows `uiMode` recreation. These are lifecycle facts, not validation of every phone/tablet/landscape layout.

Sources: [AGENTS.md](/home/boxes/bitchord-mix/AGENTS.md), [MainActivity.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/MainActivity.kt), [AppNavigator.kt:18](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/ui/navigation/AppNavigator.kt:18), [AndroidManifest.xml](/home/boxes/bitchord-mix/app/src/main/AndroidManifest.xml), [NowPlayingScreen.kt](/home/boxes/bitchord-mix/sharedUi/src/jvmSharedMain/kotlin/com/music/bitchord/ui/player/NowPlayingScreen.kt).

<a id="architecture"></a>
## 4. Repository and runtime architecture

### 4.1 Module ownership

| Area | Responsibility | Boundary |
|---|---|---|
| `:app` | Android lifecycle/service, Media3 players and sinks, platform decoder, source/auth/download glue, Android UI and JNI | Owns platform effects and live resources |
| `:shared` | Shared data, analysis representations, musical/geometry logic, repositories and model/stem helpers | Common code and JVM-shared code have different platform dependencies |
| `:sharedUi` | Shared Compose screens/player and host interfaces | Presents values and dispatches intent; does not run the native audio callback |
| `:djmix-core` | Contracts, recipes/compiler, planners, acoustic verification, pure MixMachine and taste | Returns values and effects rather than directly controlling ExoPlayer |
| `:djmix-render` | Pure JVM flag-bundle replay | Host tooling, distinct from Android JNI renderer |
| `:djmix-analysis` | Standalone host analysis | Not an app/shared runtime dependency |
| `native/` and JNI | Analysis, stretch, LoopMix DSP, USB/exclusive/DSD/DST support | Prepared off the audio callback; bounded live rendering |
| `tools/` | Package audit, audition/render, telemetry, scorecard and performance tools | Produces evidence whose domain must be stated |

The settings file includes shared/core/host modules and conditionally includes `:app` when an Android SDK directory exists. TV and Wear includes are commented out in this phone-build configuration. Phone-side Wear code exists, while this selected APK contains no companion installer APK.

### 4.2 Execution map

```text
Compose UI / media notification / Android Auto / media controls
                         |
                 MediaController commands
                         |
                  PlaybackService
            /            |                 \
 sources + cache     active/spare players    Cast/party/output policy
                         |
              CrossfadeController facade
                         |
          PrepCoordinator / TickEngine / execution drivers
                         |
              MixExecutor owns one MixState
                         |
        MixMachine.reduce(state, event) -> state + effects
                         |
          StartPrepare / PrepareRenderer / Arm / Start / Handover
                         |
                PairPreparer + selector
                   /             \
             PCM / stems       PairPlanner routing
                   \             /
              frozen plan + recipe + geometry
                         |
               PreparedSessionManager
                         |
           native LoopMixSession prepared and probed
                         |
            LoopMixPort / sink takeover / native PCM
                         |
       incoming ordinary-player adoption + outgoing retirement
```

This diagram expresses ownership, not synchronous execution. Analysis, model verification, decoding, separation, renderer build, UI publication and ticks have different lanes and clocks.

### 4.3 Names that should not be conflated

`PairPlanner`, `ClubEnginePlanner` and `ArchetypeChoreographer` have explicit planning precedence. They are not three renderers racing to play. `TransitionPlanV1` is a frozen decision; `LoopMix.Plan` and `RenderGeometryV1` express concrete playback mapping; `TransitionScriptV1` describes compiled automation; `LoopMixSession` owns a native execution. None is interchangeable with machine READY or with audible completion.

Historical compatibility code remains. `CrossfadeController` is a facade around extracted drivers and retains classic/fallback responsibilities. A native path and a non-native fade path both exist, with mode and output policy selecting execution. Their presence alone does not explain a failed transition: a negative region start, stale readiness, missed target or missing PCM has a more specific owning mechanism.

Sources: [settings.gradle.kts](/home/boxes/bitchord-mix/settings.gradle.kts), [app/build.gradle.kts](/home/boxes/bitchord-mix/app/build.gradle.kts), [CrossfadeController.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/CrossfadeController.kt), [MixExecutor.kt:119](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:119), [MixMachine.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt).

<a id="ownership"></a>
## 5. Startup, service, UI, and queue ownership

### 5.1 Process startup and safety state

`BitChordApplication` installs platform player/UI hosts, stream hooks and authenticated-session state, initializes settings and creates process-level `DjmixServices`. It initializes sources, caches, downloads, last-played and bounded queue context, listening/scrobble state and model coordination. Some slow startup opens use background threads; taste/store hydration is asynchronous and planning can begin with an empty deterministic taste baseline.

`AutomixModels.install` follows settings initialization. Bundled verification and optional-pack local verification are asynchronous, so enabling AutoMix is not proof a model session is ready at that instant. A readiness-generation resubmission path covers a foreground analysis request arriving before verification completes.

The crash-loop guard records process starts in the AutoMix flag preferences. Two sufficiently rapid restarts enable Safe mode for that session, preserving the prior `safeMode` override for restoration on a later launch. The healthy-uptime callback clears restart bookkeeping; it does not disable Safe mode mid-session. This is based on restart timing, not a diagnosis that every restart was caused by AutoMix. Inspect current flags when reproducing a route rather than assuming defaults survived a restart sequence.

The application also writes a private `last_crash.txt` from an uncaught-exception handler and delegates to the previous handler. Release logging is reduced. Missing logcat output is not a successful-transition signal.

### 5.2 Service and session ownership

`PlaybackService` is the exported Media3 media-library/session service used by UI, notifications, Android Auto and media buttons. Compose binds an asynchronous `MediaController` through a `SessionToken`; it does not create a separate playback service for the player screen. The service constructs and owns active/spare ExoPlayers and adopts the appropriate player when a mix changes session ownership.

`PlayerState` exposes current song, play/loading/error state, stable position holder, duration, repeat, queue/index, previous/next availability and quality-upgrade state. Queue snapshots carry revision and entry identity so late updates are not blindly applied to the newest row at an index. Playhead updates use a separate stable object to reduce unrelated UI invalidation.

The Android source declares Media3 `1.11.0`. Its renderer/sink stack includes app-specific output and LoopMix hooks. That dependency declaration and the APK's payload are source/package facts; no compatibility run against every Android API or vendor audio implementation occurred here.

### 5.3 Track identity, occurrence identity, and native lifetime

One media ID may appear several times in a queue. The request builder accepts adjacent occurrences of the same media item when their queue indices are distinct, while rejecting a transition back into the same occurrence. Track ID, queue-entry ID, pair, generation, plan ID, scrub epoch and player epoch protect different boundaries.

The pair engine principally validates `(outTrackId, inTrackId, generation)` and `planId`. Around it, occurrence identity prevents a stale queue action from selecting a new occurrence with the same recording ID; player epoch prevents retained values from becoming native handles for a rebuilt player. Titles/artists are display/matching evidence, not unique ownership tokens.

Queue/context/autoplay intent can survive process restart. A prepared session or native pointer cannot be restored from that persistence. Retained diagnostics may survive a controller epoch as detached values, with an originating epoch recorded; they do not become reusable live renderers.

Sources: [BitChordApplication.kt:84](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt:84), [BitChordApplication.kt:301](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt:301), [PlayerConnection.kt:49](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlayerConnection.kt:49), [PlaybackService.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt), [PrepCoordinator.kt:1076](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:1076), [DjmixServices.kt:58](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/DjmixServices.kt:58).

<a id="sources"></a>
## 6. Sources, stream resolution, and recording identity

### 6.1 Browsing versus playable-source resolution

YouTube Music supplies the main home/browse/radio experience. `MusicSource` has a narrower contract: health, catalog search and stream resolution. A source need not implement a home feed, recommendations or every library operation. `SourceStream` carries URL, format, headers, below-request quality status, optional recording duration and serving source configuration ID.

`StreamRequest` distinguishes lossless, capped lossy bitrate and best lossy. The request reflects network/quality policy at resolution time. A stored Wi-Fi preference is not evidence the connection is unmetered when a new track starts. Catalog results can be below the requested quality and later qualify for an upgrade.

User sources are ordered ahead of JioSaavn and YouTube by declared source rank. New user-server paths use an addon HTTP/JSON protocol. Legacy module execution has QuickJS support, although initialization removes the retired `MODULE` source kind. JioSaavn is seeded off and requires opt-in because a metadata match may choose another recording. A one-time migration disables an older enabled JioSaavn config until deliberate opt-in.

`SourceRegistry.sourcesForInit` also re-enables a stored disabled YouTube entry. Comments elsewhere describe a disableable built-in, but this initialization branch does not preserve that disabled state. This is a current implementation distinction, not a proposed source-policy change.

### 6.2 Source policy and errors

`SourceConfig` retains addon manifest rules for downloads, quality options, addon-auth compatibility and requiring a lossless-capable output. A gated addon can be excluded before any request when the output is unsuitable; fetching its manifest first would itself violate that stored policy. Sources refused by standing auth backoff can likewise be omitted temporarily.

`SourceHealth.Unreachable` and `Rejected` are distinct: server failure and invalid credentials lead to different UI/retry behavior. Download resolution additionally excludes addons whose manifest disallows downloads. Remote headers, credentials, recording match, output restrictions and format support remain conditions of actual playback.

`PlaybackService` resolves logical `bitchord://` media addresses lazily through a resolving data source and cache stack. Declared dependencies include InnerTubeX, NewPipe extraction, OkHttp/Ktor, QuickJS and SMBJ. The payload's QuickJS library is inclusion evidence; it does not certify third-party module isolation or the continued operation of every upstream API.

### 6.3 Analyzed and audible recordings

The app may begin on one rendition and later upgrade quality/source. Analysis may use a matched YouTube Opus copy for a source URI, provisionally use the playback source while matching is pending, or have no analysis URI for an explicitly selected addon-row path. Local audio avoids the remote matching detour. Similar title/artist text does not prove sample alignment between different masters, edits, live versions or encodings.

Producer provenance records the chosen analysis copy. The content-hash construction can hash a fingerprint containing rendition key/content length, or local canonical path/size/mtime. It is not necessarily a cryptographic digest of the complete original encoded audio. Declared model versions also do not establish the exact ORT session/provider that ran.

`preparedPcmSha256` is different: it hashes the actual prepared Float32 sample bits for retained diagnostics. A correct model hash, media ID or source fingerprint does not prove that an analysis from another recording aligns to current PCM. Duration checks, provisional status, source/version alignment, decode bounds and exact prepared buffers remain relevant.

### 6.4 Restore compatibility is explicit but limited

`TrackStoreBridge` first seeks a usable exact declared content-hash row when a current fingerprint exists, then can consider a legacy-compatible row. Remote restore compares expected duration when available and marks compatibility as unverified when it accepts a fallback row. It does not rewrite uncertainty as a measured exact-audio match. Model compatibility permits known Nirovi/Beat This grids under the source's structure-version policy.

The forced-refresh set bypasses ordinary restore during a requested reanalysis. That in-memory suppression is distinct from deleting every persistent SQLite row, and `reanalysis_queued` does not mean refreshed FULL evidence has landed.

Sources: [MusicSource.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/MusicSource.kt), [SourceKind.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/SourceKind.kt), [SourceRegistry.kt:143](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/SourceRegistry.kt:143), [SourceResolver.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/SourceResolver.kt), [TrackAnalyzer.kt:1533](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:1533), [TrackStoreBridge.kt:115](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/store/TrackStoreBridge.kt:115), [PairPreparer.kt:345](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt:345).

<a id="audio-output"></a>
## 7. Ordinary playback and audio outputs

### 7.1 Normal playback and native overlap

Ordinary playback uses Media3 and the app's decoder/renderer/sink stack. The service applies per-deck effects/loudness where configured and can replace the session player at handoff. The prepared native transition temporarily supplies mixed PCM through the outgoing sink. Its overlap is not just two free-running ExoPlayers with volumes controlled by a UI timer.

FFmpeg fallback integration and native stretch, DSD/DST, exclusive and USB support are packaged. Inclusion does not establish every codec/container/device combination. The initial output preference is PCM16, normalization on, normalization skipped for the phone speaker, equalizer off, skip-silence off, preferred USB off and bit-perfect mode off. Persisted user settings may differ.

A lossless source describes input encoding/quality. Normalization, stretch, resampling, filtering, separated-stem automation and summing alter output samples. Source quality and bit-exact physical output are separate properties.

### 7.2 Bit-perfect, USB and exclusive output

Bit-perfect output validates route and format rather than accepting arbitrary processed PCM. Android 14's mixer transport requests an appropriate USB mixer path and leaves software volume at unity with DAC-owned volume. The sink rejects channel remapping and unsupported format/rate/channel combinations. Initial fixed-volume USB permission and limited-DAC conversion preferences are false.

Active bit-perfect output excludes ordinary pair preparation. The gate uses actual output status, not only the user's requested preference. The sink can release direct USB/exclusive resources after a long pause while retaining state needed for resumption, and handles route change/write failure and unsupported reopening explicitly. No USB, exclusive, DSD or DAC resumption behavior was exercised here.

### 7.3 Cast and party playback

Cast keeps queue ownership on the phone while the receiver owns the audible clock. The phone is locally paused and resolves an externally playable URL for the receiver. A receiver cannot resolve app-private logical URIs, read local phone files, or necessarily send source-specific headers; unsupported items are refused. The receiver maintains a short queue and synchronizes track changes with the phone using track identity.

Listen Together uses server-clock/session anchors, sequence and reconnect/control rules. It is not the local native PCM clock distributed between participants. `inParty` excludes ordinary AutoMix pair preparation. Remote integrations must be tested in their own runtime domain; local native rendering tests do not validate them.

Sources: [PlaybackService.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt), [AppSettings.kt:322](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/settings/AppSettings.kt:322), [MixerTransport.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/audio/bitperfect/MixerTransport.kt), [BitPerfectAudioSink.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/audio/bitperfect/BitPerfectAudioSink.kt), [CastPlayback.kt:47](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/cast/CastPlayback.kt:47), [ListenTogether.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/listentogether/ListenTogether.kt).

<a id="eligibility"></a>
## 8. AutoMix eligibility and configuration

### 8.1 Initial preferences and caller-supplied values

| Setting | Initial source value |
|---|---|
| Fixed crossfade | `0 s` |
| AutoMix / `smartFadeEnabled` | `false` |
| DJ level | `SUBTLE` |
| Performance mode | `BALANCED` |
| Windowed stems / stems enabled | `true` / `true` |
| NPU enabled | `false`; runtime gates also disable production QNN |
| Learn from reactions | `true` |
| Inspector enabled | `true` |

These are defaults for preferences, not a measurement of the owner's installed settings or effective flags. Safe mode, developer/remote flag policy, model readiness, thermal state, output mode and persisted settings can further constrain execution.

AutoMix does not require a positive fixed-crossfade slider. The request data class has an `8.0 s` fallback default, but the normal coordinator supplies the configured positive fade or `DEFAULT_SMART_FALLBACK_SECONDS = 6.0`. Reading the constructor without its caller would misstate the live fallback. Track-aware overlaps are derived from musical/physical geometry rather than universally equal to this fallback.

### 8.2 Request gates

`PrepCoordinator.prepRequestFor` returns null for AutoMix off, party playback, active bit-perfect output, a recording/version swap, repeat-one, absent current item, invalid next index, transition into the same queue occurrence, or video-origin on either side. Two distinct adjacent occurrences of one media ID can be admitted.

Outgoing duration comes from live player duration, queued metadata or analysis; incoming duration uses the next-item metadata path. Sample rate uses the loop port's valid rate or `48,000 Hz`. Album adjacency is derived from album and track-number metadata. Requests capture current playhead, titles/URIs, lyrics, exclusions and lookahead on the player thread.

An admitted machine `StartPrepare` that cannot obtain a preparer/player/request or matching pair receives a typed `PrepAbandoned`; it should not remain PREPARING because an adapter silently returned. Request eligibility is not the same as native renderer availability: speed, skip-silence, sleep timer, output/standby sink, rendition compatibility and later compilation impose additional checks.

### 8.3 Mode parameters and layered enforcement

| Core level | FX depth | Max simultaneous FX | Max entry skip | Show bias | Declared stretch cap |
|---|---:|---:|---:|---:|---:|
| `SUBTLE` | `0.60` | `1` | `0 s` | `-0.10` | `4%` |
| `CLUB` | `0.85` | `2` | `32 s` | `0.00` | `9%` |
| `FESTIVAL` | `1.00` | `3` | `64 s` | `+0.10` | `12%` |

These parameters are not the complete mode policy. ClubEngine route, recipe requirements, physical stretch/coverage, native geometry, forbidden FX and compiler flagship checks act at different layers. Generic ExoPlayer beatmatch helpers have their own clamps and should not be mistaken for prepared native deck-rate construction.

Festival requires its native choreography route at compilation and refuses classic transport substitutions at the controller's fallback entries. A Subtle recipe ID backing a modern ClubEngine move does not by itself prove a passive Subtle fade executed; inspect the compiled choreography. Conversely, merely labeling a fallback Festival does not establish Festival musical quality.

Sources: [AppSettings.kt:287](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/settings/AppSettings.kt:287), [CoordinatorTiming.kt:32](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/CoordinatorTiming.kt:32), [PrepCoordinator.kt:196](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:196), [PrepCoordinator.kt:1076](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:1076), [EngineVersion.kt:17](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/EngineVersion.kt:17), [DjmixFlags.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/diagnostics/DjmixFlags.kt).

<a id="contracts"></a>
## 9. Contracts, identifiers, units, and clocks

### 9.1 Values and the claims they support

| Contract | Meaning | Additional evidence needed for execution |
|---|---|---|
| `TrackAnalysis` | App/shared source-time evidence with optional fields and provenance | Usability, completeness, current rendition compatibility |
| `TrackAnalysisV3` | Core versioned musical projection | Which optional producers actually ran |
| `SongMap` / phrase/structure values | Sections, roles, boundaries, candidates and scores | Accuracy on the actual recording |
| `PlannerRequest` | Pair, mode, timing, history/taste, exclusions, lookahead and probe context | Allowed candidate and valid physical realization |
| `TransitionPlanV1` | Frozen pair/recipe/timing/choreography decision | PCM, stems, compiled geometry and native session |
| `RecipeV2` | Requirements, normal/no-stem steps and identity | Enabled/mode-compatible backing and current compiler path |
| `LoopMix.Plan` / `LoopMix.Clock` | Concrete source, loop, tempo and release mapping | Qualified spans and executable script |
| `RenderGeometryV1` | Exact source/deck/frame geometry | Successful compilation/preparation |
| `LoopRegion` | Stereo buffers plus actual source start | Matching sample rate, equal/valid channels and full required coverage |
| `AudioRegionRef` / `StemRegionRef` | Versioned references to a region and its coordinates | Actual matching prepared buffers |
| `StemSet` | Separated channels, rate/frame count and region start | Required deck/stem/window coverage |
| `TransitionScriptV1` | Canonical compiled envelopes/FX/rack/region setup | Native renderer prepared and admitted |
| `PreparedPair` | Worker snapshot that may retain plan, PCM, stems, scripts and sessions | Matching machine promotion; PREPARED alone is insufficient |
| `LoopMixSession` | Native execution owner, clock and ports | Single attachment, real takeover, fresh clocks and handover |
| `MixState` / `MixUiState` | Lifecycle state / UI projection | Audio observation and listening judgment |

The engine semantic contract remains `3.0.0`. Android versionCode `112`, plan schema `1`, model-registry schema `1`, core analysis schema `3`, and AutoMix database schema `2` identify different compatibility domains.

### 9.2 Frozen plan essentials

`TransitionPlanV1` contains plan ID, generation, pair IDs/titles, DJ level, geometric arrangement, frozen entry/exit, swap downbeat, overlap/bar duration, tempo knots, recipe identity and parameters, required stems, no-stem availability, placement reasons/top scores, taste adjustment, future-phrase hints, last-resort status, key/pitch data, choreography and acoustic report.

Construction checks schema, nonnegative generation/entry/exit/overlap, positive bar duration and bounded top-score summaries. Callbacks compare pair, generation and plan identity. Same-plan publication can be idempotent; different-plan publication invalidates dependent readiness. Validation of values prevents some malformed/stale state, but does not measure musical suitability.

### 9.3 Timeline domains

| Quantity | Units / clock |
|---|---|
| Track analysis beats, sections, `LoopRegion.start` | Original-track seconds |
| Frozen entry/exit, core track spans | Track milliseconds unless named as mix offset |
| Automation and choreography | Relative mix seconds or explicitly named milliseconds |
| Native source positions/loop bounds | Frames at the declared sample rate |
| Media3 presentation/source readings | Microseconds or milliseconds |
| Queue/build/stage deadlines | Monotonic elapsed milliseconds |
| Sink observation reference | Monotonic nanoseconds |
| Persistent history | Wall-clock timestamps where specified |

Never substitute a wall-clock elapsed duration for a source position through a tempo ramp or loop. A bed may loop while a separated vocal proceeds on a different source timeline. Limiter delay belongs to audible output mapping. Incoming player adoption has its own source coordinate after native release.

### 9.4 vc112 teaser clock contract

An incoming teaser has source loop start/end, mix-time start/release, nominal incoming rate and an unwrapped advancing source coordinate. `freezeVc108DeckRates` rounds teaser traversal count to at least one complete loop, maintains advancing knot positions, and sets native release in unwrapped source frames. Physical read position wraps until release, then runs from the loop end. Handover source position includes the post-release advance.

The analysis-side `incomingAt` mapping follows the same quantized teaser/release shape, so vocal/drop comparisons are sampled at the source audio native will read. For a large non-loop source nudge, the compiler spreads the correction across enough advancing audio instead of allowing an initial source-clock reversal. The retained test covering `8–12 s` source loops checks a release at loop end, then further rate-scaled run-on; it does not accept `frozenEntry + mixElapsed` as a universal formula.

Sources: [TrackAnalysis.kt](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/TrackAnalysis.kt), [TransitionPlanV1.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/TransitionPlanV1.kt), [TransitionScriptV1.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/TransitionScriptV1.kt), [RecipeInterpreter.kt:72](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/RecipeInterpreter.kt:72), [AcousticMixVerifier.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/AcousticMixVerifier.kt), [EngineVersion.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/EngineVersion.kt).

<a id="analysis"></a>
## 10. Track analysis and musical perception

### 10.1 Readiness and update ownership

`TrackAnalyzer` owns in-memory results, running/failed/cancelled/stalled tracking, source/cache restoration, model helpers and update notifications. `analysisFor` returns a default record when no result exists. Usability is exactly `status == "ready" && bpm > 0`. That modest definition does not imply a confident beat grid, accurate structure, complete vocal map or FULL analysis.

The app uses `none`, `head` and `full` quality vocabulary; the core projects `AnalysisLevel.NONE`, `HEAD_TAIL` and `FULL`. Missing optional arrays remain absent evidence. Metadata BPM merged with zero beat confidence does not authorize confident beat math. A terminal decode failure can carry ready status with default/zero BPM; the usability check distinguishes it from a real result.

Updates are event-driven. A provisional opening/grid result may precede a full result. The live service sets `fullPreferredWaitMs = 0L`, so the pair pipeline favors early usable preparation rather than waiting universally for FULL structure. Later updates can refine or offer a bounded shadow upgrade; they cannot rewrite an audible session merely because evidence improved.

### 10.2 Analysis pipeline

| Stage | Work | Published meaning |
|---|---|---|
| Source/copy selection | Resolve a readable local/rendition copy and capture provenance | Identity/coverage evidence, not analysis completion |
| Opening/grid pass | Decode an opening mono window, run beat/downbeat and lightweight features | Provisional usable head/grid when available |
| Whole-track pass | Decode broader mono audio, extract features, share mel input for beat and vocal-presence inference, derive structure | FULL/broader evidence under pipeline limits |
| Structure enrichment | DSP/structure logic plus optional staged neural provider | Conditional section/phrase estimates |
| Boundary vocal refinement | Bounded separation on suitable exact windows after baseline publication | Improved local vocal evidence without owning initial readiness |

The shared whole-track spectrogram route has limits including `480 s`, `22,050 Hz` analysis input and `50 fps` features. Its mono PCM is released before later model passes. Longer/other cases use bounded windows; they do not create an unlimited tensor. Performance wording in comments is not a fresh latency measurement.

UMX is not used for separation in the main whole-track pass. Vocal-presence analysis and vocal-stem separation are different tasks. The former can run from bundled Syvenu while the optional stem models are absent.

### 10.3 Evidence available to musical planning

| Evidence | Selected fields / use | Limit |
|---|---|---|
| Rhythm | BPM, measured beat interval, confidence, head/tail/full grids, downbeats, meter, phrases | Metadata BPM and periodic synthetic downbeats are weaker than measured structure |
| Tonality | Global/head/tail key, confidence, per-beat 12-bin chroma | Missing/low-confidence key is not a known harmonic match |
| Audible structure | Start/pickup, intro/content/outro, mix candidates, phrase roles | Container duration can differ from actual audible content end |
| Energy | Broadband/low-band curves, local level windows, per-beat sub-bass dBFS | Averages can hide local holes or bass competition |
| Vocals | Presence at 50 fps, masks/windows, vocal probability, instrumental windows | Presence estimates do not establish an isolated clean vocal stem |
| Lyrics | Timed phrase spans from word/line data | Text timing quality bounds phrase accuracy |
| Musical protection | Safe-exit floor, recommended cue, breath pockets | Defaults/empty values denote unknown evidence |
| Loudness | Loud-section p90 K-weighted LUFS | Distinct from peak level and whole-track average |
| Provenance | Producer/source and declared model versions | Declared versions are not executed-session attestation |

All optional fields have compatibility defaults. Empty chroma, absent breath map or unknown p90 loudness must not be presented as measured neutral. A reviewer needs the producer path and completeness for the exact track, not only the existence of a field in a data class.

### 10.4 Lyrics and optional structure model

The playback service supplies lyric phrase intervals from queued-track lyrics. Word-synced timing is used when sufficiently available; otherwise line/LRC timing produces coarser spans. Absence/timeout leaves less evidence rather than fabricated audio boundaries.

`TrackAnalyzer` builds `OrtStructureModel` from app-private directories and injects it into `WholeTrackPipeline`; the separate structure analyzer can also consult the provider. This is reachable source wiring. No compatible structure weight is bundled in vc112 or listed as a pinned managed download. Neural structure depends on a separately staged file. DSP/structure fallback remains available without one.

Boundary vocal refinement requires verified SCNet, suitable thermal/resource policy, valid stereo/frame/rate/window coverage and four-stem shape. It runs after baseline publication. The callback can return no result, preserving the earlier analysis rather than asserting refinement succeeded.

### 10.5 Stem-informed perception and invalidation

The service injects two-stage separation: a vocal/residual Stage A and SCNet Stage B when allowed. `onSeparatedStem` reaches the current preparer. Matching-pair vocal evidence/breath pockets can refine coarse estimates; suitable drums/bass and enough beats can refine rhythm/meter/downbeat phase. Those callbacks do not prove the owner's phone ran the optional models.

After a no-placement outcome the preparer can request one forced refresh per track through its `reanalyzedTracks` set. `invalidateAnalysis` removes in-memory/provisional/restore/failure tracking, invalidates the legacy file and marks `forceRefresh` so ordinary restoration does not immediately return the old evidence in that analyzer lifetime. This is not a universal deletion of the SQLite analysis history or proof refreshed FULL results were published. The new work must still acquire a source/model/thermal budget and complete.

Sources: [TrackAnalysis.kt:27](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/TrackAnalysis.kt:27), [TrackAnalyzer.kt:428](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:428), [TrackAnalyzer.kt:638](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:638), [WholeTrackPipeline.kt:193](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/WholeTrackPipeline.kt:193), [WholeTrackPipeline.kt:527](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/WholeTrackPipeline.kt:527), [PlaybackService.kt:2376](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:2376), [OrtStructureModel.kt:507](/home/boxes/bitchord-mix/shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/structure/OrtStructureModel.kt:507).

<a id="models"></a>
## 11. Models: bundled, downloaded, staged, and dormant

### 11.1 Bundled CPU weights

| Role | APK asset | Bytes | SHA-256 |
|---|---|---:|---|
| Beat/downbeat | `assets/nirovi_int8.ort` | `7,948,784` | `7454d98ab6a88c0b7fe5e91c556b4766ebfabfe3d31ebd61187a033fed489387` |
| Vocal presence | `assets/syvenu.ort` | `2,349,304` | `1866a5955ed6b0e80f807cb49f56af530121064b8ea5322026566126eb3cd4f3` |

These hashes were computed from the selected APK and match `assets/models.json` and source descriptors. They also match the recorded vc111 assets. The registry describes Nirovi's `input_spectrogram` as `[1,1500,128]` Float, with beat/downbeat logits `[1,1500]`. Syvenu uses a variable-length mel input and presence output. Registry metadata describes intended interfaces; this inspection did not execute the models or infer their quality from their names.

`AutomixModels` asynchronously unpacks/verifies bundled weights before treating them as available. Once verified, the bundled beat/vocal-presence path can operate without downloading the optional pack. A request arriving during verification can wait for a subsequent availability generation and resubmit. A model set that never becomes ready does not become usable simply because a resubmission was registered.

`BUNDLED_ASSETS_ACTIVE = false` does not mean these two weights are absent. Its role is to keep optional-pack download/delete UI available; Nirovi and Syvenu descriptors explicitly set `bundled=true`, and the bytes are in the APK. The setting name is weaker evidence than the descriptor and packaging checks.

### 11.2 Managed optional pack

| File | Role | Pinned bytes | Pinned SHA-256 |
|---|---|---:|---|
| `scnet.int8.onnx` | Four-stem separation | `12,900,277` | `98228931494151762a1c4ab1ec7899a894b1f81fd4a509921a9d2f9bacc50845` |
| `vocals_umxhq_int8.onnx` | Vocal/residual Stage A or render fallback | `9,054,206` | `a2be987b55a29bc149d3a6ae99b08175d81f85ee292a8ea21f96c3a473bc94cb` |
| `beat_this_final0_q8.onnx` | Beat-model fallback | `23,138,816` | `7801f9c1adfd5ff193f37ececa3320bf1fda1ddee2bf7de341cea4c25ffd0acd` |

The managed optional pack totals `45,093,299` bytes and points to `models-v1` in the fork repository. These are registered/downloadable files, not bundled weights. Enabling AutoMix can request preparation but does not supply metered-network consent. Unknown/offline network state is not consent; batch consent is cleared on completion, failure or deletion.

Verification checks pinned length/hash on a worker. Trusted-file identity includes filesystem identity and change metadata; the source defends against a file changing while hashed and does not trust an arbitrary pathname or symlink substitution as proof. Installed optional-model presence on the owner's phone was not inspected. Neither a manifest registry entry nor a source constant establishes an executed model session.

The `scnet_dyn_int8.onnx` entry is explicitly an unpinned dynamic placeholder. It is not a fourth verified member of the three-file managed optional pack. QNN entries likewise identify possible addon weights with pending checksums, not files shipped in vc112.

### 11.3 Separately staged structure provider

`OrtStructureModel.findModelFile` searches app `filesDir`, `filesDir/models` and `filesDir/stems` for `allinone_harmonix_fold0.onnx`, `allinone_harmonix_fold0.int8.onnx`, `allinone.onnx`, `kestrel_structure.onnx` or `structure.onnx`. The provider defaults to two intra-op threads and background inference priority. Its implementation supports different expected frontend/model forms; filename presence alone does not establish compatible tensor inputs or successful inference.

No structure weight is included in the selected APK or the pinned managed pack. This is a reachable staged-model path with DSP fallback, not an installed-neural-structure claim. The exact settling check is the device-private file inventory and a successful provider/inference trace on that file; neither was performed.

### 11.4 Runtime and dormant NPU paths

Source gates are `NpuRuntime.RUNTIME_AVAILABLE = false` and `NpuSupport.QNN_ENABLED = false`. Backend/addon/self-test machinery remains in source but cannot be treated as production QNN execution in this configuration. No QNN/SNPE/vendor-DSP runtime `.so` is packaged. Optional manifest declaration of `libcdsprpc.so` is not inclusion of a runtime or proof of acceleration.

The source dependency is ONNX Runtime Android `1.31.0`. The packaged CPU core is `34,208,672` bytes with hash `fcec92f4ef56964a2ba312cfcadbdbe03070a3165069712a41b4ce7115efa61f`; the `92,064`-byte `libonnxruntime4j_jni.so` is its Java bridge, not a duplicate core. Those hashes match the audit's pins and the vc111 reference. No NPU performance benefit, power saving or device compatibility is established by this release inspection.

Sources: [AutomixModels.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/AutomixModels.kt), [models.json](/home/boxes/bitchord-mix/app/src/main/assets/models.json), [TrackAnalyzer.kt:685](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:685), [OrtStructureModel.kt:507](/home/boxes/bitchord-mix/shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/structure/OrtStructureModel.kt:507), [NpuRuntime.kt](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/NpuRuntime.kt), [NpuSupport.kt](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/NpuSupport.kt), [app/build.gradle.kts:473](/home/boxes/bitchord-mix/app/build.gradle.kts:473).

<a id="planner-routing"></a>
## 12. Planner routing: which engine actually decides

### 12.1 Live selector entry

`PlaybackService.createPairPreparer` injects `DefaultTransitionPlanSelector`. The selector applies straight/classic and album-order policy, projects current analyses/maps/lyrics/durations into core values, and constructs a `PlannerRequest` containing generation, mode, current/minimum exit, exclusions, stem preference, history/taste, decode ranges and lookahead.

The analysis-free prefer-straight shortcut is limited; Festival refuses that shortcut. The live request sets `deferAcousticVerification = true`, because initial selection has not yet decoded/materialized the final native candidate. It calls `PairPlanner.plan`, concretizes the result, and can exclude a non-concretizable recipe and try again through a bounded `repeat(3)` loop. A named recipe appearing in a preview at this point is not a built renderer.

### 12.2 Actual core precedence

```text
PairPlanner.planPortfolio(request, catalog, maxCandidates)
  cap portfolio limit to 0..3
  try ClubEnginePlanner.portfolio(request, catalog, limit)
    if non-null: return it, even if empty/refused
  otherwise rank legacy catalog/placement candidates
  run ArchetypeChoreographer over those candidates
    if a winner exists: return the organic portfolio
  otherwise try ClubEngine with includeSubtle=true
    use it only if it has a winner
  otherwise return the organic refusal
```

ClubEngine normally returns non-null for Club and Festival. Those modes do not first compete across every legacy `CandidateGenerator`/`PlacementEvaluator` candidate. An empty ClubEngine result still short-circuits the earlier branch. This is why a strict condition visible in `PlacementEvaluator` cannot automatically be called a universal live Festival gate.

For Subtle, ClubEngine may return null in its normal non-fading glide context and allow catalog/organic planning. Other Subtle contexts can go directly through ClubEngine. `ArchetypeChoreographer` also forwards non-Subtle requests to ClubEngine when reached. Planner names describe different responsibilities/precedence, not concurrent independent audio engines.

### 12.3 Last-resort planning versus missed preparation

For certain refusals the selector tries `planLastResortMusicalExit`; it excludes waiting-analysis, too-short, album-order and protected-PCM refusal cases. Core `planLastResortMusicalExit` returns ordinary `plan` for non-Subtle modes. Its specialized last-downbeat echo/filter fallback is Subtle-specific, not an unconditional Festival escape.

This planner fallback is distinct from `MixMachine.handleMissedCommit`, renderer refusal, a transport emergency, and ordinary queue advancement. In vc112 the missed-commit path can move to a last-phrase hint with a fresh generation/geometry rather than retargeting the old plan. The presence of `LastResort` state/event vocabulary does not prove that path was taken for a particular pair.

Sources: [PlaybackService.kt:2376](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:2376), [TransitionPlanSelector.kt:89](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/TransitionPlanSelector.kt:89), [PairPlanner.kt:84](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PairPlanner.kt:84), [PairPlanner.kt:330](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PairPlanner.kt:330), [ClubEnginePlanner.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt), [ArchetypeChoreographer.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ArchetypeChoreographer.kt).

<a id="clubengine"></a>
## 13. ClubEngine musical construction and ranking

### 13.1 Technique identities and recipe backing

Modern choreography uses technique identities, with recipe JSON acting as canonical backing/requirements rather than a complete audible description.

| Technique / signature family | Backing ID | Interpretation |
|---|---|---|
| Velvet blend | `S1` | Restrained blend vocabulary |
| Muffle/filter-open and LR4 bass swap | `S2` | Filtered entry and/or low-band ownership |
| Acapella ride | `C3` | Vocal treatment requires real split evidence |
| Loop-extend/filter ride | `C5` | Sustained material through loop geometry |
| Hook interpolation tease | `C8` | Mapping exists, but bundled C8 is disabled |
| Drop swap / riser-build-drop | `F1` | Strike/drop-oriented construction |
| Staggered stem shuffle | `F3` | Phased stem ownership |
| Vocal-over stem mashup | `F4` | Vocal/backing layering |
| Double drop | `F8` | Coordinated drop/bass ownership |
| Polyrhythmic drop bridge | `F10` | Ratio/bridge construction |
| Loop roll drop slam | `F11` | Modern technique name differs from asset name |
| Call-and-response bass/drums | `F12` | Alternating ownership edges |
| Split-timeline loop carry v2 | `F_LOOP_CARRY` | Looped rhythmic bed with separate vocal progression |

Aliases normalize through `signatureMove` for history and cooldown. Renaming the same move does not manufacture variety. The catalog filters enabled recipes before backing lookup; C8's enum/mapping and JSON presence do not make it a default available candidate.

### 13.2 Family construction and variety

ClubEngine evaluates shared tempo glide, ratio bridging, fading and wide-gap context. Mode, build evidence, vocal presence, stem permission and recent signatures shape candidate order. Compatible tempi support shared glides and beatmatched blends. Wide gaps favor ratio/loop-roll/drop strategies rather than applying raw BPM ratio to a whole song. Builds can favor peak/drop gestures; vocals can favor layered moves when stem policy permits.

No-stem preference filters stem-dependent vocal gestures. Recent signatures are avoided first, with bounded compact/repeat relaxation when strict avoidance exhausts options. Generation rotates some layered choices, but a new generation is not a randomized listening audition. The selected move still depends on evidence, enabled backing, physical runway and later compilation.

### 13.3 Timing is constructed as one geometry

The planner jointly chooses outgoing exit, approach, incoming cue/hold, active overlap, strike/swap, release and settle runway. Inputs include live playhead plus future lead, `minExitMs`, safe-exit floor, optional decode ranges, phrase/downbeat marks, outgoing finished-material/structure evidence, incoming silence/cue/groove/build/drop evidence and source runway after handover.

Normal preferred exit bands are `82–94%` for Subtle and `74–90%` for other levels, targeting approximately `88%` and `82%` respectively. These are search preferences, not acceptance guarantees. Compact search relaxes some floors and admits shorter durations. Normal candidates prefer full phrases and `8`/`4` bars where applicable; compact options can include `2` or `1` bar. Technique-specific maximums and available physical span further constrain length.

Some non-Subtle branches relax phrase-blocked conditions. Therefore “the same anti-butchering gate applies everywhere” would be an overclaim. The strict catalog policy is a separate route; downstream source-window/compile checks still apply to ClubEngine.

### 13.4 Outro extension and incoming teaser

`AutoOutroExtender` searches analyzed downbeat intervals, usually `16` or `8` beats, constrained by meter and source range. It excludes silence/fade spans and scores vocal amount, energy and head/tail consistency. A full-energy bed can sustain an outgoing section through a detected loss of energy. Fading is identified from explicit fade roles/sections or measured loudness/sub-bass loss; normalized section-classifier energy alone is not a LUFS measurement.

`AutoIntroTeaser` can capture `8`/`16`-beat source slices when immediate vocal/drop material makes a held teaser useful. A before-landing slice ends at a downbeat within its tolerance and starts above the opening floor. A teaser is a physical loop interval, not just a gain envelope over an advancing cue.

vc112 accounts for the teaser before choosing the landing time. `DROP_SWAP` can target an effective measured incoming drop even when beatmatched. Once a teaser is selected, the planner recomputes the hold/release so forward source progression from its loop end reaches the intended drop at the strike. The analysis mapping, compiler knots and native physical read all have to agree. A good-looking drop label without these relationships would not establish actual drop alignment.

### 13.5 Harmony, vocals and bass ownership

Harmony selection can use per-stem bar chroma, per-beat chroma or bar chroma. It evaluates outgoing melodic/vocal material against incoming backing and may choose a bounded pitch option or melody swap. Missing measured chroma falls back to key compatibility rather than becoming measured consonance.

When both stem vocal levels are meaningful, vocal-match gains are bounded; outgoing phrase finish can delay incoming vocals or carry an outgoing vocal through completion. Bass edges use the actual `outgoingAt`/`incomingAt` source mappings. Linked ownership changes require measurable bass on both sides, levels above the local floor and a level difference within `12 dB`. Native-drop behavior has separate ownership choices. These are algorithmic constraints, not proof that every bass exchange sounds convincing.

### 13.6 Loudness and ranking

Initial incoming trim uses loud-section p90 LUFS difference bounded to `[-9,+9] dB` when finite. Settle runway includes tempo settling and trim release. Candidate verification/ranking uses `AcousticMixVerifier`, but actual exclusion is by shared measured-safety admission rather than simply `report.passed`.

ClubEngine can try alternative placement coordinates on safety rejection, then rank by recent-signature penalty and acoustic quality plus taste. Live initial planning defers native measurement, so those early scores do not describe recorded final output. Native preparation later probes the selected prepared candidate and can calibrate trim/energy. No real-song comparison in this task establishes that this ordering improves the owner's musical preference.

Sources: [ClubEnginePlanner.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt), [Vc108Contracts.kt:17](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/Vc108Contracts.kt:17), [ClubEngineCurves.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/ClubEngineCurves.kt), [NativeAcousticRepairTest.kt](/home/boxes/bitchord-mix/djmix-core/src/commonTest/kotlin/com/music/bitchord/djmix/core/planner/NativeAcousticRepairTest.kt), [PreparedSessionManager.kt:108](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt:108).

<a id="catalog-planner"></a>
## 14. Catalog-ranking and Subtle routes

### 14.1 Candidate/ranking route

When routing reaches `PairPlanner.rank`, it checks usable analysis/audible spans, beat/grid and tempo context, genre/key compatibility, enabled/excluded recipe backing, forbidden effects and recipe eligibility. `CandidateGenerator` generates boundaries and geometry. `PlacementEvaluator` accepts/rejects individual placements before per-recipe scoring. Clean/any and late/earned-payoff candidates are retained separately so an early candidate must justify its cost against a later alternative.

| Policy value | Current meaning |
|---|---|
| Abrupt cooldown | `8` transitions |
| Variety windows | Recent `3` and `5` recipes/signatures as applicable |
| FX history window | `6` |
| Taste cap | `±0.30`; non-finite weights contribute no adjustment |
| Earned-payoff band | Relevant long-track exits in `[0.65,0.80)` |
| Earned-payoff margin | Early score must exceed the same recipe's best late score by `0.30` |
| Placement sample interval | `50 ms` |
| Handover margin | `25 ms` |
| Sustained dual-lead rejection | `1,500 ms` in this placement logic |
| Physical stretch window | `0.75..1.35` in this evaluator, distinct from mode caps |

Candidate generation reserves late anchors rather than silently truncating all search to early marks. For native-rate/non-beatmatched swaps it aligns the later swap against an incoming downbeat while accounting for the entry-to-swap interval. Starting B on a downbeat does not guarantee a later swap remains on its downbeat when source rates differ.

### 14.2 Musical protections and applicability

The evaluator examines protected PCM/material, vocal entry/exit, builds, bass/harmony, grid/tempo, drop proximity, overlap and structural boundaries. Early exits need meaningful structure/build/climax or carry-through evidence. Synthetic periodic downbeats alone are not structural understanding.

The `1,500 ms` placement dual-lead rule is not the acoustic report's `400 ms` diagnostic gate. The physical stretch range is not the same as `DjLevel.maxStretch` or a generic player speed clamp. A reviewer must follow the caller and domain rather than choosing a threshold by its name.

Club excludes S5 from this catalog loop, and forbidden brake/vinyl-stop/spinback recipes are refused before the enabled filter so diagnostics remain truthful even under an override. Festival catalog ranking favors non-Subtle candidates and treats the F5 tunnel as a tempo/grid context rather than a universal better blend; current bundled F5 is disabled in any case.

### 14.3 Organic/Subtle choreography and lookahead

`ArchetypeChoreographer` decorates or synthesizes organic results with technique identity, tempo bridge, vocal finish, breath/echo alternatives and bass ownership. It can use upcoming-track context. The consumer may inspect up to five summaries, while the live coordinator currently supplies at most the three queued tracks after B, without assigning genre in that builder. There is no basis here for claiming a fully analyzed five-track set arc.

Subtle's specialized last-resort planner chooses a final remaining downbeat and an allowed no-stem echo/filter form where its conditions permit. That does not authorize an arbitrary exit at the current playhead or make every last-resort marker a Festival success.

Sources: [PairPlanner.kt:101](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PairPlanner.kt:101), [CandidateGenerator.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/CandidateGenerator.kt), [PlacementEvaluator.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PlacementEvaluator.kt), [ArchetypeChoreographer.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ArchetypeChoreographer.kt), [PrepCoordinator.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt).

<a id="recipes"></a>
## 15. Recipe inventory, compilation, and DSP

### 15.1 Shipped JSON inventory — verified from APK

The table describes packaged backing assets. “Stems” counts declared deck/stem requirements, not independent models. Counts are normal/no-stem declarative steps; modern ClubEngine can synthesize lanes instead. Enabled does not guarantee selection in every mode.

| ID | Asset name | Level | Enabled | Stems | Steps | No-stem steps |
|---|---|---|---|---:|---:|---:|
| S1 | Smooth blend | SUBTLE | yes | 0 | 3 | 3 |
| S2 | Bass swap | SUBTLE | yes | 2 | 3 | 6 |
| S3 | Muffle-in | SUBTLE | yes | 0 | 7 | 7 |
| S4 | Echo out | SUBTLE | yes | 0 | 5 | 5 |
| S5 | Simple fade | SUBTLE | yes | 0 | 2 | 2 |
| S6 | Breakdown blend | SUBTLE | yes | 0 | 3 | 5 |
| C1 | Drum swap | CLUB | yes | 6 | 8 | 8 |
| C2 | Filter wash + echo | CLUB | yes | 0 | 9 | 9 |
| C3 | Acapella ride | CLUB | yes | 6 | 9 | 9 |
| C4 | Instrumental bed | CLUB | yes | 5 | 8 | 6 |
| C5 | Loop extend | CLUB | yes | 1 | 8 | 7 |
| C6 | Phaser dissolve | CLUB | no | 0 | 5 | 5 |
| C7 | Drop on the beat | CLUB | yes | 0 | 5 | 5 |
| C8 | Loop roll out | CLUB | no | 0 | 7 | 7 |
| C9 | Filter ping-pong | CLUB | no | 0 | 8 | 8 |
| F1 | Riser drop | FESTIVAL | yes | 4 | 12 | 10 |
| F2 | Brake slam (disabled) | FESTIVAL | no | 0 | 6 | 6 |
| F3 | Stem shuffle | FESTIVAL | yes | 8 | 12 | 9 |
| F4 | Acapella mashup | FESTIVAL | yes | 5 | 9 | 10 |
| F5 | Tunnel | FESTIVAL | no | 0 | 8 | 8 |
| F6 | Pump rider | FESTIVAL | no | 0 | 6 | 6 |
| F7 | Spinback cut (disabled) | FESTIVAL | no | 0 | 5 | 5 |
| F8 | Double drop | FESTIVAL | yes | 5 | 9 | 8 |
| F9 | Backspin into drop (disabled) | FESTIVAL | no | 0 | 6 | 6 |
| F10 | Polyrhythmic Drop Bridge | FESTIVAL | yes | 0 | 4 | 4 |
| F11 | Riser + impact cut | FESTIVAL | yes | 0 | 7 | 7 |
| F12 | Bass trade | FESTIVAL | yes | 0 | 3 | 7 |
| F_LOOP_CARRY | Loop-stem carry | FESTIVAL | yes | 5 | 9 | 8 |

The disabled set is exactly `C6,C8,C9,F2,F5,F6,F7,F9`. It matches the vc111 reference's recorded inventory. Separate `ForbiddenFxGuard` policy prevents prohibited brake/vinyl-stop/spinback execution even if an override attempts to re-enable backing. Assets are not a menu of every reachable feature.

### 15.2 Registry and frozen recipe identity

`RecipeRegistry` initializes from Kotlin-embedded JSON for no per-mix filesystem reads. `BuiltInRecipeCatalog` provides planner descriptors and merges valid overrides. `overrideFromJson` requires ID agreement and linter acceptance before publication. Returned recipes are detached/frozen so later mutable registry edits do not silently redefine a prepared transition.

App assets, common resources and embedded JSON mirror the recipe library. Fresh inspection confirmed all APK assets equal current app assets byte-for-byte and embedded definitions semantically. That correspondence does not attest unrelated Kotlin code. No runtime recipe override on the owner's device was inspected.

### 15.3 Canonical compilation

`compileFrozen` consumes the retained plan, frozen recipe and final geometry. It resolves anchors against that geometry rather than extending stops or inventing loops to make a script fit. `AudioRegionRef` rejects negative start, reversed bounds and nonpositive sample rate; actual prepared PCM must match references and cover required execution.

Compilation checks disabled/forbidden backing, mode policy, overlap, deck and track identity, sample-rate agreement, geometry, capabilities and stem availability. `ScriptExecutionGuard` then checks the frozen execution. A UI recipe name cannot bypass these checks.

The modern branch requires `recipeParams["clubEngine"] == 1.0` plus choreography. It uses `ClubEngineCurves` to synthesize deck faders and rack lanes, rather than executing the ordinary JSON step list verbatim. Tempo-bridge and clean-handover families have additional synthesis paths. Festival with frozen geometry but no ClubEngine flagship timeline is refused.

Missing a real outgoing vocal split can convert a proposed vocal gesture to a muffle/groove treatment, instead of claiming isolated vocals from a full mix. Partial stems are usable only when compilation supports that exact case; otherwise an available same-recipe no-stem path or a typed refusal is required. A dry execution is not musically equivalent to an isolated vocal carry.

### 15.4 Automation and vc112 curve details

Scripts can describe deck gain, tempo/pitch mapping, source loops, low-band ownership, filters, stem gains, echo/reverb, roll/riser/impact, vocal match/release, energy correction and limiter configuration. Modern native lane IDs include LR4 low/low-mid/high-mid/air (`20..23`), harmonic riser (`24`) and energy gain (`25`).

`ClubEngineCurves` derives approach, hold, release, strike and staged ownership. Bass exchanges use short equal-power edges. Filter sweeps use sampled smoothstep/log-frequency points for the renderer's linear lane interpolation. Muffled incoming material opens toward the strike. Tension/drop and native-drop gain shapes have their own deliberate silence/gap behavior; they are not all ordinary equal-power fades.

vc112's drop-swap incoming lane starts at `incomingLoopStartMixSec` when a teaser is physically active, otherwise at hold. The buildup proceeds toward its pre-strike level without an extra return to zero at teaser release. With `nativeDrop`, the prescribed pre-drop lane remains zero; beatmatched cases can build to `0.55` before the strike. This is a lane-shape fact, not a claim that any full mixed output remains exactly that amplitude.

When `melodySwap && muffle`, outgoing LR4 high-mid gain remains `1` until the strike's short exchange edge, then falls to `0`. The incoming low-passed teaser cannot substitute for an outgoing melody earlier merely by being present in the mix. Without muffle the earlier harmony-carve branch remains distinct. Tests inspect both shapes.

### 15.5 Native DSP changes and limits

`LR4Isolator` splits at `150`, `650` and `3500 Hz`, aligns reconstructed bands and applies band gains. Neutral gain eventually takes a dry fast path. Current source transitions wetness at `1/(0.020 × sampleRate)` per frame instead of switching immediately between phase-rotated reconstruction and dry when neutrality is reached. The regression source checks finite samples, eventual exact dry output and bounded steps at 44.1/48 kHz. No new native test execution or phone splice measurement occurred for this reference.

`ClubRiserImpactUnit` synthesizes deterministic noise/tones and a zero-phase impact with a falling sub-frequency. Current gain reserves headroom for the bounded layer sum (`0.36 + 1.42 × 0.12 + 0.85`) and multiplies by reference level and the unit cap. It no longer normalizes each sample by its own peak. The native regression source checks quarter-reference linear scaling, non-flat capped samples and finite bounded output. This supports the intended distortion fix; it does not establish perceived improvement on real songs.

The final rack requests true-peak limiting at a nominal `-1 dBTP` ceiling. That protection, the native safety probe and the actual physical device output are different stages. Do not promote a compiler flag into a universal codec/device/output certification.

Sources: [recipe assets](/home/boxes/bitchord-mix/app/src/main/assets/recipes), [RecipeRegistry.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/RecipeRegistry.kt), [ForbiddenFxGuard.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/ForbiddenFxGuard.kt), [RecipeInterpreter.kt:188](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/RecipeInterpreter.kt:188), [ClubEngineCurves.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/ClubEngineCurves.kt), [club_dsp_rack.h:81](/home/boxes/bitchord-mix/native/loopmix/club_dsp_rack.h:81), [vc108_dsp_test.cpp](/home/boxes/bitchord-mix/native/loopmix/vc108_dsp_test.cpp), [Vc108RackCompilerTest.kt](/home/boxes/bitchord-mix/djmix-core/src/commonTest/kotlin/com/music/bitchord/djmix/core/recipes/Vc108RackCompilerTest.kt).

<a id="preparation"></a>
## 16. Pair preparation, PCM coverage, and stems

### 16.1 Pipeline and ownership

`PairPreparer` owns one current background generation. Requests capture pair IDs/metadata/URIs, physical duration, sample rate, playhead/minimum exit, DJ level, album order, exclusions, lyrics, upcoming summaries and preferences. Worker state and execution-machine state are distinct.

1. Await thermal admission and request A/B analysis.
2. Dispatch current analysis level/usability; wait on event-driven usable evidence or report terminal analysis failure.
3. Select/concretize a plan, retain the canonical recipe/analysis values and dispatch `PlanFrozen`.
4. Publish PLANNED, calculate exact decode bounds and reuse rate-matching contained PCM where valid.
5. Decode missing outgoing/incoming regions and qualify physical coverage.
6. Publish regions and dispatch `RegionsReady` for the matching plan/generation.
7. Determine needed deck/stem windows, reuse covered stem sets and launch missing work.
8. Optionally prepare a same-recipe safe native tier while separation runs.
9. Finalize actual scripts/stems/dry choice, publish PREPARED and dispatch `StemsReady`.
10. Build/probe/materialize the native session off-thread; publish matching `RendererPrepared`.
11. Let MixMachine alone promote READY/ARMED and execute.

Unexpected worker errors are caught at the worker body and become generation-scoped typed outcomes. Cancellation/released/stale work is suppressed rather than failing a newer or running pair. A caller submitting a task successfully is not evidence the asynchronous body succeeded.

### 16.2 Analysis waiting and refinement

The usable-analysis wait default is `35,000 ms`. Ready-but-unusable and not-running analysis is terminal; still-running evidence can remain ANALYZING under a bounded wait. FULL-structure waiting has its own remaining planless-budget clamp, reserving `8 s`, and applies only while enough source remains. The live service sets the preferred FULL wait to zero, so it does not universally delay preparation for whole-track structure.

Lookahead is admitted only after current pair analysis drains and thermal policy permits. Later analysis signatures can refine pre-execution preparation or build a shadow upgrade. They do not grant permission to replace a RUNNING or HANDING_OVER session. A changed plan must earn new dependent readiness even in the same generation.

### 16.3 Exact windows and reuse

Required PCM includes approach/pre-roll, loop body/seam continuation, overlap, protected material, graceful vocal release, incoming settling and ordinary-player handoff. It is not a fixed visual excerpt. Decode bounds depend on concrete knots, physical rates, loop source intervals and source duration. Incoming runway can extend several seconds beyond native release for reliable ordinary playback/adoption.

Reuse is same-pair and rate-specific, with containment-based slicing. Sample offset determines actual slice start so an array is not simply relabeled at a new time. Prepared PCM is validated before renderer construction. Null buffers, late starts, insufficient length or incompatible physical geometry cannot become READY because a preview already has a recipe name.

`PlaybackGeometryQualification` checks handoff mapping, advancing source knots and physical loop coverage. For a two-loop/Crown path, only the declared incoming startup hold may park at the initial source coordinate; after activation the source must advance, with bounded rates and increasing output knots. Source clock and physical loop wrapping remain different quantities.

### 16.4 vc112 EOF-tail qualification

The coverage function computes `decodedEnd = region.start + leftFrameCount / sampleRate`. Ordinary non-loop EOF handling tolerates a `0.5 ms` metadata serialization difference when decoded end and analysis duration agree. The new loop/tail helper is broader but explicitly bounded:

```text
if requiredEnd <= decodedEnd:
    keep requiredEnd
else require finite analysis/container duration after region start
     reachedEof := containerDuration - decodedEnd is in [0, 2 seconds]
     if reachedEof AND requiredEnd >= containerDuration - 2 seconds:
         qualify the tail through decodedEnd
     else:
         keep the original requiredEnd (and fail if it is not covered)
```

Outgoing uses this helper for an outgoing loop or explicit vc108 outgoing loop source. Incoming uses it for an incoming loop/source or a requested incoming end beyond known duration. It is not a global “ignore two missing seconds” rule. Outgoing-start/loop-body coverage is still checked separately, and null/invalid/misaligned regions remain failures.

The code treats a loop/echo tail reaching known source end as silence rather than indefinitely retrying for nonexistent samples; the decode layer has tail-padding behavior. The duration proximity predicate is an inference of EOF, not an explicit codec-EOS bit, so a genuinely truncated decode within that tolerance cannot be ruled out by this predicate alone. That is a material limit of the current policy.

The retained regression constructs a last-phrase loop on a `168 s` track: decode through `167.7 s` is accepted, decode through `165 s` is refused as `prepared_out_pcm_incomplete`. It verifies bounded admission arithmetic. A real stream/container EOF case and the resulting tail still require runtime/audio evidence.

### 16.5 Same-plan PCM retries

An incomplete region can retry within the same generation, preserving the frozen plan and avoiding another `PlanFrozen`. Otherwise each retry could create a new plan ID and falsely reset budgets/readiness. `resumedFrom` requires matching generation/pair and a retained plan; it carries the original canonical recipe and frozen analysis projections forward.

| Retry parameter | Current value/condition |
|---|---|
| Nominal delays | `2.5`, `4`, `6`, `8 s` |
| Minimum remaining budget | More than `12 s` before commit under the helper calculation |
| Commit budget | Exit minus live playhead minus `max(4 bars,6 s)` minus `250 ms` decode margin |
| Delay clamp | Also constrained by remaining budget, reserving approximately `10 s` |
| State while queued | PLANNED, preserving available regions |
| Terminal failure | `PCM_COVERAGE_INCOMPLETE` / `DECODE_ERROR`, with requested and decoded A/B spans |

The retry timer re-enters decode, not global pair selection. Stale generation/released/current-execution checks stop it. A requested retry is not proof the source subsequently became complete.

### 16.6 Stem windows and stages

Stem needs are per deck, kind, source window and rate. Authoritative V1 requirements drive side selection, with selective cases for dry moves, outgoing-vocal-only treatment and a vocal-free incoming intro. Stage A vocal/residual evidence and Stage B four-stem output can arrive separately.

The overlap-window strategy uses approximately `2 s` padding and a nominal `16–24 s` bounded stem window, with graceful-release extension and computed source limits. It does not mandate a universal fixed-duration tail from both songs. Containment/rate/frame/channel/start checks govern reuse and composition into a larger prepared region.

Per-stem compute timeout is `18,000 ms`, starting after relevant heavy/stem lock acquisition rather than counting queued wait as inference time. Cancellation is cooperative between chunks and callbacks. Optional model readiness, memory and thermal policy can remove stem work while retaining a dry path where compilation permits it.

### 16.7 PREPARED, safe tier, and hero tier

PREPARED means final worker values/scripts/stems are retained; it can precede native renderer readiness. `StemsReady` may trigger the actual build, so the UI can still say “Building mix” while a background snapshot says PREPARED.

`SAFE_TIER0` is a same-recipe no-stem native session used while stems risk missing the opportunity. `HERO_TIER1` is the optional stem-capable build offered while a safe READY session and upgrade window remain. At commit the machine closes hero upgrade and cancels stem work. It does not casually replace an armed transition.

Partial stems are accepted only if canonical compilation succeeds for those actual stems. If requirements cannot be satisfied and there is no permitted dry variant, preparation reports `NO_STEM_RECIPE_UNAVAILABLE`. It never manufactures missing arrays. Publication/consumption remains single-winner and generation-bound, with superseded sessions retired separately.

Sources: [PairPreparer.kt:1429](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt:1429), [PairPreparer.kt:1594](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt:1594), [StemWindowPlanner.kt:130](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:130), [StemWindowPlanner.kt:713](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:713), [StemWindowPlanner.kt:792](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:792), [PlaybackGeometryQualification.kt:295](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/loopmix/PlaybackGeometryQualification.kt:295), [PlaybackPlanConcretizerDropAndLoopTest.kt](/home/boxes/bitchord-mix/shared/src/commonTest/kotlin/com/music/bitchord/playback/djmix/PlaybackPlanConcretizerDropAndLoopTest.kt), [PreparedSessionManager.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt).

<a id="verification"></a>
## 17. Native verification and actual admission

### 17.1 Prepared-candidate probe

`PreparedSessionManager.verifyNativePair` obtains the frozen plan/analyses and prepared PCM/stems, builds a native probe provider, calls `AcousticMixVerifier.verifyWithRepair`, applies the shared admission decision and materializes the returned plan. This precedes publication of the live renderer-ready event.

Probe PCM is integrated/downsampled to at most `22,050 Hz`. It is native rendered evidence for a prepared candidate, not an analog/physical-output recording and not a bit-identical full-rate DAC signal. The real session is built at the requested rate. A deterministic standalone JVM seam can retain no-JNI behavior when the renderer/provider is unavailable; that seam is not Android native-preparation proof.

Missing plan or analysis, failed rematerialization, invalid rate, unavailable renderer or a physical/script mismatch can refuse independently of acoustic report admission. Permissive acoustic policy does not make these other prerequisites optional.

### 17.2 Report vocabulary

| Gate | Question / selected diagnostic checks |
|---|---|
| G1 phrase | Exit/phrase/vocal finish compatibility and protected material |
| G2 dual vocal | Longest simultaneous foreground-vocal interval at most `400 ms` |
| G3 sub-bass | Competing low ownership lasting no more than one beat |
| G4 energy | Finite samples, dip no more than `7.5 LU`, spike no more than `4.5 LU`, peak no more than `-0.95 dBTP` |
| G5 kick lock | Applicable measured lag with absolute value at most `15 ms` |
| G6 harmony | Sustained roughness/clash lasting no more than two beats |

Reports retain metrics, unavailable-evidence gates, source, verdict (`PASSED`, `REPAIRED`, `FAILED`, `NO_PROBE`), quality score, hard-defect set, repairs and gain/trim recommendations. Thresholds belong to this report; they are not all universal admission vetoes or the catalog evaluator's thresholds.

Quality combines smoothness, harmony, phrase, vocals, loudness, diversity and excitement with weights `0.18,0.17,0.17,0.16,0.18,0.08,0.06`. This is a ranking heuristic in `[0,1]`, not owner preference, MOS, DJ competence probability or evidence that the current source/mix was heard by a person.

### 17.3 Ordinary admission rule

`NativeSessionAdmissionDecision.of(report)` is decisive:

| Report condition | Shared normal decision |
|---|---|
| Null report | Admit |
| Missing/no-probe/non-native evidence without measured safety defect | Admit |
| Advisory phrase/vocal/bass/harmony/kick failure | Admit under this acoustic rule |
| `ENERGY_HOLE` or `ENERGY_JUMP` only | Admit, while retaining FAILED diagnostics |
| `NON_FINITE_PCM` | Refuse |
| `CLIPPING` | Refuse, with true-peak metric when present |

The verifier marks a measured peak above `-0.95 dBTP` as clipping. `report.passed` is true only for PASSED/REPAIRED and can be false for an admitted session. This policy is already described by the vc111 reference; it is not a newly established vc112 removal of safety checks.

Some surrounding comments say a missing probe refuses. The shared executable `report == null -> Admitted` branch wins. APK DEX contains `native_pcm_non_finite` and `native_peak_clipping:`; exact `native_measurement_missing` was not found in its string table. That absence corroborates payload shape but is not proof no optimized path can ever fail for another missing prerequisite.

### 17.4 Single-pass calibration

With native evidence and choreography, `verifyWithRepair` computes deck-B trim and bounded energy correction, retaining a single repair/calibration pass. It returns a tuned plan without rerendering it and replacing the original metrics with a measured post-tuning report. A repair count of one is therefore not a verified second render.

Measured hard defects remain; a gain recommendation is not proof clipped/corrupt PCM became safe. Advisory energy failures may remain FAILED while calibration is applied and admission succeeds. The rack limiter's nominal `-1 dBTP` configuration is an output protection, not an empirical guarantee for every route.

### 17.5 User-requested upgrade exception

User-requested `PlanUpgradeReady` requires an acoustic report whose source is `NATIVE_PCM` and whose shared safety decision is admitted. A null/non-native report blocks this hot-swap path even though ordinary renderer-ready admission is permissive. Pair, generation, previous plan ID, level, timing and technique/mix-now constraints must also match.

Thus neither “six gates must pass for READY” nor “missing native evidence never matters anywhere” describes this release accurately. The event type and caller determine the exact contract.

Sources: [PreparedSessionManager.kt:108](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt:108), [PreparedSessionManager.kt:148](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt:148), [AcousticMixVerifier.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/AcousticMixVerifier.kt), [Vc108Contracts.kt:170](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/Vc108Contracts.kt:170), [MixExecutor.kt:280](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:280), [MixMachine.kt:259](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:259).

<a id="machine"></a>
## 18. MixMachine lifecycle and deadlines

### 18.1 State/effect ownership

`MixMachine` is a pure reducer. `MixExecutor` owns one mutable state and serializes reduction and ordered adapter effects under a reentrant control lock. It publishes state/UI/transitioning flows and queues archives/telemetry/taste separately. Adapters offload heavy work; reducing an event does not decode, infer or render audio.

| State | Principal meaning |
|---|---|
| `Idle` | No admitted current preparation |
| `Preparing` | Current generation collecting evidence, plan, regions, stems or native build |
| `Moved` | Fresh generation preparing at a later minimum exit after missing an earlier target |
| `Ready` | Matching native session/prerequisites accepted before firing |
| `Armed` | Deck work armed against the frozen target |
| `Running` | Transition active |
| `HandingOver` | Native/ordinary-player ownership transfer underway |
| `Done` | Terminal completion |
| `LastResort` | Compatibility lifecycle for a bounded final musical exit; not the new last-phrase move shortcut |
| `Suspended` | Preparation/execution interrupted, with survivor handling |
| `Failed` | Typed terminal outcome for the generation |

Events include pair/queue, analysis/plan/region/stem/native-ready, build-start/refusal, tick, seek/skip/pause/resume, focus/route/background/thermal, upgrade/remix/level, prep abandonment, renderer error and handover completion. Event names do not establish their frequency or successful adapter effects.

### 18.2 Plan and readiness invariants

A normal preparation requires a frozen plan, physical regions, satisfied stems or an admitted dry choice, and matching renderer readiness. Stale plan/generation callbacks are inert. Repeated `PlanFrozen` with the same ID is a no-op. A different plan in the current generation clears regions/stem readiness, completed-stem count and renderer state/timing; old results cannot authorize the replacement.

`RegionsReady` and `StemsReady` name the plan. A stale regions callback after replacement does not trigger a new build. The focused lifecycle test proves the replacement waits for its own regions and stems before one renderer request and a matching start. The actual native buffers/publication still have their own identity checks beyond the pure reducer.

`RendererPrepared` can promote READY before commit or arm directly when it arrives inside the commit region while playing. Arrival after the tolerated target invokes missed-commit handling. No countdown is authorized solely by the plan or a PREPARED worker snapshot.

### 18.3 Timing defaults and domains

| Parameter | Source default | Domain |
|---|---:|---|
| Commit lead | `4 bars`, minimum `6,000 ms` | Musical/source-position lead |
| Countdown tolerance | `50 ms` | Target crossing |
| Moved banner | `3,000 ms` | UI duration |
| Remix minimum lead | `20,000 ms` | Before frozen exit |
| Planless deadline | `90,000 ms` | Monotonic elapsed stage budget |
| Queued renderer deadline | `45,000 ms` | Elapsed since queue stamp |
| Renderer compute cap | `10,000 ms` | Elapsed after build-start |
| Minimum arming floor | `1,500 ms` | Remaining positive lead |
| Non-renderer prep cap | `180,000 ms` | Monotonic elapsed budget |

`commitLeadMs = max(4 × barDurationMs, 6000)`, with normal commit at frozen exit minus that lead. Queue elapsed, compute elapsed and remaining arming lead are distinct. Comparing rising elapsed against falling lead would create an unintended halfway timeout; the current implementation keeps those clocks separate. Stage-entry stamps are not reset on each tick.

Elapsed deadlines can expire while the playhead is paused. Cleanup does not start audio merely because a deadline passed. Actual deadline observation still depends on ticks/build events and scheduling, so a configured cap is not a measured phone timing result.

### 18.4 vc112 missed-commit behavior

At the commit boundary, current logic follows these conditions:

1. If regions exist, stems are lagging or a dry build is already selected, the plan has a dry variant, no renderer exists and the source target is still ahead, request the same-plan dry renderer once. Do not request a renderer for nonexistent PCM.
2. Consider `nextEligiblePhraseMs`, then `lastPhraseDownbeatMs`. A candidate must be later than the old exit, leave full commit lead beyond current position, and advance beyond any previous moved target.
3. For that later target, cancel old preparation, increment generation, enter `Moved`, clear old plan/dependent readiness and emit `StartPrepare` with `minExitMs` set to the new target. Fresh selection/geometry/PCM must earn readiness.
4. If no later target qualifies but the original source exit is still ahead of tolerance, allow in-flight decode/build to finish there. This does not waive monotonic build/stage deadlines.
5. Once that remaining opportunity is gone, fail `NO_ELIGIBLE_BOUNDARY`, cancel preparation, retire prepared incoming state preserving the survivor, and publish telemetry/UI.

The final-phrase hint is not a clock-only edit to the old plan. The updated replay regression moves from a `180 s` old exit to a newly prepared `210 s` exit and retains a `40 s` new overlap; the old handover coordinate cannot end it early. The old `LastResort` type remains for other/compatibility paths, but this branch emits fresh `StartPrepare` rather than directly requesting an old no-stem renderer at a new target.

### 18.5 Failed-pair admission must re-enter the machine

`Failed` is not a preparation state. A background preparer restarted under that terminal state cannot promote through ordinary plan/regions/renderer events. Current coordinator retry dispatches `NextKnown`, allowing the reducer to establish a new generation and emit `StartPrepare`. The adapter records `activeMachineGeneration` from that effect and forwards it to the request.

This repairs an ownership mismatch; it is not proof all failures receive a future notification or sufficient remaining source lead. Predicate cooldown, notification wiring, special analysis recovery and ordinary queue advancement are specified separately in section 23.

Sources: [MixExecutor.kt:119](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:119), [MixMachine.kt:239](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:239), [MixMachine.kt:971](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:971), [MixMachineConfig.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachineConfig.kt), [MixPrepLifecycleTest.kt](/home/boxes/bitchord-mix/djmix-core/src/commonTest/kotlin/com/music/bitchord/djmix/core/machine/MixPrepLifecycleTest.kt), [MixMachineReplayTest.kt](/home/boxes/bitchord-mix/djmix-core/src/commonTest/kotlin/com/music/bitchord/djmix/core/machine/MixMachineReplayTest.kt), [PrepCoordinator.kt:196](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:196).

<a id="progress"></a>
## 19. Progress stages and countdown semantics

### 19.1 Weighted readiness, not elapsed work

`MixUiProjection.prepProgressPct` gives `10` points to each non-NONE analysis, `20` to a frozen plan, `20` to decoded regions, `25` to satisfied stems (or proportionally completed required stems), and `15` to a prepared renderer. No-stem-needed counts as an already satisfied requirement.

| No-stem/satisfied-stem shape | Calculation | Display |
|---|---|---:|
| No analysis yet | Stems not required | `25%` |
| Both analyses available | `25 + 10 + 10` | `45%` |
| Plan frozen, decoding incomplete | Previous + `20` | `65%` |
| Regions ready, native build incomplete | Previous + `20` | `85%` |
| Matching native renderer ready | Previous + `15` | `100%` |

A stem-required plan can follow a different sequence. A replacement plan or new generation can legitimately reduce progress. The number is neither elapsed-work completion, estimated time remaining nor transition success probability. Particularly in vc112, clearing old-plan readiness is more truthful than retaining a high percentage across a physically different plan.

### 19.2 Late failure and visible reset

At 85%, native compilation, geometry/materialization, actual build and safety verification can still fail. The earlier negative-PTS exception occurred at this late stage because canonical region construction rejected a negative start. Retaining that decoder fix does not eliminate every source/coverage/build failure.

FAILED UI retains reason/recipe where available, but progress returns to its default and `chipTextFor` returns empty text for FAILED, SUSPENDED, DONE and IDLE. The chip can disappear. Current `VisualFeedPublisher` separately calls the platform message host with `Mix unavailable: <reason>`, deduplicated by recipe/reason key. A toast/message attempt is not guaranteed to remain visible or be shown when the platform host is unavailable.

Thus a viewer can see “Building mix · 85%”, then no chip, then a new preparation percentage on an admitted retry. This does not mean an already guaranteed native mix was stolen by another planner. The retained failure state, message, Inspector and telemetry explain which boundary failed.

### 19.3 Countdown and live text

Only READY/ARMED display a recipe countdown. Remaining milliseconds round upward to seconds and are bounded around the firing tolerance to avoid a misleading lingering `0:00`. MOVED shows its later target for approximately `3 s`, then preparation text until actual readiness. RUNNING/HANDING_OVER show mixing. Legacy LAST_RESORT text says “Ending with echo-out”; the wording is not proof an echo or Festival-quality exit executed.

The chip is clickable with spoken semantics opening the Inspector. Preview waveforms, prefetched artwork and a selected incoming cue are not countdown authorities. A Start effect is also a control request; sink takeover/physical output remain separate observations.

Sources: [MixUiProjection.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixUiProjection.kt), [MixUiState.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/MixUiState.kt), [AutomixUiFormatting.kt:7](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/ui/djmix/AutomixUiFormatting.kt:7), [AutomixStatusChip.kt:39](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/ui/djmix/AutomixStatusChip.kt:39), [VisualFeedPublisher.kt:142](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/VisualFeedPublisher.kt:142).

<a id="native-playback"></a>
## 20. Native takeover, live clocks, and handover

### 20.1 Session publication and consumption

`PreparedSessionManager` consumes a prepared session matching pair/generation and requested stem variant. A compare-and-set removes it from the publisher and a session ownership claim prevents duplicate consumption. A shadow build can be constructed without publishing or retiring the live session; it is not automatically an upgrade.

`LoopMixSession` distinguishes still-prepared ownership from attachment ownership. Close is idempotent. A stale publisher alias must not destroy an already consumed/attached renderer. An installed capture-retirement hook can defer native retirement after ports are torn down. Retained value snapshots do not carry ownership of a live handle.

### 20.2 Prepared native execution and takeover

The Kotlin/JNI setup supplies PCM, stems, source knots/loop bounds, envelope lanes, rack and stretch configuration before `prepare`. Attaching arms the outgoing `LoopMixPort` at `takeoverUs`, sample rate and the renderer's first frame. The outgoing sink then switches from ordinary track PCM to the prepared renderer at the designated point.

Mix seconds are derived from the outgoing sink's presented source position minus the plan's outgoing start. The incoming ExoPlayer begins silently at a mix time/source coordinate consistent with native handover. It is aligned before becoming the surviving ordinary player; it does not provide a second independent audible clock for the overlap.

Handover source coordinate, release, element/adoption time, startup hold and limiter latency are distinct. `incomingTrackNow` uses the actual handover knot and subtracts limiter delay. Alignment converts offset to frames dropped or silence inserted at the incoming port.

### 20.3 Fresh clock readings

`LoopMixPort` publishes observed source position with arm generation, position epoch and sequence counter. Flush/reset increments/invalidate epoch. Control reads retry boundedly on publication contention and reject unset, stale or mismatched generation/epoch readings. Freshness is bounded to approximately `400 ms` around the shared monotonic reference, including bounded backward projection when a publication is slightly newer than the reference instant.

An unavailable clock is not extrapolated indefinitely. Splice capture buffers can compare ordinary decoder and native preroll by correlation/lag, but a captured correlation is a diagnostic mechanism, not a human report of an inaudible splice.

### 20.4 Live driver and incoming adoption

`LoopMixDriver` observes sink interruption and session mix time, handles synchronized pause, starts incoming at `inStartAt`, samples alignment and publishes beat/playhead visuals from the same mix clock. Incoming session-player adoption requires it to have started, be `STATE_READY`, have an appropriate session state and a fresh non-interrupted incoming sink reading.

Alignment constants are five rounds, fifteen samples, `30 ms` spacing and `1.2 s` settling. Median offset drives correction; sample spread is logged. These are configuration values, not measured convergence. A post-release incoming interruption has a short grace, while an outgoing flush can immediately invalidate the native path.

Finish checks both players, pause/interruption, clocks, release/splice position and native exit-gate violations. Brief publication contention can defer cleanup for up to `100 ms`; exhaustion takes an abnormal bail path. The ordinary incoming player is adopted only under the appropriate runtime conditions, and old resources retire separately. A pure reducer HandoverComplete is weaker evidence than these actual sink/player conditions.

### 20.5 Audio callback boundary

`LoopMixRenderer.render` operates under an atomic lifetime lease around the handle, validating render range and calling native render/readout. Preparation/capture configuration freezes before audio starts; heavy setup and retirement are control/worker responsibilities. Disk/network, SQLite, model inference and diagnostics bundling do not belong in the callback.

This is the inspected implementation boundary. It does not establish every hot-path branch is allocation-free or meets a particular device deadline. A targeted callback/performance trace and physical takeover/handover run are needed for those stronger claims. The changed vc112 native hash establishes changed payload bytes, not a measured runtime latency improvement.

Sources: [PreparedSessionManager.kt:54](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt:54), [LoopMixSession.kt:143](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixSession.kt:143), [LoopMixPort.kt:143](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixPort.kt:143), [LoopMixDriver.kt:35](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/LoopMixDriver.kt:35), [LoopMixDriver.kt:284](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/LoopMixDriver.kt:284), [LoopMixRenderer.kt:257](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixRenderer.kt:257), [loopmix_jni.cpp](/home/boxes/bitchord-mix/app/src/main/cpp/jni/loopmix_jni.cpp), [loop_mix_renderer.cpp](/home/boxes/bitchord-mix/native/loopmix/loop_mix_renderer.cpp).

<a id="concurrency"></a>
## 21. Concurrency, resource budgets, and cancellation

### 21.1 Work lanes and permits

`DjmixHeavyJobLock` provides distinct executors and permits. The historical description “all heavy work shares one lock” does not describe the renderer's current admission.

| Lane | Thread | Work and permit |
|---|---|---|
| Render build | `djmix-render-build` | Native session build/probe under a reserved render permit |
| Fast I/O | `djmix-fast-prep-io` | Cache/decode submission lane |
| Fast MIR | `djmix-fast-prep-mir` | Lightweight perception lane |
| Stems | `djmix-stems` | Separation, with cancellation token and shared memory permit |
| Legacy heavy callers | Their owning executors | Fair reentrant shared lock also used by analysis/stems |

The render permit is separate from the analysis/stem shared lock. Tier-0 preparation therefore need not acquire the memory permit occupied by SCNet. It still competes for real CPU/memory bandwidth and can wait behind other work on its own render executor; “separate permit” is not “guaranteed instantaneous build.” Existing heavy-job APIs remain for callers that have not migrated to fast lanes.

The render worker requests elevated Java/Android scheduling priority. Background lanes request background priority. These are scheduler requests, not a latency guarantee. `submitRender` and the verification/build helpers can nest the reentrant render permit on the same worker.

### 21.2 Main-thread and state confinement

ExoPlayer access and request construction belong to its controller/main thread. The service maintains an atomic position snapshot refreshed there for background preparation. A worker uses that snapshot rather than calling `player.currentPosition` directly. Lookahead capture likewise reads the queue on its owner thread.

`MixExecutor` serializes control events/effects under its state lock, with the updated state visible before a synchronous completion callback. It is not an audio callback lock. Adapters offload rendering, analysis and decoding. Terminal records, taste persistence and telemetry use bounded worker queues; saturation can decline new opportunities rather than building an unbounded history backlog.

`DjmixServices` has one process owner for flags, taste, store and retained context. Its model monitor and single command consumer protect mutation/persistence epochs. Calling an executor while holding the taste/model monitor is explicitly avoided in the owning design, preventing a lock-order inversion with executor callbacks.

### 21.3 Critical window and cancellation

The executor enters `AudioCriticalWindow` when a playing Ready/Armed target is within `8,000 ms` and throughout Running/HandingOver. It releases on failure, idle/suspend, seek/skip/queue invalidation and after a `2,000 ms` post-handover delay. Analysis/stem callers can yield around this window. The flag represents scheduling policy; it is not a measured statement that audio is currently rendering successfully.

Stem cancellation is sticky per token and polled between chunks. `STEM_CANCEL_TARGET_MS = 250` is a cooperative target when each chunk fits that bound. It cannot forcibly interrupt an arbitrary long native inference call at any sample. Cancel, stale-generation rejection, asynchronous native retirement and actual memory release are related but distinct observations.

Queue edits, seek epochs, generation changes, release flags and single-session ownership prevent stale results from attaching to newer playback. A cancelled worker may finish a bounded operation before noticing; its completion must fail publication admission. The same-generation PCM-retry timer checks generation and current execution state before enqueueing work.

### 21.4 Thermal and memory policy

New heavy preparation pauses at severe thermal status and resumes at moderate-or-below. Unknown/unavailable thermal readings are neutral rather than an indefinite pause latch. Background workers may wait; main-thread effects must not block for that wait. State-machine degradation of current work and native audible-session handling are separate from the gate for admitting another heavy job.

The service declines heavy SCNet/shadow work when Android reports low memory or available memory is not above `512 MiB`. Shadow upgrades additionally have their own `12,000 ms` timeout and `80 MiB` concurrent shadow-stem limit. These are admission budgets, not total process RSS, model peak memory or an OOM guarantee.

Next+1 lookahead analysis is requested only after both current analyses are usable and no longer running, below moderate thermal status and outside other relevant pressure. The three queued future summaries used by planning do not imply three simultaneous model passes.

### 21.5 Ticker resilience and firing

`TickEngine` launches the cancellable ticker before UI/detail observation so it owns initial player observation. Near a target it can tick every `20 ms`; ordinary cadence is phase-specific. A non-cancellation getter/iteration failure is reported as a burst and the loop yields/continues, with recovery instrumentation, instead of one exception permanently ending AutoMix.

The tick interval is requested cadence. It does not measure actual Android scheduling jitter, sink takeover time or audible onset. Start-effect instrumentation, native clock observations and captured audio answer different parts of that question. No new scheduling/cancellation/performance trace was collected here.

Sources: [DjmixHeavyJobLock.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/DjmixHeavyJobLock.kt), [MixExecutor.kt:280](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:280), [MixExecutor.kt:390](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:390), [PlaybackService.kt:2376](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:2376), [PrepThermalGate.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepThermalGate.kt), [PrepThermalState.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepThermalState.kt), [PairPreparer.kt:1551](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt:1551), [TickEngine.kt:90](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/TickEngine.kt:90).

<a id="interaction"></a>
## 22. Seeking, remixes, upgrades, and interruption

### 22.1 Seeking and scrub ownership

The reducer can preserve a non-audible Preparing/Ready/Armed plan when a seek remains safely before its exit guard. It does not treat Running/HandingOver as an unused prepared session. The controller distinguishes internal handover seeks, same-item user seeks, a new queue item and an emergency-tail case.

Scrub epoch and the generic `350 ms` settle window prevent pre-seek asynchronous work/visuals from resurrecting old intent. A seek may invalidate native clocks, countdown and plan/regions without invalidating every track-analysis/model cache. Queue occurrence matters alongside media ID when deciding whether a seek is still within the same opportunity.

For an audible native blend, emergency seek cleanup can request a short native tail/fade and bail while preserving the requested seek. This is transport recovery, not a completed planned DJ move. An internal silent-player alignment seek is filtered from user seek accounting so it does not repeatedly cancel the transition it is serving.

### 22.2 Remix and retained alternatives

`RemixRequested` is admitted only in appropriate Preparing/Ready phases with the configured `20 s` minimum lead. Replanning excludes the active recipe/signature constraints rather than rerunning an identical choice with a new label. A retained materialized portfolio can provide a verified alternative under exact identity/deadline checks.

User-requested upgrade requires native-source evidence and admitted safety, plus matching pair/generation/previous plan ID and allowed timing/level. `mixNow` is narrower: it is explicitly user-requested, must fit the permitted short-overlap/technique relationship and cannot replace an arbitrary running session. The UI calls it “Mix Now (Next 4 Bars)” and only exposes an actionable form while current readiness and lead allow it.

FULL-analysis automatic upgrades use the earlier exit and replacement commit lead with a `15,000 ms` safety margin. They cannot discard an already stem-capable Ready result for a dry replacement just because newer analysis arrived. A shadow build remains separate until promotion; a new analysis is not permission to mutate a live audible plan.

The Inspector's retained alternatives are detached evidence unless the current feed identity is still eligible for action. The UI rechecks the current key when the user presses remix or preview; a button from an old displayed snapshot must not silently act on the newest same-track pair.

### 22.3 Pause, focus, route and lifecycle events

| Event | Current intended control behavior |
|---|---|
| User pause | Synchronized pause state; no ordinary arm/fire while paused |
| Resume | Resume the owning decks/session together where valid |
| Transient focus loss | Explicit focus-pause flags rather than advancing one deck alone |
| Permanent focus loss | Suspend/cancel or retire appropriate work while preserving survivor |
| Route change | Refresh latency context and re-arm where supported; live sink validity still matters |
| Background / thermal change | Can degrade new stem work; not an unconditional rewrite of audible output |
| DJ level during preparation | Can cancel/restart under new effective policy |
| DJ level while Running/HandingOver | Deferred as next level |
| Queue edit / skip | Reconcile opportunity, cancel incompatible work and reject stale callbacks |
| Player/controller rebuild | New epoch; retained values can remain, live native handles cannot |

The code provides these ownership paths. No hardware test established every focus, route, pause, foreground/background or queue-edit race on vc112. A service-level playback trace and paired native/player clock capture would settle a concrete interruption case.

Sources: [MixMachine.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt), [PrepCoordinator.kt:620](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:620), [PrepCoordinator.kt:1011](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:1011), [CoordinatorTiming.kt:52](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/CoordinatorTiming.kt:52), [PairPreparer.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt), [MixViewPopup.kt](/home/boxes/bitchord-mix/sharedUi/src/jvmSharedMain/kotlin/com/music/bitchord/ui/player/MixViewPopup.kt).

<a id="recovery"></a>
## 23. Failures, decoder handling, retries, and fallbacks

### 23.1 Failure taxonomy

| Failure / symptom | Owning mechanism | Current consequence |
|---|---|---|
| Analysis still unavailable | Analyzer/model/source/restore and preparation wait | Bounded wait/update, typed abandonment or later analysis recovery |
| No candidate / no placement | Selector and mode-specific planner | Refusal, bounded alternate concrete recipe, possibly one reanalysis request |
| `prepared_out_pcm_incomplete` / `prepared_in_pcm_incomplete` | Physical decoded-span qualification | Same-plan decode retry while lead permits, then typed decode failure |
| `pcm_missing` at build | Prepared plan/V2/regions absent at renderer boundary | Current-generation renderer refusal; distinct from acoustic rejection |
| Canonical identity/geometry/recipe/capability issue | Concretizer/compiler/session build | Refusal rather than silently moving source anchors |
| Asynchronous build throw | Actual renderer worker body | `renderer_prepare_threw:<message>` |
| Submit rejected | Render executor submission | `executor_rejected:<message>` |
| Measured unsafe PCM | Native report with non-finite/clipping defect | Shared safety refusal |
| No native measurement / advisory musical failure | Diagnostic limitation/ranking | Ordinary admission can still succeed |
| Queue/compute/lead exhausted | Lifecycle deadlines | Dry build, fresh later-phrase generation, waiting at original target or clean failure |
| Live clock/sink/player failure | Driver/port/output ownership | Defer/settle/bail and preserve survivor where possible |

A disappearing progress chip is compatible with several rows. A reason from one failure does not establish that all later failures have that cause. Capture plan/generation/phase, decoded bounds, readiness and exact error detail together.

### 23.2 Stereo decoder negative PTS and priming

`AudioDecoder.decodeRegionStereo` seeks with a `250 ms` preroll and decodes through a `250 ms` end margin. It preserves real stereo channels rather than duplicating a mono mixture. Codec output may begin before source zero, particularly with Opus/WebM encoder pre-roll.

The retained negative-leading-PTS fix tracks first-output presence independently of timestamp sign, flattens stereo chunks and drops `ceil(-startSec × sampleRate)` pre-zero frames from both channels when the start is negative. It reanchors retained audio to `0.0`; a wholly pre-roll region or invalid rate returns null. It does not merely clamp metadata to zero while leaving pre-zero samples in place.

Two bounded positive-start cases also exist: from-start priming up to `80 ms` can be zero-padded at source zero, and a requested region starting up to `150 ms` late can receive bounded leading padding. Larger gaps remain visible. The requested start, real decoded start, channel lengths and sample rate determine the returned region.

Canonical `AudioRegionRef` rejects a negative start. Without the stereo-boundary trim, valid analysis and a visible plan could therefore end in a late canonical renderer exception. The helper tests establish array trimming/identity/refusal behavior. They do not run Android MediaCodec against the owner's original stream, cover every mono/streaming path or certify every corrupt container.

This fix is already in the vc111 specification. vc112 retains it. The newer EOF-tail logic belongs to physical coverage qualification, with a duration-based `2 s` end tolerance; it is not a new MediaCodec timestamp algorithm. The two mechanisms solve different failures and must not be described as one blanket decoder fix.

### 23.3 Four recovery paths with different admission

| Path | Identity / trigger | Bound |
|---|---|---|
| Same-plan PCM retry | Timer resumes PLANNED frozen plan in the same generation | Four delay candidates; sufficient precommit budget required |
| Failed-pair notification retry | `notifyPairPreparer` sees same failed pair and native availability | `8,000 ms` cooldown; attempt counter `< 6` |
| Analysis recovery tick | `TickEngine` sees same failed pair with `WAITING_ON_ANALYSIS`, both analyses usable and enough remaining track | Once per recorded recovery pair, with reset on relevant scrub/backward-position/ownership change; at least `18,000 ms` remaining |
| Forced reanalysis | No-placement pipeline asks to refresh a track | Once per track in preparer's `reanalyzedTracks` set |

Same-plan PCM retry preserves PLANNED state, stored plan and timing. It is actually scheduled with a cancellable timer and checked again before background work. Terminal failed-pair recovery instead has to re-enter MixMachine, because a bare preparer callback cannot promote a Failed machine.

### 23.4 vc112 failed-pair re-admission

The coordinator records the first observation of a failed pair with attempt count `1` and a current elapsed timestamp. On a later qualifying notification it checks same pair, Failed, native availability, attempts `< 6` and at least `8 s` since that stored time. It updates timestamp/count before dispatching `NextKnown` with the live position, level and playing state.

The reducer increments generation and emits one `StartPrepare`; the deck adapter triggers the preparer for that generation. This replaces a bare `onTrackStart` on the native failed-pair route. Such a bare restart would leave `asPrep(Failed) == null`, making rebuilt readiness callbacks inert.

The counter admits at most five additional qualifying re-entries after initialization to one before it reaches six. It is a coordinator-local bound, not a persistent universal number of attempts per song. First observed failure time can be later than the original failure. Pair/reset and alternate analysis-recovery conditions affect the surrounding opportunity.

**The cooldown does not itself schedule a notification.** Direct source call sites are track change, playlist change, seek-related paths and explicit remix. The new generic retry branch is in the normal, non-force/non-seek notification branch. The periodic tick has its separate narrower analysis-recovery case. No general repeating failed-pair timer or recurring `notifyPairPreparer()` tick call was found.

Consequently, the code establishes correct machine re-admission **when that path runs**, not guaranteed automatic recovery eight seconds after every terminal failure. A focused device/runtime trace with a non-analysis failure and subsequent notification events would settle whether the owner's observed interaction provides another opportunity.

### 23.5 Renderer refusal and asynchronous exceptions

`PreparedSessionManager.prepareRendererOffThread` catches exceptions inside the submitted runnable as well as executor submission. Catching only submission would miss an exception thrown later on the render worker. `CancellationException` is kept as obsolete/cancelled work; `refuseLive` prevents a stale/released generation from failing newer playback.

Before build it checks thermal admission, current snapshot/generation, plan/V2/PCM, canonical recipe/script and native availability. The build-start event stamps active compute only when work begins, not when it was queued. A failed stem-capable build can attempt the same plan's allowed dry session. A failed materialized session emits the actual refusal or `renderer_prepare_failed`.

Terminal prep abandonment cancels work, retires prepared incoming resources as appropriate, emits typed telemetry/UI and keeps a survivor where possible. Cleanup does not start audio merely to clear a progress state. Native handles use separate retirement/lifetime rules so worker completion cannot free a session already attached to live ports.

### 23.6 Fallback policy

`BailFallbackHandler.classicFallbackOnRendererUnavailable` checks Festival first. It sets `festival_requires_native:<reason>`, clears the planned transition/window and allows ordinary media progression. Festival's emergency classic entry also refuses substitution. Thus a native failure can mean no DJ transition for that opportunity; it does not guarantee a crossfade or emergency echo-out.

Other modes can resolve a non-native fallback, including bounded matched-loudness handover. Club can reject an inappropriate gapless result via `club_rejects_gapless:<reason>`. The resolver considers usable analysis, coarse musical decline, recovery context, failed plan, durations and configured fade. A matched-loudness transition is transport behavior, not automatically equivalent to the requested flagship move.

Missed-target fresh `Moved` preparation, same-plan dry build, planner last-resort, non-native fallback and live emergency tail have distinct meanings. Historical telemetry can contain `CLASSIC_RENDERER_UNAVAILABLE`; the controller mode branch still decides actual audio. An emitted telemetry label is not evidence of an executed fade or Festival-quality result.

Sources: [AudioDecoder.kt:119](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/AudioDecoder.kt:119), [AudioDecoder.kt:172](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/AudioDecoder.kt:172), [StemWindowPlanner.kt:713](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:713), [CoordinatorDecisions.kt:178](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/CoordinatorDecisions.kt:178), [PrepCoordinator.kt:1163](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:1163), [TickEngine.kt:573](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/TickEngine.kt:573), [TrackAnalyzer.kt:643](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:643), [PreparedSessionManager.kt:282](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt:282), [BailFallbackHandler.kt:140](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/BailFallbackHandler.kt:140).

<a id="inspection"></a>
## 24. Visuals, Inspector, diagnostics, and learning

### 24.1 Visual state follows an owned transition

The app publishes artwork/Canvas/mini-player movement, waveforms, faders, beats and transition markers. Incoming artwork/Canvas can be prefetched during preparation. Visual arm/start/complete carries generation/context and is coordinated with session timing rather than constituting audio authority.

Preview work is bounded: `3,000` waveform bins, `64` fader sample points, `5,000 ms` waveform retry interval, `1,500 ms` stale-preview retention and `3 s` extra decode padding appear in current constants. Preview decode/format failure can happen independently of renderer readiness. A retained waveform does not prove its renderer still owns the current pair.

`VisualFeedPublisher` reconciles raw playlist mutation against the visual queue snapshot, entry IDs and tiers, allowing supported append/history-trim reconciliation while cancelling incompatible reorder/replacement. Metadata equality alone does not compare all extras. This prevents an old visual B deck being attributed to a new queue occurrence with equal title/ID.

### 24.2 Inspector presentation and actions

The Inspector shows effective level/phase, recipe or honest compiled move name, tempo/key strategy, archetype, engine-tier label and available acoustic gate results. Readiness describes analysis, plan, stems and renderer stages. The “Why” copy can include placement and bounded taste adjustment; technical detail can expand separately.

Actions include Try Another Move, eligible Mix Now, thumbs-up/down and Flag this mix. Mix Now is held until sufficient preparation and more than four bars of lead; the UI rechecks current identity/readiness before dispatch. Retained snapshots can remain readable after playback progresses, but a retained action cannot target an unrelated current generation just because the same songs appear again.

A passed gate badge reports a diagnostic result from its retained source. The Inspector's engine-tier or technique text does not establish measured completion. Ordinary admission may succeed with advisory failures or absent measurement, so Ready does not imply all six acoustic gates display pass.

### 24.3 Failure visibility

The terse player chip hides terminal Failed/Suspended/Done/Idle text. `syncInspectorWithUiState` nevertheless attempts one `Mix unavailable: <reason>` message per changed recipe/reason key and publishes retained failure context. A repeated identical reason can be deduplicated; a suppressed chip does not mean the machine forgot why preparation stopped.

The prefix is present in APK DEX. Actual toast/host-message timing, accessibility presentation and persistence on the owner's phone were not exercised. The vc111 document's hidden-chip description omitted this path; the missing vc111 binary prevents dating the message's introduction confidently.

### 24.4 Retained context, capture and flag bundles

`RetainedMixContext` can contain frozen plan/recipe, render geometry and compiled script, A/B analyses, flag/taste snapshot, asset/model hashes, events, telemetry, capture reference/status and originating player epoch. Construction requires pair/plan/generation identities to agree; deep detachment keeps retained arrays/collections from being mutable aliases to live state.

`DjmixServices` owns these values at process scope. Native pointers deliberately do not survive the epoch. Explicit ratings identify an archived record ID plus plan/generation/recipe, so rating an older occurrence is not applied to the newest same-pair row.

Capture has status/metadata and may be unavailable, incomplete or unregistered. A field named audioCaptureRef, a capture-enabled request or a retained native renderer does not establish a successfully recorded full overlap. Flag-bundle replay needs the actual files/provenance. Diagnostic exports can include song metadata and, when captured, audio; a reviewer should understand the contents of a bundle before using it as external evidence.

### 24.5 Learning and effective flags

The taste model uses explicit ratings and eligible implicit reaction/skip/seek signals. Learning is gated by current settings/flags/recipe policy, with asynchronous persistence and reset epochs preventing stale queued writes from restoring pre-reset values. Planner adjustments are bounded, context/genre-dependent where available and disabled when policy says so.

Effective flags merge code defaults, a verified release override and sparse developer overrides. The release updater admits its network fetch on validated Wi-Fi and verifies the paired SHA-256 before publishing; a previously verified generation remains readable offline. This is configuration trust based on the implemented digest mechanism, not a separately established publisher-signature scheme.

Defaults have Safe mode off, no forced level/recipe, learning on and no kill switches. Safe mode allows only `S1`/`S5` and straight geometry. Recipe/stem/analysis/recipe-lab/NPU kill switches and forced pins can further constrain execution; frozen-plan policy refusal reports incompatible execution rather than silently rewriting it. NPU flags cannot override the current compile/runtime `false` gate.

Taste is local preference bias, not autonomous proof of musical value. It cannot supply missing PCM, bypass non-finite/clipping refusal or demonstrate that an owner enjoyed a particular move. An explicit thumbs record and comparative listening observation are more direct preference evidence than a quality-score increment.

Sources: [VisualFeedPublisher.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/VisualFeedPublisher.kt), [MixViewPublisher.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixViewPublisher.kt), [CoordinatorTiming.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/CoordinatorTiming.kt), [MixViewPopup.kt:430](/home/boxes/bitchord-mix/sharedUi/src/jvmSharedMain/kotlin/com/music/bitchord/ui/player/MixViewPopup.kt:430), [DjmixServices.kt:49](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/DjmixServices.kt:49), [MixExecutor.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt), [DjmixFlags.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/diagnostics/DjmixFlags.kt), [TasteModel.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/learning/TasteModel.kt).

<a id="persistence"></a>
## 25. Persistence, downloads, integrations, and backup

### 25.1 AutoMix database and analysis cache

`DjmixDatabase` is direct `SQLiteOpenHelper` wiring, with WAL and NORMAL synchronization. It is not the historical Room proposal. Database schema version is `2`; core analysis payload schema is `3`, with model/perception/source compatibility determining reuse.

| Table | Purpose |
|---|---|
| `track_analysis` | Versioned analysis payload, content/model/perception metadata |
| `stem_index` | Separated-stem cache/index metadata |
| `transition_history` | Frozen-plan/transition records and outcomes |
| `preference` | Persisted taste/preference state |

Normal migration is additive/idempotent. Open recovery is more destructive: `openOrNull` can catch an open failure, delete `djmix.db` and its sidecars, retry once, then operate without the cache. Because taste/history share that database, normal additive migration is not a guarantee those records survive corruption recovery.

`TrackAnalyzer` also has a legacy `AnalysisStore` file and bridge/migration/restore path. Ordinary background restoration prefers the current store when applicable. Stored model declarations are compared under compatibility policy; remote legacy-compatible rows can be marked unverified. Forced refresh bypasses restore in that analyzer lifetime and invalidates the legacy file, rather than asserting all persistent evidence has disappeared or already been refreshed.

### 25.2 Audio cache and saved downloads

`AudioCache` is process-shared playback/read-ahead/analysis-copy state with rendition/origin keys and complete/partial behavior. It is separate from the user's saved-download collection. A network error should not mean a known good complete copy is discarded; origin/rendition and completion flags matter.

`Downloads` tracks requested/pending/running/saved state and collection metadata, persists recoverable work and uses foreground download service/WorkManager support. A recorded saved URI is checked before reuse; a stale saved claim can be removed instead of remaining a falsely openable offline item.

Normal storable downloads use `DownloadStore` under shared Music/BitChord storage. API 29+ uses MediaStore pending rows; older supported versions use a `.part` file followed by rename and media scanning. Destination reservation prevents parallel same-name downloads overwriting one another. Artwork/metadata/lyrics work can proceed alongside transfer and is incorporated before committing the visible result where supported.

HLS/DASH offline routes use private packages and sidecars. A saved collection is therefore not universally a directory of single FLAC files. Stream download permission, source auth, storage access and actual saved-file presence remain runtime conditions.

### 25.3 Lyrics, artwork and listening records

Lyrics are resolved through a shared repository with provider timing/quality/caching policy. Word timing, line timing, translation/romanization and planner phrase intervals are different outputs; a line timestamp alone is not measured word timing. Timed-lyric evidence can be useful without being sample-exact vocal activity.

Artwork/Canvas have separate loading/cache policy. Canvas video cache is not audio cache. Listening/Replay state is device-local with optional export/Drive synchronization. The application initializes language/session/network hooks before authenticated catalog use and installs Spotify-related provider integration; this does not imply Spotify supplies every audible stream.

### 25.4 Accounts and platform permissions

Startup restores active account/session/profile and installs authenticated cookie state in the network client. Source/auth configuration uses the project's encrypted-preferences abstraction with its recovery/degradation behavior. Private credentials were not read and platform-wide encryption guarantees were not evaluated.

The APK's merged manifest requests network/state, wakelock, foreground media/data work, notifications, vibration, audio settings, Bluetooth connection/name access, package installation requests, local-audio/media reads, legacy storage under SDK bounds and boot completion. The appendix lists exact names and bounds. Runtime grants are not established by declaration. Optional USB host and `libcdsprpc.so` declarations likewise do not prove hardware availability or NPU execution.

### 25.5 Integrations and ownership

| Integration | Implemented surface | Evidence limit |
|---|---|---|
| Last.fm / ListenBrainz / scrobbling | Settings and delivery/retry components | No successful delivery checked |
| Discord | Presence/session network integration | Not a playback or AutoMix clock |
| Spotify | Library/import/provider/Canvas hooks | Not universal stream or authenticated-session proof |
| WebDAV / SMB / local audio | Source/file/artwork handling | Server, credential, permissions and format runtime conditions |
| Android Auto / media buttons / widgets / Quick Settings | Manifest/service/session endpoints | No vehicle/widget/device acceptance run |
| Wear | Phone-side data/command/stream endpoints | No companion APK bundled and no watch session tested |
| Cast | Phone queue + receiver clock | Remote URL/header/local-file constraints |
| Listen Together | Server/party synchronization and controls | Excludes ordinary local pair prep while in party |
| Google Drive | Device-aware backup/listening sync | Requires account/grants/device identity and network |

### 25.6 Backup and update

`Backup` exports listening records and typed preferences, with credentials excluded from preferences. It deliberately excludes audio cache/download/artwork payloads. Preference type tags prevent, for example, a Float from returning as a Double after JSON import. App/schema/parse validation happens before application. That pre-validation is not a proof of cross-store rollback if later writes fail.

Drive backup keeps its account, installation/device identity, schedule and grants in a separate preference file so replacing ordinary settings does not silently impersonate another device or restore credentials. A mutex prevents overlapping sync. Default daily frequency is only a configuration value until the user connects/selects a device and grants access. Peer listening merge uses device-aware state rather than blindly summing duplicate exports.

The updater queries `https://api.github.com/repos/survey-sudo/bitchord-mix/releases/latest`, compares fork/upstream version forms, selects APK metadata, downloads into app cache and hands the file through FileProvider to Android's installer. It can use supplied release SHA-256/size metadata where available. Android install permission, matching package/signature and version rules still apply. No backup, restore, update, download or installation was performed in this documentation task.

Sources: [DjmixDatabase.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/store/DjmixDatabase.kt), [DjmixAnalysisStore.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/store/DjmixAnalysisStore.kt), [TrackStoreBridge.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/store/TrackStoreBridge.kt), [AnalysisStore.kt](/home/boxes/bitchord-mix/shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/AnalysisStore.kt), [AudioCache.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/AudioCache.kt), [Downloads.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/download/Downloads.kt), [DownloadStore.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/download/DownloadStore.kt), [LyricsRepository.kt](/home/boxes/bitchord-mix/shared/src/jvmSharedMain/kotlin/com/music/bitchord/data/lyrics/LyricsRepository.kt), [Backup.kt:21](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/stats/Backup.kt:21), [DriveBackup.kt:48](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/backup/DriveBackup.kt:48), [AppUpdateChecker.kt:23](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/AppUpdateChecker.kt:23).

<a id="evidence"></a>
## 26. Verification evidence and limits

### 26.1 Fresh read-only checks

| Check | Result | Claim it supports |
|---|---|---|
| SHA-256 and file size | Match selected vc112 identity | Exact local artifact examined |
| Badging / merged manifest | App ID/version/SDK/ABI/permissions and components inspected | Packaging and declared entry points |
| Signature verification | One signer, v2/v3 verified, fork certificate matches | Signed package identity; not runtime acceptance |
| ZIP alignment | `zipalign -c -P 16 4` succeeded | Inspected ZIP/native page-alignment constraints |
| ELF program headers | `39` PT_LOAD segments across `14` libraries satisfy 16 KiB checks | Native packaging alignment, not all device loader behavior |
| Structural audit | Payload checks passed; deliberate structural-only exit `3` | Early structural checks, not a freshly executed full release gate |
| DEX string tables | Two DEX files parsed, selected markers/errors found | Presence/absence of literals and engine vocabulary |
| Models and registry | Two pinned ORT assets; current registry inspected | Bundled/registered model inventory |
| Recipe contents | All 28 parsed, enabled/step/stem counts checked, mirrors compared | Packaged recipe state and mirror correspondence |
| Git/source tracing | Dirty base and executable branches/callers inspected | Current implementation description, with provenance limits |
| Retained XML/log parsing | Totals, timestamps and relevant cases inspected | Previously retained host execution evidence |

No Gradle build, dependency installation, source modification, new unit/native test execution, host audio render, phone installation, network-provider run or physical playback was performed to write this document. Only this reference file was written in the repository by this research task; other shared-checkout edits were preserved.

### 26.2 Retained tests, with execution time

Existing XML was parsed; task up-to-date status and test-source presence were not substituted for executed cases.

| Report set | Suites | Cases | Failures | Errors | Skipped | Non-skipped |
|---|---:|---:|---:|---:|---:|---:|
| `djmix-core` JVM | 32 | 281 | 0 | 0 | 0 | 281 |
| `shared` JVM | 103 | 740 | 0 | 0 | 0 | 740 |
| App prodDebug unit tests | 253 | 2,113 | 0 | 0 | 13 | 2,100 |
| App devDebug focused re-admission report only | 1 | 2 | 0 | 0 | 0 | 2 |

| Report set | Earliest XML timestamp | Latest XML timestamp |
|---|---|---|
| Core | `2026-12-05T10:48:42.943Z` | `2026-12-05T10:48:50.020Z` |
| Shared | `2026-12-05T10:48:55.573Z` | `2026-12-05T10:49:39.541Z` |
| App | `2026-12-05T06:48:18.044Z` | `2026-12-05T06:48:45.476Z` |
| App devDebug focused re-admission | `2026-12-05T10:50:03.702Z` | Same selected suite |

The prodDebug app XML is older than the later lifecycle/native changes and the selected release build. Its all-pass totals cannot establish the new coordinator re-entry wiring. `FailedPairRetryTest` has three retained predicate cases checking cooldown/current pair/native availability and bound; those are not integration or scheduled-delivery tests.

A closing report search also found one separate devDebug `FailedPairReadmissionTest` XML with two passing cases at `10:50:03.702Z`. It uses the production coordinator, executor, reducer, adapter and a real preparer, with proxy player/host dependencies. The first case manually invokes notifications before/after cooldown, observes a new generation and exactly one `StartPrepare`, confirms the preparer received that generation and rejects an old-generation callback. The second confirms no duplicate start after the machine has already re-entered Preparing. This is retained host integration evidence for manual notification re-admission, not a repeating timer, real decode/render or phone playback result. No new tests were run by this documentation task.

### 26.3 Focused retained regression evidence

| Suite / selected case | Retained evidence | What it establishes |
|---|---|---|
| `MixPrepLifecycleTest` | 27 cases, zero failures, `10:48:44.542Z` | Pure lifecycle behavior, including replacement readiness and waiting for PCM at commit |
| `replacementPlanWaitsForItsOwnPcmAndStemsBeforeBuildingRenderer` | Case exists in passing XML | Old-plan regions/stems cannot authorize a replacement's renderer |
| `commitLeadWaitsForPcmInsteadOfRequestingAnImpossibleRenderer` | Case exists in passing XML | No renderer request without regions merely because commit lead is reached |
| `MixMachineReplayTest` | 12 cases, zero failures, `10:48:44.518Z` | Deterministic state/effect scenarios |
| `scenario4LastPhraseRequiresFreshGeometryAndPcm` | Case exists in passing XML | New generation/plan/regions at last phrase; one start at the new coordinate |
| `NativeAcousticRepairTest` | 22 cases, zero failures, `10:48:46.605Z` | Repair/admission and analysis-clock arithmetic fixtures |
| `incomingAnalysisClockFollowsQuantizedTeaserAndRelease` | Case exists in passing XML | Quantized teaser/release source mapping |
| `matchedDropSwapTeaserRunsForwardToTheDetectedDrop` | Case exists in passing XML | Intended incoming drop reached after teaser run-on |
| `Vc108RackCompilerTest` | 9 cases, zero failures, `10:48:49.997Z` | Compiled rack/fader fixture assertions |
| `dropSwapIncomingGainFollowsAudibleStartNotTeaserRelease` | Case exists in passing XML | No unintended extra teaser-release silence in the checked lane shapes |
| `melodySwapKeepsOutgoingBodyWhileIncomingTeaserIsMuffled` | Case exists in passing XML | Outgoing high-mid preservation until the strike for checked cases |
| `PlaybackPlanConcretizerDropAndLoopTest` | 8 cases, zero failures, `10:49:05.772Z` | Shared concrete plan/geometry/coverage fixtures |
| `loopTailReachingTheSourceEndIsSilenceNotMissingPcm` | Case exists in passing XML | Bounded near-EOF loop-tail coverage and refusal of larger truncation |
| `Vc110NativeSessionAdmissionTest` | 8 cases, zero failures, `10:48:44.684Z` | Shared admission/lifecycle policy, not a real native phone probe |
| `AudioDecoderNegativeLeadTest` | 3 cases, zero failures, `06:48:45.315Z` | Pre-roll trim, nonnegative identity and wholly-pre-roll refusal helper behavior |
| `FailedPairReadmissionTest` | 2 cases, zero failures, `10:50:03.702Z`, devDebug | Coordinator → reducer → adapter → preparer generation re-admission under explicit notifications; stale-event and duplicate-start checks |

The native source also includes LR4 return-to-dry and riser/impact regression assertions in `vc108_dsp_test.cpp`. Source presence is not a retained XML native execution record. No fresh C++ compile/run was performed, and this reference does not claim those assertions executed on the selected phone binary.

Sources: [core XML](/home/boxes/bitchord-mix/djmix-core/build/test-results/jvmTest), [shared XML](/home/boxes/bitchord-mix/shared/build/test-results/jvmTest), [app prodDebug XML](/home/boxes/bitchord-mix/app/build/test-results/testProdDebugUnitTest), [focused devDebug XML](/home/boxes/bitchord-mix/app/build/test-results/testDevDebugUnitTest/TEST-com.music.bitchord.playback.djmix.FailedPairReadmissionTest.xml), [FailedPairReadmissionTest.kt](/home/boxes/bitchord-mix/app/src/test/java/com/music/bitchord/playback/djmix/FailedPairReadmissionTest.kt), [FailedPairRetryTest.kt](/home/boxes/bitchord-mix/app/src/test/java/com/music/bitchord/playback/djmix/FailedPairRetryTest.kt), [AudioDecoderNegativeLeadTest.kt](/home/boxes/bitchord-mix/app/src/test/java/com/music/bitchord/playback/smart/AudioDecoderNegativeLeadTest.kt), [native regression source](/home/boxes/bitchord-mix/native/loopmix/vc108_dsp_test.cpp).

### 26.4 Build and audit records

The retained release log [bitchord-vc112-release-3g.log](/tmp/opencode/bitchord-vc112-release-3g.log) ends in successful `assembleProdRelease` with only `17` executed tasks and `124` up-to-date. It is evidence of that build's completion, not proof every prior task was rerun. The retained [full APK audit log](/tmp/opencode/bitchord-vc112-apk-audit.log) identifies this checksum and reports `APK OK`.

Fresh direct checks independently verified key package facts. None of these records establishes a byte-for-byte reproducible source input snapshot. R8 mapping and merged-manifest outputs can help map optimized methods/components, but their filesystem timestamps are not signed provenance. The APK has no observed embedded Git dirty-diff digest that binds it to all current source bytes.

### 26.5 Unresolved evidence and the check that would settle it

| Not established | Exact evidence needed |
|---|---|
| Full source-to-APK correspondence | Preserve all source/build inputs, dependencies/tool versions and environment, perform controlled rebuild, compare all nonsigning payload entries and inspect any expected differences |
| Full vc111→vc112 binary delta | Recover the exact vc111 checksum-bound APK and run entry-by-entry comparison; method/native diff for changed entries if causal detail is needed |
| Real-device acceptance | Replace-install selected checksum on the intended compatible device, record version/settings/route and inspect a complete transition lifecycle without uninstall/data clear |
| Musical superiority or Festival goal | Comparable real-song renders/device recordings and owner listening against stated baselines, with cue/phrase/payoff judgment rather than score-only acceptance |
| General retry automatically occurs after every failure | Runtime trace a non-analysis terminal failure, notification call sites, cooldown and new `NextKnown`/`StartPrepare`; no such repeating timer was found statically |
| Selected APK performs failed-pair recovery on device | Capture current-pair notification, new generation, preparation and readiness on the selected binary; the two retained host integration cases manually invoke notifications and do not decode/render |
| EOF tolerance corresponds to true codec EOF for a case | Capture requested bounds, actual decoded frames, container duration/EOS and audible tail on the real stream |
| Physical native takeover/handover is reliable | Paired sink/native/player clock/capture trace plus audible output on the intended route, including seek/pause/flush cases |
| Post-calibration report measures the tuned result | Render the tuned candidate again and compare its measured output; current verifier does not do this automatically |
| Optional/staged models actually installed/used | Device-private verified model inventory plus inference/provider/provenance trace |
| NPU acceleration benefit | A different enabled runtime configuration and measured workload/latency/power comparison; current production gates are false |
| Cancellation/thermal/performance targets hold on phone | Device trace under representative load, recording chunk boundaries, resource state and real elapsed cancellation/build behavior |
| All source/output/integration routes work | Focused runtime checks of named provider/auth/container/device/output; no blanket result follows from packaged libraries |

This table states evidence limits, not authorization or a new work plan. The current task ends with the reference. Source comments, old plans, a test count and a signed APK do not fill the missing acceptance evidence.

<a id="reviewer"></a>
## 27. Reproduction commands and reviewer reading path

### 27.1 Inspect the existing selected APK

Run from `/home/boxes/bitchord-mix`. These commands read the artifact; they do not build or install it. Exact SDK paths shown are those available on this box.

```sh
sha256sum app/build/outputs/apk/prod/release/bitchord-mix-vc112-prod-release.apk

/home/boxes/android-sdk/build-tools/36.0.0/aapt dump badging \
  app/build/outputs/apk/prod/release/bitchord-mix-vc112-prod-release.apk

/home/boxes/android-sdk/build-tools/36.0.0/aapt dump permissions \
  app/build/outputs/apk/prod/release/bitchord-mix-vc112-prod-release.apk

/home/boxes/android-sdk/build-tools/36.0.0/aapt2 dump xmltree \
  --file AndroidManifest.xml \
  app/build/outputs/apk/prod/release/bitchord-mix-vc112-prod-release.apk

/home/boxes/android-sdk/build-tools/36.0.0/apksigner verify --verbose --print-certs \
  app/build/outputs/apk/prod/release/bitchord-mix-vc112-prod-release.apk

/home/boxes/android-sdk/build-tools/36.0.0/zipalign -c -P 16 4 \
  app/build/outputs/apk/prod/release/bitchord-mix-vc112-prod-release.apk
```

For the scoped structural audit, set SDK/temp/version identity explicitly so a later source version bump or a different default cannot change the target being checked:

```sh
ANDROID_HOME=/home/boxes/android-sdk \
TMPDIR=/tmp/opencode \
AUDIT_EXPECTED_VERSION_CODE=112 \
AUDIT_EXPECTED_VERSION_NAME='1.10.1-mix+17' \
  ./tools/audit-apk.sh --structural-only \
  app/build/outputs/apk/prod/release/bitchord-mix-vc112-prod-release.apk
```

Successful structural mode deliberately returns `3`, emits a structural-only warning and does not print `APK OK`. A shell wrapper should distinguish this documented result from `1` for a payload defect. Full release-gate mode removes `--structural-only`; it was not freshly run by this documentation task. The script was concurrently updated after the initial inspection to derive default version settings from `build.gradle.kts`, which is why the explicit identity remains useful for a version-bound check.

### 27.2 Inspect payload without trusting ZIP timestamps

```sh
python3 - <<'PY'
from pathlib import Path
from hashlib import sha256
import json
import zipfile

apk = Path('app/build/outputs/apk/prod/release/bitchord-mix-vc112-prod-release.apk')
with zipfile.ZipFile(apk) as archive:
    for entry in archive.infolist():
        name = entry.filename
        if name.endswith('.dex') or name.startswith('lib/') or name in (
            'assets/models.json', 'assets/nirovi_int8.ort', 'assets/syvenu.ort'
        ):
            print(name, entry.file_size, sha256(archive.read(name)).hexdigest())
    for name in sorted(archive.namelist()):
        if name.startswith('assets/recipes/') and name.endswith('.json'):
            recipe = json.loads(archive.read(name))
            print(recipe['id'], recipe['enabled'], len(recipe['steps']),
                  len(recipe.get('noStemSteps', [])))
PY
```

Use DEX's string-ID table or `dexdump` for string/code inspection; a raw binary grep can confuse encoded strings and unrelated payload text. A literal's absence is only absence from that inspected representation, especially after R8 optimization. Presence does not establish reachability or execution.

`tools/apk-parity.py BASELINE_APK CANDIDATE_APK` compares all nonsigning ZIP entry bytes, reporting added/removed/changed entries. It ignores only recognized top-level signature artifacts, not arbitrary `META-INF` content. The exact vc111 artifact is unavailable, so this two-input comparison could not be run for vc111 versus vc112. Comparing an APK to itself would not settle that gap and was not substituted for it.

### 27.3 Existing test entry points

The retained results come from `:djmix-core:jvmTest`, `:shared:jvmTest`, `:app:testProdDebugUnitTest` and the selected focused `:app:testDevDebugUnitTest` report. Focused source suites are named in section 26. A later authorized code-validation task can select the responsible suite instead of rebuilding the entire app for a pure reducer/geometry question.

These task names describe reproduction entry points; no Gradle command was run here. Production packaging entry is `:app:assembleProdRelease -Pbitchord.bundleWear=false`. Builds, installs, dependency resolution and signing are outside this documentation task. The target APK already exists and should not be replaced by rebuilding merely to inspect it.

### 27.4 Efficient source reading order

| Order | Read | Question answered |
|---:|---|---|
| 1 | [AGENTS.md](/home/boxes/bitchord-mix/AGENTS.md), sections 1–2 of this file | Product standard, selected bytes and evidence boundary |
| 2 | [settings.gradle.kts](/home/boxes/bitchord-mix/settings.gradle.kts), [AndroidManifest.xml](/home/boxes/bitchord-mix/app/src/main/AndroidManifest.xml) | Modules and declared Android ownership |
| 3 | [BitChordApplication.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt), [PlayerConnection.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlayerConnection.kt) | Startup, session/controller, queue/epoch identity |
| 4 | [PlaybackService.kt:2376](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:2376), [PrepCoordinator.kt:1076](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:1076) | Actual injected dependencies and request gates |
| 5 | [TrackAnalysis.kt](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/TrackAnalysis.kt), [TrackAnalyzer.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt) | Evidence and its actual producers |
| 6 | [TransitionPlanSelector.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/TransitionPlanSelector.kt), [PairPlanner.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PairPlanner.kt) | Real route precedence and refusal handling |
| 7 | [ClubEnginePlanner.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt), [ArchetypeChoreographer.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ArchetypeChoreographer.kt) | Mode-specific musical construction |
| 8 | [RecipeInterpreter.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/RecipeInterpreter.kt), [ClubEngineCurves.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/ClubEngineCurves.kt), [PlaybackPlanConcretizer.kt](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/djmix/PlaybackPlanConcretizer.kt) | Frozen choice → physical source clocks and actual automation |
| 9 | [PairPreparer.kt:1429](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt:1429), [StemWindowPlanner.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt), [PlaybackGeometryQualification.kt:295](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/loopmix/PlaybackGeometryQualification.kt:295) | PCM/stem work, reuse, EOF tolerance and retry |
| 10 | [PreparedSessionManager.kt:108](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt:108), [Vc108Contracts.kt:188](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/Vc108Contracts.kt:188) | Probe and actual safety/admission policy |
| 11 | [MixMachine.kt:971](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:971), [MixExecutor.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt), [PrepCoordinator.kt:1163](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:1163) | Lifecycle/deadlines and failed-pair re-entry |
| 12 | [LoopMixSession.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixSession.kt), [LoopMixPort.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixPort.kt), [LoopMixDriver.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/LoopMixDriver.kt) | Audible clock, takeover, ownership and handover |
| 13 | [club_dsp_rack.h](/home/boxes/bitchord-mix/native/loopmix/club_dsp_rack.h), [loop_mix_renderer.cpp](/home/boxes/bitchord-mix/native/loopmix/loop_mix_renderer.cpp) | Actual DSP and physical loop behavior |
| 14 | [MixUiProjection.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixUiProjection.kt), [VisualFeedPublisher.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/VisualFeedPublisher.kt), [DjmixServices.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/DjmixServices.kt) | Readiness copy, retained diagnostics, learning and evidence |
| 15 | Named tests and retained XML in section 26 | Regression intent, what executed, and limits |

Read neighboring implementation/tests for a concrete question. Archived histories, obsolete “active” plans and a file's version-like class name are not current instructions or execution proof.

<a id="payload"></a>
## 28. APK payload appendix

### 28.1 Native-library inventory

All paths below are relative to APK `lib/arm64-v8a/`; byte counts are uncompressed. These are all fourteen packaged native libraries, not just app-owned libraries.

| Library | Bytes | Role |
|---|---:|---|
| `libandroidx.graphics.path.so` | 10,096 | AndroidX graphics |
| `libbitchord_analysis.so` | 609,312 | Native analysis |
| `libbitchord_dsd.so` | 271,024 | DSD |
| `libbitchord_dst.so` | 12,480 | DST |
| `libbitchord_exclusive.so` | 580,416 | Exclusive output |
| `libbitchord_loopmix.so` | 609,840 | Prepared native transition renderer/DSP |
| `libbitchord_stretch.so` | 412,080 | Stretch |
| `libbitchord_usb.so` | 344,280 | Direct USB |
| `libconscrypt_jni.so` | 2,103,592 | Crypto/TLS dependency |
| `libffmpegJNI.so` | 2,106,008 | FFmpeg integration |
| `libonnxruntime.so` | 34,208,672 | CPU ONNX Runtime core |
| `libonnxruntime4j_jni.so` | 92,064 | ORT Java bridge |
| `libquickjs.so` | 787,936 | QuickJS dependency |
| `libspake2.so` | 28,192 | Pairing dependency |

There are seven `libbitchord_*.so` entries, fourteen libraries total and thirty-nine PT_LOAD segments. No packaged QNN/SNPE/vendor NPU runtime family was found. Feature presence in this inventory is not proof the relevant route ran.

### 28.2 Payload hashes and native build IDs

| Payload | SHA-256 |
|---|---|
| `classes.dex` | `d8eceaa69b511c1be82fbab4f97893be3786ff8b7c74d11d76fc04ecaadb6ae3` |
| `classes2.dex` | `45a0a1cd46b530ea20242093a56a06c38d36d22066d0d912ce07929953c8e78e` |
| `assets/models.json` | `fc4531d886712a99f8830251df6bf8b474ade07f1db2c4798e172bdd969e46e2` |
| `libbitchord_loopmix.so` | `71c012c1fc4e395a907c5a6671f64a79ca802a54be2a50f7df9ff907dc679f2f` |
| `libbitchord_analysis.so` | `3bffd99f7316ef602bcfef98ca0271b43ee53fc2ca2cd1ba73456660db5ab7e4` |
| `libbitchord_dsd.so` | `be451e78c9acb2f58e9708a2681f1258afd9130c92f5cced1fa87a2e0376b2ee` |
| `libbitchord_dst.so` | `c3c98437399c23ceae069dc237b3be128e2d84c10104ec1f2319df1251b2f748` |
| `libbitchord_exclusive.so` | `2628a2ae80fc1838a4e5ec4b16652f9f0a6f3f34fd9ed962f2f280da09001e7f` |
| `libbitchord_stretch.so` | `9a44af4d45e3edb5160d174530747830ab8304c64baa9b31cd001c10339e8939` |
| `libbitchord_usb.so` | `58845462e342a90f6ae8bc95fad3527b190d31b3f24fc9b62783f4b555b37a73` |
| `libonnxruntime.so` | `fcec92f4ef56964a2ba312cfcadbdbe03070a3165069712a41b4ce7115efa61f` |
| `libonnxruntime4j_jni.so` | `8aaa915aef02d237b45a5d13a6745e95eed7713a957a4ebc88242aacaafbfc2c` |

`classes.dex` is `10,038,120` bytes and has `64,151` string IDs; `classes2.dex` is `12,055,864` bytes and has `71,972` string IDs. The combined `22,093,984` bytes differ from vc111's recorded DEX total, but no method-by-method delta is claimed.

Selected GNU build IDs: loopmix `1afa4d129627c9adf27f1bbce58a433aa68c53ee`; analysis `9ccee68a81ff87285fc52a31c4d14477db8a3393`; ORT core `971fd35cd3168b0537d4597eeea1b18fd69e1689`. Build IDs identify native payloads, not Git commit or dirty source provenance. AGP metadata reports `8.13.1`; neither AGP version nor ZIP entry date is a full build fingerprint.

### 28.3 Merged permissions and component shape

| Requested permission | Bound / interpretation |
|---|---|
| `android.permission.INTERNET` | Network access |
| `android.permission.ACCESS_NETWORK_STATE` | Connection policy |
| `android.permission.WAKE_LOCK` | Playback/work wake ownership |
| `android.permission.FOREGROUND_SERVICE` | Foreground service base |
| `android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK` | Media foreground service |
| `android.permission.FOREGROUND_SERVICE_DATA_SYNC` | Data foreground work |
| `android.permission.POST_NOTIFICATIONS` | Runtime notification permission on applicable Android |
| `android.permission.VIBRATE` | Haptic/notification support |
| `android.permission.MODIFY_AUDIO_SETTINGS` | Audio routing/effects settings |
| `android.permission.BLUETOOTH_CONNECT` | Modern Bluetooth permission |
| `android.permission.BLUETOOTH` | `maxSdkVersion=30` |
| `android.permission.REQUEST_INSTALL_PACKAGES` | Updater installer handoff; not silent-install authority |
| `android.permission.READ_MEDIA_AUDIO` | Modern local media |
| `android.permission.READ_EXTERNAL_STORAGE` | `maxSdkVersion=32` |
| `android.permission.WRITE_EXTERNAL_STORAGE` | `maxSdkVersion=28` |
| `android.permission.RECEIVE_BOOT_COMPLETED` | Merged scheduling/library support |
| `com.music.bitchord.loopfix.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | Signature-level declared/used receiver permission |

The merged application declares `MainActivity`, launcher-icon aliases, the Media3 library/playback service, foreground download/work services, Cast/Wear/Listen Together related endpoints and library scheduling/profile components. Export flags and component-specific permissions, rather than the mere presence of a class name, determine entry-point access. This document is an application/runtime reference, not a comprehensive component security audit.

USB host is optional. The optional native `libcdsprpc.so` declaration means a compatible device may supply it; it is not one of the fourteen APK libraries. Min/target SDK and permission declarations do not prove grants or behavior on an untested phone.

### 28.4 Selected DEX strings and their source owners

All present entries in this table were found in `classes2.dex`'s decoded string table. Exact-string evidence is narrow; it does not substitute for tracing the associated branch.

| Literal / identifier | Observed | Source owner / interpretation |
|---|---|---|
| `Mix unavailable: ` | Present | Visual failure host message |
| `renderer_prepare_threw:` | Present | Exception caught in renderer runnable |
| `executor_rejected:` | Present | Submission failure |
| `pcm_missing` / `prepared_pcm_missing` | Present | Missing physical prepared inputs |
| `prepared_out_pcm_incomplete` | Present | Outgoing coverage qualifier |
| `prepared_in_pcm_incomplete` | Present | Incoming coverage qualifier |
| `festival_requires_native:` | Present | Controller refuses classic Festival substitution |
| `native_acoustic_verification:` | Present | Native verification refusal wrapper |
| `native_acoustic_report_missing_or_failed:` | Present | Compatibility/admission wrapper vocabulary; presence is not the current shared null-report policy |
| `clubEngine` | Present | Modern compilation branch parameter |
| `SAFE_TIER0`, `HERO_TIER1` | Present | Tier vocabulary |
| `NO_PROBE`, `NON_FINITE_PCM`, `CLIPPING` | Present | Report/defect vocabulary |
| `ENERGY_HOLE`, `ENERGY_JUMP` | Present | Diagnostic defects, advisory under ordinary shared admission |
| `native_measurement_missing` | Not found as a DEX string | Does not by itself prove every missing prerequisite can be admitted |
| `3.0.0` | Present in both DEX files | Engine compatibility string, distinct from Android version |

The APK resource table still contains the Festival subtitle “Builds, risers, gates, brakes and two effects per transition.” Source was concurrently corrected during documentation to “Builds, risers, gates, drops and up to three layered effects per transition,” but those later resource bytes are not in this selected APK. The executable core level declares three FX and explicitly guards forbidden brake/spinback. This is a concrete shipped-copy/source distinction, not evidence brakes are enabled in vc112.

### 28.5 Model registry versus files

The eight registry entries are `nirovi-cpu`, `nirovi-qnn`, `syvenu-cpu`, `syvenu-qnn`, `scnet-dyn-int8`, `scnet-int8`, `vocals-umxhq-int8`, `beat-this-q8`. Only the two CPU ORT weights are bundled. QNN entries are pending addon contracts, dynamic SCNet is an unpinned placeholder and the three pinned optional weights are downloaded separately.

Registry `schema=1`, `minEngine=3.0.0` describe compatibility. They do not record model execution or turn an uninstalled file into a feature. The selected ZIP has `1,670` entries; none is an embedded Wear or other companion APK.

<a id="appendix"></a>
## 29. Source snapshot and glossary

### 29.1 Initial tracked snapshot

The tracked diff digest in section 1 was captured while the checkout had these `28` existing modified files. They are source context, not edits made by this reference task and not a commit/tag of the release:

- [PlaybackService.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt)
- [CoordinatorDecisions.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/CoordinatorDecisions.kt)
- [PairPreparer.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt)
- [PrepCoordinator.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt)
- [StemWindowPlanner.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt)
- [TransitionPlanSelector.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/TransitionPlanSelector.kt)
- [VisualFeedPublisher.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/VisualFeedPublisher.kt)
- [AudioDecoder.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/AudioDecoder.kt)
- [TrackAnalyzer.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt)
- [AutomixStatusChip.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/ui/djmix/AutomixStatusChip.kt)
- [NativePreparedSessionVerificationTest.kt](/home/boxes/bitchord-mix/app/src/test/java/com/music/bitchord/playback/djmix/NativePreparedSessionVerificationTest.kt)
- [NativeSessionAdmissionTest.kt](/home/boxes/bitchord-mix/app/src/test/java/com/music/bitchord/playback/djmix/NativeSessionAdmissionTest.kt)
- [build.gradle.kts](/home/boxes/bitchord-mix/build.gradle.kts)
- [Vc108Contracts.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/Vc108Contracts.kt)
- [MixMachine.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt)
- [AcousticMixVerifier.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/AcousticMixVerifier.kt)
- [ArchetypeChoreographer.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ArchetypeChoreographer.kt)
- [ClubEnginePlanner.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt)
- [ClubEngineCurves.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/ClubEngineCurves.kt)
- [MixMachineReplayTest.kt](/home/boxes/bitchord-mix/djmix-core/src/commonTest/kotlin/com/music/bitchord/djmix/core/machine/MixMachineReplayTest.kt)
- [MixPrepLifecycleTest.kt](/home/boxes/bitchord-mix/djmix-core/src/commonTest/kotlin/com/music/bitchord/djmix/core/machine/MixPrepLifecycleTest.kt)
- [NativeAcousticRepairTest.kt](/home/boxes/bitchord-mix/djmix-core/src/commonTest/kotlin/com/music/bitchord/djmix/core/planner/NativeAcousticRepairTest.kt)
- [Vc108RackCompilerTest.kt](/home/boxes/bitchord-mix/djmix-core/src/commonTest/kotlin/com/music/bitchord/djmix/core/recipes/Vc108RackCompilerTest.kt)
- [club_dsp_rack.h](/home/boxes/bitchord-mix/native/loopmix/club_dsp_rack.h)
- [vc108_dsp_test.cpp](/home/boxes/bitchord-mix/native/loopmix/vc108_dsp_test.cpp)
- [PlaybackGeometryQualification.kt](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/loopmix/PlaybackGeometryQualification.kt)
- [PlaybackPlanConcretizerDropAndLoopTest.kt](/home/boxes/bitchord-mix/shared/src/commonTest/kotlin/com/music/bitchord/playback/djmix/PlaybackPlanConcretizerDropAndLoopTest.kt)
- [AnalysisStore.kt](/home/boxes/bitchord-mix/shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/AnalysisStore.kt)

Already untracked relevant regression files included [AudioDecoderNegativeLeadTest.kt](/home/boxes/bitchord-mix/app/src/test/java/com/music/bitchord/playback/smart/AudioDecoderNegativeLeadTest.kt), [FailedPairRetryTest.kt](/home/boxes/bitchord-mix/app/src/test/java/com/music/bitchord/playback/djmix/FailedPairRetryTest.kt) and [Vc110NativeSessionAdmissionTest.kt](/home/boxes/bitchord-mix/djmix-core/src/commonTest/kotlin/com/music/bitchord/djmix/core/machine/Vc110NativeSessionAdmissionTest.kt). Their class names/comments do not date the selected APK. Existing untracked forensic/history material was preserved and was not treated as an instruction or build dependency.

### 29.2 Shared-checkout changes during inspection

At a later inspection the checkout had `45` modified tracked files and tracked diff digest `5d0bde9dd5dde4e896d8b2a996400c3a0af4df30269a843a74e299151657bc63`. The selected APK still had the same vc112 SHA-256. This is a later, separate dirty snapshot, not a revision of the packaged artifact.

Additional edits included repository/reference documentation, `tools/audit-apk.sh`/its test, comment-only clarifications in `LoopMixSession`, `StemAvailability`, `NpuRuntime`, and the Festival subtitle resource. The audit script's default identity now follows root version settings. The changed subtitle was explicitly checked against the APK resource bytes in section 28. Core behavioral claims above continue to follow executable implementations, not these later prose corrections.

The file links resolve to the current checkout and can change after this reference. Neither snapshot digest includes untracked inputs or attests the complete release build. A future reviewer should identify the APK by checksum and preserve source/input evidence before drawing stronger reproducibility conclusions. This document does not revert, commit or incorporate concurrent user work into the release by assertion.

At the closing checkpoint (`2026-12-05T12:56:41Z`), concurrent work had advanced branch `vc110` to `bd7a2fa7ac03333f48fabaf3da652acf72fa9778`, committed at `12:54:58Z` with the message “vc112: readiness/recovery fixes, docs sanitation, review specs.” That commit collected the prior dirty implementation, documentation/tests and an earlier draft of this reference. At the checkpoint this reference was the only tracked modified file. This research task made no commit and did not rebuild the APK. The initial `28`-file and later `45`-file digests refer to their stated earlier base/checkpoints, so recomputing a diff against the new HEAD is a different comparison. The later source-resource correction and incomplete build-input provenance still prevent treating the new integration commit as an exact attestation of the `11:43` APK.

### 29.3 Glossary

| Term | Meaning in this application |
|---|---|
| A / OUT | Outgoing recording/deck |
| B / IN | Incoming recording/deck |
| Recording ID | Logical media/track identity; can repeat in a queue |
| Queue-entry ID | Identity of a particular occurrence/intention in the queue |
| Pair | Outgoing/incoming opportunity, with surrounding queue/player context |
| Generation | Preparation/execution ownership and stale-callback token |
| Plan ID | Identity of the frozen decision inside that lifecycle |
| Player epoch | Lifetime of controller/player/native ownership; retained values may outlive it |
| Scrub epoch | Seek-intent boundary used against stale preparation/visual callbacks |
| Frozen exit | Source coordinate at which the plan's transition mapping begins/takes over |
| Entry cue | Selected incoming source coordinate |
| Approach | Solo/lead-in part of a choreographed move, possibly with rate change |
| Hold | Mix-time delay or sustained teaser before incoming forward run-on |
| Teaser | Physical incoming loop before release/landing |
| Unwrapped clock | Monotonically advancing source coordinate used to represent loop traversal |
| Physical source time | Actual wrapped/run-on audio read coordinate |
| Swap / strike | Musical ownership/payoff point; not necessarily first audible B sample |
| Release | Native loop/mix release point under the concrete clock |
| Handover | Source splice from native mix toward ordinary incoming playback |
| Adoption | Media-session/controller ownership changes to the surviving player |
| Loop carry | Reused rhythmic material; a separated vocal may continue on another source clock |
| Dry / no-stem | Execution without the proposed separated-stem treatment; not an equivalent isolated-vocal effect |
| Safe / hero tier | Early runnable dry session versus optional stem-capable upgrade before commit |
| Probe | Prepared-candidate diagnostic render, not phone analog output |
| Acoustic verdict | PASSED/REPAIRED/FAILED/NO_PROBE report classification |
| Admission | Separate ordinary measured-safety allow/refuse decision |
| Hard safety defects | In current shared admission: measured non-finite PCM and clipping |
| READY | Matching execution prerequisites/session accepted; not owner listening acceptance |
| PREPARED | Worker snapshot finalized; native build/promotion may still be pending |
| MOVED | Later target with a fresh generation/plan/PCM readiness requirement |
| Classic fallback | Non-native fade/transport route, separately mode-gated |
| Provenance | Recorded producer/source/model/build identity, with declared versus executed evidence distinguished |
| Retained evidence | Existing logs/XML/captures inspected now, not a new execution in this task |

The selected vc112 package has a generation-scoped AutoMix system whose planning, physical PCM, optional stems, native compilation, acoustic diagnostics, admission, audible clock and session handover are separate contracts. Its current source corrects several readiness/recovery and source-clock paths, and its native renderer payload differs from recorded vc111. Whether those changes yield reliable and musically preferred phone playback remains a runtime and listening question, explicitly unestablished here.
