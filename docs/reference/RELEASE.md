# AE3 Release Engineering

> Documentation status: historical release reference. Its vc94/vc95 versioning
> examples and old checklist do not authorize a new release. Check current
> `build.gradle.kts` and ../../AGENTS.md.
> **Superseded for current release plan (2026-12-12):** See [`/home/boxes/handoff/automix-mixer-is-the-player-spec-20261212.md`](/home/boxes/handoff/automix-mixer-is-the-player-spec-20261212.md) (§4–§5) and `../../AGENTS.md`; `build.gradle.kts` on `ship-integration` is `1.10.1-mix+39` / versionCode `134`.

Release pipeline, versioning, signing, and rollback. Spec: Part B11, checklist C3, ADR 0004.

## Versioning

- **Fork build (historical example):** `versionName = "<upstream>-djmix<N>"`, `versionCode` monotonic.
  AE3-era example: **`1.10-djmix53` / versionCode 95**. The current tree uses the later `mix+N` scheme —
  `1.10.1-mix+17` / versionCode 112 in `build.gradle.kts` — and `bumpMix` moves both together.
- **Engine:** `AE major.minor.patch` — `3.0.0` (`djmix-core` `EngineVersion.kt`); policy in
  [ENGINE_CONTRACTS.md](ENGINE_CONTRACTS.md).
- **Upstream base:** `extra["bitchordUpstreamBase"] = "v1.10.1"` in `build.gradle.kts`, maintained by
  `tools/upstream-sync/sync.sh` (see [SYNC.md](SYNC.md)); the AE3-era value was `"1.10"`.
- **`./gradlew bumpMix`** (`build.gradle.kts` task; the old `bumpDjmix` name is a deprecated alias):
  increments the `mix+N` suffix and
  `bitchordVersionCode` together, **and refuses to run when the working tree is dirty** (it edits
  `build.gradle.kts` and tells you to commit).

## Signing

Release signs with the fork key from CI secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`,
`KEY_PASSWORD` in `.github/workflows/release.yml` → `keystore.properties`). The workflow **fails
closed**: all four secrets are required before any native/synthetic/test/build gate runs, and there
is no unsigned publish path. `app/build.gradle.kts` enables **`enableV2Signing = true` and
`enableV3Signing = true`** for the release signing config (Android v2 + v3 signature schemes; v3 keeps
the key-rotation lineage so future keys still install over old builds without uninstalling).
Signing stays in CI secrets and the devbox keystore — never in git (Part B14).

## The release pipeline (`.github/workflows/release.yml`)

Triggered manually (workflow_dispatch with optional `tag`/`draft` inputs) or by pushing a tag
**`ae3-*`** (e.g. `ae3-1.10-djmix53`):

1. `tools/upstream-sync/hooks-check.sh` + `tools/check_audiothread_alloc.py`;
2. native probes with the ADR-0008 deterministic FP flags
   (`-fno-fast-math -ffp-contract=off -Wall -Wextra`): `--selftest`, `--reverb-stop-probe`,
   `--loop-domain-probe`, `--lp-bypass-probe`, `--v2-probe`, phrase-isolator test, startup probe —
   and the same probes under **ASan/UBSan**;
3. `:djmix-core:jvmTest`, `:app:assembleProdRelease`, `tools/audit-apk.sh` (identity, ORT/model assets,
   signature schemes, 16 KiB alignment, expected versionName `1.10-djmix53`);
4. release notes from conventional commits + `CHANGELOG.md`;
5. GitHub Release with assets: the APK, **`models.json`** and the quality HTML
   (`docs/quality/AE3-<build>.html` when present in the tree).

Heavy work stays on the devbox (`make ae3-quality`): real-corpus `mixq`, audition, perf, soak — results
linked from the release notes. PRs always land via `hooks-check`; the M10 gate is: hooks green in CI,
dry-run sync ≤ 5 conflicts, pipeline produced the APK, all B12 docs present.

## B15.4 thermal budget (2026-11-25)

New queue analysis and background pair analysis/decode/stem/renderer preparation share an
application-wide thermal admission gate: pause at Android `THERMAL_STATUS_SEVERE` (3, including 4+),
resume at `THERMAL_STATUS_MODERATE` (2) or cooler. Unknown/unavailable readings proceed neutrally.
An already-running mix/session is never stopped for thermal reasons; library background analysis
retains its stricter MODERATE yield policy and existing WorkManager constraints are unchanged.
Source-only implementation; tests, compilation, device/APK checks and release approval remain with
the parent verification run. Evidence:
`/home/hfzhkn/Bitchord/evidence/ae3-resume-20261125/b15-thermal-budget-implementation.md`.

## Release checklist (Part C3 — copy of record)

1. Every numbered item is either done or explicitly deferred with an ADR. Status lives in the
   archived ledger `archive/docs/AE3_LEDGER.md`; do not add new ceremony to it.
2. CI green: core tests, native gates, synthetic renders, APK audit.
3. Devbox quality: `mixq` corpus report, perf report, soak report.
4. Audition page uploaded and rated by the owner; gate met (≥ 3.5 average on Festival and Club, no
   "drop" votes on shipped-enabled recipes).
5. Version (historical example): `1.10-djmix53` / 95; engine `3.0.0`; `bitchordUpstreamBase = "1.10"`.
6. Sign, then **`adb install -r`**. Confirm with `dumpsys package` that versionCode is 95 and settings
   are preserved (DJ level, stems, NPU, learning).
7. Results: `docs/DJMIX53_RESULTS.md` (Part A §10 table, before and after; historical path — this
   document is not present in the current tree), plus a 2-minute screen
   recording of Festival transitions with internal audio.
8. Release notes in `CHANGELOG.md`; GitHub release with the APK, `models.json` and the quality HTML.
9. Report to the owner in the Part A §10 format, plus links to the audition, recording and quality report.

## Installing on the phone

- **Always `adb install -r`** (reinstall keeping data). **Never** `adb uninstall`, never `pm clear`,
  never wipe the queue. versionCode only goes up.
- `adb install -r` **cannot downgrade** (Android rejects a lower versionCode); that failure mode
  protects the owner's data — see rollback below.

## Rollback: Safe mode + kill switches, never uninstall

Android won't install a lower versionCode with `install -r`, and we never uninstall. Rollback therefore
means **fix forward over a degraded-but-working config**:

- **`DjmixFlags`** (`app/src/main/java/com/music/bitchord/playback/djmix/diagnostics/DjmixFlags.kt`)
  is the single flag surface (`FlagsSnapshot`), set by: code defaults, an optional `flags.json` in the
  models release (fetched only on Wi-Fi, SHA-verified), and Developer-settings overrides.
- **Safe mode:** `FlagsSnapshot.safeMode = true` restricts recipes to straight blends only
  (`SAFE_MODE_RECIPE_IDS = {S1, S5}`) and forces `TransitionGeometry.STRAIGHT`.
- **Kill switches** (every v2 kill switch lives here): `"stems"`, `"analysis"`, `"recipe_lab"`,
  `"npu_qnn"` (`isKilled(name)`; e.g. `isNpuKilled()` forces `ep=CPU`).
- Developer settings (tap the version in About 7 times) can also force a level or recipe and export
  diagnostics; Safe mode is visible only in Developer settings.

Rollback playbook: enable Safe mode + the implicated kill switch → verify with a soak run → find and
fix the bug → release a new, higher versionCode. The last 3 signed APKs are kept in releases for
reference (do **not** attempt to sideload an older one over a newer install; Android will refuse).

## Flags for the autopilot agent

- Heavy devbox jobs (soak, real corpus, audition) never run inside CI.
- Nothing is reported "done" without evidence. (`docs/DJMIX53_RESULTS.md` is
  mandatory for the release, per A0.2.)
- All phone interactions stay within C4: install taps, NPU add-on install, share-sheet sends.
