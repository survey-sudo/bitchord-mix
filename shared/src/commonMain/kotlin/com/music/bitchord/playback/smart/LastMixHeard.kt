package com.music.bitchord.playback.smart

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The last mix the engine actually handed over, taken from its heard receipt and plan.
 * [durationMs] is null when the receipt had no measured first-in/handover frames, and
 * [mismatchReason] is only set when the heard result differs from the plan and the reason is known.
 */
data class LastMixHeard(
    val planId: String,
    val generation: Long,
    val moveHeard: String,
    val durationMs: Long?,
    val plannedDurationMs: Long = 0L,
    val mismatchReason: String? = null,
)

/** Process memory only: replaced by the next completed mix, never persisted. */
object LastMixFeed {
    private val mutable = MutableStateFlow<LastMixHeard?>(null)
    val state: StateFlow<LastMixHeard?> = mutable.asStateFlow()

    fun publish(value: LastMixHeard?) {
        mutable.value = value
    }

    fun reset() {
        mutable.value = null
    }
}

fun formatHeardDuration(durationMs: Long): String {
    val tenths = (durationMs.coerceAtLeast(0L) + 50L) / 100L
    return "${tenths / 10}.${tenths % 10} s"
}

/** Compact popup copy: the move heard and its duration together, plus a known mismatch reason. */
fun lastMixHeardLine(last: LastMixHeard): String {
    val move = last.moveHeard.trim().ifBlank { "Unknown move" }
    val duration = last.durationMs?.let(::formatHeardDuration) ?: "duration not measured"
    val reason = last.mismatchReason?.trim()?.takeIf { it.isNotEmpty() }
    return listOfNotNull("$move · $duration", reason).joinToString(" · ")
}

/** Full plain sentence for TalkBack; never invents a move, duration or reason. */
fun lastMixHeardAccessible(last: LastMixHeard): String {
    val move = last.moveHeard.trim().ifBlank { "Unknown move" }
    val duration = last.durationMs?.let { "heard for ${formatHeardDuration(it)}" } ?: "duration not measured"
    val reason = last.mismatchReason?.trim()?.takeIf { it.isNotEmpty() }?.let { " $it." }.orEmpty()
    return "Last mix: $move, $duration.$reason"
}
