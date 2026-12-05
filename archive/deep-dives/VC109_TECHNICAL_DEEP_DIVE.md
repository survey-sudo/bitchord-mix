# BitChord Mix vc109 — complete APK and system reference

**Release:** `1.10.1-mix+14` · **versionCode:** `109` · **engine family:** ClubEngine  
**Application ID:** `com.music.bitchord.loopfix`  
**Source snapshot:** `3ff89c8bfca0b175c132134bddbe29b922ce3ffa`, branch `vc109`  
**Document date:** December 4, 2026, UTC  
**Repository:** <https://github.com/survey-sudo/bitchord-mix.git>

This is one self-contained Markdown reference for the phone APK, its application architecture, and its AutoMix engine. It explains the main execution paths, ownership rules, models, DSP, persistence, controls, and available verification evidence.

It is not a dump of every resource or source line. It is not a claim that every screen, service, model, and audio route passed physical-device testing.

> **The release's actual evidence boundary:** the inspected APK matches the retained packaging audit. All 27 canonical audition cases pass individually. The combined audition report remains **FAIL**, because only 4 of 12 owner-track cases pass. All three retained final strict DSP timing runs also fail. Physical Android playback and listening acceptance remain unverified here.

## Contents

- [1. Identity, scope, and evidence rules](#1-identity-scope-and-evidence-rules)
- [2. What this application is](#2-what-this-application-is)
- [3. Modules and system architecture](#3-modules-and-system-architecture)
- [4. The rest of the music application](#4-the-rest-of-the-music-application)
- [5. What the APK contains](#5-what-the-apk-contains)
- [6. Startup and process ownership](#6-startup-and-process-ownership)
- [7. From a catalogue item to audio bytes](#7-from-a-catalogue-item-to-audio-bytes)
- [8. Normal playback, DSP, and output routes](#8-normal-playback-dsp-and-output-routes)
- [9. Permissions, credentials, and trust boundaries](#9-permissions-credentials-and-trust-boundaries)
- [10. Important settings and defaults](#10-important-settings-and-defaults)
- [11. AutoMix from beginning to end](#11-automix-from-beginning-to-end)
- [12. Contracts, identity, and the four clocks](#12-contracts-identity-and-the-four-clocks)
- [13. Models and execution providers](#13-models-and-execution-providers)
- [14. Musical perception](#14-musical-perception)
- [15. Subtle, Club, and Festival](#15-subtle-club-and-festival)
- [16. Planning, placement, and tempo bridges](#16-planning-placement-and-tempo-bridges)
- [17. Preparation lanes and stems](#17-preparation-lanes-and-stems)
- [18. State machine and deadlines](#18-state-machine-and-deadlines)
- [19. Native acoustic verification and repair](#19-native-acoustic-verification-and-repair)
- [20. Materialization, compilation, and validation](#20-materialization-compilation-and-validation)
- [21. Native rendering and resource ownership](#21-native-rendering-and-resource-ownership)
- [22. The ClubEngine DSP signal path](#22-the-clubengine-dsp-signal-path)
- [23. Sink takeover and incoming-player handover](#23-sink-takeover-and-incoming-player-handover)
- [24. Fallback, refusal, and recovery](#24-fallback-refusal-and-recovery)
- [25. Memory, cancellation, and critical windows](#25-memory-cancellation-and-critical-windows)
- [26. Persistence, migration, and learning](#26-persistence-migration-and-learning)
- [27. What the interface can truthfully say](#27-what-the-interface-can-truthfully-say)
- [28. Telemetry and diagnostic evidence](#28-telemetry-and-diagnostic-evidence)
- [29. The audition harness](#29-the-audition-harness)
- [30. Canonical audition results](#30-canonical-audition-results)
- [31. Owner-track results](#31-owner-track-results)
- [32. Tests, packaging audit, and DSP timing](#32-tests-packaging-audit-and-dsp-timing)
- [33. What remains unproven](#33-what-remains-unproven)
- [34. Worked execution and fault isolation](#34-worked-execution-and-fault-isolation)
- [35. Inspection and reproduction commands](#35-inspection-and-reproduction-commands)
- [36. Source navigation and glossary](#36-source-navigation-and-glossary)

## 1. Identity, scope, and evidence rules

### Exact artifact

| Property | Observed value |
| --- | --- |
| Application ID | `com.music.bitchord.loopfix` |
| versionCode | `109` |
| versionName | `1.10.1-mix+14` |
| Upstream base declared by the root build | `v1.10.1` |
| Source branch at inspection | `vc109` |
| Source commit | `3ff89c8bfca0b175c132134bddbe29b922ce3ffa` |
| Minimum Android API | `26` |
| Compile / target SDK | `36` / `36` |
| Packaged native ABI | `arm64-v8a` |
| APK size | `51,495,757` bytes |
| APK SHA-256 | `3775b48c0f180ca3748fb61868420041cf21cd232d3e15f14f17421c5a6a2aea` |

The inspected file is [app-prod-arm64-v8a-release.apk](/home/boxes/bitchord-mix/app/build/outputs/apk/prod/release/app-prod-arm64-v8a-release.apk). The release pack also contains [bitchord-mix-vc109-prod-release.apk](/tmp/vc109-golden-audition/bitchord-mix-vc109-prod-release.apk).

Source identity comes from the live checkout and [root build declarations](/home/boxes/bitchord-mix/build.gradle.kts). Android boundaries come from [app/build.gradle.kts](/home/boxes/bitchord-mix/app/build.gradle.kts).

The implementation commit is `74902931`; the version-bump commit is `3ff89c8b`. This document does not create, push, or approve a release.

### Evidence vocabulary

| Label | Meaning | What it does not establish |
| --- | --- | --- |
| **Source** | Behavior or policy visible at the stated commit | That the path ran successfully on a phone |
| **APK inspection** | A file, hash, or entry observed in the packaged APK | Full runtime behavior or musical quality |
| **Retained test evidence** | An existing log, XML report, JSON report, or rendered WAV | A new test run during this documentation pass |
| **Device evidence** | Measurement from an identified Android device and installed artifact | Available here unless explicitly stated |
| **Listening judgment** | A person's assessment of audible results | A substitute for timing, clipping, or identity checks |

Fresh documentation work inspected source, APK ZIP entries, hashes, JSON reports, and retained test XML. It did not rebuild, install, rerun the full audition sweep, or perform physical-device playback.

Names such as `Vc108Choreography`, `VC108_DRY`, and `vc108_dsp_test` still appear inside vc109. They are retained identifiers, not proof that the artifact is vc108.

The old [CURRENT_STATE.md](/home/boxes/bitchord-mix/docs/knowledge/CURRENT_STATE.md) describes a vc103-era snapshot. It is not current vc109 acceptance evidence. The earlier vc108 Anytype walkthrough supplies historical context only.

Anytype is the project knowledge base, in the space with suffix `xqchgfzxu6j7`. This document was prepared after reading its earlier walkthrough. Repository Markdown and Anytype do not mirror each other automatically.

## 2. What this application is

BitChord Mix is a music application with a source-resolution layer, a playback service, a Compose interface, and a native transition engine.

It has two related but different jobs:

1. Find, organize, download, and play music.
2. Prepare and execute musical transitions between queue items.

Ordinary playback does not require successful stem separation or an advanced transition. AutoMix adds analysis, planning, preparation, and a generated two-deck audio stream.

ClubEngine is not a second music application. It is a coordinated path inside the existing application.

```text
Listener
  |
  v
Compose screens, player controls, settings, queue
  |
  v
PlaybackService / controller
  |                             |
  | ordinary playback           | AutoMix preparation
  v                             v
SourceResolver                  TrackAnalyzer / PairPreparer
  |                             |
Local/download/cache/network    Pure planner + frozen contracts
  |                             |
Media3 decoder                  Decode exact source regions
  |                             |
PrecisionAudioSink              Compile + native PCM verify/repair
  |                             |
  |<-------- prepared LoopMixSession
  v
One audible sink / generated stereo transition
  |
  v
Incoming player takes ownership
```

The system's central invariant is stronger than “a plan exists.” The audible session must match the current track pair, generation, source regions, geometry, and installed script.

A second invariant protects the audio callback. Slow network, model loading, separation, database access, and native preparation belong on workers.

## 3. Modules and system architecture

[settings.gradle.kts](/home/boxes/bitchord-mix/settings.gradle.kts) defines the build boundaries.

| Module or area | Responsibility |
| --- | --- |
| `app` | Android lifecycle, service, source integration, settings, workers, native-session adaptation, platform UI |
| `shared` | Shared playback contracts, analysis/model support, geometry, choreography support, status models |
| `sharedUi` | Shared Compose screens and player presentation |
| `djmix-core` | Serializable contracts, pure planning, recipes, state-machine decisions, acoustic-report logic, taste logic |
| `djmix-render` | JVM flag-bundle replay; no Android/JNI runtime dependency |
| `djmix-analysis` | Host analysis and audition command-line tools; not an app/shared runtime dependency |
| `native/loopmix` | C++ two-deck renderer, transport, DSP, probes, and host adapters |

The `app` module is included when an Android SDK path is available. TV and Wear application inclusions are commented out as separate products.

The phone manifest still contains Wear-related integration. That does not mean the phone APK embeds a watch APK. Direct ZIP inspection found no embedded watch APK.

The architecture separates decisions from effects:

- Core code decides what a valid transition means.
- Android adapters resolve sources, decode regions, and schedule work.
- Native code renders the prepared plan.
- UI code describes committed execution facts.
- Host tooling measures exported audio independently.

These boundaries matter during debugging. A successful pure planner test cannot validate an Android sink handover. A native render can pass while independent beat analysis fails.

## 4. The rest of the music application

The APK is more than its DJ engine. The following table describes source capabilities, not a fresh end-to-end service certification.

| Area | Role in the application | Runtime dependency or limitation |
| --- | --- | --- |
| Home, Explore, Search, Mixes | Browse and discover catalogue items | Remote catalogue availability and account state |
| Library and detail screens | Present saved music, collections, playlists, and metadata | Local state and any remote synchronization |
| Queue and Now Playing | Select the active item, upcoming items, transport actions, and playback presentation | Playback-service ownership |
| Lyrics | Present lyric data; available timed spans also inform AutoMix phrase protection | Timing coverage and lyric accuracy vary |
| Sources | Configure user-supplied addons and control built-in source participation | Source policy, server availability, recording matching |
| Downloads | Persist jobs and downloaded metadata; recover interrupted work | Storage, source download permission, network policy |
| Playlist synchronization | Keep selected download collections aligned | User choices and source/account availability |
| Local audio | Browse and play permitted local media | Android media/storage permissions |
| Equalizer and output settings | Configure sound processing and output policy | The active PCM route and device capabilities |
| Accounts and scrobbling | Manage supported authentication and listening integrations | External services and valid credentials |
| Spotify-related screens | Expose supported Spotify integration surfaces | Not proof of native Spotify audio decoding |
| Listen Together | Coordinate shared-listening state and sessions | Network connection and remote participants |
| Discord integration | Login/presence and listening presentation | Account, network, and service policy |
| Drive backup and device views | Manage backup/synchronization state | Google authorization, network, and stored state |
| Listening history and statistics | Record and present listening activity | Local persistence and configured synchronization |
| Widgets and quick-settings tile | Offer Android playback entry points | Running service and Android lifecycle rules |

Representative owners include [Downloads](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/download/Downloads.kt), [PlaylistSync](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/download/PlaylistSync.kt), [ListenTogether](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/listentogether/ListenTogether.kt), [DriveBackup](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/backup/DriveBackup.kt), and [ListeningStats](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/stats/ListeningStats.kt).

The main shared screens live under [sharedUi screens](/home/boxes/bitchord-mix/sharedUi/src/jvmSharedMain/kotlin/com/music/bitchord/ui/screens). Android integration screens live under [app screens](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/ui/screens).

The presence of a screen or integration class establishes implementation surface. It does not establish that a remote service accepted authentication during this review.

## 5. What the APK contains

### Code and native libraries

Direct ZIP inspection found 14 native libraries, all under `lib/arm64-v8a/`:

| Library | Role indicated by source/build ownership |
| --- | --- |
| `libbitchord_loopmix.so` | Native two-deck transition renderer |
| `libbitchord_analysis.so` | Native analysis support |
| `libbitchord_stretch.so` | Time-stretch integration |
| `libbitchord_exclusive.so` | Exclusive-output integration |
| `libbitchord_usb.so` | USB audio integration |
| `libbitchord_dsd.so` | DSD support |
| `libbitchord_dst.so` | DST support |
| `libonnxruntime.so` | ONNX Runtime core |
| `libonnxruntime4j_jni.so` | ONNX Runtime Java bridge |
| `libffmpegJNI.so` | FFmpeg integration |
| `libquickjs.so` | JavaScript module execution |
| `libconscrypt_jni.so` | Cryptography/TLS support |
| `libspake2.so` | SPAKE2 support |
| `libandroidx.graphics.path.so` | AndroidX path support |

Library presence is not evidence that every codec, peripheral, or output mode was exercised.

The retained packaging audit reports two DEX files totaling `22,058,836` bytes. DEX files contain Android executable bytecode.

### Recipe assets

The APK contains 28 recipe JSON files:

- `S1`, `S2`, `S3`, `S4`, `S5`, `S6`.
- `C1`, `C2`, `C3`, `C4`, `C5`, `C6`, `C7`, `C8`, `C9`.
- `F1`, `F2`, `F3`, `F4`, `F5`, `F6`, `F7`, `F8`, `F9`, `F10`, `F11`, `F12`, `F_LOOP_CARRY`.

Recipe IDs are not a list of all audible techniques. Choreography can select and parameterize behavior beyond a recipe's display label.

### Bundled model assets

Only two model-weight assets were found: `assets/nirovi_int8.ort` and `assets/syvenu.ort`. The APK also contains the model registry, `models.json`.

SCNet, UMX vocal separation, Beat This!, and external structure weights are not automatically bundled because the source knows their names.

### Build and signing

Release minification and resource shrinking are enabled. The root build pins R8 `8.13.23`.

Signing configuration comes from external/local configuration. A source checkout alone is not possession of the fork signing key.

The retained [APK audit](/tmp/vc109-golden-audition/apk-audit.log) reports a non-debuggable APK, one expected fork signer, v2/v3 signatures, aligned native ELF segments, and successful `zipalign -P 16` verification. Its final verdict is `APK OK`.

That audit is packaging evidence. It does not clear the musical or DSP timing failures described later.

## 6. Startup and process ownership

[BitChordApplication](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt) installs platform hooks and initializes process-level services.

Its startup includes source storage, authentication restoration, settings, asynchronous DJ-service hydration, model installation, output capability state, downloads, history, statistics, and integrations.

Important ownership boundaries:

- Application initialization owns process-lived repositories and service access.
- `PlaybackService` owns Android playback and media-session integration.
- `CrossfadeController` coordinates players and transition behavior.
- `DjmixServices` retains analysis, history, flags, taste, telemetry, and archived transition context across player/controller lifetimes.
- Prepared sessions own native renderers for specific frozen generations.

[DjmixServices](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/DjmixServices.kt) distinguishes retained facts from native handles. A retained archive can survive a player epoch. A retired renderer cannot be revived by that archive.

An explicit rating identifies one archived plan and generation. It must not attach to whichever transition row happens to be newest for the same pair.

The application also installs an AutoMix crash-loop guard. This is recovery logic, not proof that the current build never crashes.

The [manifest](/home/boxes/bitchord-mix/app/src/main/AndroidManifest.xml) declares the launcher activity, playback service, media-button receiver, download service, widgets, tile, and file provider. Several components are externally reachable by design. Their existence is not a substitute for reviewing each caller-validation path.

## 7. From a catalogue item to audio bytes

A catalogue track ID is a logical identity. It is not necessarily a unique file, recording, codec, URL, or master.

[SourceResolver](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/SourceResolver.kt) chooses a quality request and tries permitted sources.

The quality decision is centralized:

- `LOSSLESS` becomes `StreamRequest.Lossless`.
- An unlimited bitrate ceiling becomes `StreamRequest.Best`.
- A finite ceiling becomes `StreamRequest.Capped(maxKbps)`.

Downloads use their own quality setting. A source pin is a starting preference, not an unconditional prohibition on fallback.

### Source order and first-run policy

[SourceKind](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/SourceKind.kt) and [SourceRegistry](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/SourceRegistry.kt) own source participation and ordering.

User-added sources take precedence. Legacy module sources remain supported. JioSaavn follows, then YouTube Music.

YouTube is seeded on first run. JioSaavn is present but off until the user accepts its recording-match risk. A fresh installation with no configured addons therefore does not have an automatically supplied lossless catalogue.

User-added addon and module-index ordering can reflect the stored user order where their rank is shared.

### Addons versus modules

An addon answers a defined JSON protocol such as `/manifest.json`, `/search`, and `/stream`. It does not supply code to execute inside the app.

Legacy modules execute JavaScript through QuickJS. They cross a different trust boundary and need sandbox controls.

Source configuration can retain declared download permissions, selectable quality options, authentication support, and lossless-output requirements. A gated source can remain uncontacted when its required output is unavailable.

### Recording and rendition identity

Cross-source resolution must match the recording, not only a title string. Analysis and prepared regions must remain tied to the actual rendition.

This matters when two sources provide different masters, edits, live versions, leading silence, or duration. A good plan for one file can be wrong for another.

There are also two different decode jobs:

1. Media3 decodes the normal playback stream.
2. Preparation decodes exact source regions for analysis and native transition decks.

The second job does not make the first player's source clock irrelevant. Handover must reconcile them.

## 8. Normal playback, DSP, and output routes

[PrecisionAudioSink](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/audio/PrecisionAudioSink.kt) intercepts supported linear PCM before Media3 can bypass the custom processing path.

```text
Decoder PCM
  -> PCM boundary decode
  -> Float32 AudioBlock
  -> spatial processing
  -> equalizer
  -> transition processing
  -> loudness processing / required limiting
  -> PCM boundary encode
  -> delegate AudioSink
```

[DspChain](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/audio/DspChain.kt) defines this order. Loudness processing comes last because its limiter must see earlier processing.

Each player has its own sink. The audible sink owns output-status publication. An idle spare must not overwrite the audible route's format or exactness report.

### Precision does not mean guaranteed bit-perfect output

The internal processing representation is Float32. The normal Media3 delegate path outputs float or PCM16 according to route support and configuration.

It does not provide arbitrary PCM24 or PCM32 AudioTrack output simply because a source file or DAC advertises those formats.

Custom processing, normalization, mixing, resampling, and limiting can alter samples. “Lossless source,” “high-resolution file,” “Float32 DSP,” and “bit-perfect output” are different claims.

Separate USB/exclusive paths exist in the APK. Their capabilities require route-specific verification.

### Compressed passthrough and offload

The precision path cannot process compressed bitstreams as though they were decoded PCM. Unsupported non-linear input passes through the delegate path.

A feature that needs sample-level PCM cannot be inferred from an active compressed/offload route.

### Backpressure

A delegate can consume only part of an output buffer. The sink retains and drains that exact buffer before accepting new input.

Timestamps also survive partial consumption. Resetting a per-buffer frame count too early can duplicate timestamps or misplace a takeover splice.

## 9. Permissions, credentials, and trust boundaries

The source manifest declares the following permission families:

| Family | Declared permissions or purpose |
| --- | --- |
| Network | `INTERNET`, `ACCESS_NETWORK_STATE` |
| Background playback and work | `WAKE_LOCK`, `FOREGROUND_SERVICE`, media-playback/data-sync foreground-service permissions |
| User-visible controls | `POST_NOTIFICATIONS`, `VIBRATE` |
| Audio routing | `MODIFY_AUDIO_SETTINGS`, Bluetooth permissions |
| Local media | `READ_MEDIA_AUDIO`, legacy external-storage permissions with platform-specific handling |
| Updates | `REQUEST_INSTALL_PACKAGES` |
| Phone integration | `READ_PHONE_STATE` |

A manifest declaration is not evidence that Android granted a runtime permission. API-level restrictions still apply.

The application declares `largeHeap`, `allowBackup`, and backup/extraction rules. These declarations do not establish that every stored object is backed up or excluded safely. That requires examining the applicable rules and device behavior.

### Credential storage is not uniformly fail-closed

[EncryptedPrefs](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/auth/EncryptedPrefs.kt) attempts encrypted storage and repairs broken keysets.

Its general store can fall back to app-private plaintext preferences when encryption cannot initialize. Its encrypted-only API instead returns failure so callers can fail closed.

Therefore, “all credentials are always encrypted at rest” is not a justified blanket statement.

This document contains no account secrets, signing keys, tokens, model-download credentials, or private source-server URLs.

### Module sandbox

[ModuleSandboxPolicy](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/module/ModuleSandboxPolicy.kt) validates both URLs and resolved network addresses.

Key controls include:

- Remote module traffic cannot use arbitrary public plain HTTP.
- Private or loopback destinations require an eligible local base.
- Link-local metadata destinations are refused.
- DNS results are checked at connection time.
- Cross-host redirects retain only generic User-Agent headers.
- Response bodies, module size, redirects, memory, and evaluation time have limits.

The source constants include an 8 MiB response limit, 2 MiB module limit, three redirects, 64 MiB memory, and a 60-second evaluation timeout.

These are implemented controls, not a complete penetration-test result.

## 10. Important settings and defaults

[AppSettings](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/settings/AppSettings.kt) supplies defaults. Existing installations can retain different values.

| Setting | Source default |
| --- | --- |
| Wi-Fi audio quality | `LOSSLESS` |
| Cellular audio quality | `LOSSLESS` |
| Download quality | `LOSSLESS` |
| Wi-Fi-only downloads | `true` |
| Export downloads | `false` |
| Sync downloaded playlists | `false` |
| Download liked songs | `false` |
| Crossfade duration | `0` seconds |
| Smart fade enabled | `false` |
| AutoMix DJ level | `SUBTLE` |
| AutoMix performance mode | `BALANCED` |
| AutoMix stems | `true` |
| Windowed stems | `true` |
| Learn from reactions | `true` |
| Developer unlocked | `false` |
| AutoMix inspector | `true` |
| Skip silence | `false` |
| Preferred normal output encoding | `PCM_16` |
| Prefer USB DAC | `false` |
| Bit-perfect mode | `OFF` |
| Allow fixed USB volume | `false` |
| Convert for a limited DAC | `false` |
| Loudness normalization | `true` |
| Disable loudness processing on speaker | `true` |
| Dolby Atmos setting | `true` |
| Spatial audio setting | `false` |
| Equalizer | disabled; `DYNAMIC` mode, `FLAT` preset |
| Playback speed | `1.0f` |
| Theme | `DARK` |
| Autoplay | `true` |
| Sleep-timer fade-out | `true` |

Enabling stems requests a capability. It does not prove that the model is downloaded, the separation completed, or the audible session contains stems.

Likewise, a Dolby Atmos setting is not proof of a hardware decoder, licensed encoder, or active Atmos output.

The NPU default is tied to runtime availability. This build does not bundle a QNN runtime. See the next model section before interpreting an NPU-related control.

## 11. AutoMix from beginning to end

The main path is:

1. Identify the outgoing item, incoming item, and preparation generation.
2. Obtain analysis for the actual source rendition.
3. Collect available lyric spans, structure, and upcoming-track summaries.
4. Select a mode-compatible choreography and source placement.
5. Freeze the plan's exit, entry, duration, recipe, and musical intent.
6. Decode exact outgoing and incoming regions.
7. Build an immediately usable non-stem candidate when permitted.
8. Prepare stem-enhanced candidates on separate work lanes.
9. Materialize source positions and compile automation.
10. Build a native session and probe real rendered PCM.
11. Repair within the bounded policy; reject or replan if it cannot pass.
12. Publish the verified session for the same generation.
13. Arm the sinks before the playback deadline.
14. Render the transition through the outgoing sink.
15. Reveal the incoming player at the renderer's actual source position.
16. Retire the old player/session and retain diagnostic facts.

This is not “run the model when the next song starts.” Preparation can begin much earlier.

The production path coordinates [TrackAnalyzer](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt), [PairPreparer](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt), [PreparedSessionManager](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt), [MixExecutor](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt), and [LoopMixSession](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixSession.kt).

## 12. Contracts, identity, and the four clocks

### Main representations

| Representation | Meaning |
| --- | --- |
| `TrackAnalysisV3` | Serializable musical evidence for one track/rendition |
| `TransitionPlanV1` | Frozen musical decision and intended source placement |
| `RenderGeometryV1` | Concrete mapping between mix time and decoded source regions |
| `TransitionScriptV1` | Executable automation and rendering instructions |
| `LoopMixSession` | Prepared renderer, clock, geometry, and handover ownership |
| `CommittedExecutionDescriptor` | User-facing facts derived from the armed/running session |

[TransitionPlanV1](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/contracts/TransitionPlanV1.kt) identifies execution with `(outTrackId, inTrackId, generation)`. Structural equality alone is not execution identity.

Generation changes prevent late analysis or preparation from attaching to a different queue state. Plan IDs identify frozen decisions. Player epochs distinguish controller/player lifetimes.

### Four clocks

1. **Outgoing source clock:** position in Song A.
2. **Incoming source clock:** position in Song B.
3. **Mix clock:** time within the generated transition.
4. **Monotonic wall clock:** elapsed preparation, scheduling, and cancellation time.

The two source clocks do not advance identically when decks stretch, hold, loop, or run on.

`frozenExitMs` anchors the outgoing plan. `frozenEntryMs` anchors the incoming plan. Neither permits treating both songs as the same timeline.

`TempoKnot` maps a mix instant to a deck's source position. It can preserve exact double-precision seconds alongside millisecond fields.

A frame is one time step across all channels. A stereo frame contains two samples. Confusing samples with frames doubles or halves timing calculations.

Negative mix frames can represent preroll. They are not negative source positions by default.

The monotonic wall clock must not stop when the listener pauses or a player stalls. Playback position must not masquerade as elapsed compute time.

## 13. Models and execution providers

### Bundled weights

| Asset | Role | Bytes | SHA-256 |
| --- | --- | ---: | --- |
| `nirovi_int8.ort` | Beat/downbeat analysis | `7,948,784` | `7454d98ab6a88c0b7fe5e91c556b4766ebfabfe3d31ebd61187a033fed489387` |
| `syvenu.ort` | Vocal-presence analysis | `2,349,304` | `1866a5955ed6b0e80f807cb49f56af530121064b8ea5322026566126eb3cd4f3` |

Nirovi's registry input is `input_spectrogram`, shape `[1,1500,128]`. Its `beat` and `downbeat` outputs are logits with shape `[1,1500]`.

Syvenu uses a `mel` input `[1,-1,128]` and `presence` output `[-1,-1]`. Both registry entries use frontend `beat-mel-22k-1024-441-128`.

### Registered downloads, not bundled weights

| Model | Role | Registered bytes | Status |
| --- | --- | ---: | --- |
| `scnet.int8.onnx` | Four-part stem separation | `12,900,277` | Pinned external download |
| `vocals_umxhq_int8.onnx` | Vocal/two-stem separation support | `9,054,206` | Pinned external download |
| `beat_this_final0_q8.onnx` | Independent/refining beat model | `23,138,816` | Pinned external download |
| `nirovi-qnn`, `syvenu-qnn` | Optional addon entries | null | `addon-verified-pending` placeholders |
| `scnet-dyn-int8` | Experimental alternative | null | `unpinned-placeholder` |

The three pinned download hashes in [models.json](/home/boxes/bitchord-mix/app/src/main/assets/models.json) are:

- SCNet: `98228931494151762a1c4ab1ec7899a894b1f81fd4a509921a9d2f9bacc50845`.
- UMX vocals: `a2be987b55a29bc149d3a6ae99b08175d81f85ee292a8ea21f96c3a473bc94cb`.
- Beat This!: `7801f9c1adfd5ff193f37ececa3320bf1fda1ddee2bf7de341cea4c25ffd0acd`.

Registry metadata is not evidence that these files exist in an installed app's private storage.

### CPU, NNAPI, and QNN

[NpuSession](/home/boxes/bitchord-mix/shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/NpuSession.kt) resolves execution policy before opening a session.

The verified beat/vocal models use CPU ORT with an effective two-thread configuration. The source preserves requested and effective thread counts separately.

NNAPI is dormant by default. Its eligibility check needs an explicit unverified opt-in and an Android runtime.

QNN is not supplied as an alternate route around the release gate. The current entry point checks runtime availability and then requires a separately licensed runtime and verified model implementation.

Direct APK inspection found no QNN/vendor NPU `.so` files. A class named `NpuSession` does not establish NPU acceleration.

### Optional structure models are conditionally wired

This is not an unassigned-hook claim. Current source constructs an [OrtStructureModel](/home/boxes/bitchord-mix/shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/structure/OrtStructureModel.kt) adapter and can assign it to `AutomixV2Structure.model`.

[WholeTrackPipeline](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/WholeTrackPipeline.kt:339) performs that assignment when the adapter reports an available model.

The adapter searches app-private `filesDir`, `filesDir/models`, and `filesDir/stems`. Candidate filenames include `allinone_harmonix_fold0.onnx`, its `.int8.onnx` variant, `allinone.onnx`, `kestrel_structure.onnx`, and `structure.onnx`.

No such weights were found inside the inspected APK. Without a usable staged model, the structure pipeline retains its DSP-based path. This review did not inspect a phone's private model directory.

## 14. Musical perception

The planner needs more than a BPM value. It needs evidence about when musical events occur and how reliable that evidence is.

### Beat and downbeat analysis

Nirovi provides beat/downbeat evidence. Confidence and ambiguity affect whether a stronger verifier is needed.

Current `TrackAnalyzer` installs a Beat This! verifier against the pinned model path. Refinement can replace a weak or ambiguous grid rather than merely attach a diagnostic score.

Transient analysis refines kick timing at a fine timestamp cadence. Downbeats must remain tied to beat indices. A free-floating downbeat list can become inconsistent with a replaced grid.

A downloaded verifier still has to load and produce usable evidence. Missing or sparse inference cannot become an unconditional beat-lock pass.

### Vocal presence, lyrics, and breath pockets

Syvenu estimates vocal presence. Signal-gated calibration reduces false vocal readings over silence or weak signal.

Vocal presence is not a transcript and is not perfect singer isolation. Stem vocal-to-mix ratio supplies another source of evidence when usable stems exist.

[PlaybackService](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt:778) supplies live lyric phrase spans. Word-synced data can provide word boundaries; line-synced data provides line bounds.

Those spans are passed to pair planning. The analysis also identifies breath pockets, including a minimum 40 ms pocket for relevant phrase-edge logic.

The phrase gate checks whether cutting at a particular outgoing source time truncates an audible phrase. Merely reaching a bar boundary does not finish a lyric.

Lyrics can be absent, late, incomplete, or misaligned. Protection therefore combines evidence rather than treating lyric metadata as ground truth.

### Bass, harmony, and loudness

Per-beat features include sub-bass energy and chroma. Chroma describes pitch-class energy across twelve semitones.

The engine evaluates consonance and roughness rather than accepting a key-name match as complete proof of compatibility.

Feature lookup follows each deck's own source position. The same mix instant can correspond to different source beats on each deck.

Loud-section loudness estimates support auto-trim. Integrated track loudness alone can misrepresent a quiet intro, a fading outro, or a loud drop.

### Structure and integrity

The structure pipeline identifies sections and events such as builds, drops, choruses, breakdowns, and outros. It also refines false endings and intro salience.

The optional neural adapter can improve labels when staged and available. DSP structure remains an active fallback.

An integrity floor protects meaningful song content from an early exit. Incoming placement also protects musical arrival and cue geometry.

Analysis has completeness and version boundaries. A partial map or stale perception row must not be described as a complete fresh analysis.

## 15. Subtle, Club, and Festival

The three DJ levels are policies, not three volume settings.

| Level | Intended character | Important boundary |
| --- | --- | --- |
| `SUBTLE` | Organic continuation, restrained blends, phrase-aware breath transitions | Can retain ordinary/organic behavior when ClubEngine does not have the required outro evidence |
| `CLUB` | Audible bass ownership, beat/tempo-aware transitions, stronger DJ structure | Still needs valid geometry and acoustic evidence |
| `FESTIVAL` | Distinct foreground DJ moves and high-character transitions | Cannot silently substitute a passive fade or classic overlap for a failed flagship plan |

Global forbidden effects include brake, tape-stop, and spinback behavior. Festival has additional guards against passive techniques and classic fallback.

### Flagship Festival vocabulary

| Technique identifier | Musical intent |
| --- | --- |
| `DROP_SWAP` | Transfer the main rhythmic impact at a planned arrival |
| `DOUBLE_DROP` | Coordinate high-energy arrivals from both decks |
| `STEM_MASHUP_VOCAL_OVER` | Carry a vocal-focused layer over the other musical bed |
| `LOOP_ROLL_DROP_SLAM` | Tighten rhythmic repetition before a decisive drop handoff |
| `CALL_RESPONSE_BASS_DRUM_TRADE` | Alternate rhythmic/bass ownership |
| `SPLIT_TIMELINE_LOOP_CARRY_V2` | Carry a bed while another musical element follows a distinct source clock |
| `STAGGERED_STEM_SHUFFLE` | Exchange musical parts in stages |
| `POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE` | Bridge compatible rhythmic ratios rather than force a direct tempo match |

A technique name is intent. The actual renderer tier determines whether the session uses separated stems, dynamic LR4 EQ, or another native path.

The canonical suite exercised bold Festival cases, but it did not exercise every listed technique on every music genre.

### Diversity

`ClubEnginePlanner` considers recent technique history, including the last three moves. It normalizes legacy `BASS_TRADE` history to the newer trade identifier.

A cooldown is not a guarantee of a suitable next technique. Source geometry and safety can reduce the viable portfolio.

## 16. Planning, placement, and tempo bridges

[ClubEnginePlanner](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt) creates portfolios from analysis, mode, available recipes, exclusions, and recent history.

It filters disabled recipes and forbidden effects. Unusable analysis can yield `WAITING_ON_ANALYSIS` rather than a fabricated plan.

Placement considers outgoing phrase completion, incoming cue timing, available runway, bass ownership, harmonic conditions, and source clocks.

A portfolio candidate is not already an armed renderer. It still needs decoded regions, compilation, native verification, and deadline admission.

### Shared tempo glide

[TempoBridgePlanner](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/TempoBridgePlanner.kt) has explicit limits:

- Subtle uses a direct/shared limit of 4%.
- Club uses a 3% direct region and up to 10% shared glide.
- Festival uses a 3% direct region and up to 12% shared glide.
- Outside the direct region, the shared target is the arithmetic midpoint BPM.
- The source rate-change budget is `RATE_PER_BAR = .005`.

These planner limits are not the same as the native 3.5% direct-resampler transport threshold.

Festival also has a larger direct-approach branch up to an 18% BPM gap. Larger gaps can need ratio bridges or a native-drop strategy.

### Why 86 → 126 is not a normal direct match

A 3:2 relationship maps 86 BPM to 129 BPM. The remaining correction toward 126 is approximately `0.976744186` of that ratio-adjusted rate.

That is different from accelerating an 86 BPM track directly to 126 BPM.

Triplet bridges use different rhythmic coincidence semantics. Current source marks a 3:2 triplet bridge as `beatMatched = false`. Half/double-time locks can remain beatmatched.

This classification controls which beat-lock gates apply. It does not mean timing and musical placement no longer matter.

### Source-clock-aware harmony

The planner samples outgoing and incoming features using `outgoingAt()` and `incomingAt()`. Holds, tempo approaches, and source-rate changes affect those lookups.

Comparing both tracks at the same untransformed millisecond value would assess the wrong notes or bass events.

## 17. Preparation lanes and stems

[DjmixHeavyJobLock](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/DjmixHeavyJobLock.kt) separates heavy work:

| Lane | Threads / purpose | Ownership rule |
| --- | --- | --- |
| Lane 0 | `djmix-render-build` | Reserved native build/verification permit; does not wait for the stem/analysis permit |
| Lane 1 | `djmix-fast-prep-io`, `djmix-fast-prep-mir` | Separate I/O and lighter perception workers |
| Lane 2 | `djmix-stems` | Interruptible separation; shares the heavy memory permit with legacy analysis |

This design prevents a long separation job from owning the only renderer-preparation slot.

### Early preparation

`PairPreparer.onEarlyStemProgress()` can start stem work after Song A passes 20% progress and the upcoming track is stable.

That trigger is conditional. It requires meaningful duration and returns while an audio-critical window is active.

The preparation request carries outgoing/incoming lyric spans and up to three upcoming-track summaries.

### Stem tiers

Tier 0 is a valid non-stem execution path, not a claim that stems were separated instantly. Tier 1 can replace it with an eligible prepared stem session before the upgrade window closes.

A no-stem variant must preserve compatible musical intent. Festival's tier-zero path uses active native/LR4 behavior rather than permission for a generic passive fade.

Two-stage preparation can obtain vocal-focused material before full SCNet separation. UMX and SCNet are separate external model dependencies.

The planner and session builder must agree about which stems actually exist. A `stemsEnabled` setting or stem-themed recipe name is insufficient.

### Exact windows and residuals

Stem windows must cover the exact decoded source region needed by the script. Different origins or padding can shift a drum swap even when the stem itself sounds correct.

The native path stores scaled 16-bit stem material and reconstructs residual material against the dry source. Musical parts are combined before the single deck stretcher where that path permits it.

Quantized storage reduces memory; it is not an assertion that every isolated part is mathematically lossless.

### Cancellation

Stem cancellation is sticky for its token and checked between chunks. The documented target is 250 ms when each chunk fits that budget.

A cancellation target is not a guarantee that an already-running inference call can be interrupted at any instruction.

Prepared or shadow sessions must still match the live generation. Late work is not allowed to replace a session after its ownership window closes.

## 18. State machine and deadlines

The core state machine separates deterministic decisions from Android effects.

Its main successful progression is:

```text
Idle -> Preparing -> Ready -> Armed -> Running -> HandingOver -> Done
```

Failure, suspension, cancellation, queue changes, seeks, and skips provide other transitions. “Preparing” is not a promise that every dependency will eventually succeed.

`Ready` requires a prepared renderer. Tier readiness and hero-upgrade eligibility refine that state; they do not replace it.

[MixMachineConfig](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachineConfig.kt) defines the default budgets:

| Policy | Default |
| --- | ---: |
| Commit lead | maximum of four bars and `6,000 ms` |
| Countdown tolerance | `50 ms` |
| Moved-banner duration | `3,000 ms` |
| Minimum lead for another move | `20,000 ms` |
| Planless preparation deadline | `90,000 ms` |
| Renderer queue/preparation deadline | `45,000 ms` |
| Minimum arm floor | `1,500 ms` |
| Native build compute cap after build-start | `10,000 ms` |
| Non-renderer preparation wall-clock deadline | `180,000 ms` |

Queue time and native compute time are different budgets. The compute cap begins when the build thread actually starts.

The renderer queue deadline is not repeatedly shortened to equal the falling playback lead. Doing that can abandon work halfway through its original allowance.

A stalled playhead cannot refresh monotonic deadlines. Conversely, a queued renderer cannot claim compute time before it starts computing.

At 120 BPM in four-beat bars, a beat is 500 ms and a bar is 2,000 ms. Four bars therefore give an 8,000 ms commit lead in that example.

## 19. Native acoustic verification and repair

A plausible musical plan can still render badly. Verification must inspect the rendered candidate, not only its intended envelopes.

### Native probe ABI

The acoustic probe uses 16 doubles per window. [AcousticMixVerifier](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/AcousticMixVerifier.kt) decodes this layout:

| Offset | Field |
| ---: | --- |
| 0 | Start frame |
| 1 | Frame count |
| 2–3 | Outgoing / incoming dry RMS |
| 4–5 | Outgoing / incoming vocal RMS |
| 6–7 | Outgoing / incoming sub-bass RMS |
| 8 | Summed sub-bass RMS |
| 9–10 | Outgoing / incoming kick-onset peak |
| 11 | Measured kick lag; NaN represents unavailable lag in the allowed position |
| 12 | Harmonic roughness |
| 13 | Summed loudness estimate |
| 14 | True-peak estimate |
| 15 | Context flag: pre-context, master, or post-context |

Wrong stride or invalid values invalidate the data. A structurally valid array is still not proof of complete applicable evidence.

### The six gates

| Gate | Question | Current verifier boundary |
| --- | --- | --- |
| G1 `PHRASE` | Is the outgoing vocal cut safe? | Low cut energy or valid phrase/breath evidence; native checks differ from envelope simulation |
| G2 `DUAL_VOCAL` | Do competing vocals overlap too long? | Longest qualifying overlap no more than `400 ms` |
| G3 `SUB_BASS` | Do overlapping bass sources produce prolonged excess? | Qualifying excess run no longer than one incoming beat |
| G4 `ENERGY` | Does local energy stay controlled? | Dip no more than `3.0 LU`, spike no more than `2.5 LU`, peak no higher than `-0.95 dBTP` |
| G5 `KICK_LOCK` | Are applicable kick attacks aligned? | Applicable measured lag within `15 ms` |
| G6 `HARMONY` | Does audible roughness persist? | Qualifying clash run no longer than two incoming beats |

The independent audition beat threshold is `18 ms`, not the native gate's `15 ms`. These are different measurements.

G4 uses overlap-weighted rolling 400 ms energy and local pre/post context. Native master coverage can extend beyond a short nominal overlap into audible run-on.

Harmonic clash accounting requires both decks to be audible. Kick-lock applicability depends on choreography and measured onset evidence.

A measured non-applicable condition is different from missing evidence. Neither can be inferred from a column containing a large number without reading its applicability fields.

### Native evidence versus simulation

`EnvelopeAcousticProbeProvider` exists as a simulation path. It cannot establish that the actual native session passed.

Current Android session admission requires `NATIVE_PCM`, a passing report, no unavailable evidence, and all acoustic gates true.

`PairPreparer` and Lane 0 session construction own that stronger promotion boundary. A report attached to an earlier plan cannot verify changed geometry.

### Bounded repair

The verifier allows up to three surgical repair passes per candidate. Repairs can adjust permitted gain, bass/vocal timing, or related choreography parameters.

Each changed candidate is rendered and checked again. Energy correction is measured, not a license to boost indefinitely.

Festival has a bounded sideways-candidate search for certain failures. It stays within active techniques rather than falling back to a passive fade.

The experimental 8×/18 dB gain expansion and 1.25× repair extrapolation described in historical work messages are not the final retained implementation policy. Do not document those experiments as shipped behavior.

A `REPAIRED` verdict means a modified candidate passed its final applicable checks. It does not mean the unmodified candidate passed.

## 20. Materialization, compilation, and validation

A frozen plan is musical intent. A renderer needs concrete source arrays, frame positions, control curves, and validated instructions.

[PlaybackPlanConcretizer](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/djmix/PlaybackPlanConcretizer.kt) participates in converting that intent into executable geometry.

The preparation boundary must preserve:

- Decoded-region source identity and origin.
- Knot positions relative to each region.
- Actual stem availability and alignment.
- Frozen outgoing/incoming anchors.
- Loop, hold, run-on, and tempo-ramp semantics.
- Sample rate and channel/frame interpretation.
- Plan ID and generation.

The recipe interpreter compiles automation, while execution guards validate allowed operations and values.

ClubEngine adds dynamic LR4 gain lanes `20–23` and a harmonic/noise-riser lane `24`. These are control identifiers, not Android audio channels.

[ClubEngineCurves](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/recipes/ClubEngineCurves.kt) defines choreography-specific automation.

The Android JNI adapter and host script parser must accept the same valid ranges. A host-only allowance does not make an Android instruction valid.

Recompiling a shortened or changed plan invalidates its earlier acoustic report. [compressedFourBarPlan](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/InstantMixPlan.kt) explicitly clears that report.

## 21. Native rendering and resource ownership

[LoopMixRenderer](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixRenderer.kt) wraps the native two-deck renderer.

Worker-side preparation configures decks, scripts, buffers, FX, probes, and latency state. Callback-side rendering uses the prepared configuration.

### Safe native lifetime

A raw native handle cannot be freed while another thread is rendering with it.

The Kotlin lifetime wrapper tracks users and retirement in one atomic state domain. Retirement prevents new acquisition. A dedicated worker destroys the native object only after readers leave.

Retirement capacity is bounded and reserved before native creation. The current wrapper has 64 retirement slots.

This avoids turning every close into a new thread or a callback-side destruction job. It also means exhaustion must be handled as a resource-admission failure.

### Preparation versus rendering

[loop_mix_renderer.cpp](/home/boxes/bitchord-mix/native/loopmix/loop_mix_renderer.cpp) preallocates working arrays during `prepare()`.

Oversized rendering requests are handled in bounded slices instead of resizing the callback buffers.

Native preparation also performs best-effort `mlock()` for active audio storage. A failed memory lock does not prove the operating system cannot later page memory.

The renderer maintains source-read positions, stretcher latency, loop state, automation state, and final handover position. A controller's guessed wall time cannot replace these facts.

### Transport choices

The current native selection distinguishes:

1. Near-unity, untransposed, non-looping direct transport.
2. Untransposed rate ranges within ±3.5%, using four-point Hermite resampling.
3. Other eligible cases using Signalsmith Stretch.

Loop/read-ahead conditions and transposition can retain the stretcher path. “All transitions bypass the FFT” is false.

Hermite resampling avoids the same processing path as FFT-based stretching. It is not a general claim of pitch-preserving, sample-identical rate conversion.

ClubEngine configures short stretcher windows and a hop no larger than 1,024 frames. The source addresses repeated double-hop work inside 1,024-frame render slices.

That implementation change did not make the final strict timing measurements pass consistently.

## 22. The ClubEngine DSP signal path

The native rack is implemented in [club_dsp_rack.h](/home/boxes/bitchord-mix/native/loopmix/club_dsp_rack.h), with rendering and routing in [loop_mix_renderer.cpp](/home/boxes/bitchord-mix/native/loopmix/loop_mix_renderer.cpp).

### Functional signal order

```text
Decoded dry regions + available scaled stem material
  -> source-position / loop / hold selection
  -> per-deck part combination and residual handling
  -> one deck transport / stretcher
  -> deck gain, dynamic LR4 isolation, filters and musical automation
  -> dry sum + managed wet returns
  -> measured energy compensation
  -> headroom makeup
  -> lookahead peak limiting
  -> generated stereo output
```

The ordinary sink DSP and the native transition rack are separate responsibilities. Their gains and limiting cannot be interpreted as one isolated slider.

### Headroom and gain

The native ClubEngine headroom constant is `.6683439f`, approximately `-3.5 dB`. The master path applies reciprocal makeup before the Club limiter.

Incoming auto-trim is bounded and transitions back toward ordinary playback around handover. Local energy correction is separate from static deck trim.

Peak safety and energy continuity solve different problems. A mix can remain below full scale while losing several loudness units through a bass/vocal exchange.

### Four-band LR4 isolation

LR4 means fourth-order Linkwitz–Riley crossover behavior. It separates frequency regions so the engine can exchange bass and higher-band ownership dynamically.

The rack can bypass inactive processing. The retained native tests also check active-unity reconstruction, not only bypass behavior.

EQ isolation is not stem separation. It cannot perfectly extract a singer, bass instrument, drum kit, or accompaniment from a finished master.

### Filters, echo, hall, and riser

The rack includes biquad filters, a state-variable filter, fractional-delay storage, dub echo, hall/freeze reverb, vocal unmasking, and a harmonic/noise riser.

Wet-return management considers dry/wet energy and kick activity. Otherwise, adding echo or reverb can create a loudness jump despite correct dry crossfade gains.

Loop-roll uses source/beat geometry. A named loop-roll is not permission to repeat arbitrary discontinuous samples.

### Split timelines and vocal release

Some moves keep an outgoing vocal or musical bed while other parts advance or loop differently. Native support tracks those timelines explicitly.

This can preserve a phrase while transferring bass ownership. It also increases the need for exact source-clock lookup and stem alignment.

### Limiting

The current true-peak detector evaluates four interpolation phases over four retained stereo frames. The source stores 16 interpolation coefficients.

Calling that an arbitrary full-length oversampling FIR would overstate the implementation. The retained historical phrase “16-tap 4× limiter” needs this source-level qualification.

The lookahead limiter uses an approximately 3 ms lookahead, prepared delay storage, a peak queue, and smoothed gain history. Its amplitude ceiling is `.89125094f`, corresponding to the intended `-1 dB` ceiling.

Independent FFmpeg true-peak measurement remains important. An internal detector's design target is not a universal external compliance certificate.

## 23. Sink takeover and incoming-player handover

[LoopMixPort](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixPort.kt) is the sink-facing arm for each player.

### Outgoing takeover

At the decoded frame matching the outgoing takeover position, the sink splices from ordinary Song A audio to generated renderer output.

The source defines a 25 ms cross-splice. Both sides use counted frames rather than a UI timer.

The generated transition then plays on the outgoing player's AudioTrack. Song B inside that renderer is not yet the ordinary incoming player's audible output.

### Incoming reveal

The incoming player's sink remains silent before its handover position. It can adjust alignment by dropping frames or inserting silence while preserving sink-clock continuity.

At handover, the ordinary incoming player fades in while the renderer's incoming deck fades out at the matching source position.

`LoopMixSession.handoverTrack` comes from concrete execution geometry. An assumed plan duration cannot safely replace it.

### Delegate consumption is not speaker presentation

The port records whether a takeover splice buffer was offered, fully consumed by the delegate, or unresolved.

“Delegate fully consumed” does not mean “the user already heard it.” AudioTrack buffering and presentation latency still separate these events.

Generation-tagged port state prevents a late callback observation from reviving an old arm.

## 24. Fallback, refusal, and recovery

A failed advanced plan is not permission to use any overlap.

Fallback must preserve source identity, vocal/energy safety, current generation, and output ownership.

[BailFallbackHandler](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/BailFallbackHandler.kt) explicitly refuses classic fallback in Festival, recording `festival_requires_native` reasons.

A safe emergency non-overlapping handover is a different action from silently pretending that a passive fade is a Festival move.

For other modes, ordinary fallback remains subject to the relevant musical and playback predicates. “Fallback exists” does not mean “fallback is always safe.”

### Refusal is observable behavior

The owner audition report contains genuine refusals. Some cases fail before producing a transition WAV.

That is not the same as a rendered WAV that clips or has a loudness hole. The diagnostic path must distinguish:

- No valid phrase geometry.
- No candidate passing native gates.
- Missing or unusable evidence.
- Independent rendered-audio failure.
- Execution/tool failure.

Top-level refusal wording can also be less specific than deeper candidate diagnostics. Preserve both rather than rewriting the reason into a more convenient story.

Recovery after a skip, seek, route change, or service rebuild must retire stale work. It must not leave two owners writing audible output.

## 25. Memory, cancellation, and critical windows

### Cooperative inference gate

[AudioCriticalWindow](/home/boxes/bitchord-mix/shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/AudioCriticalWindow.kt) coordinates background inference with sensitive playback periods.

[MixExecutor](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/MixExecutor.kt:390) acquires a token near the final eight seconds of applicable Ready/Armed lead. It also holds through Running and HandingOver.

After successful handover, release is delayed by two seconds. Seeks, skips, queue edits, failure, idle, and suspension release the relevant ownership.

Each token has an independent monotonic expiry. The maximum hold is 45 seconds. Waiters poll cancellation on a bounded 20 ms cadence and can be woken explicitly.

This is cooperative. It pauses participating work at its checks. It does not preempt arbitrary native instructions or prove that an inference already in flight stopped instantly.

### Memory example

Consider two decks, four separated parts per deck, 20 seconds per part, 48 kHz stereo:

| Storage | Audio-array bytes before overhead |
| --- | ---: |
| Float32 parts | `61,440,000` |
| Int16 parts | `30,720,000` |

This example excludes dry arrays, scale factors, decoded source buffers, model state, FFT state, and object overhead. It is not a measured process RSS.

Scaled Int16 storage reduces one large component. Windowed separation and shared heavy-job permits reduce concurrent working sets.

### What zero-allocation checks establish

The retained static audit checks selected annotated Kotlin callback regions. The native benchmark instruments its exercised callback path.

Neither proves that every third-party decoder, Android framework callback, GPU driver, or route-specific path allocates nothing.

Thermal behavior, competing apps, garbage collection outside those regions, and OS scheduling remain device concerns.

## 26. Persistence, migration, and learning

[DjmixDatabase](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/store/DjmixDatabase.kt) uses `SQLiteOpenHelper`, not a Room runtime implementation for this store.

It enables write-ahead logging. Its schema version is `2`.

| Table | Purpose |
| --- | --- |
| `track_analysis` | Cached analysis payloads, source/content identity, model/version metadata, perception marker |
| `stem_index` | Stem-window files, model identity, byte counts, reuse information |
| `transition_history` | Archived plan/outcome/timing/rating facts |
| `preference` | Learned preference weights and sample counts |

### Normal migrations

The schema upgrade path is additive and idempotent. It checks existing columns, applies missing changes, and preserves rows.

The `perception_version` column supports refreshing stale analysis without deleting the whole database. vc109 perception uses its newer enrichment version independently of the database schema number.

A schema version, perception version, engine version, model version, and Android versionCode are different namespaces.

### Exceptional database-open recovery

Normal additive migration does not mean the database can never be deleted.

`openOrNull()` retries an initial open failure by closing the failed helper, deleting `djmix.db`, and opening once more. If that fails, it continues without the store.

Because this database also contains transition history and preferences, that exceptional path can discard more than recomputable analysis.

This documentation pass did not invoke that recovery or clear device data.

### Learning

Taste learning influences candidate preference. It cannot override forbidden effects, geometry validation, or acoustic safety.

A reaction or rating must attach to the archived execution identity. It must not alter the interpretation of an unrelated newer transition.

“Learn from reactions” is enabled by default, but stored listener preferences and actual learning activity were not inspected on a phone.

## 27. What the interface can truthfully say

[CommittedExecutionDescriptor](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/CommittedExecutionDescriptor.kt) builds presentation from armed/running facts.

It distinguishes actual stem modes `NONE`, `VOCAL`, and `FOUR`.

Tier labels can include `Organic`, `Native`, `LR4 EQ`, `Vocal-Stem`, `4-Stem`, and `Clean Handover`. A recipe requesting stems must not force a stem badge when the committed session uses none.

### Acoustic stamps

Positive acoustic stamps require the corresponding native report. Simulation, unavailable evidence, or the name of a technique cannot earn `Flat Energy ✓` by themselves.

Raw fields such as `renderMs`, `kickLagMs`, `probeSource`, and generation diagnostics belong in the technical inspector rather than ordinary player copy.

The countdown describes musical execution. It does not make an unprepared session ready.

### Try Another Move

The source requires at least 20 seconds of remaining lead for eligible move replacement. The portfolio supports distinct choices, but safety can leave fewer viable options.

A replacement needs its own valid preparation. Cycling a UI label is not changing the audible session.

### Mix Now

The four-bar helper uses the shorter of the existing overlap and four bars. It does not lengthen a short transition.

When shortening changes geometry, it updates dependent timing, changes plan identity, and clears the old acoustic report. The candidate must be recompiled and re-probed before use.

Instant controls therefore mean bounded replanning/preparation, not bypassing verification.

## 28. Telemetry and diagnostic evidence

Useful transition evidence preserves identity before conclusions:

- Source commit and installed APK hash/version.
- Track/rendition identities and pair generation.
- Plan ID, recipe, technique, actual renderer tier, and stem count.
- Frozen anchors and concrete render geometry.
- Queue/start/compute/arm/takeover/handover timestamps.
- Native gate metrics, unavailable evidence, repairs, and final verdict.
- Sink-buffer consumption state and presentation-related observations.
- Captured output availability and its exact provenance.

`DjmixServices` retains detached transition context for archives and diagnostic bundles. Mutable arrays and native handles cannot be treated as durable snapshots.

An acoustic probe is a measurement path. A captured output WAV is an audio artifact. They are not interchangeable.

A report claiming “what the listener heard” must identify where capture occurred relative to native rendering, sink processing, delegate buffering, and device output.

Do not put account tokens, private source URLs, or signing material into a diagnostic bundle or public report.

## 29. The audition harness

[run_vc109_golden_suite.py](/home/boxes/bitchord-mix/tools/run_vc109_golden_suite.py) drives production JVM/native audition and independent WAV checks.

It defines 21 dry canonical combinations from seven synthetic pairs across three modes. Six additional stem-enabled combinations bring the canonical case count to 27.

Synthetic fixtures make controlled regression tests possible. They do not represent the full range of commercial mastering, vocals, edits, and rhythm ambiguity.

The six stem-enabled cases exercise supplied separated fixtures and native stem-capable execution. They are not measurements of live phone SCNet inference or real-world stem quality.

### Independent energy audit

The harness uses FFmpeg EBU R128 momentary 400 ms and short-term 3 s measurements.

It joins actual local outgoing context, the rendered transition, and actual incoming continuation. It does not use planner loudness values as its independent baseline.

It rejects missing context, missing finite loudness, missing peak evidence, and invalid PCM expectations.

The audit compares rolling energy against local pre/post reference behavior. It also measures the transition's true peak.

### Independent beat audit

Beat This! inference and measured WAV attacks supply external beat evidence. The audit does not take the planner's beat grid as its input truth.

Sparse inference can be recorded as not applicable only for explicitly non-beatmatched moves. A beatmatched move cannot pass by silently removing its need for a usable grid.

### Combined verdict: why `FAIL (27/27)` is correct

This apparent contradiction is resolved in [the harness aggregation code](/home/boxes/bitchord-mix/tools/run_vc109_golden_suite.py:347).

The `passing` and `required` fields count canonical cases. The root `passed` Boolean also requires all available owner cases to pass.

Thus the retained report can correctly contain:

```json
{"passed": false, "passing": 27, "required": 27}
```

The canonical subset passes. The combined run fails because the owner subset does not pass completely.

This is not permission to relabel the root report as PASS. The runner returns exit code `1` for that failed combined result.

## 30. Canonical audition results

The following values were aggregated from retained [scorecard.json](/tmp/vc109-golden-audition/scorecard.json). They were not generated by rerunning the suite during documentation.

| Measure | Retained canonical result | Harness boundary |
| --- | ---: | ---: |
| Case-level verdicts | `27 PASS` | All canonical rows must pass |
| Independent minimum energy delta | `-2.864552 LU` | At least `-3.0 LU` |
| Independent maximum energy delta | `+1.538128 LU` | At most `+2.5 LU` |
| Highest independent true peak | `-5.059536 dBTP` | At most `-0.95 dBTP` |
| Beatmatched cases | `15` | Beat-lock evidence required |
| Maximum discontinuity among those cases | `8.0 ms` | At most `18 ms` |
| Festival cases | `10` | Flagship-character checks apply |
| Stem-enabled cases | `6` | Fixture-based stem execution |

### Dry-case technique matrix

Every cell below has a case-level PASS in the retained report.

| Synthetic pair | Subtle | Club | Festival |
| --- | --- | --- | --- |
| 86 → 126 | `DUB_ECHO_FREEZE` | `POLYRHYTHMIC_ECHO_LOCK` | `POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE` |
| EDM 128 → 128 | `BREATH_CROSSFADE` | `LR4_BASS_SWAP` | `DROP_SWAP` |
| House 124 → 126 | `BREATH_CROSSFADE` | `LR4_BASS_SWAP` | `STEM_MASHUP_VOCAL_OVER` |
| Dubstep / future bass 140 → 150 | `DUB_ECHO_FREEZE` | `LR4_BASS_SWAP` | `LOOP_ROLL_DROP_SLAM` |
| Pop vocal 118 → 120 | `BREATH_CROSSFADE` | `LR4_BASS_SWAP` | `STAGGERED_STEM_SHUFFLE` |
| R&B 92 → 94 | `BREATH_CROSSFADE` | `DUB_ECHO_FREEZE` | `LOOP_ROLL_DROP_SLAM` |
| Acoustic ballad 78 → 80 | `VELVET_BLEND` | `LR4_BASS_SWAP` | `STEM_MASHUP_VOCAL_OVER` |

### Six additional stem-enabled cases

| Pair / mode | Technique | Actual report stem count | Verdict |
| --- | --- | ---: | --- |
| EDM Festival | `STAGGERED_STEM_SHUFFLE` | `8` | PASS |
| EDM Club | `LR4_BASS_SWAP` | `8` | PASS |
| Pop Festival | `STEM_MASHUP_VOCAL_OVER` | `8` | PASS |
| Pop Club | `LR4_BASS_SWAP` | `8` | PASS |
| Dubstep Festival | `SPLIT_TIMELINE_LOOP_CARRY_V2` | `8` | PASS |
| R&B Subtle | `BREATH_CROSSFADE` | `8` | PASS |

The reported count can include parts across both decks. It is not an eight-part separation model claim.

### Do not overread beat columns

The 86 → 126 Club row reports `717 ms` discontinuity and still passes because it is classified non-beatmatched.

That does not contradict the `8 ms` maximum among the 15 beatmatched rows. These are different subsets.

A non-beatmatched PASS establishes the applicable harness checks, not conventional beat lock.

Most canonical native verdicts are repaired candidates. Case success therefore includes the repair path, not only initial planning.

The [audition index](/tmp/vc109-golden-audition/index.md) links the per-case artifacts. The retained pack contains 27 canonical transition WAVs.

## 31. Owner-track results

The owner suite uses four recordings in a cyclic chain:

- `0`: Keyveatz — Key Beats.
- `1`: LNGSHOT — Saucin'.
- `2`: Keyveatz — OXY.
- `3`: MEOVV — BURNING UP.

The retained [owner-scorecard.json](/tmp/vc109-golden-audition/owner-scorecard.json) contains 12 cases: four adjacent pairs across three modes.

**Result: 4 PASS, 8 FAILED.**

| Pair | Mode | Result | Evidence and limitation |
| --- | --- | --- | --- |
| Key Beats → Saucin' | Subtle | PASS | `DUB_ECHO_FREEZE`; dip `-2.451 LU`; declared non-beatmatched |
| Key Beats → Saucin' | Club | FAILED | Dip `-3.121 LU`; beat discontinuity `802.5 ms`; independent energy and beat-lock failures |
| Key Beats → Saucin' | Festival | FAILED | Dip `-3.161 LU`; beat discontinuity `95 ms`; independent energy and beat-lock failures |
| Saucin' → OXY | Subtle | FAILED | Portfolio refused: no candidate passed acoustic gates; no successful final WAV audit |
| Saucin' → OXY | Club | PASS | `DUB_ECHO_FREEZE`; dip `-2.117 LU`; declared non-beatmatched |
| Saucin' → OXY | Festival | PASS | `LOOP_ROLL_DROP_SLAM`; dip `-2.378 LU`; declared non-beatmatched |
| OXY → BURNING UP | Subtle | FAILED | Top-level refusal cites outgoing vocal clash for `1.9s (> 1.5s)` |
| OXY → BURNING UP | Club | FAILED | Portfolio refused: no candidate passed acoustic gates |
| OXY → BURNING UP | Festival | FAILED | Top-level refusal: no mode-compatible phrase geometry |
| BURNING UP → Key Beats | Subtle | PASS | `BREATH_CROSSFADE`; dip `-2.799 LU`; sparse/non-applicable beat evidence |
| BURNING UP → Key Beats | Club | FAILED | Portfolio refused: no candidate passed acoustic gates |
| BURNING UP → Key Beats | Festival | FAILED | Top-level refusal: no mode-compatible phrase geometry |

The `1.5s` text above belongs to that refusal diagnostic. It is not the same as the verifier's `400 ms` dual-vocal gate.

A refusal row's `failedGates` array can list downstream audits that could not pass after execution failed. It does not prove those independent measurements were successfully obtained.

Do not convert absent `independentEnergy` fields into invented energy values.

Six owner transition WAVs exist in the retained pack, including the two rendered Key Beats → Saucin' failures. The remaining refusal cases do not have successful final render evidence.

Combined with the canonical WAVs, the pack contains 33 `transition.wav` files. “33 WAVs” is not “39 successful transitions.”

The four owner passes are useful evidence, but they do not justify a general guarantee of smooth blends on arbitrary real music.

## 32. Tests, packaging audit, and DSP timing

### Retained JVM / Android unit XML

Existing test XML was parsed during documentation. This verified report totals, not a new test execution.

| Suite | Reported tests | Passed | Skipped | Failures / errors |
| --- | ---: | ---: | ---: | ---: |
| `:djmix-core:jvmTest` | `268` | `268` | `0` | `0 / 0` |
| `:shared:jvmTest` | `739` | `739` | `0` | `0 / 0` |
| `:sharedUi:jvmTest` | `116` | `116` | `0` | `0 / 0` |
| `:djmix-analysis:test` | `30` | `30` | `0` | `0 / 0` |
| `:app:testProdDebugUnitTest` | `2,100` | `2,087` | `13` | `0 / 0` |
| **Total** | **`3,253`** | **`3,240`** | **`13`** | **`0 / 0`** |

The app unit suite is a prod-debug unit task. It is not instrumentation on a physical release APK.

Report directories are [core](/home/boxes/bitchord-mix/djmix-core/build/test-results/jvmTest), [shared](/home/boxes/bitchord-mix/shared/build/test-results/jvmTest), [shared UI](/home/boxes/bitchord-mix/sharedUi/build/test-results/jvmTest), [analysis](/home/boxes/bitchord-mix/djmix-analysis/build/test-results/test), and [app](/home/boxes/bitchord-mix/app/build/test-results/testProdDebugUnitTest).

### Other retained checks

- The [static allocation audit](/tmp/opencode/6a5-allocation-audit-final.log) checked 249 Kotlin files and 18 `@AudioThread` regions, with no flagged allocation/logging APIs.
- The [Python harness log](/tmp/opencode/6a5-harness-tests-final.log) reports six tests and `OK`.
- The [native self-test log](/tmp/opencode/6a5-native-selftest-final.log) reports six renders and successful exit-gate checks.
- The [post-version allocation audit](/tmp/vc109-golden-audition/audiothread-alloc-postversion.log) also reports no violations in those annotated regions.

These checks have different coverage. None can substitute for the failed strict DSP timing gate.

### Final strict DSP batch

All values below come from retained logs. The workload is 320 measured blocks of 1,024 frames after warmup.

| Final run | Cold wall / CPU ms | Wall mean ms | p95 ms | Wall maximum ms | CPU maximum ms | Allocations | Strict result |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| [1](/tmp/opencode/6a5-final-dsp-1.log) | `0.923180 / 0.932321` | `0.914456` | `0.981713` | `1.576193` | `1.577430` | `0` | FAIL |
| [2](/tmp/opencode/6a5-final-dsp-2.log) | `0.926599 / 0.938221` | `0.912181` | `0.952219` | `1.511478` | `1.513059` | `0` | FAIL |
| [3](/tmp/opencode/6a5-final-dsp-3.log) | `0.930774 / 0.941490` | `1.006622` | `1.618977` | `2.278679` | `1.901621` | `0` | FAIL |

The strict assertion requires:

```text
allocations == 0 && mean < 1.2 && maximumCpu < 1.5 && p95 < 1.3 && maximum < 1.5
```

All three runs fail the maximum bounds. Run 3 also fails the p95 bound.

Historical delivery prose understated run 3's p95 and wall maximum. The raw values above take precedence.

VM scheduling jitter was proposed as an explanation. The retained logs establish timing overruns, not a proven scheduler-only root cause.

Earlier favorable runs do not clear a later failed stability batch.

### Native signal checks before timing

The same retained logs report successful signal-path checks at 44.1 kHz and 48 kHz, zero measured callback allocations, and active-unity LR4 reconstruction checks.

Reported maximum LR4 deviation is `0.001483 dB` at 44.1 kHz and `0.000986 dB` at 48 kHz. Residual tests and loop-roll/roughness checks also precede the failed benchmark assertion.

Those are useful component results. The process still exits through a failed strict assertion.

### Packaging audit

The retained APK audit reports:

- Correct package and version identity.
- Non-debuggable release configuration.
- Two DEX files within its count/byte budgets.
- Expected model assets and 28 recipes.
- One ORT core matching `1.31.0`, plus its JNI bridge.
- No QNN/vendor NPU shared libraries.
- Expected signing certificate and v2/v3 verification.
- 16 KiB-compatible ELF load-segment and ZIP alignment checks.
- Final `APK OK`.

A signed APK can be packaged correctly while performance and musical acceptance remain incomplete. These statements are not contradictory.

## 33. What remains unproven

The evidence does not establish:

1. Zero stutters on an Android phone.
2. Stable callback worst-case time below 1.5 ms.
3. Smooth transitions for all real songs or all owner pairs.
4. Real-time SCNet completion under physical-device thermal and memory pressure.
5. Correct behavior on every Bluetooth, speaker, USB, exclusive, or compressed route.
6. Sample-identical output while mixing, normalizing, resampling, or limiting.
7. Actual NPU/QNN execution in this APK.
8. A staged external structure model on the owner's phone.
9. Perfect lyric boundaries, source matching, stem isolation, or inferred song structure.
10. Successful authentication and synchronization for every external integration.
11. Complete instrumentation of all framework/native/third-party allocations.
12. Listening acceptance by the owner.

Physical-device evidence needs an identified phone, installed artifact hash/version, output route, relevant settings, workload, diagnostics, and actual playback observations.

The owner-track failures and strict DSP failures are known limitations, not merely missing paperwork.

## 34. Worked execution and fault isolation

### One successful transition, conceptually

1. Song A plays normally through its Media3 sink.
2. The next queue item stabilizes as Song B.
3. Analysis and available lyric/structure evidence enter a new preparation generation.
4. The planner selects a mode-compatible candidate and freezes source anchors.
5. Workers obtain exact decoded regions and optional stems.
6. Lane 0 builds the concrete native candidate without waiting for the stem permit.
7. Native PCM probing finds an energy problem.
8. A bounded repair changes permitted automation and probes the changed candidate again.
9. The final native report passes with complete applicable evidence.
10. The same generation publishes a prepared session and reaches Ready.
11. The controller arms before the commit boundary.
12. The outgoing sink performs its frame-counted takeover splice.
13. Native rendering advances each source clock according to concrete geometry.
14. The incoming sink aligns with the renderer's actual handover position.
15. The incoming player becomes audible and the outgoing session retires safely.
16. An archive records what actually ran, including tier, repairs, and outcome.

This is an explanatory path, not a new observed phone run.

### Diagnose by the first broken boundary

| Symptom | First evidence to inspect |
| --- | --- |
| Wrong recording or unexpected duration | Resolved rendition identity, source order, cache pin, decoded file |
| Preparation never reaches Ready | Generation, analysis completeness, region readiness, lane queue/start stamps |
| Native build abandoned too early | Queue deadline versus compute-start cap versus remaining arm lead |
| Stem badge but no isolated vocal behavior | Committed stem count/mode, no-stem variant, installed script |
| Beat discontinuity | Beatmatched applicability, independent beat report, concrete knots, source/stem origins |
| Vocal chopped or overlapping singers | Actual source cut time, lyric spans, breath evidence, G1/G2 diagnostics |
| Bass hole or mud | LR4/stem ownership curves, summed sub-bass evidence, G3/G4 |
| Loudness jump | Auto-trim, energy compensation, wet-return interaction, independent local baseline |
| Handover click, repeat, or missing audio | Splice buffer status, delegate backpressure, heard source position, incoming reveal |
| Stutter | Callback timing distribution, route, thermal state, competing inference, allocations and underruns |
| UI claims success despite refusal | Archived execution descriptor and report source, not merely selected recipe |
| Crash during skip/close | Epoch/generation retirement, native reader count, stale callbacks |

Preserve the original logs, WAVs, JSON, and source hash. A rewritten summary cannot replace them.

## 35. Inspection and reproduction commands

These commands explain how to inspect or reproduce relevant evidence. They were not all executed during this documentation pass.

All Android development, builds, tests, and signing belong on DVB in `/home/boxes/bitchord-mix`. Do not recreate that toolchain on the PC mirror.

### Read-only source and artifact identity

```bash
cd /home/boxes/bitchord-mix
git remote get-url origin
git branch --show-current
git rev-parse HEAD
git status --short
sha256sum app/build/outputs/apk/prod/release/app-prod-arm64-v8a-release.apk
```

Do not reset or switch branches merely to make these values match the document. A different source hash means a different evidence scope.

### JVM and selected Android unit tests

On the configured DVB checkout:

```bash
./gradlew :djmix-core:jvmTest :shared:jvmTest :sharedUi:jvmTest \
  :djmix-analysis:test :app:testProdDebugUnitTest
```

New results supersede neither old results nor another source snapshot silently. Record the source hash, task names, logs, and report timestamps.

### Native host renderer

The existing [host build script](/home/boxes/bitchord-mix/tools/audition/build_host_renderer.sh) builds the production renderer with host-only adapters:

```bash
tools/audition/build_host_renderer.sh -o "$TMPDIR/vc109-loopmix-host"
```

It uses C++20, `-O3`, `-fno-fast-math`, and `-ffp-contract=off`. Host x86-64 execution is not Android ARM64 measurement.

### Golden harness prerequisites and output isolation

The vc109 harness imports NumPy and SciPy and invokes FFmpeg plus the JVM/native tools. A Python executable without those packages cannot run the real path.

Inspect the actual options before a fresh run:

```bash
python3 tools/run_vc109_golden_suite.py --help
```

Use a prepared Python environment with the required packages. Select a new output directory through the harness options. Do not overwrite the retained release pack while comparing results.

The existing harness unit tests are in [test_vc109_golden_suite.py](/home/boxes/bitchord-mix/tools/test_vc109_golden_suite.py).

### APK audit

The existing audit entry point is [tools/audit-apk.sh](/home/boxes/bitchord-mix/tools/audit-apk.sh). Read its current argument handling before invoking it on a different artifact.

Packaging verification does not authorize a rebuild, signing-key change, installation, data clear, release upload, or push.

No command here calls for deleting `djmix.db`, uninstalling the application, replacing credentials, or rewriting Git history.

## 36. Source navigation and glossary

### Primary source map

| Question | Source owner |
| --- | --- |
| Repository and development location | [REPOSITORY.md](/home/boxes/bitchord-mix/REPOSITORY.md) |
| Documentation authority and provenance | [START_HERE.md](/home/boxes/bitchord-mix/docs/knowledge/START_HERE.md) |
| Version identity | [build.gradle.kts](/home/boxes/bitchord-mix/build.gradle.kts) |
| Modules | [settings.gradle.kts](/home/boxes/bitchord-mix/settings.gradle.kts) |
| Android build/ABI/signing boundaries | [app/build.gradle.kts](/home/boxes/bitchord-mix/app/build.gradle.kts) |
| Permissions and components | [AndroidManifest.xml](/home/boxes/bitchord-mix/app/src/main/AndroidManifest.xml) |
| Startup | [BitChordApplication.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/BitChordApplication.kt) |
| Settings | [AppSettings.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/settings/AppSettings.kt) |
| Source resolution | [SourceResolver.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/SourceResolver.kt) |
| Source storage and participation | [SourceRegistry.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/data/sources/SourceRegistry.kt) |
| Android playback | [PlaybackService.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/PlaybackService.kt) |
| Player coordination | [CrossfadeController.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/CrossfadeController.kt) |
| PCM boundary and sink | [PrecisionAudioSink.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/audio/PrecisionAudioSink.kt) |
| Ordinary audio processing | [DspChain.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/audio/DspChain.kt) |
| Analysis and enrichment | [TrackAnalyzer.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt) |
| Whole-track structure wiring | [WholeTrackPipeline.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/smart/WholeTrackPipeline.kt) |
| Model registry | [models.json](/home/boxes/bitchord-mix/app/src/main/assets/models.json) |
| Execution-provider selection | [NpuSession.kt](/home/boxes/bitchord-mix/shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/NpuSession.kt) |
| Planning and portfolio | [ClubEnginePlanner.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/ClubEnginePlanner.kt) |
| Tempo policy | [TempoBridgePlanner.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/TempoBridgePlanner.kt) |
| Acoustic gates and repair loop | [AcousticMixVerifier.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/planner/AcousticMixVerifier.kt) |
| State-machine contracts | [MixContract.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixContract.kt) |
| Deadline policy | [MixMachineConfig.kt](/home/boxes/bitchord-mix/djmix-core/src/commonMain/kotlin/com/music/bitchord/djmix/core/machine/MixMachineConfig.kt) |
| Pair preparation | [PairPreparer.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PairPreparer.kt) |
| Prepared-session ownership | [PreparedSessionManager.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/PreparedSessionManager.kt) |
| Work lanes | [DjmixHeavyJobLock.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/DjmixHeavyJobLock.kt) |
| Native session construction | [LoopMixSession.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixSession.kt) |
| Native wrapper and retirement | [LoopMixRenderer.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixRenderer.kt) |
| Sink arms and alignment | [LoopMixPort.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/loopmix/LoopMixPort.kt) |
| Native transport/rendering | [loop_mix_renderer.cpp](/home/boxes/bitchord-mix/native/loopmix/loop_mix_renderer.cpp) |
| Club DSP components | [club_dsp_rack.h](/home/boxes/bitchord-mix/native/loopmix/club_dsp_rack.h) |
| Persistent DJ store | [DjmixDatabase.kt](/home/boxes/bitchord-mix/app/src/main/java/com/music/bitchord/playback/djmix/store/DjmixDatabase.kt) |
| Committed UI facts | [CommittedExecutionDescriptor.kt](/home/boxes/bitchord-mix/shared/src/commonMain/kotlin/com/music/bitchord/playback/smart/CommittedExecutionDescriptor.kt) |
| Independent audition | [run_vc109_golden_suite.py](/home/boxes/bitchord-mix/tools/run_vc109_golden_suite.py) |
| Final retained evidence index | [index.md](/tmp/vc109-golden-audition/index.md) |

### Glossary

| Term | Meaning here |
| --- | --- |
| APK | Android application package |
| ABI | Native binary interface; this APK packages ARM64 libraries |
| PCM | Decoded pulse-code-modulated audio samples |
| Frame | One time step across every audio channel |
| DSP | Digital signal processing |
| Deck | One prepared source region and its playback/processing state |
| Stem | An isolated or supplied musical part; not equivalent to an EQ band |
| Residual | Material reconstructed against dry audio to preserve the remaining mix |
| LR4 | Fourth-order Linkwitz–Riley crossover arrangement |
| Chroma | Energy representation across twelve pitch classes |
| BPM | Beats per minute |
| Downbeat | First beat of a musical bar |
| Preroll | Prepared processing before audible mix zero |
| Knot | A mapping point between mix time and source position |
| Generation | Identity for one current preparation/execution attempt |
| Player epoch | Identity for one player/controller lifetime |
| Tier 0 / Tier 1 | Non-stem versus eligible stem-enhanced prepared execution, subject to policy |
| ORT | ONNX Runtime |
| EP | Execution provider, such as CPU or an eligible accelerator |
| LUFS | Loudness units relative to full scale |
| LU | Relative loudness difference |
| dBTP | Decibels relative to full-scale true peak |
| RMS | Root-mean-square signal level |
| p95 | Value at the 95th percentile of measured observations |
| JNI | Java Native Interface |
| WAL | SQLite write-ahead log |
| Native probe | Measurements derived from the candidate native rendering |
| Independent audit | Separate measurement of rendered audio rather than planner intent |

---

**Bottom line:** vc109 packages a broad music application and a substantial source-aware native DJ engine. Its controlled canonical renders pass. Its final combined real-track audition and strict timing gates do not. This reference preserves both sides of that record.
