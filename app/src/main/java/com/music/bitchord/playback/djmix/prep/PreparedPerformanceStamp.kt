package com.music.bitchord.playback.djmix.prep

import com.music.bitchord.playback.djmix.PreparedPair

/** Identity of frozen execution inputs, rather than the mutable progress of a pair. */
internal data class PreparedPerformanceStamp(
    val generation: Long,
    val planId: String?,
    val variantRevision: Long,
) {
    fun matches(pair: PreparedPair?): Boolean = pair != null && this == pair.performanceStamp()
}

internal fun PreparedPair.performanceStamp() = PreparedPerformanceStamp(
    generation, transitionPlanV1?.planId, variantRevision,
)
