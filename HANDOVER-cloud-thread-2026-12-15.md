# Handover: cloud planning and audit thread (2026-12-15)

From the Claude cloud thread "Help me work out a plan for a project" (session
`session_01MoC7zkBsomnQHceN2eMTBU`, about 07:00 to 10:20 UTC). The owner is moving
this work to T3 Code. This file is everything that thread did, so nothing has to be
redone. Like every handover here, it is a hypothesis to check against source
(AGENTS.md, "Documentation rules"); the code and the owner's latest word win.

This file rides on the PR #1 branch only so it can be fetched. Drop this commit
before PR #1 is ever merged.

```
git fetch origin claude/project-thread-niho7z
git show FETCH_HEAD:HANDOVER-cloud-thread-2026-12-15.md
```

## 1. Where things stand (read this first)

| Item | State | Next action | Needs owner's go? |
|---|---|---|---|
| Master plan (Appendix A) | Written, waiting for the owner's edits | Ask the owner for edits or a go | Yes, before any phase starts |
| Bug audit of vc141 (Appendix B) | 11 findings from reading source; none reproduced on a phone | Read the arena run (section 5), then reproduce 1, 2 and 5 on a phone | Phone install: yes |
| P0 cold-launch fix | On `origin/fix/p0-first-run-engine-ui-duration` (`82556b8b`), APK built, never installed | `adb install -r` the audited APK, cold-launch check | Yes |
| PR #1 (S4 echo-out Festival-only) | Draft, parked, **never compiled** | Compile on the arena; keep as draft until the owner decides | Yes (policy change) |
| Arena test/lint/native run | Started 07:32 UTC, results never read | Read the T3 thread in section 5 | No |
| Cloud thread on the tailnet | Joined at about 10:15 UTC; the container is ephemeral | Remove the node when done (section 6) | No |

## 2. What the owner asked, in order

1. Help work out a plan: Apple Music AutoMix greatness on Android. The owner's own
   phone is the POCO F6, and they count its Hexagon V73 NPU as the counterpart to
   Apple's Neural Engine, so NPU work is in scope.
2. "Consult your master project, plan what's the big thing", then approved a 4-step
   plan ("do what you gotta do", then "do the rest first then").
3. Then stopped the thread: many PRs and docs are stale and don't match reality, and
   the thread had skipped the first ask. Make the master plan for Apple-level
   AutoMix first. Result: Appendix A. Execution paused; PR #1 parked as a draft.
4. Connected Boxes MCP and picked "Turn on Tailscale for phone access".
5. "It's getting complicated. Now do the full app audit to catch bugs." Result:
   Appendix B.
6. Set up T3 Code access for the thread.
7. Said the phone is reachable over Tailscale, sent a wireless-debugging pairing
   screen, and approved a Tailscale login for the cloud container.
8. Decided to move to T3 Code and asked for this handover.

Owner direction learned in this thread (also in project memory):
- Plan from source, not from docs or old PRs; many of those are stale.
- Make the plan first and wait for the owner's go before executing.
- The F6 is the owner's phone; the M6 is the agents' test phone (AGENTS.md).
- At 10:04 UTC the owner denied a Remote Control session on the research box
  (it was for installing the P0 APK). Don't ask for that again unprompted.

## 3. Code changes made

Only one, and it is parked.

**PR #1** <https://github.com/survey-sudo/bitchord-mix/pull/1>, branch
`claude/project-thread-niho7z`, commit `30573ce6`, draft.
- Why: vc126 `ForbiddenFxGuard.modeRefusal` ignored the mode, so the owner's
  Festival-only remark about hard echo-outs became an S4 ban in every mode
  (AGENTS.md lists this as a known violation).
- Change: S4 is refused only when `level == DjLevel.FESTIVAL`. The brake/spinback
  family (F2/F7/F9) stays refused everywhere through `transitionRefusal`, unchanged.
  The script check and callers now pass the mode: `ClubEnginePlanner.kt:258` and
  `:326`, `MaestroJointRanker.kt:319`, `AcousticMixVerifier.kt:609`.
- Not compiled; nothing in the cloud thread could build. CI is red for the
  pre-existing reason in finding 11, not because of this diff.
- It is a musical-policy change. By the release rules it ships alone, with
  same-pair phone A/B and the owner's acceptance. In the master plan it belongs to
  phase 3 ("one home for mode policy").
- The master plan's open question "brake and spinback banned everywhere, or back in
  Festival?" is ticked in the owner's copy, but no answer is written. Ask.

## 4. Audit notes beyond Appendix B

Appendix B has the table. Extra evidence for whoever fixes them:
- **1 (engine refusal is permanent):** `engineRefused` is declared at
  `PlaybackService.kt:704` and filled in `returnToExo` at `:879`. `EnginePlayer.kt:787`
  (the `cross()` boundary hand-back) adds the incoming mediaId when its tape `b` is
  null. `:452` and `:481` do the same on `TAPE_STARVED`. Nothing clears the set
  except process death. Commit `1ff40b57` said a source that isn't cached yet should
  be re-checked, not remembered.
- **2 (P0):** the earlier diagnosis and owner action are in `HANDOVER-P0-first-run.md`
  on `origin/checkpoint/p0-first-run` (`e8c435ab`). APK sha256
  `97321e68bde5d62a0c3620449e2fdded186952f9862e823947357ff2159d28fe`, at
  `/home/boxes/handoff/p0-first-run/apk/app.apk` on the research host.
- **3 (lyric snap):** the old guard is in `ship-integration`
  `TrackAnalyzer.kt:1759` (it snapped only with an `entryPocket`).
- **9:** `enterEngine` (`PlaybackService.kt:803` to `:851`) has
  `val controller = crossfade ?: return true` at `:804`.
- **11:** `std::construct_at` at `native/loopmix/loop_mix_renderer.cpp:1103` fails the
  host "Native analyzer tests" job (g++ `-std=c++17`). Check whether the NDK build
  uses C++20 before calling this app-breaking; the arena run should say.
- Process issue, not a bug: vc136 and vc137 mixed execution and taste changes in one
  release, against the release rules.
- Not covered line by line: the rest of `PlaybackService` (11,916 lines), UI, Wear,
  TV, web and lyrics.
- Findings 3 and 4 change planner inputs, so fixing them changes what plays on pairs
  nobody complained about. Each needs its own release with same-pair A/B.

## 5. Work left running

- **Arena run of unit tests, lint and native checks on vc141, read-only.** T3 Code
  on DVB Folio, thread title "Audit run: tests, lint, native checks on vc141
  (read-only, retry)", id
  `mcp:launch:f620a1f240933c510afc3a055a10fb8ddd66d7868ea0deaf516c015ef2614812`,
  worktree
  `/home/boxes/.t3/worktrees/bitchord-mix/audit-vc141-readonly-20-66c1a98df5e396ef`,
  model opencode `tokenharbor/claude-haiku-5.5` (high), started 07:32 UTC. The first
  launch with claudeAgent exited with code 1. Its results were never read, because
  the T3 connector went down (503) at about 08:05 UTC. Read it, put the results in
  the audit's "Arena run" section, and correct finding 11 if needed. Stop the
  worktree's devbox if it is still awake.
- **Phone reproductions:** findings 1, 2 and 5 on the M6 (or the F6 when it is back
  online), with phone captures.

## 6. Access and infrastructure state at handover

- **Cloud thread container:** no route to the dvb arena, `/home/boxes`, the PC adb
  bridge or the phones, except through Tailscale below. GitHub API works.
- **Tailscale from the cloud container (new today):** built Tailscale 1.106.6 with
  `go install` and ran it in userspace mode (`--tun=userspace-networking`,
  `--socks5-server=localhost:1055`, `--no-logs-no-support`). Node
  `claude-cloud-bitchord` joined the owner's tailnet after the owner approved the
  login. Control works through the cloud proxy. UDP is blocked, so traffic only
  goes over DERP relays, and only the Singapore relays are allowed.
  - Ping to the PC (`hfzhkn`, the adb bridge host) worked via DERP Singapore at
    487 ms.
  - The bridge port `100.66.220.22:8443` accepted a TCP connection but returned
    nothing to the adb `host:version` and `host:devices` requests. The adb server
    behind it may be down, or the port may not speak plain adb. Not investigated
    further.
  - The M6 (`poco-m6-pro`) was online, but its home relay is Denver (DERP region
    13), which the cloud allowlist doesn't include. So the M6 wasn't reached
    directly. The F6 (`poco-f6`) has been offline for 5 days.
  - The wireless-debugging pairing code the owner sent was never used (one-time).
  - The container is ephemeral, so the node goes offline when the session ends.
    Remove `claude-cloud-bitchord` in the Tailscale admin console when it is no
    longer needed.
- **The owner's personal cloud environment ("Default")** now allows
  `login.tailscale.com`, `controlplane.tailscale.com` and `derp3e` to
  `derp3h.tailscale.com`. The owner approved each change. Remove them in the
  environment settings if they aren't wanted.
- **T3 Code connectors:** "T3_Code" (DVB Folio) has returned 503 since about 08:05
  UTC. "T3Code" reaches a different environment ("boxes"), and Linked environments
  is off there (Settings → Labs), so it can't read DVB Folio threads.
- **Boxes MCP:** Tailscale integration for project bitchord-mix is still "not
  enabled". Starting a Boxes thread failed with `claude_auth_required`.
- **GitHub CI:** red on every branch at "Native analyzer tests" (finding 11), so CI
  can't produce APKs.

## 7. Mistakes in this thread (don't repeat)

- Jumped into code (PR #1) before the master plan the owner asked for. Plan first,
  then wait for the go.
- An accidental `git checkout origin/ae3 -- .` reverted the working tree. It was
  restored at once with `git checkout HEAD -- .`; nothing was lost.

## 8. Suggested order for the next agent

1. Read the arena run (section 5) and finish the audit's "Arena run" section.
2. Get the owner's edits or go on the master plan (Appendix A, and its open
   questions).
3. With the owner's go: install the P0 APK with `adb install -r` on a phone and do
   the cold-launch check. This is phase 1's first step.
4. Reproduce audit findings 1, 2 and 5 on the phone. Fix finding 1 next, as an
   execution-only change in its own build.
5. Fix finding 11 (placement `new`) so CI goes green. Execution only.
6. Findings 3 and 4 are planner-input changes: separate releases with same-pair A/B.
7. PR #1 stays a draft until the owner decides; compile it on the arena first.

---

## Appendix A: master plan (exported 2026-12-15)

Living copy: <https://claude.ai/artifact/JTiSGYkKaj5QJAMMG9Mw4m> (owner's Claude Docs).
The roadmap diagram didn't export. It said:

| Phase | Work | Gate |
|---|---|---|
| 1. Plays as planned | Land the P0 fix. Phone-capture the 17 reference pairs. Count upgrade, floor, gapless, Exo per transition. Fix the top cause, one per build | At least 95% play as planned, and the owner finds it no worse by ear |
| 2. Match Apple's blend | Apple vs BitChord on the same pairs. Tempo glide through the overlap; loudness within ±2 dB; land on B's own arrival; iOS 27-style loop bridges | The owner prefers it, or can't tell it from Apple, on most pairs |
| 3. Club-level Festival | Stem swaps, risers, loops, FX between smooth blends. One home for mode policy. Variety, no trick dominates. Retire the two-player path | The owner rates it club-DJ level on their own sets |
| 4. NPU stems on the F6 (after Gate 1, alongside 2 and 3) | SCNet stems on the Hexagon V73, timed against CPU on the same windows | Faster, same sound, no throttling over a 10-minute set |


### The goal

BitChord's AutoMix should sound at least as good as Apple Music AutoMix on the same songs, on a POCO F6, judged by the owner's ears on phone captures. Passing a test or a benchmark doesn't count toward that.

- **Floor:** every transition is a beat-matched, phrase-aligned blend that never stutters, gaps or drops out. That's where Apple is on its worst transition.
- **Bar:** a listener can't tell where one song ends and the next begins, the way Apple's clip 5 drew "I thought it was the same song".
- **Beyond Apple:** Festival plays like a competent club DJ, with stems, loops, risers and tasteful FX between smooth blends. Apple doesn't offer that.

### What Apple AutoMix actually does

Apple's greatness is the core blend done perfectly every time, plus a quiet crossfade when a pair doesn't fit. It isn't exotic tricks. Our measurements of the owner's seven reference clips (Nov 27) and Apple's public descriptions agree on this.

| What Apple does | Evidence |
| --- | --- |
| Tempo glides continuously over 10 to 30 s, up or down, with no steps | Clip 4: 124.7 to 128.4 BPM over about 18 s. Clip 6: 127.5 to 129.7 over about 30 s. Clip 7: about 87 to 81 over 10 s |
| Loudness holds within about ±2 dB through the whole transition | All clips. Bass is never doubled; it may dip about 15 dB for about 8 s while basses swap (clip 2) |
| Highs and mids hand over over several seconds, never in 10 to 20 ms | Clip 4: A's highs go from −17 to −30 dB. Clip 6: A's mids fade over about 6 s |
| Long blends that land on B's own arrival, on a phrase | Clip 6: a 2-beat break at 33.2 s, then B's drop at 34.6 s at full level |
| Showcased pairs sit within about 5% tempo | All seven clips |
| iOS 27 rebuilds outros and intros: it repeats sections to bridge and retimes so tempos line up | [9to5Mac](https://9to5mac.com/2026/07/16/ios-27-makes-one-of-my-favorite-apple-music-features-even-better/), [RouteNote](https://routenote.com/radar/apple-music-automix-gets-a-major-upgrade-in-ios-27/) |
| When a pair doesn't suit, it plays a simple crossfade or trims silence, or stays off for incompatible tempos and genres | [RouteNote](https://routenote.com/radar/apple-music-automix-gets-a-major-upgrade-in-ios-27/), [heise](https://heise.de/-11139247) |

Everything audible here is DSP plus good timing decisions. Apple publishes nothing about using the Neural Engine for AutoMix. The F6 can run all of this; what separates us from Apple is judgment and reliability, not hardware.

### Where BitChord is today

The architecture we need is mostly in place on `ae3` (vc141, Dec 14). What's missing is proof that it plays as planned on a phone. This section is read from source, not from the docs, several of which are stale.

| Area | State on `ae3` (vc141) | Where in source |
| --- | --- | --- |
| Player | The continuous engine ("the mixer is the player") plays AutoMix by default in every build. ExoPlayer is only the fault fallback | `DevOverrides.engineAutomix`, `EngineEntry.kt` |
| Failure ladder | The ladder exists: upgrade, then floor blend, then a later floor, then gapless, then the ExoPlayer boundary. Songs with no tape go straight to ExoPlayer | `MixMachine.engineStep` |
| Tempo | Smoothstep glide: A eases to a shared tempo before the overlap, the overlap holds it, and B settles afterwards. Nothing is stepped | `SharedTempoGlide`, `TempoGlideCurve` |
| Planner | The club planner, recipe interpreter and a joint ranker, with 28 recipes | `ClubEnginePlanner`, `MaestroJointRanker`, `resources/recipes` |
| Stems | SCNet int8 on CPU, now prepared live for the ranked placement only | vc141 commits `563f043`, `4ebffab` |
| Bans | Brake and spinback banned everywhere. The S4 echo-out is banned in every mode, not just Festival (parked fix: draft PR #1) | `ForbiddenFxGuard` |
| NPU | Off in source: `QNN_ENABLED = false`, `RUNTIME_AVAILABLE = false`. A V73 add-on for SM8635 exists but has never run on a device | `NpuSupport.kt`, `npu-addon/v73` |
| Known P0 | After a fresh launch, AutoMix never analyses until a force-close. A fix is on a branch but hasn't been tested on a phone | `fix/p0-first-run-engine-ui-duration` |
| Size | `PlaybackService` is 11,916 lines and `CrossfadeController` is 2,472. Both still hold playback decisions | line counts |

The newest evidence (Dec 14 to 15) is from the M6 test phone. Nobody has measured AutoMix on the F6 since it went offline four days ago.

### The gap

The biggest gap is that we don't know how often a planned mix actually plays as planned on a real phone. Everything else is guesswork until we do. Four gaps, from most to least certain:

1. **Reliability (certain).** The seam between the engine and ExoPlayer still breaks AutoMix outright: P0 kills analysis for a whole session. Streamed songs reach the engine only through progressive tapes, which are new. We have no count, from real listening, of upgrade vs floor vs gapless vs ExoPlayer.
2. **Policy spread across layers (certain).** Bans are checked at planning, ranking, freezing and script build. One remark from the owner became a rule in four places, as the S4 case shows. Each extra check is another way for a good plan to be dropped.
3. **Musical judgment vs Apple (unproven).** No same-pair comparison of BitChord against Apple exists yet. These are things we could hear, but they're hypotheses:
   - the tempo is held through the overlap, where Apple keeps gliding;
   - there's no iOS 27-style bridging that loops a section of the outro or intro;
   - the landing may not sit on B's own arrival;
   - loudness may drift more than ±2 dB.
4. **Process (certain).** We shipped six builds (vc136 to vc141) in two days, some mixing execution fixes with taste changes. That breaks the "one concern per release" rule, so nobody can tell which change helped.

### The master plan

Four phases, in order. Each one ends at a gate that the owner judges by ear on phone captures. Each release carries one concern, so we can tell what helped.


Phase 1 starts now. The NPU work begins after Gate 1, alongside phases 2 and 3. The 95% figure is a proposal for the owner to set.

1. **Plays as planned.** Land the P0 fix. Then capture the 17 reference pairs on the phone and count, per transition, whether it played the upgrade, the floor, gapless or ExoPlayer. Fix the biggest cause first, one cause per build, and re-run the same pairs after each fix.
2. **Match Apple's blend.** Record Apple and BitChord on the same pairs and give the owner a blind pack. Build one capability at a time where Apple wins, audition each, and keep only what they prefer. Candidates: tempo gliding through the overlap, loudness held within ±2 dB, landing on B's own arrival, and iOS 27-style loop bridges.
3. **Club-level Festival.** Put policy in one place, ranked by mode rather than banned (this is where PR #1 belongs). Then grow Festival's stems, risers, loops and FX between smooth blends, with variety. Retire the remaining two-player code as the engine proves out.
4. **NPU stems on the F6.** Time SCNet on the Hexagon V73 against CPU on the same audio. Turn it on only if it's faster, sounds the same and doesn't throttle, so stem moves are ready on more pairs.

### NPU on the POCO F6

The F6's Snapdragon 8s Gen 3 (SM8635) has a Hexagon V73 NPU, and stem separation is where it can pay off. Stems are the heaviest model by far, and they gate Festival's best moves. Beats and vocals already run fast enough on CPU.

| Model | Job | CPU cost (last measured) | NPU verdict |
| --- | --- | --- | --- |
| SCNet int8 | Stems (drums, bass, vocals, other) | 27 to 36 s per deck, measured before vc136 changed stem routing | **First target.** Faster stems mean stem moves are ready on more pairs, earlier |
| Nirovi int8 | Beats and downbeats | About 1 s per 30 s chunk | Skip for now. Earlier QNN exports, both Orchard's and ours, fell to about 32% downbeat F1 |
| Syvenu | Vocal activity | Fast enough | Skip |
| Future taste or structure model | Ranking and phrasing | Not built | Only if phase 2 shows judgment gaps a model could fix |

How the pilot runs:

1. Re-measure SCNet on CPU on the F6 with vc141, because vc136 changed its routing.
2. Export SCNet to a QNN context for V73 and run it through the existing add-on bridge (`npu-addon/v73`).
3. Compare on the same audio windows: time per window, output difference against CPU, cold compile time, and temperature over a 10-minute set.
4. Switch it on only if all four pass, and keep CPU as the automatic fallback.

### How we measure progress

Progress means a before-and-after pack of the same pairs, captured on the phone, that the owner prefers. Two numbers sit next to it: route health, and the number of stutters and dropouts.

| Measure | How | Who decides |
| --- | --- | --- |
| Sound | Blind A/B of the same pairs, from phone captures (`mix_capture.wav` in flag reports) | The owner, by ear |
| Route health | Per transition: upgrade, floor, later floor, gapless or ExoPlayer, from engine telemetry | The count, which must be no worse than the last build |
| Safety | Stutters, gaps, crashes and focus losses in a listening session | Zero on the reference pairs |
| Apple parity (phase 2 on) | The same pairs played through Apple AutoMix and BitChord | The owner, by ear |

What we stop doing:

- Shipping more than one concern per build, or mixing a taste change into a reliability fix.
- Reporting test counts, harnesses or benchmarks as progress.
- Turning a remark about one mode, pair or moment into a global ban. A bad execution gets fixed, not banned.
- Planning from stale docs. Source and phone captures are the truth, and this doc replaces the older plans for direction.

### Open questions for the owner

- [ ] Which docs, branches or PRs don't match reality? I'll treat those as void and work from source.
- [ ] Is the 17-pair P7 set the right reference set, or should it be 10 to 12 of your own favourite transitions?
- [ ] Can you record Apple AutoMix on an iPhone for the same pairs? Phase 2 needs a like-for-like comparison.
- [ ] Should the F6 be the reference phone for listening, with the M6 for automated runs?
- [ ] Is 95% the right bar for "plays as planned" at Gate 1?
- [x] Did you ask for brake and spinback to be banned everywhere, or should they come back in Festival?
- [ ] How should cloud sessions reach the build arena and the phones: Remote Control on the research box, or T3Code?

---

## Appendix B: bug audit of vc141 (exported 2026-12-15)

Living copy: <https://claude.ai/artifact/MiGwXe8P9HmtUAjP54whFs> (owner's Claude Docs).

### Summary

The audit of `ae3` at vc141 (`4ebffab`) found 11 bugs. Four of them change what plays, so fix those first:

- **A song is dropped from the engine for the rest of the session** whenever its tape isn't ready at a transition, even if the cause was only a slow download.
- **Planner inputs changed silently in vc136.** Lyric phrase starts lost a guard, and loudness is now measured at a sample rate that depends on track length.
- **The P0 cold-launch bug** is fixed on a branch, but the fix hasn't been tested on a phone.

Each finding below was checked by reading the source. None has been reproduced on a phone yet.

### Findings

| # | Severity | What goes wrong | Where | Fix direction |
| --- | --- | --- | --- | --- |
| 1 | High | If the next song's tape isn't ready at a transition, the engine hands back to ExoPlayer and adds that song to `engineRefused`. That list is cleared only when the process dies, so one slow download keeps the song off the engine (no planned AutoMix) for the whole session. A stalled tape (`TAPE_STARVED`) does the same. Commit `1ff40b57` said a source that isn't cached yet should be re-checked, not remembered | `EnginePlayer.kt:787`, `:452`, `:481`; `PlaybackService.kt:879` | Remember only permanent refusals (can't be taped). Retry transient ones at the next boundary |
| 2 | High | P0: after a fresh launch, AutoMix analysis and the duration read the emptied ExoPlayer, so nothing analyses until a force-close | `fix/p0-first-run-engine-ui-duration` (`82556b8b`) | Fix exists; install it and test a cold launch on a phone |
| 3 | High | Lyric phrase starts are snapped even when no breath pocket is near them; vc136 dropped the old guard. Vocal-entry and clash checks then see shifted vocals, so plans change on pairs nobody touched | `WholeTrackPipeline.kt:1080` | Snap only when `nearestBreathPocket(span.startMs)` finds one, as before |
| 4 | High | Loudness, sub-bass and chroma are measured at 22.05 kHz for songs up to 8 minutes and 11.025 kHz for longer ones, so the values aren't comparable. The incoming deck's auto-trim can then be wrong, an audible level jump | `WholeTrackPipeline.kt:820` | Measure perception at one fixed rate for every track |
| 5 | Medium | On the ExoPlayer path, the incoming player is prepared only 4 s before it starts. A stream that takes longer to resolve enters late | `LoopArmDriver.kt:981`, `PlaybackIncomingStart.kt:27` | Prepare earlier for sources that aren't local or cached, or check readiness first |
| 6 | Medium | A flag report can attach the engine's last 29 s of audio to an older mix, labelled as that mix's capture, while its status still says unavailable | `DjmixServices.kt:476` | Attach only when the flagged mix is the one the engine just played |
| 7 | Medium | The new Syvenu worker thread runs at normal priority instead of background, so whole-track analysis during playback competes with audio and UI | `SharedSpectrogramInference.kt:40` | Set background priority at the start of the worker |
| 8 | Medium | The 2-stem fallback flips a process-wide flag. Other threads can load the large UMX model meanwhile, and the flag may never be restored | `StemSeparator.kt:253` | Pass the choice per call instead of changing global state |
| 9 | Low | Engine entry is logged and counted as `entered` when the controller is missing and nothing switched, which skews route-health counts | `PlaybackService.kt:804` | Return false with a reason |
| 10 | Low | The engine's in-app ducking never runs: without `setWillPauseWhenDucked(true)`, Android ducks by itself and never sends the event | `EngineOutput.kt:44` | Restore the flag, or remove the dead branch |
| 11 | Low | CI's host native check fails: `std::construct_at` needs C++20, but CI builds with C++17. This is why CI is red on every branch | `loop_mix_renderer.cpp:1103` | Use placement `new`; the arena run below checks the Android build |

### Arena run

No results yet. The run of unit tests, lint and native checks started on DVB Folio at 07:32 UTC on Dec 15, but the T3 Code connector has been down since about 08:05 UTC, so its output can't be read. It's the T3 thread titled "Audit run: tests, lint, native checks on vc141 (read-only, retry)".

### Scope

The audit read the 60 commits from vc135 to vc141, where most new risk sits (about 7,000 lines of app and native code in two days). It also read the engine's entry, hand-back and focus paths in full.

- **Covered:** the engine player, entry and output; tape and stem preparation; whole-track analysis and perception; the legacy two-player arm path; flag reports.
- **Not covered line by line:** the rest of `PlaybackService` (11,916 lines), UI, Wear, TV, web and lyrics.
- **Not yet done:** a phone run. Findings 1, 2 and 5 should be reproduced on the M6 or F6 once a box can reach a phone.
