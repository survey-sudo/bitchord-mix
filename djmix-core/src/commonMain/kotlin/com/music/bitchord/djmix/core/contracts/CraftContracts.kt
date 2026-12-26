package com.music.bitchord.djmix.core.contracts

import kotlinx.serialization.Serializable

@Serializable
enum class PayoffKind { DROP, CHORUS_PAYOFF }

/** A bar whose downbeat pays off what came before it: where a blend wants to land in the incoming song. */
@Serializable
data class PayoffBar(
    val bar: Int,
    val timeMs: Long,
    val kind: PayoffKind,
    val score: Float,
    /** Sub-bass over the next four bars against the four before, dB. */
    val subRiseDb: Float,
    /** 0..1: how hard the eight bars before it build. */
    val buildTension: Float,
)

/** One or two whole bars, starting on an even bar of a phrase, that repeat without cutting a word. */
@Serializable
data class HookLoop(
    val startBar: Int,
    val bars: Int,
    val startMs: Long,
    val endMs: Long,
    val score: Float,
    /** 1 = no voice crosses the loop's end. */
    val vocalClosure: Float,
    val hookSalience: Float,
    /** Average voice presence inside the loop. */
    val vocal: Float,
    /** Beat offset of the loop start inside [startBar] (0 = bar-aligned). Beat-offset loops are
     *  whole bars starting on a pickup beat; only hook-and-drop may use them. */
    val startBeatInBar: Int = 0,
    /** Original beat-aligned start when [startMs] was dip-shifted to a vocal dip (the deck
     *  still exits on this beat; only the loop cut point moves). -1 = no shift. */
    val beatStartMs: Long = -1,
    /** Reserved slot appended by the detector for hook-and-drop only; loop-carry never anchors on it. */
    val reservedSlot: Boolean = false,
) {
    /** The beat the deck exits on: [beatStartMs] when dip-shifted, else [startMs]. */
    val exitBeatMs: Long get() = beatStartMs.takeIf { it > 0 } ?: startMs
}

/**
 * What a DJ would mark on a song, measured once per track. Arrays hold one entry per bar of [barStartMs];
 * bar `i` ends where bar `i + 1` starts and the last one at [endMs].
 */
@Serializable
data class CraftFeaturesV1(
    val barStartMs: List<Long>,
    val endMs: Long,
    /** Phrases start on bars where `(bar - phraseOffset) % 4 == 0`. */
    val phraseOffset: Int,
    /** Same for eight-bar phrases, 0..7; always `phraseOffset` or `phraseOffset + 4`. */
    val phraseOffset8: Int,
    val phraseConfidence: Float,
    /** Mean power per bar in dBFS: under 150 Hz, 150-500, 500-2500, over 2500. */
    val subDb: List<Float>,
    val lowMidDb: List<Float>,
    val midDb: List<Float>,
    val highDb: List<Float>,
    val rmsDb: List<Float>,
    /** Onsets per second. */
    val onsetRate: List<Float>,
    /** Mean voice presence 0..1. */
    val vocal: List<Float>,
    /** 0..1 for a landing on this bar's downbeat. */
    val payoff: List<Float>,
    /** Median [rmsDb] of the song's loud body. */
    val coreRmsDb: Float,
    val payoffs: List<PayoffBar> = emptyList(),
    /** Best first, at most four, all in the song's second half. */
    val loops: List<HookLoop> = emptyList(),
    /** Share of onset strength above 4 kHz on each sixteenth of a bar; sums to 1, empty when unknown. */
    val hats16: List<Float> = emptyList(),
    /** .5 = straight sixteenths, about .67 = full triplet swing. */
    val swing: Float = .5f,
    /** 0..1 share of the song's energy that is percussive. */
    val percussive: Float = 0f,
) {
    val bars: Int get() = barStartMs.size
    fun isPhraseStart(bar: Int): Boolean = (bar - phraseOffset).mod(4) == 0
    fun isEightBarStart(bar: Int): Boolean = (bar - phraseOffset8).mod(8) == 0
}

@Serializable
enum class CraftMove(
    /** The name a listener sees; null where the plan's technique already names the move. */
    val displayName: String?,
) {
    MARRIED(null),
    CROSSING_FILTERS("Crossing Filters"),
    PHRASE_LOOP_CARRY("Phrase Loop Carry"),
    HOOK_BUILD_DROP("Hook Build & Drop"),
}

/** Why B is thinned while it plays under A. */
@Serializable
data class TeaseMask(
    /** The keys rub: B brings only its drums until the landing. */
    val keyClash: Boolean = false,
    /** The hats would flam: B's top stays shut until the landing, and A's closes as B takes over. */
    val grooveClash: Boolean = false,
    /** Both songs sing at once for longer than a trade: A leads before the landing, B after it. */
    val vocalClash: Boolean = false,
    /** Tier 1 trading: both sing at least 2 s in the window but overlap at most 1.2 s, so the
     * momentarily inactive deck takes only a -3 dB vocal-band notch while the other sings. */
    val vocalTrading: Boolean = false,
)

/**
 * The three phases of a beat-matched blend. B is heard under A for [teaseBars] without its bass, the landing on a
 * phrase of B hands over bass and lead, and A darkens under B for [carryBars].
 */
@Serializable
data class CraftBlend(
    val move: CraftMove,
    val teaseBars: Int,
    val carryBars: Int,
    val mask: TeaseMask = TeaseMask(),
)
