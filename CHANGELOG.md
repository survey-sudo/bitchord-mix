# Changelog

One short section per build (Part B11.3). Install with `adb install -r`
only — never uninstall, never clear data. versionCode only goes up.

## 1.11.1-mix+74 (vc169 / AE 4)

- **No-mix outcome removed.** While either track's analysis is still running, the AutoMix line stays
  "Analysing… / Preparing mix" and the engine re-plans when analysis lands instead of announcing or
  committing "No mix · straight into the next". When no beat-matched plan fits (weak grid, late
  analysis, thermal deferral, too-late exit) the engine plays a real equal-power crossfade at A's
  content end; gridless pairs get an S5 Simple fade crossfade plan (21/21 LOW_GRID_CONFIDENCE holdout
  pairs moved from refused to crossfade, with all 423 regression and 111 planned holdout pairs
  unchanged). True gapless is kept only for album order, repeat-one, no room, or missing tape.
- **Release guardrail.** CI refuses to build or publish a release whose versionCode/mix+N is not ahead
  of `releases/latest`, and caches Robolectric's SDK 34 runtime jar offline with retries.

## 1.11.1-mix+73 (vc168 / AE 4)

A major Android AutoMix engine, planner, analysis, and output architecture update (carrying forward
all `vc167` cover-stability fixes).

- **Cleaner dual-bass isolation and landing stability.** Craft transitions isolate conflicting low end
  cleanly across the blend, guard against sparse breath-pocket landings that previously created audible
  volume holes, and expose stem hooks (drums-only key-clash teases and vocal unmasking) plus per-DJ-level
  session pacing.
- **Single authoritative playback and retired legacy mixer.** Queue edits, seeks, focus/noisy events,
  screen snapshots, and heard-mix receipts now follow one engine timeline with the legacy fallback
  mixer retired on Android, backed by seeded deterministic transport replay tests.
- **Faster, lighter Android analysis and cache integrity.** Whole-track analysis streams at 22.05 kHz
  (dropping the duplicate 11 kHz copy), enforces bounded head/tail analysis on tracks over 10 minutes,
  produces clean typed verdicts on gridless/rubato tracks, tracks versioned craft features in `djmix.db`,
  and adds a CPU-vs-XNNPACK accelerator certifier plus automatic ERB unmasker fallback when stem
  separation quality degrades.
- **Output and speaker tuning.** Phone-speaker routes apply a 240 Hz bass swap and 160 Hz high-pass
  trim, while Bluetooth and direct routes use route-aware AudioTrack buffering with a preallocated
  direct `ByteBuffer` writer and ADPF performance hints on API 31+.

## 1.11.1-mix+72 (vc167 / AE 4)

- **Now Playing artwork:** Keep the incoming cover, animated Canvas, and backdrop in place when one AutoMix ends and the next prepares. This prevents the outgoing cover from flashing back during consecutive transitions.
- AutoMix audio, blend selection, and analysis are unchanged.

## 1.11.1-mix+71 (vc166 / AE 4)

Songs are split into their real parts by a bundled section model, transitions line up with those parts,
and green signed builds publish themselves to GitHub Releases for in-app updates.

- **Bundled section model (`sections_int8.ort`, 3.3 MB, offline CPU).** Runs once per full song on
  beat-half mel features (`section_features.cpp`) matching the Harmonix Set training front end, then
  feeds that one map into both structure analyzers so they no longer disagree.
- **Steadier downbeat counting.** The bar tracker now steps over missed beats instead of drifting off
  beat one for the rest of a phrase (75% vs 68% on well-tracked held-out songs).
- **Section-to-section blend placement and scoring.** The planner now tries blends that leave at the
  end of A's section and hand over at the start of B's, scores boundaries by model confidence, and
  penalizes cutting mid-chorus. Across all 423 test pairs, handovers within 0.6 s of A's section end
  rose from 12.1% to 36.2%, B's section start from 11.1% to 48.0%, both together from 1.4% to 26.0%,
  and mid-chorus cuts dropped from 124 to 71.
- **Automatic in-app updates.** `android-ci.yml` now publishes every green, signed, audited VC bump to
  GitHub Releases (`tools/release/publish-release.sh`) with idempotency and monotonic `versionCode`
  guards, `release.yml` attaches the CI synthetic MixQ report when no devbox HTML report is committed,
  and the app re-checks on foreground return (3 h success / 10 min error cooldown).
- **Audit fixture fix.** `tools/test_audit_apk.py` now checks all three bundled `.ort` model hashes.

## 1.11.1-mix+70 (vc165 / AE 4)

Songs far apart in tempo are blended instead of cut.

- **A 16-bar blend for wide tempo gaps.** Both songs change speed together in a straight line. One
  crossover slides down the spectrum, so the next song comes in from the highs and the two never play the
  same range at once. Its new section lands as the old song leaves, and it eases to its own speed over the
  last four bars. Before, these pairs got a drop, riser or echo cut.
- **A soft handover when no shared beat exists.** Past that range, or when a song keeps no steady beat,
  the same crossover takes 4 to 6 seconds with each song at its own speed. From mix energy 67 up, the
  dramatic moves still compete for these pairs.
- **One beat line per song.** These blends follow a line through the whole song, so a beat detector that
  slips in a quiet passage cannot pull two songs apart. On the test pairs most now lock within 10 ms.
- **No dip when the next song joins.** The engine lowered the mix by 3 dB whenever two songs overlapped,
  also when a crossover already kept them apart.
- **Better landings.** A hands over before it has faded away, and B does not land just before its own gap.
- On the 423 test pairs, all 197 with a wide tempo gap now get one of the two blends. The other 226 keep
  the moves they had.

## 1.11.1-mix+69 (vc164 / AE 4)

Playback no longer breaks when the queue, the position or the sleep timer changes around a mix.

- **No more crash from a queue edit during the plain fade.** "Play next", a queue edit or the sleep
  timer could clear the next song while the safety-net fade was already playing it, and the app closed.
  The engine now refuses to take a song away while it is sounding.
- **The player shows the song you hear.** An edit that arrives when the next song is already coming in
  lands on that song and then follows the new queue. Before, the old name and cover could stay up, or
  the position could freeze.
- **Seeks and skips are clean.** Every one had a faint tick, and two quick ones in a row cut hard.
- **An album played in order is never faded.** The planner already left those songs alone, but the
  safety-net fade did not. They now join as recorded.
- **Beats stay together for the whole blend.** Tempos were read in coarse steps (130.00 became 130.43),
  so two matched songs slid apart bar by bar. Tempo and beat positions now come from a line through many
  beats. On the test pairs the typical slide during a blend went from 33 ms to 3 ms, and blends that
  slide more than 40 ms from 75 of 171 to 8 of 175. Songs already analyzed are corrected when they are
  read; nothing is analyzed again.
- **Steadier loudness in mixes.** The melody hands over in the last beat before B's arrival instead of
  leaving a gap, and a mix that is still outside the loudness limits after its first correction is
  measured and corrected up to twice more. On the 420 test pairs, misses went from 43 to 10.
- **New tests** run the real player on the real engine with a listener who skips, seeks and edits the
  queue at random, and check every sample that reaches the speaker.

## 1.11.1-mix+68 (vc163 / AE 4)

Screen only: the mixes themselves are unchanged from vc162.

- **The old cover no longer flashes at the end of a mix.** The cover dissolve ended the moment B
  took over, but the player screen hears about B a little later (about 0.2 s). In between it dropped
  the finished dissolve and drew its own track, still A: cover and backdrop jumped back to A, then to
  B again. The finished dissolve now stays up until the screen itself shows B (1.5 s at most). A mix
  that cuts straight to B is treated the same way. "Mixing" and the glow end when they did before.

## 1.11.1-mix+67 (vc162 / AE 4)

Long blends land on B's arrival, and planned mixes stop being swapped for the plain one.

- **Long beat-matched blends finish on B's arrival.** With a loud A the planner would not start B
  before its groove, so the arrival was spent underneath A. An extra search pass for
  `PHRASE_BLEND` now counts back from the arrival: B's quiet intro runs under A and B takes over
  as it opens up. It applies only while A stays up until the takeover. Every older candidate is
  still there with its old score, and a clear lift in B at the takeover earns a small bonus.
- **Looping decks no longer lose their mix.** When A was looping, the planner named an analyzed
  beat up to 40 ms away as the takeover, the build accepted 15 ms, and the app played the plain
  floor blend instead. The event is now where a looping deck really lands, and the loop's end and
  start count as the same beat.
- **Echo and freeze mixes that could not be built now build.** Two moments a rounding error apart
  counted as one repeated moment, once in a filter curve and once in B's timeline, and the app
  played the plain floor blend instead. They are now merged.
- **Two tests follow the first change.** They required B to *start* after its quiet intro; they now
  require B to *take over* after it.

## 1.11.1-mix+66 (vc161 / AE 4)

Screen only: the mixes themselves are unchanged from vc160.

- **The screen reads the engine's live mix, not a message.** A seek kept the planned mix but
  threw away the engine's update of its moments, so the countdown, glow, cover dissolve and the
  switch to B all ran on the moments from before the first seek (the countdown ticked down
  whatever the position; B played about 36 s before the screen showed it). The native engine now
  keeps the current mix as state (armed / committed / running / safety net, start, B first heard,
  takeover, A gone, handover) that the player reads every 20 ms.
- **One AutoMix screen state.** `AutomixScreen` derives countdown, mixing, landed and done from
  that state and the heard frame; the "Mix in" text, the glow, the cover dissolve, the seek-bar
  marker and the title change all read it and nothing else. A scrub that cancelled the cover feed
  re-arms it on the next tick; a stale ExoPlayer mix view no longer feeds the chip.
- **Fewer collisions with upstream.** The countdown chip and status line moved out of upstream's
  `PlayerControls.kt` into the fork's `AutomixPlayerViews.kt`; hook points are listed in
  `docs/AUTOMIX_UI_HOOKS.md`.

## 1.11.1-mix+65 (vc160 / AE 4)

One base: vc158 and Gemini's vc159 merged, upstream BitChord v1.11.1 merged in,
and one transition timeline for the mix.

- **Upstream v1.11.1.** Merged from `kushagrasinghx/BitChord` (merge base
  recorded as v1.10.1): Karaoke (vocal removal; AutoMix yields to it while it
  is on), car/Android Auto queue fixes, the web Last.fm sign-in, the new queue
  sections, InnerTubeX 0.14 (Kotlin 2.4.21). The updater still reads this
  fork's releases; the fork's AutoMix engine, landing rules and signing stay.
- **One transition timeline.** The native engine reads the moments of the mix
  off the armed script itself: B's first sound, the takeover (B at least as
  present as A), A gone, and the handover. The player names B and shows B's
  cover and B's own position from the takeover, not from the end of A's
  extended tail; the "Mixing" chip, the beat glow, the cover dissolve and the
  "Mix in" countdown all read that same timeline. A loop or freeze on A no
  longer runs the seek bar backwards. This replaces vc159's handover-window
  arithmetic for the visuals. The safety-net crossfade stays as the floor.

## 1.10.1-mix+64 (vc159 / AE 4)

Fixes the three defects surfaced in the vc158 `SUPERSTAR` -> `Woo` flag bundle
(PRs #3, #4, #5).

- **Cover dissolve and glow on the real handover clock (PR #3).** The player
  now tracks the engine's actual `handoverMixSec` / `firstAudibleInMixSec`
  window instead of `overlapDurationMs`, so the cover dissolves through the
  transition instead of being suppressed when `release - strike < 0.8 s`.
- **Accurate post-handover native probe (PR #4).** `renderAcousticProbe`
  temporarily suspends deck 1's live handover `fadeOutAt` while measuring
  recovery and the first solo bar, eliminating the bogus post-handover
  `ENERGY_HOLE` / `NATIVE_PCM FAILED` verdict and `+3.0 dB` tail boost.
- **One-bar runway for unmatched native `RISER_BUILD_DROP` (PR #5).** Mirrors
  commit `987ff5b` for `DROP_SWAP` so wide-tempo `F1` transitions give B a
  full incoming bar to enter and open its low-pass instead of jumping in over
  a single beat (`0.334 s` at `180 BPM`).

## 1.10.1-mix+63 (vc158 / AE 4)

AE 4 is the continuous engine (one player for every AutoMix, since vc140) with
the vc150 to vc157 work merged into one line.

- **No more "A to its end, then B".** Every pair gets a safety-net crossfade
  over A's last four bars the moment B is loaded. A planned mix always replaces
  it; it only sounds when the planned mix failed to arm. Each miss now says why
  in the flag report (ENGINE_ATTEMPT_MISSED why=..., FALLBACK_* events).
- **The player shows the real mix.** "Mixing", the beat glow and the cover
  dissolve follow what the engine actually plays, B's cover is prepared in
  time, and the dissolve ticks at fade rate.
- **One planner.** The two vc156 forks are merged: B cues anchored on B's own
  phrase downbeats, one measured blend credit (needs B landing on its grid),
  one variety policy, one key-clash curve (drums-only lead with stems; A's
  harmony leaves within a beat when dry). The strict two-vocal clash check
  stays. B's opening window holds under soft admission.
- **vc150 to vc155 playback fixes** (cold launch, seek bar window, streamed
  lengths, unmatched-tempo arrivals, stability) and the vc157 AutoMix screens.
- Not in this build, for their own auditions: the straight-blend loudness
  hold, the unmatched muffle one-beat landing, C2 dub echo, P6b, P7, R9, and
  the Festival hard echo-out refusal (PR #1). Upstream BitChord 1.11.1 is a
  separate sync.

## 1.10-djmix53 (vc95 / AE 3.0.0)

The AE3 baseline: automix rebuilt around one decision-maker, an honest
countdown, and measurable quality gates.

- **One brain.** Every transition is planned once by the preparer and
  frozen; the controller only executes it. No more watchdog rescue
  starting "right now".
- **Honest countdown.** Seconds are shown only when the mix is READY;
  the next-track → READY budget is ≤ 15 s cold, ≤ 3 s warm.
- **Faster analysis.** Nirovi (beats) + Syvenu (vocals) run on CPU in
  ≤ 1.5 s per track; stems separate only what the recipe needs.
- **Better placement & effects.** Exits leave vocal lines, entries start
  at the intro, and all 10 effects (loop, roll, sweep, flanger, phaser,
  riser, brake, spinback, echo, gate) are tuned per recipe — 26 recipes.
- **NPU route.** CPU by default; the Hexagon V73 add-on
  (`com.music.bitchord.loopfix.npu.v73`) is the path to `ep=QNN` once
  its payload is staged.
- **Quality gates.** Every release must pass native probes (deterministic
  FP, ASan/UBSan), synthetic `mixq` renders, the fork-hooks check, the
  `@AudioThread` alloc lint, and this APK audit.

### Phone verification — [PENDING VERIFICATION] until M11

The Part A §10 table below is filled from real telemetry on the owner's
phone during the release run. Until then, every row is a placeholder.

| Metric | Target | Result |
|---|---|---|
| Transitions with an audible overlap | 100% | [PENDING VERIFICATION] |
| `mix.countdown.broken` | 0 | [PENDING VERIFICATION] |
| Next-known → READY p50 / p95 | ≤ 6 s / ≤ 15 s | [PENDING VERIFICATION] |
| Analysis ms per track (CPU / NPU) | ≤ 1.5 s / < CPU | [PENDING VERIFICATION] |
| Stem ms per needed window | ≤ 8 s | [PENDING VERIFICATION] |
| Path = preparer-frozen | 100% | [PENDING VERIFICATION] |
| Exit mid-vocal (Syvenu > 0.5 at exit ± 1 beat) | 0 | [PENDING VERIFICATION] |
| `mix.moved` / last-resort count | report both | [PENDING VERIFICATION] |
| Festival distinct recipes / FX types over 12 | ≥ 7 / ≥ 7 | [PENDING VERIFICATION] |
