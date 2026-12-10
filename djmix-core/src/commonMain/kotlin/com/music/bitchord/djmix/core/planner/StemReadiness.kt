package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.math.roundToLong

/**
 * Whether the exact stems a candidate needs are in hand now, for the tracks and windows that
 * candidate will actually play. Not device capacity, not "a backend exists", and not any other
 * window that happens to be cached: only the required kinds, on the candidate's own windows.
 *
 * A request without one takes stems on faith (host tools, tests); a request with one ranks only
 * arrangements that can execute.
 */
fun interface StemReadiness {
    fun ready(plan: TransitionPlanV1): Boolean
}

/** True when [plan] lists stems it cannot play without. */
val TransitionPlanV1.needsStems: Boolean get() = requiredStems.isNotEmpty()

/** Source milliseconds [deck] plays during this plan's overlap, loop regions included. */
fun TransitionPlanV1.sourceSpanMs(deck: DeckTarget): LongRange {
    val move = choreography
    val overlap = overlapDurationMs.toDouble()
    val (start, end) = if (deck == DeckTarget.OUT) frozenExitMs to outgoingAt(overlap) else frozenEntryMs to incomingAt(overlap)
    var low = minOf(start, end)
    var high = maxOf(start, end)
    val loopStart = if (deck == DeckTarget.OUT) move?.outgoingLoopStartSec else move?.incomingLoopStartSec
    val loopEnd = if (deck == DeckTarget.OUT) move?.outgoingLoopEndSec else move?.incomingLoopEndSec
    if (loopStart != null && loopEnd != null && loopEnd > loopStart) {
        low = minOf(low, (loopStart * 1000).roundToLong())
        high = maxOf(high, (loopEnd * 1000).roundToLong())
    }
    return low..high
}
