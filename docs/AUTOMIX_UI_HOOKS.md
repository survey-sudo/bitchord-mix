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
- JVM: `AutomixScreenTest` pins seek, pause and phase derivation.
