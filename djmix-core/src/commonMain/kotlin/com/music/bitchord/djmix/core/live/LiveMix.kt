package com.music.bitchord.djmix.core.live

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Maestro Live: a DJ-style transition between two LIVE decks.
 *
 * Deck A (playing) is the master clock. Deck B is started at a cue, tempo-matched through its
 * playback speed (pitch kept), and held on A's beats by [PhaseLock], which nudges B's speed toward
 * the exact position [LiveMixPlan.targetPositionB] says B should be at for A's current position.
 * Everything here is pure: the playback layer samples [LiveMixPlan.controlsAt] on a tick and applies
 * the gains, bass cuts, filters and speed to the two players.
 */

/** A track as the live planner sees it. All times are track seconds. */
data class LiveTrack(
    val durationSec: Double,
    val bpm: Double,
    /** Beat times, ascending. May cover only part of the track; it is extrapolated at [bpm]. */
    val beatsSec: List<Double>,
    /** Index into [beatsSec] of a known downbeat, or null when bar phase is unknown. */
    val downbeatIndex: Int? = null,
    val beatsPerBar: Int = 4,
    /** Whether the beat grid is steady enough to beat-match on. */
    val gridConfident: Boolean = true,
    /** Start of the outro (where a DJ starts blending out), if known. */
    val outroStartSec: Double? = null,
    /** End of the intro (where the main section or drop comes in), if known. */
    val introEndSec: Double? = null,
    /** Where audible music ends (before trailing silence). Defaults to [durationSec]. */
    val audibleEndSec: Double? = null,
    /** Where audible music starts (after leading silence). */
    val audibleStartSec: Double = 0.0,
    /** Sung spans. */
    val vocalSpans: List<ClosedFloatingPointRange<Double>> = emptyList(),
) {
    val beatSec: Double get() = 60.0 / bpm
    val end: Double get() = audibleEndSec ?: durationSec
}

/** Continuous beat index <-> track time for one deck, extrapolating past the analysed grid. */
class BeatClock(track: LiveTrack) {
    private val beats: DoubleArray = track.beatsSec.toDoubleArray()
    private val period = track.beatSec
    private val bpb = track.beatsPerBar
    private val downbeat = track.downbeatIndex

    init {
        require(track.bpm > 0.0) { "bpm must be positive" }
    }

    /** Continuous beat index at track time [t]. */
    fun beatAt(t: Double): Double {
        if (beats.size < 2) return (t - (beats.firstOrNull() ?: 0.0)) / period
        if (t <= beats[0]) return (t - beats[0]) / period
        val last = beats.lastIndex
        if (t >= beats[last]) return last + (t - beats[last]) / period
        var lo = 0
        var hi = last
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (beats[mid] <= t) lo = mid else hi = mid
        }
        return lo + (t - beats[lo]) / (beats[lo + 1] - beats[lo])
    }

    /** Track time of continuous beat index [b]. */
    fun timeAt(b: Double): Double {
        if (beats.size < 2) return (beats.firstOrNull() ?: 0.0) + b * period
        if (b <= 0.0) return beats[0] + b * period
        val last = beats.lastIndex
        if (b >= last) return beats[last] + (b - last) * period
        val k = floor(b).toInt()
        return beats[k] + (beats[k + 1] - beats[k]) * (b - k)
    }

    /** True when integer beat [b] starts a bar (or when bar phase is unknown, every [bpb] beats from 0). */
    fun isDownbeat(b: Int): Boolean = (b - (downbeat ?: 0)).mod(bpb) == 0

    /** First downbeat index at or after beat index [b]. */
    fun nextDownbeat(b: Double): Int {
        var k = kotlin.math.ceil(b - 1e-6).toInt()
        while (!isDownbeat(k)) k++
        return k
    }

    /** Nearest phrase start (every [barsPerPhrase] bars from the downbeat) at or after [b]. */
    fun nextPhrase(b: Double, barsPerPhrase: Int): Int {
        val span = bpb * barsPerPhrase
        val origin = downbeat ?: 0
        val n = kotlin.math.ceil((b - origin - 1e-6) / span).toInt()
        return origin + n * span
    }
}

enum class LiveStyle {
    /** Beat-matched long blend with a bass swap. */
    BLEND,
    /** Tempos too far apart or a grid unsure: A echoes out on a downbeat and B drops on the next one. */
    ECHO_CUT,
}

/** Per-deck controls at one instant. Gains are linear; bass is a 0..1 low-band level (1 = full). */
data class DeckControls(
    val gain: Float,
    val bass: Float,
    /** High-pass cutoff in Hz (0 = open). */
    val highPassHz: Float,
    /** Echo send 0..1 (beat-synced delay on the deck). */
    val echoSend: Float,
)

data class LiveControls(
    val a: DeckControls,
    val b: DeckControls,
    /** Base playback speed for B before phase correction (tempo match / glide back). */
    val speedB: Double,
    /** Playback speed for A (1 unless A eases toward a shared tempo before a wide-gap blend). */
    val speedA: Double = 1.0,
    /** True once B should be the active deck (A may still ring out). */
    val handedOver: Boolean,
    /** True when A has finished and can be stopped. */
    val done: Boolean,
)

/**
 * A planned transition. Times on A are A's track seconds. B's cue is B's track seconds.
 * [fold] scales B's tempo onto A's grid: B's folded tempo is `b.bpm * fold`, so B advances `1 / fold`
 * beats per A beat (fold 0.5 = B is double-time against A and plays two beats per A beat).
 */
data class LiveMixPlan(
    val style: LiveStyle,
    val startA: Double,
    val endA: Double,
    val cueB: Double,
    val bars: Int,
    /** A time at which the bass lines swap. */
    val swapA: Double,
    /** Tempo ratio B must play at to sit on A (B speed during the blend). */
    val ratio: Double,
    val fold: Double,
    /** Seconds of A time over which B's speed glides back to 1 after the blend. */
    val glideSec: Double,
    val reason: String,
    private val a: BeatClock,
    private val b: BeatClock,
    private val startBeatA: Double,
    private val cueBeatB: Double,
    /** A's speed during the blend; A eases from 1 to it between [approachStartA] and [startA]. */
    val speedA: Double = 1.0,
    val approachStartA: Double = startA,
) {
    /** Where B should be (B track seconds) when A is at [aTime]; the phase lock's reference. */
    fun targetPositionB(aTime: Double): Double {
        if (aTime <= endA) {
            val beatsIn = a.beatAt(aTime) - startBeatA
            return b.timeAt(cueBeatB + beatsIn / fold)
        }
        // After the blend B is free-running; reference is no longer meaningful.
        return Double.NaN
    }

    /** Controls for both decks when A is at [aTime]. */
    fun controlsAt(aTime: Double): LiveControls = when (style) {
        LiveStyle.BLEND -> blendAt(aTime)
        LiveStyle.ECHO_CUT -> echoCutAt(aTime)
    }

    private fun blendAt(t: Double): LiveControls {
        val span = (endA - startA).coerceAtLeast(1e-6)
        val u = ((t - startA) / span).coerceIn(0.0, 1.0)
        val swapU = ((swapA - startA) / span).coerceIn(0.05, 0.95)
        // Faders meet at SWAP_LEVEL (about +1 dB combined power, both decks clearly present) when the
        // bass lines swap. B rises to it with its bass held off; A eases down to it, then falls away.
        val first = (u / swapU).coerceIn(0.0, 1.0)
        val second = ((u - swapU) / (1.0 - swapU)).coerceIn(0.0, 1.0)
        val gainB = if (u <= swapU) SWAP_LEVEL * sin(first * PI / 2)
        else SWAP_LEVEL + (1.0 - SWAP_LEVEL) * smooth(second)
        val gainA = if (u <= swapU) 1.0 - (1.0 - SWAP_LEVEL) * smooth(first)
        else SWAP_LEVEL * cos(second * PI / 2)
        // Bass swap over one beat at the swap point.
        val s = smooth(((t - swapA) / swapBeatSeconds()).coerceIn(0.0, 1.0))
        val bassA = (1.0 - s).toFloat()
        val bassB = s.toFloat()
        // A thins out with a rising high-pass over its last 4 bars.
        val hpStart = endA - 4 * barSecondsA()
        val hp = if (t > hpStart) ((t - hpStart) / (endA - hpStart)).coerceIn(0.0, 1.0) else 0.0
        val hpA = if (hp > 0) (40.0 * (800.0 / 40.0).pow(hp)).toFloat() else 0f
        val speedB = if (t <= endA) ratio else glide(t)
        return LiveControls(
            a = DeckControls(if (t >= endA) 0f else gainA.toFloat(), bassA, hpA, 0f),
            b = DeckControls(if (t < startA) 0f else gainB.toFloat(), bassB, 0f, 0f),
            speedB = speedB,
            speedA = approachSpeedA(t),
            handedOver = t >= swapA,
            done = t >= endA,
        )
    }

    private fun echoCutAt(t: Double): LiveControls {
        // A plays full to endA, its echo opening over the last bar; B drops at endA at full level.
        val echoStart = endA - barSecondsA()
        val echo = ((t - echoStart) / (endA - echoStart)).coerceIn(0.0, 1.0).toFloat()
        // A's dry falls over the last quarter beat into the downbeat; its echo tail keeps ringing
        // after (the processor owns the tail). B drops on the downbeat with a short attack.
        val quarter = 0.25 * (a.timeAt(a.beatAt(endA)) - a.timeAt(a.beatAt(endA) - 1.0))
        val fall = ((t - (endA - quarter)) / quarter).coerceIn(0.0, 1.0)
        val gainA = cos(fall * PI / 2).toFloat()
        val gainB = sin((((t - endA) / DROP_ATTACK_SEC).coerceIn(0.0, 1.0)) * PI / 2).toFloat()
        return LiveControls(
            a = DeckControls(gainA, 1f, 0f, echo),
            b = DeckControls(gainB, 1f, 0f, 0f),
            speedB = 1.0,
            handedOver = t >= endA,
            done = t >= endA,
        )
    }

    private fun approachSpeedA(t: Double): Double {
        if (speedA == 1.0 || startA <= approachStartA) return speedA
        val u = ((t - approachStartA) / (startA - approachStartA)).coerceIn(0.0, 1.0)
        return 1.0 + (speedA - 1.0) * smooth(u)
    }

    private fun glide(t: Double): Double {
        if (glideSec <= 0.0) return 1.0
        val u = ((t - endA) / glideSec).coerceIn(0.0, 1.0)
        return ratio + (1.0 - ratio) * smooth(u)
    }

    private fun barSecondsA(): Double = a.timeAt(startBeatA + 4) - a.timeAt(startBeatA)
    private fun swapBeatSeconds(): Double = a.timeAt(a.beatAt(swapA) + 1) - swapA

    private fun smooth(x: Double) = 0.5 - 0.5 * cos(PI * x)

    private companion object {
        const val SWAP_LEVEL = 0.8
        const val DROP_ATTACK_SEC = 0.03
    }
}

/**
 * Keeps B on A's beats by trimming B's speed. Feed it the measured audible positions; it returns the
 * speed to set on B. A proportional controller on position error, clamped so the correction stays
 * inaudible (±[maxTrim]), with a dead band so B is not constantly retuned.
 */
class PhaseLock(
    private val gainPerSec: Double = 0.5,
    private val maxTrim: Double = 0.02,
    private val deadBandSec: Double = 0.004,
) {
    /** Position error (B ahead > 0) in seconds of B time, from the last [speedFor] call. */
    var lastErrorSec: Double = 0.0
        private set

    fun speedFor(baseSpeed: Double, targetB: Double, actualB: Double): Double {
        if (targetB.isNaN()) return baseSpeed
        val err = actualB - targetB
        lastErrorSec = err
        if (abs(err) < deadBandSec) return baseSpeed
        // Behind -> speed up, ahead -> slow down; converges in ~1/gain seconds.
        val trim = (-err * gainPerSec).coerceIn(-maxTrim, maxTrim)
        return baseSpeed * (1.0 + trim)
    }
}

/** Plans a [LiveMixPlan] for A -> B like a DJ would. Pure; never refuses. */
object LivePlanner {
    const val MAX_STRETCH = 0.08
    /** Widest gap bridged by meeting in the middle (each deck moves about half of it). */
    const val MAX_SHARED_GAP = 0.16
    private const val PHRASE_BARS = 8

    /**
     * [aNow] is A's current position; the plan starts no earlier than [minLeadSec] after it so B
     * can be cued. [preferBars] is the target blend length in bars.
     */
    fun plan(a: LiveTrack, b: LiveTrack, aNow: Double, minLeadSec: Double = 2.0, preferBars: Int = 16): LiveMixPlan {
        val ca = BeatClock(a)
        val cb = BeatClock(b)
        val fold = bestFold(a.bpm, b.bpm)
        // B plays at ratio so that its (folded) tempo equals A's. A wider gap is met in the middle:
        // A eases toward the shared tempo before the blend, B starts on it (vc94-style interpolation).
        val gap = a.bpm / (b.bpm * fold)
        val shared = abs(gap - 1.0) > MAX_STRETCH
        val speedA = if (shared) kotlin.math.sqrt(b.bpm * fold / a.bpm) else 1.0
        val ratio = a.bpm * speedA / (b.bpm * fold)
        val matchable = a.gridConfident && b.gridConfident && abs(gap - 1.0) <= MAX_SHARED_GAP
        val barA = a.beatSec * a.beatsPerBar
        val earliest = aNow + minLeadSec

        if (!matchable) {
            // Echo cut on A's last usable phrase-aligned downbeat; B enters at its first downbeat.
            val target = (a.outroStartSec ?: (a.end - 8 * barA)).coerceAtLeast(earliest)
            val endBeat = ca.nextPhrase(ca.beatAt(target), 4).toDouble()
            var endA = ca.timeAt(endBeat)
            if (endA > a.end - 0.5 || endA < earliest) endA = ca.timeAt(ca.nextDownbeat(ca.beatAt(earliest)).toDouble())
            val cueBeat = cb.nextDownbeat(cb.beatAt(b.audibleStartSec)).toDouble()
            val reason = if (!a.gridConfident || !b.gridConfident) "grid unsure" else "tempo gap ${((gap - 1) * 1000).roundToInt() / 10.0}%"
            return LiveMixPlan(LiveStyle.ECHO_CUT, endA - barA, endA, cb.timeAt(cueBeat), 1, endA, 1.0, 1.0, 0.0,
                "echo-cut: $reason", ca, cb, ca.beatAt(endA - barA), cueBeat)
        }

        // How many bars can we blend? Up to the end of A's audible music, from a phrase start.
        var bars = preferBars
        val endLimit = a.end - 0.25
        // Blend window must start at a phrase boundary at/after `earliest` and end before A runs out.
        fun windowFor(bars: Int, anchor: Double): Pair<Double, Double>? {
            val startBeat = ca.nextPhrase(ca.beatAt(anchor), PHRASE_BARS / 2).toDouble()
            val endBeat = startBeat + bars * a.beatsPerBar
            val s = ca.timeAt(startBeat)
            val e = ca.timeAt(endBeat)
            return if (s >= earliest && e <= endLimit) s to e else null
        }
        // Anchor the blend on A's outro if known, else so it ends at A's audible end.
        var window: Pair<Double, Double>? = null
        while (window == null && bars >= 4) {
            val anchor = a.outroStartSec?.takeIf { it + bars * barA <= endLimit }
                ?: (endLimit - bars * barA - barA)
            window = windowFor(bars, max(anchor, earliest)) ?: windowFor(bars, earliest)
            if (window == null) bars /= 2
        }
        if (window == null) {
            // Too late for any blend: cut on the next downbeat.
            val endA = ca.timeAt(ca.nextDownbeat(ca.beatAt(earliest)).toDouble())
            val cueBeat = cb.nextDownbeat(cb.beatAt(b.audibleStartSec)).toDouble()
            return LiveMixPlan(LiveStyle.ECHO_CUT, endA - barA, endA, cb.timeAt(cueBeat), 1, endA, 1.0, 1.0, 0.0,
                "echo-cut: too late to blend", ca, cb, ca.beatAt(endA - barA), cueBeat)
        }
        var (startA, endA) = window

        // B's cue: land B's main section (intro end) when A leaves, if B's intro is long enough;
        // otherwise start at B's first downbeat.
        val bBeatsInBlend = bars * a.beatsPerBar / fold
        val firstB = cb.nextDownbeat(cb.beatAt(b.audibleStartSec)).toDouble()
        val landing = b.introEndSec?.let { cb.beatAt(it) }
        var cueBeatB = if (landing != null && landing - bBeatsInBlend >= firstB - 1e-6) {
            // Keep the landing on a bar line of B.
            val raw = landing - bBeatsInBlend
            cb.nextDownbeat(raw).toDouble().takeIf { it <= landing } ?: firstB
        } else firstB

        // Vocals: if both decks sing during the blend, shorten it so A's vocal ends before B's starts.
        val reasonParts = mutableListOf("blend ${bars} bars")
        if (sings(a, startA, endA) && sings(b, cb.timeAt(cueBeatB), cb.timeAt(cueBeatB + bBeatsInBlend))) {
            val short = min(bars, 8)
            if (short < bars) {
                startA = ca.timeAt(ca.beatAt(endA) - short * a.beatsPerBar)
                cueBeatB += (bars - short) * a.beatsPerBar / fold
                bars = short
                reasonParts += "vocal clash -> $short bars"
            }
        }
        val startBeatA = ca.beatAt(startA)
        val swapBeat = startBeatA + (bars / 2) * a.beatsPerBar
        val swapA = ca.timeAt(swapBeat)
        val glideSec = if (abs(ratio - 1.0) > 0.002) 8 * barA else 0.0
        // A eases to the shared tempo over up to 8 bars before the blend (at least from `earliest`).
        val approachStartA = if (shared) max(earliest - minLeadSec, startA - 8 * barA) else startA
        if (shared) reasonParts += "tempos meet: A x${(speedA * 1000).roundToInt() / 1000.0}, B x${(ratio * 1000).roundToInt() / 1000.0}"
        return LiveMixPlan(LiveStyle.BLEND, startA, endA, cb.timeAt(cueBeatB), bars, swapA, ratio, fold, glideSec,
            reasonParts.joinToString(", "), ca, cb, startBeatA, cueBeatB, speedA, approachStartA)
    }

    /** B tempo multiplier (1, 2 or 0.5) that brings B's beat closest to A's. */
    fun bestFold(aBpm: Double, bBpm: Double): Double =
        listOf(1.0, 2.0, 0.5).minBy { abs(aBpm / (bBpm * it) - 1.0) }

    private fun sings(t: LiveTrack, from: Double, to: Double): Boolean {
        var sung = 0.0
        for (s in t.vocalSpans) sung += max(0.0, min(to, s.endInclusive) - max(from, s.start))
        return sung > 0.25 * (to - from)
    }
}
