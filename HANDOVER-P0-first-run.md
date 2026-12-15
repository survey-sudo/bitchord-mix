# P0 handover: vc141 "AutoMix errors on first run, works after force-close" (2026-12-15)

Owner report 05:21 WIB 2026-12-15: installed Dev 1.10.1-mix+46 / vc141 errors on the first AutoMix run and
only works after the app is force-closed. P0, ahead of P7.

## Verified state (2026-12-14 23:56 UTC)
- origin/ae3 = 4ebffab5 (vc141). P7 candidate is pushed: origin/p7-vc141 = e5517049, and the local worktree
  /home/boxes/.t3/worktrees/bitchord-mix/stems-ready is clean and level with it. Nothing about P7 is local-only.
- P7 vc141 baseline renders (17 pairs): arena /tmp/p7-v141-1417 (arena /tmp, not durable). Blind pack on the
  research host: /home/boxes/handoff/p7-vc141-pack.
- M6 unreachable at 23:57 UTC: PC adb bridge (tcp:127.0.0.1:15437) lists no devices; the phone answers on
  Tailscale (100.69.168.2), but its old wireless-debug ports are closed.
- Existing vc141 phone evidence (soak, resume-stems-141) was all driven by devctl on a warm process. It is NOT
  first-run proof.

## Repro still needed (on the phone, no devctl prewarm)
force-stop, then launch from the launcher, start a song with AutoMix on, and capture
`logcat -b all` from process start, BitChordEngine and BitChordTrackAnalyzer lines, plus the error the owner
sees. Then force-stop, relaunch, play again, and diff the two runs.

## Evidence pulled 2026-12-15 00:00 UTC (M6 back on the bridge, serial adb-usxcqweyugtc9ljr-ItFcew._adb-tls-connect._tcp)
Copies: /home/boxes/handoff/p0-first-run/ on the research host (exit-info.txt, tel-v3.jsonl, prefs.txt,
logcat-all.txt, device-state.txt).
- `dumpsys activity exit-info com.dev.bitchord`: the newest BitChord process on the M6 is pid 7764 (the
  vc141 soak), force-stopped by the harness at 2026-12-14 20:47:57 WIB. No BitChord process has started on
  the M6 since then (pidof is empty, and there is no later exit record).
- v3 telemetry, last_played and tapes were last written 20:47:57 WIB Dec 14. Nothing came from a 05:xx session.
- The only owner-time trace is `removetask ... com.dev.bitchord` at 05:24:56 WIB, which removed a recents card
  with no process behind it.
- Conclusion (evidence): the owner's failing "first run" did not run on the M6. The other candidate is the F6,
  which is off-limits and has been offline on Tailscale for 4 days. vc141's M6 history shows no first-run
  failure.
- The M6 is now locked (keyguard showing, dozing), and no PIN is available, so an adb-started play would be
  focus-denied. A fresh-launch repro on the M6 needs the owner to unlock it with BitChord on screen.

## Hypotheses (not evidence)
- H1: the first launch after a vc141 update (on the owner's device) runs one-time work: re-analysis of
  analysis-cache rows written before the faithful restore (6c4ac7a6), model verification, or tape-cache
  rebuilds. The first AutoMix attempt fails or stalls during it. After a force-close that work is done.
- H2: a per-process latch that only process death clears, triggered by first-play tape failures:
  PlaybackService.engineRefused (never cleared) and the engine breaker (3 failures in 10 min).
- Next: find out which device and what "errors" looked like (a screenshot or a Flag report from the failing
  run). For an M6 repro: owner unlocks it, then force-stop, launch from the launcher, tap a song, capture.

## Owner symptom (00:05 UTC Dec 15; owner played on their own phone, the M6 is fully ours)
1. After a fresh launch, the song you play shows a 0:00 duration bar, and no analysis ever starts. Skipping
   to another song shows its duration; going back to the first song still shows 0:00.
2. Even once durations show, no AutoMix analysis happens at all until a force-close and relaunch.
- An M6 repro is delegated to opencode meta/muse-ember-1.1. Evidence goes to
  /home/boxes/handoff/p0-first-run/repro (runs A/A2 cold, run B force-close control).
- Source suspects, unverified:
  a. TrackAnalyzer.request gives up when the models are not ready: resubmitWhenModelsReady waits 30 s
     (MODEL_RESUBMIT_TIMEOUT_MS) for the next availability generation, then drops the request. Nothing
     re-asks, so analysis can be lost for the rest of the process.
  b. EnginePlayer duration = Entry.frames if > 0, else mediaMetadata.durationMs, else TIME_UNSET (0:00).
     TapeStore publishes a progressive tape with frames = max(expected, written). If there is no container
     or hint duration, that is about 0.5 s until the decode completes. A decode that never completes keeps
     the item at 0:00.

## Fix candidate (2026-12-15 ~01:30 UTC) - NOT phone-verified
- Branch origin/fix/p0-first-run-engine-ui-duration: 0718c475 + 82556b8b, on vc141 4ebffab5. P7 is untouched
  (origin/p7-vc141 e5517049).
- Cause, confirmed in source: when the engine takes a boundary, PlaybackService.enterEngine empties the
  ExoPlayer (stop + clearMediaItems). PrepAnalysisCoordinator.publishAnalysisState, the MixStatusDescriber
  AutoMix status, and the tick's requestAnalysisAround still read that ExoPlayer, so they published and
  requested nothing for the whole engine session. A relaunch restores on ExoPlayer and the engine never
  enters, which is why a force-close "fixed" it. In the M6 cold local run no BitChordEngine entry was logged
  and analysis started within 3 s.
- Fix:
  - CrossfadeController.enginePlayer is set by the service to the live engine. The status, analysis and
    tick-request readers use it while it plays.
  - EnginePlayer duration is max(tape so far, metadata, analysed duration), so an online item no longer
    sits at 0:00 while its tape decodes. State is invalidated when analysis lands.
- Arena: :app:compileDevDebugKotlin plus the MixStatusDescriber*, EnginePlayer* and EngineEntry* tests pass.
  No new regression test was added.
- APK: devDebug vc141 label, sha256 97321e68bde5d62a0c3620449e2fdded186952f9862e823947357ff2159d28fe.
  - Arena copy: ~/handoff/p0-first-run-82556b8b/BitChord-p0fix-82556b8b-dev-debug.apk (+ SHA256SUMS).
  - Research host copy: /home/boxes/handoff/p0-first-run/apk/app.apk.
- M6 install over Tailscale failed with a transport error. The M6 is back on the PC bridge as serial
  usxcqweyugtc9ljr. The install was not retried because no install authorization was given.
- Owner action: authorize (or do) the install, then from a fresh launch tap an ONLINE song. Expect a real
  duration and the AutoMix analysis line with no force-close. Check logcat for "BitChordEngine: entry entered".
