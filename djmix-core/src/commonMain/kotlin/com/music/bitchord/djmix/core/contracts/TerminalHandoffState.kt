package com.music.bitchord.djmix.core.contracts

import kotlinx.serialization.Serializable
import kotlin.math.roundToLong

/**
 * Absolute source frames this transition used, in the script sample rate.
 *
 * Ranges are half-open: [start, end). [firstStillPlayableInFrame] is the incoming
 * end, the first source frame of B the next transition may use as its outgoing start.
 * Render knots and gains are not derived from this record.
 */
@Serializable
data class TerminalHandoffState(
    val firstStillPlayableInFrame: Long,
    val outConsumedStartFrame: Long,
    val outConsumedEndFrame: Long,
    val inConsumedStartFrame: Long,
    val inConsumedEndFrame: Long,
    val handoverRenderFrame: Long,
) {
    companion object {
        fun fromGeometry(geometry: RenderGeometryV1, sampleRate: Int): TerminalHandoffState {
            require(sampleRate > 0) { "sampleRate must be positive, got $sampleRate" }
            fun sourceFrame(setup: DeckRenderSetupV1, mixSec: Double): Long {
                val local = knotPositionAt(setup.knotFrames, setup.knotPositions, mixSec * sampleRate)
                return (setup.regionStartSec * sampleRate + local).roundToLong()
            }
            val inboundEnd = sourceFrame(geometry.inbound, geometry.handoverMixSec)
            return TerminalHandoffState(
                firstStillPlayableInFrame = inboundEnd,
                outConsumedStartFrame = sourceFrame(geometry.out, 0.0),
                outConsumedEndFrame = sourceFrame(geometry.out, geometry.out.stopAtMixSec),
                inConsumedStartFrame = sourceFrame(geometry.inbound, geometry.incomingStartMixSec),
                inConsumedEndFrame = inboundEnd,
                handoverRenderFrame = (geometry.handoverMixSec * sampleRate).roundToLong(),
            )
        }
    }
}

/** Local knot position at a mix frame, extrapolating with the end segment past the last knot. */
internal fun knotPositionAt(frames: List<Double>, positions: List<Double>, frame: Double): Double {
    if (frames.isEmpty() || frames.size != positions.size) return 0.0
    if (frame <= frames[0]) return positions[0]
    val last = frames.lastIndex
    if (frame >= frames[last]) {
        val previous = maxOf(0, last - 1)
        val span = (frames[last] - frames[previous]).coerceAtLeast(1.0)
        return positions[last] + (frame - frames[last]) / span * (positions[last] - positions[previous])
    }
    var lo = 0
    var hi = last
    while (hi - lo > 1) {
        val mid = (lo + hi) ushr 1
        if (frames[mid] <= frame) lo = mid else hi = mid
    }
    val span = frames[hi] - frames[lo]
    val fraction = if (span <= 0.0) 0.0 else (frame - frames[lo]) / span
    return positions[lo] + (positions[hi] - positions[lo]) * fraction
}

fun TransitionScriptV1.stampTerminalHandoff(geometry: RenderGeometryV1, sampleRate: Int): TransitionScriptV1 {
    val handoff = TerminalHandoffState.fromGeometry(geometry, sampleRate)
    return if (terminalHandoff == handoff) this else copy(terminalHandoff = handoff)
}

fun TransitionPlanV1.stampTerminalHandoff(geometry: RenderGeometryV1, sampleRate: Int): TransitionPlanV1 {
    val handoff = TerminalHandoffState.fromGeometry(geometry, sampleRate)
    return if (terminalHandoff == handoff) this else copy(terminalHandoff = handoff)
}
