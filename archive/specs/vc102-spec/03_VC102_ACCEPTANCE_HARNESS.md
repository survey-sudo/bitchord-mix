# Work Order: PR-7 — Automated Objective Audio Scorecard & vc102 Release Gate

**Rule:** Do NOT bump `versionCode` to `102` or declare the build ready until this harness executes on real audio and passes ALL 6 numeric gates.

## 1. Build/Run Deterministic Offline Audio Scorecard (`tools/automix_scorecard.py`)
Write a standalone Python 3 (`numpy` / `scipy` / `wave`) evaluator that accepts any directory of rendered transition `.wav` clips + their paired `plan.json` / `script.json` / `analysis_out.json` / `analysis_in.json` and computes:

| Metric | Measurement Method | PASS Gate |
| :--- | :--- | :--- |
| **1. True Peak (8× oversampled)** | `scipy.signal.resample_poly(audio, 8, 1)` max abs dBFS | **`<= -0.90 dBTP`** (Hard fail if clipped) |
| **2. Step-Click / Discontinuity Count** | High-pass (`> 8 kHz`) 1st-difference transient outlier ratio `> 12 sigma` at swap/release/block seams | **`0` unmusical clicks** |
| **3. Short-Term LUFS Stability** | 1.0 s K-weighted RMS across `[start - 5s, end + 5s]`; std-dev relative to linear interpolation between Track A & B means | **`< 1.8 LU`** (No crossfade dip/spike) |
| **4. Dual Sub-Bass Clash (`< 120 Hz`)** | 4th-order Butterworth LPF @ 120 Hz on Track A & B stem/deck contributions (or peak-to-mean surge `> +3.5 dB` vs solo tracks during overlap) | **`< 2.5 dB` sub surge** |
| **5. Song-Arc Respect** | `frozenExitMs / audibleEndMs` across all pairs | **Median `>= 0.72`**, **Min `>= 0.62`** |
| **6. No-Stutter / Contract Hygiene** | Inspect compiled `script.json` across all pairs | **`0` `ROLL`/`LOOP_ROLL` stutters; `0` unbeatmatched `F12`; `0` drop-free `F1`** |

## 2. Golden 10-Pair Verification Suite (Real Tracks via Host Audition Seam or Device Capture)
Run the planner + native renderer on **10 ordered real track pairs** covering:
1. Same-BPM K-Pop / Pop (clean vocal pocket)
2. Tech House / EDM (16-bar club blend)
3. Vocal-heavy A → Vocal-heavy B (tests `C4` Instrumental Groove Carry / vocal clearance)
4. Compatible-BPM **Tritone Key Clash** (must pick `C1` Drum-Swap or `S4`/`C2`, NEVER unfiltered blend)
5. **Drop-aligned** EDM pair with Verse 1 before Drop 1 (tests unlocked drop pre-roll)
6. **Drop-free** Pop pair in `FESTIVAL` mode (must NOT pick `F1`/`F11`)
7. **Large BPM Jump (`> 14%`)** (must NOT pick `F12` or stretched blend; must pick `S4`/`C2`)
8. **Tempo Glide (`7–10%` delta)** (verifies fixed mix-clock `adoptionAt` & smooth beat lock)
9. **Ballad / Low Grid Confidence** (must pick `S5` / `C2`)
10. **Long Track (`> 8 min`)** (verifies explicit vocal coverage & zero `QUALITY_FULL` silence lie)

## 3. On-Device Smoke Check on POCO F6 (After `vc102` APK Build)
1. Install `vc102` with `adb install -r` (preserving app data — NEVER uninstall).
2. Verify in logcat:
   - `nirovi_int8.ort` and `syvenu.ort` run on `CPU (ORT 4T; verified)` with median chunk latency `< 45 ms`.
   - Zero `loopBail("a sink was flushed")` during `m < releaseAt`.
   - Zero `Ready -> Preparing` demotions on FULL upgrade.
3. Flag **2 real transitions** (1 `CLUB`, 1 `FESTIVAL`) via the app's Flag button, pull the resulting `djmix-reports/*.zip`, run `tools/automix_scorecard.py` on `mix_capture.wav`, and attach the full scorecard table to `CURRENT_TRUTH.md`.
