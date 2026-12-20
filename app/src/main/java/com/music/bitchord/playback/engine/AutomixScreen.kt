package com.music.bitchord.playback.engine

/**
 * What the screen shows of an engine mix, at one moment: the single source for the countdown,
 * "Mixing", the beat glow, the cover dissolve, the seek bar's mix marker and the point where the
 * player names B. Everything here is read off [EnginePlayer.MixTimeline] (the engine's live mix)
 * against the frame the listener hears; nothing reads a plan's own exit, overlap or handover
 * numbers, which are intentions, not what was rendered. Derived fresh on every read, so a seek,
 * a pause, a re-plan or a cancelled mix can never leave a visual on old moments.
 */
internal data class AutomixScreenState(
    /** The mix's id: the plan id for a planned mix, "fallback-<generation>" for the safety net. */
    val run: Run,
    val safetyNet: Boolean,
    val phase: Phase,
    /** Seconds the listener is from B's first sound: positive before it, negative once B is heard. */
    val secondsToMix: Double,
    /** Seconds from B's first sound to the takeover, and to A gone (both >= 0). */
    val takeoverSeconds: Double,
    val endSeconds: Double,
    /** One bar of the outgoing track, for the glow's pulse; 0 when unknown. */
    val barMs: Long,
) {
    // A script may be replayed, or re-anchored by a seek within one engine generation.
    // Progress is monotonic only within this exact placement of the script.
    data class Run(val id: String, val generation: Long, val outId: String, val inId: String, val firstIn: Long)
    val mixId get() = run.id
    val outId get() = run.outId
    val inId get() = run.inId

    fun retainsMarker(previous: Run?, playingId: String?) =
        phase == Phase.MIXING && previous == run && playingId == outId

    enum class Phase {
        /** B not heard yet: the countdown runs. */
        UPCOMING,
        /** B heard, A still the one the ear follows: "Mixing", glow, the cover dissolving to B. */
        MIXING,
        /** B has taken over; A is fading out: the cover and title are B, the glow finishes. */
        LANDED,
        /** A is gone: nothing left to show for this mix. */
        DONE,
    }

    /** Seconds since B's first sound (negative before it). */
    val mixSeconds: Double get() = -secondsToMix
    /** The seek bar's mix marker, on the outgoing track's own time, given its position now (before B is heard). */
    fun markerOnOutgoing(positionMs: Long): LongRange? {
        if (phase != Phase.UPCOMING) return null
        val start = positionMs + Math.round(secondsToMix * 1000.0)
        return start..(start + Math.round(endSeconds * 1000.0).coerceAtLeast(1_000L))
    }
}

internal object AutomixScreen {
    private const val RATE = 48_000.0

    fun derive(timeline: EnginePlayer.MixTimeline?, heardFrame: Long?): AutomixScreenState? {
        val t = timeline ?: return null
        val heard = heardFrame ?: return null
        val toMix = (t.firstIn - heard) / RATE
        val takeover = ((t.takeover - t.firstIn) / RATE).coerceAtLeast(0.0)
        val end = ((t.outSilent - t.firstIn) / RATE).coerceAtLeast(takeover)
        val since = -toMix
        val phase = when {
            since < 0.0 -> AutomixScreenState.Phase.UPCOMING
            since < takeover -> AutomixScreenState.Phase.MIXING
            since < end -> AutomixScreenState.Phase.LANDED
            else -> AutomixScreenState.Phase.DONE
        }
        val run = AutomixScreenState.Run(t.id, t.generation, t.outId, t.inId, t.firstIn)
        return AutomixScreenState(run, t.safetyNet, phase, toMix, takeover, end, t.barMs)
    }
}

/** FNV-1a 64 of [id]'s UTF-8 bytes, as the native engine hashes a script id (LiveMix.idHash). */
internal fun scriptIdHash(id: String): Long {
    var hash = -0x340d631b7bdddcdbL // 14695981039346656037
    for (byte in id.toByteArray(Charsets.UTF_8)) {
        hash = hash xor (byte.toLong() and 0xff)
        hash *= 0x100000001b3L
    }
    return hash
}
