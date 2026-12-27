# BitChord Mix — agent instructions

Concise, authoritative project instructions. The code is the authority on current
implementation; the owner's latest request is the authority on desired behaviour.
History is reference only: `docs/reference/` on demand, `archive/` non-binding.

## Product objective

- BitChord is a consumer Android music app. AutoMix quality is judged primarily by
  the audible listening experience on real songs.
- The bar is Apple Music AutoMix-level greatness, and it is achievable on Android.
  The gap is BitChord's tangled decision/orchestration layer, not the phone, the
  models or the lack of an NPU: owner flag reports show FULL analysis at 0.95 grid
  confidence followed by a refused render. Do not answer "Apple precomputes" or
  "Apple has a Neural Engine"; make what we plan reach the speakers.
- Recover and surpass vc94's musical quality while keeping newer improvements that
  demonstrably help. vc94 is the owner's listening reference, not a code-restoration
  target. Its APK source is `ed592eb4` (package `com.music.bitchord.bench94`,
  installs beside current builds); `da8110b9` has the same versionCode but already
  contains the later AE3 engine, so never diff against it as "vc94".
- Festival is the best setting the app offers: competent, creative club-level DJing
  or better, not the most gimmicky. Smooth beat-matched blends belong in it between
  earned peak moves. A Festival result made only of plain fades, hard echo-outs or
  emergency handovers is a poor Festival result. This is a ranking and judgment
  statement about Festival, never a refusal rule for any mode. No single trick (e.g.
  Loop Roll Drop Slam) may dominate; variety and musical fit decide.
- Smoothness, stable playback and audio fidelity are prerequisites, not the goal.
  The goal is musical judgment: phrasing, cue selection, sustained blends, creative
  layering, buildup, payoff, stems and tasteful FX. Early exits are acceptable when
  musically justified and rewarding.
- NPU acceleration must deliver measurable benefit; infrastructure or a UI label is
  not a result. QNN execution is currently disabled in source. Orchard, the source of
  our bundled models, also ships CPU int8. Model or NPU work waits until planned
  mixes reliably play as planned.
- Real-song audio and device behaviour outrank synthetic-only results. Generating
  audio or passing acoustic measurements does not establish musical preference:
  distinguish measured technical improvements, perceptual improvements and the
  owner's listening acceptance. Host renders hide phone-only seams (limiter latency,
  two-player splice); the phone capture in a flag report (`mix_capture.wav`) is the
  truth.

## Tests are guardrails, not the product (standing owner direction, 2026-12-11)

The owner has said this repeatedly and is frustrated that it keeps being ignored.
- Progress means a mix that sounds better to the owner, delivered as before/after
  audio. A test count, a new harness, a passed gate or a benchmark is not progress
  and is never reported as a musical achievement.
- Keep the essential regression coverage: playback safety, no stutter or crash,
  known regressions, and the protected good mixes. Run checks proportionate to the
  change.
- Do not add or expand test suites, harnesses, gates or research phases by default.
  Add one only when a concrete failure needs it.
- Build one meaningful, bounded musical capability through the general planner and
  audition it promptly. If it does not audibly improve the mix, rethink it instead
  of accumulating tests around it.
- A per-pair patch, or a clean fade relabelled as creativity, is not a new
  capability.

## Reading owner feedback — the most violated rule here

The owner's complaints describe what they heard. Fix the mechanism that produced
that sound, in the narrowest layer that owns it. Everything else is protected.

- **Never remove, ban, disable, gate or de-rank a technique, feature or capability
  to fix a bug in how it executes.** A bad echo-out means fix the echo-out's
  execution, not ban echo-outs. Slow stems mean compute them earlier, not switch
  stems off.
- **Never widen a remark beyond its scope.** A remark about Festival, one pair, one
  moment or one effect stays there. Do not turn it into a global rule, floor, quota
  or ban.
- **Unrelated good behaviour is protected by default.** The owner has named
  instrumental bed, stem swaps, perfect blends, proper EDM risers, flangers, loop
  mix, tunnels and beat-matched tempo interpolation. If a change alters how anything
  outside the complaint is chosen or sounds, that is a regression unless the owner
  asked for it.
- If a complaint seems to require removing or restricting something, propose it with
  evidence and let the owner decide. Do not do it silently inside a fix.
- The owner may exaggerate and asks to be disproved with evidence. Challenge them
  with flag reports and same-pair audio, not with rules.
- Examples of this rule being broken (each made things worse; do not repeat):
  - "No plain fade / echo-out in Festival" became a global ban in every mode (vc126
    `ForbiddenFxGuard.modeRefusal` ignores the mode). That removed the safe musical
    option, so failures now play an emergency fade and echo instead.
  - vc94 let Festival fall back to its Tunnel and re-plan a straight native mix on
    the audio it had already prepared. AE3 lost that rescue, so failures now go
    straight to two-player recovery.
  - "Analysis/stems too slow" became an 18 s stem timeout (vc106). CPU stems could
    never meet it, so live stems were disabled entirely (vc121). Stem moves vanished.
  - "Abrupt landing" led to inserts being forced to zero before the strike (vc126
    guard). Effects now vanish right before the payoff.
  - A 15 ms strike-alignment check refused a whole Festival mix over 0.67 ms and fell
    back to Classic five times (vc128).

## Engine invariants (direction set 2026-12-07; current code violates some)

- **Upgrade ladder, not fallback ladder.** Every pair gets a prepared, beat-matched,
  phrase-aligned floor blend first. Creative moves are upgrades that replace it only
  when fully prepared in time. When an upgrade fails, the floor plays at the same
  musical moment. Classic is a fault path, used only when analysis or the audio path
  has failed. It is never a mode and never a routine result.
- **Every check states what it degrades to.** A verifier repairs within perceptual
  tolerance or downgrades to the floor. It never fails closed to Classic, and never
  retries the identical refused plan.
- **One owner per fact.** The reducer (`MixMachine`) owns deadlines and lifecycle; no
  second watchdog plane. One layer owns transition geometry. Policy is checked once,
  at planning.
- **The energy dial changes ranking weights and boldness, never legality.**
- **Schedule heavy work early.** Analysis and stems start when a track enters the
  queue window, not inside a prep deadline. Never disable a capability because a
  deadline is too short.

## Change and release discipline

- One concern per change. Never ship a musical-policy or taste change in the same
  release as an execution or lifecycle fix; otherwise nobody can tell which caused
  what.
- A release needs same-pair A/B evidence on a fixed reference set of owner pairs,
  using phone capture. The owner must prefer the new build or find it no worse, and
  route health (planned route vs Classic) must be no worse. A version bump with no
  audible purpose is not a release.
- After a fix, re-run the reference pairs. If unrelated pairs change technique, route
  or sound, treat it as a regression, not progress.
- Every commit pushed to the active integration branch (`ship-integration` / `ae3`)
  must compile on this Mac or GitHub Actions. `e4455ef8` was pushed broken.
- Tests protect crashes, timing, lifecycle and audio-safety invariants. Do not write
  tests that pin recipe choice or mirror implementation, and never present test
  counts as evidence of quality.
- Current plan of record: `/home/boxes/handoff/automix-mixer-is-the-player-spec-20261212.md`
  ("the mixer is the player", owner-approved 2026-12-12; E0 is done and owner-approved
  by ear, E1 is in phone testing behind `DevOverrides.engineAutomix` on
  `ship-integration`, P8a is superseded, and P8b stems fold into the engine after E3).
  `docs/UNTANGLE_2026-12-07.md` is superseded for execution and kept as history; check
  details against source.

## Working method

Understand the problem → investigate the cause → make one coherent change → verify
proportionately → deliver.

- Start from actual source behaviour and comparable real-song renders. Establish a
  causal difference before adding a solution.
- Prefer small experiments and existing tooling over architectural replacements.
- Do not rebuild the whole app or run unrelated suites during experimentation; use
  verification appropriate to the changed component, broader checks when warranted.
- At checkpoints, check whether the work produces evidence of improvement; if not,
  change direction rather than endlessly patching.
- Prefer the shortest experiment that can confirm or disprove a hypothesis. If
  repeated attempts fail, reconsider the approach before committing more resources;
  do not pursue benchmark convergence indefinitely.
- Use one primary agent; delegate only specific, genuinely independent work.
- Never claim musical improvement without comparative audio evidence, or phone
  playback reliability without runtime evidence.
- Before proposing a fix, look for adjacent failures yourself (flag reports,
  telemetry, same-pair captures). Do not wait for the owner to report each one;
  the owner is not the QA department.
- Prefer subtraction. When a guard, ban, fallback or duplicate layer is the cause,
  remove or rescope it rather than adding a compensating layer on top.

## Roles and delegation

The technical lead owns technical direction, causal synthesis, integration quality
and the final outcome. Premium reasoning is for consequential decisions; delegate
routine exploration, mechanical implementation, builds and packaging when useful,
but implement directly when delegation costs more than it saves. Delegate only
genuinely independent work with clear ownership; cancel obsolete assignments.

Workers: understand the purpose behind the task, inspect the relevant source,
challenge wrong premises, prefer simpler valid solutions, respect concurrent
ownership, verify proportionately, avoid recursive delegation unless authorized,
and report findings, changes, evidence and blockers concisely.

Researchers and external specifications are advisory: separate observed facts from
assumptions, request specific evidence when needed, and offer trade-offs and useful
experiments rather than invented implementation contracts. Project AGENTS.md and
the owner's latest request decide what is actually built.

## Repository and environment

- Only repository: `https://github.com/survey-sudo/bitchord-mix.git`. Fork
  fetch/push remote is `origin`; default branch (`origin/HEAD`) is `ae3`, and
  `origin/ship-integration` holds all current approved work (E1 engine off by
  default, R10 progressive tapes, reliability fixes, P4/P5/P6, and phrase-reply
  Muffle-In; the `ae3` vc132/vc133 and vc134 release commits are recorded there).
  Parked, unapproved experiments stay on their branches (`p6b-velvet-bass-crossover`,
  `p7-placement-length`, `r9-planner`, `c2-dub-echo-blend`).
  `bitchord-unified` is a former name; do not recreate it or push to the archived
  `bitchord-mix-legacy`.
- The development machine can disappear at any time. Commit and push each
  small, coherent change immediately to the assigned Git branch, including
  before long tests, pauses and handoffs. Use a separate topic branch for
  unfinished work. Verify the remote SHA with git ls-remote and report
  any failed push promptly. Never force-push. Review staged paths and diffs
  because origin is public. Keep credentials, device data, recordings,
  private research and build outputs out of Git.
- Build hosts (owner direction 2026-12-21: the goal is that nobody lags):
  - **GitHub Actions** for unit tests and APKs: push to a `test/<topic>` branch
    (never publishes a Release) and report the run URL. Signed builds also go here
    when signing material is unavailable locally. Keep signing secrets out of the
    checkout and logs.
  - **`ssh ubuntu@cursor-pc`** (Ubuntu, 4 vCPU / 15 GB; owner-approved build host)
    for surveys, strict regression, renders and debug APKs, under `~/gate/`.
    One heavy job at a time: `flock /tmp/cpc-build.lock nice -n 10 ...`, Gradle
    `--max-workers=2 -Dkotlin.daemon.autoshutdownIdleSeconds=300`. Installs there
    are limited to build toolchain packages a gate actually needs; log each in the
    progress file and tell the owner in one line. Anything else needs the owner's yes.
  - **This Mac** is shared by many sessions: light file ops, git, logs, the adb
    proxy. A build here only when cursor-pc and Actions can't do it, and then: check
    `uptime` and `memory_pressure` first, one build at a time under
    `flock /tmp/lume-build.lock nice -n 10`, `--max-workers=2`, stop if load > 4 or
    free memory < 2 GB.
  - Never recursive-grep `scratch/`, `repos/` or `~`; use
    `timeout 30 rg -l --glob '!*.wav' --glob '!*.log' <pattern> <narrow dir>`.
  - Coordinate one build per checkout at a time.
- M6 test phone: reached through the owner's PC adb bridge
  (`ADB_SERVER_SOCKET=tcp:100.66.220.22:8443`). Because Xiaomi pauses `AudioTrack`
  after ~60 s of silent music when the screen is off, run M6 phone sessions at
  volume 1 with the screen on.
- Use focused tests while iterating, then verify the affected modules together.
  Avoid parallel Gradle invocations writing to the same build directories.
- The owner's own PC checkout is a reference/sync mirror only (this is not
  cursor-pc). Repository
  housekeeping does not authorize a build or installation.
- Preserve dirty files, worktrees, historical evidence, signing material and device
  data. Never use a forced push, destructive reset, uninstall or data clear during
  repository synchronization.
- Retain one APK per version for the last three versions locally; delete obsolete
  compiled APKs. The original vc94 reference APK and explicitly designated
  behavioural baselines are exempt from this retention/cleanup rule. Do not
  bulk-upload historical APKs or source bundles without an explicit request.

## Commands

Run Android/Gradle commands from the repository root on this Mac or GitHub
Actions. Verify the task names for the selected variant before use.

- Debug build: `./gradlew :app:assembleDevDebug`
- Release build: `./gradlew :app:assembleProdRelease -Pbitchord.bundleWear=false`
- Unit tests: `./gradlew testDevDebugUnitTest`
- One test: `./gradlew testDevDebugUnitTest --tests "<class or method>"`
- AutoMix render/audition: `tools/audition/audition_render.py`
- Transition scorecard: `tools/automix_scorecard.py`
- Telemetry analysis: `tools/analyze_telemetry*.py`; host perf: `tools/perf/collect_perf.py`

## Model preference

- For read-only research and tool-call subagents use provider `muse`, model
  `muse-ember-1.1`, reasoning `max`. The lead owns analysis and integration.

- Owner's list for new subagents and delegates (2026-12-27, until changed). Never use
  Gemini models.
  - `muse/muse-ember-1.1`, also for reviews and bounded implementation work
  - DeepSeek through AgentRouter: provider `acpRegistry_dsh_agentrouter`, model
    `["agentrouter","deepseek-v4.1-flash"]`
  - Composer 2.5
  - `claudeAgent/claude-sonnet-5-5`

  Verify the ID and effort with the orchestrator before use.
- Listening: the owner's ears decide. A model may pre-screen renders only after a
  one-clip probe with known content proves sound reaches it; as of 2026-12-09 no
  delegated model has passed one. Do not run local models, Whisper, or other ASR for
  an audition. If the adapter cannot deliver audio to the model, say so.

## Documentation rules

- Retrieve context on demand. Do not ingest the knowledge base or history by default.
- Historical plans, handovers, ledgers, ADRs, transcripts and Anytype pages are
  hypotheses, not current instructions or acceptance evidence. Old "active" labels
  do not start a task.
- When a decision changes, update or retire the existing document; do not add a
  competing source of truth. Do not create masterplans, ledgers, registers, phase
  reports or handover hierarchies.
- Document only durable, non-obvious findings, reproductions and commands. Do not
  write documentation merely to show work occurred.
- `docs/reference/` (architecture notes, engine contracts, ADRs, recipes, quality
  criteria, release/sync notes, research) and Anytype are nonbinding technical
  reference. They are hypotheses to check against source; challenge or replace them
  when evidence warrants it. `archive/` holds superseded material and forensic
  evidence, excluded from default context and searches.

## Anytype

- The Anytype space "BitChord Knowledge Base" is the canonical on-demand reference
  for accumulated project knowledge; start from `BC · Knowledge index (canonical)`.
  It is not an instruction hierarchy, not automatically injected and not an automatic
  sync target. The repository and this file remain authoritative.
- On this box use `/home/boxes/anytype-ops/at.sh`; never print or copy the API key.
  If access fails, say "not synced to Anytype". Do not claim a sync that did not
  happen.
