# AutoMix on the player screen: where it plugs into upstream

The visuals of an AutoMix mix (countdown, "Mixing", beat glow, cover dissolve, the point where
the title and cover change to B, the seek-bar marker) come from **one** state:

```
native ContinuousEngine  --LiveMix (seqlock, read every 20 ms)-->  EnginePlayer.MixTimeline
EnginePlayer.MixTimeline + heard frame  -->  AutomixScreen.derive() = AutomixScreenState
```

`LiveMix` is state, not an event: a seek, re-plan, withdrawal or the safety-net fade moves it in
place, so nothing on screen can keep moments the engine no longer plays (the vc160 bug: a seek
threw the SCRIPT_TIMELINE event away and the countdown ran on old moments).

A plan can run twice. The marker and artwork share a single heard-frame sample per tick.
They retain progress only for the same script, engine generation, track pair and first incoming
frame. A seek can change that frame even if the plan ID survives. The visual feed's own
generation still protects a new dissolve from late callbacks for an old one.

Readers of `AutomixScreenState` (all fork-owned, none computes mix timing of its own):

| What | Where |
| --- | --- |
| Countdown / "Mixing" text (`AppSettings.automixStatus`) | `playback/djmix/MixStatusDescriber.engineStatus` |
| Glow (`smartMixInProgress`, `smartMixBlend`), cover dissolve (`AutoMixVisualFeed`) | `playback/djmix/EngineMixVisuals` |
| Seek-bar marker (`smartTransitionWindow`) | `playback/djmix/TickEngine.publishEngineWindow` |
| Title, cover and position change to B at the takeover | `playback/engine/EnginePlayer.present` |

The upstream contract we feed is unchanged from upstream: `AutoMixVisualFeed` /
`AutoMixVisualState` and the reveal UI (`AutoMixRevealClock`, `AutoMixAmbient`,
`AndroidAutoMixCanvas`). Keep it that way; feed it, don't fork it.

## Hook points in upstream files

Each is a `FORK-HOOK(<id>)` line, counted by `tools/upstream-sync/hooks-check.sh` (`hooks.txt`).

| Upstream file | Hook | Calls |
| --- | --- | --- |
| `sharedUi/.../ui/player/PlayerControls.kt` | `player-status` (2) | `UpcomingTransitionChip`, `AutomixStatusLine` in `AutomixPlayerViews.kt` |
| `sharedUi/.../ui/player/PlayerHost.kt` | `player-status`, `mix-inspector` | status and inspector flows (defaults for desktop) |
| `app/.../ui/player/AndroidPlayerHost.kt` | `player-status`, `mix-inspector` | exposes `AppSettings.automixStatus`; its scrub intent cancels the feed, and `EngineMixVisuals` re-arms from the live state on the next tick |
| `sharedUi/.../ui/player/MixViewPopup.kt` | `player-status`, `mix-inspector` | the Mix View popup (still about 1,300 fork lines inside the upstream file: the next one to move out) |
| `app/.../playback/PlayerConnection.kt` | `shown-track` | `ShownTrack.report`: the track the screen has composed, so a landed dissolve completes only once the screen shows B |

Fork-owned files (kept as ours on a sync, `fork-owned.txt`): `playback/engine/`,
`playback/djmix/`, `ui/player/AutomixPlayerViews.kt`, `AutomixMotion.kt`, `AutomixUiFormatting.kt`.

## Checks

- Native: `loop_mix_queue_main --live-csv … --seek-at-frame F --seek-to-source S` logs `LiveMix`
  per block; a seek must move `origin` by the seek distance and leave the moments relative to it
  unchanged (used once for vc161 on synthetic pairs).
- JVM: `AutomixScreenTest` pins seek, pause, phase derivation and marker ownership.
- `EngineMixVisualsTest` replays delayed screen updates, handback, re-anchors and repeated plans.
  `MixLandingTest` checks that a missing or stale screen cannot acknowledge the incoming track
  before the bounded timeout. CI also runs `:sharedUi:jvmTest` for the artwork consumers.
  These tests exercise state, not the device compositor.

## Reading the playback clock

The renderer can emit HANDOVER before the listener reaches takeover. Preserve the running
script through that buffered interval only for a matching generation and handover frame.
The player presents B at takeover. If the playback head has crossed the whole interval
between polls, cross directly and record `engine.handover_without_present`. This is expected
for some cuts. A withdrawn plan with no matching boundary must disappear.

Run `python3 tools/analyze_telemetry_v3.py --after automix-telemetry.jsonl --out timing.md`
on an existing capture. The player lag is the difference between the estimated heard frame
at presentation and the target, at 48 frames/ms. File write times are asynchronous.
`engine.first_in_audible` is the native gain threshold, not a measured onset.
Missing events are unknown. The report cannot verify the composed frame or speaker output.

## Checking a captured cover handoff

For a portrait recording of a single transition between distinct static covers,
start on settled A and end on settled B. Keep the player open throughout. Run
`python3 tools/check_cover_flash.py clip.mp4` with ffmpeg and ffprobe available.
The check measures the upper artwork strip on original frame timestamps. A return
to A after reaching B, followed by B again, exits 1. Missing evidence exits 2.
It cannot assess animated covers, metadata latency, single-colour backgrounds,
other player layouts or the sound. A pass means no such reversal was detected.
Do not commit phone recordings.
