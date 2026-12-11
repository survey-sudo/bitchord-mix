package com.music.bitchord.djmix.core.contracts

import kotlinx.serialization.Serializable
import kotlin.math.roundToLong

/**
 * Physical absolute source frames this transition used, in the script sample rate.
 *
 * [firstStillPlayableInFrame] is the physical incoming handover frame (`handoverTrackSec * sampleRate`),
 * constraining the next transition to `next.outConsumedStartFrame >= firstStillPlayableInFrame`.
 * On looped decks, source playback wraps through `[loopStartFrame, loopEndFrame)` until release,
 * so [outConsumedStartFrame]/[outConsumedEndFrame] and [inConsumedStartFrame]/[inConsumedEndFrame]
 * record physical start/end read frames mapped via the same loop-wrap rule as the host renderer.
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
            fun physicalSourceFrame(setup: DeckRenderSetupV1, mixSec: Double): Long {
                val unwrapped = canonicalKnotPositionAt(setup, mixSec * sampleRate)
                val physical = canonicalPhysicalPosition(setup, unwrapped)
                return (setup.regionStartSec * sampleRate + physical).roundToLong()
            }
            val inboundEnd = (geometry.handoverTrackSec * sampleRate).roundToLong()
            return TerminalHandoffState(
                firstStillPlayableInFrame = inboundEnd,
                outConsumedStartFrame = physicalSourceFrame(geometry.out, 0.0),
                outConsumedEndFrame = physicalSourceFrame(geometry.out, geometry.out.stopAtMixSec),
                inConsumedStartFrame = physicalSourceFrame(geometry.inbound, geometry.incomingStartMixSec),
                inConsumedEndFrame = inboundEnd,
                handoverRenderFrame = (geometry.handoverMixSec * sampleRate).roundToLong(),
            )
        }
    }
}

/**
 * Local unwrapped knot position at a mix frame, matching `canonicalPositionAt` in
 * `native/loopmix/loop_mix_host_script.h`: `runOn` extrapolates at rate 1.0; otherwise
 * uses the segment containing `lastFrame - 1.0`, clamped to `0.85..1.15`.
 */
internal fun canonicalKnotPositionAt(setup: DeckRenderSetupV1, frame: Double): Double {
    val frames = setup.knotFrames
    val positions = setup.knotPositions
    if (frames.isEmpty() || frames.size != positions.size) return 0.0
    if (frame <= frames[0]) return positions[0]
    val last = frames.lastIndex
    if (frame >= frames[last]) {
        if (last == 0) return positions[0]
        val probe = frames[last] - 1.0
        var hi = upperBound(frames, probe).coerceIn(1, last)
        val dt = frames[hi] - frames[hi - 1]
        val rate = if (setup.runOn) 1.0
            else if (dt <= 0.0) 1.0
            else ((positions[hi] - positions[hi - 1]) / dt).coerceIn(0.85, 1.15)
        return positions[last] + (frame - frames[last]) * rate
    }
    val hi = upperBound(frames, frame)
    val lo = if (hi == 0) 0 else hi - 1
    val next = minOf(lo + 1, last)
    val span = frames[next] - frames[lo]
    val fraction = if (span <= 0.0) 0.0 else (frame - frames[lo]) / span
    return positions[lo] + (positions[next] - positions[lo]) * fraction
}

/**
 * Physical local buffer position from an unwrapped knot position, matching
 * `canonicalPhysicalPosition` in `native/loopmix/loop_mix_host_script.h`.
 */
internal fun canonicalPhysicalPosition(setup: DeckRenderSetupV1, position: Double): Double {
    val loopLength = (setup.loopEndFrame - setup.loopStartFrame).toDouble()
    if (loopLength <= 0.0 || position < setup.loopEndFrame.toDouble()) return position
    val releaseAt = setup.releaseAtFrame ?: Double.POSITIVE_INFINITY
    if (position < releaseAt) {
        return setup.loopStartFrame + ((position - setup.loopStartFrame) % loopLength)
    }
    return setup.loopEndFrame + (position - releaseAt)
}

private fun upperBound(values: List<Double>, target: Double): Int {
    var lo = 0
    var hi = values.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (values[mid] <= target) lo = mid + 1 else hi = mid
    }
    return lo
}

fun TransitionScriptV1.stampTerminalHandoff(geometry: RenderGeometryV1, sampleRate: Int): TransitionScriptV1 {
    val handoff = TerminalHandoffState.fromGeometry(geometry, sampleRate)
    return if (terminalHandoff == handoff) this else copy(terminalHandoff = handoff)
}

fun TransitionPlanV1.stampTerminalHandoff(geometry: RenderGeometryV1, sampleRate: Int): TransitionPlanV1 {
    val handoff = TerminalHandoffState.fromGeometry(geometry, sampleRate)
    return if (terminalHandoff == handoff) this else copy(terminalHandoff = handoff)
}
