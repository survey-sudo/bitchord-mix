# BitChord AutoMix research and musical quality

> Curated AutoMix and musical-quality material from the ChatGPT research thread.
>
> Curated from the shared ChatGPT conversation: https://chatgpt.com/share/6b13fbcf-7ce0-83ec-aae6-dfe1153666f6
> Full verbatim transcript: [chatgpt-research-android-automix-dj.md](chatgpt-research-android-automix-dj.md)
> Companion document: [Agent environment and development companion](chatgpt-agent-environment-and-development.md)
>
> Turns are grouped into chapters; logistics-only exchanges, repeated recaps and
> ChatGPT's inline rich-card markup were removed. Wording of the retained answers
> is unchanged. Whole turns outside this document's scope live in the companion
> document or were omitted.

## Contents

1. [Foundation research: a next-generation AI DJ engine](#1-foundation-research-a-next-generation-ai-dj-engine)
   - [Research brief](#1-1-research-brief)
2. [The experience bar: what a consumer should expect](#2-the-experience-bar-what-a-consumer-should-expect)
   - [Consumer expectations](#2-1-consumer-expectations)
3. [vc109: forensic engineering and musical quality audit](#3-vc109-forensic-engineering-and-musical-quality-audit)
   - [The audit](#3-1-the-audit)
4. [vc94 vs vc109: where the musical character was lost](#4-vc94-vs-vc109-where-the-musical-character-was-lost)
   - [The comparison](#4-1-the-comparison)
   - [Fifteen recovery attempts](#4-2-fifteen-recovery-attempts)
5. [Back to BitChord: vc110](#5-back-to-bitchord-vc110)
   - [vc110 state](#5-1-vc110-state)
6. [vc111: current state and the app spec](#6-vc111-current-state-and-the-app-spec)
   - [Failure modes and musical verdict](#6-1-failure-modes-and-musical-verdict)
   - [App spec review](#6-2-app-spec-review)


---

## 1. Foundation research: a next-generation AI DJ engine

*The opening research brief: DJ technique, DJ automation software, Apple Music AutoMix and Music Understanding, and how to match or beat it on Android NPU hardware.*


### 1.1 Research brief

*The full research answer: competitive landscape, MIR/DSP stack, DJ planning, stems, NPU and a concrete architecture.*

> do research on: - DJ mixing techniques, DJ transitions, effects. How do they blend, mix, mashup songs. - DJ automation software, by automation I mean softwares/engines that helps AutoMix, you give songs and it can break it down, analyse, and plan even execute the mixes and mashups - Apple Music's AutoMix and Apple's Mu … *(attached: `academic-research-skills-3.24.5.zip`)*

#### Research: Building a next-generation AI DJ and AutoMix engine for Android

*Technical research, competitive analysis, music information retrieval (MIR), digital signal processing (DSP), and hardware-accelerated implementation.*

Research scope: December 2026, with the POCO F6 / Snapdragon 8s Gen 3 as the initial Android hardware target.

##### 1. Executive summary

**Building an Android AutoMix engine that competes with Apple Music's AutoMix is technically feasible.** Surpassing it in certain aspects is also a realistic engineering objective, particularly with stem-aware mixing, customizable transitions, phrase-level mashups, and intelligent playlist planning.

However, this should not be approached as an ordinary music player with a crossfade feature added to it.

It should be designed as an **autonomous, two-deck DJ engine with musical intelligence and a real-time audio rendering pipeline.**

The ideal architecture combines five disciplines:

**Music Understanding**
*Beats, downbeats, structure, key, instruments, energy*

**DJ Intelligence**
*Track selection, cue points, compatibility, transition planning*

**Source separation**
*Vocals, drums, bass, instruments*

**DSP engine**
*Time stretching, EQ, filters, effects*

**Seamless audio output**
*Sample-accurate, uninterrupted playback*

The most important findings from the research are:

- **Cue-point selection and musical phrasing matter more than fancy effects.** Recent automatic DJ research supports this conclusion.
- A single BPM and key value per song are insufficient. The engine needs time-dependent musical analysis.
- Stem separation allows substantially more sophisticated transitions than conventional EQ and volume manipulation.
- The Snapdragon NPU is best used for neural inference, not as a replacement for the real-time DSP engine.
- Expensive computations can happen ahead of playback. A consumer AutoMix player has a significant advantage over a live DJ application because it usually knows which track is coming next.
- Apple Music is a useful consumer-experience benchmark, but Algoriddim's djay and academic systems such as Mosaikbox and DJustify are arguably more useful engineering references.

The research below distinguishes documented capabilities, published research findings, and proposed engineering decisions. Performance targets are not measured POCO F6 results.

##### 2. Understanding how professional DJs actually mix

A professional DJ does not simply transition between two audio files. They manipulate multiple musical dimensions simultaneously to create the impression of one continuous performance.

###### 2.1 The fundamental musical concepts

| Concept | Meaning | Importance |
| Tempo | Speed of the song in BPM | High |
| Beat | Individual musical pulse | Critical |
| Downbeat | First beat of a bar | Critical |
| Bar | Group of beats, commonly four | Critical |
| Phrase | Musical grouping spanning multiple bars | Critical |
| Musical key | Tonal center and mode | High |
| Energy | Perceived intensity of the music | High |
| Structure | Intro, verse, chorus, bridge, drop, outro | Critical |
| Instrument activity | When vocals, drums, bass and other instruments are active | Critical for advanced mixing |
| Loudness | Perceived volume rather than raw amplitude | High |

These concepts are hierarchical. Beatmatching alone does not guarantee that two songs sound natural together.

**Musical hierarchy**

32 individual beats

8 bars of 4 beats

One 8-bar phrase

A natural unit for a DJ transition

*Illustrative 4/4 example. Not all music follows four-beat bars or eight-bar phrases.*

A DJ might perfectly synchronize two songs at the beat level but accidentally introduce the chorus of one song in the middle of the other song's verse. Technically synchronized, musically awkward.

An automated system must understand both.

###### 2.2 Beatmatching vs. phrase matching

Beatmatching involves adjusting tempo and phase so rhythmic events coincide. Phrase matching aligns larger structural changes, such as the end of an outro with the beginning of a chorus.

Poor alignment

A
B

Rhythmic and structural mismatch

Beat and phrase alignment

A
B

Beats and musical boundaries coincide

A 2018 study, *From Raw Audio to a Seamless Mix*, demonstrated a fully integrated automatic DJ system incorporating beatmatching, cue selection, equalization and multiple transition types. Its genre focus was drum and bass, so a general-purpose consumer engine must extend beyond its assumptions.

###### 2.3 Harmonic mixing

When two melodic songs overlap, their keys and chord progressions influence whether the result feels harmonious.

The Camelot Wheel is one practical representation used by DJs.

*Inner ring: minor keys. Outer ring: major keys. Neighboring keys or corresponding major/minor pairs are common starting points for compatible blends.*

For example, a track in 8A (A minor) can often blend well with 7A, 9A or 8B.

But for a sophisticated engine, Camelot compatibility should be treated as a **prior**, not an absolute rule. Local chord progressions and the actual instruments playing during the overlap are more informative than the global key alone.

##### 3. DJ transition techniques the engine should support

A truly intelligent AutoMix engine needs a repertoire of transition strategies. The algorithm should choose the technique based on the music rather than applying one preset to every pair.

| Transition | How it works | Best use |
| Crossfade | Gradual volume exchange | Ambient, slow or rhythmically ambiguous music |
| Beatmatched blend | Align tempo and beats, then overlap | Rhythmically compatible tracks |
| Phrase blend | Align musical sections before fading | Natural, almost invisible transitions |
| EQ blend | Exchange frequency bands gradually | Dance, house, pop |
| Bass swap | Exchange the dominant bassline on a downbeat | Strong rhythmic tracks |
| Filter sweep | Progressively remove low or high frequencies | Builds and breakdowns |
| Echo out | Remove the outgoing track while retaining an echo tail | Tempo or genre changes |
| Reverb wash | Dissolve the outgoing sound into ambience | Atmospheric transitions |
| Drop swap | Replace one track at a musical climax | EDM and high-energy mixes |
| Loop bridge | Repeat a compatible phrase to extend a transition | Short intros and outros |
| Vocal handoff | Remove or reduce competing vocal material | Pop, R&B, hip-hop |
| Stem mashup | Combine selected instrumental and vocal stems | Creative, extended blends |
| Hard cut | Switch immediately at a deliberate musical boundary | Incompatible tempos or dramatic changes |
| Backspin | Stylized record rewind before a switch | Performance-oriented mixing |

These build on standard DJ techniques documented by Native Instruments and other DJ training resources.

###### 3.1 Interactive transition simulation

The following illustrates the automation envelopes an engine might generate. These are conceptual visualizations, not actual audio playback or measured Apple Music curves.

Filter sweep
Drop swap

Notice that good transitions are measured in **beats and bars rather than arbitrary seconds**.

At 128 BPM, an eight-bar blend lasts 15 seconds. At 90 BPM, the same musical duration lasts approximately 21.3 seconds.

A fixed five-second crossfade cannot account for this.

###### 3.2 Effects and processing capabilities

| Effect or processor | Function in the engine |
| Three-band EQ | Prevent overlapping bass, midrange and treble conflicts |
| HPF / LPF | Gradually expose or hide spectral content |
| Beat-synced delay | Extend rhythmic or vocal tails |
| Reverb | Smooth otherwise abrupt exits |
| Compressor | Manage dynamic range where necessary |
| True-peak limiter | Prevent clipping in the summed mix |
| Time stretching | Change tempo without changing pitch |
| Pitch shifting | Adjust musical key independently of tempo |
| Looping | Extend a musically compatible section |
| Stem gain control | Manipulate musical sources independently |
| Gain normalization | Prevent sudden perceived loudness changes |

The engine should use effects sparingly by default. A sophisticated transition often sounds better when the listener barely notices that an effect was applied.

##### 4. Existing AutoMix software: competitive landscape

There are several categories of software worth investigating. Some are direct competitors, while others are valuable technical references.

Consumer experience benchmark. Automatically analyzes audio characteristics and performs unique transitions with beatmatching and time stretching.

*Proprietary · Consumer-oriented · Apple platforms*
[Official documentation](https://support.apple.com/en-us/105067)

Probably the most important commercial technical reference. Combines professional DJ processing, Neural Mix, automated transitions and the new TrackSense musical intelligence system.

*Proprietary · Professional DJ engine*
[TrackSense](https://www.algoriddim.com/tracksense)

Automatic playlist transitions combined with user-editable volume, EQ, effects and waveform-based transition points.

*Proprietary · Consumer-oriented · Customizable*
[Official feature announcement](https://newsroom.spotify.com/2025-08-19/mix-your-favorite-playlists-seamlessly-by-adding-your-own-transitions/)

Formerly Mixonset. Focuses on automatic playlist mixing, shortened songs, highlights and creative transitions without requiring DJ knowledge.

*Proprietary · Mobile · Consumer-oriented*
[Official website](https://www.offtrack.com/)

Timeline-based preparation, automated sequencing, transition editing, harmonic mixing, stem separation and export. Particularly relevant for planning an entire mix in advance.

*Proprietary · Timeline-based mixing*
[Official website](https://dj.studio/)

Mature DJ engine with intelligent mix-point selection, several automatic transition modes and an editable AutoMix timeline.

*Proprietary · Professional DJ software*
[AutoMix documentation](https://virtualdj.com/manuals/virtualdj/interface/browser/sideview/automix.html)

Capabilities verified against vendor documentation and product announcements.

###### 4.1 Comparison

| Product | Main technical reference |
| Apple Music | Automatic, unobtrusive transitions |
| djay | Professional DJ processing and musical intelligence |
| Spotify Mix | Transition customization for ordinary listeners |
| Offtrack | Automatic highlights and playlist sequencing |
| DJ.Studio | Whole-set planning and editable automation |
| VirtualDJ | Cue selection and established mixing workflows |
| Mixxx | Open-source DJ engine implementation |
| Fadr / RaveDJ | Automated mashup-oriented products |

There is no standardized public benchmark establishing that Apple Music is superior to every other automated DJ system. It is an important benchmark for the **consumer listening experience**, rather than a proven universal leader in every DJ capability.

###### 4.2 Important recent development: djay Pro 6

On **December 1, 2026**, Algoriddim introduced djay Pro 6 and its TrackSense technology.

This is especially relevant because it independently validates much of the architecture proposed in this research.

TrackSense introduces musical structure analysis, automatic cue placement, phrase synchronization, section-based live editing and an extensively redesigned AutoMix engine.

Instead of simply matching BPM, its newer system uses larger musical structures when planning transitions.

As of its announcement, djay Pro 6 was released for Mac and Windows. The existing Android application supports AutoMix, but the new TrackSense feature set should not yet be assumed to be available on Android.

That creates an interesting opportunity for an Android-first implementation.

#### 5. Apple Music AutoMix and Music Understanding

These are two related areas of investigation, but they must be treated as separate technologies until Apple documents their internal relationship.

##### 5.1 What Apple Music AutoMix actually does

Apple introduced AutoMix in June 2025 as part of iOS 26.

Apple's announcement explicitly confirms three core capabilities:

- AI-based analysis of musical audio features.
- Time stretching.
- Beatmatching.

It uses these to generate transitions tailored to consecutive songs, rather than applying a uniform fixed-duration crossfade.

Apple's support documentation also states that the feature is unavailable in the Android version of Apple Music.

###### What is known and unknown

| Capability | Evidence |
| Audio feature analysis | Confirmed |
| Beatmatching | Confirmed |
| Time stretching | Confirmed |
| Song-dependent transition selection | Confirmed |
| Exact cue-selection algorithm | Not disclosed |
| Exact neural architectures | Not disclosed |
| Explicit stem separation | Not established publicly |
| Specific EQ and FX algorithms | Not disclosed |
| Neural Engine utilization | Not established publicly for AutoMix |
| Transition ranking and scoring | Not disclosed |
| Internal use of Music Understanding framework | Not established publicly |

It is important not to confuse plausible reverse-engineering hypotheses with established facts.

##### 5.2 Apple's Music Understanding framework

This is perhaps the most valuable part of Apple's publicly available technical material.

At WWDC 2026, Apple introduced the **Music Understanding framework**, an on-device API that exposes six dimensions of musical analysis.

**Music Understanding**

*Apple's six documented analysis dimensions*

**Key**
*Time-ranged musical keys and modes*

AmCAm

**Rhythm**
*Tempo, beats and bars*

**Structure**
*Sections, segments and phrases*

**Pace**
*Perceived speed and musical intensity*

**Instrument activity**
*Presence and intensity of musical sources*

**Loudness**
*Integrated, momentary, short-term and peak*

*Illustrative feature representations based on Apple's documented API, not captured analysis results.*

The framework's session-based API accepts audio assets or a custom PCM audio provider. Developers can request individual analysis types to avoid unnecessary computation. Analysis runs locally and works offline. Results can also be serialized to JSON.

Its structure API exposes a three-level hierarchy:

- Sections
- Segments
- Phrases

Its rhythm API provides individual beat and bar timestamps, rather than only the overall BPM.

Its loudness API provides integrated loudness, 400 ms momentary loudness, three-second short-term loudness and peak information.

Its instrument activity API exposes presence ranges and time-dependent activity strengths. Instrument activity detection should not be confused with extracting the isolated audio stems themselves.

All of this is described in Apple's WWDC26 presentation.

**Primary source:** [Meet the Music Understanding framework — WWDC26](https://developer.apple.com/videos/play/wwdc2026/253/)

###### 5.3 Building an Android equivalent

Rather than attempting to reverse-engineer Apple's proprietary code, build an independent framework with equivalent analytical capabilities.

| Apple analytical capability | Proposed Android equivalent |
| Key | Chroma, local key estimation, chord analysis |
| Rhythm | Neural beat and downbeat tracker |
| Structure | Hierarchical music segmentation model |
| Pace | Onset density, rhythmic subdivision, learned energy model |
| Instrument activity | Lightweight instrument activity classifier |
| Loudness | Native BS.1770 loudness analyzer |
| Additional capability | Neural source separation |
| Additional capability | DJ cue-point suitability |
| Additional capability | Segment-level mix compatibility |
| Additional capability | Transition quality estimation |

This would not just reproduce Apple's exposed music-understanding functionality. It would add analysis specifically designed for automatic DJ performance.

#### 6. Academic research and existing open-source implementations

The field is more developed than it might initially appear. There are already academic systems addressing much of the problem.

##### 6.1 Key research papers

*2014 · IEEE/ACM Transactions on Audio, Speech, and Language Processing*
**AutoMashUpper: Automatic Creation of Multi-Song Music Mashups**

Explores phrase-level mashability, evaluating how compatible excerpts of different songs are when combined.

Relevance: a foundational reference for genuine automatic mashups rather than ordinary transitions.

[Read research](https://repositorio.inesctec.pt/items/ee22c2f1-26ac-47eb-be17-e963535d115b)

*2018 · EURASIP Journal on Audio, Speech, and Music Processing*
**From Raw Audio to a Seamless Mix**

Implements an integrated automatic DJ workflow including beatmatching, cue selection, sequencing, EQ and transitions.

Relevance: an excellent reference architecture for a first functioning prototype, although focused on drum and bass.

[Read research](https://link.springer.com/article/10.1186/s13636-018-0134-8)

*2020 · ISMIR*
**A Computational Analysis of Real-World DJ Mixes Using Mix-To-Track Subsequence Alignment**

Analyzes 1,557 real-world DJ mixes, 13,728 tracks and 20,765 transitions using musical alignment techniques.

Relevance: empirical data about actual DJ behavior, useful for learning cue placement, transition durations and musical transformations.

[Research and visualizations](https://mir-aidj.github.io/djmix-analysis/)

*2020 preprint · Subsequently published research*
**Automatic Detection of Cue Points for DJ Mixing**

Studies whether suitable transition positions can be identified within an individual track.

Relevance: cue extraction should be a dedicated subsystem, rather than simply using the first and last few seconds of a song.

[Paper](https://arxiv.org/abs/2007.08411) · [Source code](https://github.com/MZehren/Automix)

*2024 · ISMIR*
**Mosaikbox: Improving Fully Automatic DJ Mixing Through Rule-Based Stem Modification and Precise Beat-Grid Estimation**

Combines precise beat grids, automatic sequencing and intelligent stem removal. Its reported listening evaluation found that stem-aware processing improved perceived mix quality.

Relevance: one of the strongest starting points for the proposed system.

[Paper](https://repositum.tuwien.at/handle/20.500.12708/212628) · [Source code](https://github.com/robaerd/mosaikbox)

*October 24, 2026 · arXiv preprint*
**DJustify: Reason-and-Verify DJ Planning for Pop Transitions and Story-Driven Sets**

Explores joint selection of tracks, cue points and transition techniques using a propose, verify and repair approach.

Its reported listening evaluation outperformed several baselines, including Mosaikbox, on its tested pop-music transitions. It also found that cue placement explained much of the improvement.

Relevance: highly valuable for consumer music libraries containing vocal-heavy pop rather than primarily EDM.

[Read preprint](https://arxiv.org/abs/2610.33434)

###### 6.2 What the literature suggests

Taken together, these studies motivate a hybrid approach:

| Approach | Strength | Weakness |
| Traditional rules | Fast, predictable, interpretable | Can be rigid |
| Machine learning | Understands complex musical features | Requires suitable training data |
| Stem-based mixing | Avoids many musical conflicts | Computationally expensive |
| Search and optimization | Evaluates multiple possible transitions | Needs an effective scoring function |
| LLM-assisted planning | Supports flexible and contextual decisions | Latency, reliability and verification concerns |
| End-to-end neural mixing | Potential creative flexibility | Harder to control and preserve fidelity |

For a mobile application, combining machine learning, explicit constraints, DSP and candidate ranking is more practical than relying entirely on a generative AI model.

An LLM should not be responsible for generating individual audio samples or scheduling critical playback events.

#### 7. Proposed Android architecture

The app should internally resemble a compact digital audio workstation (DAW), even if the user interface resembles a conventional music player.

**Android application**
*Kotlin · Jetpack Compose · MediaSession*

**Playback and playlist controller**
*Queue · Preferences · Lookahead scheduling*

**Analysis pipeline**

PCM decoding
*CPU / MediaCodec*

Feature extraction
*CPU / NEON*

Neural inference
Qualcomm Hexagon NPU

Track analysis cache
*SQLite / binary files*

**Transition planner**

Cue generation
*Beat / phrase grid*

Candidate generation
*Mix templates*

Quality ranking
*CPU or compact NPU model*

Transition plan
*Sample-timed automation*

**Native C++ audio engine**

**Deck **
*Decode → stretch → stem gains → EQ → FX*

**Master bus**
*Summing · Gain · True-peak limiter*

**Oboe / AAudio**
*Android audio output*

The critical design principle is to separate the system into two operating domains.

| Domain | Responsibilities |
| Non-real-time | Decode ahead, ML inference, stem separation, music analysis, transition planning |
| Real-time | Consume prepared audio, apply scheduled gain and DSP automation, mix, output samples |

Neural inference must never block the real-time audio callback.

##### 7.1 Technology stack

| Component | Preferred implementation |
| Application UI | Kotlin + Jetpack Compose |
| Native audio engine | C++20 + Android NDK |
| Android integration | JNI |
| Audio output | Oboe / AAudio |
| Decoding | MediaExtractor + MediaCodec; optional alternative decoder |
| Playback lifecycle | AndroidX Media3 / MediaSession |
| FFT and DSP | Native optimized FFT, ARM NEON |
| Time stretching | Signalsmith Stretch initially |
| Alternative premium stretching | Rubber Band / licensed commercial solution |
| ML deployment | ONNX Runtime + QNN EP |
| Alternative NPU runtime | LiteRT Qualcomm delegate |
| Training and experimentation | Python + PyTorch |
| Database | Room / SQLite |
| Analysis serialization | Protobuf or compact binary arrays |
| Build system | Gradle + CMake |

C++ is preferable for the initial audio engine because of the maturity of native DSP libraries and Android audio tooling. Rust would also be viable for components such as scheduling, analysis and optimization, but introducing a second native language is not essential to achieving high performance.

##### 7.2 Why not just use ExoPlayer?

ExoPlayer is excellent for conventional playback, buffering, format support and integration with the Android ecosystem.

However, a sophisticated DJ engine requires independent control over:

- Multiple simultaneous decoded audio streams.
- Sample-accurate scheduling.
- Variable tempo and pitch.
- Multiple isolated musical sources.
- Dynamic automation curves.
- Effects routing.
- Shared master clock.
- Looping and musical restructuring.

Media3 can still be used for the platform-facing playback session. The custom native renderer should own the underlying mix.

Avoid running two independent conventional media players and attempting to synchronize their playback positions from Kotlin timers. That introduces timing and synchronization problems that a common audio rendering clock avoids.

Android's own low-latency guidance recommends Oboe and short, nonblocking native audio callbacks.

#### 8. Music understanding: models and algorithms

The following are practical candidates for implementing the analysis layer.

##### 8.1 Beat and downbeat tracking

**Recommended research baseline: Beat This!**

Released in 2024, Beat This! is a neural beat and downbeat tracking model intended to generalize across diverse music. Its authors reported strong accuracy without requiring traditional dynamic Bayesian network postprocessing.

Repository: [CPJKU/beat_this](https://github.com/CPJKU/beat_this)

The expected output is not simply:

```json
```

Instead:

```json
{
"globalBpm": 124.0,
"beats": [0.482, 0.967, 1.451, 1.935],
"downbeats": [0.482, 2.417, 4.353],
"meter": 4,
"confidence": 0.96
}
```

Illustrative values.

The production engine should additionally support local tempo changes, half-time and double-time interpretations, nonstandard time signatures and weakly rhythmic music.

###### Beat-grid correction

Neural beat predictions are useful, but their timestamps are not necessarily precise enough to serve directly as high-quality DJ synchronization anchors.

Add a refinement layer using:

- Spectral flux and onset detection.
- Kick and snare transient localization.
- Local periodicity estimation.
- Robust regression for constant-tempo music.
- Piecewise tempo mapping for variable-tempo music.
- Confidence-aware correction.

Do not snap every detected beat to the nearest transient: the perceived musical beat may not have a matching audible transient.

##### 8.2 Structure and phrase detection

**Recommended research baseline: All-In-One Music Structure Analyzer.**

[GitHub repository](https://github.com/mir-aidj/all-in-one)

The 2023 research system jointly estimates beats, downbeats and functional musical structure using demixed audio and neighborhood attention. It is valuable as a desktop reference implementation.

**Example structural analysis of a pop track**

*Illustrative waveform and detected section labels.*

However, directly porting All-In-One to the Snapdragon NPU may be difficult due to its model structure, custom attention dependencies and demixing requirements.

A more realistic production strategy is:

| Stage | Implementation |
| Research | Run the original high-quality model on desktop |
| Prototype | Export compatible components and test ONNX |
| Optimization | Train a compact student model |
| Mobile deployment | Use fixed-shape NPU-friendly convolutional or attention blocks |
| Refinement | Snap predicted section boundaries to confident musical anchors |

The desktop model can generate training labels and provide a reference against which the compact mobile model is evaluated.

##### 8.3 Key and chord analysis

Start with conventional MIR algorithms before introducing another neural network:

- Compute a constant-Q or suitable time-frequency representation.
- Extract chroma/HPCP features.
- Estimate local key using tonal profiles.
- Track harmonic changes over time.
- Estimate chord probabilities where useful.
- Compute harmonic compatibility for proposed overlap regions.

A song can change keys halfway through. Storing only one global key can therefore produce bad decisions.

For example, a chorus in C major might be followed by a modulated final chorus in D major. A transition that sounded good when planned against the first chorus might become dissonant against the last.

[Essentia](https://essentia.upf.edu/documentation.html) is a particularly useful C++ and Python research reference for these algorithms, although its licensing and model redistribution terms need careful review before commercial integration.

##### 8.4 Instrument activity detection

This is distinct from full stem separation.

For most transition planning, the engine only needs to know:

- Whether vocals are present.
- Whether the bassline is dominant.
- Whether percussion is active.
- Whether the musical texture is sparse or dense.
- When a source begins or stops.

A lightweight classifier predicting activity every 50–100 ms may be sufficient.

That can be substantially more economical than reconstructing isolated instrument waveforms for every song in the library.

##### 8.5 Pace and energy estimation

BPM does not accurately describe musical intensity.

A 70 BPM trap track with fast hi-hats may feel considerably more energetic than a 125 BPM ambient house track.

The proposed model should combine rhythmic density, loudness, bass and percussion intensity, spectral changes and higher-level learned musical features.

The result should be a time-varying energy representation, not simply a track-wide score.

##### 8.6 Loudness analysis

Use a deterministic implementation of ITU-R BS.1770-compatible loudness measurement.

Store integrated loudness, short-term loudness, momentary loudness and peak information.

This allows the transition planner to anticipate loudness differences, for example between a quiet acoustic outro and a heavily compressed pop chorus.

A reasonable playback starting point is approximately −14 LUFS integrated with a configurable −1 dBTP master ceiling. These are proposed defaults, not mandatory standards for all DJ mixing.

#### 9. The stem separation engine

This is one of the biggest opportunities to go beyond ordinary AutoMix.

##### 9.1 Why stems matter

Imagine transitioning between two songs with completely different basslines and both singers performing at the same time.

Conventional EQ can reduce the bass conflict, but it cannot cleanly remove the singer without also altering nearby instruments.

A stem-aware system has greater control.

**A stem-aware transition**

Start
Handoff
End

A
B

*Vocals avoid overlapping, basslines exchange at the handoff, and percussion and other instruments blend gradually.*

The result can create a transition that is perceptually much cleaner than mixing both original stereo masters at full volume.

Mosaikbox provides published evidence supporting the perceived benefit of rule-based stem removal in automatic DJ mixes.

##### 9.2 Candidate source separation models

| Model family | Primary role | Mobile considerations |
| Hybrid Transformer Demucs | High-quality four-stem reference | Heavy; requires optimization |
| MDX-Net family | Spectrogram-based separation | Potentially easier to partition |
| Spleeter | Lightweight historical baseline | Quality should be compared carefully |
| BS-RoFormer family | High-quality separation research | Complex and potentially expensive |
| Custom compact student | Production-oriented separator | Requires training and validation |

[Demucs](https://github.com/facebookresearch/demucs) separates music into vocals, drums, bass and remaining instruments. Mobile community implementations also exist, although their existence does not establish efficient NPU performance on the POCO F6.

###### 9.3 The crucial optimization: separate only what will be mixed

You do not need to separate an entire five-minute song merely to create a 15-second transition.

**Selective separation workload**

*Illustrative five-minute track with two 20-second transition windows*

Full-song separation

300 seconds
Transition-window separation

Unmodified original audio

*Audio requiring separation*

**40 s**

*Reduction in analyzed duration*

**86.7%**

Actual compute savings will depend on model padding, overlap, initialization cost and batching, but reducing the processed duration is a particularly effective optimization.

Implementation sequence:

1. Analyze the entire track using economical MIR models.
2. Identify and rank the best transition windows.
3. Separate only the windows that actually require it, with sufficient context padding.
4. Cache the isolated stems.
5. Reuse them during playback or alternative transition planning.

For an even cheaper first implementation, use two-stem vocal/instrumental separation. Four-stem separation can be reserved for advanced mixing modes.

Outside the transition, play the original stereo master. This avoids subjecting the entire track to unnecessary separation artifacts.

#### 10. The intelligent transition planner

This is the subsystem I would prioritize above developing a custom large neural model.

The planner is responsible for converting musical understanding into a musically plausible performance.

##### 10.1 Transition planning pipeline

- 01 — Analyze both tracks — Load beat grids, harmonic features, activity, structure and confidence.
- 02 — Generate candidate cue points — Find likely mix-in and mix-out regions at musical boundaries.
- 03 — Generate possible transition plans — Try different cue combinations, overlap lengths, tempo maps and transition styles.
- 04 — Reject invalid plans — Check rhythm, harmony, vocal conflict, playback constraints and required processing.
- 05 — Rank remaining candidates — Estimate musical quality, listener preference and expected transition naturalness.
- 06 — Prepare and verify — Render shortlisted transitions if resources permit; check clipping, alignment and artifacts.
- 07 — Commit and execute — Submit an immutable transition schedule to the native audio renderer.

##### 10.2 Candidate scoring

A proposed scoring function is:

S = \sum_i w_i q_i - \sum_j \lambda_j p_j

Where \(q_i\) are positive quality features and \(p_j\) are penalties.

The following interactive example shows how the initial heuristic could be configured.

**Transition scoring weights**

*Illustrative initial weights, normalized automatically. These are not empirically trained parameters.*

setWeights(old=>old.map((x,j)=>i===j?v:x))}/>

setWeights(criteria.map(c=>c.d))}>Reset weights

Penalties should include extreme time stretching, excessive truncation, audible source separation artifacts, large pitch shifts, low analysis confidence, spectral masking and competing basslines or vocal phrases.

Certain constraints should be hard limits rather than soft penalties. For example, a plan requiring audio that cannot be decoded before playback must not be executed regardless of its musical score.

##### 10.3 Choosing the right transition automatically

| Musical situation | Likely best approach |
| Similar BPM, compatible harmony, instrumental outro | Long phrase-aligned EQ blend |
| Similar BPM, competing vocals | Stem-aware vocal handoff |
| Large tempo difference | Echo exit, short cut or breakdown bridge |
| Very weak rhythmic pulse | Adaptive crossfade |
| Incompatible melodic content | Percussion-only overlap or short handoff |
| No clean outro | Loop bridge or controlled stem removal |
| Strong buildup and compatible drop | Drop swap |
| Highly compatible vocal and instrumental excerpts | Extended mashup |
| Low beat-grid confidence | Short transition without forced beatmatching |

These are starting heuristics. The candidate scoring and verification systems should be able to override them.

##### 10.4 Tempo morphing

Suppose the outgoing track is 124 BPM and the incoming track is 132 BPM.

Matching the incoming track to 124 BPM is only part of the job. The engine must subsequently bring the incoming track back toward its natural tempo without making the change sound disruptive.

**Example tempo morph**

*Illustrative tempo trajectory. Real automation should be continuous and maintain beat-phase coherence.*

The relevant speed ratio is:

r(t)=\frac{\text(t)}{\text(t)}

A value of 1.05 means the source is played approximately 5% faster while maintaining its pitch.

Initial heuristics could prefer stretching within roughly ±6%, allow larger changes only after quality checks, and choose a different transition when stretching would be excessive. Those thresholds require listening-test validation.

For variable-tempo music, use a monotonic beat-to-beat time mapping rather than relying on a single BPM ratio.

##### 10.5 Playlist sequencing

When users allow reordering, the system can go beyond planning each adjacent transition.

Represent the playlist as a directed weighted graph.

- A
- B
- C
- D
- E
- F

*Illustrative candidate graph. Edge weights represent predicted transition quality, not actual measurements.*

Apply beam search or another constrained optimization method to find a good route through the playlist.

The objective can include an intended energy trajectory, artist diversity, genre compatibility, transition quality, and user preferences.

Keep playlist reordering optional. When the user expects a specific sequence, optimize the transitions without changing track order.

#### 11. Going beyond transitions: automatic mashups

A true mashup should not be treated as a particularly long crossfade.

It is a distinct arrangement problem.

**Automatic mashup example**

Track A · 120 BPM
Track B · 126 BPM
Generated mashup · 124 BPM

- #0D9488
- #7C83DA

Vocals from track A
Instrumental arrangement from track B

An automatic mashup engine should:

1. Identify compatible phrases in both songs.
2. Estimate the harmonic compatibility across corresponding bars.
3. Select isolated musical sources.
4. Align downbeats, phrase boundaries and tempo.
5. Apply bounded pitch adjustments if necessary.
6. Construct a shared arrangement.
7. Verify audio clarity and musical coherence.
8. Execute or export the resulting mashup.

AutoMashUpper is an important foundation for the segment-selection component. Modern stem separation substantially expands the possible arrangement choices compared with early mashup systems.

An advanced implementation can also support vocal teasers, chorus-to-chorus blends, instrumental overlays and alternating hooks.

These features should be opt-in: users listening to a regular album may not want songs shortened, rearranged or creatively modified.

#### 12. Hardware acceleration: POCO F6 and Snapdragon 8s Gen 3

##### 12.1 Target device

**Snapdragon 8s Gen 3**

*4 nm fabrication process*
*ARM Cortex-X4, A720 and A520 CPU architecture*
*Adreno 735 GPU*
*Qualcomm Hexagon processor*

Xiaomi confirms these processing components in its official device specifications.

This is a suitable initial target for an ambitious mobile music intelligence engine. However, the presence of a Hexagon NPU does not guarantee that arbitrary PyTorch or ONNX models can run efficiently on it.

Software compatibility is just as important as the hardware's theoretical processing capabilities.

##### 12.2 What should run where?

**CPU — ARM / NEON**

*Deterministic signal processing and time-critical audio tasks.*

**NPU — Qualcomm Hexagon**

*Neural inference, subject to model compatibility and measured performance.*

**GPU — Adreno**

*Graphics and selected workloads where GPU performance proves advantageous.*

The NPU is not an ideal destination for every operation. For example, a low-order IIR filter processing a small block of samples is usually more appropriately executed directly on the CPU than dispatched through a neural inference runtime.

##### 12.3 Available NPU frameworks

| Runtime | Advantages | Verdict |
| Qualcomm AI Engine Direct / QNN | Native access to Qualcomm acceleration | Primary low-level target |
| ONNX Runtime QNN EP | ONNX workflow, hardware backend integration | Recommended first implementation |
| LiteRT Qualcomm delegate | Android-focused alternative | Evaluate alongside ORT |
| NNAPI | Older cross-device abstraction | Avoid as a new foundational dependency |
| CPU execution provider | Reliable fallback | Mandatory |
| GPU inference | Alternative acceleration | Benchmark case by case |

ONNX Runtime's QNN Execution Provider supports Qualcomm Snapdragon devices on Android. Android's NNAPI was deprecated starting with Android 15, making it a poor choice for a new long-term architecture.

Documentation:

- [ONNX Runtime QNN Execution Provider](https://onnxruntime.ai/docs/execution-providers/QNN-ExecutionProvider.html)
- [LiteRT Qualcomm NPU integration](https://developers.google.com/edge/litert/android/npu/qualcomm)
- [Qualcomm AI Hub Models](https://github.com/qualcomm/ai-hub-models)

##### 12.4 Model deployment pipeline

- PyTorch research model — Train or obtain a suitable model
- ONNX export — Replace unsupported operations where necessary
- Graph optimization — Static shapes and compatible operators
- Quantization — Calibrate using representative music inputs
- QNN compilation — Target a supported HTP backend
- Accuracy validation — Compare against original model outputs
- Physical-device profiling — Verify offload, latency, power and thermals
- Android deployment — Cache compiled artifacts and support fallbacks

###### Specific engineering considerations

QNN's documented limitations include restrictions on dynamic input shapes and supported ONNX operations. Quantized execution is a major supported route, but exact precision and operator support depends on the SDK, execution provider and device.

For audio models, that means:

| Challenge | Solution |
| Variable song duration | Fixed-size overlapping inference windows |
| Complex-valued operations | External CPU processing or real-valued representations |
| Unsupported attention operators | Rewrite or distill the model |
| Dynamic tensor shapes | Pad and mask fixed-size inputs |
| Quantization quality loss | Representative calibration and mixed precision where supported |
| Graph compilation overhead | Reusable sessions and compiled context caching |
| Memory transfers | Reuse tensors and minimize CPU–NPU copies |
| Silent CPU fallback | Inspect graph partitioning and profile actual execution |

An important detail: successfully loading a model with the QNN provider is not proof that the whole model is executing on the NPU.

During development, test with CPU fallback disabled where supported, inspect the assigned graph operations and collect provider profiling data.

##### 12.5 Illustrative QNN deployment configuration

A simplified Python-side development example:

```python
import onnxruntime as ort

options = ort.SessionOptions()

options.add_session_config_entry(
"session.disable_cpu_ep_fallback", "1"
)

session = ort.InferenceSession(
"music_analysis_quantized.onnx",
sess_options=options,
providers=[
(
"QNNExecutionProvider",
{
"backend_path": "libQnnHtp.so",
"profiling_level": "detailed",
},
)
],
)
```

This is a configuration pattern, not an independently tested POCO F6 implementation. Production Android deployment requires compatible native runtime libraries, the appropriate QNN SDK components, supported firmware and a correctly packaged ARM64 build.

The final app should enable a controlled fallback strategy rather than refusing to play music when an accelerator is unavailable.

##### 12.6 Model compression priorities

For this project, prioritize optimization approximately in this order:

| Optimization | Expected importance |
| Avoid unnecessary inference | Very high |
| Analyze ahead of playback | Very high |
| Separate only needed transition windows | Very high |
| Reuse analysis and inference sessions | High |
| Distill large models | High |
| INT8 / INT16 quantization | High |
| Optimize graph operators | High |
| Hardware-specific kernel tuning | Medium to high |
| More aggressive model compression | Model-dependent |

The most effective optimization is frequently eliminating computation that does not contribute to audible quality.

#### 13. Real-time audio quality and DSP implementation

Matching Apple's perceived audio quality requires more than good transition planning. Poor time stretching, clipping, synchronization errors and clicks can ruin an otherwise excellent mix.

##### 13.1 Time-stretching libraries

| Library | License / availability | Role |
| Signalsmith Stretch | MIT | Preferred initial integration |
| Rubber Band | GPL or commercial license | High-quality comparative baseline |
| SoundTouch | LGPL/commercial options | Simpler alternative |
| élastique | Proprietary | Potential commercial-grade option |

Signalsmith Stretch provides a native C++ implementation for independent pitch shifting and time stretching. Rubber Band is another established high-quality option.

Relevant repositories:

- [Signalsmith Stretch](https://github.com/Signalsmith-Audio/signalsmith-stretch)
- [Rubber Band](https://www.breakfastquay.com/rubberband/)

Do not select a time-stretching library solely based on CPU usage. Conduct blind comparisons involving vocals, drums, sustained notes, acoustic music and heavily compressed electronic music.

##### 13.2 Sample-accurate rendering

At a 48 kHz output sample rate:

| Audio buffer | Duration |
| 128 frames | 2.67 ms |
| 192 frames | 4.00 ms |
| 256 frames | 5.33 ms |
| 512 frames | 10.67 ms |
| 1,024 frames | 21.33 ms |

A simplified output callback would resemble:

```cpp
DataCallbackResult AudioEngine::onAudioReady(
AudioStream* stream,
void* audioData,
int32_t numFrames
) {
auto* output = static_cast(audioData);

deckA.render(bufferA, numFrames);
deckB.render(bufferB, numFrames);

mixer.process(
bufferA,
bufferB,
output,
numFrames,
masterSamplePosition
);

masterSamplePosition += numFrames;

return DataCallbackResult::Continue;
}
```

The actual implementation must use preallocated buffers and ensure that all called processing functions are bounded and real-time safe.

No file access, allocations, mutex waits, network calls or ML inference should occur in this callback.

##### 13.3 Crossfade mathematics

A useful starting point is an equal-power crossfade:

g_A(x)=\cos\left(\frac\right)

g_B(x)=\sin\left(\frac\right)

Where \(x\) represents progress through a transition from 0 to 1.

**Linear vs. equal-power crossfade**

*Dashed: linear gain. Solid: equal-power gain. Equal-power curves better maintain expected power for uncorrelated sources, but correlated audio can still produce peaks.*

A professional engine should also evaluate short-term loudness, frequency-band energy, source correlation and headroom. The ideal gain curve is dependent on the audio itself.

##### 13.4 Time-stretch quality

For crisp audio, pay particular attention to:

- Preservation of drum transients.
- Stereo image coherence.
- Avoidance of phasey or metallic vocals.
- Formant preservation during significant pitch changes.
- Smooth variation in stretching ratios.
- Latency compensation between parallel processing paths.

Whenever a song is not being stretched, shifted or otherwise processed, bypass unnecessary DSP.

Internally, use floating-point audio and avoid repeatedly encoding and decoding lossy intermediate files. Preserve the original stereo master wherever possible.

##### 13.5 Audio quality versus battery usage

A conventional always-on low-latency configuration is not automatically the most efficient choice for a music player.

Since AutoMix generally operates with advance knowledge, larger buffers and ahead-of-time rendering may provide equal audible results with better power efficiency.

Use low-latency operation when interactive DJ control or scrubbing requires it. For passive playback, benchmark more power-efficient buffer configurations.

#### 14. Lookahead scheduling and pre-rendering

This may be the most significant practical advantage an Android consumer AutoMix application has over a traditional live DJ setup.

The application already knows the current track and usually knows which tracks are queued.

**Background computation during playback**

Track A playing
Track B

Analyze B

Plan

Ready

Now
Transition

*Conceptual scheduling timeline, not a measured processing duration.*

I would implement three execution modes.

| Mode | Behavior |
| Live render | Apply the planned transition using the two-deck DSP engine |
| Pre-rendered | Prepare the complete transition in advance and play the resulting audio buffer |
| Hybrid | Precompute expensive stretching and stems, but retain real-time gain and FX control |

**Hybrid mode is the strongest default candidate.**

When a user presses Next unexpectedly, however, an expensive planned transition may no longer be usable. The system must have an inexpensive emergency transition strategy that never interrupts playback.

##### 14.1 Memory and storage calculator

Caching entire separated libraries as uncompressed float32 PCM would quickly consume excessive storage.

**Stem cache size estimator**

Number of tracks

Separation per track s

Sample rate

Number of stems

PCM representation

*Estimated uncompressed stereo storage*

** GB**

*Per track: 0 MB. Excludes metadata and padding.*

Use a bounded least-recently-used disk cache and keep only the necessary audio windows in RAM.

Analysis metadata can be cached much more aggressively than reconstructed audio because it is significantly smaller.

#### 15. Recommended engine data model

A clean data model is important because all models, DSP components and future features will depend on it.

##### Track analysis

```typescript
interface TrackAnalysis {
trackId: string;
analysisVersion: string;
duration: number;

rhythm: {
bpm: number;
beats: number[];
downbeats: number[];
tempoMap: TempoAnchor[];
confidence: number;
};

structure: {
sections: Section[];
segments: TimeRange[];
phrases: TimeRange[];
};

harmony: {
globalKey: string;
localKeys: TimedKey[];
chromaFeatures: number[][];
};

activity: {
vocals: number[];
drums: number[];
bass: number[];
other: number[];
};

energy: number[];

loudness: {
integratedLUFS: number;
shortTermLUFS: number[];
truePeakDb: number;
};

cueCandidates: CuePoint[];
}
```

##### Transition plan

```json
{
"version": 1,
"outgoingTrack": "track_a",
"incomingTrack": "track_b",

"technique": "stem_aware_phrase_blend",

"outgoingCueSeconds": 180.0,
"incomingCueSeconds": 15.0,

"transitionBars": 8,
"masterBpm": 124,

"automation": {
"outgoingVocals": [[0, 1], [0.4, 0]],
"incomingVocals": [[0.6, 0], [1, 1]],

"outgoingBass": [[0, 1], [0.5, 0]],
"incomingBass": [[0.5, 0], [1, 1]]
},

"requiresStems": true,
"predictedQuality": 0.93,

"fallback": "phrase_aligned_eq_blend"
}
```

These are illustrative data structures.

The actual renderer should compile relative automation positions into sample-indexed events and account for latency from stretching, filtering, source separation alignment and output buffering.

This also creates a useful product opportunity: save the transition plan as a small, editable object without exporting a permanently modified audio file.

#### 16. Product features that could surpass Apple Music

Technical superiority and consumer experience are different things. A powerful system with a complicated DJ interface would not necessarily be a better AutoMix product.

The proposed app could provide several modes without forcing users to learn DJing.

**Seamless**

Natural transitions. Preserve most of each song and avoid noticeable effects.
*Direct Apple Music AutoMix competitor.*

**DJ Mode**

Longer musical blends, EQ swaps, tempo morphing and occasional tasteful effects.

**Mashup Mode**

Stem-level rearrangement, vocal overlays and creative combinations.

**Highlights**

Shortened songs emphasizing hooks and choruses, with musically appropriate transitions.

**Smart Set**

Automatically arrange the playlist to create an intended musical energy trajectory.

Additional differentiators could include offline operation, visual transition previews, alternate transitions, beat-grid correction, adjustable creativity, and personalization based on which transitions a listener likes or rejects.

The user should also be able to protect particular tracks from truncation or modification.

#### 17. Evaluation: proving whether it is actually better

You cannot credibly claim Apple Music parity merely because your app performs beatmatching and stem separation.

The project needs repeatable musical quality, audio quality and hardware-performance evaluations.

##### 17.1 Suggested benchmark targets

These are proposed acceptance criteria, **not existing measured device results**.

| Metric | Initial engineering target |
| Audio dropouts | Zero during controlled one-hour playback tests |
| Internal scheduled event precision | Within one output sample |
| Residual beat alignment error | Median under 10 ms on confidently tracked rhythmic sections |
| Real-time callback processing | p99 below 50% of available callback duration |
| Neural analysis throughput | At least 10× real time for the lightweight analysis pipeline |
| Full four-minute analysis | Under 24 seconds at that throughput |
| Selective stem preparation | Complete before the scheduled transition |
| True peak | At or below configured ceiling |
| Unexpected playback interruptions | Zero |
| Music quality | Non-inferior to Apple AutoMix in controlled listening tests |
| Sustained thermal performance | No audio interruption under throttling |

Sample-accurate internal scheduling does not imply that all musical beat predictions are sample-accurate. Those are separate metrics.

##### 17.2 Real-time factor

ML throughput is often better expressed as a real-time factor rather than raw inference latency.

RTF=\frac{\text}{\text}

**Inference throughput calculator**

Audio durationm s

Processing speed relative to real time

*Processing time*

** s**

*Real-time factor*

*Hypothetical throughput. Actual performance must be measured separately for each model and accelerator.*

##### 17.3 Listening test design

Use identical, legally available track pairs wherever possible, and compare:

| System | Purpose |
| Gapless playback | No-transition reference |
| Fixed equal-power crossfade | Basic baseline |
| Beatmatched EQ blend | Traditional DJ baseline |
| Apple Music AutoMix | Consumer-quality reference |
| djay AutoMix | Established DJ-software reference |
| Mosaikbox | Research baseline |
| Proposed engine | Experimental system |
| Professional human DJ | Quality reference |

Where different products have different allowed cue points or playback settings, report those differences rather than treating the comparison as perfectly controlled.

Measure perceived smoothness, beat alignment, musical phrasing, vocal clashes, harmonic coherence, energy continuity, audible artifacts and overall preference.

Randomize presentation, match loudness where appropriate, conceal system identity and calculate confidence intervals. Test both deliberately difficult and ordinary pairs.

The evaluation must include more than electronic dance music: pop, R&B, hip-hop, rock, acoustic tracks, K-pop, Indonesian pop, live recordings, variable-tempo music and large tempo changes.

This matters because EDM-oriented automatic mixing methods do not necessarily generalize well to a vocal-rich consumer library.

##### 17.4 Research datasets

| Dataset / project | Intended use |
| 1001Tracklists mix-to-track analysis | Real-world DJ transition behavior |
| Raveform | Beat, downbeat and music structure annotations |
| MUSDB18 / MUSDB18-HQ | Source separation evaluation |
| Harmonix Set | Beat and musical structure evaluation |
| Ballroom | Rhythmic analysis |
| GiantSteps | Tempo and key analysis |
| M-DJCUE | DJ cue-point research |
| UNMIXDB | Controlled mix alignment evaluation |

The 2020 mix-to-track study provides analysis of over 20,000 real-world transitions. Raveform, published in 2026, additionally provides detailed expert-annotated structural information for EDM tracks.

Dataset availability does not automatically grant permission to redistribute music recordings or train commercial models. Verify the terms of each dataset and its underlying audio.

#### 18. Implementation roadmap

The development order should prioritize audible results, not simply the number of implemented AI models.

- Phase 0 — Desktop research prototype — Python, reference models, offline transition rendering and reproducible listening tests. — Working automatic mixes before Android integration
- Phase 1 — Native Android audio foundation — Two decks, decoding, shared clock, Oboe output, sample-accurate scheduling, EQ and stretching. — Stable professional audio renderer
- Phase 2 — Music understanding — Beat grids, downbeats, structure, key, activity, loudness and confidence-aware metadata. — Musically aware playback
- Phase 3 — Intelligent AutoMix — Cue candidates, phrase-aligned transition templates, scoring, verification and fallbacks. — Apple-style automatic transitions
- Phase 4 — Snapdragon acceleration — Export compatible models, quantize, integrate QNN, profile actual POCO F6 execution. — Verified hardware-accelerated analysis
- Phase 5 — Stem-aware mixing — Selective source separation, vocal handoffs, bass control and transition-window caching. — Advanced transitions and mashups
- Phase 6 — Learned DJ intelligence — Train a transition ranker from DJ examples and listener preference comparisons. — Adaptive creative mixing
- Phase 7 — Production optimization — Thermal management, memory limits, device fallbacks, long-session reliability and polished UX. — Consumer-ready application

*Deliverable: *

Phase 0 is particularly important. If the team cannot produce compelling transitions offline using high-quality models and generous processing resources, hardware acceleration will not fix the underlying musical decisions.

##### 18.1 Suggested project directory structure

```text
automix/
├── android-app/
│ ├── ui/
│ ├── playback-service/
│ ├── media-session/
│ └── library/
│
├── native-engine/
│ ├── audio-io/
│ ├── decoders/
│ ├── deck/
│ ├── mixer/
│ ├── transport/
│ ├── time-stretch/
│ ├── effects/
│ └── automation/
│
├── music-understanding/
│ ├── rhythm/
│ ├── structure/
│ ├── harmony/
│ ├── energy/
│ ├── instruments/
│ └── loudness/
│
├── intelligence/
│ ├── cue-generation/
│ ├── compatibility/
│ ├── transition-templates/
│ ├── candidate-ranking/
│ ├── verification/
│ └── playlist-planner/
│
├── inference/
│ ├── qnn/
│ ├── cpu/
│ ├── gpu/
│ └── model-registry/
│
├── stems/
│ ├── separation/
│ ├── reconstruction/
│ └── cache/
│
├── research/
│ ├── reference-models/
│ ├── experiments/
│ ├── model-export/
│ ├── quantization/
│ └── training/
│
└── benchmarks/
├── audio-quality/
├── listening-tests/
├── model-accuracy/
└── android-performance/
```

#### 19. Open-source repositories to study first

These are the repositories I would prioritize for actual implementation research.

| Repository | What to investigate | Priority |
| [Mosaikbox](https://github.com/robaerd/mosaikbox) | Integrated automatic DJ pipeline and stem rules | P0 |
| [Beat This!](https://github.com/CPJKU/beat_this) | Neural beat and downbeat tracking | P0 |
| [All-In-One](https://github.com/mir-aidj/all-in-one) | Structural and metrical music analysis | P0 |
| [Oboe](https://github.com/google/oboe) | Native Android audio output | P0 |
| [Signalsmith Stretch](https://github.com/Signalsmith-Audio/signalsmith-stretch) | Pitch and tempo processing | P0 |
| [ONNX Runtime](https://github.com/microsoft/onnxruntime) | Model deployment and QNN backend | P0 |
| [Demucs](https://github.com/facebookresearch/demucs) | Source separation architecture | P1 |
| [Mixxx](https://github.com/mixxxdj/mixxx) | Production DJ engine implementation | P1 |
| [Essentia](https://github.com/MTG/essentia) | Established MIR algorithms | P1 |
| [Automix cue detection](https://github.com/MZehren/Automix) | Cue-point extraction | P1 |
| [Qualcomm AI Hub Models](https://github.com/qualcomm/ai-hub-models) | Hardware-specific model deployment | P1 |
| [Demixr](https://github.com/demixr/demixr-app) | Mobile source separation reference | P2 |

P0 denotes foundational implementation research, P1 supporting technology, and P2 exploratory references.

The idea is to learn from these implementations and reuse appropriately licensed components rather than reconstructing decades of audio engineering from scratch.

#### 20. Risks and limitations

##### 20.1 Audio source accessibility

For the first version, focus on local audio files and sources that explicitly permit decoded PCM access and audio modification.

Streaming service integrations can be a significant blocker.

Spotify's public developer policy explicitly prohibits unauthorized mixing, remixing and overlapping of Spotify content. Existing commercial DJ integrations should not be assumed to grant the same privileges to ordinary third-party developers.

Apple Music integration likewise needs to be evaluated against its permitted playback and content access APIs. Do not assume subscription playback exposes unrestricted raw audio suitable for a custom DJ renderer.

##### 20.2 Open-source licensing

There is a distinction between studying source code, linking a library, redistributing its code and redistributing trained model weights.

| Component | Licensing consideration |
| Signalsmith Stretch | Permissive MIT license |
| Rubber Band | GPL or commercial license |
| Mixxx | GPL obligations |
| Essentia | Open-source and commercial licensing considerations |
| Pretrained MIR models | Weight licenses may differ from code |
| Source separation models | Verify each checkpoint's terms |
| Qualcomm runtime | Verify native SDK redistribution terms |
| Training datasets | Verify music and annotation rights |

Commercial licensing decisions should be made before the selected components become tightly coupled to the architecture.

##### 20.3 Biggest technical risks

| Risk | Impact | Mitigation |
| Incorrect cue selection | Very high | Multiple candidates and listening tests |
| Inaccurate downbeats | Very high | Beat-grid refinement and confidence thresholds |
| Audible stretching artifacts | Very high | Compare DSP libraries and limit transformations |
| Vocal conflicts | High | Activity detection and selective stems |
| Unsupported NPU operators | High | Model rewriting and distillation |
| Excessive thermal load | High | Lookahead scheduling and adaptive compute budgets |
| Stem leakage and artifacts | High | Preserve original masters and verify transitions |
| Overly repetitive transitions | Medium | Diverse technique library and adaptive scoring |
| Unavailable streaming PCM | Potentially blocking | Local-first implementation and licensed integrations |

#### 21. Final recommended architecture

If I were implementing this project, I would start with the following combination:

**Recommended initial technical specification**

- Application — Kotlin + Jetpack Compose
- Audio engine — Native C++ / Oboe
- Beat tracking — Beat This! + grid refinement
- Structure — All-In-One reference → compact mobile model
- Harmonic analysis — Native chroma and local key analysis
- Source separation — Demucs reference → selective optimized separator
- Time stretching — Signalsmith Stretch
- DJ planning — Mosaikbox-inspired rules + candidate search
- Advanced planning — DJustify-inspired verification and ranking
- NPU acceleration — ONNX Runtime QNN / HTP
- Execution — Hybrid precomputed and real-time DSP
- Audio sources — Local, permitted audio files
- Operation — Offline-first

I would **not** initially train a large end-to-end AI DJ model. Instead, use specialist music analysis models and a deterministic DJ engine, then add learned ranking once there are sufficiently good training examples and meaningful listening-test results.

The three academic references that matter most for this architecture are Mosaikbox for integrated stem-aware automation, DJustify for flexible transition planning, and All-In-One for comprehensive musical analysis.

The most important commercial references are Apple Music AutoMix for effortless listening, Apple's Music Understanding framework for the analysis API, and Algoriddim's newly introduced TrackSense for phrase-aware professional DJ intelligence.

##### Research limitations

I inspected the uploaded `academic-research-skills-3.24.5.zip`, including its Deep Research skill, and applied its general approach of scoping, evidence gathering, cross-source synthesis and critical assessment. This report is a targeted technical literature and engineering review, not a completed systematic review or execution of its full multi-agent pipeline.

Apple's private algorithms are unavailable. The proposed architecture is an independent implementation based on public documentation and research. No models were compiled or physically benchmarked on a POCO F6 during this research, and the proposed performance targets and relative product quality remain to be validated.

##### Conclusion

The opportunity is considerably bigger than simply bringing Apple Music AutoMix to Android.

With a well-designed music understanding layer, precise native audio processing, selective stem separation, phrase-aware transition planning and efficient use of the Snapdragon NPU, the application could become an **autonomous DJ engine disguised as an everyday music player.**

The hardest problem is not how to fade two tracks together, nor is it how to run an AI model on a phone.

It is determining **which parts of two songs should be combined, when they should meet, which musical elements should remain audible, and how the resulting arrangement should evolve**.

Solve that problem first. The hardware acceleration and audio engineering should then make those musical decisions execute reliably, efficiently and transparently.


---

## 2. The experience bar: what a consumer should expect

*The listening contract that any AutoMix implementation has to meet.*


### 2.1 Consumer expectations

*What the player should feel like, and the decisions that must never sound accidental.*

> as a consumer, what can and I should expect?

As a consumer, you should expect **a music player that feels like having a genuinely competent DJ who knows your entire music library**, rather than a music player with a fancy crossfade.

You shouldn't need to understand BPM, musical keys, stems, or DJ techniques. All of that complexity should happen behind the scenes.

##### 1. Every transition should feel intentional

Depending on the songs, the engine should make fundamentally different decisions.

**Seamless blending**

You hear the next song gradually emerge from the current one. Sometimes you won't even realize that the song has changed until the new singer comes in.

**Perfectly synchronized beats**

Drums from two different songs sound as though they belong to the same production, without awkward double kicks or rhythmic stuttering.

**Natural vocal handoffs**

Instead of hearing two singers competing, one singer finishes their line while the next song's instrumental gradually takes over.

**Unexpected mashups**

The vocals of your current song continue over the instrumental of the next song. For a moment, you're listening to a unique version that doesn't exist on any streaming platform.

**Satisfying drops**

One song builds anticipation, but the drop belongs to the next song — deliberately synchronized for maximum impact.

**Tasteful effects**

Echoes, reverbs, filters and instrumental loops help bridge songs that otherwise wouldn't fit together naturally.

##### 2. Imagine an actual listening experience

Suppose you're listening to a playlist of pop and dance music.

**Levitating**

*Dua Lipa*

*Approaching transition*

*Behind the scenes*

Outgoing vocals
Incoming instrumental

Synchronizing rhythm, gradually exchanging instruments and preparing a vocal handoff.

**Blinding Lights**

*The Weeknd*
[Up next]

*Hypothetical creative transition, not an actually rendered or validated mix of these songs.*

You don't press anything. You don't configure anything. The engine independently decides whether a blend, mashup, short handoff or another technique sounds best.

##### 3. Different listening modes

I'd expect the application to offer something like this:

*Conceptual product modes, not measured capabilities.*

Seamless should be the everyday default. Mashup should be something you deliberately enable when you want a more adventurous listening experience.

##### 4. What should be better than Apple Music?

| Experience | Apple AutoMix | Proposed app |
| Intelligent transitions | Yes | Yes |
| Beatmatching | Yes | Yes |
| Automatic tempo adjustment | Yes | Yes |
| Independent vocal manipulation | Not publicly established | Planned |
| Instrumental mashups | Not an exposed feature | Planned |
| Different DJ styles | Not exposed | Planned |
| Adjustable creativity | Limited | Planned |
| Intelligent playlist reordering | Not an exposed AutoMix feature | Planned |
| Transition previews and alternatives | Not exposed | Planned |
| Local music support | Platform-dependent | Core feature |
| Android-first implementation | No AutoMix support | Core feature |
| Offline music analysis | Internal behavior not established | Core feature |

These are opportunities for differentiation, not claims about a finished application.

##### 5. Performance expectations on your POCO F6

From a consumer perspective, you should barely notice that AI is running.

| Action | Desired experience |
| Press Play | Immediate playback |
| Add a new song | Automatically analyzed in the background |
| Play an analyzed playlist | Transitions ready without waiting |
| Turn off the screen | Mixing continues |
| Disconnect from the internet | Local music mixing continues |
| Skip a song | Immediate, graceful handoff |
| Use Bluetooth earbuds | Uninterrupted listening |
| Revisit a playlist | Reuse previous analysis |
| Listen for several hours | No excessive heating or battery drain |
| Encounter incompatible songs | Graceful transition instead of a forced mashup |

The NPU should be an invisible implementation detail. You shouldn't have to manage model execution, acceleration settings or processing queues.

These are reasonable product goals, although actual battery usage, analysis speed and thermal performance still require physical device testing.

##### 6. What you should NOT tolerate

Even if an application markets itself as an AI DJ, the following would indicate a poor implementation:

- Every transition sounds the same.
- Singers awkwardly overlap.
- Vocals sound robotic or metallic.
- Songs are excessively sped up or slowed down.
- Music sounds noticeably worse than ordinary playback.
- Effects are applied just for the sake of using effects.
- Songs are abruptly cut before satisfying musical moments.
- Playback stutters because the AI is analyzing something.
- The phone becomes unusually hot during normal listening.

Importantly, sometimes **the best transition is no elaborate transition at all**. A competent engine should know when to leave the music alone.

##### 7. What is realistically achievable?

Highly achievable
Gapless playback, beatmatching, harmonic mixing, adaptive EQ, phrase-aligned transitions, local playback and cached music analysis.

Achievable with substantial engineering
Clean stem-aware transitions, automatic mashups, accurate structural understanding across genres, efficient NPU acceleration and Apple-level consistency.

**Ambitious research objectives**

Human-DJ-level creativity across arbitrary music, personalized musical taste in transitions, consistently convincing mashups and superior audio quality across an entire music library.

##### The ultimate expectation

The experience shouldn't merely be:

*"Oh, that's a smooth transition."*

It should occasionally make you think:

**"Wait, what the hell? These two songs actually sound amazing together."**

And eventually, ordinary music playback without intelligent mixing should start feeling a little boring.


---

## 3. vc109: forensic engineering and musical quality audit

*The audit of the vc109 technical report: architectural capability versus audible delivery.*


### 3.1 The audit

*Release evidence, why acceptance failed, and where musical judgment was replaced by validation machinery.*

> which is why I want you to debunk and break this down so much bc man it's so fucking disappointing I'm not even joking, this took me (well my agebtic ai that did the job end to end ofc) 12 hours just for the result to be insanely mid, mundane, and extremely lame I'm sooooo fucking mad. fact is that even some vc before … *(attached: `VC109_TECHNICAL_DEEP_DIVE.md`)*

#### BitChord Mix vc109 — forensic engineering and musical quality audit

I've read the technical deep dive, including the actual audition results, model inventory, native DSP architecture, planner constraints, fallback policies, and release verification.

And there is a massive discrepancy between **what this engine is architecturally capable of doing and what it has demonstrated it can actually deliver.**

The documentation describes a sophisticated DJ engine. The evidence describes an unfinished, unreliable automatic transition system.

Those are not the same thing.

My central diagnosis is that **BitChord has become increasingly sophisticated at validating, restricting, repairing, and rejecting transitions, without demonstrating a corresponding improvement in its ability to compose musically excellent transitions.**

It is entirely possible for every successive version to become more technically elaborate while becoming less enjoyable to listen to.

##### 1. The release should not have passed musical acceptance

Let's start with the numbers from its own documentation.

**vc109 actual release evidence**

- Synthetic canonical auditions
- Your actual music auditions
- Strict native DSP timing runs

*% pass rate*

*Unit tests passed*

**3,240**

*Real-song beatmatched passes*

**0**

Physical Android listening acceptance

[Unverified]

Source: vc109 technical reference, sections 29–33.

The most revealing finding is not simply that eight of twelve real-music cases failed.

**Not one of the four passing real-music cases demonstrated independently verified beatmatching.** They were either explicitly non-beatmatched or had sparse/non-applicable beat evidence.

That's extraordinarily disappointing for a project aiming to compete with Apple Music AutoMix.

Thousands of unit tests, 28 recipes, multiple inference models, native acoustic verification, a four-band DSP rack, and a sophisticated state machine — yet the retained real-song evaluation does not demonstrate a single successful beatmatched transition.

The packaging audit passed. The product acceptance did not.

##### 2. Your actual music exposes the problem

**Owner-track audition matrix**

*Transition*

*Subtle*

*Club*

*Festival*

- Key Beats — Saucin’
- Saucin’ — OXY
- OXY — BURNING UP
- BURNING UP — Key Beats

- Subtle — 2/4
- Club — 1/4
- Festival — 1/4

The real-song results come directly from the retained owner scorecard.

###### The eight failures are particularly revealing

**2**

**Rendered but failed**
*Audio was generated, but independent beat and energy checks failed.*

**6**

**Refused or failed before final render**
*No successfully audited final transition WAV.*

That is fundamentally different from an engine that produces decent mixes but occasionally has imperfections.

For half of the owner audition cases, it could not even deliver a final transition for independent evaluation.

###### What did the four successful cases actually do?

| Track pair | Mode | Technique |
| Key Beats → Saucin' | Subtle | Dub echo freeze |
| Saucin' → OXY | Club | Dub echo freeze |
| Saucin' → OXY | Festival | Loop roll drop slam |
| BURNING UP → Key Beats | Subtle | Breath crossfade |

There isn't a demonstrated successful owner-track vocal mashup, double drop, staggered stem shuffle, or beatmatched bass exchange in this scorecard.

It has a large vocabulary of DJ techniques, but very limited demonstrated musical coverage on your real tracks.

That explains why it could sound mundane despite having such impressive-sounding technical specifications.

#### 3. The fundamental architectural mistake: validation is not musical intelligence

This is the single most important distinction in the entire audit.

The engine implements six acoustic verification gates:

| Gate | Requirement |
| G1 — Phrase | Don't truncate an audible vocal phrase |
| G2 — Dual vocal | Qualifying vocal overlap ≤ 400 ms |
| G3 — Sub-bass | Prevent prolonged excessive bass overlap |
| G4 — Energy | Dip ≤ 3 LU; spike ≤ 2.5 LU |
| G5 — Kick lock | Applicable kick lag ≤ 15 ms |
| G6 — Harmony | Prevent prolonged harmonic clashes |

These are legitimate engineering checks. I would retain most of them in some form.

But look at what they actually measure.

- Is something unpleasant happening?
- Are two elements conflicting?
- Is the transition exceeding a threshold?
- Is the output technically acceptable?

**None of those questions establishes whether a transition is exciting, creative, satisfying, or even worth performing.**

A boring, technically acceptable fade can pass almost every applicable gate.

A creative transition with a deliberate buildup, temporary energy reduction, vocal interplay, or surprising rhythmic restructuring could violate several gates.

**The missing quality dimension**

Exciting but flawed
Exciting and polished
Bad transitions
Safe but boring

Risk of current approach

Target

Technical correctness →
Musical quality →

*Conceptual diagnosis, not measured musical quality scores for vc109.*

The current engine has an extensively documented system for avoiding mistakes.

What I cannot find in the documentation is an independently validated system for rewarding outstanding musical ideas.

That is a huge difference.

##### 3.1 Academic research specifically supports this diagnosis

The October 2026 DJustify research is unusually relevant to your project.

It investigated automatic mixing of vocal-heavy popular music, including the relationship between acoustic verification, cue selection and perceived transition quality.

Its blind listening experiment involved 103 respondents.

**Published transition listening scores**

*DJustify research · Mean opinion score out of 10*
- Professional human DJ
- DJustify
- DJustify with baseline cue points
- Reimplemented beatmatched crossfade
- Mosaikbox

*Results from the authors' pop-music experiment, not a universal product ranking or an Apple Music comparison.*

And here is the finding your coding agent should pay particular attention to:

When the researchers used the same mixing pipeline and repair system but substituted inferior cue points, the mean listening score fell from **5.6 to 4.8**.

Meanwhile, adding acoustic verification and repair did not produce a statistically significant improvement in average listener ratings across the tested planner variants. It did improve reliability and rescue specific audible failures.

In other words:

**Better musical decisions improved the listening experience. More verification primarily improved reliability.**

This is almost exactly the distinction BitChord needs to address.

[Read DJustify research](https://arxiv.org/abs/2610.33434) · [Listen to their audio demonstrations](https://jamie930625.github.io/djustify/) · [Source code](https://github.com/ddman1101/DJustify)

I strongly recommend listening to the demonstrations, rather than merely handing the paper to another coding agent and asking it to implement the architecture.

#### 4. Why subsequent versionCodes may keep regressing

I suspect the project is experiencing a classic optimization failure: improving a proxy metric while degrading the actual objective.

Sometimes referred to as Goodhart's law.

Your objective is:

> Make listening to a playlist feel like listening to an exceptionally well-mixed DJ set.

But the agent's operational objectives appear to include:

- Make the golden test suite pass.
- Eliminate loudness violations.
- Eliminate vocal clashes.
- Pass native execution guards.
- Reduce callback processing time.
- Enforce generation ownership.
- Prevent inappropriate fallback.
- Implement additional choreography identifiers.

All worthwhile individually. Collectively, they are not sufficient.

**A creative transition fails a technical check**

**Agent introduces a stricter constraint**

**Fewer transitions remain eligible**

**Surviving candidates become conservative, repaired or repetitive**

**Synthetic tests improve, listening experience may regress**

**Another versionCode adds more complexity**

This is a plausible regression mechanism, not a verified reconstruction of previous releases. I only have vc109's detailed report, not corresponding source snapshots and listening outputs for each earlier version.

However, it fits the documented architecture and your experience particularly well.

The agent may be systematically eliminating the interesting parts of the engine while retaining the parts that satisfy its tests.

##### 4.1 The repair loop might be repairing the music out of the mix

The documentation explicitly states that **most canonical native verdicts are repaired candidates**.

The system allows up to three surgical repair passes per candidate. These can modify gain, vocal timing, bass ownership and related choreography parameters.

Imagine an intended transition with a distinctive vocal carry and an aggressive bass exchange.

After a series of repairs, the resulting audio might have less overlapping music, less dynamic movement and less vocal carry.

Technically, the repaired result is safer. Musically, it might have lost the very reason the transition was selected.

This possibility needs testing by preserving and auditioning:

| Render | Purpose |
| Original candidate | What the planner intended |
| Repair pass 1 | First compromise |
| Repair pass 2 | Further changes |
| Repair pass 3 | Final compromise |
| Committed output | What ultimately reaches playback |

At present, there is no reported perceptual comparison between those stages.

A repair should not automatically be considered successful merely because it changes FAIL to PASS. It must preserve the intended musical character.

#### 5. The so-called music understanding layer is incomplete

There is another major discrepancy between architectural ambition and the models actually shipped.

**What vc109 actually packages**

**Nirovi INT8**
*Bundled · 7.95 MB · Beat/downbeat estimation*

**Syvenu**
*Bundled · 2.35 MB · Vocal presence*

- SCNet four-stem separator — Registered external download
- UMX vocal separator — Registered external download
- Beat This! verifier — Registered external download
- Neural structure model — Conditionally wired; weights not bundled
- Qualcomm QNN runtime — Not included in the inspected APK

Source: vc109 model inventory and APK inspection. External assets might be installed on your phone, but their availability and execution were not established in the report.

This means the verified bundled neural capabilities are principally beat/downbeat detection and vocal presence detection.

Everything else either depends on conventional DSP, external models, optional assets or additional runtime configuration.

That's a serious limitation for an engine trying to interpret musical storytelling.

##### 5.1 Detecting vocals is not understanding vocals

Consider these questions:

| Question | Vocal presence alone can answer? |
| Is a singer audible? | Approximately |
| Is the singer finishing a sentence? | No |
| Is this the main chorus hook? | No |
| Is this an ad-lib that can overlap another vocal? | No |
| Is this a call-and-response opportunity? | No |
| Would this vocal sound good over another instrumental? | No |
| Is removing the next vocal phrase musically sensible? | No |

The source does incorporate timed lyrics and breath-pocket detection, which is useful. But a 40 ms breath pocket is not automatically a musically satisfying place to remove a singer.

Knowing that vocals are present tells you very little about their role in the arrangement.

The engine needs to distinguish lead hooks, sustained notes, backing vocals, rap phrases, ad-libs, call-and-response sections and actual phrase conclusions.

Not necessarily with a massive neural model. Combining structured annotations, lyrics, phrase analysis and trained activity detectors may suffice.

##### 5.2 Musical structure is the missing foundation

The neural structure adapter exists, but its weights are not bundled. Without a usable staged model, vc109 falls back to DSP-based structure analysis.

This makes the reported failures stating **"no mode-compatible phrase geometry"** particularly interesting.

How can the engine confidently conclude that two songs have no suitable phrase geometry when its actual structure-analysis accuracy has not been demonstrated on those songs?

That may be a genuinely incompatible pair under the selected policy, but it may also be a perception failure, a candidate-generation failure or an excessively restrictive definition of valid geometry.

The planner cannot discover good combinations if its understanding of the source material is wrong.

This should be audited before another transition effect is added.

#### 6. Your Festival mode has a conceptual problem

Festival is supposed to be the ambitious, creative, high-character mode.

It promises techniques such as:

| Named technique | Intended effect |
| `DROP_SWAP` | Transfer the musical climax |
| `DOUBLE_DROP` | Synchronize two climactic arrivals |
| `STEM_MASHUP_VOCAL_OVER` | Overlay vocals on another musical bed |
| `LOOP_ROLL_DROP_SLAM` | Create rhythmic buildup before a drop |
| `CALL_RESPONSE_BASS_DRUM_TRADE` | Exchange rhythmic elements |
| `STAGGERED_STEM_SHUFFLE` | Gradually reconstruct the arrangement |
| `SPLIT_TIMELINE_LOOP_CARRY_V2` | Independently manipulate musical timelines |

But its actual design also forbids passive techniques and classic fallback. Globally, brake, tape-stop and spinback effects are prohibited.

The report says that Festival must not silently substitute a passive fade for a failed flagship plan.

The intention is understandable. The implementation policy creates a dilemma.

**Festival mode requests an ambitious transition**

**Suitable candidate available**
*Prepare, verify and execute*
Desired result

**No eligible candidate**
*Passive fallback prohibited*
Refusal or emergency handover

On your four Festival owner cases, three failed.

It is possible that some of those tracks could be mixed successfully with a different technique, different cue points, a longer preparation window or better perception. But the currently admissible portfolio did not produce such results.

##### 6.1 A professional DJ doesn't think like this

A DJ doesn't decide that every transition must be explosive just because they're playing at a festival.

They consider the journey.

Sometimes they tease the next song. Sometimes they deliberately reduce the energy before a drop. Sometimes they let a chorus finish and make a simple, perfectly timed cut. Sometimes they maintain a groove for an extended period.

The creative character comes from musical judgment and contrast.

Forcing a flagship move for every pair is not the same as making the engine more creative.

I would redefine the modes:

| Mode | Current architectural emphasis | Better objective |
| Subtle | Restricted organic techniques | Maximum naturalness |
| Club | Stronger beat and bass choreography | Continuous groove and momentum |
| Festival | Mandatory foreground technique | Maximum musical excitement |
| Mashup | Incorporated into particular recipes | Independently arranged musical combinations |

Modes should primarily alter the engine's preferences, priorities and acceptable degree of intervention.

They should not unnecessarily shrink the universe of possible good transitions.

A creative mode can still choose a simple transition if it sets up the next musical climax particularly well. The entire session matters, not just the name of its current technique.

#### 7. The beatmatching system requires an immediate forensic investigation

Let's look specifically at the Key Beats → Saucin' results.

**Independent beat discontinuity**

*Applicable beatmatched owner cases*
- Acceptance threshold
- Festival
- Club

ms

*Festival vs. threshold*

**5.3×**

*Club vs. threshold*

**44.6×**

An 802.5 ms reported discontinuity is not a minor numerical discrepancy.

At 120 BPM, a whole beat lasts 500 ms. The reported discontinuity would be equivalent to more than one and a half beats at that illustrative tempo.

This could originate from any of several issues:

- Incorrect beat or downbeat estimation.
- Half-time or double-time interpretation.
- Wrong source-region offset.
- Incorrect tempo-knot transformation.
- Stretcher latency miscompensation.
- Loop or hold clock discontinuity.
- Native probe and independent audit measuring different events.
- Independent beat tracker misinterpreting a complex rendered transition.

We cannot identify the exact cause from the aggregate value alone.

But it must be isolated. It should not be dismissed merely because internal gates passed.

##### 7.1 Internal verifier versus independent evidence

The engine's native beat-lock gate requires applicable kick lag within 15 ms.

The independent audition uses an 18 ms beat threshold.

Those are different measurements. A kick-onset lag and a global beat discontinuity are not interchangeable.

Yet this discrepancy raises a crucial engineering question:

**Does the native verifier accurately predict whether the complete rendered transition has coherent rhythm?**

The independent audit may detect errors the native verifier misses, or the audit may be incorrect in some situations.

The resolution is to inspect the waveforms and clocks, not make another blanket threshold adjustment.

For the failing pair, export the following aligned representations:

**Required beat-lock diagnostic**

*Illustrative diagnostic layout. Actual plots must be generated from the failing source and render data.*

If the source grid is wrong, fix perception. If the grid is right but mapped positions are wrong, fix geometry. If mapped positions are right but attacks are displaced, fix transport or latency compensation.

Do not attempt to repair all of these possibilities with changes to gain curves.

##### 7.2 The 3:2 bridge is being treated as a capability before its musical effectiveness is established

The engine includes a 3:2 rhythmic bridge for large tempo differences.

Mathematically, the documentation's example is valid:

86\times\frac=129

129 BPM is close to 126 BPM.

But this does not automatically make an 86 BPM song and a 126 BPM song sound good together.

Two pulses

Three pulses

*3:2 rhythmic relationships share periodic alignment points, but their individual beats do not all coincide.*

A convincing polyrhythmic transition requires selecting musically suitable layers and managing their accents. Overlapping two full stereo masters because their tempos form a rational ratio is not sufficient.

The synthetic 86 → 126 Club case reportedly passes with 717 ms discontinuity because it is classified as non-beatmatched.

That classification may be correct for the intended transition. But passing under that classification does not prove the resulting polyrhythm is compelling.

#### 8. Audio quality: there are several questionable engineering compromises

The native renderer is not trivial. There is substantial legitimate engineering work here, including preallocation, lifetime management, source-clock tracking, residual reconstruction, LR4 isolation, prepared FX and a lookahead limiter.

I would not discard all that work.

However, some of its documented choices deserve scrutiny against your desired listening quality.

##### 8.1 Pitch-changing resampling as a time-stretch optimization

The engine chooses among:

| Condition | Native transport |
| Near-unity rate | Direct transport |
| Untransposed rate within ±3.5% | Four-point Hermite resampling |
| Other eligible conditions | Signalsmith Stretch |

Source: native transport description.

The second path is particularly important.

**Ordinary resampling changes pitch when it changes playback speed.**

A pitch-preserving time stretcher is solving a different problem.

**Pitch consequences of direct resampling**

Playback rate change+%

*Pitch shift*

** cents**

*A4 reference (440 Hz)*

** Hz**

*Calculated consequence of uncompensated resampling, not a measured vc109 output.*

At a +3.5% playback rate, the pitch rises by approximately 60 cents. That is more than half of a semitone.

Now imagine two supposedly harmonically compatible tracks being processed at slightly different resampling rates.

Their original chroma and key analysis may no longer represent the actual pitches coming out of the renderer.

This could create audible tuning conflicts.

There are legitimate DJ techniques that intentionally couple tempo and pitch, so direct resampling isn't inherently wrong. But using it automatically for CPU optimization without adequately accounting for the pitch change can undermine harmonic mixing.

You should require pitch-preserving rendering for ordinary beatmatching, unless intentional vinyl-style pitch movement is part of the transition's musical plan.

Signalsmith itself provides independent time and pitch processing.

##### 8.2 Short stretch windows are a quality trade-off

The engine uses short stretcher windows and limits the hop size to 1,024 frames.

This may improve latency and processing predictability. But window size also affects how well a time-stretch algorithm handles sustained harmonic material, percussion and vocals.

Changing DSP parameters to satisfy a microbenchmark can degrade the sound.

The documentation does not demonstrate a blind listening comparison between the previous stretch configuration and the current short-window configuration.

That is a potential regression avenue worth investigating.

##### 8.3 EQ isolation is being used as a substitute for source separation

The four-band LR4 rack can redistribute frequency regions. It cannot isolate musical sources.

**Why EQ is not stem separation**

Low frequencies
High frequencies

*Schematic frequency overlap, not measured instrument spectra. Most musical sources occupy several overlapping frequency bands.*

Suppressing a frequency band to reduce a singer also modifies the other instruments sharing those frequencies.

Similarly, a bass swap using EQ cannot independently exchange the kick drum and bass guitar when their frequency content overlaps.

That's why the no-stem tier cannot be considered equivalent to a genuine stem mashup.

The report actually includes a dry canonical case labeled `STEM_MASHUP_VOCAL_OVER`.

That doesn't necessarily mean the UI misrepresents execution: the documentation explicitly distinguishes technique intent from actual renderer tier.

But it illustrates the problem.

**A musical technique can have a sophisticated name even when its actual rendering capability is much more limited.**

##### 8.4 Excessive energy protection may flatten musical dynamics

The energy gate rejects excessive dips or spikes relative to local context.

That is generally useful for unobtrusive playback. But in creative DJ mixing, deliberate energy changes are part of the arrangement.

**Different energy objectives**

Start
End

*Flat energy blend*

*Intentional build and drop*

*Conceptual curves. The creative curve could be preferable if supported by the musical arrangement.*

The issue isn't that the existing numeric thresholds are necessarily wrong.

It's that the verifier must distinguish between an **unwanted loudness hole** and an **intentional breakdown**, between a **clipping transient** and a **musically satisfying drop**.

Otherwise, energy compensation may erase part of the performance.

Clipping protection must remain strict. Artistic energy variation should be evaluated differently.

#### 9. The NPU implementation is essentially absent from the verified release

This is particularly frustrating given your original requirements.

*Target hardware*

**Snapdragon 8s Gen 3**

Qualcomm Hexagon NPU

| Capability | vc109 evidence |
| Qualcomm QNN runtime packaged | No |
| Verified QNN models | Not established |
| Actual NPU inference | Unverified |
| Verified bundled beat/vocal execution | CPU ORT, two threads |
| NNAPI | Dormant by default |
| External model execution | Not physically demonstrated |
| Sustained device performance | Unverified |

The documentation is unusually explicit:

A class called `NpuSession` does not establish NPU acceleration. No QNN or vendor NPU shared libraries were found inside the inspected APK.

So despite the architectural ambition, this isn't a demonstrated NPU-accelerated DJ engine.

It is a CPU-based implementation with conditional accelerator-related infrastructure.

But here's the more important distinction:

**Adding NPU acceleration right now would not necessarily make its mixes better.**

It could make analysis faster, enable stronger models and increase the probability that stem preparation finishes on time.

It would not automatically fix bad cue choices, poor beat grids or uninspired musical arrangements.

You need better musical intelligence and hardware acceleration, but you should measure their contributions separately.

#### 10. The runtime architecture may be preventing good transitions from ever becoming audible

Even if the planner generates an excellent transition, the actual Android execution path still has a considerable number of dependencies.

- Musical analysis — Correct models, recording identity, usable evidence
- Planning — Eligible technique, cue geometry and source anchors
- Preparation — Decoding, stems, native session construction
- Verification — Native PCM checks and bounded repairs
- Admission — Generation validity and remaining playback lead
- Takeover — Outgoing Media3 sink switches to generated mix
- Handover — Incoming Media3 sink aligns and resumes ownership

**What you actually hear**

Every stage can independently prevent the intended mix from playing.

The system is a coordinated native transition engine inserted between ordinary Media3 playback paths. It is not simply a persistent two-deck renderer controlling the entire playback session.

This design is understandable for a fork of an existing music player. It also creates substantial integration complexity.

##### 10.1 The clock and ownership burden

The implementation tracks four clocks:

- Outgoing source clock.
- Incoming source clock.
- Mix clock.
- Monotonic wall clock.

Additionally, it coordinates generations, player epochs, decoded-region identities, native session lifetimes and sink backpressure.

These are legitimate requirements, particularly when inserting generated audio into an existing playback engine.

The consequence is that a good mix can be created offline but still be rejected, delayed, misaligned or replaced during Android playback.

There is no physical-device evidence demonstrating that vc109 performs the complete path reliably.

##### 10.2 Preparation may start too late for ambitious transitions

Some relevant defaults:

| Policy | Documented value |
| Earliest conditional stem trigger | After 20% of outgoing track |
| Planless preparation deadline | 90 seconds |
| Renderer queue/preparation deadline | 45 seconds |
| Native build compute cap | 10 seconds |
| Non-renderer preparation deadline | 180 seconds |
| Commit lead | At least 6 seconds or four bars |
| Minimum arm lead | 1.5 seconds |
| Audio-critical protection | Near final 8 seconds of lead |

These are not all additive or sequential deadlines. They are separate policy budgets.

The important consequence is that an expensive stem-enhanced candidate can miss its upgrade window, leaving the already-prepared non-stem candidate to execute.

Consider a typical scenario.

**How the audible result can degrade**

Song A
Dry candidate
Stem candidate
Committed mix

Ready

Still processing

Dry mix

Commit

*Hypothetical failure timeline consistent with the documented tier-upgrade policy, not a captured vc109 execution trace.*

You might select Festival, see a stem-related technique being prepared, and ultimately hear a much less ambitious dry or EQ-based implementation.

This is why the app's selected technique is not enough evidence.

The actual committed stem mode must be inspected.

##### 10.3 Check the settings before trusting any diagnosis

The documented defaults include:

| Setting | Default |
| Smart fade | Disabled |
| DJ level | Subtle |
| Performance mode | Balanced |
| Stems | Enabled |
| Windowed stems | Enabled |
| Learn from reactions | Enabled |
| Crossfade | 0 seconds |

Existing installations can retain different values.

For a meaningful vc-to-vc comparison, these settings must be recorded and kept consistent.

Otherwise, a changed default, cached analysis, model availability, learned preference or source rendition could contribute to an apparent regression.

I am not saying this is why your installation sounds bad. I am saying the evidence required to rule it out is currently missing.

#### 11. Native performance: the strict test failed, but it may also be the wrong primary optimization target

The retained strict DSP benchmarks require a mean render time under 1.2 ms, p95 under 1.3 ms, and maximum CPU and wall times under 1.5 ms.

All three final runs fail.

**Strict DSP wall-clock timing**

*Milliseconds per 1,024-frame block*
- Run 1
- Run 2
- Run 3

ms max

*Dashed marker: 1.5 ms maximum wall-time requirement. Host measurements, not POCO F6 measurements.*

The report explicitly acknowledges that attributing the failures to VM scheduling jitter was not proven.

However, another question matters:

**Why is a consumer music player prioritizing an extremely strict native microbenchmark before demonstrating that its musical output is excellent?**

At 48 kHz, 1,024 frames represent approximately 21.33 ms of audio.

A 1.5 ms render budget is approximately 7% of that duration.

That's a substantial safety margin and may be a useful component-level engineering target. But it is not necessarily the actual deadline of the complete Android audio pipeline.

Real callback sizes, concurrent workloads, sink buffering, architecture differences and thermal conditions must all be considered.

A host-side benchmark failure doesn't establish a phone dropout. Conversely, passing the host benchmark wouldn't establish reliable phone playback.

I would avoid sacrificing stretch quality, musical complexity or stem reconstruction fidelity just to satisfy that particular host threshold.

##### 11.1 This app has an advantage that a live DJ doesn't

It usually knows what song is coming next.

Why insist on doing every expensive operation during the actual transition?

A passive consumer AutoMix engine can prepare a large portion of the output in advance.

| Processing | Recommended execution |
| Neural analysis | Ahead of playback |
| Stem separation | Ahead of playback |
| Pitch-preserving tempo warping | Ahead of playback where possible |
| Candidate rendering | Ahead of playback |
| Audio quality analysis | Ahead of playback |
| Complex FX processing | Pre-render when beneficial |
| Output consumption | Real time |
| User-triggered changes | Live renderer or prepared alternate |

The existing native renderer could be retained as both a live engine and an offline rendering engine.

For a predictable queue, it could generate a complete high-quality transition PCM buffer ahead of time. The real-time path would consume prepared audio and handle the splice or handover.

This is one of the simplest ways to reduce contention between musical quality and real-time compute limits.

Pre-rendering alone won't resolve incorrect source mapping or sink handover, but it would remove many expensive computations from the critical playback window.

#### 12. The testing strategy is rewarding the wrong behavior

This is probably the second biggest systemic problem after musical intelligence.

There are 3,240 passing unit tests.

That sounds reassuring until you compare it with the real-track results.

**What each test layer establishes**

- Unit tests — Contracts, logic, expected behavior — Reported pass
- Synthetic audio tests — Controlled signals and regression fixtures — Reported pass
- Real-song audio tests — Generalization to actual listening material — Failed
- Physical-device execution — What the installed APK actually outputs — Unverified
- Human listening tests — Whether the result sounds good — Unverified
- Older-version comparisons — Whether the product is improving — Not supplied

Older-version comparisons

The canonical suite uses seven synthetic pairs across three modes, with six additional stem-enabled combinations.

The stem-enabled cases use supplied separated fixtures. They do not demonstrate that the phone can successfully separate real songs with SCNet.

Synthetic music is valuable for testing known beat grids, offsets, gain curves, filters and renderer correctness.

It is inadequate for judging:

- Whether a chorus enters at the right moment.
- Whether a vocal carry sounds emotionally appropriate.
- Whether an instrumental overlay is musically interesting.
- Whether a transition builds anticipation.
- Whether a mashup sounds like a deliberately arranged new version.
- Whether a listener wants to replay the transition.

Your agent may be extremely competent at satisfying deterministic software requirements while having almost no feedback about any of those outcomes.

##### 12.1 The current golden suite should become a component test suite

Keep all 27 canonical cases.

But do not treat them as the primary release-quality benchmark.

There should be a separate musical-quality suite built around actual recordings. Start with your existing four tracks, expand to dozens of carefully selected pairs, and retain a separate holdout collection.

Do not optimize exclusively on the same four tracks. That would create another overfitting problem.

The golden artifact should be a **specific audible transition that is worth preserving**, not merely a JSON report containing `passed: true`.

##### 12.2 A passing mix should receive a musical-quality score

I would introduce a human-rated audition scorecard such as this:

**Proposed listening scorecard**

*Interactive example. These initial scores are illustrative, not my ratings of vc109 audio.*

/5

setRatings(old=>old.map((x,j)=>i===j?v:x))}/>

*Mean listening score*

** / 5**

GenUI.copy(axes.map((a,i)=>a.n+": "+ratings[i]+"/5").join("\n")+"\nOverall: "+avg.toFixed(2)+"/5")}>Copy scores

Hard technical safety gates should remain mandatory.

But perceptual quality must become a separately measured optimization objective.

An engine that produces safe but boring mixes should not receive a high artistic score.

##### 12.3 Measure regressions directly

When you say earlier versions were better, the engineering response should not be to make another speculative architecture change.

It should be to render and compare the same track pairs across versions.

| Comparison | What it establishes |
| Earlier best vc vs. vc109 | Whether regression exists |
| Same analysis, different planner | Whether planning regressed |
| Same plan, different renderer | Whether DSP regressed |
| Same renderer, different repair policy | Whether constraints degraded the result |
| Same render, host vs. phone | Whether Android integration degraded the result |
| Stem-enhanced vs. dry execution | Whether advanced processing contributes audible value |

This is an ablation study. Change one variable at a time.

Without it, the coding agent is effectively debugging a multidimensional system by guessing which component to modify next.

#### 13. What I would actually change in the architecture

I would not recommend another complete rewrite. There is valuable infrastructure in vc109.

Instead, restructure the responsibilities around **musical opportunity discovery**, rather than recipe execution and constraint satisfaction.

##### Current architecture, simplified

Analyze songs

Select eligible choreography portfolio

Determine placement and freeze candidate

Prepare and render

Verify, repair, reject or replan

Admissible transition

*Conceptual reduction of the documented pipeline.*

##### Proposed architecture

**Comprehensive musical perception**
*Rhythm, harmony, arrangement, vocals, hooks and dynamics*

**Musical opportunity discovery**
*Find compelling combinations of phrases, instruments and structural moments*

**Render shortlisted candidates**
*Evaluate the actual resulting audio*

**Safety verifier**
*Reject technical defects*

**Quality ranker**
*Reward compelling musical outcomes*

**Commit best available candidate**
*Retain prepared alternatives*

**Musically satisfying output**

The fundamental difference is that musical opportunities should determine techniques, rather than technique eligibility unnecessarily limiting musical opportunities.

##### 13.1 Recipes should become composable building blocks

Instead of continually adding new named transition types, create a reusable vocabulary of operations.

| Operation | Purpose |
| `WARP` | Map source beats to the target musical timeline |
| `GAIN` | Control deck or stem amplitude |
| `ISOLATE` | Select a particular musical source |
| `DUCK` | Reduce conflicting musical elements |
| `LOOP` | Extend suitable material |
| `CUE` | Begin or end a source region |
| `FILTER` | Shape spectral content |
| `ECHO` | Extend a musical tail |
| `REVERB` | Provide spatial continuity |
| `PITCH` | Intentionally adjust harmonic content |
| `SWAP` | Transfer musical ownership at an anchor |

A creative mashup could consist of a combination of these operations.

For example:

```text
Keep outgoing vocal phrase intact
Introduce incoming percussion
Align incoming bass to next downbeat
Suppress conflicting outgoing bass
Carry outgoing vocal over incoming instrumental
Release vocal at phrase completion
Reveal incoming chorus
Return incoming deck to natural tempo
```

This is an arrangement, not just an effect preset.

The existing recipe infrastructure may already support several of these operations. The necessary change is how the planner combines them, explores alternatives and evaluates the resulting arrangements.

##### 13.2 Separate hard constraints from musical preferences

| Condition | Appropriate treatment |
| Invalid source identity | Hard rejection |
| Out-of-bounds source read | Hard rejection |
| NaN or corrupted PCM | Hard rejection |
| Unsafe clipping | Hard rejection or correction |
| Incorrect runtime generation | Hard rejection |
| Resource unavailable before deadline | Execution constraint |
| Energy variation | Context-dependent |
| Vocal overlap | Context-dependent |
| Harmonic tension | Context-dependent |
| Transition length | Musical preference |
| Technique diversity | Musical preference |
| Song truncation | User preference and structural constraint |

A deliberate backing-vocal overlap is different from two competing lead singers.

A planned breakdown is different from an accidental silence.

A harmonic tension that resolves on the next downbeat is different from sustained dissonance.

The acoustic verification system should preserve those distinctions wherever the available evidence permits.

##### 13.3 Repair musical plans, not merely envelopes

When a candidate fails, the planner should consider substantially different musical solutions.

| Failure | Better repair candidates |
| Vocal collision | Re-cue, isolate vocals, use call-and-response, shorten overlap |
| Bass conflict | Reassign bass ownership or change cue |
| Energy hole | Select a stronger incoming section or alter arrangement |
| Harmonic clash | Select another phrase, remove conflicting stems, bounded pitch adjustment |
| Beat discontinuity | Re-estimate grid, correct time mapping, change technique |
| Missing phrase geometry | Broaden candidate search and inspect structural analysis |
| Separation too slow | Use a prepared alternative or cheaper vocal-only separation |

A sophisticated repair loop should be willing to abandon a bad musical idea, not simply keep lowering gains until the measurements pass.

#### 14. How to diagnose your four actual track pairs

These are the cases I would assign to the coding agent before allowing any new feature development.

| Pair | Evidence | Investigation |
| Key Beats → Saucin' | 802.5 ms and 95 ms beat discontinuities | Beat-grid accuracy, source offsets, warp mapping, rendered attacks, audit applicability |
| Saucin' → OXY | Two non-beatmatched passes, Subtle refusal | Why advanced beatmatched opportunities were unavailable; compare echo and loop-roll output |
| OXY → BURNING UP | All three modes failed | Phrase annotations, vocal activity, entry/exit candidates, geometry restrictions, actual stem availability |
| BURNING UP → Key Beats | Only breath crossfade passed | Candidate coverage, cue search, harmonic compatibility, alternative rhythmic handoffs |

**OXY → BURNING UP should be the planner's primary debugging case.**

It fails across every mode, with different refusal reasons.

That suggests the need for detailed candidate enumeration and rejection tracing rather than a single global threshold adjustment.

For every rejected candidate, export:

```json
{
"candidateId": "...",
"technique": "...",
"outgoingCue": 0,
"incomingCue": 0,
"overlapDuration": 0,
"beatGridConfidence": 0,
"phraseConfidence": 0,
"requestedStemMode": "...",
"availableStemMode": "...",
"rejectionStage": "...",
"rejectionReason": "...",
"metricsBeforeRepair": ,
"metricsAfterRepair": ,
"audioArtifact": "..."
}
```

This is a proposed diagnostic contract, not an existing vc109 output format.

The important thing is to expose the **entire rejected candidate space**, including candidates that never reach the renderer.

Otherwise, you cannot determine whether good musical opportunities were overlooked or generated and subsequently rejected.

#### 15. What to keep, rethink and stop doing

**Keep**

Native DSP infrastructure, generation ownership, safe renderer retirement, actual source identity, cached analysis, independent WAV measurement, optional stems, exact geometry and clipping protection.

These are valuable engineering foundations.

**Rethink**

Cue-point generation, structural analysis, recipe selection, hard musical thresholds, Festival eligibility, automatic energy compensation, repair strategy, pitch-changing resampling and late stem preparation.

These are the likely areas of musical degradation.

**Stop**

Treating synthetic passes as product acceptance, adding impressive technique names without audible demonstrations, optimizing host timing at the expense of untested audio quality, and releasing successive versionCodes without comparison against the previous best-sounding version.

#### 16. Recovery roadmap — before another APK release

I would give your agent a very different task from the last one.

Not "implement a better DJ engine."

Not "make all tests pass."

Not "add more advanced mixing techniques."

The next task should be a **controlled musical regression investigation**.

**Recovery acceptance checklist**

setDone(old=>old.map((x,j)=>i===j?v:x))}>

GenUI.copy(tasks.map((t,i)=>(done[i]?"[x] ":"[ ] ")+t.n+"\n"+t.d).join("\n\n"))}>Copy recovery checklist

##### 16.1 The most valuable experiment: oracle analysis

I cannot emphasize this enough.

Manually correct the beat grids, structure, cue points and vocal boundaries for the four songs.

Then feed those corrected annotations to the existing engine.

There are three particularly informative outcomes:

| Outcome | Diagnosis |
| Mix suddenly sounds excellent | Music perception was a major bottleneck |
| Mix remains boring but technically clean | Transition planning and arrangement are major bottlenecks |
| Mix still sounds broken | Investigate renderer, transport and execution geometry |

Then manually author a good transition plan and feed it directly into the native renderer.

If that renders beautifully, you know the native engine is capable of producing the desired quality. You can focus on intelligence.

If even a well-authored plan sounds mediocre, you need to investigate DSP and rendering before spending another twelve hours implementing planner intelligence.

These experiments are far more valuable than another speculative rewrite.

#### 17. Proposed release acceptance criteria

I would establish separate release gates.

| Requirement | Proposed acceptance |
| Canonical synthetic regression suite | All pass |
| Real-track transition coverage | Every supported pair receives a valid, graceful playback outcome |
| Beatmatched moves | Independently verified where applicable |
| Festival/Mashup quality | Demonstrated actual creative arrangements |
| Stem processing | Actual model execution and audible contribution verified |
| Audio fidelity | No unacceptable stretching, clipping or separation artifacts |
| Regression | No material listening regression against best prior version |
| Comparative quality | Blind preference improvement over conventional crossfade |
| Apple Music comparison | Controlled listening evaluation before claiming parity |
| Android reliability | Physical-device playback and handover verified |
| NPU acceleration | Actual provider execution and measured performance |
| Release artifacts | Audition WAVs, metrics and provenance retained |

These are proposed requirements. They should be refined using real listening data, not arbitrarily declared satisfied.

A technically safe fallback should also be reported separately from successful advanced mixing. Otherwise, fallback success will artificially inflate the engine's apparent musical coverage.

#### 18. Root-cause assessment

Based on the available evidence, this is how I would prioritize the investigation.

| Suspected root cause | Priority | Evidence strength |
| Lack of demonstrated perceptual quality optimization | Critical | Strong |
| Incorrect or inadequate musical perception | Critical | Significant indicators |
| Beat-grid or transport geometry failures | Critical | Confirmed output failures; exact cause unknown |
| Overly restrictive musical admission policies | High | Documented constraints and refusals |
| Repair-induced loss of musical character | High | Plausible; requires before/after audition |
| Missing or unavailable neural structure analysis | High | Packaging evidence confirmed; phone state unknown |
| Advanced stems not reaching committed execution | High | Plausible; device telemetry needed |
| Pitch-changing transport compromises | High | Documented implementation |
| Android sink handover problems | High | Unverified runtime risk |
| NPU acceleration not implemented in verified APK | Confirmed | Strong |
| Overfitting to canonical fixtures | High | Strong indicators, not conclusively established |
| Regression between successive versionCodes | Critical | Reported by you; historical evidence needed |

I have deliberately distinguished confirmed defects from plausible causes. The report is enough to identify serious systemic problems, but not enough to identify every faulty function or line of code.

I also attempted to access the exact GitHub source snapshot, but it was inaccessible. Installing and connecting GitHub would enable a more direct repository-level investigation, subject to repository permissions. I have not independently inspected the Kotlin/C++ implementations, heard the retained WAV files or compared earlier APKs in this audit.

#### Final verdict

I don't think your project is failing because it lacks enough technology.

It already has a huge amount of technology.

I think it is failing because the development process has prioritized **engineering sophistication without a sufficiently strong musical feedback loop**.

Your agent has built an engine that can describe, constrain, verify and execute complex DJ moves. But it has not demonstrated that it consistently knows which musical moves are actually worth performing.

And that is the entire point of the product.

The next milestone should not be vc110 containing even more models, recipes, validators or state-machine refinements.

It should be **four genuinely excellent, audibly demonstrated transitions between your four songs**, produced automatically by the engine, compared against the best previous version, and successfully reproduced on your phone.

Until that happens, another successful build is just another successful build.


---

## 4. vc94 vs vc109: where the musical character was lost

*The comparison built from the vc94 technical report, the complaint history and the fifteen post-vc94 increments.*


### 4.1 The comparison

*What vc94 did differently, from loop blends and risers to phrase-level choreography.*

> *(attached: `VC94_TECHNICAL_DEEP_DIVE.md`)*

#### vc94 vs. vc109 — where BitChord lost its musical character

This document is exactly what was missing from the previous investigation.

Comparing both technical references, I can now identify several **concrete architectural changes that could explain the regression you have been complaining about for over a week.**

Most importantly, vc94 wasn't simply a primitive crossfade engine that happened to sound good. It already contained a substantial DJ choreography system, intelligent candidate scoring, source separation, native effects, phrase isolation and two-deck rendering.

Your agents weren't starting from an inadequate foundation. They had a functioning musical foundation and subsequently replaced substantial portions of it.

##### 1. The comparison is damning

*November-era baseline*

**vc94**

**Automix v2**
*41.51 MB APK*
Your preferred listening reference

*Latest evaluated build*

**vc109**

**ClubEngine**
*51.50 MB APK*
Rejected by you

- Recipes — 20 — 28
- Application modules — 3 — 6
- Beat analysis — Beat This! — Nirovi + optional refinement
- Musical planner — Choreographer — ClubEnginePlanner
- Acoustic verification — No six-gate system — Six gates + repairs
- Preparation — PairPreparer — Multi-lane state machine
- Native DSP — DJ FX + phrase isolator — Club DSP rack + LR4
- Inference — CPU — CPU; QNN not bundled
- Retained real-song audit — Unavailable — 4/12 passed

Sources: vc94 technical reference, sections 3–9 and 12; vc109 technical reference, sections 13–22 and 31.

There is an important evidence limitation: the retained vc94 APK is verified, but its exact correspondence to the archived source snapshot is not established. Your listening preference is established by your experience, not by a controlled historical benchmark.

Nevertheless, the source differences provide much more specific hypotheses than we had before.

#### 2. The biggest discovery: vc94 already had a proper musical scoring system

This is the first component I would investigate.

The vc94 `PairScorer` used a relatively simple, interpretable weighted objective.

**Original vc94 musical scoring weights**

- Vocal clash
- Cue alignment
- Time stretching
- Harmony
- Bass
- Energy
- Recent technique repetition
- Random variation

*Source-defined weights. Their effective influence also depends on feature scaling and scoring formulas.*

The choreographer enumerated combinations of **swap beats and DJ moves**, filtered incompatible recipes, and ranked the survivors.

It also rewarded appropriate stem availability and discouraged repetitive moves.

This is important because it allows the engine to compare different musical solutions rather than simply accepting the first technically admissible one.

The vc109 documentation instead places considerably more emphasis on frozen plans, executable geometry, acoustic admission, bounded repairs and state-machine deadlines.

That does not prove vc109 lacks meaningful ranking. It does have a candidate portfolio. But it raises the question of how much influence musical ranking still has over the **final committed result**.

**vc94 emphasis**
*Documented candidate workflow*

Enumerate musical combinations

Filter and rank moves

Prepare and perform

**vc109 emphasis**
*Documented candidate workflow*

Generate portfolio

Freeze and materialize

Verify, repair, admit

The question isn't whether validation should exist. It should.

The question is whether the newer system systematically compromises the best musical candidates until an inferior but easier-to-execute candidate becomes the winner.

That is now a specific architectural hypothesis worth testing.

#### 3. Your supposedly more intelligent engine changed its primary beat tracker

This is potentially one of the most consequential regressions.

**vc94 — Beat This!**
*Primary documented beat-tracking model*

23.14 MB

**vc109 — Nirovi INT8**
*Bundled primary beat/downbeat model*

7.95 MB

*vc109 retains Beat This! as an externally downloaded verifier/refiner. Model size alone does not establish accuracy.*

The exact same Beat This! model hash survives from vc94 into vc109.

But its **role changed**.

vc94's documented analysis path directly uses Beat This!; vc109 relies on Nirovi for initial evidence, with stronger refinement triggered according to confidence and ambiguity.

This introduces a potentially serious problem: confidently incorrect beat predictions.

Suppose the new primary model detects the wrong tempo octave, incorrectly identifies downbeats, or places beats slightly off their intended positions.

If the system considers that prediction sufficiently confident, the stronger verifier may not replace it.

Everything downstream then operates on an incorrect musical map.

*A plausible failure chain requiring verification against real track analysis.*

Remember that vc109 failed both independently audited beatmatched owner cases.

Before doing anything else with the beat tracker, the agent should run **the same four recordings through Beat This! and Nirovi**, compare the resulting grids against manually checked musical anchors, and feed both analyses into the same planner.

No Android rebuild is needed for the initial comparison if the host tools can execute the same models and preprocessing.

This is a high-information experiment. It could explain more than hundreds of additional tests.

#### 4. The transition vocabulary changed more radically than it appears

vc94 had 20 recipes. vc109 has 28.

On paper, that looks like an improvement. But the number of recipes is almost irrelevant compared with what they actually do.

##### 4.1 vc94's original DJ repertoire

**Subtle — 5 techniques**

**Club — 7 techniques**

**Festival — 8 techniques**

Look at how many of these directly correspond to the experiences you've been requesting.

Loop extension. Riser drops. Filtering. Acapella riding. Sustained rhythmic manipulation. Double drops.

They were already there.

##### 4.2 vc94 even classified ordinary echo-out as Subtle

This is particularly interesting given your rage about Festival playing endless echo-outs.

In vc94:

| Technique | Original classification |
| Echo out | Subtle |
| Simple fade | Subtle |
| Filter wash + echo | Club |
| Loop extend | Club |
| Riser drop | Festival |
| Double drop | Festival |

The old catalog distinguished an ordinary echo-out from a more elaborate performance incorporating echo.

The historical source comparison also explicitly identifies a same-level choreography pool.

The new engine's retained results show `DUB_ECHO_FREEZE` succeeding as both Subtle and Club.

Your current listening report describes it occurring repeatedly in Festival as well, although the supplied vc109 owner scorecard does not independently demonstrate that particular Festival execution path.

**This is potentially a semantic regression in what DJ levels actually guarantee.**

The agent might be preserving the label *Festival* while losing the original musical meaning of Festival.

It needs to investigate every path through which a Subtle-equivalent audible result can become committed in that mode, including native variants, repaired candidates and recovery paths.

Not just blacklist a recipe name.

##### 4.3 Some expressive effects were explicitly removed

| Effect family | vc94 | vc109 |
| Brake | Selectable | Forbidden |
| Spinback | Selectable | Forbidden |
| Tape-stop family | No later blanket guard | Forbidden |
| Resonant filtering | Documented | Processing available |
| Phaser | Dedicated documented lane | Equivalent behavior needs comparison |
| Gate / rhythmic stutter | Dedicated documented lane | Equivalent behavior needs comparison |
| Pump | Dedicated documented lane | Equivalent behavior needs comparison |
| Riser | Dedicated documented lane | New harmonic/noise-riser implementation |
| Phrase isolation | Dedicated native component | Newer vocal/stem choreography |

The vc94 reference specifically warns that banning brake and spinback is a behavioral change, not a restoration of vc94.

I'm not suggesting that you necessarily want every brake or spinback restored. If you deliberately requested their removal, that preference should remain respected.

But the agent cannot claim to preserve vc94's creative vocabulary merely because the new engine has more recipes.

Replacing old DSP behavior with newer effects requires an audible equivalence or improvement test.

Otherwise, the implementation may retain impressive names while losing the particular sound that made those moves satisfying.

#### 5. The lost LoopMix behavior may be the most important regression

You've repeatedly praised vc94's sustained loops and complained about newer versions ending a mix just when it becomes interesting.

The historical comparison explicitly identifies a vc94-era **loop/phrase/bridge/straight selection ladder**.

Later versions changed how canonical plans were frozen and how straight and no-stem recovery were reached.

That's an unusually valuable clue.

A loop-based transition is fundamentally more than overlapping two audio streams for a predetermined duration.

**Sustained LoopMix arrangement**

Outgoing musical bed
Incoming song develops
Combined performance

Loop

IntroBuildDrop

*Conceptual loop carry: sustain the outgoing groove until the incoming arrangement reaches a satisfying payoff.*

The outgoing song can continue contributing rhythm or accompaniment while the incoming track develops toward its chorus or drop.

The transition lasts until the musical idea is complete.

Contrast that with:

**A short, predetermined handoff**

Outgoing song

Incoming song

Fixed handoff

*Much less room for the development and resolution of a musical idea.*

The new engine does contain `SPLIT_TIMELINE_LOOP_CARRY_V2` and `F_LOOP_CARRY`. Therefore, it would be inaccurate to say loop support was completely removed.

But implementation support is not the same as availability in the real planning and execution path.

A loop technique that almost never survives candidate selection, preparation, verification and admission is functionally absent from your listening experience.

The agent must establish:

- Whether vc94 generated more loop-based candidates.
- Whether its loop durations and release anchors differed.
- Whether vc109 rejects those opportunities or never generates them.
- Whether a loop is selected but shortened or interrupted during execution.
- Whether the incoming player takes ownership before the musical payoff.

The last two are particularly relevant to your complaint about a promising riser suddenly disappearing.

#### 6. vc94 was not actually an unconstrained engine

This corrects a possible misconception from my earlier diagnosis.

I previously suggested that vc94 might simply have been less restrictive.

The new report shows that it already enforced meaningful musical eligibility constraints.

| vc94 condition | Documented boundary |
| Pair tempo gap | Above 8% classified as incompatible |
| Beat confidence | Below 0.4 classified as incompatible |
| Default recipe beat confidence | 0.45 |
| Default minimum overlap | Two bars |
| Harmonic clash with strong vocals | Can make pair incompatible |
| Album-order playback | Can make pair incompatible |
| Ballad classification | Can make pair incompatible |

It already had per-recipe stem requirements, stretch limits, capability checks, drop preconditions and loop preconditions.

This is significant.

The newer engine is actually more ambitious in some dimensions. It supports larger tempo bridges and additional rhythmic relationships.

Yet you prefer the older engine.

That means **the answer cannot simply be removing constraints or allowing larger transformations**.

vc94 may have made better use of the opportunities that survived its existing constraints. Its candidate selection, geometry, effect envelopes and execution could have been more coherent.

The goal should be to recover that coherence, not make vc109 indiscriminately permissive.

#### 7. The stem architecture might have become less practical despite becoming more advanced

There is a small but potentially consequential detail in the vc94 comparison:

**Two-stem eligibility for C4 — Instrumental bed.**

The historical source review explicitly identifies this as a characteristic of the vc94-era planner.

This matters because an excellent DJ blend does not necessarily require four independently separated instruments from both songs.

**What a simple two-stem blend can accomplish**

Vocal A continues over instrumental B

*Illustrative arrangement requiring vocal/instrumental separation rather than full four-part control.*

You can already create convincing acapella rides, vocal handoffs and instrumental overlays using two-stem separation.

vc109 still supports vocal-first and four-stem preparation, so it hasn't necessarily lost this capability. However, recipe eligibility, preparation tiers and commitment policies have changed.

The agent needs to compare which techniques remain available under each actual stem configuration.

| Available material | Musical objective |
| Dry stereo audio | Competent traditional DJing |
| Vocals + instrumental | Vocal rides and instrumental blends |
| Four stems | Independent rhythmic and musical arrangement |

Every tier should offer meaningful musical value.

Not having stems ready should not turn Festival into a glorified next-song button.

#### 8. The new engine introduced an entire layer of execution complexity

This comparison makes the scale of the architectural changes much clearer.

**Components introduced after vc94**

- Three dedicated DJ modules — Core planning, host rendering and analysis tooling
- Frozen contract system — TransitionPlan, RenderGeometry and TransitionScript
- MixMachine — State transitions, ownership and deadline management
- AcousticMixVerifier — Six gates, native probes and bounded repair
- Three preparation lanes — Render building, fast preparation and stems
- ClubEngine DSP rack — LR4 isolation, new energy and FX processing
- Persistent DJ database — Analysis versions, history, taste learning
- Golden audition framework — Canonical and owner-track verification

None of these systems is inherently unnecessary.

But each creates another set of interactions that the agent must implement, debug, test, document and maintain.

And the newer architecture introduces more conditions under which an intended musical transition can fail to reach your headphones.

This also offers a plausible explanation for the development time.

When the agent modifies transition placement, it may now need to reconcile contracts, geometry, cached analyses, acoustic reports, deadlines, native scripts, execution descriptors and tests across several modules.

What was once a relatively localized choreography adjustment can become a cross-system engineering task.

**Your agent has increased the cost of musical experimentation.**

That's especially problematic for a project whose success depends on rapid experimentation with how things actually sound.

#### 9. Why fifteen hours can produce something worse

I now see three separate, potentially interacting forms of regression.

**Musical regression**
*Changed perception, candidate ranking, effect behavior and arrangement selection.*

**Execution regression**
*Additional preparation, admission and handover dependencies can prevent the intended performance from playing correctly.*

**Development regression**
*More interconnected systems, larger verification surfaces and historical requirements make each iteration more expensive.*

The especially destructive possibility is that the agent spends most of its time addressing execution and development complexity, while the musical regression remains unresolved.

The next version then adds more mechanisms to handle problems introduced by the previous mechanisms.

It is effectively paying interest on architectural complexity rather than improving the listening experience.

Your agent's exact time expenditure remains unknown without its execution logs, but this architecture provides a credible mechanism for those increasingly long development sessions.

#### 10. My revised ranking of likely regression sources

| Suspected regression | Priority | Evidence |
| Changed candidate selection and scoring | P0 | Documented architectural replacement |
| Beat This! changing from primary model to conditional refinement | P0 | Documented model-role change |
| Loop/phrase/bridge selection behavior | P0 | Specifically identified in historical comparison |
| Festival admitting Subtle-equivalent outcomes | P0 | Your repeated listening reports |
| Abrupt handover and loudness discontinuity | P0 | Your repeated listening reports |
| Changed native FX envelopes and signal processing | P1 | Documented renderer changes |
| Acoustic repair suppressing intended choreography | P1 | Repair architecture confirmed; audible impact unverified |
| Stem eligibility and commitment policies | P1 | Documented changes |
| Preparation deadlines discarding valuable work | P1 | Documented policies and historical complaints |
| NPU availability | P2 | Neither version demonstrates NPU acceleration |

Notice the last point.

**vc94 sounded better to you despite having no NPU acceleration whatsoever.**

That does not mean acceleration is unimportant. It means processing power is demonstrably not a prerequisite for producing the kind of mixes you enjoy.

Your newer engine shouldn't be using hardware limitations as an excuse for failing to reproduce previously achievable musical behavior.

#### 11. Should you abandon vc109 and return to vc94?

I would seriously consider a vc94-derived recovery branch rather than automatically treating vc109 as the foundation for every future release.

There are three approaches.

| Approach | Advantage | Risk |
| Continue patching vc109 | Preserves newer infrastructure | Continues accumulating complexity |
| Restore vc94 unchanged | Recovers your preferred listening reference | Loses subsequent fixes and stem improvements |
| Selectively combine both | Preserves musical character and newer gains | Requires careful integration and comparison |

**I favor the third approach, using vc94 as the behavioral authority rather than vc109 as the architectural authority.**

That is different from indiscriminately rolling everything back.

The newer engine should have to justify each behavioral replacement through demonstrable improvement.

##### A sensible recovery architecture

**Preserve from vc94**

**Retain from later builds**

**Musical recovery engine**
*Only integrate components whose benefits survive actual comparison.*

Exactly which branch should become the production base depends on the source diffs and comparative renders. I would not authorize a full rewrite or rollback based solely on these two documents.

#### 12. Four experiments instead of another fifteen-hour implementation marathon

The agent doesn't need another 30-page roadmap. It needs experiments capable of disproving its assumptions.

| Experiment | Hold constant | Change | Question answered |
| A — Perception | Planner and renderer | Beat This! vs. Nirovi analysis | Did musical perception regress? |
| B — Planning | Analysis and renderer | vc94 vs. vc109 musical decisions | Did choreography selection regress? |
| C — Rendering | Musical plan and audio | Old vs. new DSP behavior | Did execution sound regress? |
| D — Admission | Candidate and source regions | Preparation and verification policies | Are good moves being rejected or compromised? |

Where old and new contracts are incompatible, use a minimal comparison adapter or compare equivalent neutral musical instructions. Do not build another abstraction framework merely to perform the experiment.

The four recordings already in your owner-track suite are sufficient to begin diagnosis.

The retained vc94 APK should also remain the definitive listening reference because the archived source snapshot has not been proven identical to that binary.

##### The new development rule

**Before accepting an experimental change**

setChecked(old=>old.map((x,j)=>i===j?v:x))}>

of criteria confirmed

These are practical acceptance conditions, not an invitation to create six more automated validation subsystems.

#### 13. What I would send your agent now

Given the evidence, I would use a relatively short instruction. The more specifications we pile on, the greater the chance it returns to its previous behavior.

Read VC94_TECHNICAL_DEEP_DIVE.md and VC109_TECHNICAL_DEEP_DIVE.md comparatively.

This is a musical regression investigation, not another feature implementation marathon.

vc94 is the preferred behavioral reference. Investigate why its Choreographer, PairScorer, Beat This!-based perception, loop/phrase/bridge selection ladder, native phrase isolator and DJ effect envelopes produced better listening experiences than the current ClubEngine.

Prioritize these concrete differences:
- Beat This! as primary analysis versus Nirovi with conditional refinement.
- Original swap-beat and move scoring versus current portfolio selection and admission.
- Sustained LoopMix, buildup-to-buildup, riser/drop and vocal-seam behavior.
- Original DJ-level semantics versus current Festival degradation.
- Old versus new native rendering and handover behavior.
- Musical opportunities lost through verification, repairs, stem eligibility or deadlines.

Use controlled comparisons with identical recordings. Reuse existing host tools and retained artifacts. Account for the unproven vc94 APK/source binding.

Do not begin by inventing another architecture, adding technique identifiers, introducing blanket prohibitions, or expanding the QA infrastructure.

Festival must deliver Club-level musical competence or better. Echo-out, passive fades and emergency handovers are not successful Festival performances. Investigate their causes rather than merely banning their names.

Recover the musical strengths of vc94 while preserving genuinely beneficial newer stem and reliability work.

Run targeted tests proportional to the actual changes. Do not repeatedly rebuild the entire Android app or execute unrelated suites during musical experiments.

The required evidence is actual comparative audio, causal findings, and demonstrated musical improvement. Do not claim that passing synthetic tests proves the application sounds good.

Challenge existing architectural decisions when the evidence warrants it. Prefer removing unnecessary complexity over introducing another layer.

Sound first. Engineering supports the sound, not the other way around.

#### My conclusion after seeing both versions

Previously, I suspected that your AI had become excessively focused on validation.

Now I think there is a more fundamental problem:

**It has been replacing a musically promising engine instead of cultivating it.**

vc94 already had intelligent scoring, neural beat detection, stem separation, phrase awareness, native DJ effects and sustained loop-based mixing.

It wasn't missing all the technology the agents subsequently spent hours implementing.

What was needed was refinement: better perception, more appropriate musical decisions, cleaner execution, greater consistency and efficient processing.

Instead, the engine's musical decision-making, model roles, renderer behavior and preparation architecture all changed substantially.

Without controlled musical regression tests, nobody established that those replacements preserved the qualities you liked.

Your complaint that vc94 felt more mature despite being older is therefore not contradictory. Maturity in a music product is about how confidently and consistently it handles music, not the sophistication of its internal architecture.

The most important next result is not vc110.

**It's discovering precisely what made vc94 sound good — and why the subsequent agents managed to lose it.**


### 4.2 Fifteen recovery attempts

*What vc95-vc109 actually pursued, and why none of it recovered the reference experience.*

> mind you every attempt after v94 is just to recover vc94 back (yes vc95, vc96.... vc108 to now vc109) and they all so fucking bad. wtf is going on actually u said my agents spent times insanely working on formalities and overengineering? gimme prompt ill ask my agent so it can reports its tool calls or whatever u need …

Wait — **vc95 through vc109 were ALL attempts to recover vc94?**

That makes the situation significantly worse than an ordinary feature-development regression.

That's fifteen version increments pursuing essentially the same recovery objective, without achieving it to your satisfaction. This suggests a persistent failure in the agents' investigation methodology, context management, task prioritization, or execution strategy.

I want to investigate the agents themselves now, not just the application.

Rather than asking your agent for another self-written retrospective — which could easily be biased toward justifying its own decisions — I want **raw execution telemetry backed by actual session records.**

##### What I want to investigate

- Time expenditure — How much time went into coding, reasoning, testing, building, documentation, waiting and failed attempts?
- Reasoning efficiency — Repeated investigations, abandoned hypotheses, planning loops and excessive deliberation.
- Development churn — How frequently did the agent rewrite its own work, revert changes or introduce new abstractions?
- QA obsession — How often did it rerun tests, and how many were relevant to the actual listening problem?
- Delegation efficiency — Whether subagents saved time or created duplicate work and coordination overhead.
- Context pollution — How much effort went into consuming and producing historical documentation instead of solving problems?
- Objective drift — Whether the agents gradually abandoned vc94 recovery in favor of unrelated technical goals.
- Actual musical progress — How much of the work directly investigated or improved audible transitions?

#### Prompt to send to your agent

This is deliberately a forensic data-extraction task, not another engineering assignment.

#### BitChord Mix — Agent Execution Forensics

This is a READ-ONLY forensic extraction task. Do not implement anything, modify source, build APKs, run application tests, sync Anytype, or attempt to fix the project.

##### Context

Every version after vc94, from vc95 through vc109, was fundamentally intended to recover and improve upon vc94's musical experience. Yet the owner repeatedly reports regressions, poor musical decisions, excessive fallback, loss of Festival character, and unacceptable development times, including approximately 12–15 hours for vc109.

An independent reviewer needs actual agent execution evidence to investigate why so much effort produced so little perceived improvement.

Do not write another architectural overview or defend previous engineering decisions. Extract what actually happened.

##### 1. Locate the original execution records

Inspect the locally available T3 Code session database at `/home/boxes/.t3/userdata/statev2.sqlite`, using read-only access.

Inspect its schema before querying. Locate related provider session logs, tool-call records, assistant messages, subagent sessions, task events, execution timestamps, command outputs, token usage, and session metadata wherever actually available.

Include older OpenCode or other agent environments only when they genuinely concern BitChord recovery and are identifiable. Keep their provenance separate.

Do not confuse agent-injected messages with original owner inputs.

Prioritize the complete vc109 execution session. Extract vc95–vc108 historical sessions where available without spending excessive time reconstructing missing records.

##### 2. Export chronological execution events

Create `BITCHORD_AGENT_EVENTS.jsonl`.

Each line should represent an actual recorded event, using available fields from this schema:

- event_id
- timestamp_start
- timestamp_end
- duration_ms
- provider
- model
- reasoning_effort
- session_id
- thread_id
- parent_session_id
- agent_name
- target_version
- event_type
- tool_name
- command_or_action
- working_directory
- files_read
- files_written
- exit_code
- outcome
- input_tokens
- output_tokens
- reasoning_tokens
- cached_tokens
- source_record_id
- evidence_source

Use null for unavailable values. Do not invent timestamps, reasoning durations, token counts or commands.

Preserve actual command arguments where useful, but redact credentials, secrets, private URLs containing tokens and unrelated personal information.

Include failed calls, retries, cancelled tasks, abandoned work, repeated reads, builds, tests, polling, delegation, documentation operations and successful implementation work.

Do not export private hidden reasoning. Recorded user-visible planning messages, reasoning-token usage statistics, task decisions and execution metadata are sufficient.

##### 3. Classify actual work

Assign each event one primary category where evidence supports it:

- MUSIC_RESEARCH
- MUSIC_PERCEPTION
- MUSICAL_PLANNING
- DJ_EFFECTS_AND_CHOREOGRAPHY
- REAL_TRACK_AUDIO_RENDERING
- LISTENING_EVALUATION
- DSP_IMPLEMENTATION
- PLAYBACK_RELIABILITY
- NPU_AND_MODEL_OPTIMIZATION
- ARCHITECTURE_AND_CONTRACTS
- TEST_AUTHORING
- TARGETED_TEST_EXECUTION
- FULL_SUITE_TEST_EXECUTION
- SYNTHETIC_AUDITION
- REAL_TRACK_AUDITION
- BUILD_AND_PACKAGING
- DOCUMENTATION
- KNOWLEDGE_BASE_OPERATIONS
- CONTEXT_RETRIEVAL
- PLANNING_AND_ORCHESTRATION
- SUBAGENT_COORDINATION
- DEBUGGING
- REWORK_AND_REVERTS
- WAITING_AND_POLLING
- INFRASTRUCTURE_OR_TOOLING_FAILURE
- OTHER
- UNKNOWN

Classification must follow the actual activity, not whether the activity was presented as useful or necessary.

Distinguish musical quality work from general application reliability, performance optimization and technical correctness.

##### 4. Export session and version summaries

Create `BITCHORD_AGENT_SESSIONS.json` containing available metrics for each session and version:

- Session start/end
- Elapsed wall-clock duration
- Active tool execution duration
- Measurable idle or waiting duration
- Tool calls by category
- Time by category
- Model and reasoning-effort configuration
- Token usage, if recorded
- Number of agent and subagent sessions
- Build invocations
- Test invocations
- Repeated test invocations
- Files changed
- Lines added/deleted
- Commits
- Reverts
- Actual audio artifacts generated
- Real-song evaluations
- Physical-device evaluations
- Human listening evaluations
- Document reads/writes
- Anytype operations
- Failed and cancelled operations

Do not double-count parallel subagent time as elapsed wall time. Report cumulative agent work time separately.

Distinguish measured duration, reconstructed intervals and unavailable duration. Gaps between tool calls must not automatically be described as model reasoning time.

##### 5. Export development history

Create `BITCHORD_VERSION_HISTORY.json` for vc94–vc109 using available Git history, APK reports, recorded session outcomes and original owner messages.

For each version include:

- VersionCode and commit identity
- Original task objective
- Intended recovery scope
- Actual major changes
- Added and removed engine components
- Changed models or execution providers
- Changed planning and transition policies
- Changed fallback behavior
- Added or removed tests
- Source-code churn
- Documentation churn
- Known regressions
- Reported improvements
- Actual acceptance outcome
- Owner listening feedback
- Available comparative audio evidence
- Evidence provenance

Explicitly distinguish owner testimony from automated verification and agent claims.

##### 6. Identify repeated-work patterns

Create `BITCHORD_REWORK.json` with evidence-backed clusters of:

- Repeated attempts to fix the same complaint across versions
- Repeated commands and test runs
- Repeated reading of the same documentation
- Repeated implementation and reversal of similar policies
- Previously rejected architectural approaches that reappeared
- Failed or duplicated delegation
- Long investigations that produced no committed result
- Changes unrelated to the original vc94 recovery objective
- Work on abstractions or validation without corresponding musical evidence
- Conflicting historical instructions or stale context
- Claims that a problem was fixed followed by a later recurrence

Include timestamps, session IDs, versionCodes and source record references. Do not speculate about motives.

##### 7. Provide a concise evidence index

Create `README.md` containing:

- Which data sources were accessible
- Which data sources were missing
- Session coverage
- Extraction methodology
- Known limitations
- How duration and overlap were calculated
- How categories were assigned
- Which metrics are exact versus estimated
- Any important omissions

Keep this concise. The machine-readable exports are the main deliverables.

##### Execution discipline

This extraction should be efficient.

- Prefer direct SQL queries and existing structured logs.
- Do not manually reconstruct information already available in machine-readable form.
- Do not launch an unnecessary multi-agent investigation.
- Do not create an elaborate extraction framework.
- Do not run Gradle, CMake, application tests or audition suites.
- Do not rewrite previous documentation.
- Do not spend extensive time trying to recover unavailable historical records.
- If evidence is missing, explicitly report it and continue.
- Do not claim that you listened to audio unless an actual listening evaluation occurred.
- Do not produce a lengthy narrative retrospective instead of the requested data.

Prioritize completeness of vc109 execution telemetry over exhaustive historical coverage.

Bundle the requested files into `BITCHORD_AGENT_FORENSICS.zip` and return its location.

The independent reviewer will perform the analysis, visualization and judgment. Your role is evidence extraction, not self-evaluation.

#### What I'll visualize when you bring me the export

Here's the type of interactive investigation dashboard I want to construct.

**Everything below is a mockup using illustrative data, not actual findings about your agents.**

##### 1. Where did those fifteen hours go?

*Illustrative session duration*

**15h 00m**

[Demo data]

h 0m

I particularly want to establish whether the supposed overengineering is actually consuming the majority of the execution time, or whether there are other bottlenecks we're currently overlooking.

##### 2. Interactive agent execution timeline

**Agent and subagent activity**

*Illustrative timeline*

h

setSelected(Number(v))} options={events.map((e,i)=>( — ))}/>

*Started hours into session*
Duration: minutes

The actual version would let us examine individual commands, repeated operations, failed attempts, parallel workloads and their outputs.

##### 3. Version-by-version recovery failure

**Recovery campaign**

*Your reported experience, not independent acceptance testing*

vc

*Baseline*

*Subsequent version increments*

**15**

*Owner-accepted recovery*

**0**

For each version, I want to connect the original complaint, the agent's actual work, what changed, how much time was spent, and whether the complaint recurred.

##### 4. Engineering effort versus actual value

**Work relevance analysis**

*Illustrative values only*
- Necessary supporting engineering — #648BC3
- Potentially disproportionate overhead — #C97676

I won't automatically classify testing, documentation or architecture work as waste. We'll judge whether it was proportionate, necessary, duplicated, or actually contributed to resolving the original problem.

##### Why I want raw records instead of an agent-generated summary

An agent that has already spent twelve hours overengineering something might respond to criticism by producing an extremely sophisticated explanation of why those twelve hours were necessary.

That doesn't help us.

I want to see whether it spent forty minutes repeatedly investigating one hypothesis, whether it ran the same Gradle task twenty times, whether three subagents independently read the same files, whether it introduced abstractions that subsequently consumed hours of debugging, and whether any of that actually improved the sound.

**Upload the resulting ZIP here.** You don't need to read through it yourself.

With sufficiently complete records, we can move from *"your agent seems to be overengineering"* to an evidence-backed account of exactly what it was doing, where the time went, and why fifteen consecutive recovery attempts failed to recover the original experience.


---

## 5. Back to BitChord: vc110

*Return from the agent saga: vc110's promising engine changes and the playback lifecycle that hides them.*


### 5.1 vc110 state

*The musical improvements worth keeping, the host failure that blocks them, and what to fix first.*

> its still going // but i digress. lets come fucking back to where were we while we talk about the actual development. *(attached: `Pasted text(2).txt`)*

Right. Enough about the agents and their configurations. **Back to BitChord itself.**

I've read the vc110 development transcript you attached. There are actually some promising musical-engine changes here, but there's also a fundamental playback problem that explains why you might not even get to hear those improvements.

We need to separate the two.

#### 1. Where we currently stand

**vc94**

**Musical reference**
*Your preferred listening experience*

**vc109**

**Failed recovery**
*Excessive refusal and poor transitions*

**vc110**

**Promising but broken**
*Improved host rendering; live preparation failure*

**Reported host real-song acceptance**

*Important: vc110 changed the acceptance criteria and admission policy. These scores are not directly comparable measures of musical quality. Neither establishes owner listening acceptance.*

vc110 is a more interesting development than another minor patch. Its direction is closer to what we've been discussing: stop unnecessarily refusing transitions, give the engine richer musical techniques, and actually render the available music.

But its live playback lifecycle appears to be preventing those improvements from reaching you.

#### 2. What vc110 actually brings to the table

These changes are musically more interesting than much of what vc109 attempted.

**Warm filter mixing**

Incoming music gradually opens from a muffled, bass-heavy sound into its full frequency range, instead of simply becoming louder.

**Proper riser and drop sound design**

Synthesized noise buildup, key-aware pitched tension, rhythmic pumping and a low-frequency impact on the incoming downbeat.

Repeat phrase

**Radio-edit auto-extension**

Create usable DJ intro and outro sections by looping musical phrases, especially for short pop songs without conventional DJ-friendly intros.

**Wide-tempo musical bridges**

Use rhythmic relationships, loops and coordinated buildups rather than forcing every song into an ordinary beatmatched crossfade.

*Conceptual illustrations of the implemented techniques, not plots of actual rendered audio.*

These are worthwhile capabilities. I would not throw them away simply because vc110 currently has a playback defect.

#### 3. The 14/14 result deserves scrutiny, though

Here is the reported selection of transitions on your four songs.

*Subtle*

At least the planned Festival moves are no longer passive fades and lazy echo-outs. That's encouraging.

However, there are three important catches.

- All fourteen renders used **dry audio, without stems**. The improved stem mixing capabilities haven't been demonstrated here.
- The two additional 86→126 BPM cases used tempo-modified recordings derived from your songs, rather than an independent collection of naturally mismatched songs.
- The acceptable loudness thresholds changed substantially.

##### They relaxed the loudness requirements

**Permitted loudness deviations**

Energy dip
Energy spike

*LU deviation thresholds. The versions use different acceptance policies and potentially different measurement contexts.*

Allowing a deeper energy dip can be appropriate for an intentional buildup and drop. A DJ performance should not be artificially flattened just to satisfy a loudness metric.

But the change also means we cannot interpret 14/14 as straightforward evidence that vc110 sounds dramatically better.

For example, the OXY → BURNING UP Festival render recorded a −7.38 LU dip, barely inside the new −7.5 LU limit.

Was that a deliberate, exciting moment of tension? Or did the music simply become disappointingly quiet?

**We need to hear it.** The scorecard cannot answer that question.

#### 4. Why your mixes disappeared at 85%

This is the most consequential immediate finding in the latest transcript.

- Analyze songs
- Choose and freeze transition
- Decode audio regions
- Complete stem preparation stage

Building mix**85%**

*Waiting for the renderer preparation result to be accepted.*

**Old verification rule rejects readiness**
*The preparation layer and live playback controller disagree about whether the completed session is acceptable.*

**Timeout → cancellation**
*Prepared audio regions and session data are invalidated.*

**No mix at all**

*Festival clears the scheduled transition.*

*Reproduced code-level failure path from the latest agent investigation. The exact trigger on your phone still requires runtime evidence.*

In plain English, they changed the rules governing which mixes are acceptable, but didn't consistently update every part of the application responsible for enforcing those rules.

One part of the engine says:

> The mix is ready. You can play it.

Another part still applies an older rule and effectively says:

> No, this mix doesn't qualify.

The application remains at 85% until it gives up.

And because Festival prohibits cheap fallback transitions, the application ends up doing nothing.

This is an integration defect, not a failure of DJ creativity.

The agent's final update identifies this specific admission inconsistency as reproducible. That's a considerably better lead than blindly increasing preparation deadlines.

#### 5. There are other live playback problems lurking

The investigation also identified three mechanisms that could independently cause failed preparations.

**Renderer preparation bottlenecks**

*Current scheduling model*

*Your preparation waits behind speculative work.*

**45 seconds**
*Preparation deadline includes queue waiting.*

**10 seconds**
*Renderer computation cap, regardless of whether progress is being made.*

**Plan replacement**
*Newly arriving song analysis can invalidate an in-flight renderer build.*

This explains something you've complained about for multiple versions: the app seems to do considerable preparation work, only to discard it and start over.

My preferred engine behavior would be:

- Prioritize the actual upcoming transition over speculative alternative mixes.
- Prepare a viable dry mix early, then opportunistically improve it using stems or richer choreography.
- Keep the usable prepared mix until a genuinely better replacement is ready.
- Don't discard a valid session merely because an optional enhancement is late.

A good DJ doesn't abandon a perfectly usable transition because a more elaborate trick wasn't ready in time.

#### 6. Where I would take actual development next

- Restore reliable live execution — Make the already-planned transition actually play. — Current priority
- Evaluate vc110 — ,d: — ,s:
- Recover remaining vc94 strengths — Cue judgment, sustained loops, groove, phrasing and creative layering. — Then
- Integrate stems and optimize performance — Improve quality and preparation speed without sacrificing reliability. — Afterward

I would let the currently running agent finish the targeted admission fix. Don't turn that fix into another complete engine overhaul.

If you need to steer it, this is enough:

Fix the reproduced admission inconsistency across preparation, readiness and session promotion. Preserve PCM safety, generation-scoped cancellation and the intended Festival musical character.

Do not hide the defect by extending deadlines or introducing another generic fallback. Verify the live preparation-to-execution path with focused regression coverage, not just host WAV renders.

Keep existing usable sessions available while optional improvements prepare. Investigate scheduling starvation or plan invalidation only where relevant evidence warrants it.

Do not expand this into another engine redesign. The immediate objective is to make the already-prepared music actually play.

#### 7. But I still want to investigate the music itself

The original vc94 versus newer-engine comparison remains unfinished.

vc110 adds promising new effects, but it hasn't established that it has recovered vc94's musical judgment. Those are different things.

An engine can possess incredible filters, risers, stem manipulation and tempo bridges while still choosing the wrong moment to use them.

If you can get the fourteen WAVs from `/tmp/vc110-real-audition/`, particularly the four Festival mixes, they would give us much more useful material to examine than another technical deep dive.

I'd especially like to compare equivalent vc94 and vc110 transitions, if vc94 renders can be recovered.

**The next major question isn't whether BitChord has enough DJ techniques. It's whether BitChord knows how to use them musically.** That's where I want our actual development discussion to return.


---

## 6. vc111: current state and the app spec

*The latest build: concrete failure modes measured from APK strings, screenshots and recorded audio, plus the version-bound application spec review.*


### 6.1 Failure modes and musical verdict

*Engine errors, the surrender paths that cancel mixes, and why the result still does not sound right.*

> astaga gw muak banget. masih problematik. jadi dia tuh bakal error, dan macem2, ada yg pcm missing, no acoustic apa gitu, no phrase apa gitu, dll dan mixing plannya jadi batal which ends up NOT MIXING AT ALL. nah kalopun mixingnya bisa, the result still pure dogshit and ass, bener bener berantakan (sfxnya suaranya nois … *(attached: `1000082493.jpg`, `1000082491.jpg`, `1000082489.jpg`, `1000082487.jpg`, `1000082483.jpg`, `1000082482.jpg`, `bitchord-mix-vc111-prod-release (7).apk`, `1000082498.mp4`, `1000082497.mp4`, `1000082495.mp4`)*

Astaga. Yang bikin gue ikut frustrasi lihat ini adalah **setelah 17 iterasi sejak vc94, kita masih menghadapi dua masalah paling mendasar: apakah mixing-nya bisa berjalan, dan apakah hasilnya enak didengar.**

Bukan masalah kurang advanced, kurang FX, kurang stem, atau kurang AI lagi.

Gue sudah periksa APK vc111 yang lu kirim, keenam screenshot, frame dari ketiga video, dan melakukan pengukuran terhadap audio rekamannya. Ada beberapa temuan konkret.

##### 1. Ini bukan satu jenis error

Gue menemukan string error lengkap berikut di dalam binary APK vc111.

| Error | Artinya |
| `renderer_prepare_threw: Region startMs...` | Renderer preparation mengalami exception. Ada indikasi posisi awal region tidak valid. |
| `pcm_missing` | Data audio yang diperlukan untuk mixing tidak tersedia pada tahap persiapan. |
| `native_acoustic_verification: native_meas...` | Kegagalan terkait pengukuran atau verifikasi native audio. |
| `No mode-compatible placement...` | Planner gagal mendapatkan penempatan transisi yang memenuhi kriteria penerimaannya. |

Khusus error pertama, gue menemukan string ini di `classes2.dex`:

```text
Region startMs must be non-negative, got
```

Ini sangat mungkin merupakan exception yang muncul pada screenshot TOXIN. Nilai negatif dan sumber perhitungannya masih perlu dikonfirmasi lewat stack trace.

Kalau benar, ini bukan masalah kedua lagu tidak cocok secara musikal. **Engine-nya menghasilkan atau menerima koordinat audio yang tidak valid.**

Tidak ada alasan musikal untuk sebuah kesalahan koordinat internal berakhir dengan membatalkan seluruh kesempatan mixing tanpa pemulihan yang layak.

##### 2. Engine memiliki terlalu banyak jalur untuk menyerah

**Track A → Track B**
*Dua lagu yang ingin dimainkan secara kontinu*

- Music analysis — Beat, key, structure
- Musical planning — No mode-compatible placement
- PCM preparation — pcm_missing
- Renderer construction — Region startMs must be non-negative
- Acoustic verification — native_acoustic_verification

*Potential cancellation*

**Actual mix execution**
*Only happens if preparation succeeds*

*Conceptual map of the observed failure categories, not a verified vc111 call graph.*

Ini yang menurut gue sudah menjadi masalah struktural. Masing-masing subsistem bisa memiliki alasan teknis yang valid untuk gagal, tetapi secara keseluruhan engine belum terbukti memiliki cara yang andal untuk mempertahankan atau memulihkan transisi yang layak.

Dan yang lebih menyebalkan, sekalipun berhasil melewati semuanya, menurut pengalaman lu hasil audionya masih buruk.

##### 3. Temuan dari ketiga video

| Rekaman | Durasi | Perilaku yang terlihat |
| `2495.mp4` | 34.4s | TOXIN → The Phantom of the Opera, Loop-Roll Drop Slam · Native |
| `2497.mp4` | 42.4s | TOXIN, Phrase Ride · LR4 EQ, kemudian progress kembali ke bagian awal lagu |
| `2498.mp4` | 50.6s | TOXIN → DJANGO, Staggered LR4 Shuffle |

Pada rekaman terakhir, indikator mixing tetap muncul bahkan setelah UI berganti ke DJANGO. Belum bisa dipastikan apakah ini overlap yang disengaja, tail FX, atau status execution yang terlambat diperbarui.

Gue juga mengukur audio dari ketiga rekaman tersebut.

**Measured recording true peak**

- 2495
- 2497
- 2498

.mp4-.95?"warning":"default"}> dBTP

*FFmpeg EBU R128 measurements. Seluruh rekaman menggunakan mono AAC 44.1 kHz, bukan PCM asli dari renderer.*

Salah satu rekaman mendekati batas clipping, tetapi tidak ada bukti clipping digital berat dari pengukuran ini.

**Artinya, jangan langsung menyimpulkan bahwa suara pecah yang lu dengar disebabkan clipping.**

Bisa saja berasal dari time-stretch artifacts, loop discontinuities, FX feedback, phase cancellation, stem artifacts, atau perpindahan native renderer ke player biasa yang tidak mulus.

Gue bisa menganalisis sinyal audio dan frame video, tetapi tidak bisa mengklaim sudah mengaudisi ketiga rekaman tersebut secara perseptual seperti telinga manusia. Keluhan lu mengenai karakter suara tetap menjadi bukti utama di sini.

#### 4. Gue mulai mempertanyakan apakah kita masih harus melanjutkan arsitektur sekarang

Bukan berarti langsung revert semuanya.

Tapi lihat perjalanan kita.

- vc94 — Musically satisfying, menurut pengalaman lu.
- vc95–107 — Berbagai upaya pemulihan, dengan kompleksitas yang terus bertambah.
- vc108 — Archetype engine, acoustic gates, expanded DSP.
- vc109 — Native verification dan repair. Tetap mengecewakan.
- vc110 — Menghapus binary gate, menambah sepuluh signature moves.
- vc111 — Masih mengalami pembatalan mix dan kualitas audio yang buruk.

Every subsequent version was supposed to recover vc94.

Instead, we're increasingly far from having a dependable baseline.

Menurut gue, sekarang ada tiga pilihan.

| Pendekatan | Penilaian gue |
| Terus memperbaiki vc111 secara incremental | Bisa berhasil, tetapi risiko mengulangi siklus sebelumnya tinggi. |
| Revert total ke vc94 | Mengembalikan baseline favorit lu, tetapi membuang improvement baru yang mungkin berharga. |
| Recovery branch berbasis perbandingan vc94 dan vc111 | **Paling layak dieksplorasi sekarang.** |

Gue ingin Neon benar-benar mempertimbangkan apakah lebih ekonomis memperbaiki engine terbaru atau membawa improvement yang berguna ke fondasi yang lebih sederhana.

Jangan berasumsi bahwa vc111 harus dipertahankan hanya karena lebih baru dan sudah menghabiskan banyak waktu pengembangan.

Itu sunk cost.

#### 5. Jangan bikin vc112 menjadi megaplan berikutnya

Kalau gue yang menentukan arah teknis sekarang, gue ingin memisahkan tiga hal:

**Execution reliability**

Apakah transisi yang sudah dipilih benar-benar bisa dipersiapkan dan dimainkan?

**Audio fidelity**

Apakah native renderer mampu menghasilkan audio yang bersih, natural, bebas artifact, dan melakukan handover secara mulus?

**Musical intelligence**

Apakah pemilihan cue, overlap, timing, FX, dan teknik mixing-nya benar-benar musikal?

Sekarang ketiganya bermasalah.

Menambah teknik DJ baru ketika renderer yang ada menghasilkan artifact hanya akan menambah jumlah cara untuk menghasilkan audio buruk.

Dan memperbaiki admission sampai semua mix diterima juga percuma jika mix yang diterima memang tidak enak didengar.

#### 6. What I'd tell Neon right now

Gue sengaja tidak membuat specification baru. Kita sudah membenahi environment supaya Neon bisa menggunakan judgment-nya sendiri.

Kirim keenam screenshot, ketiga video, dan prompt ini ke local Neon.

vc111 is rejected based on actual device listening.

Mix preparation repeatedly fails with pcm_missing, renderer_prepare_threw: Region startMs..., native_acoustic_verification, and no mode-compatible placement errors. These failures cancel mixing entirely.

Even when a mix executes, the audible quality is unacceptable: broken and noisy SFX, severe audible artifacts, messy transitions, abrupt beat landings, and poor handover smoothness.

The attached screenshots and screen recordings are direct device evidence.

The objective remains recovering and surpassing vc94's actual musical experience.

Do not assume vc111's architecture must be preserved. Compare the relevant vc94 and current implementation paths. Determine whether repairing the current engine or selectively recovering the earlier foundation is the more effective route.

Investigate preparation reliability, renderer audio fidelity, and musical decision-making as distinct problems. Trace the actual failures, including the non-negative Region startMs invariant, rather than merely suppressing errors or weakening acceptance criteria.

Use your judgment as technical lead. Delegate economical evidence gathering and implementation where useful.

I do not want additional DJ techniques, another speculative masterplan, or impressive synthetic scores as substitutes for fixing the listening experience.

Preserve genuinely valuable newer capabilities where practical.

Give me early comparative evidence that the music itself is improving. Follow AGENTS.md.

Lu punya alasan yang kuat untuk kecewa. Empat belas host render yang dilaporkan lolos pada vc110 ternyata belum memberikan jaminan yang berarti terhadap pengalaman aktual lu sekarang.

Dan gue nggak mau kembali menjanjikan bahwa satu perubahan arsitektur, satu model MIR baru, atau satu DSP rack baru bakal menyelesaikan semuanya.

**At this point, I would rather have vc94-quality mixing with fewer features than vc111's entire arsenal that barely works.**

Setelah fondasinya benar-benar kembali bagus, baru kita bicara bagaimana melampaui vc94.


### 6.2 App spec review

*What the vc111 spec gets right, what remains unresolved, and how it should be used by agents.*

> *(attached: `VC111_APP_SPEC.md`)*

Okay, this is much more useful than the previous architectural masterplans. I've inspected `VC111_APP_SPEC.md`, particularly the planner routing, native admission, preparation lifecycle and decoder failure sections.

**It's a comparatively honest technical reference, but it also exposes several reasons why BitChord can still behave the way you described.**

##### 1. We are discussing the exact same APK

| Property | Value |
| Version | `1.10.1-mix+16` |
| Version code | 111 |
| APK size | 51,515,799 bytes |
| SHA-256 | `558aba9214cf322cab169809977a0c41b1a119fc07f76dc41dcb3acbed922e22` |
| Source base | `db845284` + uncommitted changes |

The checksum matches the APK you uploaded earlier.

However, the inspected source is a dirty checkout containing 20 modified tracked files. The document explicitly acknowledges that it cannot establish complete source-to-APK correspondence.

That's important when interpreting claims about supposedly fixed bugs.

##### 2. Your complaints versus what the specification reveals

**Region startMs exception**

Negative presentation timestamps from Opus/WebM pre-roll can produce invalid audio-region coordinates. The inspected source now contains a proper trimming fix, rather than simply changing the timestamp.

*Source-level fix documented. Successful execution on your actual recording remains unverified.*

**PCM missing**

The renderer can be requested while required prepared audio material is absent. This produces immediate refusal independently of musical compatibility.

*Preparation and resource-ownership problem.*

**No mode-compatible placement**

ClubEngine can return an empty portfolio that prevents the alternative catalog-ranking path from being considered.

*Potentially important planner-routing limitation.*

**Mixing cancelled entirely**

Festival explicitly refuses classic fallback when the native renderer fails, allowing ordinary song progression instead.

*Explains why a failed preparation can result in no mixing.*

##### 3. The planner routing is particularly interesting

This is something I want us to examine more closely.

**PairPlanner**

**ClubEnginePlanner**
*Primary Club / Festival route*

- Valid portfolio — Continue preparation
- Empty portfolio — Planning refusal
- Null result — Try catalog planner

*Current source routing, simplified from section 11.2.*

This means the newer planner does not necessarily compete with the older musical candidate-selection system. It can take precedence over it entirely.

Even when it cannot find a viable transition.

I would investigate this as a potential contributor to the loss of musical opportunities. It is not yet proof that restoring the alternative route would recover vc94's quality.

##### 4. We went from excessive rejection to excessive permissiveness

The acoustic admission policy has changed dramatically.

| Condition | vc111 normal session admission |
| No acoustic report | Admitted |
| Missing native measurement | Admitted |
| Vocal clash diagnostic failure | Can be admitted |
| Beat alignment diagnostic failure | Can be admitted |
| Energy hole or jump | Can be admitted |
| Non-finite PCM | Refused |
| Measured clipping | Refused |

The document also confirms that calibration changes the plan without performing a second measured render to establish whether those changes actually improved the result.

This is the pendulum effect we've discussed before.

**vc109**
*Too restrictive*

Rejects potentially usable mixes

**Desired**
*Musical judgment*

Selects and improves suitable mixes

**vc111**
*Permissive*

Can accept musically defective mixes

Neither refusing everything questionable nor accepting everything technically renderable is equivalent to intelligent DJing.

##### 5. The document explains why 85% is misleading

- #8494AA
- #6684A8
- #629DAB
- #299778
- #B98E52

**85% does not mean the mix is almost executable.**

The remaining 15% includes actual renderer construction, which can still fail completely.

The progress indicator is a weighted checklist, not a measurement of work completed or probability of success. Failed states also suppress the visible progress chip.

That explains the disappearing plans you've been complaining about.

##### 6. Where this leaves our development direction

My priorities would now be:

| Priority | Investigation |
| P0 | Native preparation failures and PCM ownership |
| P0 | Audible DSP artifacts and native-to-player handover |
| P1 | ClubEngine placement and candidate-selection regression |
| P1 | Comparative vc94 versus vc111 musical behavior |
| Later | New techniques, models and hardware acceleration |

Not a mandatory implementation sequence. Just my assessment of where the strongest evidence points.

One thing I would correct in the document itself is its release-position statement describing vc111 as **"far from perfect but working."** Given your latest feedback, that should not be interpreted as current owner acceptance of the AutoMix engine.

##### My verdict on the document

As a technical reference for independent research, this is substantially better than the previous deep dives that mixed implementation facts with unfinished masterplans.

It acknowledges uncertainty, distinguishes source observations from APK evidence, and doesn't pretend that passing tests establishes musical quality.

Its 28 sections are extensive, so I would keep this as a version-bound reference rather than something every agent must load.

**Most importantly, we now have enough information to challenge the current implementation intelligently. We don't need another ten signature DJ moves. We need to understand why the existing ones sound so bad, and why the engine so frequently fails to play them at all.**

If you want, I can:

- Minta analisis teknis lanjutan vc111
- Jelaskan perbedaan utama vc94 dan vc111
- Usulkan strategi memperbaiki engine mixing
