package com.music.bitchord.playback.engine

import com.music.bitchord.playback.smart.TrackAnalysis
import kotlin.math.roundToLong

/** Where the safety-net fade starts on A (a source frame at 48 kHz) and how long it runs. */
internal data class FallbackFade(val startFrame: Long, val lengthFrames: Long)

/**
 * The bottom rung of the engine's mix ladder: an equal-power fade from A into B at A's end, for when
 * no planned mix is armed (every attempt missed, analysis never landed, or a stream arrived late).
 * The old floor was the gapless join, which plays A to its very end and only then starts B: the
 * owner's "A finishes itself and jumps to B". This one ends where A's music ends (its analysed content
 * end, else the tape's end), lasts four of A's bars (6 to 12 s; 8 s with no tempo), and starts on one of
 * A's downbeats when the grid offers one near. It never starts sooner than [leadFrames] from [nowFrame],
 * so the renderer, which runs ahead of the playhead, has not passed it. Null when there is no room left.
 */
internal fun fallbackFadeFor(analysis: TrackAnalysis?, tapeFrames: Long, nowFrame: Long, leadFrames: Long): FallbackFade? {
    if (tapeFrames <= 0) return null
    val rate = 48_000.0
    val tapeSec = tapeFrames / rate
    val endSec = analysis?.contentEndTime?.takeIf { it.isFinite() && it > 10.0 && it <= tapeSec } ?: tapeSec
    val barSec = analysis?.bpm?.takeIf { it.isFinite() && it in 60.0..200.0 }?.let { 240.0 / it }
    val wanted = barSec?.let { (4 * it).coerceIn(6.0, 12.0) } ?: 8.0
    var startSec = endSec - wanted
    if (barSec != null) {
        analysis?.downbeats.orEmpty().filter { it in (startSec - barSec)..(startSec + barSec / 2) && endSec - it >= 4.0 }
            .maxOrNull()?.let { startSec = it }
    }
    val earliest = (nowFrame + leadFrames) / rate
    if (startSec < earliest) startSec = earliest
    val lengthSec = endSec - startSec
    if (lengthSec < 1.5) return null
    return FallbackFade((startSec * rate).roundToLong(), (lengthSec * rate).roundToLong())
}
