# BitChord Mix vc108: complete technical walkthrough

**Source snapshot:** `31f305c0c882a5cc9e3c377144d2918398b7c4c4`, branch `vc108`.  
**APK:** `com.music.bitchord.loopfix`, versionCode `108`, versionName `1.10.1-mix+13`.  
**Documentation date:** December 3, 2026.  
**Audience:** engineers who need to understand the application from process startup through the final audio samples.

This guide explains the vc108 APK, its existing playback infrastructure, and the changes integrated for vc108. It follows one transition through every responsible layer. It also explains the contracts, signal processing, persistence, concurrency, failure paths, user interface, and verification evidence behind that transition.

Implementation statements refer to the source snapshot above. Test results refer to retained vc108 artifacts unless a section explicitly says otherwise. The documentation pass rechecked those artifacts; it did not rebuild the APK or perform a phone listening test.

**Release evidence has an important limit:** the signed APK passed its packaging audit, and the retained unit-test reports contain no failures. However, the complete 21-case golden audition reports **FAIL**. Eleven cases fail the observed native energy gate. The other ten have **INCOMPLETE_EVIDENCE**, because the dry host run cannot establish every acoustic gate. These distinctions apply throughout this guide.

## Contents

1. [Build identity and evidence vocabulary](#1-build-identity-and-evidence-vocabulary)
2. [The application as a system](#2-the-application-as-a-system)
3. [APK contents and build boundaries](#3-apk-contents-and-build-boundaries)
4. [Process startup and service ownership](#4-process-startup-and-service-ownership)
5. [From a queue item to decoded audio](#5-from-a-queue-item-to-decoded-audio)
6. [The four timelines](#6-the-four-timelines)
7. [Contracts and identity](#7-contracts-and-identity)
8. [Analysis and model execution](#8-analysis-and-model-execution)
9. [Vocal phrases and lyric protection](#9-vocal-phrases-and-lyric-protection)
10. [Beat refinement, sub-bass, and harmony](#10-beat-refinement-sub-bass-and-harmony)
11. [Song structure and musical integrity](#11-song-structure-and-musical-integrity)
12. [Recipe selection and choreography](#12-recipe-selection-and-choreography)
13. [The 86-to-126-BPM transition](#13-the-86-to-126-bpm-transition)
14. [Acoustic verification and bounded repair](#14-acoustic-verification-and-bounded-repair)
15. [Preparation lanes, prefetch, and stems](#15-preparation-lanes-prefetch-and-stems)
16. [Tier 0, Tier 1, and shadow replacement](#16-tier-0-tier-1-and-shadow-replacement)
17. [The state machine and deadline model](#17-the-state-machine-and-deadline-model)
18. [Materialization, geometry, and compilation](#18-materialization-geometry-and-compilation)
19. [JNI, native ownership, and preparation](#19-jni-native-ownership-and-preparation)
20. [The native rendering pipeline](#20-the-native-rendering-pipeline)
21. [The vc108 DSP rack in detail](#21-the-vc108-dsp-rack-in-detail)
22. [Split timelines and Graceful Release v2](#22-split-timelines-and-graceful-release-v2)
23. [Sink takeover and player handover](#23-sink-takeover-and-player-handover)
24. [Fallback safety and recovery](#24-fallback-safety-and-recovery)
25. [Memory, cancellation, and resource limits](#25-memory-cancellation-and-resource-limits)
26. [Persistence, migration, and learning](#26-persistence-migration-and-learning)
27. [Truthful status, countdown, and inspector](#27-truthful-status-countdown-and-inspector)
28. [Telemetry and diagnostic capture](#28-telemetry-and-diagnostic-capture)
29. [The host audition system](#29-the-host-audition-system)
30. [Measured vc108 results](#30-measured-vc108-results)
31. [Implemented boundaries and open work](#31-implemented-boundaries-and-open-work)
32. [Worked end-to-end execution](#32-worked-end-to-end-execution)
33. [Debugging by symptom](#33-debugging-by-symptom)
34. [Reproduction commands](#34-reproduction-commands)
35. [Source navigation map](#35-source-navigation-map)
36. [Glossary and units](#36-glossary-and-units)

## 1. Build identity and evidence vocabulary

### 1.1 Exact artifact

| Property | vc108 value |
| --- | --- |
| Canonical repository | `https://github.com/survey-sudo/bitchord-mix.git` |
| Inspected branch | `vc108` |
| Inspected commit | `31f305c0c882a5cc9e3c377144d2918398b7c4c4` |
| Root version declaration | `build.gradle.kts` |
| Production application ID | `com.music.bitchord.loopfix` |
| Kotlin/Android namespace | `com.music.bitchord` |
| Version code | `108` |
| Version name | `1.10.1-mix+13` |
| Engine contract version | `3.0.0` |
| Minimum / target / compile SDK | `26` / `36` / `36` |
| Packaged CPU ABI | `arm64-v8a` |
| Release variant | `prodRelease` |
| Release APK path | `app/build/outputs/apk/prod/release/app-prod-arm64-v8a-release.apk` |
| APK size | `51,426,712` bytes |
| APK SHA-256 | `849d5b70387dd726755ea498941e1ed2fcbc92c172d0287e35d889c52dca9686` |

The application namespace and installation package serve different purposes. Kotlin classes remain under `com.music.bitchord`. Android installs this fork under `com.music.bitchord.loopfix`. The development flavor uses `com.dev.bitchord`, allowing a separate development installation.

The engine version is another independent identity. A vc108 APK still declares AE3 contracts as `3.0.0`. Neither the SQLite schema nor every serialized payload uses the APK version number.

### 1.2 How to read claims

This guide separates five kinds of evidence:

- **Source behavior:** a branch, check, calculation, or API exists in the inspected code.
- **Retained test evidence:** an existing report records a command or test outcome for vc108.
- **Observed host audio:** the Linux native renderer emitted a WAV or acoustic probe.
- **Device evidence:** an APK actually ran on a physical Android device under recorded conditions.
- **Listening acceptance:** a person judged the audible transition.

One category does not establish the next. A compiled stem path does not prove that SCNet ran on a phone. A safe sample peak does not establish even energy. A recipe label does not identify the actual signal path.

The older `docs/knowledge/CURRENT_STATE.md` describes a November 28 vc103 snapshot. Its scoped statements remain historical evidence. This document pins its own vc108 source and artifact identities instead of silently treating that older snapshot as current.

**Source anchors:** [root build](../build.gradle.kts), [Android build](../app/build.gradle.kts), [engine identities and enums](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/EngineVersion.kt).

## 2. The application as a system

BitChord Mix is an Android music application with a persistent playback service. Its UI, library, sources, queue, downloads, output routes, and session controls surround the AutoMix subsystem. AutoMix prepares a short, deterministic audio program for a pair of tracks, then executes that program inside the playback pipeline.

The important distinction is between **control work** and **sample generation**. Control work can resolve streams, open SQLite, decode regions, run models, select recipes, and allocate buffers. Sample generation must consume prepared state quickly enough to meet the audio deadline.

```text
UI / media controls / queue changes
                  |
                  v
PlaybackService + CrossfadeController
                  |
          preparation request
                  v
TrackAnalyzer -> PairPlanner -> PairPreparer
                                  |
                        PCM + optional stems
                                  |
                    geometry + recipe compiler
                                  |
                        prepared native session
                                  |
                         state-machine arm
                                  v
ExoPlayer -> PrecisionAudioSink -> native Renderer -> DSP chain -> output
                  |
          incoming deck handover
                  v
          next ordinary playback
```

### 2.1 Module responsibilities

| Layer | Main responsibility |
| --- | --- |
| `app` | Android lifecycle, Media3 service, source adapters, platform decoding, preparation orchestration, sink integration, JNI |
| `shared` | Shared playback models, analysis helpers, geometry, choreography glue, platform-neutral status descriptions, JVM model wrappers |
| `sharedUi` | Shared Compose UI and player presentation used by the Android application |
| `djmix-core` | Serializable contracts, pure planner, recipe interpretation, acoustic checks, deterministic state machine, learning logic |
| `djmix-analysis` | JVM analysis and audition command-line tools; host-side production-plan exports |
| `native/loopmix` | C++ rendering, time mapping, prepared DSP, acoustic probe generation, host renderer |
| `native/analyzer` | Native analysis and stem DSP support |
| Android CMake/JNI layer | Packages native components into libraries callable from Kotlin |

The host command-line application is a development tool. It is not a second AutoMix engine installed in the APK. It calls shared planning and compilation code, then drives a host build of the native renderer.

### 2.2 What vc108 changes

The integrated work touches seven connected areas:

1. It separates renderer queue time, build time, and remaining arm lead.
2. It centralizes safety checks before ordinary non-native overlap fallback.
3. It enriches vocal, beat, bass, chroma, and phrase-role evidence.
4. It decouples renderer construction from the heavy analysis/stem lock.
5. It adds choreography families, tempo bridges, acoustic reports, and bounded repairs.
6. It adds a prepared native DSP rack and split vocal/backing behavior.
7. It publishes execution-aware status and a host audition scorecard with explicit evidence limits.

These changes extend an existing playback system. They do not replace Media3, the application's sources, every older choreography path, or every DSP primitive.

### 2.3 Integration provenance

The local vc108 integration includes these work groups. Commit IDs identify their integration points rather than independent release approvals.

| Integration | Commit | Main scope |
| --- | --- | --- |
| Wave 1-B | `27c6316b` | Native vc108 rack, ramp/split behavior, probe, DSP tests |
| Wave 1-A | `a949456a` | Deadline separation, live refusal reporting, non-native overlap safety |
| Wave 1-C | `297fcf89`, `a9280c1d` | Vocal/beat/structure/per-beat perception and additive database migration |
| Wave 2-A | `37211530` | Lanes, safety/enhanced preparation, prefetch, selective stem windows, provider telemetry |
| Wave 2-B | `83da57ed` | Choreography families, tempo bridges, portfolio, acoustic reports and repairs |
| Wave 3-A | `304f2548` | Execution-aware labels, countdown, inspector, alternatives |
| Wave 3-B | `3e316666` | Frozen-plan host audition and twenty-one-case acceptance suite |
| Release metadata | `31f305c0` | APK version code/name |

The technical chapters describe their integrated behavior at the final snapshot. Individual work-group claims do not supersede the measured limitations in sections 30 and 31.

## 3. APK contents and build boundaries

### 3.1 What is packaged

The audited APK contains Android resources, optimized DEX bytecode, recipe JSON assets, model metadata, two bundled analysis models, and native libraries.

The retained audit records:

- Two DEX files, totaling `21,940,748` bytes.
- Twenty-eight recipe JSON files under `assets/recipes/`.
- `assets/nirovi_int8.ort`, `7,948,784` bytes.
- `assets/syvenu.ort`, `2,349,304` bytes.
- `assets/models.json`, the model registry.
- One `libonnxruntime.so`, matching the audited CPU ORT `1.31.0` core.
- The ORT Java JNI bridge.
- Seven `libbitchord_*.so` libraries.

The seven application-native libraries are `analysis`, `dsd`, `dst`, `exclusive`, `loopmix`, `stretch`, and `usb`. Their names reflect separate native capabilities. Their presence does not mean every route uses each library during ordinary music playback.

### 3.2 Bundled models versus downloadable models

Nirovi and Syvenu are bundled. SCNet separation weights are not another bundled `.ort` asset. The pinned SCNet file is delivered separately when the relevant model path is available.

`models.json` includes installed, optional, and placeholder identities. A registry entry with a pending checksum is not equivalent to a verified executable model. QNN registry entries do not mean the APK contains a working QNN runtime.

This distinction explains how the APK can analyze beats and vocal presence offline while still lacking a usable four-stem model on a fresh installation.

### 3.3 Release optimization and signing

The release build enables R8 optimization and resource shrinking. The build also supplies keep rules for reflection and JNI-sensitive dependencies. The release configuration obtains signing details from local, ignored files.

The retained vc108 artifact passed signature verification with the fork certificate. Its v2 and v3 APK signature schemes verified. It is not debuggable.

The build configuration can produce an unsigned release when signing material is absent. Therefore, a successful `assembleProdRelease` on another machine does not by itself establish a signed, update-compatible APK.

### 3.4 Native page compatibility

The audited artifact passed both packaged-library ELF alignment checks and `zipalign -P 16`. These check different properties. ELF `PT_LOAD` alignment concerns mapped native segments. ZIP alignment concerns the APK container layout.

The vc108 build uses legacy JNI library packaging. The source comments explicitly require coordinated manifest and packaging changes before changing that policy. A documentation update does not authorize that change.

**Source anchors:** [Android build](../app/build.gradle.kts), [model registry](../app/src/main/assets/models.json), [APK audit](../tools/audit-apk.sh).

## 4. Process startup and service ownership

### 4.1 Application startup

`BitChordApplication.onCreate()` establishes process-wide facilities before playback begins. Relevant steps include:

1. Install crash reporting and the AutoMix crash-loop guard.
2. Install Android stream and player-platform hooks.
3. Restore authentication and the selected account/profile.
4. Initialize settings.
5. Create `DjmixServices`.
6. Hydrate its persistent state asynchronously.
7. Install model delivery and verification support.
8. Initialize audio cache, download records, listening statistics, and other application services.

Authentication precedes stream resolution. The selected cookie and profile affect which account serves playback requests. The application also coordinates encrypted-store initialization to avoid first-launch key creation races.

The release application suppresses several logging routes. Release log silence is therefore not proof that a model, recipe, or fallback path did not run.

### 4.2 `DjmixServices`: one process owner

`DjmixServices` owns persistent and retained AutoMix state across player/controller epochs. Its responsibilities include the analysis store, taste model, flags, telemetry writer, diagnostics bundler, rating identities, and retained transition context.

SQLite hydration runs on its worker. Startup does not wait for database opening. Its hydration state distinguishes `NotStarted`, `Loading`, `Ready`, and a completed `Failed` baseline.

The service uses a bounded command channel. Commands serialize persistence operations and retain operations on the worker. Taste-model mutation uses a shared monitor, but the code forbids executor calls and I/O while holding that monitor.

A retained context contains detached values: plan, recipe, script, geometry, analyses, hashes, events, capture metadata, and execution identity. It deliberately excludes reusable native handles. A player rebuild can preserve diagnostics without pretending the previous renderer remains live.

### 4.3 Playback-service startup

`PlaybackService` creates the stream/data-source chain, two ExoPlayers, output routing, queue restoration, listeners, and AutoMix controller. It then exposes playback through a `MediaLibrarySession`.

The two players are the active player and spare player. The active player owns ordinary session behavior. The spare prepares the incoming track. Both use the same audio session ID so session-attached effects do not change merely because deck ownership changes.

The service publishes a main-thread position snapshot. Preparation workers read that snapshot instead of calling ExoPlayer's thread-confined position API directly.

### 4.4 Stable media-session identity

`StableSessionPlayer` gives the media session a stable facade. At handover, the facade switches delegates. System controls continue targeting the current player rather than an outgoing wrapper.

`adoptPlayer()` moves listeners, active/spare references, format reporting, session ownership, history updates, queue consumption, and autoplay refill. The incoming player already started its first item, so normal old-player callbacks cannot perform all this bookkeeping automatically.

**Source anchors:** [application startup](../app/src/main/java/com/music/bitchord/BitChordApplication.kt), [process owner](../app/src/main/java/com/music/bitchord/playback/djmix/DjmixServices.kt), [playback service](../app/src/main/java/com/music/bitchord/playback/PlaybackService.kt).

## 5. From a queue item to decoded audio

### 5.1 A track ID is not an audio file identity

The queue represents songs and playback URIs. A URI may identify a local file, cached recording, YouTube watch item, source-backed item, or other supported source.

One musical track can resolve to different encodings or recordings. Analysis, cached PCM, and stems must remain associated with the actual copy they describe. Otherwise, correct timestamps for one rendition can become incorrect timestamps for another.

`TrackAnalysisV3` carries `trackId`, `contentHash`, model versions, duration, and analysis completeness. The audition CLI checks its WAV against the analysis PCM identity. The live application also tracks analysis source and rendition provenance.

### 5.2 Source resolution

`SourceResolver` applies quality and source-order policy centrally. Its playback request derives from the current connection's quality ceiling. Downloads use their own persistent-file quality policy.

Source-backed rows retain source identity. A permitted lossless upgrade can query a higher-priority source. Explicit addon-row selections preserve stricter recording/mix intent. The source resolver also constrains fallback so a deliberate addon selection does not silently become an unrelated YouTube upload.

This matters to AutoMix because measuring another upload can invalidate the planned cue, musical end, or beat phase. The planner cannot repair a recording-identity mismatch with a better crossfade envelope.

### 5.3 The playback data-source chain

The service wraps network loading, stream resolution, caching, and supported local/network schemes. `ResolvingDataSource` converts application URIs into openable streams. `ChunkedDataSource` bounds relevant network reads. `AudioCache` records which rendition actually supplied bytes.

`DefaultMediaSourceFactory` uses the application's extractor stack. That stack also includes DSD extractors, which expose supported DSD content as float PCM to the playback pipeline.

### 5.4 Two different decodes

Ordinary playback continuously decodes the current media stream through Media3. AutoMix preparation separately decodes bounded regions into `LoopRegion` buffers.

The region decode is necessary because native mixing needs deterministic random access for preroll, looping, time stretching, and overlap. It cannot wait for a network read in the audio callback.

Preparation can reuse a region when the requested interval fits an existing decoded interval. It still checks sample rate, pair identity, and full geometry coverage. A large array is insufficient when it starts at the wrong source position.

### 5.5 Route boundaries

The application supports normal processed output and separate precision/direct-output capabilities. AutoMix changes samples through gains, timing, filters, and effects. Such a transition is not a bit-identical reproduction of either input file.

The presence of USB, exclusive-output, or bit-perfect code in the APK does not prove that the vc108 host audition exercised those routes. The host suite operates on its own native renderer and files.

**Source anchors:** [source resolver](../app/src/main/java/com/music/bitchord/data/sources/SourceResolver.kt), [playback data chain](../app/src/main/java/com/music/bitchord/playback/PlaybackService.kt), [audio cache](../app/src/main/java/com/music/bitchord/playback/AudioCache.kt), [region preparation](../app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt).

## 6. The four timelines

Many difficult AutoMix failures are timeline errors. Four clocks must remain distinct.

| Timeline | Typical unit | Meaning |
| --- | --- | --- |
| Source track time | milliseconds or seconds | Position in the original outgoing or incoming recording |
| Mix time | frames or seconds | Position inside the prepared transition program |
| Output presentation time | microseconds | Timestamp presented through the audio sink |
| Monotonic elapsed time | milliseconds or nanoseconds | Worker deadlines and resource timing independent of the playhead |

### 6.1 Frame versus sample

A stereo **frame** contains one left sample and one right sample. An interleaved stereo buffer with `N` frames contains `2N` scalar samples. At sample rate `Fs`, time in seconds converts to frames as `round(time × Fs)`.

The renderer's frame arguments use mix-domain frames. Region offsets use decoded-source frames. Confusing them produces incorrect cue positions even when both values are integers.

### 6.2 Mix zero and preroll

Mix frame zero is a transition anchor, not necessarily the first native render call. Negative frames support preroll. The sink can warm the native renderer before takeover and splice from the original song into the prepared deck.

Preroll prepares stretching and filter state. It cannot substitute for a missing positive-time musical approach. A 12-second approach tempo change must occupy real audible mix time when the plan requires it.

### 6.3 Frozen exit and entry

`frozenExitMs` anchors the outgoing track to the transition. `frozenEntryMs` anchors the incoming source cue. `swapDownbeatMs` identifies the planned transfer landmark in the outgoing anchor domain.

`overlapDurationMs` can include an outgoing-only approach. It therefore does not always equal the duration during which both decks are audible. vc108's 86-to-126 bridge is an important example.

### 6.4 Knot curves

Deck knot arrays map mix frames to positions within a decoded region. They define how source audio advances as the mix clock advances.

For constant playback rate `r`, source advancement is `r × elapsed mix time`. During a varying-rate ramp, advancement is the integral of rate. Matching only the final rate does not guarantee the correct final source position.

Geometry also specifies loops, release points, stop times, run-on behavior, preroll, and handover coordinates. The recipe compiler must preserve that geometry.

### 6.5 Deadline clocks

A paused or stalled playhead must not let preparation live forever. Conversely, a falling remaining lead must not shorten an already admitted renderer queue budget.

vc108 therefore tracks queue admission time, actual build start, and remaining arm lead independently. Section 17 derives the checks and explains the old half-window failure.

**Source anchors:** [render geometry contracts](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/RenderGeometryV1.kt), [geometry builder](../shared/src/commonMain/kotlin/com/music/bitchord/playback/djmix/CanonicalGeometryBuilder.kt), [machine configuration](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachineConfig.kt).

## 7. Contracts and identity

### 7.1 The main representations

| Representation | Contains | Does not establish |
| --- | --- | --- |
| `TrackAnalysis` | Shared playback analysis and legacy-compatible evidence | A prepared renderer |
| `TrackAnalysisV3` | Core analysis schema, identity, beats, structure, loudness, perception additions | That every optional feature exists |
| `PlannerRequest` | Pair, level, position, exclusions, history, optional context/provider | That supplied evidence came from native PCM |
| `TransitionPlanV1` | Frozen placement, recipe, geometry category, requirements, choreography, acoustic report | That required stems are already decoded |
| `RecipeV2` | Declarative steps, requirements, variants, effect configuration | The exact final frame geometry |
| `RenderGeometryV1` | Concrete per-deck frame mapping and handover geometry | Sample content identity by itself |
| `TransitionScriptV1` | Compiled deck setup, automation, effects, optional native rack | That Android armed this script |
| `PreparedPair` | Current preparation state, decoded regions, stems, scripts, sessions, timings | That its session has been consumed |
| `LoopMixSession` | Prepared native execution plus ownership and handover state | A reusable handle after retirement |

The system retains older representations because the playback and choreography infrastructure predates the core contracts. Adapters connect them. A field named `plan` can therefore refer to different types in different classes.

### 7.2 Generation

A generation identifies one preparation attempt. Queue changes, re-plans, and other invalidations can advance it. Asynchronous completions must match the current generation before publishing or driving playback.

Without this check, a slow stem job for the previous pair could arm against the current queue. The PCM might be valid in isolation while belonging to the wrong transition.

### 7.3 Plan identity

`planId` distinguishes a frozen plan within a generation. A generation match alone is insufficient when the same preparation epoch can refine or replace a plan.

`PreparedSessionManager` checks plan identity during script and renderer preparation. Its consume path checks outgoing ID, incoming ID, generation, variant, and prepared ownership.

### 7.4 Player epoch

The player epoch identifies a player/controller lifetime. A retained diagnostic context can outlive it. Native ownership cannot.

`RetainedMixContext` validates that its plan, recipe, script, analyses, and track IDs agree. Its detach operation copies collections and serialized values on the control/worker side. This prevents later mutation from rewriting the historical record.

### 7.5 Outcome types

`MixOutcome` distinguishes a usable result, a policy/availability refusal, and a failure. These are operationally different.

A refusal can be expected: insufficient PCM, unavailable stems, impossible geometry, forbidden effects, or no eligible boundary. Treating every refusal as an exception obscures the reason and can strand preparation.

**Source anchors:** [contract directory](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts), [planner input](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PlannerInput.kt), [prepared-pair owner](../app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt), [retained contexts](../app/src/main/java/com/music/bitchord/playback/djmix/DjmixServices.kt).

## 8. Analysis and model execution

### 8.1 Completeness levels

Core analysis distinguishes `NONE`, `HEAD_TAIL`, and `FULL`. Head/tail evidence can support early planning. A full pass provides broader structure and perception evidence.

`TrackAnalyzer` restores cached analysis, emits updates, requests head data, coordinates whole-track work, and can request next-track lookahead. It also observes party and thermal state.

Perception enrichment is an addition to a usable full analysis. It does not gate all analysis success. If enrichment fails, the code retains the baseline rather than discarding otherwise usable analysis.

### 8.2 Nirovi beat analysis

The primary tracker uses `nirovi_int8.ort`. Its shared frontend operates on mono audio at `22,050 Hz`, with FFT size `1024`, hop `441`, and `128` mel bands. The hop gives `50` analysis frames per second.

The model accepts `input_spectrogram` shaped `[1, 1500, 128]`. It emits beat and downbeat logits shaped `[1, 1500]`. A model frame is therefore not an audio frame.

`BeatTracker` runs chunks, handles borders, interprets output-domain metadata, and derives beat/downbeat positions. The primary tracker also has a verified optional Beat This fallback path.

### 8.3 Syvenu vocal presence

Syvenu shares the mel frontend. Its output describes frame-level vocal presence at `50 fps`. It does not directly return separated vocals.

`VocalPresence` can share a spectrogram with beat analysis. Its chunk handling differs from the beat model's border policy. The existing wrapper documents `1500`-frame chunks and `250`-frame inner borders.

The resulting curve feeds vocal activity, phrase protection, and structure features. vc108 further calibrates the curve against measured signal energy.

### 8.4 Optional structure model

`TrackAnalyzer` lazily creates an `OrtStructureModel` adapter. `TrackStructureAnalyzer` consults it only when the model is available. The deterministic feature-based path remains usable without it.

The existence of this adapter does not prove that a structure model was installed in the audited APK's runtime environment.

### 8.5 Execution-provider policy

`NpuSession` resolves a model execution plan before opening an ORT session. It records requested threads, effective threads, and provider description.

The verified bundled beat/vocal models use the CPU policy with two intra-op threads. Stem-engine requests use a separate thread calculation, bounded to two through four requested threads. The resolved plan remains the authority for what ORT receives.

The default model registry pins verified bundled analysis to `cpu-ort`. NNAPI remains opt-in for the relevant eligibility path. QNN is dormant: the production APK does not supply the required vendor runtime, and the guarded QNN entry point throws.

vc108 also adds GPU-probe verification and a process-lived blacklist. A provider must produce finite output, meet the comparison tolerance, and beat CPU timing to pass that helper. This is a verification seam, not evidence of an integrated GPU execution path in ordinary vc108 playback.

### 8.6 Analysis ownership and cancellation

Model opening and inference belong on workers. Whole-track analysis and stem work still share a heavy-memory permit. The renderer-build lane has a separate permit.

Party mode and severe heat suppress relevant heavy analysis. The code can yield to playback and abort bounded decode work. These controls protect audio continuity; they do not create missing analysis evidence.

**Source anchors:** [TrackAnalyzer](../app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt), [BeatTracker](../shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/BeatTracker.kt), [VocalPresence](../shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/VocalPresence.kt), [NpuSession](../shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/NpuSession.kt), [model registry](../app/src/main/assets/models.json).

## 9. Vocal phrases and lyric protection

### 9.1 The problem being addressed

A vocal-presence model can assign a nonzero baseline to instrumental or silent material. If the planner treats that baseline as a singer, it can block good exits or overestimate dual vocals.

The opposite error is more audible: a high-confidence transition can still cut through a sung line. The implementation combines model presence, energy, optional lyrics, and optional stem evidence.

### 9.2 Energy-gated calibration

`VocalPhraseTracker.calibrateVocalPresence()` first gathers presence values from active music frames. It uses frames whose mid-band RMS exceeds `-42 dBFS`.

It computes a tenth-percentile baseline, clamps that baseline to `[0, 0.95]`, then maps each finite raw value `p` as:

```text
calibrated = clamp((p - baseline) / (1 - baseline), 0, 1)
```

Frames at or below `-48 dBFS` become zero. Frames without matching energy evidence also become zero. Nonfinite model values become zero before normalization.

This is a relative per-track calibration. It is not speech recognition and does not identify words or singers.

### 9.3 Stem vocal-to-mix ratio

`computeStemVmrEnvelope()` accepts a vocal stem and its corresponding mixture. It computes frame RMS values and a vocal-to-mix ratio:

```text
vmrDb = 20 × log10(vocalRms / (mixRms + 0.0001))
activation = 1 / (1 + exp(-0.35 × (vmrDb + 14)))
```

Vocal RMS below `0.005` produces zero activation and a low ratio sentinel. This suppresses tiny residual leakage.

The helper supplies an evidence format. A helper's presence alone does not prove that every prepared pair replaced Syvenu evidence with a fresh VMR envelope. That requires an actual caller and matching separated audio.

### 9.4 LRC spans

The parser supports multiple timestamps per line and an offset tag. It turns timestamped text into half-open lyric intervals. A line ends at the next timestamp, or at the known track duration for the final line.

Empty timestamped lines do not become sung spans. Metadata without timestamps is ignored. This parser derives temporal spans; it does not perform forced alignment against the recording.

`TrackAnalyzer.lyricPhraseSpansSource` is nullable. The inspected application has that extension point, but no assignment was found in the production source scan. Existing controller lyric spans can still travel through planner requests separately.

### 9.5 Resolving a safe phrase finish

`resolveVocalPhraseFinishMs()` considers the proposed exit. It blocks that exit if it lies in a lyric interval or in sustained vocal presence.

The default presence threshold is `0.5`. Sustained activity uses a `250 ms` condition. The search for an ending requires presence to remain below the threshold for more than `250 ms`.

When both a lyric ending and an acoustic ending exist, the current function chooses the earlier available ending. It then adds a `350 ms` breath tail.

It looks for a later clean boundary within four bars of that finish. If no boundary grid was supplied, it derives bar boundaries. It returns advice to retain placement, shift the boundary, or use Graceful Release v2.

The current executable search moves forward from the resolved finish. A comment describing a symmetric search does not change that behavior.

### 9.6 What this protection cannot prove

Lyric timestamps can be coarse or refer to another recording. A presence curve can confuse lead vocals with backing vocals. A stem can contain leakage.

The protection is therefore evidence-driven and bounded. It does not certify a semantically complete sentence or artist-intended phrasing.

**Source anchors:** [vocal tracker](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/analysis/VocalPhraseTracker.kt), [perception enrichment and optional lyric source](../app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt), [acoustic phrase consumer](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/AcousticMixVerifier.kt).

## 10. Beat refinement, sub-bass, and harmony

### 10.1 Kick micro-snap

`BeatGridSnap` refines existing beat positions against local low-frequency onset evidence. Its search window is `±25 ms`. It uses a `150 Hz` kick-band cutoff and a fine envelope.

The method corrects small local placement errors. It cannot repair an entirely wrong tempo, a wrong bar phase, or a different recording. The bounded window prevents a beat from jumping to a neighboring beat.

The tracker snaps beat and downbeat arrays separately. Source-order and validity checks remain important when consuming the result.

### 10.2 Optional beat verifier

The verifier interface exposes availability, identity, and a verification request/result. The default optional filename is `beat_this_small0.onnx`.

`shouldConsultVerifier()` uses weak-grid or tempo-ambiguity conditions. The confidence gate is `0.85`. `TrackAnalyzer` can call a supplied verifier and log its result.

In the inspected path, the consultation function does not apply a replacement beat array to the returned analysis. It records the consultation. Do not describe it as automatic neural correction of every weak grid.

This optional hook also differs from the existing pinned `beat_this_final0_q8.onnx` fallback registry entry. They are not interchangeable filenames or proof of the same installed model.

### 10.3 Per-beat sub-bass

`PerBeatFeatures` measures low-frequency RMS below `120 Hz` over beat windows. It stores dB values in `perBeatSubBassRmsDb`.

The planner uses these values to assess bass comparability. The native acoustic probe separately filters each rendered deck's dry tap. Neither automatically supplies the phase-sensitive sub-bass level of the final summed master.

### 10.4 Chroma

The feature extractor summarizes pitched energy into twelve pitch-class bins. Its configured chroma range is `60–2200 Hz`, with a `4096`-sample analysis frame. Band-energy analysis uses a separate `2048`-sample frame.

Chroma discards octave placement. It can show pitch-class compatibility while missing voicing, arrangement, transients, and instrument-specific beating.

### 10.5 Roughness

`computeWindowHarmonicConsonance()` compares normalized chroma through a Plomp-Levelt-style roughness calculation. Cross-pitch-class contributions depend on both chroma weights.

The acoustic verifier can compare local outgoing and incoming chroma after applying planned semitone shifts. A roughness result is a modeled harmonic feature, not a direct measurement of listener discomfort.

### 10.6 Pitch search

For an eligible approach ramp, the choreographer evaluates outgoing shifts `-1`, `+1`, `-2`, and `+2` semitones. It selects a shift only when the modeled average roughness improves by more than `0.15`.

The core plan stores pitch separately from playback rate. The native setup configures pitch/formant behavior through the stretch processor. Pitch-corrected output quality still requires audio evidence.

**Source anchors:** [beat snapping](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/analysis/BeatGridSnap.kt), [per-beat features](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/analysis/PerBeatFeatures.kt), [pitch selection](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ArchetypeChoreographer.kt).

## 11. Song structure and musical integrity

### 11.1 Analysis pipeline

`TrackStructureAnalyzer` groups audio into bars, extracts bar features, builds a self-similarity matrix, computes novelty, selects boundaries, and assigns phrase roles.

A self-similarity matrix compares each bar with other bars. Repeating sections create repeated patterns. Novelty highlights local structural changes. The implementation uses multiple musical scales rather than treating every transient as a section boundary.

The optional neural structure adapter can refine eligible labels. Silence and a detected fading outro retain special treatment.

### 11.2 The ten roles

| Role | Intended operational meaning |
| --- | --- |
| `INTRO_SPARSE` | Quiet or sparse opening without strong vocals |
| `INTRO_PERCUSSIVE` | Opening or low-vocal region with rhythmic content |
| `VERSE_VOCAL` | Vocal section without the stronger chorus evidence |
| `CHORUS_VOCAL` | Energetic or repeated vocal section |
| `BUILDUP_RISING` | Multi-bar rising energy |
| `DROP_PEAK` | High-energy section |
| `BREAKDOWN_BEATLESS` | Low-onset section |
| `OUTRO_GROOVE` | Late rhythmic continuation |
| `OUTRO_FADING` | Late, consistently declining energy |
| `DEAD_SILENCE` | Very low measured energy |

These are classifier outputs. An `INTRO_PERCUSSIVE` label in an interior span does not prove that the file contains another literal introduction.

### 11.3 Important thresholds

The classifier uses `-60 dBFS` for silence and a vocal gate of `0.35`. High energy is relative to the track's ninetieth-percentile RMS.

A rising buildup requires at least four bars and an energy slope of at least `1.2 dB` per bar. A fading outro requires at least four bars, more than `6 dB` cumulative decline, and no rise greater than `0.5 dB` between adjacent bars.

The final `30%` of bars forms the late-track region for relevant rules. These numerical rules can misclassify unusual arrangements. They are deterministic heuristics, not universal musical definitions.

### 11.4 Exit floor

The integrity floor combines two protections:

```text
percentageFloor = 65% of track duration, unless explicitly overridden
finalPeakEnd = latest end of a CHORUS_VOCAL or DROP_PEAK span
minSafeExitMs = max(percentageFloor, finalPeakEnd)
```

The result is bounded to the track duration. An explicit earned-swap override can relax the percentage floor. It does not remove final peak/chorus protection in this function.

The planner and choreography layer consume `minSafeExitMs`. The field is not just a display hint. However, absent enrichment leaves its default value at zero.

### 11.5 Incoming cue protection

The cue recommender preserves the first musical span and normal intros. It considers skipping a long intro only after `24 seconds` and only under additional conditions.

The tested conditions include low vocals, bass dominance of at least `4 dB`, and repetitive self-similarity of at least `0.75`. The maximum intro vocal feature must remain below `0.1`.

This aims to distinguish a bare DJ loop from a melodic or sung introduction. It cannot infer every artistic intent from those features.

### 11.6 Persistence of new evidence

The new phrase roles, lyric spans, bass, chroma, and integrity fields pass through `TrackAnalysisV3Mapper`. Old payloads retain default values when those fields are missing.

The SQLite migration adds a perception-version column. The serialized analysis schema remains a separate concept. Updating a database version alone does not fill new musical evidence for every old row.

**Source anchors:** [structure analyzer](../shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/structure/TrackStructureAnalyzer.kt), [perception contracts](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/PerceptionContracts.kt), [analysis mapper](../shared/src/commonMain/kotlin/com/music/bitchord/playback/djmix/store/TrackAnalysisV3Mapper.kt).

## 12. Recipe selection and choreography

### 12.1 Selection considers placement

`PairPlanner.rank()` does not choose a recipe in isolation and then find one position. It iterates eligible recipes, generates recipe-specific placement candidates, evaluates them, and scores accepted recipe/placement combinations.

The ranking process considers analysis usability, audible span, grid confidence, tempo compatibility, harmony, genre, vocal overlap, boundaries, recent moves, and recipe requirements. It records refusal reasons when no candidate survives.

For each recipe, it retains clean and broader candidates. It also distinguishes earned-payoff exits from later alternatives. An early earned-payoff candidate must beat its same-recipe late alternative by the configured margin, `0.30`.

This prevents a small score advantage from automatically justifying a much earlier exit.

### 12.2 Intensity policy

| Core level | FX depth | Maximum FX | Maximum entry skip | Show bias | Ordinary stretch cap |
| --- | ---: | ---: | ---: | ---: | ---: |
| `SUBTLE` | `0.60` | 1 | 0 s | `-0.10` | 4% |
| `CLUB` | `0.85` | 2 | 32 s | `0.00` | 9% |
| `FESTIVAL` | `1.00` | 3 | 64 s | `+0.10` | 12% |

These values come from core `DjLevel`. A separate tempo-bridge rule allows Festival approach-ramp consideration up to `18%`. That exception does not change every recipe's ordinary stretch limit.

Festival ranking prefers an eligible non-Subtle candidate when one exists. The choreography portfolio adds creative-versus-simple handling and recent-technique penalties. This is not a guarantee that every pair always produces a dramatic move.

The source preserves special handling for organic music. An outgoing ballad is excluded from beat matching only when its tempo gap exceeds `6%` in the relevant eligibility calculation. A close acoustic pair is not globally barred from a natural blend.

### 12.3 Forbidden effects

`ForbiddenFxGuard` rejects brake, tape-stop, and spinback families. This check occurs even if a catalog override attempts to enable them.

Old recipe files, names, or historical rationing rules cannot override this guard. The planner, compiler, and execution validation remain the relevant control boundaries.

### 12.4 Recipes versus archetypes

A recipe is a concrete declarative program. An archetype is a broader musical technique/family attached to a plan. Several recipes map to one technique, and one recipe can support a synthesized bridge.

vc108 defines seven families:

| Family | Techniques represented in the contracts | Principal behavior |
| --- | --- | --- |
| `VELVET_ORGANIC_FLOW` | `VELVET_BLEND` | Restrained overlapping blend |
| `GROOVE_ISOLATOR_SCULPTING` | `LR4_BASS_SWAP`, `GROOVE_TRADE`, `BASS_TRADE`, `SPLIT_MID_SWEEP` | Groove and frequency ownership changes |
| `VOCAL_STEM_MASTERY` | `ACAPELLA_RIDE`, `INSTRUMENTAL_BED`, `VOCAL_RELAY`, `GRACEFUL_RELEASE_V2` | Vocal/backing independence when supported |
| `SUSTAINED_LOOP_TENSION` | `SPLIT_TIMELINE_LOOP_CARRY`, `LOOP_TEASE`, `FILTERED_LOOP_EXTEND` | Loop-based continuation or tension |
| `FESTIVAL_PEAK_DROP` | `DOUBLE_DROP`, `TENSION_SWAP`, `HARMONIC_RISER`, `STEM_SHUFFLE` | Stronger arrival and peak programming |
| `TEMPO_BRIDGE` | `APPROACH_TEMPO_RAMP`, `POLYRHYTHMIC_ECHO_LOCK`, `HALF_DOUBLE_TIME_LOCK`, `DUB_ECHO_FREEZE` | Bridges incompatible direct tempos |
| `CLEAN_PHRASE_HANDOVER` | `BREATH_CROSSFADE` | Short musical release/handover |

The contracts enumerate techniques. They do not imply twenty independent new DSP implementations. Several techniques retain existing recipe automation and renderer primitives.

### 12.5 Existing recipe mapping

Examples from `recipeTechniques` include:

- `S2` → bass swap; `S3` → split-mid sweep; `S4` → dub-echo/freeze.
- `C3` → acapella ride; `C4` → instrumental bed; `C5` → filtered loop extension.
- `F3` → stem shuffle; `F4` → vocal relay; `F8` → double drop.
- `F12` → bass trade; `F_LOOP_CARRY` → split-timeline loop carry.

Unmapped recipes default to the velvet technique during decoration. Synthesized tempo bridges prefer `S4` in Subtle and `C2` in Club/Festival, with fallback to the available bridge recipe.

The compiler can change the executed technique for a no-stem variant. The golden scorecard therefore records planned and executed techniques separately.

### 12.6 When choreography activates

`PairPlanner.plan()` retains the older rank-only path when `ArchetypeChoreographer.isEnabled()` is false. The newer path activates when the request has relevant perception/context, an acoustic provider, or a recognized triplet-tempo relationship.

`planPortfolio()` directly enters portfolio construction after gathering ranked candidates. It clamps the requested portfolio size to zero through three.

This distinction matters when debugging two callers with apparently identical BPM values. Their evidence and entry point can select different planning paths.

### 12.7 Portfolio construction

The choreographer combines decorated ranked plans, synthesized bridge plans, and a short clean floor candidate. It orders them according to bridge need and intensity.

It can penalize repeated Festival techniques. Optional upcoming-track summaries can reduce peak-drop preference before a quieter set segment. The production call sites inspected for this guide do not populate `upcomingTracks`; that set-arc input remains an available core seam.

Each candidate undergoes acoustic verification and bounded repair. Candidates whose report does not pass are discarded. Core distinctness uses technique and exit/entry coordinates. The presentation layer separately groups by recipe-plus-technique for user alternatives.

The result is **up to** three candidates. It can contain one, two, three, or no acceptable candidates.

### 12.8 Bass-ownership decision

`shouldSwapBass()` samples overlap positions. It requires both estimated bass levels above `-55 dBFS` and within `12 dB` at the swap. Comparable bass must also appear in at least half the sampled overlap positions.

This avoids cutting a sole meaningful bass line simply because a recipe can swap bass. The acoustic G3 test later uses its own stricter comparability and summed-level conditions.

The native implementation currently applies compiled `LOW_DB` automation through the existing low-shelf path. Section 21 explains the difference between that path and the separate LR4 rack.

**Source anchors:** [pair planner](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PairPlanner.kt), [choreographer](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ArchetypeChoreographer.kt), [vc108 contracts](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/Vc108Contracts.kt), [forbidden effects](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/ForbiddenFxGuard.kt), [recipe assets](../app/src/main/assets/recipes).

## 13. The 86-to-126-BPM transition

### 13.1 Why a direct tempo match is unsuitable

For outgoing `86 BPM` and incoming `126 BPM`, the direct ratio is:

```text
126 / 86 = 1.465116...
```

A direct match would accelerate the outgoing track by about `46.51%`. That exceeds the ordinary level caps. A classic unity-rate overlap would instead play substantially different beat grids together.

The vc108 bridge looks for a useful metrical relationship before choosing a wash-only handover.

### 13.2 Triplet relationship

For an incoming tempo above the outgoing tempo, `tripletRate()` divides the direct ratio by `1.5`:

```text
tripletRate = (126 / 86) / 1.5
            = 126 / 129
            = 0.976744...

effective outgoing tempo = 86 × 0.976744... = 84 BPM
incoming / effective outgoing = 126 / 84 = 3 / 2
```

The outgoing tempo changes by approximately `-2.326%`. The triplet detector accepts ratios within `4.5%` of unity. The chosen level's stretch cap supplies an additional eligibility condition.

Subtle does not generate the polyrhythmic candidate. Club and Festival also require sufficient grid confidence. All valid-tempo pairs can still receive a dub-echo/freeze candidate.

### 13.3 Audible geometry

The polyrhythmic candidate declares:

- `12.0` seconds of outgoing approach.
- An outgoing rate ending at `126 / 129`.
- Incoming audio held during that approach.
- A `300 ms` synthesized handover overlap after the approach.
- `0.75` beat echo taps.
- Harmonic wash enabled.
- Beat-matched metrical relationship enabled.

The nominal transition duration is therefore `12.3 seconds`, although the direct simultaneous fade occupies only the final short interval.

```text
mix time     0 s                         12 s     12.3 s
             |---------------------------|---------|
Song A       solo audible approach/ramp  | release |
Song B       held / inaudible            | arrives |
rate A       1.000 ----------------> 0.976744...
```

The incoming hold and outgoing ramp must agree with the frozen knot geometry. `buildVc108Rack()` refuses a ramp when the hold, ramp-end frame, and outgoing knot do not agree.

### 13.4 Smooth rate and integrated position

For normalized progress `u = t / T`, the S-curve rate uses `3u² - 2u³`. Let the final rate be `r`:

```text
rate(t) = 1 + (r - 1) × (3u² - 2u³)
advance(t) = t + (r - 1) × T × (u³ - 0.5u⁴)
```

At the end, advancement becomes `T × (1 + r) / 2`. The planner uses the same endpoint relationship for source lead.

For this example, twelve mix seconds consume about `11.8605` outgoing source seconds. The landing calculation must reserve that source distance before the chosen downbeat.

### 13.5 Echo and key handling

The echo ratio supplies a rhythmic bridge while the wash reduces incompatible harmonic material. The owner fixture uses E major to C-sharp major. That label does not by itself prove a smooth harmonic blend.

The native rack configures the wash, echo, hall behavior, and final limiter. The planner's metrical relationship does not mean the two kick grids coincide at every beat. It means the selected relationship has periodic coincidences.

### 13.6 What the measured fixture actually showed

The retained host suite selected `S4 / DUB_ECHO_FREEZE` in Subtle. It selected `C2 / POLYRHYTHMIC_ECHO_LOCK` in Club and Festival.

All three emitted finite, peak-safe WAVs without classic fallback under the suite's definition. Club and Festival still failed G4: approximately `5.73 LU` dip and `5.33 LU` spike. The successful bridge-selection assertion therefore does not certify an even-energy audible result.

**Source anchors:** [tempo bridge planner](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/TempoBridgePlanner.kt), [synthesized placement](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ArchetypeChoreographer.kt), [ramp compilation](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/RecipeInterpreter.kt), [native rate integration](../native/loopmix/loop_mix_renderer.cpp).

## 14. Acoustic verification and bounded repair

### 14.1 A report has more than a Boolean

`AcousticVerificationReport` contains gate values, metrics, source, unavailable evidence, repair actions, repair count, and verdict. `passed` is derived from verdict `PASSED` or `REPAIRED`.

The source enum distinguishes `ENVELOPE_SIMULATION`, `NATIVE_PCM`, and `CUSTOM`. This field is essential. Identical gate names can represent very different observations.

### 14.2 Default provider

The default provider is `request.acousticProbeProvider ?: EnvelopeAcousticProbeProvider`. The production request construction inspected for this guide does not supply a native provider.

The default simulation uses integrated levels, equal-power fades, vocal evidence, per-beat bass, chroma, and planned compensation. It generates nominal `100 ms` windows from one second before the transition through one second after it.

Its sample rate is `1000`, making its frame coordinates millisecond-like. These are simulated windows, not captured PCM samples.

The simulation models a bass swap and harmonic wash. It cannot reproduce every phase interaction, transient, filter response, effect return, stretch artifact, or actual recorded fade.

### 14.3 Native probe ABI

The packed Kotlin/JNI probe uses a stride of twelve doubles:

| Offset | Value |
| ---: | --- |
| 0 | Window start frame |
| 1 | Window frame count |
| 2–3 | Outgoing/incoming dry RMS |
| 4–5 | Outgoing/incoming vocal RMS |
| 6–7 | Outgoing/incoming sub-bass RMS |
| 8–9 | Outgoing/incoming kick-onset peak |
| 10 | Summed K-weighted loudness value |
| 11 | True-peak value in dBTP |

The contract has optional fields for summed sub-bass RMS, kick lag, and harmonic roughness. The packed native decoder does not fill those optional fields. A pair of onset magnitudes is not an onset-time difference.

### 14.4 Gate definitions

| Gate | Current core test | Evidence caveat |
| --- | --- | --- |
| G1 phrase | A planned hard vocal cut/mute must avoid a blocked phrase, unless outgoing vocal near the cut is at or below `-20 dBFS` | Requires meaningful phrase/vocal evidence |
| G2 dual vocal | Both vocal RMS values cannot remain above `-22 dBFS` for more than `450 ms` | Dry audio cannot isolate each singer |
| G3 sub-bass | Comparable dual bass cannot violate the summed reference range for more than one incoming beat | Packed native ABI lacks summed sub-bass |
| G4 energy | Rolling energy dip at most `4.5 LU`; spike at most `3.5 LU` | Depends on baseline and window coverage |
| G5 kick lock | Beat-matched moves require maximum absolute lag at most `25 ms` | Can fall back to beat-grid inference |
| G6 harmony | Roughness above `0.65` with both pitched decks audible cannot persist beyond two incoming beats | Can fall back to analysis chroma |

G3 comparability requires both bass levels above `-55 dBFS` and within `10 dB`. When summed evidence exists, allowed delta against the louder deck is `[-4, +3] dB`.

Its duration accumulator has a specific behavior. Once a comparable-bass run contains a violation, it counts that entire continuing comparable run toward `longestBass`. It resets when comparability ends or window continuity breaks. The metric is therefore not simply the sum of individual out-of-range windows.

G6 treats both dry decks above `-36 dBFS` as audible pitched material for its test. This is a practical condition, not an instrument classifier.

The report also records maximum true peak. The six-gate Boolean map does not add a seventh explicit peak gate. The golden harness performs separate peak acceptance.

### 14.5 Energy baseline and rolling windows

The verifier takes up to five available pre-transition windows and five post-transition windows. It averages loudness in the energy domain. The baseline is the quieter of the pre and post estimates.

When those windows are absent, it uses the corresponding track's integrated LUFS. It evaluates approximately `500 ms` rolling windows, requiring at least `480 ms` of contributing frames.

This matters for fading recordings. Track-integrated loudness can differ substantially from the local fading tail. A reported energy dip can therefore reveal both envelope behavior and a baseline/local-content mismatch.

### 14.6 Unavailable evidence does not force core failure

The current verifier records missing evidence in `unavailableEvidence`. Its verdict calculation separately checks coverage and Boolean gate values.

Consequently, a core report can be `PASSED` while some gates remain unavailable. That is the current implementation. It is incorrect to interpret `passed == true` as six independently measured native acoustic passes.

The UI suppresses a stamp when its gate appears in the unavailable set. The audition CLI goes further: it masks unmeasured native gates and emits `INCOMPLETE_EVIDENCE` when appropriate.

This difference is deliberate in the report presentation, but it remains a boundary callers must understand.

### 14.7 Repair actions

The repair loop runs at most two passes. It stops when the report passes, no change is available, the candidate is unchanged, or the pass limit is reached.

Current actions include:

1. **G1:** try an exit one through four bars later, subject to coverage and phrase safety. Alternatively, retain a vocal through its finish when a usable split exists.
2. **G2:** separate incoming/outgoing vocal timing when both required vocal stems exist.
3. **G3:** update the bass-swap decision rather than always cutting bass.
4. **G4:** apply bounded overlap energy compensation, clamped to `±6 dB`.
5. **G5:** shift the incoming cue by a stable lag, bounded by source coverage and total offset.
6. **G6:** search a small outgoing pitch shift outside Subtle, or add harmonic wash to an eligible tempo bridge.

G5 cue repair additionally requires lag spread no greater than `12 ms`. A drifting grid cannot be repaired by one constant offset.

The loop invokes the supplied provider again after a repair. Under the default provider, that is another simulation. The retained golden CLI does not run a native repair loop over the observed failing WAVs.

**Source anchors:** [probe and verifier](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/AcousticMixVerifier.kt), [repairs](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ArchetypeChoreographer.kt), [report contracts](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/Vc108Contracts.kt), [native evidence masking](../djmix-analysis/src/main/kotlin/com/music/bitchord/djmix/analysis/cli/Vc108AuditionCli.kt).

## 15. Preparation lanes, prefetch, and stems

### 15.1 Preparation order

The live preparation pipeline is broadly:

```text
pair known
  -> request/cache analysis
  -> select and freeze placement/recipe
  -> determine exact decode windows
  -> decode or reuse outgoing/incoming regions
  -> validate coverage
  -> publish RegionsReady
  -> build dry safety variant when needed
  -> separate only needed stem sides/windows
  -> compile and build enhanced renderer
  -> publish readiness for this generation
```

`StemWindowPlanner` orchestrates the expensive preparation stages under `PairPreparer`. It reports terminal refusal when no plan or usable PCM can be produced. It does not silently leave an admitted generation waiting forever.

### 15.2 Lane ownership

The scheduler calls its design three lanes. Lane 1 has separate I/O and MIR executors, so there are four named single-thread executors:

| Logical lane | Thread | Work | Permit |
| --- | --- | --- | --- |
| 0 | `djmix-render-build` | Native renderer/session construction | Dedicated render permit |
| 1 I/O | `djmix-fast-prep-io` | Warming and bounded I/O tasks | Its own executor |
| 1 MIR | `djmix-fast-prep-mir` | Light music-information-retrieval work | Its own executor |
| 2 | `djmix-stems` | Interruptible separation | Shared heavy-memory permit |

Legacy whole-track analysis still uses the fair shared heavy lock. Lane 0 never acquires that shared lock. A long SCNet job therefore cannot hold the same permit needed by a dry renderer build.

This removes a lock dependency. It does not guarantee free CPU cores, unlimited memory, instant disk access, or a hard real-time Linux scheduler reservation.

### 15.3 Cooperative cancellation

`StemCancellationToken` is sticky after cancellation. Stem code polls before/between chunks. The declared `250 ms` target depends on chunk duration.

The implementation cannot preempt an arbitrary ORT kernel halfway through inference merely by setting the token. A long chunk can exceed the cancellation target.

### 15.4 Early warming

`AudioCache` declares a `45 s` incoming head and `60 s` outgoing tail. It schedules early warming on the fast-I/O executor.

The current implementation requests the incoming analysis head through the existing helper. For the outgoing tail, it requires a recognized `v` identifier, content length, and duration. It estimates the byte range from time fraction.

This is best-effort warming. It does not prove exact time-range coverage for every variable-bitrate or non-YouTube source. Actual decode coverage remains the later authority.

`ensureTrackCachedForLoop()` treats render-lane callers specially. It schedules blocking warming elsewhere and returns readiness instead of blocking the renderer-build lane on a network wait.

### 15.5 Exact stem windows

The stem planner derives overlap windows with approximately `±1.5 s` context. It avoids an unconditional large separation window.

It chooses required sides from the authoritative plan when available. Otherwise, it uses existing choreography requirements. Selective-side logic can omit unnecessary incoming separation for supported dry or outgoing-vocal-only cases.

Reusable stems must contain the requested interval and match the target region. The code slices, adapts, and validates stems before attaching them to full region geometry.

### 15.6 SCNet execution

The pinned SCNet specification uses `scnet.int8.onnx`, cache tag `scnet1`, `476` model frames, and `485,100` real samples per configured segment. The model rate is `44,100 Hz`.

`OrtStemEngine` creates a native DSP job. It prepares spectral chunks, runs ORT, consumes model output, reconstructs stems, and finally returns canonical vocal/drum/bass/other arrays.

The native DSP interface reports `2049` frequency bins. ORT tensor storage uses direct native buffers. Pinned output tensors avoid placing the full model-output tensor on the Java heap.

After reconstruction, final per-stem PCM arrays still exist in managed memory. Avoiding a large temporary tensor does not eliminate all Java stem memory.

The code checks cancellation between chunks and model invocations. It releases DSP jobs, direct buffers, and inference-session ownership in `finally` paths.

### 15.7 Fallback and experimental models

The stem layer can fall back to the existing UMX vocal/instrumental route where configured. A two-stem result is not a four-stem result.

`TURBO_LIGHT` adds a model-tier slot. Its current specification has an empty SHA-256, zero pinned size, and no URL. Production pinning policy therefore does not make it a delivered, verified acceleration model.

`resolveTier(TURBO_LIGHT)` can fall back to installed pinned SCNet. A label mentioning Turbo does not establish faster measured separation on the target phone.

**Source anchors:** [lane scheduler](../app/src/main/java/com/music/bitchord/playback/djmix/DjmixHeavyJobLock.kt), [stem-window pipeline](../app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt), [cache warming](../app/src/main/java/com/music/bitchord/playback/AudioCache.kt), [stem engine](../shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/OrtStemEngine.kt), [model specifications](../shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/StemModelStore.kt).

## 16. Tier 0, Tier 1, and shadow replacement

### 16.1 What a tier means

`SAFE_TIER0` is a prepared no-stem renderer variant. `HERO_TIER1` is a prepared enhanced variant using the available required stems.

The purpose is to make a usable renderer available without waiting for separation. Better preparation can replace it only while the control state still permits replacement.

The names express a readiness strategy. They do not certify that every Tier-1 result sounds better than every dry blend.

### 16.2 Shared source regions

The session builder passes existing `LoopRegion` buffers into the new build. It does not re-decode those regions solely to create the enhanced session.

This sharing concerns the prepared managed PCM inputs. It does not imply zero memory overhead for a second native renderer. Native state, delay rings, stretch processors, stem arrays, and copied deck storage still consume memory.

### 16.3 Safety variant construction

When stem work remains, the planner can schedule a dry Tier-0 build immediately after regions become ready. The manager compiles a same-recipe no-stem variant when supported.

The variant must preserve the relevant plan identity and geometry. A missing valid no-stem path produces a refusal instead of inventing an arbitrary crossfade inside the native build.

### 16.4 Upgrade window

The state-machine upgrade path requires a matching `Ready` state, generation, plan ID, and open hero window. It also requires the playhead to remain before commit.

When stems complete in that window, the machine requests a Tier-1 build. When the enhanced renderer completes in that window, it promotes readiness and closes the upgrade window.

At or beyond commit, it closes the window and cancels unnecessary stem work. `Armed` and `Running` are not arbitrary opportunities to replace the live renderer with a newly built one.

Thus, “hot-swap” here means replacing an unconsumed prepared choice before execution commits. It does not mean a sample-by-sample crossfade between two unrelated running native handles.

### 16.5 Single-winner consumption

`consumePreparedSession()` uses compare-and-set to remove the prepared session from `PreparedPair`. It then claims prepared ownership.

Only one consumer can win that claim. Cleanup can close a still-prepared session, but it must not destroy a session already claimed for execution.

### 16.6 Other shadow refinement

`PairPreparer` also supports refinement when better analysis arrives. It avoids disruptive re-planning for small changes and can build a separate shadow result when safe.

That path has its own generation, pair, plan, timing, memory, and coverage conditions. It must not be confused with guaranteed live replacement after a transition starts.

**Source anchors:** [session manager](../app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt), [tier state transitions](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt), [session ownership](../app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixSession.kt), [preparer refinement](../app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt).

## 17. The state machine and deadline model

### 17.1 Pure decisions, external effects

`MixMachine.reduce()` accepts state, event, and configuration. It returns a new state plus effects. The reducer does not decode audio, open models, or construct native sessions.

`MixExecutor` and the Android coordinators execute those effects. This separation allows replay tests of control policy without a phone or JNI renderer.

### 17.2 Main state progression

```text
Idle -> Preparing -> Ready -> Armed -> Running -> HandingOver -> Done
             |          |
             |          +-> optional prepared Tier-1 upgrade
             +-> Moved / LastResort / Failed / cancellation

Pause, focus, route, thermal, seek, skip, and level events modify the path.
```

State identity includes pair and generation. Preparing tracks plan, regions, stems, renderer request/readiness, and deadline stamps. Ready means a usable renderer can be committed. Armed establishes the scheduled execution boundary.

### 17.3 Key events and effects

Important events include `NextKnown`, `PlanFrozen`, `RegionsReady`, `StemsReady`, `RendererBuildStarted`, `RendererPrepared`, `RendererBuildRefused`, and `Tick`.

Important effects include `StartPrepare`, `PrepareRenderer`, `CancelStemCompute`, `Arm`, `Start`, `Retire`, `Handover`, and `ShowUi`.

The native renderer does not decide that the queue's next song changed. The control layer invalidates the old generation and supplies a new prepared program.

### 17.4 The old half-window failure

Consider an initial renderer lead `L0`. After elapsed time `t`, remaining lead is `L0 - t`.

If code compares elapsed queue time against the falling lead, refusal occurs when:

```text
t >= L0 - t
2t >= L0
t >= L0 / 2
```

The build loses half its original window even though no intended deadline expired. More frequent ticks do not solve this arithmetic error.

### 17.5 The vc108 clocks

| Budget | Default | Measurement origin |
| --- | ---: | --- |
| Planless preparation | `90,000 ms` | First monotonic observation of the admitted planless stage |
| Renderer queue wall clock | `45,000 ms` | Renderer queue stamp, stored as `rendererSinceMs` |
| Native build compute | `10,000 ms` | `RendererBuildStarted.elapsedMs` |
| Minimum remaining arm lead | `1,500 ms` | Difference between frozen exit and current playhead |
| Other preparation wall clock | `180,000 ms` | First monotonic observation of non-renderer-eligible preparation |

The checks answer different questions. Queue time detects starvation. Compute time detects an excessively slow build after work actually starts. Arm lead detects an unbuilt renderer approaching its musical deadline.

The arm-floor refusal applies while remaining lead is positive. Zero or missed lead belongs to commit/missed-commit handling. A falling lead does not alter the fixed queue budget.

These are control-side timeout decisions. They do not forcibly stop an arbitrary native instruction at exactly the configured millisecond.

### 17.6 Commit and countdown

Commit lead is `max(4 × barDurationMs, 6000)`. The countdown tolerance is `50 ms`. A separate moved-banner duration is `3000 ms`.

The reducer arms a ready renderer when playback reaches the commit region and pause/focus conditions permit it. Execution fires around the frozen target. A missed target can move to a later eligible phrase or another explicit outcome.

“Try Another Move” requires at least `20,000 ms` remaining lead in its relevant policy. It is blocked once execution is committed.

### 17.7 No silent live-generation failures

`PreparedSessionManager` catches exceptions at the asynchronous build-body boundary. Catching only submission exceptions would miss failures that occur later on the worker.

It dispatches `RendererBuildRefused` for current-generation failures such as unavailable renderer, missing PCM, invalid script, thermal refusal, or thrown build. It ignores obsolete-generation results and closes obsolete completed sessions.

This makes failure observable to the state machine. It avoids a stale worker turning a new generation into `Failed`.

**Source anchors:** [machine contract](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixContract.kt), [reducer](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt), [configuration](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachineConfig.kt), [effect adapter](../app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt), [build refusal reporting](../app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt).

## 18. Materialization, geometry, and compilation

### 18.1 Why a plan needs materialization

A plan identifies source cues and musical intent. The renderer needs actual region-relative frame positions, exact holds, loop boundaries, and output handover coordinates.

Materialization bridges those representations. It must preserve frozen placement while adapting to the decoded source buffers and the existing playback geometry.

### 18.2 Region identity and stem alignment

`canonicalRegionRefs()` projects decoded regions into core audio-region references. Region end derives from the actual frame count and sample rate.

`canonicalStemRefs()` rejects stems when sample rate, frame count, channel maps, or region start do not match. The start comparison uses half a sample of tolerance.

This avoids attaching otherwise plausible stems to the wrong decoded interval. An incorrect offset can create phasing, repeated syllables, or leakage even when stem separation itself succeeded.

### 18.3 Kick-phase qualification

`canonicalGeometry()` can apply an incoming kick-phase correction. It preserves the first incoming knot and declared initial hold. It shifts only the advancing source positions after the held start.

This preserves frozen entry identity while allowing later read positions to align. It is a geometry operation with coverage requirements, not permission to seek beyond decoded audio.

### 18.4 Compiling a recipe

`RecipeInterpreter` resolves musical anchors into time. Anchors include incoming audible start, swap, release, fade start, and parameterized fractions.

It combines bars, beats, and seconds, then clamps to the applicable deck budget. It compiles gain, EQ, stem, filter, and effect lanes into `TransitionScriptV1`.

The compiler selects a valid no-stem variant when requested. Capability fallback can replace an unavailable effect with its declared alternative. `ScriptExecutionGuard` then validates the compiled result against the frozen plan.

### 18.5 vc108 lane compilation

For synthesized fades, velvet blends, or explicit energy compensation, the compiler generates sampled equal-power envelopes:

```text
outgoingGain = cos(progress × π/2)
incomingGain = sin(progress × π/2)
compensation = 10^(energyCompensationDb × sin(progress × π) / 20)
```

The compensation is zero at the fade endpoints and strongest near the center. The compiler samples the curve into a finite set of envelope points.

For a bass swap, it removes conflicting stem-bass and low-band lanes. It creates opposing `LOW_DB` curves from `0` to `-32 dB` around the swap. The edge is at most `25 ms` on each side and shrinks near boundaries.

When the vc108 filter owns a sweep, the compiler removes competing filter lanes. When native Graceful Release owns the outgoing vocal, it removes the conflicting outgoing vocal envelope.

### 18.6 Rack construction

`buildVc108Rack()` derives:

- Beat duration for echo/reverb timing.
- Optional tempo ramp and outgoing pitch.
- Optional split-mid or harmonic-wash filter.
- Echo sends, returns, feedback, and beat fraction.
- Hall sends, returns, and freeze frame.
- Vocal-unmask amount and vocal-release frame.
- True-peak limiting enabled by default.

For a wash, outgoing cutoff moves from `20 Hz` toward `680 Hz` around the swap. For split-mid, configured cutoff moves from `420 Hz` toward `1250 Hz`.

The rack uses different wet levels for Subtle versus stronger modes. These compiled values coexist with recipe lanes that remain relevant.

### 18.7 Validation before native execution

The script guard checks the frozen plan, geometry, identity, frame positions, lane validity, and relevant rack constraints. The session builder also checks PCM coverage before constructing a renderer.

Validation occurs before audio execution. Discovering a missing file or insufficient source span inside the audio callback would be too late to prepare a safe transition.

**Source anchors:** [geometry builder](../shared/src/commonMain/kotlin/com/music/bitchord/playback/djmix/CanonicalGeometryBuilder.kt), [recipe compiler](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/RecipeInterpreter.kt), [execution guard](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/ScriptExecutionGuard.kt), [session glue](../app/src/main/java/com/music/bitchord/playback/smart/choreo/ChoreoSessionGlue.kt), [script adapter](../app/src/main/java/com/music/bitchord/playback/djmix/ChoreoScriptBuilder.kt).

## 19. JNI, native ownership, and preparation

### 19.1 Kotlin wrapper

`LoopMixRenderer` loads `bitchord_loopmix`. Its native interface configures two decks, envelope lanes, optional stems, effects, rack settings, quality, capture, and runtime controls.

Deck setup passes planar left/right arrays, source-region start, loop bounds, release position, knot arrays, run-on behavior, stop time, preroll, and level. The render call writes interleaved stereo into a caller-supplied array.

The wrapper validates render offset and size before crossing JNI. Deck/stem metadata checks reject incompatible region geometry before native execution.

### 19.2 Configuration freeze

Expensive setup occurs before `prepare()`. The method freezes capture configuration and calls `nativePrepare()` for a native renderer.

The vc108 rack setter also belongs to setup. It transmits global settings and per-deck filter, isolator, echo, hall, ramp, and pitch configuration.

Native rack validation rejects nonfinite or out-of-range configuration. It bounds playback rates, pitch shifts, time ranges, gains, and effect parameters before using them in DSP.

### 19.3 Why a raw pointer is insufficient

The audio thread can still be rendering when the control thread decides to retire a session. Destroying the C++ object immediately would create a use-after-free.

`NativeRendererLifetime` combines the retired bit and in-flight reader count in one atomic state. Acquisition and retirement therefore cannot miss one another through separate unsynchronized counters.

`withHandle()` acquires a lifetime lease, invokes the operation, and releases the lease in `finally`. The inline render wrapper avoids allocating a lease object or capturing lambda on each callback.

### 19.4 Deferred destruction

`close()` retires the lifetime. A retirement worker destroys the native object only after readers drain. Retirement slots and wakeup handling bound that ownership mechanism.

`LoopMixSession` adds prepared/claimed ownership around the renderer. `closeIfStillPrepared()` is different from closing an executing session. The manager must use the appropriate operation when a shadow loses or a generation changes.

This design separates three events: remove a session from consideration, stop future acquisitions, and free the native object. Treating them as one immediate action is unsafe.

### 19.5 Native preparation

Native preparation allocates mix scratch, stretch state, effect delay rings, limiter storage, and optional probe/capture buffers. It prepares filter coefficients and initializes per-deck state.

The audio render method reuses those buffers. The acoustic-probe method is a worker/offline operation and can allocate its output vector. It must not run on the active renderer inside the audio callback.

The supplied acoustic-provider helper takes an `openCandidate` function. It renders a separate candidate and closes it after probing. This protects the running session from state-reset side effects.

**Source anchors:** [Kotlin renderer and lifetime protocol](../app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixRenderer.kt), [JNI implementation](../app/src/main/cpp/jni/loopmix_jni.cpp), [native renderer](../native/loopmix/loop_mix_renderer.cpp), [native declarations](../native/loopmix/loop_mix_renderer.h).

## 20. The native rendering pipeline

### 20.1 Render-block contract

`Renderer::render(frame, interleaved, frames)` receives a mix frame, output pointer, and frame count. Nonpositive counts or null output return immediately. An unprepared empty mix buffer produces silence.

The renderer breaks requests into preallocated chunks. An active approach ramp caps chunks at `256` frames. Otherwise, the existing scratch capacity supplies the cap.

At `48 kHz`, 256 frames represent approximately `5.33 ms`. That subdivision improves rate-control resolution. It does not change the device's actual callback size.

### 20.2 Block order

The implemented top-level sequence is:

1. Clear mix and optional per-deck tap buffers.
2. Update enabled loudness matching for the block.
3. Render outgoing deck.
4. Render incoming deck.
5. Run the alternative vc105 rack when selected.
6. Add vc108 echo/hall returns when active.
7. Run the enabled summed loudness guard.
8. Run the selected limiter.
9. Interleave left/right output.
10. Copy output to an enabled capture ring.

vc105 and vc108 racks are alternative rack configurations. vc108 also reuses lower-level existing helpers. A namespace containing `vc105` in one helper does not mean both complete racks run serially.

### 20.3 Deck reading and stretching

Each deck maps mix time to an unwrapped source position through its knots and optional approach ramp. Loop bounds fold the source read when looping applies. Release/run-on rules determine how it leaves a loop.

Stretch processing separates timing from source-file traversal. Input and output latency affect how much source audio must be available. Preroll warms that state before the audible splice.

When a compatible stem configuration exists, the renderer can use separate drum, tonal, vocal, and bass buses. Pitch handling can apply to tonal material without forcing the same treatment onto every transient.

### 20.4 Per-deck processing

The exact enabled branches depend on the compiled script. The relevant path includes stem gain reconstruction, optional vocal unmasking, vocal/backing release logic, existing EQ/filter processing, the vc108 isolator, and the vc108 SVF filter.

Existing phaser, gate, pump, riser, impact, roll, flanger, echo, and reverb primitives remain available where the validated script enables them. Forbidden recipe families remain guarded before execution.

The renderer collects dry/vocal/send taps around the deck gain and processing stages. A tap named `dry` means the deck contribution before shared wet returns; it does not mean untouched source-file PCM.

### 20.5 Wet returns

vc108 echo and hall processors run outside the deck's direct gain summation. Their state can continue after the direct path changes.

The native send source can be taken before the deck fader. The returns enter the master after deck rendering. Therefore, “post-fader echo” is an ambiguous shorthand for this implementation.

The precise statement is: the effect return is independent of direct-fader retirement, while excitation comes from the selected send source and send envelope. That is what permits an outgoing phrase to leave a tail after its backing falls away.

### 20.6 Limiting and final output

The vc108 true-peak limiter runs after summed wet returns and the enabled loudness guard. Other configurations use the older explicit true-peak or fallback limiter branches.

This limiter protects the native renderer's output. The Android sink can subsequently run its configured DSP chain and encode another PCM format. The dry host WAV does not measure every possible post-render Android effect or hardware route.

### 20.7 Exit-gate diagnostics

When a deck reaches its stop, native code checks whether it would cut an audibly nonzero gain. It records an exit-gate violation unless a recognized completed fade/release condition explains the stop.

A zero violation count establishes the implemented exit invariant for the exercised render. It does not certify phrase completeness or correct song selection.

**Source anchor:** [renderer block and deck implementation](../native/loopmix/loop_mix_renderer.cpp).

## 21. The vc108 DSP rack in detail

### 21.1 Allocation model

`vc108_fx_rack.h` contains prepared processors. Their `prepare()` methods can allocate. Their per-sample `process()` methods reuse fixed state and prepared rings.

Several processors use a shared one-pole coefficient:

```text
coefficient = 1 - exp(-1 / (timeConstantSeconds × sampleRate))
state += coefficient × (target - state)
```

The source implements the coefficient with `-expm1(...)` for numerical behavior near zero. Time constants describe smoothing behavior, not a strict time to reach the target exactly.

### 21.2 Biquads

The local `Biquad` holds two channels of filter state. It supports low-pass, high-pass, all-pass, and band shapes.

Coefficient preparation clamps frequency against sample rate. Very small accumulated states are cleared to reduce denormal behavior. The implementation uses double-precision coefficients/state and returns float samples.

### 21.3 Four-band LR4 isolator

`LR4Isolator` splits at `150`, `650`, and `3500 Hz`. Cascaded second-order low/high sections form the fourth-order crossover branches.

The four resulting bands are low, low-mid, high-mid, and air. All-pass stages align lower branches with later crossovers before recombination.

Each band gain follows a `5 ms` smoother. This avoids an instantaneous gain discontinuity when targets change. The default target gains are all one.

**Important implementation detail:** `buildVc108Rack()` currently supplies flat LR4 band gains for relevant blends/swaps. The compiled `LOW_DB` bass-swap lane drives the renderer's existing `200 Hz` low-shelf path.

The source therefore contains a real four-band LR4 processor, but the current bass-swap automation is not a dynamically controlled four-band LR4 gain lane. The technique/UI name must not obscure that distinction.

### 21.4 Club state-variable filter

`ClubSvfFilter` supports `BYPASS`, `HPF`, `LPF`, and `SPLIT_MID`. It smooths logarithmic cutoff and mode weights over approximately `5 ms`.

Cutoff is clamped between `20 Hz` and the smaller of `18 kHz` or `0.45 × sampleRate`. Split-mid additionally constrains its central cutoff to `450–1900 Hz`.

The filter uses a state-variable formulation. Its driven branch applies a bounded nonlinear feedback calculation with two Newton-style iterations. Resonance is bounded before calculating damping.

`SPLIT_MID` subtracts a shaped middle component while retaining other spectral material. It is not vocal source separation. A singer and instrument sharing that frequency range both remain subject to the filter.

### 21.5 Fractional delay storage

The generic `Delay` allocates a circular buffer during preparation. A fractional read linearly interpolates between adjacent stored samples.

Changing delay time changes which past samples are read. Unsmoothed delay changes can create audible pitch movement or discontinuities, so the echo slews its tap.

### 21.6 Dub echo

`DubEchoUnit` allocates up to `2.5 seconds` of stereo delay. Delay time is beat-derived and clamped to the prepared range.

It slews delay changes using a `35 ms` follower, with a per-sample movement bound. Feedback is clamped to `[0, 0.94]`.

The feedback path high-passes at `280 Hz`, low-passes at `5500 Hz`, applies `tanh`, and cross-feeds channels. That combination creates filtered, saturating ping-pong repeats.

The repeat return is separate from its send. Lowering the source deck's direct gain does not erase already stored echo samples.

### 21.7 Hall/freeze reverb

`HallFreezeReverb` uses a `20 ms` predelay, four feedback delay lines, and modulated diffuser delays. The hall delays are approximately `37.1`, `53.3`, `71.9`, and `89.3 ms`.

Its feedback combines four taps through a signed matrix. A freeze smoother reduces new excitation while increasing feedback. The code keeps finite feedback rather than promising an ideal infinite sustain.

The wet output is high-passed at `250 Hz`. This reduces low-frequency accumulation in the tail.

Incoming kick energy drives ducking. Attack uses an `8 ms` follower. Release can track a fraction of beat duration. The maximum scalar reduction is approximately `6 dB`.

The kick guide comes from a low-passed incoming dry contribution. It is a control signal, not guaranteed isolated kick audio.

### 21.8 Vocal unmask EQ

`VocalUnmaskEq` tracks a vocal guide with `18 ms` attack and `130 ms` release. It subtracts a band component around `2200 Hz`, with Q `1.1`, from the backing bus.

The subtraction coefficient and envelope scale control the dip. This is dynamic masking reduction. It does not remove vocals from an unseparated mixture.

The renderer can use an isolated outgoing vocal guide when available. Its alternative guide is a presence-band contribution from the outgoing dry signal.

The incoming bass can travel separately around this operation. This prevents the vocal-presence dip from unnecessarily removing the incoming low-frequency foundation.

### 21.9 True-peak detector

`TruePeakDetector` evaluates the stored samples and seven fractional interpolation phases. Together they estimate between-sample peaks on an eight-subdivision grid.

It uses prepared windowed-sinc coefficients. The maximum detector delay is `48` frames, with up to `96` taps per phase. Its skip threshold can avoid unnecessary interpolation work below a conservative level.

This is an implemented oversampled detector. Its label does not imply laboratory certification for every possible signal and downstream sample-rate conversion.

### 21.10 Lookahead limiter

`LookaheadTruePeakLimiter` adds approximately `3 ms` latency. That is `144` frames at `48 kHz`, and approximately `132` frames at `44.1 kHz`.

Its ceiling is `0.89125094`, approximately `-1 dBFS` in linear amplitude. It maintains a monotonic peak queue across the lookahead interval, then derives a gain target from the maximum peak.

Gain reduction reacts immediately within the lookahead design. Release follows an `85 ms` coefficient. A prepared gain-history ring smooths applied gain.

The renderer reports limiter latency to alignment/probe code. Ignoring that delay would compare the master output against the wrong deck frames.

### 21.11 Energy safety versus peak safety

A limiter can keep every peak below its ceiling while a transition still becomes much louder in perceived energy. It can also leave a deep energy hole.

That explains the retained vc108 results: every golden WAV passes the peak/integrity condition, while eleven fail the energy condition. The two checks answer different questions.

**Source anchors:** [DSP processors](../native/loopmix/vc108_fx_rack.h), [rack preparation and signal routing](../native/loopmix/loop_mix_renderer.cpp), [compiler rack settings](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/RecipeInterpreter.kt), [native DSP tests](../native/loopmix/vc108_dsp_test.cpp).

## 22. Split timelines and Graceful Release v2

### 22.1 Musical objective

Backing and vocals need not end together. A backing groove may need to hand over on a downbeat while the outgoing singer finishes a phrase.

Graceful Release v2 supplies that independence when the prepared session has the required vocal split. It cannot obtain independent vocals from a full-mix EQ lane alone.

### 22.2 Compile-time conditions

The choreography carries an optional `vocalFinishOffsetMs`. The rack compiler converts that into `vocalReleaseEndFrame` only when an outgoing vocal split is available.

It also verifies that the decoded region covers the finish plus the `450 ms` release. The finish must fit the declared handover/render budget.

When these requirements fail, compilation can refuse rather than read beyond the region. A no-stem variant must describe its actual reduced behavior.

### 22.3 Native buses

The native path distinguishes drums, tonal backing, bass where separated, and voice. A backing stop can silence the backing while the voice continues.

For graceful vocals, the source voice is lifted independently from the falling backing gain. A smooth fade begins at `vocalReleaseEndFrame` and lasts `450 ms`.

The native variable name can suggest an ending, but its executable use marks the **start of that final vocal fade**. The compiler reserves the additional release duration.

### 22.4 Echo continuation

The send combines remaining backing with the independently fading voice. Once backing stops, new backing excitation stops. The vocal can still excite the wet path through its fade.

The echo/hall return then decays through its own state. This creates continuity without forcing the outgoing bass and percussion to remain under the incoming groove.

### 22.5 Incoming vocal timing

The compiler can delay incoming vocal gain when an incoming vocal stem exists. It can also insert a short outgoing vocal mute where explicitly planned and supported.

These lanes depend on actual stem availability and timing. A plan's requested stem set does not establish the final session's stem count.

### 22.6 Remaining limits

The host golden suite uses dry source regions and no isolated stem assets. It therefore does not establish the quality of this full split-vocal behavior.

Device SCNet separation, live tier promotion, phrase completion, leakage, and audible vocal handover remain separate acceptance work.

**Source anchors:** [rack compilation](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/RecipeInterpreter.kt), [native graceful-vocal branch](../native/loopmix/loop_mix_renderer.cpp), [execution-aware labels](../shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/CommittedExecutionDescriptor.kt).

## 23. Sink takeover and player handover

### 23.1 One rendered mix on the outgoing sink

`PrecisionAudioSink` bridges Media3's audio pipeline with the native mix. During the prepared transition, the outgoing sink emits the native two-deck result.

The incoming ExoPlayer can prepare and advance toward its handover position while its sink remains silent. This avoids hearing the incoming track twice: once inside the native mix and once from its own ordinary decoder.

### 23.2 Arming a port

`LoopMixPort` publishes outgoing/incoming arm information. Sink-side state tracks generation, takeover time, sample rate, native first frame, and handover coordinates.

A generation change resets local rendering, splice, and incoming timeline state. It prevents an old arm from continuing after control invalidation.

### 23.3 Takeover splice

`spliceLoop()` converts the decoded block timestamp to mix frames relative to takeover. It begins native preroll when the block reaches the required range.

If arming arrives too late to render the required preroll, it marks interruption and declines the splice. Starting from the wrong internal state would create an uncontrolled cut.

Over the `25 ms` before mix zero, it removes the original song contribution while adding the prepared deck output. The native deck envelope and sink splice are coordinated; the sink does not apply an arbitrary second full crossfade.

It also captures a small pre-zero splice comparison. Those diagnostics can reveal mismatch between the ordinary decode and native deck.

### 23.4 Generated-loop output

After takeover, `generateLoop()` repeatedly requests prepared native frames. It reuses its scratch storage, runs the sink DSP chain, encodes PCM, and sends the bytes downstream.

The method handles pending output before generating another block. If the downstream sink cannot consume the whole buffer, it preserves that buffer for a later call.

The native mix must not advance twice for bytes that have not been accepted. Output backpressure is therefore part of correctness, not merely performance tuning.

The current generated-block size is `1024` frames, bounded by available capacity. One invocation permits up to sixteen generated blocks before returning.

### 23.5 Callback timing diagnostics

The sink measures render duration. It flags a late block when execution exceeds the nominal audio duration plus an `8 ms` allowance.

This diagnostic separates substantial render overruns from small scheduling noise. It does not repair the audio that missed its deadline.

### 23.6 Incoming reveal

`silenceUntilHandover()` zeros the incoming contribution before the declared handover. It then raises that ordinary-player output over `25 ms`.

The player and native geometry must agree on which source position is becoming audible. A gain-perfect reveal at the wrong source time still repeats or skips music.

### 23.7 Ownership transfer

`PlaybackService.adoptPlayer()` promotes the incoming player without reopening and seeking the song from scratch. It moves session ownership and bookkeeping to the already prepared player.

Audio focus transfer uses explicit sequencing because focus messages travel through player threads. User pause state remains sticky. A focus-recovery callback must not undo a deliberate pause.

The outgoing native session and ports are retired through their owners. The new active player can then prepare another pair.

**Source anchors:** [precision sink](../app/src/main/java/com/music/bitchord/playback/audio/PrecisionAudioSink.kt), [loop port](../app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixPort.kt), [playback service handover](../app/src/main/java/com/music/bitchord/playback/PlaybackService.kt), [execution driver](../app/src/main/java/com/music/bitchord/playback/djmix/FadeExecutionDriver.kt).

## 24. Fallback safety and recovery

### 24.1 A failed advanced plan is not permission for any overlap

The earlier failure class included bypassing safety when no failed plan object existed. That is unsafe: absence of a native plan says nothing about tempo, percussion, or vocal compatibility.

vc108 centralizes non-native overlap evidence in `PairOverlapSafetyPredicate`. Both ordinary fallback coordination paths use the shared policy.

### 24.2 Predicate

The predicate refuses unity-rate overlap for any of these reasons:

1. Both tracks are not adequately analyzed.
2. A coarse musical decline is present.
3. Folded tempo difference exceeds `4%`.
4. Outgoing tail and incoming head both have high percussion.
5. Outgoing tail and incoming head both have active vocals.

Folded tempo comparison first aligns tempo octaves. This can recognize a legitimate half/double-time relationship. It does not make every unequal tempo compatible.

The predicate returns explicit reasons rather than one unexplained Boolean. Those reasons travel into fallback telemetry and status.

### 24.3 Emergency clean handover

`EmergencyCleanHandover` is the emergency non-native option when the predicate forbids ordinary overlap. It chooses the outgoing musical end and incoming first musical onset.

It sets unity rates, disables beat phase lock, declares zero transition beats, and uses a short outgoing release. The maximum release/overlap is `350 ms`; the normal default is `250 ms` when enough outgoing audio remains.

The fallback plan records `simultaneousBeatOverlapMs = 0`. This expresses its intended control geometry: a release tail, not a shared-bar blend. It is not an independent microphone measurement of every sound during that interval.

### 24.4 Musical end and onset

The helper uses available content/energy evidence. Its silence reference is `-45 dBFS`.

An analysis error can still move the detected musical end. This path is safer for incompatible rhythm than an extended unity-rate overlap, but it cannot reconstruct missing or incorrect evidence.

### 24.5 Safe ordinary fallback remains possible

When the predicate permits an ordinary non-native transition, existing recovery logic can choose it. vc108 does not globally forbid every simple crossfade.

A deliberately restrained blend can be the correct musical choice. The important distinction is whether the fallback is selected with valid evidence and reported honestly.

### 24.6 Recovery must preserve ownership

A fallback can require retiring a prepared or running native session, restoring player volume/rate, clearing loop ports, and transferring the surviving player.

Those actions belong to the coordinator/driver layer. The pure planner cannot safely perform Android player mutations, and the audio callback cannot perform recovery I/O.

**Source anchors:** [overlap policy and emergency plan](../app/src/main/java/com/music/bitchord/playback/djmix/PairOverlapSafety.kt), [fallback coordinator](../app/src/main/java/com/music/bitchord/playback/djmix/BailFallbackHandler.kt), [tick coordination](../app/src/main/java/com/music/bitchord/playback/djmix/TickEngine.kt).

## 25. Memory, cancellation, and resource limits

### 25.1 PCM memory arithmetic

Planar stereo float PCM costs:

```text
seconds × sampleRate × 2 channels × 4 bytes
```

At `48 kHz`, one stereo second costs `384,000` bytes. Thirty seconds costs `11,520,000` bytes, about `10.99 MiB`.

Two thirty-second regions therefore cost roughly `21.97 MiB` before stems, native deck storage, model state, delay buffers, and decoder overhead. Four stereo stems can multiply that prepared PCM footprint substantially.

This explains why exact windows, containment reuse, bounded concurrency, and prompt retirement matter more than small object-count optimizations.

### 25.2 System-memory admission

The service's heavy-job guard requires Android not to report `lowMemory` and available system memory to exceed `512 MiB`. It combines that check with the preparer's own shadow-memory test.

Admission is a snapshot. Another process can allocate memory after the check. It reduces risk but does not guarantee freedom from Android low-memory termination.

### 25.3 Lock order

Stem separation uses the shared heavy permit before the stem monitor. The comments pin that order to prevent inconsistent locking.

Renderer construction uses the separate render permit. The build manager can reenter it because the underlying lock is reentrant.

No audio callback may wait for analysis, ORT inference, stream download, SQLite, or model installation. This is a design invariant enforced by placement and focused lint/tests, not a universal proof against every future regression.

### 25.4 Compute versus queue timeout

Stem compute timing begins after acquiring the heavy and stem locks. Waiting for another permitted heavy job is not charged as if it were model computation.

The continuation wrapper uses atomic one-time completion and cancellation state. A timeout can stop waiting and mark cancellation while a lower-level chunk still drains.

Generation checks prevent that late result from publishing into a new pair.

### 25.5 Completion cleanup

`PairPreparer.markDone()` clears references to outgoing/incoming regions and stems. This permits Java garbage collection after a completed transition.

Clearing Java references does not itself synchronously free every native allocation. Native session retirement follows the lifetime protocol. Model sessions have their own in-flight/release ownership.

### 25.6 Static allocation lint

`check_audiothread_alloc.py` scans annotated Kotlin audio regions. The retained vc108 run reports `245` Kotlin files, `18` regions, and zero violations.

That test is useful but scoped. It does not measure every C++ allocation, JNI implementation, ORT call, OS scheduler delay, or downstream hardware buffer.

### 25.7 Thermal behavior

Analysis, stems, and lookahead obey thermal admission rules. The core thermal enum distinguishes none, light, moderate, severe, and critical. Severe-or-higher conditions require stem degradation in the corresponding policy.

The optional next+1 analysis is admitted more conservatively. The service comment describes waiting for current-pair analysis to drain and staying below moderate heat.

Dropping to a usable prepared dry tier can preserve continuity. The UI must then report that actual tier instead of the originally hoped-for stem move.

**Source anchors:** [service memory admission](../app/src/main/java/com/music/bitchord/playback/PlaybackService.kt), [preparer cleanup](../app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt), [stem cancellation](../app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt), [allocation lint](../tools/check_audiothread_alloc.py), [thermal policy](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/EngineVersion.kt).

## 26. Persistence, migration, and learning

### 26.1 Database implementation

`DjmixDatabase` uses `SQLiteOpenHelper`, not Room. It opens `djmix.db`, enables write-ahead logging, and requests `synchronous=NORMAL`.

WAL allows the intended reader/writer overlap. It does not make every operation lock-free. `NORMAL` also has a different power-loss durability tradeoff from `FULL`.

Storage work runs on workers. `DjmixServices` can continue with an empty baseline if hydration fails.

### 26.2 Four tables

| Table | Key / identity | Main contents |
| --- | --- | --- |
| `track_analysis` | `(track_id, content_hash)` | Analysis schema, serialized payload, model versions, completeness, creation time, perception marker |
| `stem_index` | `(track_id, window_start_ms, window_end_ms, model_id)` | Stem-file path, byte count, last-use time |
| `transition_history` | Autoincrement row ID | Pair, plan, recipe, level, path, timing JSON, outcome, rating, time |
| `preference` | `pref_key` | Weight, sample count, update time |

The analysis payload is UTF-8 serialized JSON stored in a BLOB column. Its serialization enables defaults and ignores unknown keys on read.

The store validates track identity, schema, and model-version freshness. A missing or incompatible payload becomes `Missing` or `Stale`; it does not become trusted evidence by filename alone.

### 26.3 vc108 schema expansion

The SQLite schema moves from `1` to `2`. The migration statement is:

```sql
ALTER TABLE track_analysis
ADD COLUMN perception_version INTEGER NOT NULL DEFAULT 0;
```

The helper checks existing columns before applying additive statements. It recreates missing tables/indexes with `IF NOT EXISTS`. The normal migration does not drop old rows.

Old serialized analyses remain decodable through defaults. New perception fields live in `TrackAnalysisV3`; the column is not a replacement for those fields.

The inspected `putAnalysis()` does not explicitly stamp `perception_version`. That column therefore defaults to zero for this writer. Do not use it as proof that enrichment completed unless a writer actually sets it.

### 26.4 Compatibility and rollback boundaries

This version's `onDowngrade()` retains rows and ensures tables exist. Its reads use explicit columns and tolerate unknown JSON fields.

That behavior describes this implementation's downgrade handler. It does not prove that a previously shipped older APK has the same handler or can open a database with a newer user version.

Similarly, additive schema design does not authorize uninstalling, clearing data, forcing an APK downgrade, or replacing signing keys. No such operation is needed to read this guide.

### 26.5 Exceptional database-open recovery

`openOrNull()` has a broader recovery branch: after an open failure, it closes the helper, deletes `djmix.db` and its sidecars, and retries once.

This differs materially from the non-destructive migration. Because the database contains history and preferences as well as analysis cache, that exceptional recovery can remove those rows.

The guide therefore does not claim unconditional data preservation under every database failure. Ordinary schema expansion preserves rows; failed-open recovery can rebuild the database.

### 26.6 Stem cache

`StemCache` is a separate disk/memory cache. It uses model tags, track/sample-rate/window identity, quantized data, and PCM probes to validate containment reuse.

The database's stem index points to files. It is not itself the multi-channel stem PCM payload. Eviction and stale-file handling must keep that distinction.

Changing model weights or reconstruction DSP requires a changed cache identity. Otherwise, the app can reuse stems that no longer match the intended model behavior.

### 26.7 Learning

`TasteModel` supplies bounded recipe preferences. `DjmixServices` serializes persistence and supplies detached planner weights after hydration.

Explicit rating uses an identity tied to the transition row, plan, recipe, and generation. The service validates that identity before mutating history or taste.

A reset increments a taste epoch. Late persistence from the previous epoch cannot legitimately overwrite the new baseline.

Learning can influence preferences. It does not override forbidden effects, missing PCM, invalid geometry, or unavailable required execution capability.

**Source anchors:** [database and migration](../app/src/main/java/com/music/bitchord/playback/djmix/store/DjmixDatabase.kt), [store writer/readers](../app/src/main/java/com/music/bitchord/playback/djmix/store/DjmixAnalysisStore.kt), [stem cache](../shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/StemCache.kt), [process learning owner](../app/src/main/java/com/music/bitchord/playback/djmix/DjmixServices.kt), [taste model](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/learning/TasteModel.kt).

## 27. Truthful status, countdown, and inspector

### 27.1 One execution descriptor

`CommittedExecutionFacts` collects actual session facts: phase, no-stem variant, renderer tier, stem count/kinds, overlap, recipe, technique, BPMs, countdown, gate results, unavailable gates, and diagnostics.

`describeCommitted()` projects those facts into an honest move name, engine label, family, tempo strategy, headline, overlap text, and acoustic stamps.

This centralizes copy that previously could drift across the player, panel, and inspector. It does not replace the underlying preparation and state-machine data.

### 27.2 Actual stem mode

The descriptor resolves `NONE`, `VOCAL`, or `FOUR`. A no-stem variant or `SAFE_TIER0` immediately resolves to none.

When a count is known, zero or less means none, one or two means vocal mode, and larger counts map to four-stem mode. When counts are unavailable, it uses the available tier and stem-kind facts.

This is a presentation classification. It is not a tensor-shape inspection or an independent separation-quality measurement.

### 27.3 Honest move names

Examples of dry labels include `Bass Swap · EQ`, `Velvet Blend · EQ`, `Phrase Ride · EQ`, and `Dub-Echo Bridge · Native`.

Stem-specific badges such as `Acapella Ride`, `Stem Shuffle`, and `Vocal Release` require the descriptor's stem conditions. A recipe called Acapella Ride does not retain that badge when the session actually uses its dry approximation.

The label `Native LR4 EQ` is the descriptor's no-stem tier label. Section 21 records its implementation limit: compiled bass automation still uses the existing low-shelf path.

### 27.4 Overlap language

An actual overlap of zero through `350 ms` maps to `Clean Handover`. A longer overlap uses bars when available, otherwise a duration label.

A zero bar count alone does not justify “no overlap.” The source explicitly separates short-handover classification from missing bar metadata.

### 27.5 Countdown phases

The ready headline starts with `Mix in m:ss`. It appends a meaningful move or bar description when available.

Other phases use `Approaching`, `Mixing`, or `Handover`. The countdown derives from the current control state and frozen placement, not a fixed animation timer.

An invalidated generation must stop publishing its old countdown. Otherwise, an accurate-looking clock can describe a session the player will never use.

### 27.6 Acoustic stamps

The descriptor maps gates as follows:

| Stamp | Required gate values |
| --- | --- |
| `Phrase Safe` | G1 and G2 true, neither unavailable |
| `Single Bass` | G3 true and available |
| `Beat Locked` | G5 true and available |
| `Harmonic` | G6 true and available |

The presentation facts do not include a separate native-probe source requirement. A stamp can therefore reflect the report supplied by planning, including simulated evidence.

Read the technical report source before interpreting a stamp as a native measurement. The stamp logic prevents unavailable-gate claims; it does not independently capture audio.

### 27.7 Diagnostics separation

`splitUserFacingCopy()` extracts raw deadline and underrun-style tokens from presentation text. Human-readable status remains in the player. Raw details remain available for technical diagnosis.

The extraction covers specific known token patterns. It is not a generic parser for every possible log line.

### 27.8 Try Another Move

Presentation distinctness uses `recipeId|technique`. Cycling requires at least two distinct candidates, sufficient remaining lead, and execution not already blocked/armed.

`20 s` is the minimum lead in the helper. The selected alternative still needs valid preparation and control ownership. Cycling a plan is not equivalent to instant execution of an unbuilt renderer.

### 27.9 Mix Now

The vc108 interface distinguishes dry safety readiness from ongoing enhanced preparation. The intent is to use an already usable prepared path rather than wait indefinitely for stems.

Actual availability remains governed by the current pair, preparation state, and execution policy. A UI button cannot manufacture missing PCM or bypass the native arm/coverage checks.

**Source anchors:** [execution descriptor](../shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/CommittedExecutionDescriptor.kt), [status adapter](../app/src/main/java/com/music/bitchord/playback/djmix/MixStatusDescriber.kt), [preparer inspector projection](../app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt).

## 28. Telemetry and diagnostic capture

### 28.1 What telemetry needs to preserve

A useful transition record preserves pair, generation, plan, recipe, actual variant, execution path, preparation timings, and outcome. It also needs reasons for fallback or refusal.

Without these identities, a diagnostic screenshot can accidentally combine the current song, previous recipe, and a late stem result from another generation.

`DjmixServices` retains current and completed detached contexts. The inspector and diagnostics bundle can inspect those snapshots after player replacement.

### 28.2 Native output capture

The renderer can maintain a prepared capture ring. During ordinary rendering, it writes the final native mix output into that ring.

A capture request asks the renderer to freeze. The renderer acknowledges at a block boundary after publishing completed writes. It then publishes snapshot start, count, and snapshot identity.

If rendering stops before acknowledgement, capture remains pending/unavailable. The control side must not relabel that state as completed audio.

### 28.3 Worker-side capture owner

`MixCaptureOwner` keys capture by plan ID, generation, and player epoch. It validates registration, requests freeze on its worker, polls completion, copies samples, and writes a WAV.

Its registration, selected-capture, result, file-count, and byte limits prevent diagnostics from retaining unlimited sessions and PCM.

The source currently limits files to eight and total capture storage to `256 MiB`. Those are diagnostic-cache limits, not the streaming cache size.

### 28.4 Why capture is not the same as an acoustic probe

A capture records the native mix that the session produced. An acoustic probe separately renders a candidate and computes windows/taps.

The two paths have different identity, timing, and reset behavior. A deterministic probe can help planning; a session capture can help diagnose what actually executed.

Neither automatically measures post-native Android DSP, Bluetooth transport, speaker acoustics, or a human listener's perception.

### 28.5 Independent evidence in a bug report

For an energy complaint, retain the executed script, source-region identities, native or session WAV, probe metrics, variant, and local baseline. For an arm failure, retain generation and all three deadline clocks.

For a stem complaint, retain the actual stem count and model identity. For a source mismatch, retain the resolved recording/rendition identity. The recipe's display name is insufficient in each case.

**Source anchors:** [retained diagnostic owner](../app/src/main/java/com/music/bitchord/playback/djmix/DjmixServices.kt), [capture owner](../app/src/main/java/com/music/bitchord/playback/djmix/MixCaptureOwner.kt), [native capture state](../native/loopmix/loop_mix_renderer.cpp).

## 29. The host audition system

### 29.1 Purpose

The vc108 audition system exercises production planning, frozen compilation, and the production native renderer on Linux. It creates reproducible artifacts for each pair/level.

It does not emulate the Android service, device decoder, sink callback, thermal system, or actual phone output route.

### 29.2 Golden-suite driver

`tools/run_vc108_golden_suite.py` defines seven canonical pair fixtures across three intensity levels. That gives twenty-one cases.

The driver:

1. Builds the existing host native renderer.
2. Builds the `djmix-analysis` distribution.
3. Generates synthetic source pairs and matching analysis.
4. Runs `Vc108AuditionCli` for each pair/level.
5. Independently measures emitted WAV loudness/peak with FFmpeg.
6. Writes case scorecards, aggregate JSON, and a Markdown index.
7. Exits nonzero if any aggregate acceptance condition fails.

The output directory must be outside the source checkout. This keeps generated source audio, native binaries, and WAVs out of the tracked repository.

### 29.3 CLI validation

The CLI requires `48 kHz` source WAVs and usable V3 analysis. It checks decoded PCM identity and duration agreement before planning.

It requests a no-stem-preferred portfolio. It materializes the selected plan, writes region PCM, compiles the frozen recipe, and applies `ScriptExecutionGuard`.

The dry preference is central to interpreting the evidence. A C3/F3-like selected recipe can execute through an EQ/native approximation rather than real separated stems.

### 29.4 Case artifacts

| File | Meaning |
| --- | --- |
| `portfolio.json` | Ranked/decorated core portfolio and reports |
| `plan.json` | Materialized transition plan |
| `script.contract.json` | Serialized core script contract |
| `script.json` | Host-adapted script and asset identities |
| `out.f32`, `in.f32` | Materialized dry source-region PCM |
| `transition.wav` | Native rendered transition |
| `probe.script.json` | Same host script with acoustic-probe mode |
| `probe.json` | Native per-window probe output |
| `scorecard.json` | Selection, timing, metrics, and evidence classification |
| `cli.log`, `render.log`, `probe.log` | Process receipts and diagnostics |

The host adapter converts contract rack fields into native JSON names. For example, tempo-ramp `startFrame` and `endFrame` become `rampStartFrame` and `rampEndFrame`.

### 29.5 Native probe calculation

`renderAcousticProbe()` resets/prepares its renderer, prerolls as needed, and accumulates windows of approximately `100 ms`.

It measures each deck's dry RMS, vocal tap RMS, filtered sub-bass RMS, and kick onset magnitude. It measures the summed output with K-weighting and a true-peak detector.

It compensates window assignment for limiter and detector latency. The deck taps and delayed master must refer to corresponding mix time.

The short-window K-weighted value is used as the verifier's energy feature. It is not identical to a full gated, integrated EBU R128 program measurement.

### 29.6 Host evidence masking

The native packed ABI lacks isolated dry-run singers, summed bass comparison, precise kick lag, harmonic roughness, and pre-transition baseline in the exported host run.

The CLI therefore marks G1, G2, G3, G5, and G6 unmeasured in its outer score. It retains the inner native verifier report for technical inspection.

If observed G4 fails, the case verdict is `FAILED`. If observed G4 passes but those other gates remain unmeasured, the case verdict is `INCOMPLETE_EVIDENCE`.

This prevents simulation-derived or analysis-derived values inside a report from masquerading as six measured native gates.

### 29.7 Acceptance definitions

The suite evaluates separate conditions:

- **Rendered-audio integrity:** finite samples, no clipping, zero exit-gate violations, and native/WAV true peaks at most `-0.95 dBTP`.
- **Owner bridge:** three owner cases use family 6, an approved bridge technique, a vc108 rack, and no classic fallback.
- **Festival character:** at least `90%` of the four targeted Festival cases avoid the simple technique set.
- **Organic preservation:** both targeted Subtle organic cases meet their minimum safe-exit floor.
- **Observed native gates:** no case fails an actually observed gate.

The first four conditions can pass while the fifth fails. The aggregate `passed` value is the conjunction of all conditions.

### 29.8 Unit tests for the harness

`tools/test_run_vc108_golden_suite.py` tests acceptance logic and canonical case construction. It does not render the full suite itself.

Its import path also imports fixture-generation code, which requires NumPy. A Python import failure is different from a failing rendered-audio acceptance condition.

The retained release transcript records an initial missing-NumPy failure for this Python unit invocation. The APK build's later success did not retroactively pass that command.

**Source anchors:** [suite driver](../tools/run_vc108_golden_suite.py), [CLI](../djmix-analysis/src/main/kotlin/com/music/bitchord/djmix/analysis/cli/Vc108AuditionCli.kt), [host build helper](../tools/audition/build_host_renderer.sh), [harness unit tests](../tools/test_run_vc108_golden_suite.py), [native probe](../native/loopmix/loop_mix_renderer.cpp).

## 30. Measured vc108 results

### 30.1 JVM and Android unit reports

The documentation pass re-read the retained XML files. These totals match the delivery receipt:

| Task / retained report scope | Suites | Tests | Failures | Errors | Skipped |
| --- | ---: | ---: | ---: | ---: | ---: |
| `:djmix-core:jvmTest` | 30 | 224 | 0 | 0 | 0 |
| `:shared:jvmTest` | 101 | 727 | 0 | 0 | 0 |
| `:djmix-analysis:test` | 6 | 29 | 0 | 0 | 0 |
| Selected `:app:testDevDebugUnitTest` suites | 8 | 44 | 0 | 0 | 0 |

The app total represents the selected eight vc108 suites. It is not a claim that every app unit test ran.

Those suites cover overlap safety, execution policy, store contracts, heavy locking, lane scheduling, exact stem windows, truthful status, and preparation taste/policy.

### 30.2 Native and static checks

The retained receipt reports seven passing C++ binaries:

- `vc108_dsp_test`, including `44.1/48 kHz` cases.
- `vc105_dsp_probe_test`.
- `dj_fx_test`.
- `true_peak_limiter_test`.
- `wet_fx_hpf_test`.
- `phrase_isolator_test`.
- `completed_fade_exit_gate_test`.

It also reports zero audio-thread allocation-lint violations. These runs are retained evidence, not newly executed measurements from writing this document.

### 30.3 Release build and audit

The first recorded release build failed in R8 with a `1536 MiB` heap. The successful retry used `2304 MiB` and `512 MiB` metaspace, with one Gradle worker.

The successful command exited zero. `audit-apk.sh` then reported `APK OK`, correct package/version, expected bundled assets, signature checks, one ORT runtime, no QNN/vendor libraries, and native/page alignment checks.

The build transcript still contains SDK XML and Kotlin metadata diagnostics. A successful exit does not erase those warnings/diagnostics or establish that every optional toolchain path is healthy.

The documentation pass rehashed the APK. Its size and SHA-256 still match section 1.

### 30.4 Full twenty-one-case scorecard

The following values are retained from `/tmp/vc108-golden-audition/index.md`. Dip/spike values are positive magnitudes in LU. `Incomplete` means measured energy passed while other native gates remained unmeasured.

| Pair | Level | Recipe | Executed technique | Candidates | Native dBTP | WAV dBTP | Dip / spike LU | Native verdict |
| --- | --- | --- | --- | ---: | ---: | ---: | ---: | --- |
| 86 E major → 126 C# major | Subtle | S4 | `DUB_ECHO_FREEZE` | 2 | -3.26 | -3.30 | 1.30 / 0.01 | Incomplete |
| 86 E major → 126 C# major | Club | C2 | `POLYRHYTHMIC_ECHO_LOCK` | 3 | -3.33 | -3.40 | 5.73 / 5.33 | Failed |
| 86 E major → 126 C# major | Festival | C2 | `POLYRHYTHMIC_ECHO_LOCK` | 2 | -3.33 | -3.40 | 5.73 / 5.33 | Failed |
| EDM 128 → 128 | Subtle | S1 | `VELVET_BLEND` | 3 | -2.69 | -2.80 | 0.26 / 3.10 | Incomplete |
| EDM 128 → 128 | Club | S3 | `SPLIT_MID_SWEEP` | 3 | -1.63 | -1.60 | 0.90 / 5.27 | Failed |
| EDM 128 → 128 | Festival | F12 | `BASS_TRADE` | 3 | -1.78 | -1.90 | 3.23 / 4.56 | Failed |
| House 124 → 126 | Subtle | S1 | `VELVET_BLEND` | 3 | -2.95 | -3.50 | 1.80 / 2.10 | Incomplete |
| House 124 → 126 | Club | C5 | `FILTERED_LOOP_EXTEND` | 3 | -5.22 | -5.60 | 0.13 / 2.54 | Incomplete |
| House 124 → 126 | Festival | F3 | `GROOVE_TRADE` | 3 | -6.24 | -6.10 | 1.60 / 2.40 | Incomplete |
| Dubstep/future bass 140 → 150 | Subtle | S4 | `DUB_ECHO_FREEZE` | 2 | -2.57 | -2.60 | 0.00 / 9.02 | Failed |
| Dubstep/future bass 140 → 150 | Club | C2 | `DUB_ECHO_FREEZE` | 3 | -2.57 | -2.60 | 0.00 / 8.11 | Failed |
| Dubstep/future bass 140 → 150 | Festival | C2 | `DUB_ECHO_FREEZE` | 3 | -2.57 | -2.60 | 0.00 / 8.11 | Failed |
| Pop vocal 118 → 120 | Subtle | S1 | `VELVET_BLEND` | 3 | -5.42 | -5.00 | 0.30 / 1.30 | Incomplete |
| Pop vocal 118 → 120 | Club | S3 | `SPLIT_MID_SWEEP` | 3 | -4.70 | -3.60 | 0.00 / 2.80 | Incomplete |
| Pop vocal 118 → 120 | Festival | F3 | `GROOVE_TRADE` | 3 | -4.40 | -4.40 | 2.33 / 3.29 | Incomplete |
| R&B 92 → 94 | Subtle | S1 | `VELVET_BLEND` | 3 | -7.20 | -7.00 | 3.47 / 2.98 | Incomplete |
| R&B 92 → 94 | Club | C5 | `FILTERED_LOOP_EXTEND` | 3 | -6.81 | -6.80 | 4.12 / 2.96 | Incomplete |
| R&B 92 → 94 | Festival | F3 | `GROOVE_TRADE` | 3 | -6.81 | -6.90 | 4.91 / 2.87 | Failed |
| Acoustic ballad 78 → 80 | Subtle | S1 | `VELVET_BLEND` | 3 | -11.88 | -11.50 | 11.90 / 2.49 | Failed |
| Acoustic ballad 78 → 80 | Club | C5 | `FILTERED_LOOP_EXTEND` | 3 | -11.88 | -11.50 | 12.21 / 2.42 | Failed |
| Acoustic ballad 78 → 80 | Festival | F3 | `GROOVE_TRADE` | 3 | -11.88 | -11.50 | 14.28 / 2.33 | Failed |

Every row passed the suite's WAV integrity/peak condition. The highest retained WAV true peak is `-1.60 dBTP`.

### 30.5 Aggregate interpretation

| Acceptance condition | Result |
| --- | --- |
| Rendered-audio integrity and peak safety | Pass, 21/21 |
| Owner family-6 bridge without classic fallback | Pass, 3/3 |
| Targeted Festival non-simple character | Pass, 4/4 |
| Targeted Subtle organic exit-floor preservation | Pass, 2/2 |
| Observed native acoustic gate acceptance | Fail; 11 failing cases |
| Complete six-gate native proof | Not established |
| Physical-device vc108 listening acceptance | Not established |

The correct overall golden-suite result is **FAIL**. Passing build, unit, and packaging checks does not change that value.

## 31. Implemented boundaries and open work

This section distinguishes real shipped code from optional or incompletely connected capabilities. It describes the snapshot; it does not start another implementation task.

| Capability | What exists | Boundary at vc108 |
| --- | --- | --- |
| Native acoustic provider | Separate-candidate Kotlin/JNI provider helper | Inspected production planner requests use the default simulation |
| Native acoustic report | Per-deck taps and master energy/peak | Packed ABI lacks summed bass, onset timestamps/lag, and roughness |
| Six-gate verification | Gate map, metrics, unavailable set, repairs | Core passing verdict can coexist with unavailable gates |
| Set-arc lookahead | `upcomingTracks` summaries and score adjustment | Production source scan found no populated request argument |
| Lyric phrase source | Nullable source on `TrackAnalyzer`; LRC parser | No production assignment found for that optional enrichment source |
| Beat verifier | Interface, model-path hook, consultation/logging | No automatic application of replacement beats in the inspected consultation |
| Stem VMR evidence | Extraction helper and data shape | No claim that every live pair invokes the helper |
| Turbo separation | Tier/specification and quality fallback | Turbo weights remain unpinned and undelivered in the specification |
| GPU EP verification | Numerical/timing probe helper and blacklist | No proven integrated GPU separation path |
| QNN acceleration | Guarded/dormant interfaces and registry metadata | Runtime/vendor libraries absent from audited APK |
| LR4 processing | Real four-band prepared isolator | Current bass-swap envelope still drives existing low shelf |
| Enhanced tier | Precommit session build/promotion logic | No retained vc108 physical-device promotion proof |
| Golden native repair | Planner repair loop and independent native measurement | Recorded native failures were not repaired and reaccepted by this suite |
| Database perception marker | Additive column and default | Inspected analysis writer does not stamp completion |
| Data preservation | Additive normal migration | Exceptional failed-open recovery can delete/rebuild `djmix.db` |

### 31.1 Energy follow-up

The main measured audio gap is energy calibration. Acoustic fading outros show large dips. Dubstep/future-bass transitions show large spikes. The owner bridge's stronger modes show both.

Potential investigation areas include local baseline choice, source fade compensation, deck envelope normalization, and wet-return energy. These are hypotheses, not fixes established by the documentation pass.

A credible repair must preserve peak safety, phrase integrity, timing, and mode character. It also needs per-case native rerendering; a better simulated report is insufficient.

### 31.2 Device follow-up

The retained vc108 delivery does not include a physical-device install/listening run. It therefore leaves SCNet latency, live resource behavior, sink takeover, tier promotion, and listener acceptance unproven for that APK.

Host-native determinism narrows DSP uncertainty. It does not eliminate Android scheduling, decoding, memory, output-route, or lifecycle uncertainty.

## 32. Worked end-to-end execution

The following walkthrough follows a hypothetical valid live pair. It describes the implemented responsibilities, not a newly observed device run.

1. **Queue becomes known.** `CrossfadeController` identifies outgoing A and incoming B. The control path admits a generation.
2. **Sources remain identified.** Stream resolution and cache metadata preserve which recordings supply playback and analysis.
3. **Early warming starts.** Fast-I/O work requests relevant head/tail bytes when the source permits it.
4. **Analysis restores.** `TrackAnalyzer` loads matching cached results or schedules analysis. It publishes usable completeness and later updates.
5. **Full perception enriches.** When admitted, the worker calibrates vocals, snaps beats, measures bass/chroma, and classifies phrase roles.
6. **Selection ranks combinations.** The planner evaluates recipe/placement alternatives under level, capability, structure, and integrity policy.
7. **Choreography decorates.** Enabled vc108 logic adds a technique, bridge/ramp strategy, bass decision, and phrase-release behavior.
8. **Verification runs.** The request's provider produces evidence. Without a supplied native provider, this stage uses envelope simulation.
9. **Repair is bounded.** At most two repair passes update a candidate. Candidates that still fail are rejected.
10. **Plan freezes.** Plan ID, generation, cues, duration, and recipe identity become the preparation contract.
11. **Regions materialize.** The worker decodes or reuses source PCM covering knots, preroll, overlap, and release tails.
12. **Coverage validates.** Missing source span triggers retry/refusal rather than optimistic renderer readiness.
13. **Tier 0 can build.** The reserved render lane prepares a same-plan dry variant where available.
14. **Stem work proceeds.** The shared heavy permit admits only needed sides and overlap windows. Cancellation remains cooperative.
15. **Geometry becomes concrete.** Region-relative frames and incoming phase qualification determine exact deck setup.
16. **Recipe compiles.** Anchors become automation lanes and optional vc108 rack settings. The guard checks the result against the plan.
17. **Native state prepares.** JNI installs decks, stems, envelopes, and rack data. Native preparation allocates all required render state.
18. **Current completion publishes.** Matching generation/plan checks permit readiness. A stale session is retired.
19. **An enhanced replacement may win.** Before commit, a completed Tier-1 session can replace the unconsumed safety choice.
20. **Commit closes the choice.** The state machine arms the selected session. Late enhancement no longer changes the running program.
21. **Sink preroll begins.** The outgoing precision sink starts native state early and performs the short takeover splice.
22. **Native audio executes.** Deck reading, stretching, stem/EQ lanes, filters, wet returns, loudness guard, and limiter generate one stereo stream.
23. **Incoming remains gated.** Its ordinary decoder prepares the continuation but cannot double the native incoming deck audibly.
24. **Handover arrives.** The incoming sink reveals ordinary playback at the prepared source/time boundary.
25. **Player ownership moves.** The service changes active/spare references, session facade, focus ownership, listeners, history, and queue bookkeeping.
26. **Resources retire.** Prepared losers close; running native readers drain before destruction; completed PCM/stem references clear.
27. **Evidence persists.** Detached execution context, transition history, optional capture, and ratings remain attached to the correct identity.
28. **The next pair starts.** The new active track becomes outgoing A for another preparation generation.

Every step has a refusal or invalidation possibility. The system remains correct only when later stages honor those outcomes and identities.

## 33. Debugging by symptom

| Symptom | Inspect first | Why |
| --- | --- | --- |
| Preparation dies halfway through the apparent lead | Queue stamp, build-start stamp, remaining lead, refusal reason | Distinguishes old shrinking-budget behavior from a real queue/build/arm deadline |
| Stems delay all mixes | Render/shared permits, executor names, PCM availability | Lane 0 must not wait on the stem permit; missing regions can still prevent a build |
| C3/C4/F3 selected but vocals remain | Actual variant, stem count, compiled stem lanes | A dry variant can retain the recipe identity |
| An outgoing word cuts | Source identity, lyric span, vocal curve, split availability, release coverage | Planner phrase advice alone does not prove full-stem execution |
| Bass disappears at the swap | `bassSwap`, measured per-beat bass, `LOW_DB` lanes, source arrangement | A bass trade can be wrong when only one deck has meaningful low end |
| Two kick grids clash after refusal | `PairOverlapSafetyPredicate` reasons and selected fallback | Failed native planning must not authorize unsafe unity-rate overlap |
| 86→126 starts abruptly | Positive 12 s approach, incoming hold, ramp-end knot | A negative preroll cannot replace the audible approach |
| Energy swells despite safe peak | Master energy windows and wet-return levels | Peak limiting does not normalize perceived energy |
| Fading outro has a deep hole | Local tail LUFS, integrated baseline, envelope compensation | The source fade and reference baseline both matter |
| Click at native takeover | Preroll, first frame, splice capture, decoded rendition | Late arm or source mismatch can defeat an otherwise smooth envelope |
| Incoming song repeats/skips at handover | Native handover track time and incoming decoder timeline | Gain continuity cannot repair a source-position discontinuity |
| User pause is undone at handover | Sticky pause state and focus-owner token | Delayed focus restoration must target the current player and respect user intent |
| New song shows previous move | Generation, plan ID, player epoch, retained/current projection | Presentation must not merge unrelated asynchronous snapshots |
| “Beat Locked” appears unexpectedly | Gate value, unavailable set, report source | A stamp does not independently establish a native kick-lag measurement |
| Phone runs out of memory during stems | Window lengths, duplicate sessions, stem arrays, model tensors, system admission | Shared input arrays do not eliminate native/model working sets |
| Model file exists but cannot run | Pinned hash, size, model shape, provider plan | A file path is not model verification |
| Database history disappears after an error | Failed-open recovery log and DB recreation | Normal additive migration and exceptional recovery have different behavior |
| Harness unit import fails | Python environment and NumPy import | Fixture imports require NumPy before tests can run |

### 33.1 Trace one identity

For a real bug, choose one generation and plan ID. Follow it through preparation, script compilation, renderer readiness, arm, running state, handover, and retirement.

Do not combine timings from a previous attempt with the current plan. Preserve the first causal refusal rather than only the final fallback label.

### 33.2 Debug at the responsible layer

A wrong recipe belongs to planning. A right plan with wrong frame mapping belongs to materialization/geometry. A correct script with bad samples belongs to rendering or source identity.

A correct native WAV with a broken phone handover points toward Android integration. An inaccurate badge belongs to execution-fact projection. These distinctions reduce speculative DSP edits.

## 34. Reproduction commands

These commands document repeatable entry points. They were not all rerun while writing this guide. Run Android builds and tests in the designated DVB checkout, not the PC mirror.

### 34.1 Inspect identity without changing it

```sh
cd /home/boxes/bitchord-mix
git remote get-url origin
git branch --show-current
git rev-parse HEAD
git status --short
sha256sum app/build/outputs/apk/prod/release/app-prod-arm64-v8a-release.apk
```

Do not reset or switch the checkout merely to make it resemble the snapshot. Existing dirty files and unrelated artifacts may belong to another task.

### 34.2 JVM and selected app tests

The SDK CMake directory must be on `PATH` for the host-analysis task in this environment. Use the installed SDK's actual CMake path.

```sh
export ANDROID_HOME=/home/boxes/android-sdk
export PATH="$ANDROID_HOME/cmake/3.22.1/bin:$PATH"

./gradlew :djmix-core:jvmTest :shared:jvmTest :djmix-analysis:test \
  :app:testDevDebugUnitTest \
  --tests com.music.bitchord.playback.djmix.PairOverlapSafetyTest \
  --tests com.music.bitchord.playback.djmix.MixExecutorPolicyAndSafetyTest \
  --tests com.music.bitchord.playback.djmix.store.DjmixStoreContractTest \
  --tests com.music.bitchord.playback.djmix.DjmixHeavyJobLockTest \
  --tests com.music.bitchord.playback.djmix.Vc108LaneSchedulerTest \
  --tests com.music.bitchord.playback.djmix.StemWindowExactTest \
  --tests com.music.bitchord.playback.djmix.MixStatusDescriberTruthfulnessTest \
  --tests com.music.bitchord.playback.djmix.PairPreparerTasteAndPolicyTest \
  --no-daemon --max-workers=1 \
  -Dorg.gradle.jvmargs="-Xmx1536m -XX:MaxMetaspaceSize=384m" \
  -Dkotlin.daemon.jvm.options="-Xmx768m"
```

The app filters describe the retained targeted scope. Module-wide JVM results and selected app results must still be reported separately.

### 34.3 Static audio-thread check

```sh
python3 tools/check_audiothread_alloc.py
```

### 34.4 Harness unit logic

Use a Python environment that already provides NumPy. Check the import explicitly before interpreting test results.

```sh
python3 -c 'import numpy; print(numpy.__version__)'
python3 -m unittest tools/test_run_vc108_golden_suite.py
```

This guide does not install dependencies globally or change the environment to hide a missing prerequisite.

### 34.5 Full synthetic golden audition

The suite also needs FFmpeg, a suitable C++ compiler, the JVM/Gradle toolchain, and the installed Android SDK used by the project.

```sh
python3 tools/run_vc108_golden_suite.py \
  --out /tmp/opencode/vc108-golden-audition
```

The retained run used `/tmp/vc108-golden-audition`. A new output path avoids overwriting that evidence.

The driver returns `1` for a failed aggregate scorecard. A nonzero result with emitted WAVs is not necessarily a renderer crash; inspect the acceptance JSON.

### 34.6 Host renderer only

```sh
tools/audition/build_host_renderer.sh \
  -o /tmp/opencode/vc108-host/loop_mix_renderer_ab_main
```

The helper compiles C++20 with `-O3 -fno-fast-math -ffp-contract=off`. Its sources include the production renderer and host JSON/WAV adapters.

Those flags improve deterministic comparability. They do not prove that Linux and Android have identical scheduling, floating-point libraries, or output hardware.

### 34.7 Signed release and audit

Signing requires the existing authorized local material. Do not copy keys into documentation, logs, or source control.

```sh
./gradlew :app:assembleProdRelease \
  --no-daemon --max-workers=1 \
  -Dorg.gradle.jvmargs="-Xmx2304m -XX:MaxMetaspaceSize=512m" \
  -Dkotlin.daemon.jvm.options="-Xmx512m"

AUDIT_EXPECTED_VERSION_CODE=108 \
AUDIT_EXPECTED_VERSION_NAME='1.10.1-mix+13' \
  ./tools/audit-apk.sh \
  app/build/outputs/apk/prod/release/app-prod-arm64-v8a-release.apk
```

Building the package is separate from installation or publication. None of these commands authorizes uninstalling an app, clearing device data, uploading a release, or pushing a branch.

## 35. Source navigation map

Paths are relative to the repository root. Links resolve from this document. Symbol names are more durable than line numbers when later documentation commits change line counts.

| Concern | Primary source / symbols |
| --- | --- |
| Application bootstrap | [BitChordApplication.kt](../app/src/main/java/com/music/bitchord/BitChordApplication.kt): `onCreate()` |
| Process AutoMix owner | [DjmixServices.kt](../app/src/main/java/com/music/bitchord/playback/djmix/DjmixServices.kt): hydration, epochs, retained contexts, ratings |
| Playback and player adoption | [PlaybackService.kt](../app/src/main/java/com/music/bitchord/playback/PlaybackService.kt): `createPairPreparer()`, `buildPlayer()`, `adoptPlayer()` |
| Source quality and recording choice | [SourceResolver.kt](../app/src/main/java/com/music/bitchord/data/sources/SourceResolver.kt): `requestForNow()`, `resolve()` |
| Cache and warming | [AudioCache.kt](../app/src/main/java/com/music/bitchord/playback/AudioCache.kt): `scheduleEarlyTransitionWarm()`, `ensureTrackCachedForLoop()` |
| Main transition coordinator | [CrossfadeController.kt](../app/src/main/java/com/music/bitchord/playback/CrossfadeController.kt) |
| Live preparation | [PairPreparer.kt](../app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt) |
| Decode/stem stages | [StemWindowPlanner.kt](../app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt) |
| Prepared renderer ownership | [PreparedSessionManager.kt](../app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt) |
| Work-lane separation | [DjmixHeavyJobLock.kt](../app/src/main/java/com/music/bitchord/playback/djmix/DjmixHeavyJobLock.kt) |
| Android analysis coordinator | [TrackAnalyzer.kt](../app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt): `computePerception()` |
| Bundled/downloadable models | [AutomixModels.kt](../app/src/main/java/com/music/bitchord/playback/smart/AutomixModels.kt), [models.json](../app/src/main/assets/models.json) |
| Beat inference | [BeatTracker.kt](../shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/BeatTracker.kt) |
| Vocal-presence inference | [VocalPresence.kt](../shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/VocalPresence.kt) |
| Vocal calibration and LRC | [VocalPhraseTracker.kt](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/analysis/VocalPhraseTracker.kt) |
| Beat micro-snap/verifier seam | [BeatGridSnap.kt](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/analysis/BeatGridSnap.kt) |
| Bass/chroma/roughness features | [PerBeatFeatures.kt](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/analysis/PerBeatFeatures.kt) |
| Structure and integrity windows | [TrackStructureAnalyzer.kt](../shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/structure/TrackStructureAnalyzer.kt) |
| Analysis adapters | [TrackAnalysisV3Mapper.kt](../shared/src/commonMain/kotlin/com/music/bitchord/playback/djmix/store/TrackAnalysisV3Mapper.kt) |
| Planner input and context | [PlannerInput.kt](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PlannerInput.kt) |
| Recipe/placement ranking | [PairPlanner.kt](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PairPlanner.kt) |
| Portfolio and repairs | [ArchetypeChoreographer.kt](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ArchetypeChoreographer.kt) |
| Tempo strategy | [TempoBridgePlanner.kt](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/TempoBridgePlanner.kt) |
| Acoustic gates | [AcousticMixVerifier.kt](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/AcousticMixVerifier.kt) |
| vc108 contracts | [Vc108Contracts.kt](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/Vc108Contracts.kt) |
| State/event/effect shapes | [MixContract.kt](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixContract.kt) |
| Pure control decisions | [MixMachine.kt](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt) |
| Timing constants | [MixMachineConfig.kt](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachineConfig.kt) |
| Effect execution | [MixExecutor.kt](../app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt) |
| Frozen geometry | [CanonicalGeometryBuilder.kt](../shared/src/commonMain/kotlin/com/music/bitchord/playback/djmix/CanonicalGeometryBuilder.kt) |
| Recipe compilation | [RecipeInterpreter.kt](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/RecipeInterpreter.kt) |
| Script checks | [ScriptExecutionGuard.kt](../djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/ScriptExecutionGuard.kt) |
| Native session construction | [LoopMixSession.kt](../app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixSession.kt) |
| JNI wrapper and retirement | [LoopMixRenderer.kt](../app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixRenderer.kt) |
| Native bridge | [loopmix_jni.cpp](../app/src/main/cpp/jni/loopmix_jni.cpp) |
| C++ deck/render loop | [loop_mix_renderer.cpp](../native/loopmix/loop_mix_renderer.cpp), [header](../native/loopmix/loop_mix_renderer.h) |
| vc108 signal processors | [vc108_fx_rack.h](../native/loopmix/vc108_fx_rack.h) |
| Sink splice/generation | [PrecisionAudioSink.kt](../app/src/main/java/com/music/bitchord/playback/audio/PrecisionAudioSink.kt) |
| Arm/timeline ports | [LoopMixPort.kt](../app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixPort.kt) |
| Non-native safety | [PairOverlapSafety.kt](../app/src/main/java/com/music/bitchord/playback/djmix/PairOverlapSafety.kt) |
| Recovery | [BailFallbackHandler.kt](../app/src/main/java/com/music/bitchord/playback/djmix/BailFallbackHandler.kt) |
| Model-provider resolution | [NpuSession.kt](../shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/NpuSession.kt) |
| Stem inference | [OrtStemEngine.kt](../shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/OrtStemEngine.kt) |
| Model pins and tiers | [StemModelStore.kt](../shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/StemModelStore.kt) |
| SQLite schema | [DjmixDatabase.kt](../app/src/main/java/com/music/bitchord/playback/djmix/store/DjmixDatabase.kt) |
| SQLite data access | [DjmixAnalysisStore.kt](../app/src/main/java/com/music/bitchord/playback/djmix/store/DjmixAnalysisStore.kt) |
| Committed user-visible facts | [CommittedExecutionDescriptor.kt](../shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/CommittedExecutionDescriptor.kt) |
| Diagnostic audio ownership | [MixCaptureOwner.kt](../app/src/main/java/com/music/bitchord/playback/djmix/MixCaptureOwner.kt) |
| Host case export | [Vc108AuditionCli.kt](../djmix-analysis/src/main/kotlin/com/music/bitchord/djmix/analysis/cli/Vc108AuditionCli.kt) |
| Golden acceptance | [run_vc108_golden_suite.py](../tools/run_vc108_golden_suite.py) |
| APK acceptance | [audit-apk.sh](../tools/audit-apk.sh) |

## 36. Glossary and units

| Term | Meaning in this guide |
| --- | --- |
| ABI | Native binary calling/data-layout contract; the APK packages `arm64-v8a` |
| AE3 | The application's engine-contract family, version `3.0.0` here |
| Arm | Commit a prepared session and schedule its execution boundary |
| Archetype | Musical technique/family attached to a plan |
| Beat grid | Estimated beat/downbeat timestamps on a source recording |
| Chroma | Twelve-bin pitch-class energy representation |
| Content hash | Identity of the audio/PCM copy described by analysis or an asset |
| DEX | Android's executable bytecode container |
| dB | Logarithmic ratio; amplitude uses `20 log10`, power uses `10 log10` |
| dBFS | Level relative to digital full scale; the exact measurement must specify peak or RMS |
| dBTP | Estimated true peak, including reconstructed between-sample peaks |
| Deck | Outgoing or incoming source and its prepared playback/DSP state |
| EP | ORT execution provider, such as CPU or an explicitly supported delegate |
| FFT | Fast Fourier transform used for spectral analysis |
| Frame | One time step across all audio channels; stereo contains two samples per frame |
| Frozen plan | Placement and identity that later compilation must preserve |
| Generation | Identity of one preparation/control attempt |
| Handover | Transfer from the native overlap to ordinary incoming-player playback |
| Head/tail analysis | Partial analysis focused on boundary regions |
| JNI | Java Native Interface connecting Kotlin/JVM calls to C++ |
| Knot | Mix-frame to source-position control point |
| LR4 | Fourth-order Linkwitz-Riley crossover arrangement |
| LU | Relative loudness difference in the verifier/report context |
| LUFS | Loudness relative to full scale; windowing/gating method matters |
| MIR | Music information retrieval: features and analysis used to understand musical content |
| Native PCM probe | Offline/worker render that measures prepared native output/taps |
| ORT | ONNX Runtime, used here to execute verified analysis/separation models |
| PCM | Pulse-code-modulated audio samples |
| Plan ID | Identity of one frozen transition plan |
| Player epoch | Identity of a player/controller lifetime |
| Portfolio | Up to three candidate transition plans |
| Preroll | Render/decode time before an audible anchor, used to warm processing state |
| QNN | Optional Qualcomm-oriented runtime path, dormant in the audited production configuration |
| Q | Filter quality factor controlling damping/resonance in the relevant filter formulation |
| Rack | Prepared collection of signal processors and settings |
| Recipe | Declarative transition steps, requirements, and variants |
| Render | Generate PCM from prepared source/automation state |
| SCNet | The pinned optional four-stem separation model family used by the stem layer |
| Source time | Position in the original recording |
| SSM | Self-similarity matrix comparing musical bars/features |
| Stem | Estimated component such as vocals, drums, bass, or other |
| SVF | State-variable filter |
| Tier 0 | Prepared dry safety variant |
| Tier 1 | Prepared enhanced variant eligible to replace Tier 0 before commit |
| True peak | Estimated reconstructed waveform peak rather than only stored sample maximum |
| VMR | Vocal-to-mix energy ratio |
| WAL | SQLite write-ahead logging |

**Version boundary:** this document ends at the inspected vc108 source and retained evidence. Later changes require a new source/artifact identity and corresponding verification results.
