# BitChord Mix — agent instructions

Concise, authoritative project instructions. The code is the authority on current
implementation; the owner's latest request is the authority on desired behaviour.
History is reference only: `docs/reference/` on demand, `archive/` non-binding.

## Product objective

- BitChord is a consumer Android music app. AutoMix quality is judged primarily by
  the audible listening experience on real songs.
- Recover and surpass vc94's musical quality while keeping newer improvements that
  demonstrably help. vc94 is the owner's listening reference, not a code-restoration
  target.
- Festival is the best mode the app offers: competent, creative club-level DJing or
  better, not the most gimmicky. Smooth beat-matched blends belong in it between
  earned peak moves; plain volume fades, hard echo-outs and emergency handovers do
  not count as Festival results. No single trick (e.g. Loop Roll Drop Slam) may
  dominate; variety and musical fit decide.
- Smoothness, stable playback and audio fidelity are prerequisites, not the goal.
  The goal is musical judgment: phrasing, cue selection, sustained blends, creative
  layering, buildup, payoff, stems and tasteful FX. Early exits are acceptable when
  musically justified and rewarding.
- Owner complaints are evidence to understand in context, not blanket vetoes.
- NPU acceleration must deliver measurable benefit; infrastructure or a UI label is
  not a result. QNN execution is currently disabled in source.
- Real-song audio and device behaviour outrank synthetic-only results. Generating
  audio or passing acoustic measurements does not establish musical preference:
  distinguish measured technical improvements, perceptual improvements and the
  owner's listening acceptance.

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
  fetch/push remote is `origin`; default development branch is `ae3`.
  `bitchord-unified` is a former name; do not recreate it or push to the archived
  `bitchord-mix-legacy`.
- All Android building happens on `dvb` — the boxes.dev build arena, project
  `bitchord-mix` (Template box / devbox, 8 vCPU / 16 GB) — never on this research
  machine, never on the PC checkout, and never via a local delegate/subagent
  shell (delegates share this filesystem). That covers every Gradle task
  (`assembleDevDebug`, `assembleProdRelease`, `testDevDebugUnitTest`, `jvmTest`,
  single tests), native/CMake/ninja, lint, signing, and anything that writes
  `build/` or populates `~/.gradle` / `android-sdk`. This machine is
  research/analysis only (specs, evidence, Anytype, reviews, host Python
  tools); if the arena is unavailable, stop and report — do not fall back to a
  local Gradle run. One branch owner at a time: land work on `origin/ae3` and
  let the arena fetch it; do not copy build outputs between machines except the
  final audited APK for install/retention.
- The PC checkout is a reference/sync mirror only; do not create Android build
  outputs or development worktrees outside the build arena. Repository
  housekeeping does not authorize a build or installation.
- Preserve dirty files, worktrees, historical evidence, signing material and device
  data. Never use a forced push, destructive reset, uninstall or data clear during
  repository synchronization.
- Retain one APK per version for the last three versions locally; delete obsolete
  compiled APKs. The original vc94 reference APK and explicitly designated
  behavioural baselines are exempt from this retention/cleanup rule. Do not
  bulk-upload historical APKs or source bundles without an explicit request.

## Commands

Android/Gradle commands run on `dvb` (arena) only, from the repository root
there; verify task names in `build.gradle.kts` before use. Do not run them
here. Host-only tools (Python render/scorecard/telemetry) may run on this
machine.

- Debug build (on `dvb`): `./gradlew :app:assembleDevDebug`
- Release build (on `dvb`): `./gradlew :app:assembleProdRelease -Pbitchord.bundleWear=false`
- Unit tests (on `dvb`): `./gradlew testDevDebugUnitTest`
- One test (on `dvb`): `./gradlew testDevDebugUnitTest --tests "<class or method>"`
- AutoMix render/audition: `tools/audition/audition_render.py`
- Transition scorecard: `tools/automix_scorecard.py`
- Telemetry analysis: `tools/analyze_telemetry*.py`; host perf: `tools/perf/collect_perf.py`

## Model preference

- Subagents and delegates should run on cheaper models than the lead. Owner-vouched
  choices: Claude Sonnet 5.5 at `high`/`xhigh`, `opencode/agentrouter/gpt-6.2-sol`,
  and Antigravity Gemini 4 Hydrogen (`xhigh`). Look up supported IDs/variants with
  the orchestrator before use.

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
