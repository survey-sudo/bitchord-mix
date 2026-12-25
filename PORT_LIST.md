# Port list: upstream v1.11.1..v1.12 inside fork-owned paths

Upstream release `115cde8e5`. Fork baseline: `0dac2e5bc` (Build C). Method: the automix commits were
reverted on a throwaway copy of upstream, that copy was merged, and the result recorded as a normal
merge of the real v1.12 so the next merge base stays correct.

| Commit | Disposition |
| --- | --- |
| `edca27c48`, `77e650daf` (automix rewrite) | **Not taken.** The fork keeps its own planner, loop mix, engine and Signalsmith sources. |
| `9ee1c08a1` ("refrence") | **Not taken.** Search-and-replace of "octave" with "reference" in comments and names. |
| `cbe7555da`, `109ba5b0d` (karaoke) | **Ported.** `AutomixModels`: karaoke uses the stem model or, on slower phones, the vocal model; `deleteStems`; `isReady(model)`. Verified-download and metered-consent rules are the fork's. |
| Smart Track Buffering (`7747acfc8`..`24b5141c4`) | **Merged**, off by default as upstream. Two fork hooks: it stays idle while the fork engine plays, and never delays the next track's download while AutoMix is on. |
| `7b2f5393a` (repo links) | **Merged**, except the update check, README download links and models address, which stay on the fork. |

## Previous sync (v1.10 to v1.10.1)

Upstream release: `f4170ce2e101b8550592bd301bc367dc74984a9a`. Fork baseline: `a1cde961`.
Unlisted paths merge normally. The previous ledger is retained below for audit history.

| Commit | Disposition |
| --- | --- |
| `d47d08ce` (SEC-14) | **Ported / already covered.** Added null checks to `TrackFeatures.nativeAnalyze`, `MelSpectrogram.nativeCompute`, and both vocal JNI array paths. `LoopMixRenderer.nativeSetEnvelope` checks both arrays and copies only their common length. The fork already guards `nativeSetDeck`'s sample and knot arrays and the stereo destination in `nativeRender`; retained those checks and the vc105 rack. |
| `1d6915a0` (AUD-09/10) | **Ported.** `PrecisionAudioSink` requests dither only for non-PCM16 input encoded as PCM16. `TransitionFilterProcessor.isEchoing` lets merged `DspChain` engage the limiter for wet output; `PcmBoundary`, negotiation and precision tests merge normally. |
| `20f878ae` (AUD-18) | **Ported.** `usb_transport.cpp` uses the ISO packet policy for frame-aligned transfer accounting, including short packets and DoP behavior. Kept the shared policy and tests and added the opt-in CMake target. |
| `ff55aac2` (AUD-17) | **Ported.** `BCHORD_BUILD_NATIVE_TESTS` also exposes `usb_stream_test` without changing the default APK build. |
| `4c36abdf` (AUD-18) | **Ported.** The USB transport qualifies the shared ISO packet policy names as in the tag. |
| `78975c67` (AUD-17) | **Ported.** USB JNI rejects null buffers before reading Java array lengths. |
| `f500ee90` (AUD-15) | **Ported.** `TrackFeatures.nativeResample` and `MelSpectrogram.nativeResample` reject null PCM before accessing it. |
| `f838cd4a` (PBK-04) | **Ported.** Reject the same queue occurrence in conventional and smart scheduling, preparation, and native/classic arm guards. Distinct queue entries with the same media ID remain eligible. |
| `3007a78e` (PBK-03) | **Ported / already covered.** Keep the fork's process-owned capture retirement for admitted renderers. Schedule delayed, cancellation-independent destruction for the unadmitted fallback. |
| `612b9cf2` (PBK-09) | **Ported.** `MixViewPublisher` checks the actual popup-open state before scheduling waveform decoding. Opening during a classic blend can request missing waveforms. |
| `af7fede9` (PBK-10) | **Ported.** The merged version-swap path calls the fork controller's exposed `listenTo`, which delegates to `PrepCoordinator` for idempotent detach/attach. |
| `62dadccb` (PBK-02) | **Ported.** Classic overlap trim uses the reciprocal of the actual fader gain sum when that sum exceeds one. Native LoopMix retains the vc105 DSP rack and peak control. |
| `f5946d88` (PBK-R1) | **Ported.** Invalidate stale standby on playlist replacement or a seek to a different queue item, including armed blends. Natural advance and append keep their existing paths. |
| `43adba30` (PBK-06) | **Ported.** Added the advanced-planner regression for phase lock off, unrequested echo off, and outgoing tempo unchanged, without changing fork effect behavior. |
| `64ee9afd` (PBK-07) | **Ported.** Retain the stopped deck timeline. Classic and native arm reuse a fully identical ordered queue; different entries or replacements force a full transfer. Smart visuals retain their immutable arm snapshot. |
| `55f1b71b` | **Ported.** Removed the obsolete Musixmatch and PaxSenix entries from the fork README. LRCLIB and other remaining lyric providers stay available. |
| `f0f704d6` | **Ported.** ISO accounting counts only accepted music, not padding; retained the strengthened native tests. Upstream-owned PCM grid, Bluetooth, DAC volume and exclusive-device fixes merge normally. |

## Previous sync

### Port list: upstream v1.9.1..v1.10 inside fork-owned paths

Each commit below changed a file the fork owns. The merge KEPT the fork's version. For every row,
read the upstream diff and re-implement its intent in the fork code (or tick 'not applicable' with a reason).

- [x] `6dedd1c9` fix(player): outside shuffle buttons use the app's shuffle, not ExoPlayer's (Uvesh Menpur, 2026-11-06) — **Ported**: set `into.shuffleModeEnabled = false` in `CrossfadeController.begin()` and `CrossfadeController.armLoop()` (`PlaybackService.kt` half merged via hotspot merge).
- [x] `1db2b0c1` reduce apk size (Kushagra Singh, 2026-11-17) — **N/A / Deferred to Step 7 (`models-v1`) per Step 2 scope**: Step 2 retains `onnxruntime-android-qnn:1.29.0` + `qnn-runtime:2.42.0` and bundled `.onnx` assets (`TrackAnalyzer.unpackedAsset`, `BeatTracker`, `VocalTracker`, `app/build.gradle.kts`) so automix/NPU/SCNet stay working for the Step 2 gate. `AutomixModels.kt` is merged in-tree with `BUNDLED_ASSETS_ACTIVE = true` and `RELEASE_URL` pointed at `survey-sudo/bitchord-unified/releases/download/models-v1/model_` ready for Step 7 (`BASIC_OPT` fallback in `BeatTracker`/`VocalTracker` is N/A while full QNN ORT 1.29.0 ships).
- [x] `a637ba32` feat(player): prefetch next track artwork for AutoMix transitions (Galaxyyss, 2026-11-17) — **Ported**: added `onArmAutoMixIncoming: (MediaItem) -> Unit = {}` parameter to `CrossfadeController`, invoked at `begin()` and `armLoop()`, wired to `PlaybackService::prefetchAutoMixIncoming`.
- [x] `438994ca` feat(automix): publish AutoMix visual state and interruption cancellation (Galaxyyss, 2026-11-17) — **Ported**: added visual generation tracking, `armAutoMixVisual`, `clearAutoMixVisual`, `checkAutoMixVisualTimeline`, `cancelAutoMixVisual`, `effectiveFadeSpan` (preserving `djmix52`'s `fourBarsMs` cap), classic (`begin`/`startFade`/`handOff`/`driveFade`) and LoopMix (`armLoop`/`driveLoopMix`/`finishLoop` with `session.clock.releaseAt`) feed emissions, and interruption cancellation in `SeekAction` (`CANCEL`/`EMERGENCY_TAIL`), `onMediaItemTransition`, `onSkipRequested`, `tick`, `loopBail`, `release`, `finish`, and `bail(force)` (placed after the `!force` freeze guard).
- [x] `e7d10c0e` radio page (Kushagra Singh, 2026-11-18) — **N/A in fork-owned paths**: Radio UI merged normally in upstream-owned files; the only touch in `fork-owned` paths was `AutomixModels.RELEASE_URL`, which is superseded by `survey-sudo/bitchord-unified` `models-v1` + `BUNDLED_ASSETS_ACTIVE = true` in Step 2.
- [x] `dd102c2d` fix(player): smooth AutoMix artwork, Spotify Canvas handling, opt-in toggles (Kushagra Singh, 2026-11-21) — **Ported**: `CrossfadeController.driveFade()` now reads `outClock.read(out).toLong()` instead of raw `out.currentPosition` (`AutoMixRevealClock`, `AutoMixCover`, `AutoMixCanvas`, and `PlayerControls` glass-frost hold merged cleanly in `sharedUi`).

## Files
```
 app/src/main/java/com/music/bitchord/playback/CrossfadeController.kt              | 162 +++++++++++++++++++++++++++++++++++++++++++++----
 app/src/main/java/com/music/bitchord/playback/smart/AutomixModels.kt              | 232 ++++++++++++++++++++++++++++++++++++++++++++++++++++++++++++++++++++++
 app/src/main/java/com/music/bitchord/playback/smart/TrackAnalyzer.kt              |  25 ++------
 shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/BeatTracker.kt  |  43 ++++++++-----
 shared/src/jvmSharedMain/kotlin/com/music/bitchord/playback/smart/VocalTracker.kt |  32 ++++++----
 5 files changed, 435 insertions(+), 59 deletions(-)
```
Show one: git show <sha> -- <path>    All: git diff v1.9.1 v1.10 -- <path>

## Upstream ADDED files inside fork-owned paths (kept; review)
- `app/src/main/java/com/music/bitchord/playback/smart/AutomixModels.kt` — **Reviewed & kept compiling**: set `BUNDLED_ASSETS_ACTIVE = true` for Step 2 and pointed `RELEASE_URL` to `survey-sudo/bitchord-unified/releases/download/models-v1/model_` so no upstream download occurs before Step 7.
