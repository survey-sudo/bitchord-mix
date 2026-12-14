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
