package com.music.bitchord.djmix.core.console

import kotlin.math.PI
import kotlin.math.cos

enum class ConsoleGainLane {
    DECK_A_LINEAR, DECK_A_DB, DECK_B_LINEAR, DECK_B_DB, CROSSFADE,
}

enum class ConsoleRampCurve {
    LINEAR, SMOOTHSTEP, COSINE;

    internal fun shape(fraction: Double): Double = when (this) {
        LINEAR -> fraction
        SMOOTHSTEP -> fraction * fraction * (3.0 - 2.0 * fraction)
        COSINE -> (1.0 - cos(PI * fraction)) * 0.5
    }
}

/** A glide starts at the old lane's value at [outputFrame], even if it interrupts another glide. */
class ConsoleGainEvent(
    val outputFrame: Long,
    val lane: ConsoleGainLane,
    val target: Float,
    val durationFrames: Int,
    val curve: ConsoleRampCurve = ConsoleRampCurve.SMOOTHSTEP,
) {
    init {
        require(outputFrame >= 0 && durationFrames > 0)
        require(target.isFinite())
        require(when (lane) {
            ConsoleGainLane.DECK_A_LINEAR, ConsoleGainLane.DECK_B_LINEAR -> target >= 0f
            ConsoleGainLane.DECK_A_DB, ConsoleGainLane.DECK_B_DB -> target in -120f..120f
            ConsoleGainLane.CROSSFADE -> target in 0f..1f
        })
    }
}

/** Non-decreasing output-frame order; events at the same frame are applied in FIFO order. */
interface ConsoleAutomationSource {
    fun peek(): ConsoleGainEvent?
    fun removeFirst()
}

internal class ConsoleGainRamp(initial: Double) {
    private var startFrame = 0L
    private var duration = 0
    private var from = initial
    private var to = initial
    private var curve = ConsoleRampCurve.LINEAR

    fun valueAt(frame: Long): Double {
        val elapsed = frame - startFrame
        if (elapsed >= duration) return to
        if (elapsed <= 0) return from
        return from + (to - from) * curve.shape(elapsed.toDouble() / duration)
    }

    fun apply(event: ConsoleGainEvent) {
        from = valueAt(event.outputFrame)
        to = event.target.toDouble()
        startFrame = event.outputFrame
        duration = event.durationFrames
        curve = event.curve
    }
}
