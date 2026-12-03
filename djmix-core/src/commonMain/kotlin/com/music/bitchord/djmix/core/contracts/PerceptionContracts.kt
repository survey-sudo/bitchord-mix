package com.music.bitchord.djmix.core.contracts

import kotlinx.serialization.Serializable

/**
 * vc108 Wave 1-C: DJ-facing musical role of one structural phrase span.
 *
 * Coarser than [SectionType] on purpose: a DJ planner does not need twelve
 * section kinds, it needs to know what the bars *do* at the mixer — what can
 * be layered, what must not be cut mid-phrase, and where the energy sits.
 */
@Serializable
enum class DjPhraseRole {
    /** Leading bars with very little energy: filtered pads, ambience, sparse FX. */
    INTRO_SPARSE,
    /** Leading percussive bars: drums/hats only, atonal, safe to layer under anything. */
    INTRO_PERCUSSIVE,
    /** Sung narrative section: vocals present, moderate energy. */
    VERSE_VOCAL,
    /** Rising energy and density heading into a release. */
    BUILDUP_RISING,
    /** Maximum-energy instrumental release: full low end, no vocals. */
    DROP_PEAK,
    /** Maximum-energy sung release. */
    CHORUS_VOCAL,
    /** Beat-less valley: pads/vocals without kick or bass. */
    BREAKDOWN_BEATLESS,
    /** Tail with a steady, mixable groove still present. */
    OUTRO_GROOVE,
    /** Tail with monotonically falling level: exit before dead air, loop/wash support. */
    OUTRO_FADING,
    /** No usable signal. */
    DEAD_SILENCE,
}

/**
 * vc108 Wave 1-C: one classified phrase span on the track timeline, in the
 * [DjPhraseRole] vocabulary. Bar indices are 0-based against the track's own
 * downbeat grid; `endBar` is exclusive, `endMs` is the last covered ms.
 */
@Serializable
data class DjPhraseSpan(
    val startMs: Long,
    val endMs: Long,
    val startBar: Int = 0,
    val endBar: Int = 0,
    val role: DjPhraseRole,
    val confidence: Float = 0f,
) {
    init {
        require(endMs >= startMs) { "DjPhraseSpan endMs ($endMs) must be >= startMs ($startMs)" }
        require(endBar >= startBar) { "DjPhraseSpan endBar ($endBar) must be >= startBar ($startBar)" }
    }
}

/**
 * vc108 Wave 1-C: one timestamped lyric line interval, `[startMs, endMs)`,
 * parsed from a synced LRC file. The span covers the sung line plus its
 * natural run-up to the next line, capped at the track duration.
 */
@Serializable
data class LyricPhraseSpan(
    val startMs: Long,
    val endMs: Long,
) {
    init {
        require(endMs >= startMs) { "LyricPhraseSpan endMs ($endMs) must be >= startMs ($startMs)" }
    }

    /** True when [timeMs] falls inside this line's sung interval. */
    fun contains(timeMs: Long): Boolean = timeMs >= startMs && timeMs < endMs
}
