package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.contracts.MixVerdict
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1

/** The four closed AutoMix ladder states surfaced to the listener, one to one with [MixVerdict]. */
enum class AutomixPillTier(val wire: String) {
    PLANNED("PLANNED"),
    FLOOR("FLOOR"),
    ABSTAIN_GAPLESS("ABSTAIN_GAPLESS"),
    THERMAL_DEFERRED("THERMAL_DEFERRED"),
}

/**
 * One-line live pill derived only from the engine's closed [MixVerdict]. No screen or
 * formatter guesses a ladder state; it formats this value.
 */
data class AutomixStatusPill(
    val tier: AutomixPillTier,
    val title: String,
    val cause: String? = null,
) {
    val label: String get() = if (cause.isNullOrBlank()) title else "$title · $cause"
}

/** DSP assist actually attached to the transition. */
enum class AutomixDspAssist(val label: String) {
    ERB_24_BAND("24-Band ERB"),
    VOCALS_2_STEM("2-Stem Vocals"),
    SCNET_4_STEM("4-Stem SCNet"),
    FILTER("Filter"),
    GAPLESS("Gapless"),
}

/** Active inference/runtime execution provider reported with the receipt. */
enum class AutomixExecutionProvider(val label: String) {
    CPU("CPU"),
    CPU_XNNPACK("CPU+XNNPACK"),
    QNN_GPU("QNN GPU"),
    QNN_HTP("QNN HTP"),
}

/** Subtle explicit ranking nudges offered in the receipt sheet. */
enum class AutomixRankingNudge(val label: String) {
    SHORTER_BLENDS("Shorter blends"),
    MORE_SUBTLE("More subtle"),
}

/**
 * Plain snapshot of the current/last engine transition shown by the receipt sheet. It is a
 * read-only view: the UI never computes overlap, move or provider truth itself.
 */
data class AutomixReceiptUi(
    val planId: String = "",
    val generation: Long = 0L,
    val plannedOverlapMs: Long? = null,
    val actualHeardOverlapMs: Long? = null,
    /**
     * Seconds both songs are audible together (plan lane evidence, `scoreParts`).
     * Null when absent — shown as not measured, never replaced by the planned window.
     */
    val audibleOverlapSec: Double? = null,
    /** [audibleOverlapSec] in bars. Null alongside it when unmeasured. */
    val audibleOverlapBars: Double? = null,
    val move: String = "",
    val archetype: String = "",
    val dspAssist: AutomixDspAssist = AutomixDspAssist.FILTER,
    val executionProvider: AutomixExecutionProvider = AutomixExecutionProvider.CPU,
    val heard: Boolean = false,
    val safetyNet: Boolean = false,
    val outcome: String = "",
)

/**
 * Total mapping from the engine's closed verdict to the one live pill. Null means the engine
 * does not have a closed verdict yet (preparing), so legacy/preparing copy remains untouched.
 */
/** Both-audible length from the plan's simulated lane evidence; null when never measured. */
fun TransitionPlanV1?.audibleOverlapSec(): Double? =
    this?.scoreParts?.get("audibleOverlapSec")?.takeIf { it.isFinite() && it >= 0.0 }

/** Both-audible length in bars from the plan's simulated lane evidence; null when absent. */
fun TransitionPlanV1?.audibleOverlapBars(): Double? =
    this?.scoreParts?.get("bothAudibleBars")?.takeIf { it.isFinite() && it >= 0.0 }

/** A swap where both songs are audible together for under one bar is a quick swap, never seamless. */
fun isQuickSwapAudible(audibleBars: Double?): Boolean = audibleBars != null && audibleBars < 1.0

fun automixStatusPill(verdict: MixVerdict?): AutomixStatusPill? = when (verdict) {
    null -> null
    is MixVerdict.Planned -> AutomixStatusPill(
        AutomixPillTier.PLANNED,
        if (isQuickSwapAudible(verdict.plan.audibleOverlapBars())) "Quick Swap" else "DJ Mix",
    )
    is MixVerdict.Floor -> AutomixStatusPill(AutomixPillTier.FLOOR, "Simple Crossfade")
    is MixVerdict.AbstainGapless -> AutomixStatusPill(
        AutomixPillTier.ABSTAIN_GAPLESS,
        "Clean Cut",
        humanGaplessCause(verdict.reason, verdict.detail),
    )
    is MixVerdict.ThermalDeferred -> AutomixStatusPill(
        AutomixPillTier.THERMAL_DEFERRED,
        "Cooling Down · Straight Through",
    )
}

/**
 * Concise human reason for a gapless abstention. Explicit detail keywords win so the engine's
 * own measured reason is never overwritten by a broad refusal category.
 */
fun humanGaplessCause(reason: RefusalReason, detail: String = ""): String {
    val text = detail.trim().lowercase()
    return when {
        "album" in text || reason == RefusalReason.ALBUM_ORDER_EXCLUDED -> "Album continuity"
        "free_tempo" in text || "free tempo" in text || "tempo" in text ||
            reason == RefusalReason.TEMPO_GAP_EXCEEDED -> "Free tempo"
        "vocal" in text || reason == RefusalReason.EXIT_MID_VOCAL ||
            reason == RefusalReason.ENTRY_MID_VOCAL -> "Vocal ending"
        else -> "Track mismatch"
    }
}

/**
 * Active DSP assist for the heard/armed plan. Attached stems are the execution truth; before a
 * session exists the frozen plan's own fallback metadata describes the zero-latency assist.
 */
fun automixDspAssistFor(
    plan: TransitionPlanV1?,
    verdict: MixVerdict?,
    attachedStemKinds: Set<String>? = null,
): AutomixDspAssist {
    if (verdict is MixVerdict.AbstainGapless || verdict is MixVerdict.ThermalDeferred) {
        return AutomixDspAssist.GAPLESS
    }
    if (plan == null || plan.recipeId == "FALLBACK_FADE" || plan.isFloor) {
        return AutomixDspAssist.FILTER
    }
    val kinds = attachedStemKinds ?: plan.attachedStems?.map { it.stem.name }?.toSet()
    if (!kinds.isNullOrEmpty()) {
        return if (kinds.all { it == "VOCALS" || it == "OTHER" }) {
            AutomixDspAssist.VOCALS_2_STEM
        } else {
            AutomixDspAssist.SCNET_4_STEM
        }
    }
    return AutomixDspAssist.ERB_24_BAND
}
