package com.music.bitchord.djmix.core.learning

/** Strict causal windows for native-engine user feedback on one frozen transition. */
object TransitionTasteAttribution {
    private const val FRAMES_PER_MS = 48L
    const val SKIP_TAIL_MS = 5_000L
    private const val SKIP_TAIL_FRAMES = SKIP_TAIL_MS * FRAMES_PER_MS

    /** A skip is transition feedback only after B enters and no later than takeover + 5 s. */
    fun skip(
        firstInFrame: Long,
        takeoverFrame: Long,
        eventFrame: Long,
        outgoingPositionMs: Long,
        outgoingDurationMs: Long,
    ): TasteSignal? {
        if (outgoingDurationMs <= 0L || outgoingPositionMs < 0L ||
            outgoingPositionMs * 5L < outgoingDurationMs
        ) return null
        return completedSkip(firstInFrame, takeoverFrame, eventFrame)
    }

    /** Post-handover skips no longer need the outgoing-track position to reject early browsing. */
    fun completedSkip(firstInFrame: Long, takeoverFrame: Long, eventFrame: Long): TasteSignal? {
        if (firstInFrame < 0L || takeoverFrame < firstInFrame || eventFrame < firstInFrame ||
            eventFrame > takeoverFrame + SKIP_TAIL_FRAMES
        ) return null
        return TasteSignal.EarlySkipWithin15s
    }

    /** Crossing the landing backwards is a replay; other in-window backward seeks remain negative. */
    fun seek(
        firstInFrame: Long,
        takeoverFrame: Long,
        fromFrame: Long,
        toFrame: Long,
    ): TasteSignal? {
        if (firstInFrame < 0L || takeoverFrame < firstInFrame || fromFrame < 0L ||
            toFrame < 0L || toFrame >= fromFrame
        ) return null
        if (fromFrame >= takeoverFrame && toFrame < takeoverFrame) return TasteSignal.TransitionReplay
        return if (fromFrame in firstInFrame..takeoverFrame + SKIP_TAIL_FRAMES) {
            TasteSignal.SeekBackDuringMix
        } else null
    }
}
