# BitChord Mix vc102 — Orchestrator Contract & Anti-Drift Rules

## Context Baseline
- Repo: `/home/boxes/bitchord-mix` (branch `mix/1`, starting from HEAD `c0b9d7f7fab7bf37d011753f6c2cdb1bfe2f4726`).
- Gate A Findings (FINAL — DO NOT RE-INVESTIGATE):
  - `StructureV2` survives R8 (inlined/merged into `RegexKt.analyze`). Do NOT touch `proguard-rules.pro`.
  - `StemSeparator` 48k→44.1k→48k resampler has 0-frame peak lag. Do NOT rewrite `resampler.cpp`.
  - On POCO F6 (API 36), NNAPI+FP16 makes `nirovi_int8.ort` 2.60x SLOWER (97.7ms vs 37.6ms) with ±0.235 logit drift, and runs 0 nodes for `syvenu.ort`.

## Hard Engineering Rules (Violation = Reject PR)
1. **Strict PR Isolation:** Execute PR-1 through PR-7 strictly in sequence. ONE commit per PR. Never bundle DSP, transport, and planner changes in the same commit.
2. **Zero Open-Ended Invention:** Implement ONLY the exact formulas, thresholds, and state transitions specified in `01_VC102_BUGFIX_WORK_ORDERS.md` and `02_VC102_MUSICAL_ENGINE_SPEC.md`. Do NOT invent new recipes, new FX types, or ad-hoc bonus constants.
3. **No Synthetic-Only Victory Claims:** Unit tests prove logic invariants; they do NOT prove audible quality. No PR is marked DONE until its exact verification command(s) pass AND `03_VC102_ACCEPTANCE_HARNESS.md` passes at PR-7.
4. **Preserve App Data:** Never uninstall the app or clear device caches. Replacement APK install only (and only AFTER PR-7 passes all automated gates).
5. **Single Source of Truth:** Maintain one file `/home/boxes/handoff/vc102-spec/CURRENT_TRUTH.md` containing ONLY a 7-row status table (`PR-1..PR-7`, commit SHA, exact command run, raw numeric metrics). Ignore all pre-vc101 restart briefs and old ADRs.

## Forbidden Actions
- Do NOT re-enable `BRAKE`, `TAPE_STOP`, or `SPINBACK` (`ForbiddenFxGuard` stays intact).
- Do NOT re-add `LOOP_ROLL` / `ROLL` (1/16th beat stutter) or synthetic white-noise risers to default transitions.
- Do NOT re-enable NNAPI unless an on-device benchmark proves `nnapi_ms < 0.75 * cpu_ms` AND `max_abs_diff < 0.02`.
