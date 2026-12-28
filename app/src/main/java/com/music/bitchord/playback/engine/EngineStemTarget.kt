package com.music.bitchord.playback.engine

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.machine.MixMachine
import com.music.bitchord.djmix.core.machine.MixMachineConfig
import com.music.bitchord.playback.djmix.StemWindowPlanner
import com.music.bitchord.playback.smart.StemChunks

/** Tempo-interpolation allowance on each side of the plan's exact window (evidence is in mix time). */
private const val TARGET_SLACK_SEC = 2.0

/** Of a trimmed allowance, what stays before the window. Its start is the plan's own; tempo moves the end. */
private const val TARGET_SLACK_BEFORE_SEC = 0.2

/** A variant of an admitted recipe has a different deadline from a newly ranked placement. */
internal class EngineStemTarget private constructor(
    private val dry: TransitionPlanV1,
    val samePlan: Boolean,
    val recipeId: String,
    val exitMs: Long,
    val entryMs: Long,
    val overlapMs: Long,
    val requiredStemDecks: Set<DeckTarget>,
) {
    companion object {
        fun from(plan: TransitionPlanV1, dryVariant: Boolean): EngineStemTarget? {
            if (plan.requiredStems.isNotEmpty()) {
                if (!dryVariant) return null
                return EngineStemTarget(plan, true, plan.recipeId, plan.frozenExitMs, plan.frozenEntryMs,
                    plan.overlapDurationMs, plan.requiredStems.map { it.deck }.toSet())
            }
            if (plan.isFloor) return null
            val hint = plan.candidateEvidence?.assumed?.firstOrNull() ?: return null
            if (!hint.needsStems || hint.stemsReady != false || hint.exitMs < 0 || hint.entryMs < 0 || hint.overlapMs <= 0) return null
            // Older summaries only recorded needsStems. Preserve their two-deck prefetch.
            return EngineStemTarget(plan, false, hint.recipeId, hint.exitMs, hint.entryMs, hint.overlapMs,
                hint.requiredStemDecks.ifEmpty { DeckTarget.entries.toSet() })
        }
    }

    /** Live separation runs serially. An unused deck must not delay the exact-cache replan. */
    fun estimatedWindows(outSeconds: Double, inSeconds: Double): Pair<Pair<Double, Double>?, Pair<Double, Double>?> {
        fun bounds(deck: DeckTarget, startMs: Long, duration: Double): Pair<Double, Double>? {
            if (deck !in requiredStemDecks) return null
            val start = startMs / 1000.0
            val exact = StemWindowPlanner.exactStemWindow(0.0, duration, start, start + overlapMs / 1000.0)
            val exactSpan = exact.second - exact.first
            if (!exactSpan.isFinite() || exactSpan <= 0.0) return exact
            // The plan needs the exact window. Tempo interpolation gets what slack fits in the same
            // SCNet chunk count: a window just over a chunk boundary (20.68 s for two chunks) would
            // pay a whole extra chunk for no more plan audio.
            val maxSpan = StemChunks.maxSeconds(StemChunks.count(exactSpan)).coerceAtLeast(exactSpan)
            val endBound = if (duration.isFinite() && duration > 0.0) duration else exact.second + TARGET_SLACK_SEC
            val span = minOf(exactSpan + 2.0 * TARGET_SLACK_SEC, maxSpan, endBound).coerceAtLeast(exactSpan)
            val slack = span - exactSpan
            val low = maxOf(0.0, exact.second - span)
            val high = minOf(exact.first, endBound - span).coerceAtLeast(low)
            val before = if (slack >= 2.0 * TARGET_SLACK_SEC) TARGET_SLACK_SEC else minOf(TARGET_SLACK_BEFORE_SEC, slack / 2.0)
            val from = (exact.first - before).coerceIn(low, high)
            return from to from + span
        }
        return bounds(DeckTarget.OUT, exitMs, outSeconds) to bounds(DeckTarget.IN, entryMs, inSeconds)
    }

    fun deadlineMs(replacement: TransitionPlanV1? = null): Long = if (samePlan)
        dry.frozenExitMs - MixMachineConfig.DEFAULT.commitLeadMs(dry.barDurationMs)
    else MixMachine.fullUpgradeDeadlineMs(dry, replacement ?: dry.copy(frozenExitMs = exitMs))

    /** Plan IDs do not encode renderer variants. Require actual attachments and the same clocks. */
    fun accepts(plan: TransitionPlanV1): Boolean = refusalReason(plan) == null

    /** First [accepts] condition [plan] fails, or null when it accepts. Telemetry only. */
    fun refusalReason(plan: TransitionPlanV1): String? = when {
        plan.generation != dry.generation -> "generation"
        plan.outTrackId != dry.outTrackId || plan.inTrackId != dry.inTrackId -> "pair"
        plan.recipeId != recipeId -> "recipe"
        plan.frozenExitMs != exitMs -> "exit"
        plan.frozenEntryMs != entryMs -> "entry"
        plan.overlapDurationMs != overlapMs -> "overlap"
        plan.requiredStems.isEmpty() -> "no_required_stems"
        plan.attachedStems?.containsAll(plan.requiredStems) != true -> "not_attached"
        samePlan && plan.planId != dry.planId -> "plan_id"
        samePlan && plan.requiredStems != dry.requiredStems -> "required_stems"
        samePlan && plan.swapDownbeatMs != dry.swapDownbeatMs -> "swap_downbeat"
        samePlan && plan.tempoKnots != dry.tempoKnots -> "tempo_knots"
        else -> null
    }
}
