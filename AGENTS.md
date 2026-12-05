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
- Festival means competent club-level DJing or better. Passive fades, routine Subtle
  moves, lazy echo-outs and emergency handovers do not count as Festival results.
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
- Heavy Android work — release builds, full test suites, native/CMake builds and
  signing — runs on the boxes.dev build arena: project `bitchord-mix` (Template
  box and devboxes, currently 8 vCPU / 16 GB). This machine remains the
  research/analysis workspace (specs, evidence, Anytype, reviews); run only light
  Gradle checks here when the arena is unavailable. One branch owner at a time:
  land work on `origin/ae3` and let the arena fetch it rather than copying build
  outputs between machines.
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

Run from the repository root; verify task names in `build.gradle.kts` before use.

- Debug build: `./gradlew :app:assembleDevDebug`
- Release build: `./gradlew :app:assembleProdRelease -Pbitchord.bundleWear=false`
- Unit tests: `./gradlew testDevDebugUnitTest`
- One test: `./gradlew testDevDebugUnitTest --tests "<class or method>"`
- AutoMix render/audition: `tools/audition/audition_render.py`
- Transition scorecard: `tools/automix_scorecard.py`
- Telemetry analysis: `tools/analyze_telemetry*.py`; host perf: `tools/perf/collect_perf.py`

## Model preference

- Never delegate to Gemini 4 Hydrogen. Use the free `opencode/hy4-flash-free` model
  at its highest available variant (`high`) unless the owner specifies otherwise.
  Look up supported IDs/variants before changing models; never silently fall back
  to Hydrogen.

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
