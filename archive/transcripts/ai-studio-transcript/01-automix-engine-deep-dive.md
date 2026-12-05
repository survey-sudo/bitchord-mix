# Deep Dive: Engineering an AutoMix Engine That Surpasses Apple Music AutoMix for `BitChord Mix`

> **Target Repository:** `survey-sudo/bitchord-mix` (branch `ae3`, GPL-3.0-or-later, Android Kotlin/C++/NPU stack: `djmix-analysis`, `djmix-core`, `djmix-render`, `native`, `npu-addon`, `tools`)
> **Benchmark Bar:** Match and surpass **Apple Music AutoMix (iOS 26 / iOS 27)**, **Spotify Mix (2025–2026)**, and approach/exceed **Algoriddim djay Pro 5 Automix AI + Neural Mix**—while preserving `BitChord Mix`'s unique advantages (raw PCM access, lossless/Hi-Res support, and open, deterministic, on-device neural stems).

---

## 1. Competitive Teardown: How Apple Music AutoMix Works — and Where You Can Beat It

Before designing an engine that beats Apple Music AutoMix, we need an exact accounting of what Apple, Spotify, and Algoriddim actually do under the hood, where their real engineering moats are, and where their structural blind spots create an opening for `BitChord Mix`.

### 1.1 Commercial Architecture Comparison (2025–2026 State of the Art)

| Capability | Apple Music AutoMix (iOS 26 → iOS 27) | Spotify Mix (Aug 2025 → 2026) | Algoriddim djay Pro 5 (Automix AI + Neural Mix) | `BitChord Mix` (`ae3` Current → Target `ae4+`) |
| :--- | :--- | :--- | :--- | :--- |
| **MIR Analysis Location** | Precomputed server-side catalog metadata + on-device Core ML / Neural Engine fine-tuning | Server-side catalog metadata (BPM, key, structure, waveform) + user-editable transition curves | 100% on-device Neural Engine / GPU / CPU (`Fluid Beatgrid`, structure, AudioShake stems) | **100% on-device** (`djmix-analysis` + `npu-addon`), lookahead-windowed + cached |
| **Time-Stretching & Beatmatching** | Yes — real-time Core Audio time-stretching & beat-locking | Yes — beatmatched presets (`Auto`, `Fade`, `Rise`, `Melt`, `Wave`) + draggable EQ/FX curves | Yes — real-time elastic `Fluid Beatgrid` (handles live tempo drift) | **Target:** Beat-domain master clock + **Rubber Band R3** / **Signalsmith Stretch** (`native`) |
| **Stem Separation During Transitions** | Limited / not general-purpose 4-stem isolation across arbitrary catalog mixes | No real-time stem separation | **Yes** — AudioShake 4-stem real-time Neural Mix (disabled on DRM streaming tracks!) | **Unfair Advantage:** Full **4-stem lookahead window separation** on raw PCM (including YTM & FLAC!) |
| **Hi-Res Lossless Support** | **Disabled** (Apple explicitly turns off AutoMix & Crossfade on Hi-Res Lossless) | Lossless rollout limited by DRM pipeline | Blocked from stems on Apple Music / Spotify streams due to DRM | **Unfair Advantage:** Full Hi-Res FLAC/ALAC + bit-perfect passthrough outside transition window |
| **Transition Intelligence** | Dynamic selection (silence trim, crossfade, beatmatch, phrase blend); skips albums & select genres | Auto + manual per-pair transition editing + Smart Reorder by BPM/key | AI cue-point selection + Neural Mix stem transitions (vocals/drums/bass swaps) | **Target:** Discrete optimization planner (`Mosaikbox` / `MixWeaver` style) across 10 DJ archetypes |

### 1.2 Why Apple Music AutoMix Feels "Magical" (Its True Strengths)
Apple Music AutoMix succeeds with mainstream listeners not because it performs flashy club tricks, but because of **restraint, phrasing, and catalog-scale priors**:
1. **Dynamic Transition Restraint:** It does *not* force a 16-bar beatmatch onto every pair of tracks. When tracks are incompatible, it cleanly trims trailing/leading silence or executes a gentle crossfade.
2. **Phrase & Vocal-End Respect:** On compatible pop/electronic playlists, it waits for vocal phrases to resolve before dropping in Track B, and skips dead air/silent intros.
3. **Album & Genre Gating:** It automatically suppresses transitions during sequential album playback (preserving gapless artistic intent) and disables beatmatching on genres like classical or spoken word.
4. **Low-Artifact Core Audio Rendering:** Apple's Core Audio time-stretcher and loudness normalization (`Sound Check`) keep transitions smooth and free of clipping or sudden volume jumps.

### 1.3 Where Apple Music AutoMix Fails (Your Exact Opportunity to Beat It)
Real-world user reports, radio engineers, and DJ analyses expose five persistent weaknesses in Apple Music AutoMix:
1. **False Endings & Premature Exits:** Tracks with dramatic 2–4 second pauses or quiet breakdowns before a final reprise frequently fool AutoMix into launching Track B too early or trying to beatmatch across silence. *(Note: `BitChord Mix` has already recognized and begun solving this in `ae3` with latest-first outro scoring and final-chorus protection!)*
2. **No General-Purpose Stem Surgery:** Without stem isolation, when Track A has a vocal outro colliding with Track B's immediate vocal intro, Apple must either cut Track A early, push Track B back into a jarring gap, or suffer vocal clash. With on-device stem separation over just the 25–30s transition window, `BitChord Mix` can hold Track A's vocal over Track B's isolated instrumental—a genuine club-DJ technique that Apple Music cannot perform reliably.
3. **Hi-Res Lossless Exclusion:** Apple explicitly disables AutoMix when Hi-Res Lossless is enabled. Because `BitChord Mix` controls its own decoder and native audio graph, you can mix 24-bit/96 kHz FLAC transitions seamlessly and return to bit-perfect passthrough outside the transition window.
4. **No Harmonic Remediation on Clashing Keys:** When two adjacent songs are rhythmically compatible (e.g., 124 BPM → 126 BPM) but harmonically dissonant (e.g., C Major into F# Major, a tritone clash), standard EQ blends sound sour. Stem-aware drum-bridge transitions (stripping harmonic/bass stems during the overlap and swapping strictly on isolated drums) eliminate harmonic clashing entirely.
5. **No Transparent Queue Optimization or DJ Style Control:** Users cannot choose between *"Radio/Respectful"* (minimal trim, preserve full songs), *"Club/Flow"* (tight 8–16 bar phrase & stem blends), or *"Smart Harmonic Reorder"* (optimizing queue order by Camelot key + BPM + energy).

---

## 2. The Science of Professional DJ Mixing (Computable Invariants)

A world-class DJ does not merely overlap two audio files. Every great transition obeys **seven quantifiable musical and psychoacoustic invariants**. Encoding these directly into `djmix-core` and `djmix-render` is what separates a "smart crossfade" from an indistinguishable-from-human DJ mix.

### 2.1 The Seven Invariants

1. **Hypermetrical (Phrase) Alignment:**
   Western popular, hip-hop, R&B, and electronic music is organized hierarchically: **Beat (1/4) → Bar (4 beats) → Phrase (4, 8, or 16 bars)**. Matching beat-to-beat is insufficient; matching downbeat-to-downbeat ("the 1") is necessary but still insufficient. A pro transition aligns **phrase boundaries**: Bar 1 of Track B's intro or chorus enters on Bar 1 of Track A's 8-bar outro phrase so that structural events (risers, fills, drops, chord resolutions) coincide simultaneously.
2. **Sub-Bass Exclusivity (`< 120–150 Hz`):**
   Two overlapping kick drums or sub-bass lines cause destructive phase cancellation, low-end mud, and master-bus limiter pumping. **Rule:** At no point during a transition should both decks output full-amplitude sub-bass simultaneously. Either execute a **Bass Swap** (instantaneous or 1-beat swap of the Low EQ / Bass stem on a downbeat) or keep incoming bass cut (`-∞ dB` / muted) until outgoing bass is removed.
3. **Zero Unintentional Vocal Collision:**
   The human auditory cortex cannot parse two competing lead vocal tracks simultaneously. **Rule:** The integral of simultaneous lead-vocal energy $\int V_A(t) V_B(t)\,dt$ must be driven near zero—achieved either by **cue selection** (placing $t_B^{\text{in}}$'s instrumental intro under $t_A^{\text{out}}$'s final vocal) or **stem surgery** (muting Deck B's vocal until Deck A's lyric phrase finishes, or echoing out Deck A's last word on a tempo-synced dotted-eighth delay while Deck B's vocal enters clean).
4. **Harmonic Compatibility (Camelot Wheel & Local Chroma):**
   Global track key is a coarse proxy; what actually matters is the **local pitch-class distribution inside the overlap window**.
   - **Compatible Moves (Camelot Wheel):** Same key (`8A → 8A`), ±1 fifth (`8A → 7A / 9A`), relative major/minor (`8A ↔ 8B`), energy boost (`8A → 10A` or `+1 semitone` / `+7 Camelot` on a hard drop).
   - **Incompatible Moves (Tritone / Minor 2nd clash):** Never blend harmonic pads/guitars/synths simultaneously. Either shift one deck by `±1 semitone` (only if `|Δsemitones| == 1` and vocal formant preservation is enabled) OR switch to a **Percussive/Drum-Only Bridge**, **Echo-Out**, or **Hard Drop Cut**.
5. **Tempo Elasticity Bounds:**
   - **Sweet spot:** $|\Delta\text{BPM}| \le 6\%$ (or within $6\%$ of half/double-time $0.5\times$ / $2.0\times$). Both decks lock and smoothly glide from $\text{BPM}_A \to \text{BPM}_B$ across the transition window.
   - **Stretch caution zone:** $6\% < |\Delta\text{BPM}| \le 12\%$. Only time-stretch percussive/instrumental stems or shorten the beatmatched overlap to 4 bars with an energetic tempo ramp.
   - **Do-not-beatmatch zone:** $|\Delta\text{BPM}| > 12\%$ (after checking $0.5\times / 2\times$ ratios) or low rhythmic confidence (ambient, rubato, classical). Forcing a beatmatch here creates unmistakable phase-vocoder "underwater" artifacts and ruins vocal timbre. Switch to **Echo-Out**, **Reverb Wash**, **Vinyl Brake**, or **Cut on the One**.
6. **Loudness & Energy Continuity:**
   Two songs mastered at `-14 LUFS` and `-6 LUFS` will destroy the illusion of a seamless set if not loudness-matched. Furthermore, summing two uncorrelated signals with a linear crossfade (`0.5 + 0.5`) creates a **-3 dB power dip** in the middle of the transition, while summing two phase-locked kick drums with an equal-power curve (`0.707 + 0.707 = 1.414`) creates a **+3 dB peak spike**! The mixer must apply **correlation-aware gain laws** (linear for phase-locked low-end/stems, equal-power cosine for uncorrelated ambiences/highs).
7. **Emotional & Musical Integrity:**
   Never amputate the climax (final chorus/outro hook) of Track A, and never jump past an iconic recognizable opening riff (e.g., guitar intro, piano motif) of Track B just to force a beatmatch.

### 2.2 The 10-Archetype Pro DJ Transition Playbook

To surpass Apple Music AutoMix, `djmix-core` should not use one monolithic crossfade template. It should route every track pair `(A, B)` to the optimal archetype from this 10-style vocabulary:

| # | Archetype | Trigger Conditions | DSP & Stem Choreography |
| :-: | :--- | :--- | :--- |
| **1** | **Phrase-Locked Bass-Swap Blend** | $|\Delta\text{BPM}| \le 8\%$, compatible key, clear rhythm, low vocal clash | 8–16 bar overlap. B enters with `Bass = -∞` (or muted bass stem). On midpoint downbeat (bar 5 or 9), crisp 1-beat bass swap (`A_low → 0`, `B_low → 1`). Smooth S-curve tempo glide. |
| **2** | **Stem Vocal-Carry (Acapella Bridge)** | $|\Delta\text{BPM}| \le 8\%$, compatible key, A ends on vocals while B has strong instrumental intro | Isolate A's **Vocal** stem; fade out A's Drums/Bass/Other over 2–4 bars while bringing in B's **Drums+Bass+Other** underneath A's final vocal phrase. When A's vocal ends, unmute/enter B's vocals on the next downbeat. |
| **3** | **Stem Drum-Swap Bridge (Harmonic Clash Solver)** | $|\Delta\text{BPM}| \le 8\%$, **incompatible key** (tritone/minor 2nd), strong drums | Strip A's harmonic stems (`Vocals + Bass + Other`) via HPF/fade or echo-out, leaving A's **Drums** playing for 4 bars; crossfade A's Drums into B's **Drums**, then slam/drop B's full harmonic mix on Bar 5 Downbeat 1! Zero key clash! |
| **4** | **Outro Instrumental-Loop Extension** | A ends abruptly on vocals or has `< 4 bars` of outro, compatible BPM/key | Detect the cleanest 2-bar or 4-bar **vocal-free** bar window near A's tail (or isolate A's instrumental `Drums+Bass+Other` loop), seamlessly loop it with a 15ms crossfade at beat boundaries to extend A's runway while B mixes in underneath. |
| **5** | **Resonant Filter-Sweep Blend (DJM Color FX)** | $|\Delta\text{BPM}| \le 8\%$, high-energy EDM / Pop / Hip-Hop | Sweep A through a ZDF High-Pass Filter (`20 Hz → 2.4 kHz`, $Q = 1.4$) while sweeping B in through a Low-Pass Filter (`300 Hz → 20 kHz`, $Q = 1.1$), converging cleanly on the phrase downbeat. |
| **6** | **Tempo-Synced Echo-Out (Dub Delay Freeze)** | $|\Delta\text{BPM}| > 10\%$ OR incompatible key OR sudden energy/genre shift | On A's final phrase downbeat (or last word), feed A (or A's Vocal+Other stems) into a BPM-locked `3/4` (dotted-eighth) stereo ping-pong delay (`feedback = 0.58`, bandpass `300 Hz – 4 kHz`) and cut A's dry signal. B enters cleanly at native BPM over A's decaying echo tail. |
| **7** | **Reverb Wash / Ambient Bridge** | Ballad / Indie / R&B / Lo-Fi / low beat confidence / large tempo gap | Ramp wet send of a lush modulated FDN reverb (`RT60 ≈ 3.2s`, HPF `250 Hz`, LPF `5 kHz`) on A's final 2–4s while fading dry A out; enter B softly into the wash so spectral space stays continuous. |
| **8** | **Hard Cut on the One (Drop Swap)** | High-energy track A builds/ends cleanly into high-impact Track B downbeat, or half/double-time drop | Sample-accurate beat-aligned cut (`5ms` anti-click micro-fade) from A's bar-end transient directly onto B's Downbeat 1 drop, optionally preceded by a 1-bar snare/echo riser on A. |
| **9** | **Vinyl Brake / Tape Stop → Impact** | Hip-Hop / Funk / Trap / big BPM drop (e.g., 140 → 92 BPM) | Pitch-coupled deceleration of Deck A (`rate: 1.0 → 0.0` over `0.6–1.2s` exponential curve, disabled pitch preservation) right into B's Downbeat 1 impact. *(Use sparingly—never two transitions in a row!)* |
| **10** | **Gapless Silence-Trimmed Segue** | Consecutive album tracks, Classical, Acoustic Solo, Jazz rubato, Spoken Word | Trim only true digital/room-floor silence (`< -55 dBFS` with hysteresis) at tail/head (or preserve 100% original gap on same-album sequential playback). Zero stretching, zero FX, bit-perfect fidelity. |

---

## 3. Target System Architecture for `survey-sudo/bitchord-mix`

`BitChord Mix` already possesses the ideal modular decomposition (`djmix-analysis`, `djmix-core`, `djmix-render`, `native`, `npu-addon`). Here is the exact end-to-end dataflow to elevate it to **Tier-S (`ae4+`)**:

```text
┌──────────────────────────────────────────────────────────────────────────────┐
│                     LOOKAHEAD ORCHESTRATOR (Background)                      │
│  Triggered when Track A reaches max(T_duration - 60s, 40% played) or on      │
│  queue change. Prefetches Track B stream/PCM + caches TrackAnalysis in DB.   │
└──────────────┬──────────────────────────────────────────────┬────────────────┘
               ▼                                              ▼
┌──────────────────────────────────────┐    ┌──────────────────────────────────┐
│   djmix-analysis + npu-addon         │    │   djmix-core (AI DJ Planner)     │
│  1. Beat This! (ONNX/LiteRT)         │    │  - Candidate Exit/Entry Grids    │
│     -> Fluid Beatgrid + Downbeats    │───▶│  - Joint Discrete Optimizer      │
│  2. Structure + False-End + Salience │    │    (Tempo, Key/Chroma, Vocal,    │
│  3. Local HPCP Chroma & Camelot Key  │    │     Rhythm, Energy, Integrity)   │
│  4. ITU-R BS.1770-4 Integrated +     │    │  - 10-Archetype Router + Variety │
│     Windowed LUFS Profile            │    │    Memory (no repetitive FX)     │
│  5. Windowed 4-Stem NPU Separation   │    │  - Emits Sample-Accurate         │
│     (Only last 30s A + first 30s B!) │    │    TransitionPlan JSON/Struct    │
└──────────────────────────────────────┘    └──────────────────┬───────────────┘
                                                               │
                                                               ▼
┌──────────────────────────────────────────────────────────────────────────────┐
│                  djmix-render + native (C++ Lock-Free DSP)                   │
│                                                                              │
│  [Deck A PCM / Stems] ──▶ Beat-Domain Phase-Locked Stretcher (RubberBand R3  │
│                           or Signalsmith) ──▶ Stem Residual Mixer ──▶ LR4    │
│                           3-Band EQ ──▶ ZDF Filter ──▶ FX Sends (Echo/Verb)  │
│                                                                      │       │
│                                                                      ▼ (+)   │
│  [Deck B PCM / Stems] ──▶ Beat-Domain Phase-Locked Stretcher ──▶ Stem Mixer  │
│                           ──▶ LR4 3-Band EQ ──▶ ZDF Filter ──▶ Gain Law ─────┤
│                                                                      │       │
│                                                                      ▼       │
│       Master Bus: LUFS Trim ──▶ Mid-Side Bass Mono Check ──▶ 4x Oversampled  │
│       True-Peak Lookahead Limiter (-1.0 dBTP) ──▶ Oboe / AudioTrack / USB    │
└──────────────────────────────────────────────────────────────────────────────┘
```

### The Crucial Architectural Insight: **Windowed Lookahead Processing**
A common mistake in mobile DJ engines is attempting continuous 100%-duration real-time neural stem separation. That burns battery, heats the phone, and forces tiny low-SDR models.

In an **AutoMix** engine, you know the next track in the queue **30–60 seconds before the transition begins**! Therefore:
- You only run heavy neural stem separation on **two short windows**: `A_tail` (the final `28–35 s` of Track A) and `B_head` (the opening `28–35 s` of Track B).
- At 44.1/48 kHz `FP16`, 30 seconds of 4 stereo stems occupies only **~21 MB of RAM** per deck (~42 MB total)—freed immediately once the transition completes!
- Because it runs **non-causally** (offline ahead of the playhead during background playback), you get **zero real-time glitch risk** AND access to **higher-quality bidirectional models** (far cleaner vocal/drum separation than causal 23 ms models).

---

## 4. Layer 1 (`djmix-analysis` + `npu-addon`): SOTA Music Information Retrieval

### 4.1 Neural Beat, Downbeat, and Fluid Beatgrid (`Beat This!`)
Classical onset-flux + autocorrelation tempo trackers fail catastrophically on syncopated hip-hop, trap hi-hats, ambient intros, tempo changes, and non-4/4 meters.
- **Recommended Model:** **`Beat This!` (Foscarin, Schlüter, Widmer — CPJKU, ISMIR 2024, MIT License)**.
  - *Why:* State-of-the-art F1 across pop, EDM, rock, jazz, and classical without requiring a rigid constant-tempo DBN. Already proven in native C++ + ONNX Runtime (`beat_this_cpp`, `ReaBeat v2.0`, `passable`).
  - *Input Pipeline:* Mono downsample to `22,050 Hz` → 128-band Slaney Mel Spectrogram (`n_fft = 1024`, `hop = 441` → 50 fps) → chunked Transformer inference (`1500 frames` = 30s chunks with border overlap).
  - *Post-Processing (Hybrid Best-of-Both-Worlds):*
    - Extract raw neural `beat_logits` and `downbeat_logits`.
    - Measure **tempo stability** ($\text{CV}_{\text{IBI}} = \sigma_{\text{IBI}} / \mu_{\text{IBI}}$).
    - If $\text{CV}_{\text{IBI}} < 0.018$ (grid-quantized studio/electronic track): fit a **precision straight beatgrid** via RANSAC / median IBI + optimal phase offset (sub-2 ms jitter!).
    - If $0.018 \le \text{CV}_{\text{IBI}} \le 0.08$ (live drummer / rock / funk): retain a **Fluid Beatgrid** (piecewise smoothed beat timestamps via lightweight Viterbi/DBN continuity decoding).
    - If $\text{CV}_{\text{IBI}} > 0.08$ or mean peak beat probability $< 0.35$: flag `rhythmic_confidence = LOW` → automatically bypass beatmatching!

### 4.2 Hierarchical Structure, Salience & False-Ending Detection
To match and beat Apple Music's phrasing accuracy (and expand `BitChord Mix`'s existing outro-aware scoring):
- **Fast On-Device Structural Segmentation:**
  - If NPU budget allows, distill or run a lightweight **All-In-One** (Kim & Nam, WASPAA 2023) / transformer boundary head on beat-synchronous features.
  - Even faster (~40 ms CPU, zero heavy weights): **Beat-Synchronous Multi-Feature Self-Similarity Matrix (SSM)**:
    - Compute per-beat feature vectors concatenating: (a) 12-dim L2-normalized CQT chroma, (b) 13-dim MFCC timbre, (c) 4-band log-RMS energy, and (d) vocal probability.
    - Compute checkerboard novelty curve with multi-scale Gaussian-tapered Foote kernels ($L \in \{8, 16, 32\}$ beats) to pinpoint **phrase boundaries** (4/8/16-bar changes).
    - Cluster contiguous segments via spectral clustering / recurrence lag matrix to label functional roles: `INTRO`, `VERSE`, `CHORUS` (highest recurring energy + harmonic density), `BRIDGE`, `BREAKDOWN`, `OUTRO`.
- **False-Ending Detector (Fixing Apple Music's Known Bug):**
  Scan backward from `music_end` (the last frame where short-term RMS $> -48\text{ dBFS}$). Any internal low-energy valley (`RMS < -42 dBFS` lasting $0.5\text{–}6.0\text{ s}$) followed by a subsequent energy rebound (`> -24 dBFS` for $\ge 3.0\text{ s}$) is explicitly tagged `FALSE_ENDING` and **blacklisted** from exit candidate selection!
- **Iconic Intro Protection (`intro_salience`):**
  Apple Music sometimes skips too far into Track B or cuts across a famous quiet intro. Compute a **Melodic/Hook Salience Score** over Track B's first 16 seconds:
  - True dead silence (`< -52 dBFS`) or pure non-tonal tape hiss/crowd noise → **always skip**.
  - Low-energy rhythmic drum intro (high percussion ratio, low harmonic entropy) → **ideal overlap runway** (start under Track A's outro).
  - High tonal prominence / solo iconic instrument or immediate vocal entry (high chroma peakiness + vocal prob $> 0.4$) → **protect**! Either start Track B clean right after an Echo-Out / Reverb Wash, or ensure Track A's harmonic stems are completely gone before Track B's hook starts.

### 4.3 Local Window Harmonic & Key Analysis
Global song keys lie during transitions (modulations, fade-out codas, ambient intros in a different mode).
- Compute **CQT-based 12-bin Harmonic Pitch Class Profile (HPCP)** at `10 Hz` resolution over:
  1. Full track (for global Camelot Key + UI badge + Smart Queue Reordering).
  2. **Exit window** $[t_A^{\text{out}}, t_A^{\text{out}} + L]$ and **Entry window** $[t_B^{\text{in}}, t_B^{\text{in}} + L]$.
- Correlate HPCP against **Temperley / Sha'ath key templates** to get a 24-key probability distribution $p_A, p_B \in \Delta^{24}$ (not just a brittle single argmax!).
- Define **Continuous Harmonic Compatibility** combining:
  1. Expected Camelot distance across top-2 key hypotheses (handling relative major/minor ambiguity cleanly).
  2. Direct **Tonnetz / Chroma Consonance** between the actual overlapping windows $c_A, c_B \in \mathbb{R}^{12}$ using a **12×12 psychoacoustic consonance matrix** $M_{\text{cons}}$ (rewarding unisons, octaves, 5ths, 4ths, major/minor 3rds; heavily penalizing minor 2nds and tritones):
     $$S_{\text{harm}}(c_A, c_B) = \frac{c_A^\top M_{\text{cons}} c_B}{\|c_A\|_2 \|c_B\|_2}$$

### 4.4 Tiered On-Device Neural Source Separation (`npu-addon`)
This is `BitChord Mix`'s knockout punch over Apple Music and Spotify. Because we only separate `30 s` tail/head windows in the background, we can pick the highest-SDR model each Android SoC can comfortably execute in `< 5 seconds` (i.e., `RTF < 0.17`):

| Device Tier | Hardware Examples | Recommended Separation Model | Target Format / Runtime | MUSDB18-HQ SDR | 30s Window Inference Time |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Tier 1 (Flagship NPU)** | Snapdragon 8 Gen 3 / 8 Elite, Dimensity 9300/9400, Tensor G4/G5 | **SCNet** (ICASSP 2024) or **Band-SCNet** (Interspeech 2025, 2.59M params) or **HTDemucs** (quantized FP16/INT16x8) | **LiteRT 2.x CompiledModel** (QNN/NPU) or **ONNX Runtime QNN EP** | **7.79 – 9.0 dB** | `1.5 – 4.0 s` |
| **Tier 2 (Midrange GPU/CPU)** | Snapdragon 7 Gen 3, Exynos, Pixel a-series | **RT-STT** (Nov 2025, `<1M` params, 3× faster than HS-TasNet quantized) or lightweight **2-stem Vocals/Accomp U-Net** | **LiteRT Vulkan GPU** or **ONNX Runtime XNNPACK (FP16/INT8)** | **5.17 – 6.8 dB** | `2.0 – 5.0 s` |
| **Tier 3 (Budget / Thermal Fallback)** | Older ARMv8 CPU-only / Low Battery | **No heavy stem model** — run lightweight **Vocal Activity Detection (VAD)** CNN (`<100K` params, `<80ms`) + DSP **Mid-Side & LR4 EQ** | **XNNPACK / Native C++** | N/A (DSP EQ + Ducking) | `< 0.2 s` |

> **Critical Implementation Tip for `npu-addon`:** Run a one-time 3-second synthetic benchmark at first launch (and monitor Android `PowerManager.getCurrentThermalStatus()`) to dynamically select Tier 1 / 2 / 3. Never let NPU inference starve the real-time audio thread—pin inference to efficiency/background threads (`Process.THREAD_PRIORITY_BACKGROUND`) and cap worker threads to `max(2, cores / 2)`.

---

## 5. Layer 2 (`djmix-core`): The AI DJ Planner (Discrete Optimization)

Recent ISMIR breakthroughs—specifically **Mosaikbox (ISMIR 2024)** and **MixWeaver (ISMIR 2026)**—prove that rule-based stem modification coupled with **structured discrete optimization** dramatically outperforms both naive heuristics and end-to-end black-box neural renderers (which degrade audio quality).

### 5.1 Formulating the Transition Search Problem

Given Track A and Track B analyses, generate a discrete candidate grid:
- **Exit Candidates** $\mathcal{T}_A^{\text{out}}$: Downbeats on 4-bar / 8-bar phrase boundaries inside the valid outro window:
  $$t_{\min} = \max\left(t_{\text{last\_chorus\_end}} - 4\text{ bars},\; T_A - \min(35\text{ s},\; 0.25\, T_A)\right)$$
  *(Preserving and generalizing `BitChord Mix`'s existing final-chorus protection and latest-first outro bias!)*
- **Entry Candidates** $\mathcal{T}_B^{\text{in}}$: First non-silent downbeat, first beat-in downbeat, and first phrase boundary before `vocal_in` (plus exact `music_start` for non-beatmatched archetypes).
- **Overlap Durations** $\mathcal{L} \in \{0, 4, 8, 16, 24, 32\}$ beats (0, 1, 2, 4, 6, 8 bars).
- **Archetype & Stem Plans** $\mathcal{A} \in \{\text{Archetype } 1 \dots 10\}$.

For every feasible candidate tuple $\theta = (t_A^{\text{out}}, t_B^{\text{in}}, L, a)$, compute the **Composite Musical Cost Function** $J(\theta)$ (lower is better):

$$J(\theta) = w_1 C_{\text{tempo}} + w_2 C_{\text{harm}} + w_3 C_{\text{vocal}} + w_4 C_{\text{rhythm}} + w_5 C_{\text{energy}} + w_6 C_{\text{integrity}} + w_7 C_{\text{variety}}$$

#### Explicit Mathematical Definitions of Each Cost Term:
1. **Tempo Distortion Cost ($C_{\text{tempo}}$):**
   Let $\rho = \min_{k \in \{0.5, 1, 2\}} \left|\frac{k \cdot \text{BPM}_B - \text{BPM}_A}{\text{BPM}_A}\right|$.
   - For beatmatched archetypes: $C_{\text{tempo}} = (\rho / 0.06)^2$ for $\rho \le 0.12$, and $+\infty$ for $\rho > 0.12$ (forces non-beatmatched archetypes like Echo-Out, Reverb Wash, or Vinyl Brake!).
   - Add a mild penalty (`+0.35`) when locking via $0.5\times$ or $2.0\times$ unless rhythmic subdivision correlation confirms compatibility (e.g., 70 BPM trap ↔ 140 BPM DnB/dubstep).
2. **Windowed Harmonic Clash Cost ($C_{\text{harm}}$):**
   Evaluated *after* accounting for archetype $a$'s stem attenuation masks $m_{A,\text{harm}}(t), m_{B,\text{harm}}(t)$:
   $$C_{\text{harm}} = \left(1 - S_{\text{harm}}(c_A, c_B)\right) \cdot \frac{1}{L} \int_0^L m_{A,\text{harm}}(t)\, m_{B,\text{harm}}(t)\, dt$$
   *Notice the elegance:* If Archetype #3 (**Stem Drum-Swap Bridge**) mutes A's harmonic stems before B's harmonic stems enter, the integral drops to `0` → zero harmonic clash penalty! The optimizer automatically discovers that Drum-Swap solves key clashes!
3. **Vocal Clash Cost ($C_{\text{vocal}}$):**
   Using the isolated Vocal stem RMS envelopes $V_A(t), V_B(t)$ (normalized to $[0,1]$) and archetype vocal gain masks $g_{A,v}(t), g_{B,v}(t)$:
   $$C_{\text{vocal}} = \frac{1}{L} \int_0^L \Big(g_{A,v}(t) V_A(t)\Big) \cdot \Big(g_{B,v}(t) V_B(t)\Big)\, dt$$
   Hard reject if $C_{\text{vocal}} > 0.12$ (unless no vocal-free alternative exists, in which case penalize heavily and prefer Echo-Out / Short Cut).
4. **Rhythmic & Kick-Phase Compatibility ($C_{\text{rhythm}}$):**
   Cross-correlate the beat-normalized percussive onset envelopes (sub-band `40–150 Hz` kick envelope + `2–8 kHz` hi-hat/snare envelope) of `A_window` and `B_window` across bar shifts $\delta \in \{0, 1, 2, 3\}$ beats. Penalizes misaligned backbeats (e.g., snare-on-2 vs snare-on-3) and syncopation clashes.
5. **Energy Trajectory Smoothness ($C_{\text{energy}}$):**
   Compare short-term perceived loudness/spectral flux at the end of A's overlap vs start of B's post-overlap body. Penalizes jarring energy cliffs unless B starts with an intentional breakdown/intro build.
6. **Musical Integrity Penalty ($C_{\text{integrity}}$):**
   - Strong quadratic penalty for cutting Track A earlier than its natural outro tail (respecting `BitChord Mix`'s strict final-chorus protection).
   - Strong penalty for skipping past high-salience melodic/vocal openings in Track B (`intro_salience`).
   - Mild preference for **latest valid phrase exit** so listeners hear the full song.
7. **Set Variety Memory ($C_{\text{variety}}$):**
   Track the last 3 executed archetypes. Add a penalty (`+0.4` for immediate repeat of flashy FX like **Vinyl Brake**, **Echo-Out**, or **Resonant Filter Sweep**) so the AutoMix never sounds like a one-trick gimmick!

Because the discrete search space has only $\sim 6 \times 4 \times 5 \times 10 = 1,200$ candidate tuples, evaluating $J(\theta)$ in Kotlin/C++ takes **< 3 milliseconds**!

### 5.2 Bonus Feature to Beat Both Apple Music & Spotify: Smart Flow Queue Reordering
In 2026, Spotify added *Smart Reorder* to Spotify Mix, while Apple Music AutoMix still plays your playlist in rigid order (forcing impossible transitions like 174 BPM Drum & Bass → 68 BPM acoustic ballad).
- Add an optional **"Harmonic Flow Sort"** toggle in `BitChord Mix`'s queue:
  - Build a pairwise transition cost matrix $W_{ij} = \min_\theta J(i \to j)$ over the next `K` queued tracks (using cached BPM, Camelot Key, Energy, and Genre metadata).
  - Run a fast **2-opt Nearest-Neighbor / Beam Search** (`< 5 ms` for 100 tracks) anchored on the currently playing track to sequence the queue along smooth BPM & Camelot trajectories (with an optional energy arc: *Warm-up → Peak → Cooldown*).

### 5.3 User-Facing "DJ Personality" Profiles (Zero Clutter, Maximum Control)
Apple Music gives you only an On/Off toggle. Give `BitChord Mix` users **3 clean presets** that simply adjust the planner's weights $w_1 \dots w_7$ and allowed archetypes:
1. **Pure / Radio (Default):** High $w_{\text{integrity}}$ (always finishes final chorus, preserves iconic intros, prefers 4–8 bar clean blends, Reverb Wash, and Gapless Segues; disables Vinyl Brake). Feels like Apple Music AutoMix—only cleaner and with vocal stem clarity.
2. **Club / DJ Set:** Prefers 8–16 bar Phrase-Locked Bass Swaps, Stem Vocal-Carry, Stem Drum-Swap Bridges, Filter Sweeps, and Outro Loops; skips ambient silence/non-beat intros aggressively.
3. **Chill / Seamless:** Prefers Reverb Washes, gentle 4-bar EQ melts, tight tempo tolerance (`±4%`), and zero jarring hard cuts.

---

## 6. Layer 3 (`djmix-render` + `native`): Mastering-Grade C++ Real-Time DSP

Everything above fails if the audio engine clicks, drifts off-beat, clips, or sounds metallic. Here is the exact DSP specification for `native/` and `djmix-render/`.

### 6.1 Lock-Free Dual-Deck C++ Audio Engine & Bit-Perfect Hand-off
- **Architecture:** Decode Deck A and Deck B via `MediaCodec` / FFmpeg / ExoPlayer `AudioProcessor` into **SPSC lock-free ring buffers** (`float32` stereo, resampled to the mix bus sample rate $f_s \in \{44100, 48000, 96000\}\text{ Hz}$ using a high-SNR polyphase FIR resampler like `r8brain-free-src` or `soxr`).
- **Real-Time Safety Invariant:** Zero `malloc`/`new`, zero mutexes, zero JNI calls, and zero Kotlin allocations inside the `Oboe` / `AudioTrack` render callback. Parameter automation curves from `TransitionPlan` are compiled into a flat C++ `AutomationTable` (piecewise cubic Hermite splines) before transition start and swapped atomically.
- **Preserving `BitChord Mix`'s Hi-Res & Bit-Perfect USB DAC Mode:**
  - *Outside the transition window* ($t < t_{\text{start}} - 50\text{ ms}$): **True Bypass**. Raw decoded PCM passes untouched to the USB DAC / audio sink at native bit depth & sample rate.
  - *Inside the transition window*: Engage the 64-bit internal / 32-bit float mixing bus (at $\max(f_{s,A}, f_{s,B})$ if supported by the DAC, or common rate via `r8brain` >144 dB SNR), crossfading cleanly into/out of bypass with a `20 ms` sample-aligned window. **Result:** You beat Apple Music's blanket Hi-Res AutoMix ban without sacrificing audiophile purity!

### 6.2 Sample-Accurate Beat-Domain Phase-Locked Time-Stretching
Most open-source AutoMix implementations drift out of sync during tempo ramps because they feed a stepped ratio $r(t)$ to a time-stretcher without closing the phase loop.

#### Recommended C++ Libraries (100% Compatible with `BitChord Mix`'s GPL-3.0 License):
1. **Primary (Highest Fidelity): `Rubber Band Library v4.0` — R3 "Finer" Engine (GPLv2+)**
   - Configure with: `OptionEngineFiner | OptionProcessRealTime | OptionChannelsTogether | OptionFormantPreserved | OptionWindowShort` (for drums/percussion) or `OptionWindowStandard` (for full mixes/vocals).
   - *Why R3 beats R2 & SoundTouch:* Multi-resolution phase-locked STFT eliminates the "phasiness" on vocals and preserves punchy kick/snare transients while keeping stereo imaging rock-solid.
2. **Lightweight Fallback (Low-End CPUs / Thermal Throttle): `Signalsmith Stretch v1.3+` (MIT, header-only C++11)**
   - Very clean polyphonic tonal quality, low memory footprint, formant preservation, and tiny CPU load.

#### The Beat-Domain Master Clock (Zero Phase Drift + Fluid Beatgrid Support):
Instead of stepping time directly, parameterize the overlap of length $N_b$ beats by a **master beat phase** $b \in [0, N_b]$:

1. **Smooth Raised-Cosine Tempo Glide:**
   $$\text{BPM}(b) = B_A + (B_B - B_A)\cdot \frac{1 - \cos\!\left(\pi \frac{b}{N_b}\right)}{2}$$
2. **Per-Block Advance** (block size $M$ samples, e.g., $M = 256$ frames at $f_s$):
   $$\Delta b = \frac{\text{BPM}(b)}{60} \cdot \frac{M}{f_s}, \qquad b \leftarrow b + \Delta b$$
3. **Exact Deck Beatgrid Lookup:**
   Each deck $k \in \{A, B\}$ maps beat coordinate $b$ to exact source timestamp $\tau_k^*(b)$ by linearly interpolating between its consecutive neural beat timestamps $[t_k[i], t_k[i+1]]$ (naturally handling live drummers with Fluid Beatgrids!).
4. **Closed-Loop Phase-Locked Ratio:**
   Let $\tau_k^{\text{actual}}$ be the stretcher's current read position (compensated for stretcher algorithmic latency $D_{\text{lat}}$). Compute phase error $e_k = \tau_k^*(b) - \tau_k^{\text{actual}}$ and set instantaneous stretch ratio:
   $$r_k = \text{clamp}\!\left(\frac{\tau_k^*(b + \Delta b) - \tau_k^*(b)}{M / f_s} \cdot \left(1 + K_p \cdot e_k\right),\; 0.75,\; 1.33\right)$$
   with gentle proportional gain $K_p \approx 4.0\text{ s}^{-1}$.

**Guarantee:** Even across a 32-beat tempo ramp from `118 BPM → 126 BPM` between two live-recorded tracks, Deck A and Deck B stay **locked within `< 0.5 ms` of every single kick drum**!

### 6.3 Bit-Transparent Stem-Residual Mixing Equation
Neural source separation models (even 9 dB SDR models) leave a tiny unseparated residual $\varepsilon(t) = x(t) - \big(S_v(t) + S_d(t) + S_b(t) + S_o(t)\big)$. If you naively replace $x(t)$ with $\sum S_i(t)$, listeners hear a subtle "timbral drop" the moment the transition begins.

**Solution — Exact Residual Reconstruction:**
$$y_{\text{deck}}(t) = g_v(t)\,S_v(t) + g_d(t)\,S_d(t) + g_b(t)\,S_b(t) + g_o(t)\,S_o(t) + g_{\text{res}}(t)\,\Big(x(t) - \sum_{i \in \{v,d,b,o\}} S_i(t)\Big)$$
where:
$$g_{\text{res}}(t) = \min\!\big(g_v(t), g_d(t), g_b(t), g_o(t)\big) \quad \text{or} \quad \frac{1}{4}\sum_i g_i(t)$$
- At the transition entry/exit boundaries where $g_v = g_d = g_b = g_o = 1.0$, $g_{\text{res}} = 1.0 \implies y_{\text{deck}}(t) \equiv x(t)$ **bit-for-bit exact**!
- When a single stem (e.g., vocals) is isolated ($g_v = 1$, others $= 0$), $g_{\text{res}} = 0$ so bleed does not leak through.
- **Bonus:** Run `Rubber Band R3` **once on the summed stem output** per deck? *Wait—be careful!* If you stem-separate *before* time-stretching, running 4 separate stretchers per deck is expensive (8 total), whereas stretching *before* separation breaks lookahead pre-computation.
  **Optimal Engineering Trade-off:** Run **2 stretchers per deck during stem transitions** (one for **Percussive/Drums** with `OptionWindowShort`, and one for **Tonal = Vocals + Bass + Other** weighted by their dynamic gains *before* stretching, with `OptionFormantPreserved`)!
  -Wait—think about why that's even *better* than 1 stretcher:
  1. Drums get short transient-preserving windows (`OptionWindowShort`) with **zero pre-echo smearing**!
  2. Vocals/Bass/Other get long tonal/formant-preserving windows (`OptionFormantPreserved`) with **zero metallic shimmer**!
  3. You can still modulate $g_v(t), g_b(t), g_o(t)$ sample-accurately *before* feeding the tonal stretcher!
  4. Total active stretchers during a stem transition = at most 4 (easily `< 6%` CPU on a modern ARM64 big core).

### 6.4 Exact Mastering-Grade EQ, Filters & DJ FX Mathematics

#### A. 4th-Order Linkwitz-Riley (LR4) 3-Band DJ Isolator
Standard peaking biquads leave phase dips and don't fully kill sub-bass during bass swaps. Use a true **LR4 crossover** (`f_low = 140 Hz`, `f_high = 2800 Hz`):
- Each crossover point consists of **two cascaded 2nd-order Butterworth filters** ($Q = 1/\sqrt{2} \approx 0.7071$) for Low-Pass $H_{\text{LP}}^2(z)$ and High-Pass $H_{\text{HP}}^2(z)$.
- At $f_c$, both paths are `-6 dB` and **in-phase** ($0^\circ$ phase difference), so:
  $$\left|H_{\text{LP}}^2(e^{j\omega}) + H_{\text{HP}}^2(e^{j\omega})\right| = 1.0000 \quad (0.000\text{ dB magnitude ripple across all frequencies!})$$
- **Crucial 3-Band All-Pass Compensation:** When splitting `Mid + High` at $f_{\text{high}}$, pass the `Low` band through a 2nd-order **all-pass filter** matched to $f_{\text{high}}$ so all three bands (`Low`, `Mid`, `High`) sum with **exact phase alignment and 0.000 dB flat frequency response** at unity gain!

#### B. Zero-Delay Feedback (ZDF / TPT) State Variable Filter for DJ Sweeps
Never modulate standard Direct-Form I/II biquad coefficients rapidly—they blow up or produce zipper noise during fast DJ filter sweeps. Implement **Andrew Simper's / Vadim Zavalishin's TPT ZDF SVF**:
```cpp
// Per-sample TPT ZDF State Variable Filter (unconditionally stable under modulation)
// g = tan(pi * cutoff_hz / fs), k = 1.0 / Q
double a1 = 1.0 / (1.0 + g * (g + k));
double a2 = g * a1;
double a3 = g * a2;

double v3 = x - ic2eq;
double v1 = a1 * ic1eq + a2 * v3;
double v2 = ic2eq + a2 * ic1eq + a3 * v3;
ic1eq = 2.0 * v1 - ic1eq;
ic2eq = 2.0 * v2 - ic2eq;

double low  = v2;
double band = v1;
double high = x - k * v1 - v2;
```
- Map a single Pioneer-style **Filter Knob** $u \in [-1, +1]$:
  - $u = 0$: true bypass (crossfaded smoothly within $|u| < 0.02$).
  - $u < 0$: Low-Pass sweeping logarithmically from $20\text{ kHz} \to 180\text{ Hz}$ with gentle resonance $Q = 0.707 + 0.6|u|$.
  - $u > 0$: High-Pass sweeping logarithmically from $20\text{ Hz} \to 3.5\text{ kHz}$ with $Q = 0.707 + 0.8|u|$ + automatic makeup limiting so resonance never clips.

#### C. Tempo-Synced Echo-Out & Modulated FDN Reverb Wash
- **Echo-Out:** Stereo ping-pong fractional delay line locked to Deck A's BPM:
  $$D_{\text{samples}} = \text{round}\!\left(0.75 \cdot \frac{60}{\text{BPM}_A} \cdot f_s\right) \quad (\text{dotted-eighth } 3/4 \text{ beat — classic club DJ echo})$$
  Place a 1-pole HPF (`280 Hz`) + 1-pole LPF (`4.2 kHz`) + subtle soft saturation (`tanh`) *inside* the feedback loop (`fb = 0.56`) so each repeat gets warmer and thinner, vanishing effortlessly underneath Track B.
- **Reverb Wash:** 8-line **Feedback Delay Network (FDN)** with a Householder orthogonal feedback matrix (`H = I - (2/N) 1 1^T`), mutually prime delay lengths (30–90 ms), subtle LFO delay modulation (`0.3 Hz, ±0.4 ms`) to eliminate metallic ringing, and frequency-dependent damping (`RT60_low = 3.0 s`, `RT60_high = 1.2 s`).

#### D. Correlation-Aware Crossfade Laws & Master Bus Limiter
- **Gain Curves:**
  - For **uncorrelated signals** (Ambient/Reverb/Vocal/Highs): Equal-Power Cosine $g_A(u) = \cos(\frac{\pi}{2}u),\; g_B(u) = \sin(\frac{\pi}{2}u)$.
  - For **phase-locked correlated signals** (Beatmatched Drums/Bass): Linear Power Blend $g_A(u) = 1 - u,\; g_B(u) = u$ (or fast 1-beat bass swap).
- **Loudness Normalization (ITU-R BS.1770-4):**
  Measure each track's integrated LUFS ($L_A, L_B$) using the 2-stage K-weighting filter (high-shelf +4 dB @ 1681 Hz + RLB high-pass @ 38 Hz) with `-70 LKFS` absolute / `-10 LU` relative gating. Apply per-track gain normalization toward `-14.0 LUFS` (capped at `[ -12 dB, +6 dB ]` and headroom-limited by track true peak), plus a subtle **±2 dB local transition-window trim** so an unusually quiet intro/outro doesn't sag.
- **Master Bus Lookahead True-Peak Limiter:**
  - `4×` polyphase oversampled peak detector (catches inter-sample peaks!).
  - `5.0 ms` lookahead buffer, `0.5 ms` instant attack, program-dependent `60–180 ms` release, ceiling `-1.0 dBTP`.
  - Guarantees **zero digital clipping** and prevents Android's OEM audio HAL / Bluetooth AAC/LDAC encoders from squashing or distorting overlapping kicks!

---

## 7. Layer 4 (`npu-addon` & Resilience): Hardening Against the 12 Nightmare Edge Cases

An AutoMix engine is judged by its **worst 5% of transitions**, not its best 50%. One jarring trainwreck breaks user trust permanently. Build explicit deterministic guards for all 12 edge cases:

| # | Failure Mode | Exact Engineering Mitigation in `BitChord Mix` |
| :-: | :--- | :--- |
| **1** | **Live-drummer tempo drift** | Beat-domain master clock interpolates across `Beat This!` Fluid Beatgrid timestamps instead of assuming a single constant BPM. |
| **2** | **False endings / dramatic pauses** | Back-scan RMS envelope from `music_end`; tag any valley `< -42 dBFS` followed by `> -24 dBFS` rebound ($\ge 3\text{ s}$) as `FALSE_ENDING` and forbid exits before it. |
| **3** | **Half-time / double-time octave traps** | Evaluate $\rho$ across $\{0.5\times, 1\times, 2\times\}$; validate via beat-synchronous spectral flux autocorrelation before allowing octave-locked blending. |
| **4** | **Extreme BPM gap (`> 12%`)** | Hard-ban time-stretched beatmatching; route automatically to **Echo-Out**, **Reverb Wash**, **Vinyl Brake**, or **Hard Cut on the One**. |
| **5** | **Vocal outro colliding with vocal intro** | Stem optimizer routes to **Vocal-Carry** (hold A vocal over B instrumental), **Outro Loop Extension** (extend A's instrumental before B enters), or **Echo-Out** on A's last vocal word. |
| **6** | **Classical / Acoustic / Podcasts / Spoken Word** | Gate on `rhythmic_confidence < 0.35` or speech-classifier score → automatically select **Archetype #10 (Silence-Trimmed Segue)** or gentle **Reverb Wash**. |
| **7** | **Consecutive tracks from the same album** | Check `album_id` + `track_number == prev + 1` (and not shuffled) → automatically engage **Gapless Album Mode** (bypass AutoMix so concept albums like *Dark Side of the Moon* or *Dawn FM* stay intact, with a setting to override). |
| **8** | **Network stall / YTM DASH prefetch miss** | Strict **Deadline State Machine**: Prefetch starts at `T - 60s`. If Track B PCM isn't ready by `T - 12s`, drop stem separation (Tier 3 fast DSP). If still not ready by `T - 3s`, abort complex plan and execute clean gapless/2s crossfade once buffered—**never stall Deck A**. |
| **9** | **User seeks/skips mid-transition** | Atomic state machine transition (`MIXING → ABORTING → IDLE`): apply a `15 ms` exponential micro-fade to avoid DC pops, flush stretcher/delay/reverb buffers, release stem RAM immediately. |
| **10** | **Sample-rate & channel mismatches** | Normalize all decoded buffers (mono/stereo, 44.1/48/96 kHz, 16/24-bit) into unified stereo `float32` via `r8brain` before DSP; return to native passthrough post-transition. |
| **11** | **Bluetooth / AirPlay / Cast AV-sync lag** | Query Android `AudioTrack.getTimestamp()` to compute exact hardware output latency; drive Now-Playing UI transitions, artwork morphs, and synced lyrics from the *acoustic presentation clock*, not decode position! |
| **12** | **Thermal throttling / low RAM** | Observe `PowerManager.OnThermalStatusChangedListener` + `ActivityManager.MemoryInfo`; automatically step down `npu-addon` from Tier 1 → Tier 2 → Tier 3 before Android kills the background service. |

---

## 8. Proof That It Beats Apple Music: Objective CI Harness & Blind A/B Evaluation

You already have `tools/` and `evidence/` in `survey-sudo/bitchord-mix`! Turn them into a **continuous perceptual quality gate** so every commit to `djmix-*` is provably better, never regresses, and can be benchmarked head-to-head against Apple Music AutoMix.

### 8.1 The 50-Pair Stress-Test Suite (`tools/automix_bench`)
Build a deterministic offline renderer (running the exact same C++ `djmix-render` library via CLI/host build!) across **10 canonical transition buckets** (5 track pairs each):
1. Same-genre EDM/House (122–128 BPM, compatible key)
2. Same-BPM Pop/Hip-Hop with **incompatible keys** (tritone / minor 2nd)
3. **Vocal-to-Vocal collision** (A sings to final bar, B starts singing on beat 1)
4. **False ending** tracks (3s silence before final chorus/coda)
5. **Live-drummer Rock / Funk** (variable beatgrid, ±3 BPM drift)
6. **Half-time / Double-time** (70 BPM Trap → 140 BPM Electronic)
7. **Extreme BPM jump** (135 BPM → 88 BPM)
8. **Iconic quiet melodic intros** (solo guitar/piano intro on Track B)
9. **Acoustic / Classical / Ballad** (low beat confidence)
10. **Mixed Hi-Res Formats** (44.1 kHz Opus → 96 kHz / 24-bit FLAC)

### 8.2 Automated Objective Quality Metrics (CI Pass/Fail Thresholds)
Compute these six automated metrics on every rendered transition clip (`[t_start - 10s, t_end + 10s]`):

| Metric | Measurement Formula | Target Bar (Beats Apple Music) |
| :--- | :--- | :--- |
| **Beat Phase Error** | Median $|\Delta t_{\text{kick}}|$ between stretched A & B across overlap | **`< 8 ms`** (Zero flamming!) |
| **Sub-Bass Clash Index** | Fraction of overlap beats where both A & B `<120 Hz` RMS $> -18\text{ dBFS}$ | **`< 2%`** (Clean bass swaps) |
| **Vocal Overlap Ratio** | Ratio of simultaneous vocal stem energy $\int V_A V_B / \int (V_A + V_B)$ | **`< 0.03`** (Virtually zero vocal clash) |
| **Loudness Stability** | Std-dev of 1s short-term LUFS across transition vs surrounding track means | **`< 1.5 LU`** (No crossfade dip/spike) |
| **True-Peak Headroom** | Max 4× oversampled true peak across entire render | **`≤ -0.8 dBTP`** (Zero clipping, hard CI fail) |
| **Harmonic Dissonance** | Sethares sensory dissonance / chroma clash score over overlap | **`< 0.18`** (Drum-swap solves clashes) |

### 8.3 Blind MUSHRA A/B Protocol vs. Apple Music AutoMix
Record 20 identical track pairs through **Apple Music AutoMix (iOS 26/27)** (via digital loopback) and through **`BitChord Mix`** (loudness-matched to `-14 LUFS`), shuffle blindly, and rate 1–100 on: *(a) Rhythmic Lock, (b) Vocal Cleanliness, (c) Musical Respect / Timing, (d) Audio Fidelity / Lack of Artifacts, (e) Overall "Feels Like a Real DJ"*.

---

## 9. Concrete Implementation Roadmap for `survey-sudo/bitchord-mix`

Mapping directly onto your existing repository modules (`ae3` → `ae4` → `ae5`):

### Phase 1 — Bulletproof Core & Mastering DSP (`ae4.0`: Immediate Highest ROI)
- **`native/` & `djmix-render/`:**
  - Integrate **Rubber Band Library v4.0 (R3 Finer, GPLv2+)** + **Signalsmith Stretch (MIT)** fallback via lock-free C++ wrapper.
  - Implement the **Beat-Domain Master Clock + Closed-Loop PLL** (eliminating phase drift during tempo ramps).
  - Replace/upgrade EQ to **All-Pass-Aligned 4th-Order Linkwitz-Riley (LR4) 3-Band Isolator** + **TPT ZDF State Variable Filter**.
  - Add **ITU-R BS.1770-4 LUFS normalizer** + **4× Oversampled Lookahead True-Peak Limiter (`-1.0 dBTP`)**.
  - Add **Bit-Perfect Bypass Hand-off** outside transition windows so Hi-Res FLAC + USB DAC mode works seamlessly with AutoMix.

### Phase 2 — Neural Beatgrid & Structured Planner (`ae4.5`: Matching Apple Music's Brain)
- **`djmix-analysis/` & `npu-addon/`:**
  - Port **`Beat This!` (MIT, ONNX / LiteRT)** into `npu-addon` with Fluid Beatgrid + Straight-Grid RANSAC hybrid post-processing.
  - Add **Beat-Synchronous Multi-Feature SSM**, **False-Ending Blacklister**, **Intro Salience Detector**, and **Local Window HPCP/Tonnetz Harmonic Scorer**.
- **`djmix-core/`:**
  - Replace heuristic branching with the **Joint Discrete Optimization Planner** ($J(\theta)$ across all 10 archetypes + Variety Memory).
  - Add **Album Continuity Auto-Gating**, **3 DJ Personality Presets** (*Pure/Radio*, *Club/DJ*, *Chill*), and **Tempo-Synced Dotted-Eighth Echo-Out + FDN Reverb Wash**.

### Phase 3 — Windowed NPU Stem Surgery & Smart Flow (`ae5.0`: Decisively Surpassing Apple Music)
- **`npu-addon/`:**
  - Deploy **Tiered Lookahead Window Separation** (`30 s` tail A + `30 s` head B only): **Band-SCNet / SCNet** (Tier 1 QNN/LiteRT NPU), **RT-STT** (Tier 2 Vulkan/XNNPACK), **VAD + DSP Fallback** (Tier 3) with dynamic thermal/device auto-tiering.
- **`djmix-render/`:**
  - Implement **Bit-Transparent Residual Stem Mixer** + **Dual-Stretcher Routing** (`Drums → Short Window`, `Tonal → Formant-Preserved`).
  - Unlock **Archetype #2 (Stem Vocal-Carry)**, **Archetype #3 (Stem Drum-Swap Bridge)**, and **Archetype #4 (Instrumental Outro-Loop Extension)**.
- **`app/` & `tools/`:**
  - Ship optional **Harmonic Flow Queue Reorder** (2-opt BPM + Camelot + Energy optimizer) and an inspectable **"Mix Transition Pill"** in the Now-Playing UI (showing the chosen archetype, BPM glide, and Camelot match—turning invisible magic into a beloved signature feature).
  - Wire up the **50-Pair Offline Objective Benchmark CI** in `tools/` to guard every future release.

---

### Summary: Why This Blueprint Sets the Highest Possible Bar
Apple Music AutoMix is a phenomenal consumer feature, but it is fundamentally constrained by **DRM**, **Hi-Res exclusion**, **lack of stem-level vocal/drum surgery**, and **one-size-fits-all opacity**. By combining **`Beat This!` Fluid Beatgrids**, **non-causal 30-second NPU windowed stem separation (`Band-SCNet` / `RT-STT`)**, **residual-preserving bit-transparent stem mixing**, **Mosaikbox/MixWeaver-inspired discrete transition optimization**, and **beat-domain phase-locked Rubber Band R3 + LR4/ZDF C++ DSP**, `survey-sudo/bitchord-mix` doesn't just achieve 1:1 parity with Apple Music AutoMix—it enters a genuinely higher tier of mobile audio engineering.
