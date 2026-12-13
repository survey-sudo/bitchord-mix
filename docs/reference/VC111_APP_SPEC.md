# BitChord Mix vc111 — version-bound application and AutoMix specification

> **Historical release snapshot (2026-12-05):** Bound to `vc111` (`1.10.1-mix+16`); superseded as current state and plan of record by [`/home/boxes/handoff/automix-mixer-is-the-player-spec-20261212.md`](/home/boxes/handoff/automix-mixer-is-the-player-spec-20261212.md) and `ship-integration`.

**Artifact:** `bitchord-mix-vc111-prod-release.apk`  
**Version:** `1.10.1-mix+16` / Android versionCode `111`  
**APK SHA-256:** `558aba9214cf322cab169809977a0c41b1a119fc07f76dc41dcb3acbed922e22`  
**Reference inspection:** 2026-12-05 UTC  
**Audience:** an agentic reviewer, maintainer, or engineer who needs to understand what this release actually does before proposing changes.

> Release position: the owner describes this APK as **“far from perfect but working.”** This is a reference for that working, imperfect version—not a claim that Festival musical quality, every source, every device, or every output route has passed acceptance.

This is one self-contained reference. It explains the application around AutoMix as well as the analysis, planning, preparation, native rendering, state, UI, storage, and recovery mechanisms that make AutoMix work. It does not restart an old masterplan, prescribe a replacement architecture, or authorize implementation, installation, cleanup, or release work.

## Contents

1. [Identity, provenance, and evidence rules](#identity)
2. [Product and user-facing application](#product)
3. [Repository and runtime architecture](#architecture)
4. [Startup, service, UI, and queue ownership](#ownership)
5. [Sources, stream resolution, and recording identity](#sources)
6. [Ordinary playback and audio outputs](#audio-output)
7. [AutoMix eligibility and configuration](#eligibility)
8. [Contracts, identifiers, units, and clocks](#contracts)
9. [Track analysis and musical perception](#analysis)
10. [Models: bundled, downloaded, staged, and dormant](#models)
11. [Planner routing: which engine actually decides](#planner-routing)
12. [ClubEngine musical construction and ranking](#clubengine)
13. [Catalog-ranking and Subtle routes](#catalog-planner)
14. [Recipe inventory and compilation](#recipes)
15. [Pair preparation, PCM coverage, and stem work](#preparation)
16. [Native verification and actual admission policy](#verification)
17. [MixMachine lifecycle and deadline behavior](#machine)
18. [Why the UI shows 25%, 45%, 65%, and 85%](#progress)
19. [Native takeover, live clocks, and handover](#native-playback)
20. [Concurrency, resource budgets, and cancellation](#concurrency)
21. [Seeking, remixes, upgrades, and interruption](#interaction)
22. [Failure, retries, fallbacks, and the vc111 decoder fix](#recovery)
23. [Player visuals, Inspector, diagnostics, and learning](#inspection)
24. [Persistence, downloads, integrations, and backup](#persistence)
25. [Verification evidence and remaining limits](#evidence)
26. [Reproduction commands and reviewer reading path](#reviewer)
27. [APK payload appendix](#payload)
28. [Source snapshot and glossary](#appendix)

<a id="identity"></a>
## 1. Identity, provenance, and evidence rules

### 1.1 The exact artifact

The owner's “latest 1:45 PM” label is resolved here by the APK checksum, not by guessing the timezone or trusting a reused filename. Earlier APKs in the conversation also used vc111. A versionCode alone cannot distinguish those builds.

| Property | Value / evidence |
|---|---|
| Local APK | [bitchord-mix-vc111-prod-release.apk](/home/boxes/bitchord-mix/app/build/outputs/apk/prod/release/bitchord-mix-vc111-prod-release.apk) |
| Owner-supplied download URL | [Selected vc111 APK](https://user-preview-i6ntoifsmujtcfezbjbk5rs32e.onboxes.dev/home/boxes/bitchord-mix/app/build/outputs/apk/prod/release/bitchord-mix-vc111-prod-release.apk) — the local bytes were inspected; continued availability of this preview URL was not tested |
| File size | `51,515,799` bytes |
| Application ID | `com.music.bitchord.loopfix` |
| Version name | `1.10.1-mix+16` |
| Version code | `111` |
| Minimum / target SDK | `26` / `36` |
| Compile SDK reported by package | `36` |
| Native ABI in APK | `arm64-v8a` only |
| Signature | One signer; APK Signature Scheme v2 and v3 verify |
| Signer certificate SHA-256 | `20c66ad6ab1a1d1f14f4b31966e8cb0cc591e39356687006989a6f2172e3fe4c` |
| Signer DN | `CN=BitChord loop fix, O=BitChord loop fix, C=US` |
| DEX | `classes.dex` and `classes2.dex`; combined uncompressed size `22,093,056` bytes |
| Native libraries | `14`, all under `lib/arm64-v8a/` |
| Alignment | Fresh `zipalign -c -P 16 4` succeeded; all `39` ELF `PT_LOAD` segments across those libraries satisfy the inspected 16 KiB alignment constraints |
| Recipe JSON assets | `28`; `20` have `enabled=true`, `8` have `enabled=false` |
| Neural-weight assets | `nirovi_int8.ort` and `syvenu.ort`; no `.onnx` or `.tflite` weights found under APK assets |
| Embedded companion APKs | None found |

The previous delivery reported **`APK OK`** from the repository audit. During preparation of this document, the APK hash, package identity, signature, ZIP alignment, ELF alignment, model hashes, recipe contents, and retained test XML were independently inspected. The complete audit script was not rerun as a fresh release operation here. Packaging checks are not listening tests.

### 1.2 Source identity is separate

The inspected checkout is [the BitChord repository](/home/boxes/bitchord-mix) at:

- Branch: `vc110`.
- HEAD: `db8452845ec34453905bd09f0eac48a6db6466f5`.
- Root source version settings: versionCode `111`, versionName `1.10.1-mix+16`, upstream base `v1.10.1`.
- There were `20` modified tracked files before this documentation change, plus existing untracked material.
- SHA-256 of `git diff --no-ext-diff --binary` at inspection: `ea1131e83d94548555080e7ce67cf651f892bb85fb6a5947b6767022e9e5c0e4`.

**That commit is the base of a dirty snapshot, not a reproducible source tag for the APK.** This document does not assert that every current source byte was used to build the selected binary. The tracked diff digest does not include untracked files or prove build provenance. The package/source relationship is stronger for the recipes: all `28` APK recipe JSONs matched the current app asset files byte-for-byte, and matched the current compiled `BundledRecipesJson` definitions semantically.

Sources: [build.gradle.kts:48](/home/boxes/bitchord-mix/build.gradle.kts:48), [AGENTS.md](/home/boxes/bitchord-mix/AGENTS.md), [BundledRecipesJson.kt:11](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/BundledRecipesJson.kt:11).

### 1.3 How to read factual claims

- **APK-observed:** bytes, manifest/badging, assets, native-library inventory, signature, and alignment of the checksum above.
- **Source-observed:** behavior traced in the inspected dirty checkout. Unless qualified otherwise, the implementation explanations below are in this category.
- **Retained execution evidence:** existing test XML and the supplied delivery/build history, not a new test run during documentation.
- **Owner observation:** the owner's description of operation and acceptance. It is not substituted for device telemetry.
- **Unverified:** actual behavior on the owner's phone, source-to-APK correspondence outside the checks above, and outcomes requiring network services, hardware, audio, or new tests.

Some comments and historical references are stale. The executable branch and its callers win over a comment. Two especially consequential examples are the old “single heavy-job lock” description and comments saying that a missing native probe refuses a session. Current render-lane scheduling and admission code do not implement those statements literally.

The canonical Anytype knowledge index could not be retrieved during this reference work because its local endpoint refused the connection. This file is **not synced to Anytype**. It does not claim to supersede unseen knowledge-base material or silently publish anything there.

<a id="product"></a>
## 2. Product and user-facing application

BitChord Mix is a consumer Android music application, not just an AutoMix demonstration. Its normal job is to browse music, construct and preserve a queue, resolve playable recordings, play them through Android or remote outputs, and keep the player, notification, lyrics, library, and integrations consistent. AutoMix is an optional transition system inside that application.

The repository's product standard is stronger than “no silence”: musical phrasing, cue selection, sustained blends, buildup/payoff, creative layering, stems, and tasteful effects matter. Festival is meant to be competent club-level DJing or better. A passive fade, emergency handover, or routine Subtle move is not evidence of that product goal being achieved. The owner's vc94 reference is a listening reference, not an instruction to restore old source wholesale.

Source: [AGENTS.md:7](/home/boxes/bitchord-mix/AGENTS.md:7).

### 2.1 Main application surfaces

The activity assembles tab destinations including Home, Explore, Search, Mixes/radio, and Library. Album, artist, and playlist detail pages are loaded through the view model's detail stack. Separate routes cover Settings, account/scrobbling, Sources, Listen Together, Wear OS, Equalizer, Replay, History, Discord, Spotify, Downloads, and Drive backup/device management.

The shared player presents the current song and transport, lyrics, and queue in responsive layouts. Settings add choices such as appearance, artwork/Canvas behavior, audio quality, normalization, output PCM, USB/bit-perfect behavior, crossfade and AutoMix, sleep timer, source behavior, and integrations. A setting's presence is not proof that a device or remote service supports it.

The application has no universal “everything runs through AutoMix” rule:

- Ordinary playback works with AutoMix off.
- Videos, repeat-one, party playback, active bit-perfect output, and version swaps exclude ordinary pair preparation in the inspected request builder.
- Cast playback has a different clock and speaker owner.
- Optional source servers and optional models can be unavailable without making the whole app meaningless.

Sources: [MainActivity.kt:3037](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/MainActivity.kt:3037), [MainActivity.kt:3587](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/MainActivity.kt:3587), [AppNavigator.kt:18](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/ui/navigation/AppNavigator.kt:18), [NowPlayingScreen.kt:854](/home/boxes/bitchord-mix/sharedUi/src/jvmSharedMain/kotlin/com/music/bitchord/ui/player/NowPlayingScreen.kt:854).

### 2.2 Navigation and Android entry points

`MainActivity` is exported and `singleTask`. The manifest accepts launcher/music-app requests, media play-from-search, supported YouTube Music and short links, text sharing, local audio `content:`/`file:` opens, and Listen Together invitations. Launcher icon alternatives are activity aliases pointing to the same activity; they are not separate player applications.

Orientation and size changes are handled without recreating the activity for the listed configuration changes. `uiMode` is deliberately excluded so theme changes may recreate it. This describes lifecycle configuration, not a visual-quality verdict for every screen size.

`AppNavigator` interleaves route entries with the detail stack by depth. Back removes whichever destination was opened last; it does not independently toggle many page flags. A detail view is also its loaded data, so it remains owned by the view model rather than being duplicated into the route stack.

Sources: [AndroidManifest.xml:149](/home/boxes/bitchord-mix/app/src/main/AndroidManifest.xml:149), [AndroidManifest.xml:298](/home/boxes/bitchord-mix/app/src/main/AndroidManifest.xml:298), [AppNavigator.kt:71](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/ui/navigation/AppNavigator.kt:71).

<a id="architecture"></a>
## 3. Repository and runtime architecture

### 3.1 Module responsibilities

| Area | Responsibility | Important boundary |
|---|---|---|
| `:app` | Android lifecycle, service, Media3 players/sinks, platform decoder, sources/auth, downloads, settings, Android UI glue, JNI | Owns Android effects and runtime resources |
| `:shared` | Shared data/model logic, analysis representations, geometry, playback policy, model/stem helpers, repositories | Common and JVM-shared code are not all pure Android-free algorithms |
| `:sharedUi` | Shared Compose screens and player surfaces, platform-host interfaces | Displays and dispatches actions; not the native audio callback |
| `:djmix-core` | Contracts, recipe registry/compiler, planner, acoustic verifier, pure MixMachine, taste model | Returns values/effects; does not directly drive ExoPlayer |
| `:djmix-render` | Host/JVM flag-bundle replay tooling | Not the phone's JNI audio renderer |
| `:djmix-analysis` | Standalone host analysis | Not an app/shared runtime dependency |
| Native implementation | PCM analysis/stretch, LoopMix rendering, exclusive/USB/DSD paths | Prepared and controlled from Kotlin; render callback must remain bounded |
| `tools/` | Audition, scorecard, telemetry, package and performance tooling | Host evidence is not automatically device or listening acceptance |

The settings file includes the shared/core/host modules. `:app` is included only with an existing Android SDK directory. TV and Wear module includes are commented out in this phone-build configuration. The selected APK contains no embedded Wear APK even though phone-side Wear support code is present.

Sources: [settings.gradle.kts:18](/home/boxes/bitchord-mix/settings.gradle.kts:18), [app/build.gradle.kts:331](/home/boxes/bitchord-mix/app/build.gradle.kts:331), [djmix-core/build.gradle.kts](/home/boxes/bitchord-mix/djmix-core/build.gradle.kts).

### 3.2 End-to-end ownership map

```text
Activity / shared Compose UI / Android media controls
                  |
       MediaController + session commands
                  |
          PlaybackService
       /         |          \
 source/cache   active + spare ExoPlayers    Cast / party / outputs
                    |
           CrossfadeController facade
                    |
      PrepCoordinator + TickEngine + drivers
                    |
            MixExecutor (one state owner)
                    |
     MixMachine.reduce(state, event) -> state + effects
                    |
        StartPrepare / PrepareRenderer / Arm / Start / Handover
                    |
       PairPreparer -> DefaultTransitionPlanSelector
                    |                 |
          decode / stems         PairPlanner routing
                    |                 |
       PreparedSessionManager <- frozen plan + recipe + geometry
                    |
         native LoopMixSession prepared off-thread
                    |
         LoopMixPort / sink takeover / native PCM rendering
                    |
         incoming player adoption and old-deck retirement
```

This is an ownership diagram, not a claim that the whole path is synchronous. Analysis, decoding, model acquisition, stems, renderer builds, UI state, and controller ticks proceed on different execution lanes.

### 3.3 “Multiple engines” is an ambiguous diagnosis

Several names survive across engine generations:

- `PairPlanner`, `ClubEnginePlanner`, and `ArchetypeChoreographer` are planning components with explicit precedence, not three audio renderers racing to start.
- `LoopMix.Plan` is a concrete playback/clock representation and also has historical planning helpers. Its existence does not mean it supersedes the selected frozen V1 plan.
- `TransitionPlanV1`, `TransitionScriptV1`, a legacy `ChoreoScript`, and a native session are different stages of one execution, not interchangeable proof of readiness.
- `CrossfadeController` remains a facade around extracted coordinators/drivers and also has classic/fallback responsibilities.
- A native prepared route and a non-native fade route both exist, but mode and availability policy decide which can execute.

There is architectural overlap and historical compatibility code. It would be inaccurate to say the codebase has no alternative paths. It would also be inaccurate to conclude that competing independent engines explain every failed build at 85%. The recorded decoder exception has a direct, separate cause described in [section 22](#recovery).

<a id="ownership"></a>
## 4. Startup, service, UI, and queue ownership

### 4.1 Process startup

`BitChordApplication` installs platform UI/player hosts and early stream hooks, restores the active authenticated session, initializes settings, and creates the process-level `DjmixServices`. It also initializes sources, caches, downloads, last-played state, bounded queue-context persistence, listening statistics, scrobble delivery, and model coordination.

Several slow opens run on background startup threads and are joined before startup completes. `DjmixServices` hydration is asynchronous: planning begins with a deterministic empty taste baseline rather than blocking startup on SQLite. `AutomixModels.install` runs after settings and independently starts bundled-model verification and optional-pack coordination.

The application installs an uncaught-exception handler that writes a private `last_crash.txt`, then delegates to the prior handler. Release logging is deliberately reduced: Android log stripping, Media3 logging control, and other logger configuration mean the absence of logcat chatter is not proof of successful execution.

Sources: [BitChordApplication.kt:84](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt:84), [BitChordApplication.kt:154](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt:154), [BitChordApplication.kt:185](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt:185), [DjmixServices.kt:143](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/DjmixServices.kt:143).

### 4.2 Service and controller

`PlaybackService` is the exported Media3 media-library/session service. Android Auto, media buttons, notifications, and the app UI can reach the service's media-session abstraction. The Compose side asynchronously binds a `MediaController` using a session token; it does not instantiate a second playback service just to show the player.

`PlayerState` exposes song, playing/loading/error state, position, duration, queue/index, repeat state, previous/next availability, and quality-upgrade state. Position has a separate stable holder so playhead updates do not invalidate all player state unnecessarily.

The Android source is configured with Media3 `1.11.0`. It uses active/spare ExoPlayers, custom sink/renderer integration, source resolution, and service-side adoption when a transition changes which player owns the session.

Sources: [AndroidManifest.xml:620](/home/boxes/bitchord-mix/app/src/main/AndroidManifest.xml:620), [PlayerConnection.kt:72](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlayerConnection.kt:72), [PlayerConnection.kt:104](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlayerConnection.kt:104), [PlaybackService.kt:2173](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:2173), [app/build.gradle.kts:364](/home/boxes/bitchord-mix/app/build.gradle.kts:364).

### 4.3 Track identity is not queue-entry identity

A recording/media ID can appear more than once in a queue. The UI/controller code carries queue-entry identity and queue tiers, not just media IDs. The preparation request distinguishes two adjacent occurrences of the same media item from a self-transition that would return to the same queue index.

The pair engine principally guards `(outTrackId, inTrackId, generation)` and `planId`. Queue occurrence and player epoch matter around that engine. A reviewer must not simplify all of these to “same title” or “same two IDs”; doing so can attach stale work to a new queue occurrence or player instance.

The queue has user/context/autoplay distinctions in its UI representation. Playback restoration and bounded-context persistence are separate from transient native sessions. A process can restore queue intent; it cannot restore a live native handle from a JSON snapshot.

Sources: [PlayerConnection.kt:31](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlayerConnection.kt:31), [PlayerQueue.kt:216](/home/boxes/bitchord-mix/sharedUi/src/jvmSharedMain/kotlin/com/music/bitchord/ui/player/PlayerQueue.kt:216), [PrepCoordinator.kt:1075](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:1075), [BitChordApplication.kt:211](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt:211).

<a id="sources"></a>
## 5. Sources, stream resolution, and recording identity

### 5.1 Source responsibilities

YouTube Music supplies the main browse/home/radio experience. `MusicSource` deliberately has a narrower scope: health, catalog search, and resolving one source track to an openable stream. A source is not required to implement home feeds, radio, or all YouTube library behavior.

`SourceStream` carries URL, expected format, request headers, below-request quality status, optional duration, and source configuration identity. `StreamRequest` distinguishes lossless, capped lossy bitrate, and best lossy. Network quality policy is evaluated for the current request rather than assumed from an old Wi-Fi/cellular state.

Configured user sources have priority ahead of JioSaavn and YouTube fallback according to source rank and stable ordering. Newly added sources use the addon HTTP/JSON protocol. Legacy custom modules can retain their QuickJS path; the retired seeded module kind is removed during initialization. JioSaavn is seeded but requires opt-in because matching may select another recording.

A notable source/comment distinction: comments discuss YouTube being disableable, but the inspected `sourcesForInit` implementation sets a stored disabled YouTube entry back to enabled at initialization. Describe that implementation rather than promising a persistent disabled state from the comment alone.

Sources: [MusicSource.kt:14](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/MusicSource.kt:14), [MusicSource.kt:66](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/MusicSource.kt:66), [MusicSource.kt:95](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/MusicSource.kt:95), [SourceKind.kt:58](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/SourceKind.kt:58), [SourceRegistry.kt:164](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/SourceRegistry.kt:164).

### 5.2 Source trust and resolution

The addon interface asks a configured server for a manifest/search/stream response. That is different from a legacy module fetching JavaScript for a QuickJS environment. Neither the presence of QuickJS in the APK nor the addon feature description establishes the security of every third-party server/module; this reference is not a sandbox or network-security audit.

`SourceConfig` retains manifest policy such as download permission, quality options, addon-auth compatibility, and whether a lossless-capable output is required before contacting the addon. Source health separates unreachable from credential rejection. That difference matters: a server being down is not a reason to ask the listener to re-enter valid credentials.

`PlaybackService` resolves logical media URIs lazily through a resolving data source and feeds its cache/data-source stack. The source dependency declarations include InnerTubeX, NewPipe-based extraction, OkHttp/Ktor, QuickJS, and SMBJ. These are dependencies, not guarantees that external catalog APIs remain stable.

Sources: [SourceRegistry.kt:34](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/SourceRegistry.kt:34), [MusicSource.kt:77](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/MusicSource.kt:77), [PlaybackService.kt:1706](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:1706), [PlaybackService.kt:2030](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:2030), [app/build.gradle.kts:428](/home/boxes/bitchord-mix/app/build.gradle.kts:428).

### 5.3 The audible recording and the analyzed recording can differ

The app can begin on one rendition and later audition/upgrade to another source or quality. Duration, title/artist matching, version alignment, cache keys, and analysis provenance are therefore correctness concerns—not mere display metadata.

For source URIs, `TrackAnalyzer.analysisUriFor` may resolve a matching YouTube Opus analysis copy. It can temporarily analyze the playback source provisionally while that canonical match is pending. Explicitly picked addon rows are treated differently and can return no analysis URI on this path. Local audio does not require that source-matching detour.

Producer provenance records the selected analysis copy where available. The content fingerprint logic shown here includes rendition key/length or local file path/size/mtime, then hashes a fingerprint. That is not the same thing as hashing every original compressed audio byte. `preparedPcmSha256`, by contrast, hashes exact prepared Float32 sample bits for retained diagnostic identity.

**Reviewer implication:** a model hash and a correct media ID do not prove that beat positions from another master align to the PCM currently playing. Follow rendition provenance, duration checks, and the actual decoded windows.

Sources: [AppSettings.kt:396](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/settings/AppSettings.kt:396), [MusicSource.kt:31](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/MusicSource.kt:31), [TrackAnalyzer.kt:1484](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:1484), [TrackAnalyzer.kt:1533](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:1533), [PairPreparer.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt).

<a id="audio-output"></a>
## 6. Ordinary playback and audio outputs

### 6.1 Normal path versus native transition path

Ordinary playback decodes through Media3 and the app's renderer/sink stack. The service can construct active and spare players, apply per-deck filters and loudness behavior, and replace the session player at handoff. The native mix temporarily takes over output with prepared PCM; it is not just a UI timer moving two faders on independently clocked streams.

The project includes FFmpeg fallback integration, PCM-format handling, stretch, DSD/DST, exclusive, and USB native libraries. Presence of a library proves inclusion, not successful playback of every format through every device route.

The current initial settings include PCM16 output, loudness normalization on, normalization skipped on the phone speaker, equalizer off, skip-silence off, preferred USB off, and bit-perfect mode off. Persisted settings can differ. AutoMix and other processing inherently change samples; “lossless source” does not mean “bit-exact mixed output.”

Sources: [PlaybackService.kt:2471](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:2471), [PlaybackService.kt:4565](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:4565), [PlaybackService.kt:8144](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:8144), [AppSettings.kt:322](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/settings/AppSettings.kt:322).

### 6.2 Bit-perfect and USB

The bit-perfect subsystem has route/format validation and direct/exclusive output paths. The Android 14 mixer transport requests an appropriate USB path and uses unity software volume with DAC-owned volume. Direct USB may require a warning when no controllable volume exists; the initial `usbAllowFixedVolume` preference is false. Conversion for a limited DAC is also off initially.

Active bit-perfect output excludes ordinary AutoMix preparation. This is coherent: an output cannot both promise untouched samples and simultaneously apply two-deck stretching, filters, stems, and loudness automation. The actual sink/route status matters more than the user's requested preference.

The sink implementation can release direct/exclusive resources during long pauses and preserve resumption state. Route changes, write failures, timestamp drift, and unsupported formats have explicit handling. No USB DAC, Bluetooth route, exclusive stream, or DSD device was exercised while writing this reference.

Sources: [MixerTransport.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/audio/bitperfect/MixerTransport.kt), [BitPerfectAudioSink.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/audio/bitperfect/BitPerfectAudioSink.kt), [AppSettings.kt:324](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/settings/AppSettings.kt:324), [PrepCoordinator.kt:1081](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:1081).

### 6.3 Remote output is not local native mixing

For Cast, the phone retains queue ownership while paused locally; the receiver owns audible playback and clock. The phone resolves an externally usable URL before handing it over. A receiver cannot resolve the app's logical `bitchord://` URI, read phone-private files, or necessarily send the request headers a source needs. Unsupported tracks are refused rather than assumed remotely playable.

Listen Together uses a server-clock anchor, sequence numbers, heartbeat/reconnect behavior, and party control policy. It is not the native LoopMix sink clock shared across several phones. Ordinary AutoMix pair preparation is disabled while `inParty` is true.

Sources: [CastPlayback.kt:47](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/cast/CastPlayback.kt:47), [ListenTogether.kt:131](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/listentogether/ListenTogether.kt:131), [PrepCoordinator.kt:1081](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:1081).

<a id="eligibility"></a>
## 7. AutoMix eligibility and configuration

### 7.1 Initial defaults, not the owner's current settings

| Setting | Initial source value |
|---|---|
| Fixed crossfade duration | `0` seconds |
| AutoMix (`smartFadeEnabled`) | `false` |
| DJ level | `SUBTLE` |
| Performance mode | `BALANCED` |
| Windowed stems | `true` |
| Stems enabled | `true` |
| NPU enabled | `false`, constrained by the disabled runtime gate |
| Learn from reactions | `true` |
| Inspector enabled | `true` |

Enabling AutoMix replaces a fixed-window-only decision with track-aware preparation. It does not require the fixed crossfade slider to be positive. `PrepRequest` has an `8.0` second constructor fallback, but the ordinary coordinator request supplies the configured positive fade or its `6.0` second `DEFAULT_SMART_FALLBACK_SECONDS`. Do not infer the live fallback value from the data-class default alone.

Sources: [AppSettings.kt:287](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/settings/AppSettings.kt:287), [CoordinatorTiming.kt:32](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/CoordinatorTiming.kt:32), [PrepCoordinator.kt:1104](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:1104).

### 7.2 Pair request gates

The normal preparation request returns null when:

- AutoMix is disabled.
- Listen Together is in a party.
- Bit-perfect output is active.
- A recording/version swap is active.
- Repeat mode is repeat-one.
- There is no current item or valid next queue index.
- The transition would target the same queue occurrence.
- Either item is video-origin.

Distinct queue occurrences with the same media ID can still form a valid pair. Durations are obtained from live/queued metadata or analysis fallbacks. The sample rate comes from the current loop port when known, otherwise `48,000` Hz. Album adjacency is calculated from metadata and supplied as policy input; it is not simply ignored to force an overlap.

If the machine has already admitted preparation and the adapter cannot construct a request, it reports a typed terminal outcome rather than silently leaving the machine in PREPARING.

Source: [PrepCoordinator.kt:196](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:196), [PrepCoordinator.kt:1075](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:1075).

### 7.3 DJ levels have more than one enforcement layer

Core level parameters are:

| Level | FX depth | Maximum simultaneous FX | Max incoming skip | Show bias | Declared max stretch |
|---|---:|---:|---:|---:|---:|
| Subtle | `0.60` | `1` | `0 s` | `-0.10` | `0.04` |
| Club | `0.85` | `2` | `32 s` | `0.00` | `0.09` |
| Festival | `1.00` | `3` | `64 s` | `0.10` | `0.12` |

These values are not the complete algorithm. Recipe requirements, ClubEngine choreography, physical geometry qualification, classic-player speed guards, FX guards, and compiler mode checks add their own constraints. In particular, the generic ExoPlayer beatmatch helper has a separate ordinary rate clamp, and the prepared native geometry is not identical to that helper.

Source: [EngineVersion.kt:17](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/EngineVersion.kt:17), [CrossfadeController.kt:113](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/CrossfadeController.kt:113).

<a id="contracts"></a>
## 8. Contracts, identifiers, units, and clocks

### 8.1 Important value types

| Type / owner | What it means | What it does not prove |
|---|---|---|
| `TrackAnalysis` | App/shared analysis for a track in source seconds, with optional evidence and provenance | That a particular renderer exists |
| `TrackAnalysisV3` | Core planner's versioned projection of musical evidence | That all optional perception fields were measured |
| `SongMap` / structure | Musical sections, phrases, boundaries, and related structure | Perfect human-level verse/chorus judgment |
| `PlannerRequest` | Pair evidence, mode, history, exclusions, positions, optional probe and lookahead | An accepted execution |
| `TransitionPlanV1` | Frozen pair identity, timing, geometry, recipe, stems, choreography, verification | Decoded PCM, completed stems, or READY |
| `RecipeV2` | Recipe schema/requirements and normal/no-stem declarative steps | That a recipe is enabled or selected in this mode |
| `LoopMix.Plan` / clock | Concrete source/loop/tempo/handover representation | A second independent final decision |
| `RenderGeometryV1` | Exact deck setup and frame/source geometry for compilation | A native handle or successful takeover |
| `AudioRegionRef` / `LoopRegion` | Region identity/span or actual decoded stereo buffers and their start | Coverage of every point the plan needs |
| `StemSet` / `StemRegionRef` | Separated channels and their exact source window/rate | That every required deck/stem is available |
| `TransitionScriptV1` | Compiled automation/rack/region description | That the native renderer has prepared or started |
| `PreparedPair` | Background preparation snapshot; can contain plan, PCM, stems, script, session | Equality with MixMachine READY |
| `LoopMixSession` | Prepared native execution plus clock/ports and ownership | That it is attached, audible, or handed over |
| `MixState` / `MixUiState` | Execution lifecycle / pure UI projection | An acoustic listening judgment |

The engine contract version remains `3.0.0` in inspected source. Android versionCode `111`, engine semantic version, analysis schema, recipe schema, and database schema are different namespaces.

Sources: [TrackAnalysis.kt:27](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/TrackAnalysis.kt:27), [TransitionPlanV1.kt:27](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/TransitionPlanV1.kt:27), [TransitionScriptV1.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/TransitionScriptV1.kt), [EngineVersion.kt:5](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/EngineVersion.kt:5).

### 8.2 Frozen plan essentials

`TransitionPlanV1` includes:

- `planId`, `generation`, outgoing/incoming track IDs and titles.
- DJ level and geometric arrangement (`LOOP`, `BRIDGE`, or `STRAIGHT`).
- `frozenExitMs`, `frozenEntryMs`, `swapDownbeatMs`, overlap duration, and bar duration.
- Tempo knots with mix time, source position, BPM, and optional exact seconds.
- Recipe identity, name, description, parameter values, required stems, and no-stem availability.
- Placement reasons, at most three score summaries, taste adjustment, and last-resort status.
- Later eligible phrase and last-phrase downbeat hints.
- Key/pitch information, optional choreography, and acoustic report.

Construction validates schema `1`, nonnegative generation/entry/exit/overlap, positive bar duration, and at most three top scores. Runtime callbacks additionally compare pair, generation, and plan identity. These checks protect against stale work; they do not all establish musical suitability.

### 8.3 Keep the timelines separate

| Quantity | Domain |
|---|---|
| Analysis beat/section times, `LoopRegion.start` | Original track seconds |
| Plan entry/exit and core spans | Track milliseconds unless explicitly a mix offset |
| Mix automation time | Seconds or milliseconds relative to the transition timeline |
| Native positions | Frames at the declared sample rate |
| Media3 source position | Track microseconds/milliseconds |
| Build/deadline elapsed time | Monotonic elapsed milliseconds |
| Sink observation reference | Nanoseconds from a monotonic clock |
| History timestamps | Persistent wall-clock time where specified |

A loop can replay a source interval while a separated vocal continues on another source clock. A tempo approach changes the mapping between track position and mix time. A limiter adds output latency. Therefore `frozenExit + elapsed wall time` is not a universal way to recover every deck position.

<a id="analysis"></a>
## 9. Track analysis and musical perception

### 9.1 Analysis ownership and readiness

`TrackAnalyzer` owns per-track in-memory results, running/cancelled/failed/stalled tracking, model/session helpers, cache restoration, source resolution, and analysis-update notifications. `analysisFor` returns a default record when no result exists. `TrackAnalysis.isUsable` is exactly `status == "ready" && bpm > 0`; that is the admission definition of a usable record, not a guarantee of a strong beat grid or accurate structure.

The analysis has `none`, `head`, and `full` quality vocabulary. Core preparation projects completeness into `AnalysisLevel`, including `HEAD_TAIL`/`FULL` where available. Missing optional arrays remain missing evidence; metadata BPM alone does not manufacture grid confidence.

Updates are event-driven through a shared flow. The pipeline can first publish a usable provisional grid/head result, then replace it with a fuller result. A pair may start planning before all whole-track structure has finished; the live service explicitly passes `fullPreferredWaitMs = 0L`.

Sources: [TrackAnalysis.kt:184](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/TrackAnalysis.kt:184), [TrackAnalyzer.kt:313](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:313), [TrackAnalyzer.kt:635](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:635), [PlaybackService.kt:2430](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:2430).

### 9.2 Two-pass analysis shape

The whole-track pipeline is organized around:

1. **Opening/grid-ready work.** Decode an opening mono window, run the beat tracker and lightweight features, and publish an intermediate result.
2. **Whole-track enrichment.** Read broader audio, derive features, share a mel spectrogram between beat/downbeat and vocal-presence inference where supported, and construct/update musical structure.
3. **Optional boundary vocal refinement.** Publish/store baseline readiness first, then allow bounded stem-based evidence to refine boundary vocals without owning initial readiness.

For the shared whole-track spectrogram path, source limits include tracks up to `480` seconds, `22,050` Hz analysis input and `50` frames/s features. The implementation releases its mono PCM before the model passes on that spectrogram. Longer/other paths use the pipeline's bounded window handling rather than assuming one unlimited tensor.

There is no UMX separation in the main whole-track analysis pass described by this pipeline. UMX belongs to render/stem work. Performance phrases in source comments, such as quick grid readiness or thread-speed benefits, are design/retained claims—not new measurements made for this document.

Sources: [WholeTrackPipeline.kt:193](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/WholeTrackPipeline.kt:193), [WholeTrackPipeline.kt:530](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/WholeTrackPipeline.kt:530), [TrackAnalyzer.kt:550](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:550).

### 9.3 Evidence consumed by planning

The analysis contract can carry:

- BPM, beat interval, confidence, head/tail/whole-track beat grids, downbeats, meter, and phrase boundaries.
- Global/head/tail key and key confidence.
- Audible start, pickup, intro end, content end, outro start, and mix candidates.
- Broadband and low-band energy curves, level windows, vocal probability/masks/windows, and instrumental windows.
- Syvenu vocal presence at `50 fps`.
- Per-beat sub-bass RMS and twelve-bin chroma.
- Phrase-role spans, synced lyric spans, safe-exit floor, recommended incoming cue, and breath pockets.
- Loud-section p90 K-weighted loudness, separate from a crude peak or whole-track average.
- Producer/source/model provenance.

These fields have defaults for compatibility. Empty chroma, unknown breath pockets, a fallback meter, or missing loudness are not equivalent to measured neutral values. A reviewer should distinguish a field's existence from its producer having run on the current recording.

Source: [TrackAnalysis.kt:42](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/TrackAnalysis.kt:42).

### 9.4 Structure, lyrics, and stems are wired—but conditional

The service installs a lyric phrase provider on the analyzer. It obtains timed lyric lines for queued tracks; sufficiently word-synced lines become phrase intervals, otherwise line timing is parsed into LRC-based phrase spans. Lyric absence or timeout leaves less evidence; it does not turn text into measured audio.

`TrackAnalyzer` constructs an `OrtStructureModel` from app-private directories and passes that provider into `WholeTrackPipeline`. The separate structure analyzer can also consult the model. Thus “there is no structure-model hook” would be wrong. But no structure-model weight is in this APK, and the default managed model pack does not list one. Its neural path depends on a separately staged, compatible file. Without it, the DSP/structure path still operates.

The whole-track pipeline receives a real boundary-stem separation callback. Boundary refinement checks model readiness, thermal state, exact channel/rate/window coverage, and four-stem shape before measuring its vocal curve.

Sources: [PlaybackService.kt:774](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:774), [PlaybackService.kt:2336](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:2336), [TrackAnalyzer.kt:225](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:225), [TrackAnalyzer.kt:428](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:428), [OrtStructureModel.kt:515](/home/boxes/bitchord-mix/shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/structure/OrtStructureModel.kt:515).

### 9.5 Stem-informed perception

During preparation the service calls `separateTwoStage` when stems and memory permit. Stage A uses the vocal model; Stage B uses SCNet. `onSeparatedStem` is assigned to the current preparer's callback, so intermediate separated evidence can update vocal perception instead of waiting silently for the final stage.

`noteSeparatedStem` updates only a matching live pair. Vocal-to-mix evidence and a breath map can replace coarse vocal assumptions. With a suitable four-stem set and enough beats, drums/bass refine the grid. Meter is constrained to a sensible range and downbeat phase is kept within that meter.

This is an actual caller chain in source, not proof that Stage B ran on the owner's device or that its separation sounded good. That requires model/device/runtime evidence.

Sources: [PlaybackService.kt:2394](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:2394), [PlaybackService.kt:2443](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:2443), [PairPreparer.kt:755](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt:755).

<a id="models"></a>
## 10. Models: bundled, downloaded, staged, and dormant

### 10.1 What is actually bundled

| Role | File | Bytes | APK SHA-256 |
|---|---|---:|---|
| Beat/downbeat | `nirovi_int8.ort` | `7,948,784` | `7454d98ab6a88c0b7fe5e91c556b4766ebfabfe3d31ebd61187a033fed489387` |
| Vocal presence | `syvenu.ort` | `2,349,304` | `1866a5955ed6b0e80f807cb49f56af530121064b8ea5322026566126eb3cd4f3` |

`AutomixModels` unpacks and verifies these assets asynchronously. First-use analysis can be offline once the bundled copies have been verified; an immediate request can still encounter the verification window. The analyzer has readiness-generation resubmission logic rather than assuming synchronous startup.

`BUNDLED_ASSETS_ACTIVE = false` is a misleading name if read alone: its documented purpose is to keep the optional-pack download/delete UI available. The model descriptors for Nirovi and Syvenu explicitly have `bundled=true`, and their bytes are in the APK.

Source: [AutomixModels.kt:73](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/AutomixModels.kt:73), [AutomixModels.kt:171](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/AutomixModels.kt:171), [TrackAnalyzer.kt:685](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:685).

### 10.2 Optional managed downloads

| File | Role | Bytes | Pinned SHA-256 |
|---|---|---:|---|
| `scnet.int8.onnx` | Four-stem separation | `12,900,277` | `98228931494151762a1c4ab1ec7899a894b1f81fd4a509921a9d2f9bacc50845` |
| `vocals_umxhq_int8.onnx` | Vocal/residual stage or render fallback | `9,054,206` | `a2be987b55a29bc149d3a6ae99b08175d81f85ee292a8ea21f96c3a473bc94cb` |
| `beat_this_final0_q8.onnx` | Beat-model fallback | `23,138,816` | `7801f9c1adfd5ff193f37ececa3320bf1fda1ddee2bf7de341cea4c25ffd0acd` |

The optional managed pack totals `45,093,299` bytes. Its configured release is `models-v1` in the fork repository. Enabling AutoMix requests preparation; it does not grant metered-network consent. Unknown/offline network state is not permission. Consent is scoped to the current batch and cleared on completion, failure, or deletion.

Verification checks size and SHA-256 on a worker and guards against a file changing during hashing. Cached identity includes device/inode/size/mtime/ctime and rejects symlink-style substitution in the inspected implementation. A path that is not currently trusted is refused or reverified; a filename alone does not enable a model.

The package registry also contains placeholder/dormant entries. `scnet_dyn_int8.onnx` is an unpinned placeholder in that registry; it is not one of the three managed optional model objects above. Registered does not mean installed.

Source: [AutomixModels.kt:30](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/AutomixModels.kt:30), [AutomixModels.kt:94](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/AutomixModels.kt:94), [models.json](/home/boxes/bitchord-mix/app/src/main/assets/models.json).

### 10.3 Separately staged structure weights

`OrtStructureModel.findModelFile` searches `filesDir`, `filesDir/models`, and `filesDir/stems` for compatible filenames including:

- `allinone_harmonix_fold0.onnx`
- `allinone_harmonix_fold0.int8.onnx`
- `allinone.onnx`
- `kestrel_structure.onnx`
- `structure.onnx`

This is a reachable optional provider, not a bundled-model claim. No access to the owner's private app directories was performed to determine whether such a file is installed there.

Source: [OrtStructureModel.kt:507](/home/boxes/bitchord-mix/shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/structure/OrtStructureModel.kt:507).

### 10.4 CPU execution and dormant NPU code

The current source has `NpuRuntime.RUNTIME_AVAILABLE = false` and `NpuSupport.QNN_ENABLED = false`. Runtime policy, QNN backend selection, addon resolution, and self-test machinery remain in source for a different release configuration, but these gates prevent production QNN activation here.

APK inspection found no packaged QNN/vendor NPU `.so` family. The manifest's optional `libcdsprpc.so` declaration does not bundle that library or prove DSP execution. QNN entries in `models.json` likewise do not include their weight files in this APK.

The app declares Maven ONNX Runtime Android `1.31.0`; the packaged core is `34,208,672` bytes with SHA-256 `fcec92f4ef56964a2ba312cfcadbdbe03070a3165069712a41b4ce7115efa61f`, matching the audit's pinned core. A historical local AAR filename is not the runtime dependency proof. No NPU acceleration or NPU performance benefit is claimed.

Sources: [NpuRuntime.kt:34](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/NpuRuntime.kt:34), [NpuSupport.kt:14](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/NpuSupport.kt:14), [app/build.gradle.kts:473](/home/boxes/bitchord-mix/app/build.gradle.kts:473), [AndroidManifest.xml:89](/home/boxes/bitchord-mix/app/src/main/AndroidManifest.xml:89).

<a id="planner-routing"></a>
## 11. Planner routing: which engine actually decides

### 11.1 Live entry point

`PlaybackService.createPairPreparer` injects `DefaultTransitionPlanSelector`. That selector:

1. Applies straight/classic policy exclusions, including album-order policy.
2. Allows a limited prefer-straight branch when analysis is unusable; Festival refuses that analysis-free shortcut.
3. Projects current analyses, phrase maps, song maps, durations and lyrics into core values.
4. Builds a `PlannerRequest` with generation, level, current position, exclusions, no-stem preference, history, taste, decode ranges, and lookahead.
5. Sets `deferAcousticVerification = true` for the live planning request.
6. Calls `PairPlanner.plan` and attempts concretization. A failed concrete recipe can be excluded and another attempted, with a bounded `repeat(3)` loop.

A selected recipe name may become visible before decoding or native preparation. At that time it is a plan proposal frozen for a generation, not an already runnable mix.

Source: [TransitionPlanSelector.kt:89](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/TransitionPlanSelector.kt:89).

### 11.2 Actual core precedence

The important route in `PairPlanner.planPortfolio` is:

```text
ClubEnginePlanner.portfolio(request)
  if non-null: return it, including an empty/refused portfolio
otherwise:
  rank the recipe/placement candidates
  pass ranked candidates through ArchetypeChoreographer
  if it has a winner: return it
  otherwise try ClubEngine with includeSubtle=true
  use that fallback only if it has a winner
```

ClubEngine normally returns a non-null portfolio for Club and Festival. Those modes therefore do **not** first run every legacy `CandidateGenerator`/`PlacementEvaluator` candidate and then compete against ClubEngine on equal terms. The short-circuit is consequential even if the returned ClubEngine portfolio is empty.

For Subtle, ClubEngine can return null under its normal glide/non-fading condition, allowing the catalog-ranking/organic path. It can also directly handle Subtle contexts such as fading or other bridging cases. `ArchetypeChoreographer.portfolio` itself forwards non-Subtle levels to ClubEngine when called.

**Do not describe the old placement evaluator as the universal live gate.** It remains important and is used on the catalog-ranking route, but the current Club/Festival branch constructs and qualifies plans differently.

Sources: [PairPlanner.kt:90](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PairPlanner.kt:90), [ClubEnginePlanner.kt:30](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt:30), [ArchetypeChoreographer.kt:60](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ArchetypeChoreographer.kt:60).

### 11.3 Last-resort selection is also mode-specific

The selector tries `planLastResortMusicalExit` for some planning refusals but excludes waiting-analysis, too-short, album-order, and protected-PCM refusal cases from that retry. In current core source, `planLastResortMusicalExit` calls ordinary `plan` again for non-Subtle levels; it is not an unconditional new “Festival echo-out” algorithm.

Later state-machine missed-commit behavior is a separate mechanism. Do not conflate planner refusal, missed commit, native build failure, and an emergency transport fallback.

Sources: [TransitionPlanSelector.kt:150](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/TransitionPlanSelector.kt:150), [PairPlanner.kt:330](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PairPlanner.kt:330).

<a id="clubengine"></a>
## 12. ClubEngine musical construction and ranking

### 12.1 Musical vocabulary

The choreography contract includes restrained organic blends, LR4 bass swaps, groove/bass trades, mid-band sweeps, vocal rides/relay, instrumental beds, graceful releases, loop carries/teases/extensions, drop swaps/double drops, risers, stem shuffles, tempo bridges, and clean phrase handovers.

The modern ClubEngine works with technique identities, not only legacy recipe display names. Important mappings include:

| Technique | Canonical recipe backing |
|---|---|
| Velvet blend | `S1` |
| Muffle-in/drop-open and LR4 bass swap | `S2` |
| Acapella ride | `C3` |
| Loop-extend/filter ride | `C5` |
| Hook interpolation tease | `C8` |
| Drop swap / riser-build-drop | `F1` |
| Staggered stem shuffle | `F3` |
| Vocal-over stem mashup | `F4` |
| Double drop | `F8` |
| Polyrhythmic drop bridge | `F10` |
| Loop roll drop slam | `F11` |
| Call-and-response bass/drums | `F12` |
| Split-timeline loop carry v2 | `F_LOOP_CARRY` |

Aliases normalize to `signatureMove` for history/cooldown, so renaming the same musical gesture does not automatically count as a different move. The displayed technique can differ from the JSON's legacy name: for example `F11`'s asset name is “Riser + impact cut,” while modern choreography can call it “Loop Roll Drop Slam.”

`C8` is disabled in the inspected bundled catalog. The existence of its technique mapping therefore does not make it an available default ClubEngine candidate: the planner filters enabled recipes before looking up backing IDs.

Sources: [Vc108Contracts.kt:17](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/Vc108Contracts.kt:17), [Vc108Contracts.kt:66](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/Vc108Contracts.kt:66), [ClubEnginePlanner.kt:39](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt:39).

### 12.2 Choosing families

ClubEngine first evaluates shared tempo glide, ratio bridge, fading, and wide-gap context. Its candidate order changes with mode, builds, vocal presence, and recent signature history:

- Close/compatible tempi can use shared glide and beatmatched blends.
- Wide tempo gaps prefer a ratio bridge or loop-roll/drop strategy rather than blindly stretching an entire song by the raw BPM ratio.
- Builds favor peak/drop gestures.
- Vocal material can favor a vocal-over or layered gesture when stems are permitted.
- Club has a set of groove/filter/loop/vocal candidates rather than simply promoting every Subtle fade.
- No-stem preference filters specifically stem-dependent vocal gestures.
- Recent signature moves are avoided first. If this exhausts candidates, a bounded compact/repeat relaxation can keep the pair from becoming permanently unmixable.

The rotation of layered choices uses generation, but the broader result is driven by evidence and constraints. “A different generation” is not an independent random musical audition.

Source: [ClubEnginePlanner.kt:24](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt:24).

### 12.3 Timing and placement construction

ClubEngine constructs approach, hold, overlap, strike/swap, tail, and settle runway together. It considers:

- Current playhead plus required future lead.
- Optional minimum exit and analysis safe-exit floor.
- Physical decode-range bounds when supplied.
- Musical floor/finished-material helpers, with special handling for structureless and modern short tracks.
- Preferred normal exit bands: Subtle `82–94%`, other levels `74–90%`; the main target is around `88%`/`82%` respectively.
- Incoming silence/cue floors, groove arrival/build context, drop marks, allowed entry skip, and source runway after the move.
- Phrase/downbeat anchors and technique-specific drop/build alignment.
- Whether a natural outgoing runway must be extended by an outro loop or an instrumental bed before an energy collapse.
- A frozen opening/landing teaser where available.

Those percentages are search preferences in this branch, not a promise that every accepted plan exits there. Compact fallback changes the floor/search and adds shorter lengths. The normal length candidates prefer full phrases, then `8`/`4` bars as applicable; compact search can additionally consider `2` and `1`. Some techniques have a maximum of `16` bars while others use `8` before fallback shaping.

There are meaningful differences from the strict catalog route. For example, some non-Subtle placement branches relax phrase-blocked conditions; do not claim that every path applies the same anti-butchering rule simply because `PlacementEvaluator` contains it. Physical coverage and later compilation still have to succeed.

Sources: [ClubEnginePlanner.kt:123](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt:123), [ClubEnginePlanner.kt:183](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt:183).

### 12.4 Loudness and candidate ordering

The initial incoming trim is based on the difference in loud-section p90 LUFS, bounded to `[-9, +9] dB` when finite. Settle runway accounts for tempo settling and trim release. Native verification can subsequently derive calibration for the chosen candidate.

ClubEngine verifies/ranks candidates through `AcousticMixVerifier`, but rejects them using the shared measured-safety decision, not the report's `passed` Boolean. It tries alternative placement coordinates on safety rejection, then sorts by recent-signature penalty and acoustic quality plus taste.

For the live initial selection, the request defers acoustic verification and does not yet carry prepared native PCM. The later prepared-session probe is the point at which actual native measurement is attempted. Early ranking reports must not be represented as recordings of the final audible transition.

Sources: [ClubEnginePlanner.kt:85](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt:85), [ClubEnginePlanner.kt:130](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt:130), [TransitionPlanSelector.kt:128](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/TransitionPlanSelector.kt:128), [PreparedSessionManager.kt:108](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt:108).

<a id="catalog-planner"></a>
## 13. Catalog-ranking and Subtle routes

On the catalog-ranking path, `PairPlanner.rank` assesses usable/audible spans, grid confidence, tempo gap/folding, genre context, key compatibility, enabled/excluded recipes, FX guards, recipe requirements, candidate boundaries, and placement verdicts. It retains clean/any and late/earned-payoff candidates per recipe, scores them, and builds frozen plans/top-score summaries.

Important source values include:

- Abrupt cooldown: `8` transitions.
- Variety windows: recent `3` and recent `5`.
- FX history window: `6`.
- Taste adjustment cap: `±0.30`; non-finite weights contribute no adjustment.
- Earned-payoff margin: `0.30` above the same recipe's best late candidate.
- The documented earned-payoff band is `[0.65, 0.80)` for the relevant long-track policy.

`CandidateGenerator` constructs timing/geometry candidates and reserves late anchors rather than truncating the search to early marks only. For native-rate, non-beatmatched swaps, it aligns the actual swap to an incoming downbeat by accounting for the interval from entry to swap. Starting B on a downbeat alone would not keep a later swap on B's downbeat when the clocks differ.

`PlacementEvaluator` has detailed checks for protected material/PCM, vocal entry/exit, builds, bass/harmony, grid/tempo, incoming drop, overlap, and structural boundaries. Its sampling interval is `50 ms`, handover margin `25 ms`, and sustained dual-lead rejection threshold `1,500 ms` in the inspected logic. Its physical stretch window is `0.75..1.35`. These are not interchangeable with mode stretch parameters or the acoustic verifier's separate `400 ms` dual-vocal diagnostic gate.

Early-exit policy looks for measured structure/build/climax or carrying material through completion. Synthetic periodic downbeats alone are not structural evidence. These rules are valuable, but their applicability must be traced through the current routing described above.

`ArchetypeChoreographer` decorates/synthesizes the Subtle/organic result with technique, tempo bridge, breath/echo alternatives, vocal finish and bass-ownership choices. It favors an organic exit band when possible and incorporates upcoming-track context. Some source branches inspect up to five upcoming summaries, but the live coordinator currently supplies at most the three queued tracks after B, without a genre assignment in that builder. Do not infer a five-track fully analyzed set arc from the consumer's upper bound.

Sources: [PairPlanner.kt:101](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PairPlanner.kt:101), [CandidateGenerator.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/CandidateGenerator.kt), [PlacementEvaluator.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PlacementEvaluator.kt), [ArchetypeChoreographer.kt:75](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ArchetypeChoreographer.kt:75), [PrepCoordinator.kt:1226](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:1226).

<a id="recipes"></a>
## 14. Recipe inventory and compilation

### 14.1 Shipped JSON inventory

The following table is the selected APK's asset inventory, not a promise that every enabled recipe is reachable in every mode. `Requirements` is the number of declared deck/stem pairs, not the number of independent separation models. Step counts are declarative normal/no-stem counts; modern ClubEngine compilation can synthesize automation instead.

| ID | Asset name | Level | Enabled | Declared stem requirements | Steps | No-stem steps |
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

The disabled set is exactly `C6, C8, C9, F2, F5, F6, F7, F9` in the inspected assets. Brake/vinyl-stop/spinback are also refused by explicit guards, not merely hidden by UI. An override that flips `enabled` does not automatically bypass those guards.

Sources: [app recipe assets](/home/boxes/bitchord-mix/app/src/main/assets/recipes), [BundledRecipesJson.kt:12](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/BundledRecipesJson.kt:12), [ForbiddenFxGuard.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/ForbiddenFxGuard.kt).

### 14.2 Registry versus descriptors versus assets

`RecipeRegistry` parses embedded Kotlin JSON strings for zero-filesystem-I/O initialization. It returns detached/frozen recipe copies and supports linted runtime overrides. It is not solely reading APK asset JSON afresh on every mix. `BuiltInRecipeCatalog` provides planner descriptors and merges active recipe overrides.

The current source has mirrored recipe representations: compiled JSON strings, common resources, and app assets. During this reference, the selected APK's JSON assets and the current compiled strings matched semantically. That check does not prove all Kotlin code in the APK matches the checkout or that future edits will keep the mirrors in sync.

`overrideFromJson` checks ID match and linter results before publishing an override. Registry ability is not evidence that an owner installed an override on their phone.

Source: [RecipeRegistry.kt:12](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/RecipeRegistry.kt:12), [RecipeRegistry.kt:77](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/RecipeRegistry.kt:77), [BuiltInRecipeCatalog.kt:19](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/BuiltInRecipeCatalog.kt:19).

### 14.3 Frozen compilation and modern synthesis

The selector concretizes the frozen plan using shared playback geometry and preparation configuration. The canonical compiler must preserve selected source positions, timing, recipe identity, and coverage. `AudioRegionRef` requires a nonnegative start, end not before start, and positive sample rate.

`RecipeInterpreter.compile` validates disabled/forbidden recipes, mode policy, overlap, deck identity, track identity, sample-rate agreement, geometry, capabilities, and stem availability. It does not merely execute a recipe name supplied by the UI.

A crucial branch is:

- `clubEngine` means `plan.recipeParams["clubEngine"] == 1.0` **and** choreography exists.
- That branch uses `ClubEngineCurves` and synthesized faders/rack lanes rather than blindly executing the recipe's ordinary step list.
- Tempo-bridge and clean-handover choreography can also synthesize faders.
- A Festival plan with frozen geometry but without the required ClubEngine flagship timeline is refused.
- Missing a required vocal split can change the actual compiled gesture to a muffle/groove alternative rather than pretending to perform a vocal isolation.

Thus “the APK contains F11.json” is not a full specification of what a modern F11-backed transition sounds like. The plan's choreography, exact geometry, stems, compiler branch, and native rack all participate.

Source: [RecipeInterpreter.kt:211](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/RecipeInterpreter.kt:211), [CanonicalGeometryBuilder.kt:20](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/djmix/CanonicalGeometryBuilder.kt:20), [TransitionScriptV1.kt:163](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/TransitionScriptV1.kt:163).

### 14.4 DSP vocabulary

The compiled representation can describe deck gain, low-band ownership, filters, stem lanes, tempo/pitch behavior, echo/reverb and related FX, risers/impact, vocal matching/release, energy compensation, loop boundaries, and native rack configuration. Modern lane IDs include LR4 low/low-mid/high-mid/air gains, harmonic riser level, and energy gain.

Split-timeline carry is important: the rhythmic bed loops while a separated vocal can continue its source timeline. A no-stem variant cannot be assumed musically equivalent to that. It is a compatibility/fallback execution, not proof of the same isolated-vocal effect.

Source: [Vc108Contracts.kt:91](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/Vc108Contracts.kt:91), [Vc108Contracts.kt:237](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/Vc108Contracts.kt:237), [loopmix_jni.cpp:583](/home/boxes/bitchord-mix/app/src/main/cpp/jni/loopmix_jni.cpp:583), [loop_mix_renderer.cpp:892](/home/boxes/bitchord-mix/native/loopmix/loop_mix_renderer.cpp:892).

<a id="preparation"></a>
## 15. Pair preparation, PCM coverage, and stem work

### 15.1 Pipeline stages

`PairPreparer` owns background preparation for one current generation. A request captures track identities/metadata/URIs, durations, level, playhead, rate, album context, exclusions, lyrics, upcoming summaries, and preferences. Its coarse preparation states are distinct from execution-machine states.

The main path is:

1. Await preparation thermal admission.
2. Request analysis for A and B and dispatch their current analysis levels/usability.
3. Wait for usable evidence if needed, or report typed analysis failure/timeout.
4. Select and concretize a plan.
5. Dispatch `PlanFrozen` and publish a PLANNED pair.
6. Compute and decode exact outgoing/incoming PCM windows, reusing contained cached regions when possible.
7. Qualify whether the decoded spans cover the physical plan.
8. Publish regions and dispatch `RegionsReady`.
9. Determine required stem sides/windows, reuse contained stem sets, and launch missing separation.
10. Optionally build a safe no-stem native tier while stems run.
11. Finalize the prepared pair/script/stem state and dispatch `StemsReady`.
12. Build/probe/materialize the native session off-thread.
13. Publish a matching `RendererPrepared`; the execution machine alone decides READY/ARMED promotion.

Pipeline exceptions are caught at the worker boundary and reported as typed outcomes. Silent abandonment would strand a progress chip. Cancellation/stale generation is treated separately from a genuine current failure.

Sources: [PairPreparer.kt:1429](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt:1429), [StemWindowPlanner.kt:126](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:126), [PreparedSessionManager.kt:282](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt:282).

### 15.2 Analysis wait and refinement

The ordinary usable-analysis wait default is `35,000 ms`. A terminal unusable analysis is distinguished from one still running. The full-structure wait is separately clamped to remaining planless budget, but the live service configures the full-preferred wait to zero, favoring earlier preparation.

When fuller analysis arrives, preparation may refine or build a shadow upgrade rather than changing an audible transition in place. A new signature is considered only within the allowed lifecycle/identity/deadline constraints. The analyzer and preparer are not entitled to replan a running blend simply because a better section estimate arrived late.

Source: [PairPreparer.kt:1562](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt:1562), [PairPreparer.kt:1690](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt:1690), [PairPreparer.kt:2255](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt:2255).

### 15.3 PCM is a physical prerequisite

Decoded regions include the audio actually required for approach, loops, overlap, protected material, incoming settling, and handover—not just a visually convenient eight-second excerpt. Reuse is containment-based and rate-specific. A slice's start is derived from its actual sample offset so PCM and source coordinates stay consistent.

`preparedCoverageRefusal` checks the concrete geometry. Missing PCM, short decode, late starts, incompatible region/rate, or insufficient handoff coverage must not be papered over by a plan label. The failure detail includes decoded and requested spans for both decks.

A transient incomplete decode can be retried in the **same generation with the same frozen plan**. Reselecting on each PCM retry would mint a new plan ID, reset budgets/readiness, and destabilize the generation. The retry code explicitly resumes the stored plan and avoids a new `PlanFrozen` dispatch.

Sources: [StemWindowPlanner.kt:149](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:149), [StemWindowPlanner.kt:335](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:335), [StemWindowPlanner.kt:400](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:400), [StemWindowPlanner.kt:1122](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:1122).

### 15.4 Stem requirements are per deck and window

The planner can require particular stems on A or B. The preparation layer derives needed sides from the authoritative V1 requirements where present. It also has selective logic for dry moves, outgoing-vocal-only cases, and a sufficiently vocal-free incoming intro.

It aims to separate the actual overlap with padding, rather than blindly separating a fixed large tail from both tracks. The source describes a bounded `16–24 s` overlap-window strategy with approximately two-second padding and special graceful-release extension. The exact PCM/stem span still comes from computed geometry; that description is not a universal output-duration assertion.

Existing stems may be sliced only when they cover the required window. Region frame count, channel sizes, sample rate, start alignment, and stem shape are validated. Separated windows can be composed into the larger prepared region, but a mismatched array cannot be relabeled to make it valid.

Stage A/B separation is optional and model/device/thermal dependent. SCNet work is moved away from ordinary prep so a slow model does not hold all renderer preparation hostage. The per-stem compute timeout is `18,000 ms`, started after acquiring the heavy/stem locks rather than charging time spent waiting for them.

Sources: [StemWindowPlanner.kt:432](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:432), [StemWindowPlanner.kt:472](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:472), [StemWindowPlanner.kt:645](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:645), [StemWindowPlanner.kt:973](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:973).

### 15.5 PREPARED is not READY

`finalizePreparedPair` can publish `PrepState.PREPARED` after selecting a final script, retaining PCM/stems, and deciding whether the same recipe's no-stem variant is needed. It then dispatches `StemsReady`, which can trigger the renderer build.

A pair may therefore say PREPARED in the background snapshot while the visible machine still says “Building mix.” A plan preview, a decoded waveform, and a finalized `PreparedPair` are all weaker claims than a promoted, matching native session.

If required stems are missing, partial stems are accepted only when the canonical compiler can actually compile that case; otherwise the no-stem path must exist. An absent dry variant results in a typed refusal, not fabricated stems.

Source: [StemWindowPlanner.kt:792](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:792).

### 15.6 Safe tier and hero tier

- `SAFE_TIER0` prepares a same-recipe no-stem session when waiting on separation would risk missing the transition.
- `HERO_TIER1` is the stem-capable upgrade, offered while the safe session is READY and the hero-upgrade window is still open.
- At or after the commit boundary, the machine closes that upgrade window and cancels stem work rather than replacing an armed transition casually.
- A stem-ready event can request a hero build; it does not itself prove the hero session exists.
- Session publication and consumption remain generation-bound, and prepared-session consumption is single-winner.

The implementation retains safe/prepared-session references and retires superseded sessions asynchronously. Reference presence must not be mistaken for an indefinitely reusable native handle. Correctness of every race needs runtime/concurrency tests; this document does not infer safety solely from the existence of the tier fields.

Sources: [StemWindowPlanner.kt:525](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:525), [PreparedSessionManager.kt:412](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt:412), [MixMachine.kt:652](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:652).

<a id="verification"></a>
## 16. Native verification and actual admission policy

### 16.1 What the native probe attempts

`PreparedSessionManager.verifyNativePair` takes the frozen plan plus exact prepared regions/stems and analyses, builds a native acoustic-probe provider, runs `AcousticMixVerifier.verifyWithRepair`, and materializes the resulting plan before publishing the real session.

The probe copy is downsampled to at most `22,050 Hz` using integrated source sample cells. It is a bounded native measurement of a prepared candidate, not a recording from the physical output device and not a full-rate playback acceptance test. The final session is built at its requested rate. Do not call the probe bit-identical final DAC output.

The standalone no-JNI JVM path keeps deterministic test behavior and can return the frozen pair without a real native probe. Android live construction independently checks renderer availability. A unit test using that seam does not prove Android JNI preparation succeeded.

Source: [PreparedSessionManager.kt:96](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt:96).

### 16.2 Diagnostic gates and metrics

The acoustic report contains six gate families:

| Gate | Meaning | Selected current checks |
|---|---|---|
| G1 phrase | Exit/phrase/vocal finish compatibility | Protected phrase, finish/breath or sufficiently controlled isolated vocal |
| G2 dual vocal | Simultaneous foreground vocals | Diagnostic longest overlap at most `400 ms` |
| G3 sub-bass | Competing low-end ownership | Diagnostic violation duration at most one beat |
| G4 energy | Non-finite samples, energy holes/jumps, true peak | Dip at most `7.5 LU`, spike at most `4.5 LU`, peak at most `-0.95 dBTP` |
| G5 kick lock | Applicable rhythmic alignment | Applicable lag measured and absolute lag at most `15 ms` |
| G6 harmony | Sustained roughness/clash | Duration at most two beats |

It also records unavailable evidence, metric values, report source, quality score, repair metadata, energy correction, and recommended incoming trim. Not every diagnostic gate is a hard admission veto.

The quality score combines smoothness, harmony, phrase, vocals, loudness, diversity, and excitement with weights `0.18, 0.17, 0.17, 0.16, 0.18, 0.08, 0.06`. This is an algorithmic ranking score. It is not owner preference, a probability of DJ competence, or an auditory MOS.

Source: [AcousticMixVerifier.kt:367](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/AcousticMixVerifier.kt:367).

### 16.3 The admission rule in this version

`NativeSessionAdmissionDecision.of(report)` admits:

- `report == null`.
- A report with no measured safety defect, including missing/unavailable probe evidence.
- A report with advisory gate failures or energy-hole/energy-jump defects alone.

It refuses:

- `NON_FINITE_PCM`.
- `CLIPPING`.

The verifier marks measured peak above `-0.95 dBTP` as clipping. Energy-hole and energy-jump defects remain visible in a FAILED acoustic report, but the shared admission set contains only non-finite PCM and clipping. **`report.passed == false` does not mean `admitted == false`.**

This distinction removed an overly strict class of “native measurement missing”/“no mode-compatible placement” vetoes. It also means successful admission must not be presented as measured proof of good kick lock, phrasing, harmony, vocal separation, or loudness continuity.

Some surrounding comments still say “missing probe refuses.” The executable shared decision above is authoritative. Genuine geometry, identity, PCM, renderer, capability, and resource failures can still reject a build independently of this acoustic rule.

Source: [Vc108Contracts.kt:188](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/Vc108Contracts.kt:188), [TransitionPlanSelector.kt:255](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/TransitionPlanSelector.kt:255), [MixExecutor.kt:280](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:280).

### 16.4 One calibration pass is not a verified second render

For native evidence with choreography, `verifyWithRepair` derives p90 deck trim and bounded energy-gain correction and returns a tuned plan. It records one repair/calibration pass. The function does **not** rerender that tuned result and replace the original metrics with newly measured ones before returning.

Measured hard defects remain visible. A gain recommendation is not evidence that clipped/corrupt PCM became safe. If the original report had a safety defect, the admission decision continues to refuse it. If it had an advisory energy failure, calibration may be applied while the report remains FAILED and the session is admitted.

The compiled rack requests true-peak limiting with a nominal `-1 dBTP` ceiling. That is an implementation protection, not a blanket certification of all physical output paths.

Source: [AcousticMixVerifier.kt:436](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/AcousticMixVerifier.kt:436), [Vc108Contracts.kt:290](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/Vc108Contracts.kt:290).

### 16.5 User-requested hot swaps have a stricter evidence gate

`PlanUpgradeReady` for a user-requested replacement requires a report whose source is `NATIVE_PCM` and an admitted safety decision. The machine comment explains that a hot-swapped plan is not the same as a new `RendererPrepared` build event. Pair, generation, previous plan ID, level, timing, and other upgrade constraints must also match.

Therefore “missing probe never matters anywhere” would be too broad. It does not veto the ordinary built-session admission rule, but an absent/non-native report prevents this user-requested upgrade path.

Source: [MixMachine.kt:259](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:259).

<a id="machine"></a>
## 17. MixMachine lifecycle and deadline behavior

### 17.1 One execution state owner

`MixMachine` is a pure reducer. `MixExecutor` owns its single mutable state and serializes reduction and ordered adapter effects under a reentrant lock. It publishes state/UI/transitioning flows, runs effects through a deck adapter, and queues archival/telemetry/taste work separately.

The live adapter maps effects to preparation, cancellation, tiered renderer build, arm/disarm, start, synchronized pause/resume, retirement, and handover. Rendering and decoding must be offloaded by the adapter. A reducer call does not perform model inference or native audio rendering itself.

Source: [MixExecutor.kt:63](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:63), [MixExecutor.kt:119](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:119), [MixExecutor.kt:280](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:280).

### 17.2 State vocabulary

| State | Meaning / principal behavior |
|---|---|
| `Idle` | No admitted current transition preparation |
| `Preparing` | Current generation collecting analysis/plan/regions/stems/native build |
| `Moved` | A missed target caused later-phrase preparation with a new generation |
| `Ready` | Matching renderer and prerequisites exist, ahead of firing |
| `Armed` | Target and deck work armed for the frozen exit |
| `Running` | Transition execution active |
| `HandingOver` | Session/player ownership is being transferred |
| `Done` | Terminal completed transition |
| `LastResort` | Bounded final musical-exit handling after missed preparation |
| `Suspended` | Execution/preparation suspended for an interruption such as permanent focus loss |
| `Failed` | Typed terminal failure for the generation; surviving playback is preserved where possible |

The current reducer dispatch includes `NextKnown`, `QueueEdited`, `AnalysisReady`, `PlanFrozen`, `PlanUpgradeReady`, `RegionsReady`, `StemsReady`, `RendererPrepared`, `Tick`, user seek/skip/pause/resume, focus/route/background/thermal events, renderer error, handover completion, level/remix events, prep abandonment, and renderer-build start/refusal. Historical state/event-table dimensions are not current event-count proof.

Sources: [MixMachine.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt), [MixUiProjection.kt:12](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixUiProjection.kt:12).

### 17.3 Promotion is not implied by a frozen plan

For normal promotion, the machine needs a plan, decoded regions, satisfied stems or an admitted no-stem choice, and a matching renderer-ready event. Same-generation identity checks reject stale/mismatched reports. A repeated `PlanFrozen` with the same plan ID is a no-op; a genuinely different plan resets renderer timing/prepared flags.

If the prepared result arrives before commit, it enters READY. If it arrives inside the commit region while playing and not paused, it can arm directly. If the target has already passed its allowed tolerance, missed-commit handling runs instead of showing a dishonest future countdown.

Source: [MixMachine.kt:239](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:239), [MixMachine.kt:588](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:588).

### 17.4 Default timing budgets

| Parameter | Default | Domain |
|---|---:|---|
| Commit point | `4` bars | Musical lead |
| Minimum commit lead | `6,000 ms` | Track-position lead |
| Countdown tolerance | `50 ms` | Target crossing |
| Moved banner | `3,000 ms` | UI display |
| Remix minimum lead | `20,000 ms` | Before frozen exit |
| Planless deadline | `90,000 ms` | Monotonic elapsed stage budget |
| Queued renderer preparation deadline | `45,000 ms` | Elapsed from queue stamp |
| Renderer compute cap | `10,000 ms` | Elapsed after actual build-start event |
| Minimum arming floor | `1,500 ms` | Positive remaining commit lead |
| Non-renderer prep wall-clock cap | `180,000 ms` | Elapsed generation/stage budget |

The formula is `commitLeadMs = max(4 × barDurationMs, 6000)`. `commitAt = frozenExitMs - commitLeadMs` in the normal path. These are source defaults, not measured build times.

Three renderer clocks must stay distinct: compute elapsed, queue elapsed, and remaining arming lead. Comparing rising elapsed time with falling remaining lead creates an unintended halfway timeout. The inspected code explicitly avoids that identity.

Stage-entry stamps are not refreshed on every tick. Deadlines are checked even while paused when elapsed observations continue, so a frozen playhead cannot extend preparation forever. Paused-state deadline cleanup does not start audio.

Source: [MixMachineConfig.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachineConfig.kt), [MixMachine.kt:736](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:736), [MixMachine.kt:829](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:829).

### 17.5 Missing the commit boundary

The machine can:

1. Ask for the same plan's no-stem build while there is still time before exit.
2. Move to a later eligible phrase that leaves full commit lead, cancelling old preparation and starting a new generation.
3. Use a last-phrase-downbeat last-resort state where available.
4. Fail cleanly when no valid continuation exists.

These are lifecycle policies, not proof of an audible Festival-quality move. A last-resort label is not interchangeable with the intended flagship transition, and classic fallback remains separately mode-gated.

Source: [MixMachine.kt:966](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:966).

<a id="progress"></a>
## 18. Why the UI shows 25%, 45%, 65%, and 85%

### 18.1 It is a weighted checklist—not elapsed work or success probability

`MixUiProjection.prepProgressPct` adds:

- `10` points for each non-NONE track analysis.
- `20` for a frozen plan.
- `20` for decoded regions.
- `25` for satisfied stems, or a proportional fraction for completed required stems.
- `15` for a prepared renderer.

When no stems are required, the preparation projection treats that requirement as satisfied. This explains the observed progression without inventing hidden background work:

| Visible stage in a no-stem/satisfied-stem shape | Calculation | Progress |
|---|---|---:|
| Analysis not yet available | Stem requirement already satisfied | `25%` |
| Both analyses available, no plan | `25 + 10 + 10` | `45%` |
| Plan visible, decoding not complete | Previous + plan `20` | `65%` |
| Regions ready, renderer not yet prepared | Previous + regions `20` | `85%` |
| Matching renderer prepared | Previous + renderer `15` | `100%` |

A stem-requiring plan can follow a different percentage sequence. The weighting is not a performance estimate and is not strictly monotonic across changed plans, generations, degradation, or failure.

Source: [MixUiProjection.kt:102](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixUiProjection.kt:102), [MixUiProjection.kt:200](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixUiProjection.kt:200).

### 18.2 Why “building 85%” can disappear

The last fifteen points correspond to a real prerequisite. Native assembly, canonical compilation, PCM/geometry checks, or renderer verification can still fail. The preparation exception in the historical report was thrown at this late stage by a negative region start.

`RendererBuildRefused` or typed `PrepAbandoned` can transition the machine to FAILED. The FAILED projection retains the reason/recipe where available but leaves progress at the `MixUiState` default `0`. `chipTextFor` intentionally returns an empty string for FAILED, SUSPENDED, DONE, and IDLE, so the player chip can disappear rather than display the failure inline.

A later admitted retry starts preparation again. Thus an owner can experience “85% then zero” even when a plan was visible and no second planner stole the transition. That UX can be confusing; its mechanism is explicit. It is not evidence that a fully READY mix was already guaranteed.

Sources: [MixMachine.kt:881](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:881), [MixUiProjection.kt:92](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixUiProjection.kt:92), [MixUiState.kt:42](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/MixUiState.kt:42), [AutomixUiFormatting.kt:7](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/ui/djmix/AutomixUiFormatting.kt:7).

### 18.3 Countdown semantics

Countdown text is permitted only in READY or ARMED. The projection rounds remaining milliseconds up to seconds and clamps the visible result above the firing tolerance, avoiding a lingering “0:00” promise. It carries recipe, readiness, inspector reason and remix availability.

MOVED shows a temporary later-target banner, then preparation text until the actual state is READY/ARMED. The chip is clickable and exposes spoken semantics for opening the Inspector. A preview waveform or future entry cue is not a countdown authority.

Sources: [MixUiState.kt:61](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/MixUiState.kt:61), [MixUiProjection.kt:148](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixUiProjection.kt:148), [AutomixStatusChip.kt:39](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/ui/djmix/AutomixStatusChip.kt:39).

<a id="native-playback"></a>
## 19. Native takeover, live clocks, and handover

### 19.1 Prepared renderer ownership

`PreparedSessionManager` atomically consumes a session matching pair/generation and requested stem variant. A compare-and-set removes it from preparation state, then a session ownership claim prevents duplicate consumption.

`LoopMixSession` has explicit prepared/attachment ownership, idempotent close, port references, and an optional retirement hook. A stale alias can remain in a publisher; it must not cause an attached renderer to be destroyed as though it were unused preparation. Capture ownership can defer native retirement after ports are torn down.

Source: [PreparedSessionManager.kt:54](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt:54), [LoopMixSession.kt:143](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixSession.kt:143).

### 19.2 Takeover and a single audible mix clock

The native renderer is constructed and prepared before takeover. Attaching a session arms the outgoing loop port at the source takeover position and renderer first frame. Mix time is then derived from the outgoing sink's presented source position minus the planned outgoing start.

The incoming ExoPlayer starts silently at a source position and mix instant consistent with the native deck timeline. It is aligned before it becomes the surviving ordinary player. It does not need to be the independent audible clock for the overlap.

`handoverTrack`, source knots, startup hold, release, `elementAt`, adoption, and limiter latency are separate coordinates. Incoming timeline comparison subtracts limiter latency. Alignment requests translate timing offset into frames to drop or silence to insert at the incoming port.

Source: [LoopMixSession.kt:176](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixSession.kt:176).

### 19.3 Stale clock observations are unavailable, not extrapolated forever

`LoopMixPort` publishes position with arm generation, position epoch, and a sequence counter. A flush invalidates the position epoch. Control-side reads reject mismatched generation/epoch, unset position, or observations outside the `400 ms` freshness window. They retry boundedly on transient publication contention.

That distinction matters near handover: “no fresh reading” must not be converted into a guessed current source position. Splice-capture buffers also allow correlation/lag inspection between the song decoder and the native deck pre-roll; that is a diagnostic mechanism, not proof the splice was inaudible on every song.

Source: [LoopMixPort.kt:143](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixPort.kt:143).

### 19.4 Live driver

`LoopMixDriver`:

- Observes the session clock and sink interruption state.
- Keeps both players paused for synchronized user/focus pause.
- Starts the incoming player at `inStartAt`.
- Runs bounded alignment sampling after a settle interval.
- Defers session-player adoption unless the incoming player is READY, started, and has a fresh non-interrupted sink clock.
- Advances visual/beat state from the same session timeline.
- Finishes or bails/settles cleanly around release/handover.

The current alignment constants include five rounds, fifteen samples per round, `30 ms` sample spacing, and `1.2 s` settle time. They are configuration, not measured convergence. A post-release incoming interruption has a small grace interval before bailout; an outgoing sink flush can immediately invalidate the native path.

Source: [LoopMixDriver.kt:35](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/LoopMixDriver.kt:35), [LoopMixDriver.kt:200](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/LoopMixDriver.kt:200).

### 19.5 Real-time boundary

JNI calls prepare deck PCM, stems, envelopes, FX/rack and stretch state off the callback. `LoopMixRenderer.render` uses a lifetime lease around the native handle. Teardown is coordinated rather than allowing a raw handle to be freed underneath rendering. Disk, network, SQLite, model inference, and diagnostics generation do not belong in the render callback.

This is the intended and inspected ownership boundary. Demonstrating deadline compliance, absence of allocation under every branch, or physical playback reliability still requires targeted runtime evidence.

Sources: [LoopMixRenderer.kt:257](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixRenderer.kt:257), [loop_mix_renderer.cpp:1001](/home/boxes/bitchord-mix/native/loopmix/loop_mix_renderer.cpp:1001), [loop_mix_renderer.cpp:1242](/home/boxes/bitchord-mix/native/loopmix/loop_mix_renderer.cpp:1242).

<a id="concurrency"></a>
## 20. Concurrency, resource budgets, and cancellation

### 20.1 Execution lanes

`DjmixHeavyJobLock` now exposes decoupled lanes:

| Lane | Thread identity | Work / protection |
|---|---|---|
| Render build | `djmix-render-build` | Native preparation/verification under a reserved render permit |
| Fast I/O | `djmix-fast-prep-io` | Cache/decode I/O submission lane |
| Fast MIR | `djmix-fast-prep-mir` | Light perception lane |
| Stems | `djmix-stems` | Interruptible separation sharing the legacy analysis memory permit |

The render permit is separate from the fair, reentrant shared lock used by analysis/stems. A slow SCNet job should not force Tier-0 build to wait for the same permit. That does not mean every existing caller has migrated to every fast lane; the object provides those lanes and preserves historical locking APIs for remaining callers.

The render thread requests elevated scheduling priority, while background lanes request background priority. These are requests, not a scheduler or latency guarantee. The `250 ms` stem cancellation target is cooperative and depends on bounded chunk work/polling; the token cannot forcibly interrupt an arbitrary long native inference call at any sample.

Source: [DjmixHeavyJobLock.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/DjmixHeavyJobLock.kt).

### 20.2 Main-thread confinement and snapshots

ExoPlayer access is main/controller-thread confined. The preparation service supplies a main-thread-refreshed atomic position snapshot to background preparation, not `player.currentPosition` from a worker. Request construction captures queue items and lookahead on the player thread.

The executor's reentrant state lock is a control-lane serialization tool, not permission to run heavy effects inline. The adapter schedules renderer work off-thread; archive/taste/telemetry writes use bounded queues/workers. Queue saturation can prevent admission of new opportunities rather than allowing unbounded memory growth.

Sources: [PlaybackService.kt:2376](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:2376), [MixExecutor.kt:292](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:292).

### 20.3 Audio-critical window

`MixExecutor` enters an audio-critical window near the READY/ARMED target, and while Running/HandingOver. Analysis/stem paths can observe that window and yield. The control code releases it on interruption/failure and after a bounded post-handover delay.

This is distinct from the native audio callback's own lifetime/locking requirements. “Audio-critical window active” is not “audio is currently mixing successfully”; it is scheduling policy around a transition.

Source: [MixExecutor.kt:390](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:390).

### 20.4 Thermal and memory admission

New preparation pauses at severe thermal status and resumes at moderate-or-below; an unknown/unavailable reading is neutral rather than a permanent latch. Waiting occurs only on appropriate background workers. Existing audible-session behavior and state-machine degradation are separate from the gate for starting heavy work.

The service refuses heavy SCNet/shadow work when Android reports low memory or available memory is not above `512 MiB`. Shadow upgrade logic also has its own checks; source constants include `12,000 ms` shadow timeout and `80 MiB` maximum concurrent shadow-stem bytes. These are admission limits, not an estimate of total process RSS.

Lookahead analysis is limited to next+1 and admitted only after the current pair's analysis has drained and thermal status is below moderate. The three queued summaries used for set context are not three extra simultaneous whole-track inferences.

Sources: [PrepThermalGate.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepThermalGate.kt), [PrepThermalState.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepThermalState.kt), [PlaybackService.kt:2449](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:2449), [PairPreparer.kt:1551](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt:1551), [PairPreparer.kt:2255](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt:2255).

### 20.5 Ticker recovery

`TickEngine` starts the cancellable controller ticker and analysis/UI observers. Near an armed target it can use `20 ms` ticks; ordinary phase cadence is separate. The loop catches non-cancellation iteration failures, reports a failure burst, yields, and can report recovery rather than letting one getter exception kill AutoMix permanently.

A requested tick interval is not measured firing jitter, and an executor Start effect is a request rather than proof that audio fired. The executor has additional countdown/effect-failure instrumentation for that distinction.

Source: [TickEngine.kt:90](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/TickEngine.kt:90), [MixExecutor.kt:333](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:333).

<a id="interaction"></a>
## 21. Seeking, remixes, upgrades, and interruption

### 21.1 Seeking

The reducer has explicit seek-preservation logic. A non-audible preparation/ready/armed state can preserve its work when the new position is safely before its exit guard. An audible transition is not treated as ordinary reusable preparation. The coordinator distinguishes internal handover seeks, same-item user seeks, queue changes, and emergency-tail cases.

The controller also uses a scrub epoch/settle window so callbacks from before the seek do not resurrect old work. The generic settle constant is `350 ms`. A seek can invalidate clocks or require a new plan without invalidating every analysis/model cache.

Sources: [MixMachine.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt), [PrepCoordinator.kt:640](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:640), [CoordinatorTiming.kt:52](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/CoordinatorTiming.kt:52).

### 21.2 Try another mix / retained alternatives

The machine permits remix in Preparing/Ready only when the plan leaves its configured minimum lead. A classic remix starts preparation excluding the active recipe. The preparer also supports verified retained portfolios and promotion of an already materialized alternative under identity/deadline checks.

User-requested `PlanUpgradeReady` requires native-source evidence as described above. `mixNow` is narrower still: it must be user requested, keep the technique relationship required by the current state, and fit within the bounded short overlap. It is not permission to replace any running mix with any arbitrary recipe.

Automatic FULL-analysis upgrades have a safety deadline based on the earlier exit, replacement commit lead, and a `15,000 ms` margin. A passive automatic upgrade is not allowed to throw away an already stem-capable READY result for a dry plan simply because fresh analysis arrived.

Sources: [MixMachine.kt:24](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:24), [MixMachine.kt:259](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:259), [MixMachine.kt:555](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:555), [PairPreparer.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt).

### 21.3 Pause, focus, route, background, and level changes

- User/focus pause is represented explicitly; no arm/fire occurs while paused on the normal preparation tick.
- Transient audio-focus loss applies synchronized pause flags. Permanent focus loss suspends/cancels or retires the appropriate deck while preserving a survivor.
- Route changes update latency context and can re-arm an armed target.
- Background/thermal events can degrade new stem-dependent work.
- Level changes during Running/HandingOver are deferred as the next level; preparation-stage level changes can cancel/restart preparation.
- Queue changes/skip/cancellation change ownership context; stale generation callbacks are inert.

These rules preserve transport correctness. They do not imply every route-change race or phone interruption has been reproduced on hardware.

Source: [MixMachine.kt:450](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:450).

<a id="recovery"></a>
## 22. Failure, retries, fallbacks, and the vc111 decoder fix

### 22.1 Failure categories must remain separate

| Symptom / category | Mechanism | Consequence |
|---|---|---|
| Waiting on analysis | Models/cache/decode/evidence not yet usable | Bounded wait, update/resubmission, or typed analysis abandonment |
| No placement | Planner cannot produce an allowed candidate | Refusal; one-time reanalysis may be queued |
| Incomplete PCM coverage | Decode did not provide physical spans the frozen plan requires | Same-plan retry while lead permits, then typed decode failure |
| `pcm_missing` at renderer build | Required prepared plan/region material absent at build boundary | Immediate current-generation renderer refusal; not acoustic rejection |
| Canonical recipe/geometry failure | Identity, disabled recipe, incompatible timing/stems/caps or physical budget | Refusal rather than changing the plan silently |
| Renderer exception | Throw inside asynchronous build body | Captured as `renderer_prepare_threw:<message>` |
| Acoustic measured safety defect | Non-finite PCM or clipping | Refused by shared admission rule |
| Missing probe/advisory musical gate failure | Diagnostic evidence/ranking limitation | Not a normal built-session veto in this version |
| Deadline missed | Monotonic budget or musical lead exhausted | Degrade, move, last resort, or fail according to state |
| Live sink/player interruption | Flush/stale clock/not-ready incoming/transport issue | Defer, settle, bail, or preserve survivor |

A reason string is evidence of a particular failure path, not proof that every failure with a disappearing chip had the same cause.

### 22.2 Decoder negative-leading-PTS fix

Some Opus/WebM codec outputs begin with a negative presentation timestamp for encoder pre-roll. `decodeRaw` correctly tracks whether a first sample was seen independently of the sign of its timestamp. Before the selected fix, stereo region decode could return that negative start.

The later canonical `AudioRegionRef` constructor requires `startMs >= 0`. Converting such a decoded region into a canonical region could therefore throw late in renderer preparation, even though analysis, a visible plan, and much of decoding had already succeeded.

The selected source fixes the responsible stereo-decoder boundary:

1. Flatten decoded stereo chunks and preserve the actual start.
2. Apply bounded positive-start priming padding where allowed by the decoder logic.
3. If the resulting start is negative, calculate `ceil(-startSec × sampleRate)` frames of pre-zero lead.
4. Drop that lead from both channels and re-anchor the remaining region at `0.0` seconds.
5. Return null if the whole region is pre-roll or the rate is invalid for this operation.

This is not simply `start.coerceAtLeast(0)` while leaving samples unmoved; that would mislabel the audio timeline. The trim has sub-sample rounding consequences, but it preserves the essential invariant that the retained PCM no longer represents negative track time.

This helper is used by `decodeRegionStereo`. The existence of the fix does not certify every mono/streaming decode timestamp path, container, codec, or corrupt file. A null decode can still lead to coverage failure and retries.

Sources: [AudioDecoder.kt:119](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/AudioDecoder.kt:119), [AudioDecoder.kt:157](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/AudioDecoder.kt:157), [AudioDecoder.kt:172](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/AudioDecoder.kt:172), [CanonicalGeometryBuilder.kt:20](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/djmix/CanonicalGeometryBuilder.kt:20).

### 22.3 Retry layers are bounded and different

**PCM-coverage retry within a generation**

- Delay candidates: `2,500`, `4,000`, `6,000`, and `8,000 ms`.
- Requires more than `12,000 ms` remaining before commit under its budget calculation.
- Delay is also constrained by remaining lead.
- Keeps PLANNED state and the same frozen plan; it does not issue another PlanFrozen.
- Includes a `250 ms` decode retry margin in the helper budget.

**Failed-pair retry after a terminal machine outcome**

- Requires the same failed pair and native renderer availability.
- Cooldown constant: `8,000 ms`.
- Attempt-counter bound: `6`; the coordinator initializes the counter to `1` when it first observes the failed pair and stops admitting through this predicate when the bound is reached.
- Re-enters track-start preparation rather than treating the first terminal failure as a lifetime ban for the whole song.

**Forced reanalysis after no placement**

- The preparer bounds forced reanalysis per track using its `reanalyzedTracks` set.
- It invalidates the in-memory/legacy analysis and marks the track for fresh work so ordinary restore does not immediately reintroduce the same row.
- `reanalysis_queued` is a diagnostic marker, not proof that new FULL analysis has completed.

These mechanisms have separate identities and deadlines. They should not be merged into an unbounded “retry until it works” loop.

Sources: [StemWindowPlanner.kt:709](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:709), [PairPreparer.kt:1594](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt:1594), [CoordinatorDecisions.kt:182](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/CoordinatorDecisions.kt:182), [PrepCoordinator.kt:1183](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:1183), [TrackAnalyzer.kt:638](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:638).

### 22.4 Why asynchronous failures are caught at the runnable

Catching only the call that submits a background task catches executor rejection, not exceptions thrown later by the task. `PreparedSessionManager.prepareRendererOffThread` contains the actual render-build body and reports a live-generation `RendererBuildRefused`. Cancellation/stale/released work stays silent instead of failing a newer pair.

That is why the late exception became diagnosable rather than leaving a misleading PREPARING state. The machine's abandonment path cancels preparation, retires prepared incoming state as needed, emits telemetry, and preserves the surviving deck. It does not restart audio merely to clear the UI.

Sources: [PreparedSessionManager.kt:282](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt:282), [MixMachine.kt:919](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:919).

### 22.5 Fallback is mode-specific

`BailFallbackHandler.classicFallbackOnRendererUnavailable` refuses to substitute a classic fade for Festival, sets `festival_requires_native:<reason>`, clears the planned transition marker and allows ordinary media progression. Therefore “there is always a classic fade if native fails” is false for this build.

Other levels can use a resolved non-native fallback, including a bounded matched-loudness handover. Club can reject an inappropriate gapless fallback. Emergency classic entry points also contain the Festival native requirement. These transport escape paths are not automatically credited as successful DJ transitions.

The machine can emit historical `CLASSIC_RENDERER_UNAVAILABLE` telemetry paths, but the controller's mode policy still decides what actually executes. Telemetry naming alone is not audio proof.

Source: [BailFallbackHandler.kt:140](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/BailFallbackHandler.kt:140), [BailFallbackHandler.kt:430](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/BailFallbackHandler.kt:430), [MixMachine.kt:509](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:509).

<a id="inspection"></a>
## 23. Player visuals, Inspector, diagnostics, and learning

### 23.1 Presentation versus execution

The app publishes visual transition state for cover/Canvas/mini-player movement, waveform context, deck faders, and beats. Incoming artwork/Canvas may be prefetched before transition time. A visual arm/start/complete is generation-scoped and is coordinated with session timing.

The mix preview uses bounded waveform bins and sampled fader curves. Current source constants include a `3,000`-bin ceiling, `64` fader points, `5,000 ms` waveform retry interval, `1,500 ms` stale-preview retention, and `3.0 s` extra decode padding. A preview can lag or fail independently of the prepared renderer.

The player chip is deliberately terse. The Inspector is where the app can expose analysis/plan/stem/renderer readiness, why/recipe information, alternatives, and diagnostic controls. A hidden failure chip does not mean the failure reason was erased from the machine state.

Sources: [PlaybackService.kt:2291](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:2291), [VisualFeedPublisher.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/VisualFeedPublisher.kt), [MixViewPublisher.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixViewPublisher.kt), [CoordinatorTiming.kt:5](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/CoordinatorTiming.kt:5).

### 23.2 Retained diagnostic context

`DjmixServices` is a process owner for database/store, flags, taste, telemetry, and retained contexts. A retained mix value can include frozen plan/recipe, exact geometry/script, analysis projections, flags/taste snapshot, asset/model hashes, recent events, capture references/status, and originating player epoch.

Native handles deliberately do not survive the player epoch. Retained context is detached value evidence. Identity checks ensure the context's plan/generation/tracks agree, so rating or flagging an old transition is not silently applied to the newest transition of the same pair.

`MixExecutor` records terminal outcomes and maintains event/telemetry handling. Diagnostics can produce a “Flag this mix” bundle. Captured audio may be unavailable or incomplete; a context field or capture intention is not proof that actual audio was recorded. Exports may contain track metadata and potentially captured audio and should be reviewed before sharing outside the project.

Sources: [DjmixServices.kt:49](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/DjmixServices.kt:49), [DjmixServices.kt:58](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/DjmixServices.kt:58), [MixExecutor.kt:119](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:119).

### 23.3 Learning is local preference bias, not autonomous musical truth

The taste model consumes explicit ratings and eligible implicit signals such as skip/seek/reaction behavior. Learning is gated by settings/flags and persisted asynchronously through the process owner. A reset epoch prevents stale queued writes from resurrecting pre-reset weights.

Planner weights are genre-contextual where available and bounded by `PairPlanner`'s taste cap. Turning learning off changes the effective policy and display of learned adjustments. Taste cannot replace missing PCM, bypass native safety refusal, or establish that an owner enjoyed a particular rendered transition.

Sources: [DjmixServices.kt:143](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/DjmixServices.kt:143), [MixExecutor.kt:128](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:128), [AutomixUiFormatting.kt:66](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/ui/djmix/AutomixUiFormatting.kt:66), [TasteModel.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/learning/TasteModel.kt).

<a id="persistence"></a>
## 24. Persistence, downloads, integrations, and backup

### 24.1 AutoMix storage is direct SQLite, not current Room wiring

`DjmixDatabase` uses `SQLiteOpenHelper`, WAL, and NORMAL synchronization. It has tables for:

- `track_analysis`
- `stem_index`
- `transition_history`
- `preference`

The database schema version is `2`; the core analysis payload schema expected by the store is `3`. These numbers are not contradictory. Model/perception/source compatibility controls whether a stored analysis can be reused. Old rows can remain readable as values while being stale for new planning.

Normal upgrade logic is additive/idempotent. **Recovery is not universally non-destructive:** `openOrNull` catches an open failure, deletes the `djmix.db` cache and sidecars, retries once, then can continue without the cache. Because this database also holds transition/taste data, a reviewer must not promise those records survive every corruption recovery simply because normal migrations avoid DROP TABLE.

`TrackAnalyzer` also has a legacy file `AnalysisStore` and a bridge/migration/restore path. Ordinary restoration tries the newer store before the legacy file when applicable. Forced refresh explicitly bypasses restore for that track while fresh work is required.

Sources: [DjmixDatabase.kt:9](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/store/DjmixDatabase.kt:9), [DjmixDatabase.kt:79](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/store/DjmixDatabase.kt:79), [DjmixAnalysisStore.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/store/DjmixAnalysisStore.kt), [TrackAnalyzer.kt:659](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:659), [AnalysisStore.kt](/home/boxes/bitchord-mix/shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/AnalysisStore.kt).

### 24.2 Audio cache versus saved downloads

`AudioCache` is shared process state for playback/read-ahead/analysis copies. It distinguishes origins/renditions and supports complete/partial cache behavior. It is not the same record as “this song was saved as a download.” Failed network recovery must not indiscriminately delete a good complete copy.

`Downloads` tracks requested/pending/running/saved state and metadata/collections, persists work for recovery, and cooperates with an Android foreground download service and WorkManager. A recorded saved URI is checked before reuse; a stale claim should be pruned rather than shown as an openable offline file forever.

Normal storable-file downloads use `DownloadStore` and shared Music/BitChord storage. API 29+ uses MediaStore pending rows; older supported APIs use `.part` and rename plus media scanning. Destination reservation prevents concurrent same-name jobs from overwriting one another. Metadata/artwork/lyrics work runs alongside transfer and is incorporated before committing the visible result where supported.

Offline HLS/DASH routes instead save private packages/sidecars through their own handlers. A user-visible saved collection can therefore contain different physical storage representations. Do not assume every saved track is a single FLAC or a public filesystem path.

Sources: [AudioCache.kt:78](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/AudioCache.kt:78), [Downloads.kt:89](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/download/Downloads.kt:89), [Downloads.kt:494](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/download/Downloads.kt:494), [Downloads.kt:1329](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/download/Downloads.kt:1329), [DownloadStore.kt:19](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/download/DownloadStore.kt:19).

### 24.3 Lyrics, artwork, and listening records

Lyrics are resolved by a shared repository across configured providers, with timing/quality choices and caching. Word-synced lyrics, line-synced lyrics, translation/romanization, and analysis phrase evidence are different products. A line timestamp is not an exact word boundary unless the data supports it.

Artwork/Canvas have their own loading/cache policy. Canvas is video and has a separate cache from audio. App language is also supplied to the YouTube client. Replay/listening statistics are initialized process-wide and have device-local persistence with optional backup/sync.

Sources: [LyricsRepository.kt:67](/home/boxes/bitchord-mix/shared/src/jvmSharedMain/kotlin/com/music/bitchord/data/lyrics/LyricsRepository.kt:67), [BitChordApplication.kt:139](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt:139), [BitChordApplication.kt:154](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt:154), [BitChordApplication.kt:233](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt:233).

### 24.4 Accounts and sensitive state

The application restores an active account/session/profile and installs the cookie into the network client before authenticated resolution. Source configuration and auth stores use the project's encrypted-preferences abstraction and recovery/degradation policy. This document did not inspect private stored credentials or certify encryption under every platform failure mode.

Permissions include network/state, foreground media/data work, notifications, local media reading, legacy storage where applicable, Bluetooth connection/name access, audio settings, vibration, and package installation requests. Optional USB host support and native-library declarations are not the same as runtime grants. The merged package includes library-added permissions such as boot reception; source manifest text alone is not a complete merged-manifest inventory.

Sources: [BitChordApplication.kt:144](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt:144), [SourceRegistry.kt:143](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/SourceRegistry.kt:143), [AndroidManifest.xml:5](/home/boxes/bitchord-mix/app/src/main/AndroidManifest.xml:5).

### 24.5 Integrations

- **Last.fm/ListenBrainz/scrobbling:** settings and startup delivery/retry components exist; successful delivery was not tested here.
- **Discord presence:** uses a separate network integration; presence is not a playback clock or AutoMix execution authority.
- **Spotify library/import/Canvas:** token/provider integration is installed by application startup; it is not a promise that Spotify supplies every audible stream.
- **WebDAV/SMB/local audio:** source and artwork integration exist; permissions/network credentials and file compatibility remain runtime conditions.
- **Android Auto/media buttons/widgets/Quick Settings:** service and manifest endpoints expose transport through the app's session ownership.
- **Wear:** phone-side data/command/stream endpoints exist, but this APK bundles no companion installer APK.
- **Cast/Listen Together:** use their own remote/session ownership described earlier, not local two-deck PCM mixing on every participant.

Sources: [BitChordApplication.kt:135](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt:135), [BitChordApplication.kt:194](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt:194), [AndroidManifest.xml:126](/home/boxes/bitchord-mix/app/src/main/AndroidManifest.xml:126), [AndroidManifest.xml:631](/home/boxes/bitchord-mix/app/src/main/AndroidManifest.xml:631), [AndroidManifest.xml:701](/home/boxes/bitchord-mix/app/src/main/AndroidManifest.xml:701), [app/build.gradle.kts:470](/home/boxes/bitchord-mix/app/build.gradle.kts:470).

### 24.6 Backup and update

`Backup` exports typed preferences except credentials and the listening record. It deliberately excludes bulk audio cache/download/artwork content. Values retain their preference types so an imported decimal does not silently change a Float preference into a Double. Parsing/schema/app checks happen before applying the import. That pre-validation is not proof of a cross-store transactional rollback if later I/O fails.

Drive backup has its own account/device identity and scheduling preferences, separate from the settings replaced by restore. It can push this device's data and merge peer listening via device-aware logic, with a mutex preventing overlapping runs. The default frequency value alone does not mean an unconnected install has granted Drive access.

The updater queries the fork's latest GitHub release, compares versions/assets, downloads into cache, and hands the APK through FileProvider to Android's installer. The system's unknown-app permission and package signature/version rules still apply. No update, install, or restore was executed for this document.

Sources: [Backup.kt:21](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/stats/Backup.kt:21), [Backup.kt:126](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/stats/Backup.kt:126), [DriveBackup.kt:48](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/backup/DriveBackup.kt:48), [AppUpdateChecker.kt:23](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/AppUpdateChecker.kt:23).

<a id="evidence"></a>
## 25. Verification evidence and remaining limits

### 25.1 Retained host test reports

Existing XML was parsed programmatically, not counted from the delivery prose:

| Report set | XML suites | Cases | Failures | Errors | Skipped | Executed non-skipped cases |
|---|---:|---:|---:|---:|---:|---:|
| `djmix-core` JVM | 32 | 275 | 0 | 0 | 0 | 275 |
| App prodDebug unit tests | 253 | 2,113 | 0 | 0 | 13 | 2,100 |

The retained core XML timestamps range from `2026-12-05T05:47:18.703Z` to `2026-12-05T05:47:25.425Z`. App XML ranges from `2026-12-05T06:48:18.044Z` to `2026-12-05T06:48:45.476Z`. An up-to-date Gradle test task can report build success without producing freshly executed cases; the XML timestamps are retained honestly here.

The negative-lead suite has three non-skipped, zero-failure cases with timestamp `2026-12-05T06:48:45.315Z`:

- `preRollIsDroppedAndTheRegionAnchorsAtZero`
- `aNonNegativeStartIsUntouched`
- `anEntirelyPreRollRegionIsRefused`

Those tests exercise the helper logic. They do not run Android MediaCodec on the owner's actual Opus/WebM file. Existing admission/retry/session tests provide host regression coverage, not physical playback acceptance.

Sources: [core test-result directory](/home/boxes/bitchord-mix/djmix-core/build/test-results/jvmTest), [app test-result directory](/home/boxes/bitchord-mix/app/build/test-results/testProdDebugUnitTest), [negative-lead XML](/home/boxes/bitchord-mix/app/build/test-results/testProdDebugUnitTest/TEST-com.music.bitchord.playback.smart.AudioDecoderNegativeLeadTest.xml), [AudioDecoderNegativeLeadTest.kt](/home/boxes/bitchord-mix/app/src/test/java/com/music/bitchord/playback/smart/AudioDecoderNegativeLeadTest.kt).

### 25.2 What was freshly checked for this reference

- Live Git branch/HEAD and dirty status.
- APK checksum, byte size, package/version/SDK/ABI badging.
- Signature verification and certificate fingerprint.
- ZIP alignment at the selected page-alignment check.
- Native-library inventory and ELF load-segment alignment.
- DEX inventory/size.
- Bundled weight hashes and model-registry entries.
- Recipe inventory, enabled flags, step counts, source-asset byte equivalence, and compiled-registry semantic equivalence.
- Current source wiring for planner, preparation, models, admission, state, and execution boundaries.
- Existing XML totals and relevant regression-case names.

No new app build, dependency installation, unit suite, host render, phone installation, network-provider smoke test, or physical playback run was needed or performed to write this document.

### 25.3 Important limitations—not a new work plan

1. **Source provenance:** this is a dirty checkout, not a tagged reproducible source release. File/version matches do not prove all binary/source correspondence.
2. **Musical acceptance:** owner says working but imperfect. No new comparative real-song listening establishes superiority over vc94 or club-level Festival quality.
3. **Device behavior:** no fresh runtime trace establishes phone reliability, thermal behavior, cancellation latency, handover accuracy, or every output route.
4. **Admission is permissive:** missing native probe and advisory failures can be admitted. READY is not a six-gate musical pass.
5. **Calibration is single-pass:** the reported repair is not a measured post-repair rerender. Probe downsampling is not full-rate output proof.
6. **Routing differs by mode:** the strict catalog evaluator is not the universal live Club/Festival gate.
7. **Disabled catalog entries:** shipped assets and technique enum names include moves that are disabled or unreachable by the normal catalog filter.
8. **Optional weights:** no phone-private model inventory was read. Bundled, downloadable, staged, and dormant entries must stay distinct.
9. **Source matching:** alternate masters/renditions can invalidate timing assumptions despite similar metadata. Fingerprint hashes are not necessarily raw-audio hashes.
10. **UI failure visibility:** the chip suppresses FAILED text; a terminal failure can look like lost progress until diagnostics/retry explain it.
11. **Storage recovery:** normal migrations are additive, but database-open recovery can delete the AutoMix database.
12. **Integration scope:** source/API auth, remote-party server, Cast, Drive, Wear, USB, DSD and codecs were not end-to-end tested here.
13. **Historical documents:** old architecture/ADRs/masterplans are reference, not implementation truth or unfinished tasks automatically reactivated by this file.

<a id="reviewer"></a>
## 26. Reproduction commands and reviewer reading path

### 26.1 Verify the selected artifact without rebuilding

Run from the repository root on the designated devbox. These commands inspect the existing APK; they do not install it:

```sh
sha256sum app/build/outputs/apk/prod/release/bitchord-mix-vc111-prod-release.apk

aapt2 dump badging app/build/outputs/apk/prod/release/bitchord-mix-vc111-prod-release.apk

apksigner verify --verbose --print-certs \
  app/build/outputs/apk/prod/release/bitchord-mix-vc111-prod-release.apk

zipalign -c -P 16 4 \
  app/build/outputs/apk/prod/release/bitchord-mix-vc111-prod-release.apk
```

The repository release audit requires explicit version overrides because its default identity is older:

```sh
AUDIT_EXPECTED_VERSION_NAME='1.10.1-mix+16' \
AUDIT_EXPECTED_VERSION_CODE=111 \
  ./tools/audit-apk.sh \
  app/build/outputs/apk/prod/release/bitchord-mix-vc111-prod-release.apk
```

That audit command is a reproduction reference, not a newly executed full audit in this documentation task. Inspect its SDK/temp-path assumptions before running in another environment. Its checks include package/signature, non-debug shape, model/native payload identities, recipe count, vendor-runtime absence, ELF alignment, and ZIP alignment.

Source: [audit-apk.sh](/home/boxes/bitchord-mix/tools/audit-apk.sh).

### 26.2 Test/build commands are not permission to run them now

The recorded regression command used:

```sh
./gradlew :app:testProdDebugUnitTest --tests '*AudioDecoderNegativeLeadTest*' \
  --console=plain --max-workers=2
```

The retained broader host check used core JVM and app prodDebug unit tests:

```sh
./gradlew :djmix-core:jvmTest :app:testProdDebugUnitTest --console=plain
```

Other appropriate entry points, when a later task actually requires them:

```sh
./gradlew :djmix-core:lintRecipes
./gradlew :app:assembleDevDebug
./gradlew :app:assembleProdRelease -Pbitchord.bundleWear=false
```

These can create outputs/resolve dependencies and are not read-only verification. Full release builds previously encountered memory pressure before a later successful/up-to-date completion in the supplied history. Do not turn a machine resource termination into a compiler diagnosis, and do not treat a final `assemble` success as a fresh execution of every earlier task.

Only install when explicitly requested, to the intended device. The preservation rule is replacement installation, not uninstall/data clear:

```sh
adb install -r app/build/outputs/apk/prod/release/bitchord-mix-vc111-prod-release.apk
```

That install was **not** run here. Signature compatibility with the installed package and device runtime behavior would still need verification. Reused versionCode/filename makes checksum verification especially important.

### 26.3 Efficient reading order

| Order | Read | Question it answers |
|---:|---|---|
| 1 | [AGENTS.md](/home/boxes/bitchord-mix/AGENTS.md) | Product standard, preservation rules, authoritative scope |
| 2 | [settings.gradle.kts](/home/boxes/bitchord-mix/settings.gradle.kts), [app manifest](/home/boxes/bitchord-mix/app/src/main/AndroidManifest.xml) | Modules and Android entry points |
| 3 | [BitChordApplication.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt), [PlayerConnection.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlayerConnection.kt) | Startup and UI/session boundary |
| 4 | [PlaybackService.kt:2376](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:2376), [PrepCoordinator.kt:1075](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PrepCoordinator.kt:1075) | Real preparation dependencies and request gates |
| 5 | [TrackAnalysis.kt](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/TrackAnalysis.kt), [TrackAnalyzer.kt:428](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt:428) | What evidence exists and who produces it |
| 6 | [TransitionPlanSelector.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/TransitionPlanSelector.kt), [PairPlanner.kt:90](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/PairPlanner.kt:90) | Actual routing, not historical names |
| 7 | [ClubEnginePlanner.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt), [ArchetypeChoreographer.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ArchetypeChoreographer.kt) | Mode-specific musical construction |
| 8 | [RecipeInterpreter.kt:211](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/RecipeInterpreter.kt:211), [PlaybackPlanConcretizer.kt](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/djmix/PlaybackPlanConcretizer.kt) | Frozen decision to executable geometry/automation |
| 9 | [PairPreparer.kt:1429](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt:1429), [StemWindowPlanner.kt:126](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/StemWindowPlanner.kt:126) | Analysis/plan/PCM/stem preparation |
| 10 | [PreparedSessionManager.kt:108](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt:108), [Vc108Contracts.kt:188](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/Vc108Contracts.kt:188) | Probe and actual admission contract |
| 11 | [MixMachine.kt:588](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachine.kt:588), [MixExecutor.kt:280](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:280) | State/effect ownership and deadlines |
| 12 | [LoopMixSession.kt:143](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixSession.kt:143), [LoopMixPort.kt:143](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixPort.kt:143), [LoopMixDriver.kt:70](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/LoopMixDriver.kt:70) | Native lifetime, audible clock, and handover |
| 13 | [MixUiProjection.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixUiProjection.kt), [AutomixUiFormatting.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/ui/djmix/AutomixUiFormatting.kt) | Honest countdowns, progress, and hidden terminal chip |
| 14 | [DjmixServices.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/DjmixServices.kt), [DjmixDatabase.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/store/DjmixDatabase.kt) | Process persistence, ratings, diagnostics, recovery |
| 15 | [AudioDecoderNegativeLeadTest.kt](/home/boxes/bitchord-mix/app/src/test/java/com/music/bitchord/playback/smart/AudioDecoderNegativeLeadTest.kt), [NativeSessionAdmissionTest.kt](/home/boxes/bitchord-mix/app/src/test/java/com/music/bitchord/playback/djmix/NativeSessionAdmissionTest.kt), [FailedPairRetryTest.kt](/home/boxes/bitchord-mix/app/src/test/java/com/music/bitchord/playback/djmix/FailedPairRetryTest.kt) | Regression intent and host-proof limits |

Read neighboring implementations/tests for a concrete review question rather than ingesting the entire archive. This reference intentionally does not reproduce every screen callback, every network-provider protocol, every decoder format, or every historical experiment. Its coverage is the application ownership model and the current AutoMix path in sufficient detail to locate and review the responsible code.

<a id="payload"></a>
## 27. APK payload appendix

### 27.1 Native-library inventory

All listed paths are relative to APK `lib/arm64-v8a/`. Byte sizes are uncompressed.

| Library | Bytes | Role / interpretation |
|---|---:|---|
| `libandroidx.graphics.path.so` | 10,096 | AndroidX graphics support |
| `libbitchord_analysis.so` | 609,312 | App native analysis |
| `libbitchord_dsd.so` | 271,024 | DSD support |
| `libbitchord_dst.so` | 12,480 | DST support |
| `libbitchord_exclusive.so` | 580,416 | Exclusive-output support |
| `libbitchord_loopmix.so` | 609,760 | Native transition renderer |
| `libbitchord_stretch.so` | 412,080 | Stretch support |
| `libbitchord_usb.so` | 344,280 | Direct USB support |
| `libconscrypt_jni.so` | 2,103,592 | Cryptographic/TLS dependency |
| `libffmpegJNI.so` | 2,106,008 | FFmpeg integration |
| `libonnxruntime.so` | 34,208,672 | CPU ONNX Runtime core |
| `libonnxruntime4j_jni.so` | 92,064 | ORT Java JNI bridge, not a duplicate core |
| `libquickjs.so` | 787,936 | QuickJS dependency/module execution |
| `libspake2.so` | 28,192 | Pairing-related dependency |

The seven `libbitchord_*.so` names are a subset of the fourteen total libraries, not the entire native payload. No QNN/SNPE/vendor-DSP runtime library was found in that inventory. Native support code is not a record of a feature having run.

### 27.2 Selected identity hashes

| Payload | SHA-256 |
|---|---|
| `libbitchord_loopmix.so` | `fc3ffb3ca526aac9930ae899ace4bf9170885f5791232612f60c56e9d158ba39` |
| `libbitchord_analysis.so` | `3bffd99f7316ef602bcfef98ca0271b43ee53fc2ca2cd1ba73456660db5ab7e4` |
| `libonnxruntime.so` | `fcec92f4ef56964a2ba312cfcadbdbe03070a3165069712a41b4ce7115efa61f` |
| `libonnxruntime4j_jni.so` | `8aaa915aef02d237b45a5d13a6745e95eed7713a957a4ebc88242aacaafbfc2c` |

### 27.3 Registry entries are not all weight files

The packaged model registry names Nirovi CPU/QNN, Syvenu CPU/QNN, SCNet dynamic placeholder, pinned SCNet, vocal fallback, and Beat This! fallback. Only the two CPU `.ort` weights are actually bundled here. QNN registry entries have pending addon checksums, and the dynamic SCNet placeholder is unpinned. The registry's `minEngine` of `3.0.0` is a contract compatibility value, not Android versionCode `111`.

<a id="appendix"></a>
## 28. Source snapshot and glossary

### 28.1 Existing tracked modifications at inspection

These files were already modified before the documentation task. They were not reverted, committed, rebuilt, or claimed as changes made for this document:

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
- [ArchetypeChoreographer.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ArchetypeChoreographer.kt)
- [ClubEnginePlanner.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt)
- [PlaybackGeometryQualification.kt](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/loopmix/PlaybackGeometryQualification.kt)
- [PlaybackPlanConcretizerDropAndLoopTest.kt](/home/boxes/bitchord-mix/shared/src/commonTest/kotlin/com/music/bitchord/playback/djmix/PlaybackPlanConcretizerDropAndLoopTest.kt)
- [AnalysisStore.kt](/home/boxes/bitchord-mix/shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/AnalysisStore.kt)

Relevant already-untracked regressions included [AudioDecoderNegativeLeadTest.kt](/home/boxes/bitchord-mix/app/src/test/java/com/music/bitchord/playback/smart/AudioDecoderNegativeLeadTest.kt), [FailedPairRetryTest.kt](/home/boxes/bitchord-mix/app/src/test/java/com/music/bitchord/playback/djmix/FailedPairRetryTest.kt), and [Vc110NativeSessionAdmissionTest.kt](/home/boxes/bitchord-mix/djmix-core/src/commonTest/kotlin/com/music/bitchord/djmix/core/machine/Vc110NativeSessionAdmissionTest.kt). Other pre-existing untracked material was preserved and is not treated as an implementation dependency or authoritative instruction.

### 28.2 Glossary

| Term | Meaning in this application |
|---|---|
| A / OUT | Currently outgoing recording/deck |
| B / IN | Incoming recording/deck |
| Pair | Outgoing/incoming transition opportunity, guarded by generation and surrounding queue context |
| Generation | Cancellation/ownership token for a preparation/execution attempt |
| Plan ID | Identity of the frozen plan within that lifecycle |
| Player epoch | Lifetime boundary for a controller/player instance; retained values may outlive it, native handles may not |
| Frozen exit | Source coordinate where the transition timeline starts/takes over according to its concrete mapping |
| Entry cue | Incoming source coordinate chosen by the planner |
| Approach | Solo/lead-in part of a choreographed transition, potentially with tempo movement |
| Swap / strike | Musical ownership/payoff point, not necessarily the first audible incoming sample |
| Release / handover / adoption | Related but distinct points for native ending, ordinary-source splice, and media-session player ownership |
| Loop carry | Reusing rhythmic material to sustain a transition; separated vocals may use another source timeline |
| Dry / no-stem variant | Execution without the required separated-stem treatment; not automatically the same musical gesture |
| Safe / hero tier | Early no-stem runnable preparation versus optional stem-capable upgrade before commit |
| Probe | Diagnostic rendered measurement for a prepared candidate, not physical phone output |
| Acoustic verdict | Report classification such as PASSED, REPAIRED, FAILED, NO_PROBE |
| Admission | Separate decision allowing/refusing a session; only measured non-finite/clipping defects veto in the ordinary shared rule here |
| READY | Execution prerequisites/native session accepted for this plan—not owner listening acceptance |
| MOVED | Later target with new preparation generation after the old opportunity cannot be met |
| Classic fallback | Non-native transport/fade path, separately mode-gated |
| Provenance | Captured source/model/producer identity for evidence; never inferred solely from current constants |
| Retained evidence | Existing XML/reports/history read now, not tests rerun now |

**Bottom line:** vc111 is a functioning but imperfect Android player with a generation-scoped AutoMix pipeline. Planning, PCM coverage, optional separation, native assembly, acoustic diagnostics, execution admission, audible takeover, and player handover are separate contracts. Understanding those boundaries—and the mode-specific routing and permissive admission rule—is necessary to review this release without mistaking a preview, percentage, passing host suite, or signed APK for a musically accepted phone transition.
