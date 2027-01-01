package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.RenderGeometryV1
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * A stylised exit for A's voice in a married stem blend: when A is still mid-line as B lands, the
 * voice is chopped in eighths, one syllable repeats twice as fast each time while it thins out, and
 * an echo carries it into B's own vocal entry. Without it A's voice simply fades mid-line.
 *
 * When A has no line end before the blend closes but B has a clean four-beat gap after the landing,
 * a fitted four-beat chop ([FITTED_BEATS]) closes inside that gap with B left untouched.
 *
 * Only the prepared audio of A changes. The plan, its ranking and its timing stay as chosen, and a
 * pair that does not qualify plays exactly as before.
 */
object VocalTakeoff {
    const val FITTED_PARAM = "fittedVocalChop"
    const val FITTED_BEATS = 4
    private const val DEFAULT_BEATS = 7

    /** [startSec] and [releaseSec] are mix time; [startFrame] and [beatFrames] are in A's region. */
    data class Cue(
        val startSec: Double, val releaseSec: Double, val startFrame: Int, val beatFrames: Double,
        val beats: Int = DEFAULT_BEATS,
    )

    class Audio(
        val left: FloatArray, val right: FloatArray, val vocalLeft: FloatArray, val vocalRight: FloatArray,
    )

    fun cue(plan: TransitionPlanV1, script: TransitionScriptV1, geometry: RenderGeometryV1): Cue? {
        val move = plan.choreography ?: return null
        val rack = script.vc108Rack ?: return null
        if (move.craft?.move != CraftMove.MARRIED || rack.vocalReleaseEndFrame == null || !move.beatMatched) return null
        if (DeckTarget.entries.any { deck -> script.stems.none { it.deck == deck && it.stem == StemKind.VOCALS } }) return null
        val out = geometry.out
        if (out.loopEndFrame > out.loopStartFrame) return null
        val beat = rack.beatSec
        val landing = (plan.swapDownbeatMs - plan.frozenExitMs) / 1000.0
        val fitted = plan.recipeParams[FITTED_PARAM] == 1.0
        val start: Double
        val release: Double
        val chopBeats: Double
        if (fitted) {
            start = landing
            chopBeats = FITTED_BEATS.toDouble()
            release = minOf(start + FITTED_TAIL_BEATS * beat, minOf(geometry.handoverMixSec, out.stopAtMixSec) - RELEASE_SEC)
            if (release < start + MIN_FITTED_TAIL_BEATS * beat) return null
        } else {
            // Measured from the plan, not from the rack: a rebuilt session is handed the script this already changed.
            val finish = (move.vocalFinishOffsetMs ?: return null) / 1000.0
            val sungBeats = (minOf(finish, move.incomingVocalDelayMs / 1000.0) - landing) / beat
            if (sungBeats < MIN_SUNG_BEATS) return null
            // A longer line keeps singing in whole bars, so the chop always ends as B's voice comes in.
            start = landing + 4 * floor((sungBeats - MIN_SUNG_BEATS) / 4) * beat
            chopBeats = CHOP_BEATS
            release = minOf(start + TAIL_BEATS * beat, minOf(geometry.handoverMixSec, out.stopAtMixSec) - RELEASE_SEC)
            if (release < start + MIN_TAIL_BEATS * beat) return null
        }
        fun position(sec: Double) = ScriptExecutionGuard.positionAt(out, sec * script.sampleRateHz)
        val from = position(start)
        val beatFrames = (position(start + chopBeats * beat) - from) / chopBeats
        if (from < beatFrames || position(release + RELEASE_SEC) >= out.frameCount) return null
        return Cue(start, release, from.roundToInt(), beatFrames, if (fitted) FITTED_BEATS else DEFAULT_BEATS)
    }

    /** A's region and its vocal stem with the voice re-cut from the cue on, or null when no voice is there to cut. */
    fun apply(
        cue: Cue, sampleRate: Int, left: FloatArray, right: FloatArray, vocalLeft: FloatArray, vocalRight: FloatArray,
    ): Audio? {
        val size = left.size
        if (right.size != size || vocalLeft.size != size || vocalRight.size != size) return null
        val fitted = cue.beats == FITTED_BEATS
        val z = cue.startFrame
        fun at(beats: Double) = (beats * cue.beatFrames).roundToInt()
        val minTail = if (fitted) MIN_FITTED_TAIL_BEATS else MIN_TAIL_BEATS
        if (z + at(minTail) >= size || z - at(1.0) < 0) return null
        fun power(a: FloatArray, b: FloatArray, from: Int, count: Int): Double {
            var sum = 0.0
            for (i in from until from + count) sum += a[i].toDouble() * a[i] + b[i].toDouble() * b[i]
            return sum / (2 * count)
        }
        val syllable = (-4..(if (fitted) 6 else 8)).map { it / 4.0 }
            .maxBy { power(vocalLeft, vocalRight, z + at(it), at(.5)) }
        val voice = power(vocalLeft, vocalRight, z + at(syllable), at(.5))
        if (voice < MIN_VOICE_POWER || voice < MIN_VOICE_SHARE * power(left, right, z + at(syllable), at(.5))) return null

        val source = arrayOf(vocalLeft, vocalRight)
        val tail = size - z
        val cut = Array(2) { FloatArray(tail) }
        val edge = (EDGE_SEC * sampleRate).roundToInt()
        fun put(atBeat: Double, fromBeat: Double, beats: Double, gain: Double = 1.0, pan: Double = 0.0) {
            val from = z + at(fromBeat)
            val to = at(atBeat)
            val count = at(beats)
            val fade = minOf(edge, count / 4)
            for (i in 0 until minOf(count, tail - to, size - from)) {
                val w = when {
                    i < fade -> sin(PI / 2 * i / fade)
                    i >= count - fade -> cos(PI / 2 * (i - (count - fade)) / fade)
                    else -> 1.0
                } * gain
                cut[0][to + i] += (source[0][from + i] * w * minOf(1.0, 1 - pan)).toFloat()
                cut[1][to + i] += (source[1][from + i] * w * minOf(1.0, 1 + pan)).toFloat()
            }
        }
        fun side(i: Int, width: Double) = if (i % 2 == 0) -width else width
        if (fitted) {
            for (i in 0 until 2) put(.5 * i, .5 * i, .42)
            for (i in 0 until 2) put(1 + .5 * i, syllable, .42, 1.0, side(i, .3))
            for (i in 0 until 4) put(2 + .25 * i, syllable, .21, .95, side(i, .45))
            for (i in 0 until 6) put(3 + .125 * i, syllable, .115, .88 - .05 * i, side(i, .6))
            thin(cut, sampleRate, cue.beatFrames, startBeat = 1.0, spanBeats = 2.75)
        } else {
            for (i in 0 until 4) put(.5 * i, .5 * i, .36)
            for (i in 0 until 4) put(2 + .5 * i, syllable, .42, 1.0, side(i, .3))
            for (i in 0 until 8) put(4 + .25 * i, syllable, .21, .95, side(i, .45))
            for (i in 0 until 8) put(6 + .125 * i, syllable, .115, .9 - .03 * i, side(i, .6))
            thin(cut, sampleRate, cue.beatFrames, startBeat = 2.0, spanBeats = 5.0)
        }

        // Dotted-eighth echo of the last beat, side to side.
        val echoFrom = at(if (fitted) 3.0 else 6.0)
        val echoCount = minOf(at(if (fitted) 3.75 else 7.0), tail) - echoFrom
        val echoRepeats = if (fitted) 4 else 6
        val echoDecay = if (fitted) .42 else .6
        val dry = Array(2) { cut[it].copyOfRange(echoFrom, echoFrom + echoCount) }
        for (repeat in 1..echoRepeats) {
            val offset = echoFrom + at(.75 * repeat)
            val gain = echoDecay.pow(repeat).toFloat()
            for (channel in 0..1) {
                val from = dry[if (repeat % 2 == 1) 1 - channel else channel]
                for (i in 0 until minOf(echoCount, tail - offset)) cut[channel][offset + i] += from[i] * gain
            }
        }

        fun rebuilt(mix: FloatArray, vocal: FloatArray, channel: Int): Pair<FloatArray, FloatArray> {
            val newMix = mix.copyOf()
            val newVocal = vocal.copyOf()
            for (i in maxOf(0, z - edge) until size) {
                val sung = if (i < z) (vocal[i] * cos(PI / 2 * (i - (z - edge)) / edge)).toFloat()
                    else cut[channel][i - z].coerceIn(-1f, 1f)
                newVocal[i] = sung
                newMix[i] = mix[i] - vocal[i] + sung
            }
            return newMix to newVocal
        }
        val (newLeft, newVocalLeft) = rebuilt(left, vocalLeft, 0)
        val (newRight, newVocalRight) = rebuilt(right, vocalRight, 1)
        return Audio(newLeft, newRight, newVocalLeft, newVocalRight)
    }

    fun retimed(script: TransitionScriptV1, cue: Cue): TransitionScriptV1 = script.copy(
        vc108Rack = script.vc108Rack?.copy(vocalReleaseEndFrame = (cue.releaseSec * script.sampleRateHz).roundToLong()))

    /** Second-order high-pass that climbs from 150 to 1100 Hz over the stuttered beats. */
    private fun thin(
        audio: Array<FloatArray>, sampleRate: Int, beatFrames: Double, startBeat: Double, spanBeats: Double,
    ) {
        val hop = sampleRate / 100
        val state = Array(2) { DoubleArray(2) }
        var from = 0
        while (from < audio[0].size) {
            val rise = ((from / beatFrames - startBeat) / spanBeats).coerceIn(0.0, 1.0)
            val k = tan(PI * 150 * (1100.0 / 150).pow(rise) / sampleRate)
            val b0 = 1 / (1 + sqrt(2.0) * k + k * k)
            val a1 = 2 * (k * k - 1) * b0
            val a2 = (1 - sqrt(2.0) * k + k * k) * b0
            for (channel in 0..1) {
                val s = state[channel]
                for (i in from until minOf(from + hop, audio[channel].size)) {
                    val x = audio[channel][i].toDouble()
                    val y = b0 * x + s[0]
                    s[0] = -2 * b0 * x - a1 * y + s[1]
                    s[1] = b0 * x - a2 * y
                    audio[channel][i] = y.toFloat()
                }
            }
            from += hop
        }
    }

    private const val CHOP_BEATS = 7.0
    private const val MIN_SUNG_BEATS = 6.5
    private const val TAIL_BEATS = 13.6
    private const val MIN_TAIL_BEATS = 9.0
    private const val FITTED_TAIL_BEATS = 6.75
    private const val MIN_FITTED_TAIL_BEATS = 4.0
    private const val RELEASE_SEC = .451
    private const val EDGE_SEC = .004
    private const val MIN_VOICE_POWER = 1e-4
    private const val MIN_VOICE_SHARE = .05
}
