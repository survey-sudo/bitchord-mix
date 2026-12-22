/*
 * Ported from Orchard (https://github.com/SFG5453/Orchard).
 *
 * Copyright (C) 2026 SFG545 (original Orchard implementation)
 * Copyright (C) 2026 Kushagra Singh (BitChord adaptation)
 *
 * Orchard's original source is licensed under the GNU Affero General Public
 * License, version 3 or later. Per AGPLv3 section 13, this file is combined
 * here into BitChord -- a work licensed under the GNU General Public
 * License, version 3 or later -- and remains itself governed by the AGPLv3
 * as part of that combination.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero
 * General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.music.bitchord.playback.smart

import kotlin.math.log10
import kotlin.math.pow

/**
 * Stored offline analysis for one track, in that track's own timeline seconds.
 *
 * This is the contract between [TrackAnalyzer] and the transition policy.
 * Nothing here is PCM: the policy and planner read these fields and their
 * confidences, and never touch audio. Every field is optional, because the
 * ladder in [assessTransitionTier] is built to degrade on missing evidence
 * rather than to require it; an all-defaults instance is a legitimate input
 * that simply lands on the bottom rung.
 *
 * Phase 1 fills every field from DSP alone (see native/analyzer/), so
 * [beatConfidence] and [vocalActivityMask] are heuristics rather than a
 * trained model's output — the policy already treats them with the same
 * scrutiny it would a model that failed to load.
 */
data class TrackAnalysis(
    /**
     * Blank means "no status was reported": the planner treats blank as
     * NOT ready (djmix10) so default fields can never authorize beat
     * math. Any other value must be [STATUS_READY] for the planner to
     * trust the rest of the fields.
     */
    val status: String = "",
    /** Guards against a stale analysis being paired with the wrong track. */
    val trackId: String = "",
    val duration: Double = 0.0,

    val bpm: Double = 0.0,
    /**
     * Seconds per beat. Redundant with [bpm], but the analyzer measures it
     * directly and it survives tempo drift better, so it is preferred
     * wherever both are available.
     */
    val beatInterval: Double = 0.0,
    /**
     * How far the beat grid can be trusted, 0..1. A catalog tempo lookup
     * merges in at 0, so a metadata BPM alone can never authorize
     * beat-matching.
     */
    val beatConfidence: Double = 0.0,
    val downbeats: List<Double> = emptyList(),
    val phraseBoundaries: List<Double> = emptyList(),
    val firstBeat: Double = 0.0,

    val key: String = "",
    val keyConfidence: Double = 0.0,

    /** Where the file starts making sound, and where the first musical event lands. */
    val audibleStartTime: Double? = null,
    val pickupTime: Double? = null,
    val introEndTime: Double = 0.0,
    /** Where the content actually ends, excluding trailing silence. */
    val contentEndTime: Double = 0.0,
    val outroStartTime: Double = 0.0,

    val mixInTime: Double = 0.0,
    val mixOutTime: Double = 0.0,
    val mixInCandidates: List<MixCandidate> = emptyList(),
    val mixOutCandidates: List<MixCandidate> = emptyList(),

    val energyCurve: List<EnergySample> = emptyList(),
    /** Low-band energy, present only when the analyzer ran a band split. Drives the bass swap. */
    val lowEnergyCurve: List<EnergySample> = emptyList(),
    /**
     * Per-sample vocal activity, indexed against [energyCurve] sample times.
     * Empty, or any length other than the energy curve's, means "no
     * evidence", which never blocks a transition.
     */
    val vocalActivityMask: List<Double> = emptyList(),
    /** Whole-track vocal likelihood, distinct from the per-sample [vocalActivityMask]. */
    val vocalProbability: Double = 0.0,

    /**
     * Beat This!'s grid over the opening (what the track is mixed *in* on) and
     * over its last minute (what it is mixed *out* on), kept apart. One grid
     * cannot fit both: a breakdown that comes back half a beat off breaks any
     * single fit. Null where the model found too few beats there.
     */
    val headBeats: BeatSide? = null,
    val tailBeats: BeatSide? = null,
    /**
     * The open-unmix model's own output over each window it ran on, unresampled.
     * Unlike [vocalActivityMask] this says where nothing was measured, which is
     * what a loop must not be cut from. See [LoopMix.maskStats].
     */
    val vocalWindows: List<CurveWindow> = emptyList(),
    /**
     * RMS level over the same windows, at [LEVEL_FRAME_RATE]: fine enough to
     * judge one bar's loudness, which the 240-point [energyCurve] is not.
     */
    val levelWindows: List<CurveWindow> = emptyList(),
    /**
     * How much of the track the analysis covers: none, head (provisional),
     * or full (whole-track pass). Declared last so positional constructor
     * sites stay valid.
     */
    val quality: String = QUALITY_NONE,
    // djmix25 per-region keys (libkeyfinder-style): head = first half,
    // tail = second half. Blank means "no regional evidence"; the global
    // [key] stays the fallback. Declared after [quality] to keep
    // positional constructor sites valid.
    val keyHead: String = "",
    val keyTail: String = "",
    val keyHeadConfidence: Double = 0.0,
    val keyTailConfidence: Double = 0.0,
    /**
     * Instrumental share over the same windows as [vocalWindows]
     * (djmix25): 1 - vocal per frame, for "acapella-over-instrumental"
     * handoffs. Empty when the vocal model did not run. Mirror of
     * [vocalWindows], reusing [CurveWindow] so planners read one shape.
     */
    val instrumentalWindows: List<CurveWindow> = emptyList(),
    /**
     * Syvenu frame-level vocal presence probabilities (`0..1`) at 50 fps (hop 441 at 22,050 Hz),
     * when measured. Empty when Syvenu did not run.
     */
    val vocalPresence50fps: List<Float> = emptyList(),
    /**
     * Provenance frozen with this exact analysis instance, when one was
     * captured or restored. Null means unknown/legacy: never infer it from
     * current model constants. Declared constants here are not measured
     * runtime identity; see [TrackAnalysisProvenance].
     */
    val provenance: TrackAnalysisProvenance? = null,
    /** Measured beat grid from a whole-file model pass; empty for window-only or unknown coverage. */
    val wholeTrackBeats: List<Double> = emptyList(),
    /** Detected beats per bar (4 for 4/4, 3 for 3/4 waltz). */
    val beatsPerBar: Int = 4,
    // ---- vc108 Wave 1-C (Phase 3): deep musical perception ---------------
    // All default-valued so existing constructor call sites (positional and
    // named) across app / djmix-core / shared keep compiling unchanged.
    /**
     * Per-beat `< 120 Hz` RMS in dBFS, one entry per beat of the (snapped)
     * beat grid, index-aligned with it. Empty when the perception pass did
     * not run; drives the 12 dB dual-bass swap rule.
     */
    val perBeatSubBassRmsDb: List<Float> = emptyList(),
    /** Per-beat L2-normalised 12-bin chroma, one 12-float vector per beat. */
    val perBeatChroma: List<List<Float>> = emptyList(),
    /** Per-beat L2-normalised 12-bin bass-band chroma (55-260 Hz). */
    val perBeatBassChroma: List<List<Float>> = emptyList(),
    /** Phrase spans classified in the [com.music.bitchord.djmix.core.contracts.DjPhraseRole] vocabulary. */
    val phraseSpans: List<com.music.bitchord.djmix.core.contracts.DjPhraseSpan> = emptyList(),
    /** Synced lyric line intervals (LRC), when a lyric source is wired. */
    val lyricSpans: List<com.music.bitchord.djmix.core.contracts.LyricPhraseSpan> = emptyList(),
    /** Anti-butchering exit floor in track ms (0 = unknown); see TrackStructureAnalyzer. */
    val minSafeExitMs: Long = 0L,
    /** Recommended mix-in ms for this track as Song B (0 = unknown). */
    val recommendedCueInMs: Long = 0L,
    /**
     * Breath pockets (`>= 40 ms`, `>= 15 dB` under the local vocal peak).
     * Empty on analyses written before the breath map ran.
     */
    val breathPocketsMs: List<com.music.bitchord.djmix.core.contracts.TimeRangeMs> = emptyList(),
    /**
     * 90th-percentile 3-second K-weighted loudness of the loud section.
     * Null on older rows: callers fall back to integrated loudness.
     */
    val loudSectionP90Lufs: Float? = null,
    /**
     * Continuous 3-second K-weighted BS.1770 short-term LUFS curve
     * (1-second hop, see PerBeatFeatures.shortTermLufsCurve). Empty when
     * the perception pass did not run; drives level-aware planning.
     */
    val shortTermLufsCurve: List<Float> = emptyList(),
    /** Bar-level landing, loop and groove evidence of a 4/4 song; null when it could not be measured. */
    val craft: com.music.bitchord.djmix.core.contracts.CraftFeaturesV1? = null,
    /**
     * The extractor's exact precomputed spectral frames over the model-rate PCM; null when not measured.
     * In-memory hand-off on the phone (never persisted there); persisted only in host-exported V3 JSON.
     */
    val craftBandFrames: com.music.bitchord.djmix.core.analysis.CraftFeatureExtractor.BandFrames? = null,
) {
    /**
     * Whether this analysis actually describes a track, as opposed to standing
     * in for one that has not been analysed or could not be.
     *
     * Both no-analysis states have to be excluded, and they look different: a
     * track nothing has looked at yet has a blank [status], while one whose
     * decode failed is recorded [STATUS_READY] with every field at its default
     * so it is not retried forever. A zero [bpm] is what separates the second
     * from a real result — and it is also the threshold the policy uses, since
     * a tempo outside 40–220 drops a pairing to a plain crossfade anyway.
     */
    val isUsable: Boolean get() = status == STATUS_READY && bpm > 0

    /**
     * Nothing more will be measured for this source: a full pass, or the bounded pass of a song too long for one. Any
     * other head stays worth finishing. An end without beats is still a measured end.
     */
    val isComplete: Boolean get() = quality == QUALITY_FULL ||
        (quality == QUALITY_HEAD && provenance?.boundedHeadTail == true)

    companion object {
        const val STATUS_READY = "ready"
        const val QUALITY_NONE = "none"
        const val QUALITY_HEAD = "head"
        const val QUALITY_FULL = "full"
    }
}

/** One point on an energy curve. [energy] is in whatever scale the analyzer chose. */
data class EnergySample(val time: Double, val energy: Double)

/**
 * A candidate point for a transition to enter or leave on. [score] is the
 * analyzer's own confidence; [type] is what it recognized, and carries its
 * own weight during ranking.
 */
data class MixCandidate(val time: Double, val score: Double, val type: String)

/** A ranked [MixCandidate], carrying the score the policy actually ordered it by. */
data class RankedMixCandidate(
    val time: Double,
    val score: Double,
    val type: String,
    val rankScore: Double,
    /**
     * Seconds of audible music this candidate would skip by ending the
     * transition before the content does. Mix-out only; always 0 for mix-in.
     */
    val discardedMusicSeconds: Double = 0.0,
    /** False when there was no energy curve and [discardedMusicSeconds] is the raw gap instead. */
    val measured: Boolean = true,
)

/** Where a transition should end on the outgoing track, and what it costs to end there. */
data class MixOutAnchor(
    val time: Double,
    val type: String,
    val discardedMusicSeconds: Double,
)

/** The verdict on how ambitious a transition the stored evidence supports. */
data class TransitionPolicyVerdict(
    val tier: TransitionTier,
    /** Ordered most-disqualifying first, so `reasons.first()` is the routing verdict. */
    val reasons: List<String>,
    val beatConfidence: Double,
)

/**
 * The degradation ladder. Ambition falls in explicit steps as certainty does,
 * rather than letting one engine quietly do beat math on junk data.
 */
enum class TransitionTier {
    /** Both grids trusted and the tempi sit within the transparent stretch window. */
    BEATMATCHED,

    /** Beat-quantized anchors and EQ handoffs are allowed; time-stretching is not. */
    DJ_ASSISTED,

    /** The evidence supports nothing beyond an equal-power fade at the analyzed anchor. */
    PLAIN_CROSSFADE,
}

/**
 * The model's beats over one stretch of a track, in its own seconds.
 * [bpm] is the tempo across them; [confidence] the grid's, 0..1.
 */
data class BeatSide(
    val beats: List<Double>,
    val downbeats: List<Double>,
    val bpm: Double,
    val confidence: Double,
    val beatsPerBar: Int = 4,
)

/** Frames per second of [TrackAnalysis.levelWindows]. */
const val LEVEL_FRAME_RATE = 10.0

/**
 * One curve over one analysed window: [values] at [frameRate] per second from
 * [startTime] (track seconds). The vocal model's output (0..1, compared against
 * [VOCAL_ACTIVE_THRESHOLD]), or the RMS level.
 */
class CurveWindow(
    val startTime: Double,
    val frameRate: Double,
    val values: FloatArray,
) {
    val endTime: Double get() = startTime + values.size / frameRate
}

/** A level window's value for an RMS: -60..0 dBFS onto 0..1, so hundredths are 0.6 dB steps. */
fun levelFromRms(rms: Double): Double =
    if (rms <= 1e-3) 0.0 else ((20 * log10(rms) + 60) / 60).coerceIn(0.0, 1.0)

/** The RMS a [levelFromRms] value stands for. */
fun rmsFromLevel(level: Double): Double = if (level <= 0) 0.0 else 10.0.pow((level * 60 - 60) / 20)


/** Outgoing exit key for mixing: tail key when confidently known, else global. */
fun exitKeyForMix(analysis: TrackAnalysis): String =
    if (analysis.keyTail.isNotBlank() && analysis.keyTailConfidence >= 0.25) analysis.keyTail else analysis.key

/** Incoming entry key for mixing: head key when confidently known, else global. */
fun entryKeyForMix(analysis: TrackAnalysis): String =
    if (analysis.keyHead.isNotBlank() && analysis.keyHeadConfidence >= 0.25) analysis.keyHead else analysis.key

/** Confidence matching [exitKeyForMix]: tail confidence when tail is trusted, else global. */
fun exitKeyConfidence(analysis: TrackAnalysis): Double =
    if (analysis.keyTail.isNotBlank() && analysis.keyTailConfidence >= 0.25) {
        analysis.keyTailConfidence
    } else if (analysis.key.isNotBlank()) {
        analysis.keyConfidence
    } else {
        0.0
    }

/** Confidence matching [entryKeyForMix]: head confidence when head is trusted, else global. */
fun entryKeyConfidence(analysis: TrackAnalysis): Double =
    if (analysis.keyHead.isNotBlank() && analysis.keyHeadConfidence >= 0.25) {
        analysis.keyHeadConfidence
    } else if (analysis.key.isNotBlank()) {
        analysis.keyConfidence
    } else {
        0.0
    }

/**
 * Camelot steps between the outgoing tail and the incoming head, the two
 * keys a transition actually sounds. Falls back to global keys when the
 * regional keys are absent.
 */
fun regionalCamelotSteps(out: TrackAnalysis, inn: TrackAnalysis): Int? {
    val left = exitKeyForMix(out)
    val right = entryKeyForMix(inn)
    if (left.isBlank() || right.isBlank()) return null
    return camelotSteps(left, right)
}
