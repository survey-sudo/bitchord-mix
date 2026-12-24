package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.contracts.MixVerdict

/**
 * What the now-playing Automix line draws.
 *
 * [headline] is the one line that stays up: style, countdown, tempo and key.
 * [detail] is the diagnostic text (loop counts, what cleared them, a late
 * step and by how many milliseconds). The screen reads [headline] on its own
 * so the countdown does not rebuild the player, and reads [detail] only
 * while the line is expanded.
 *
 * [progress] runs from 0 when the countdown starts toward 1 as the mix
 * begins. Negative means there is no countdown to draw.
 */
data class AutomixStatus(
    val headline: String,
    val detail: String,
    val style: String,
    val progress: Float,
    /** Controller phase: idle/arm/mixing/echo/crossfade. */
    val state: String = "",
    /** Plan kind shown: Loop / Phrase 8-16 bars / Echo / Crossfade / Blend. */
    val planType: String = "",
    /** Overlap length in bars (0 when not phrase sized). */
    val bars: Int = 0,
    /** Tempo match of the pair in percent (100 = matched). */
    val tempoPct: Float = 0f,
    /** True once the shown countdown froze the rung. */
    val locked: Boolean = false,
    /** Planner rung behind this status, e.g. "Natural handoff" or "Beat blend". */
    val rung: String = "",
    /** Planner reason for that rung, e.g. "natural-end:before-smart-analysis-fallback-window". */
    val reason: String = "",
    /** Overlap length in bars. Zero is not proof that the decks are silent together. */
    val overlapBars: Int = 0,
    /** Deck overlap of the armed session, in ms. Negative means it was not measured. */
    val actualDeckOverlapMs: Long = -1L,
    /**
     * Seconds both songs are audible together, from the plan's simulated lane evidence
     * (`TransitionPlanV1.scoreParts`). Null when that evidence is absent — the UI then
     * makes no length claim instead of falling back to the planned overlap window.
     */
    val audibleOverlapSec: Double? = null,
    /** [audibleOverlapSec] in bars. Null alongside it when unmeasured. */
    val audibleOverlapBars: Double? = null,
    /** True only when the armed session itself is a clean handover. */
    val cleanHandover: Boolean = false,
    /** Raw renderer and clock diagnostics. The primary line does not show these. */
    val technicalDetail: String = "",
    /** Move name taken from the armed session, after stem-mode honesty. */
    val honestMove: String = "",
    /** Native 4-Stem, Native Vocal-Stem, Native LR4 EQ, or Clean Handover. */
    val engineTierLabel: String = "",
    /** Closed engine verdict for the live/upcoming transition, null while still preparing. */
    val verdict: MixVerdict? = null,
    /** Read-only receipt projection shown by the EngineMixReceipt sheet. */
    val receipt: AutomixReceiptUi? = null,
)
