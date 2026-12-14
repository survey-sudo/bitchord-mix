# DEVCTL (devDebug only)

DEVCTL is a small, adb-driven control surface for the BitChord development build. It is **not** in `prodDebug`, `devRelease`, `prodRelease`, or benchmark variants. The Android entry point is an exported `ContentProvider` only because Android's adb shell needs an IPC target; every provider operation checks the actual Binder calling UID and accepts only root (`0`) or adb shell (`2000`). It has no URI grants, and it never trusts a UID supplied in a request. `adb` is the only intended caller.

The host wrapper prints one JSON object to stdout. It preserves `ADB_SERVER_SOCKET` by using the caller's adb binary/server, and honors `ANDROID_SERIAL` for the PC relay/M6 route. The default package is `com.dev.bitchord` (override with `DEVCTL_PACKAGE`).

```sh
export ANDROID_SERIAL=<m6-serial-or-relay-target>
export ADB_SERVER_SOCKET=<as supplied by the PC relay>
tools/devctl/devctl.sh configure --automix on --energy auto
tools/devctl/devctl.sh search "song title" --limit 20
tools/devctl/devctl.sh pair <out-media-id> <in-media-id>
tools/devctl/devctl.sh next <media-id>
tools/devctl/devctl.sh configure --speed 1.25 --skip-silence on   # AppSettings.playbackSpeed / skipSilence
tools/devctl/devctl.sh shuffle on|off
tools/devctl/devctl.sh queue-remove <queue-index>
tools/devctl/devctl.sh queue-stream <youtube-video-id> [--title T] [--artist A] [--mode next|end|replace]
tools/devctl/devctl.sh play
tools/devctl/devctl.sh pause
tools/devctl/devctl.sh seek 30
tools/devctl/devctl.sh seek-before 8 --plan-id <plan-id>
tools/devctl/devctl.sh plan
tools/devctl/devctl.sh scores
tools/devctl/devctl.sh candidates
tools/devctl/devctl.sh override --rank 2 --plan-id <plan-id>
tools/devctl/devctl.sh override --recipe C2 --plan-id <plan-id>
tools/devctl/devctl.sh override --technique <DjTechnique-name> --plan-id <plan-id>
tools/devctl/devctl.sh log --limit 100
tools/devctl/devctl.sh capture --output ./transition.wav
tools/devctl/devctl.sh export --output ./flag-bundle.zip
tools/devctl/devctl.sh reset-taste
```

`configure` explicitly enables/disables AutoMix and optionally selects Auto energy or a manual 0–100 value through the existing `AppSettings` setters. Nothing is enabled or changed merely by installing DEVCTL or reading status. A fresh app install defaults AutoMix off, so start with `configure --automix on --energy auto`. Search also requires the normal app audio-library permission (on Android 13+, grant with `adb shell pm grant com.dev.bitchord android.permission.READ_MEDIA_AUDIO`).

`configure --speed/--skip-silence` set the user-facing playback speed (0.25–3) and skip-silence, which `PlaybackService` applies to the players (and which the engine entry gate reads). `shuffle` sends the player's shuffle-button command and waits for it to take effect. `queue-remove` is the queue screen's service-side remove (with Undo history) of the item at an absolute queue index. `queue-stream` queues a streamed track as a search result does (`Song(videoId)` → `toMediaItem()`, `bitchord://watch?v=`): `next`/`end` use the user-queue insertion index; `replace` starts a fresh one-item queue (call `play`). Pass `--title/--artist` when source matching matters.

`pair` requests A then B in Media3's queue and prepares it; `next` inserts a user-queue item after the current item. `seek-before` is guarded by the plan id and seeks the current outgoing deck to `frozenExitMs - N seconds`; it checks the retained plan ID and track pair (see live-generation limit below). `override` selects only a prepared portfolio candidate that the existing ranker already produced. It does not change ranking weights, scores, or portfolio membership, requires native verification and the existing safe lead window, and adds a `DEVCTL_OVERRIDE ... rankingUnchanged=true` placement reason to the retained plan and subsequent flag export.

For A/B testing, queue and play the pair, wait for `status` to report `PREPARED`, read `candidates`, and apply any override **before** seeking near the transition (the normal safe promotion path needs at least 20 seconds of lead). Then read the accepted plan ID and use `seek-before`. Capture/export selects the active or last-completed transition once and reports missing capture rather than substituting another generation.

`capture` uses the existing `DjmixServices.flagSelectedMixAsync` capture pin and returns the captured `mix_capture.wav`/`.flac` when the transition supplied one; `export` copies the complete `Flag this mix` zip. Both outputs are copied through `run-as` and checked by size and SHA-256. `reset-taste` calls the existing serialized `DjmixServices.resetLearnedPreferences` path.

`engine fail-writer` (devDebug only) requests one failure on the active writer outside a committed mix. The reply confirms the request only. Check `engine status` for `engine_failure`, then verify `status` still shows the same song playing with advancing position on ExoPlayer.

## Inventory (built on existing app surfaces)

| Existing surface | How DEVCTL reuses it |
|---|---|
| `DjmixServices` retained mix context | `plan`, `scores`, and `log` read the detached active/last completed `RetainedMixContext`; the context already carries the frozen plan, canonical script, score evidence, events, telemetry, capture status, and provenance. |
| `DiagnosticsBundler` / **Flag this mix** | `export` and `capture` call `flagSelectedMixAsync`; the existing bundle includes `plan.json`, `script.json`, `events_5min.jsonl`, `telemetry_5min.jsonl`, analysis summary, flags/taste snapshots, and `mix_capture.*` when available. |
| `TelemetryV3Writer` and `AutomixTelemetry` | `log` returns the existing recent telemetry/event lines; seek origin is marked `devctl:<action>`, and overrides use `AutomixTelemetry.event` without creating a second event store. |
| Existing debug tuning | `DevOverrides` already reads `dev_overrides.json` (splice offset, energy/stems); `DjmixFlags` has debug force-recipe flags. DEVCTL leaves those settings untouched and uses a one-transition portfolio override instead. |
| Dev flavor extras | `src/dev` changes package/label and allows cleartext; existing launcher/song-share deep links and normal exported MediaSession service are unchanged. No existing general-purpose song/plan adb RPC was found. |
| Existing debug adb hook | `DownloadTestReceiver` remains separate and DUMP-protected. DEVCTL does not widen or reuse its download-test actions. |
| Media3 / `PlaybackService` | `pair`, `next`, `play`, `pause`, `seek`, and `seek-before` use the app's `MediaController`, `PlaybackService`, `Song.toMediaItem`, and queue tier metadata; no alternate player is created. |
| Prepared portfolio and native admission | `candidates` calls `PairPreparer.ensurePortfolio`; `override` borrows a live verified/prewarmed session from the preparer cache when available, builds only on a cache miss, and calls `promotePortfolioCandidate`. Rejected borrows stay cache-owned, and replacements retire displaced sessions through the existing retirement path. This uses the existing executable/native-probe admission and lead/deadline checks. |
| Existing taste reset | `reset-taste` directly awaits `DjmixServices.resetLearnedPreferences`; no separate preference store exists. |
| Analysis/cache stores | Not exposed. The former `reset-analysis` command was removed because cold database recovery can delete taste/history too; see below. |
| Existing capture | The retained context's capture owner supplies the existing ring capture; DEVCTL does not add a second recorder or alter audio. |

## Build and exclusion proof

Build the dev surface with `:app:assembleDevDebug`. `tools/devctl/check_release.py` is wired as `checkDevctlReleaseExclusion`; it checks every merged `prodRelease` manifest, the R8 mapping, and every DEX `class_def` in the actual release APK. It also has a positive devDebug control check. Release APKs are temporary verification artifacts and are deleted after the proof per arena policy.

The provider is `exported=true` only in `src/devDebug/AndroidManifest.xml`; the UID gate is tested for root/shell and a broad set of application UIDs, and all inherited provider IPC entry points are gated. `DevctlProtocolTest` covers stale/invalid requests and no ranking mutation. Host tests in `tools/devctl/test_devctl.py` cover adb relay/serial propagation, encoded arguments, export integrity, errors, and release scanner failure-closed behavior.

## Known limits

- **Unpinned rank:** `candidates` and `override` independently read/recompute the ordinary portfolio. Rank 2 can change between calls even if the current plan ID is unchanged; no snapshot/candidate token is pinned. Prefer the recipe/technique selector when that distinction matters.
- **Retained seek anchor:** `seek-before` validates a retained plan ID and the track IDs, not the live generation/epoch. Requeueing the same A→B while new prep is pending can accept an older exit point. Do not treat this as a live-generation guarantee.
- **Timeouts and `ok:true`:** host/provider timeouts stop waiting, not necessarily the separately owned work. An override, taste reset or export can finish after a timeout. `ok:true` is command acceptance/returned state, not proof of audible playback or atomic completion; inspect status/plan/log rather than blindly retrying.
- **Queue acknowledgement:** `pair` performs separate context/player operations without an applied-queue acknowledgement. Party locks can ignore `pair`/`next`; `ok:true` alone does not prove the requested queue applied or restore prior state after a partial operation.
- **Multi-user:** the wrapper has no Android `--user` selector and follows `content query`'s default user. Device serial selection is not Android-user selection; multi-user operation is not supported.

### Analysis reset removed; database follow-up

`reset-analysis` is intentionally absent from both provider and wrapper. The pre-existing `DjmixDatabase.openOrNull` recovery can delete the entire database and sidecars after a failed writable open, including taste and transition history. Force-stop/cold-open could therefore erase more than analysis caches and could not guarantee the previously advertised preservation. That fallback is unchanged and is a separate follow-up: provide non-destructive database recovery before reconsidering any analysis-reset command. `reset-taste` remains available through the existing preference owner.

The exclusion checker uses explicit validation errors, including under `python3 -O` / `PYTHONOPTIMIZE`. Both the release and Android CI workflows run `checkDevctlReleaseExclusion` (which depends on prodRelease assembly) before their audit and publication/upload steps. Manual prodRelease assembly alone does not run this verification; invoke the check before distributing an artifact.
