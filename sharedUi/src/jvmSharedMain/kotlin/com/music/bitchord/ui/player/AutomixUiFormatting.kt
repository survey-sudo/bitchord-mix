package com.music.bitchord.ui.player

import com.music.bitchord.djmix.core.contracts.MixVerdict
import com.music.bitchord.playback.smart.AutomixStatus
import com.music.bitchord.playback.smart.AutomixReceiptUi
import com.music.bitchord.playback.smart.automixStatusPill
import com.music.bitchord.playback.smart.MixInspectorPhase
import com.music.bitchord.playback.smart.MixInspectorState
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Show the frozen plan's delta, with locale-independent signed hundredths. */
fun inspectorTasteBadge(tasteAdjustment: Double, learningEnabled: Boolean): String? {
    if (!learningEnabled || !tasteAdjustment.isFinite() || abs(tasteAdjustment) < 0.01) return null
    val cents = round(abs(tasteAdjustment) * 100.0).toLong()
    val sign = if (tasteAdjustment < 0.0) "-" else "+"
    return "your taste: $sign${cents / 100}.${(cents % 100).toString().padStart(2, '0')}"
}

/** Reformat safely after republishing, including removal of a now-disabled badge. */
fun inspectorWhyText(reason: String, tasteAdjustment: Double, learningEnabled: Boolean): String {
    var placement = reason.trim()
    while (TASTE_SUFFIX.containsMatchIn(placement)) {
        placement = TASTE_SUFFIX.replace(placement, "").trimEnd()
    }
    return listOfNotNull(
        placement.takeIf { it.isNotEmpty() },
        inspectorTasteBadge(tasteAdjustment, learningEnabled),
    ).joinToString(" · ")
}

/** A handoff changes only held badge visibility; a matching key may refresh all fields. */
fun inspectorHeldSnapshot(held: MixInspectorState, live: MixInspectorState?): MixInspectorState =
    if (live != null && live.key == held.key) live else held.copy(learningEnabled = live?.learningEnabled == true)

private val TASTE_SUFFIX = Regex("(?:\\s*·\\s*)?your taste: [+-]\\d+\\.\\d{2}\\s*$")

internal fun preferredAutomixMove(vararg labels: String?): String? {
    val candidates = labels.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
    return automixMoveTitle(
        candidates.firstOrNull {
            !it.equals("crossfade", true) && !it.startsWith("classic crossfade", true) &&
                !it.startsWith("recovery crossfade", true)
        },
    )
}

/**
 * The name a listener sees for a move. The execution descriptor appends the
 * engine that rendered it ("Phrase Blend · LR4 EQ", "Dub-Echo Bridge · Native");
 * that says how the mix was built, not what it sounds like, so the chip and the
 * popup headline drop it and Technical details keeps it. Every other part of a
 * name ("Filter Wash · Echo") is kept as it is.
 */
fun automixMoveTitle(raw: String?): String? {
    val parts = raw?.split(" · ")?.map(String::trim)?.filter(String::isNotEmpty) ?: return null
    val kept = parts.filterIndexed { index, part -> index == 0 || part !in ENGINE_TIER_SUFFIXES }
        .map { if (it.startsWith("FDN ")) "Reverb " + it.removePrefix("FDN ") else it }
    return kept.joinToString(" · ").takeIf(String::isNotEmpty)
}

private val ENGINE_TIER_SUFFIXES = setOf("LR4 EQ", "Native", "Organic", "4-Stem", "Vocal-Stem")

/** The single player label. Diagnostic headlines never escape into the chip. */
fun automixChipLabel(
    status: AutomixStatus?,
    inspector: MixInspectorState?,
    showMoved: Boolean = true,
): String? {
    if (status == null) return null
    if (inspector != null && inspector.phase in INACTIVE_INSPECTOR_PHASES) return null
    val recipe = preferredAutomixMove(status.planType, inspector?.recipeName)
    val headline = status.headline.trim().trimEnd('.').removeSuffix(" · locked").trim()
    return when (status.state) {
        "echo" -> "Ending with echo-out"
        "mixing" -> recipe?.let { "Mixing · $it" } ?: "Mixing"
        "ready", "arming" -> {
            val countdown = COUNTDOWN.find(headline)
            if (recipe != null && countdown != null) "$recipe in ${countdown.groupValues[1]}" else null
        }
        "preparing" -> when {
            status.style == "moved" && showMoved ->
                MOVED_TARGET.find(headline)?.let { "Moved to ${it.groupValues[1]} · stems ready soon" }
                    ?: preparationLabel(status.progress)
            PREPARATION_STAGE_PREFIXES.any { headline.startsWith(it) } -> headline
            else -> preparationLabel(status.progress)
        }
        else -> null
    }
}

/**
 * The live ladder pill, 1:1 with the engine's closed verdict. Null while the engine has not
 * chosen a ladder state yet, so legacy/preparing copy is never overwritten by a guess.
 */
fun automixStatusPillLabel(status: AutomixStatus?): String? =
    automixStatusPill(status?.verdict)?.label

/**
 * The tier pill names this moment only when the verdict is not a planned mix:
 * a floor crossfade, a gapless pass or a thermal pause must be said plainly,
 * while a planned mix is better described by its countdown or move name.
 */
internal fun automixPillWins(status: AutomixStatus?): Boolean = when (status?.verdict) {
    is MixVerdict.Floor, is MixVerdict.AbstainGapless, is MixVerdict.ThermalDeferred -> true
    else -> false
}

/** Card headline: countdown/move chip for a planned mix, tier pill for every other verdict. */
internal fun automixCardHeadline(status: AutomixStatus?, chip: String?): String? =
    if (automixPillWins(status)) automixStatusPillLabel(status) ?: chip else chip ?: automixStatusPillLabel(status)

/**
 * Expanded card detail: the reason line plus the status detail with the move name
 * (and any repeated headline) removed, so nothing is said twice. When a length was
 * planned but the audible length was never measured, that absence is said outright.
 */
internal fun automixCardDetail(status: AutomixStatus?): String {
    if (status == null) return ""
    val moveNames = listOfNotNull(
        automixMoveTitle(status.honestMove.ifBlank { status.rung }),
        automixMoveTitle(status.honestMove),
        automixMoveTitle(status.rung),
        automixMoveTitle(status.planType),
        status.honestMove.takeIf { it.isNotBlank() },
        status.rung.takeIf { it.isNotBlank() },
    ).distinct()
    // The heading already names the move or the verdict, so the line below it
    // starts at the overlap: drop the reason line's rung prefix.
    var why = automixReasonLine(status)
    for (move in moveNames) {
        val stripped = listOf("$move, ", "$move — ", "$move · ", "$move - ")
            .firstOrNull { why.startsWith(it) }?.let { why.removePrefix(it) }
        if (stripped != null) { why = stripped; break }
        if (why == move) { why = ""; break }
    }
    var detail = status.detail.trim()
    val headline = status.headline.trim()
    if (headline.isNotEmpty() && detail.startsWith(headline)) {
        detail = detail.removePrefix(headline).trim().trimStart('·', '-', '—').trim()
    }
    // Say each thing once: drop segments that only restate the move name
    // (including forms like "Simple crossfade" under a Crossfade verdict).
    val detailText = detail.split(" · ").map { it.trim() }.filter { segment ->
        val lower = segment.lowercase()
        segment.isNotEmpty() && moveNames.none { move ->
            val m = move.lowercase()
            lower == m || (lower.endsWith(" $m") && segment.split(" ").size <= 3)
        }
    }.joinToString(" · ")
    val parts = listOfNotNull(why.takeIf { it.isNotBlank() }, detailText.takeIf { it.isNotBlank() })
    val joined = parts.joinToString(" · ")
        .replace(" — ", " · ")
        .replaceFirstChar { it.uppercaseChar() }
    val audibleMissing = status.audibleOverlapSec == null && status.audibleOverlapBars == null &&
        !status.cleanHandover && status.overlapBars > 0
    return if (audibleMissing && joined.isNotBlank()) {
        "$joined · how long both songs were audible isn't measured here"
    } else joined
}

/** The caption shown while a mix runs: its headline and tempo line, tied to that mix's inspector key. */
internal data class AutomixCaptionHeld(
    val headline: String?,
    val detail: String?,
    val mixKey: com.music.bitchord.playback.smart.MixInspectorKey? = null,
)

/**
 * What the player caption shows, and the snapshot to hold.
 *
 * At the hand-over the live status already describes the *next* pair, while
 * the mix just landed is still ending. The caption keeps describing the mix
 * being heard — captured while it was mixing — until that mix is no longer
 * running, and only then follows the live (next) pair. The hold is tied to
 * the mix's inspector key: a skip, seek or queue change publishes a new key
 * (or no RUNNING phase for it), which clears the hold even if some earlier
 * generation still reads RUNNING.
 */
internal fun automixCaptionDisplay(
    statusState: String?,
    inspectorPhase: MixInspectorPhase?,
    liveMixKey: com.music.bitchord.playback.smart.MixInspectorKey?,
    liveHeadline: String?,
    liveDetail: String?,
    held: AutomixCaptionHeld?,
    liveCurrentId: String? = null,
): Pair<AutomixCaptionHeld, AutomixCaptionHeld?> {
    val mixingNow = statusState == "mixing" || statusState == "echo"
    if (mixingNow) {
        val captured = AutomixCaptionHeld(liveHeadline, liveDetail, liveMixKey)
        return captured to captured
    }
    if (held != null && held.mixKey != null && held.mixKey == liveMixKey &&
        inspectorPhase == MixInspectorPhase.RUNNING
    ) return held to held
    // After the hand-over the inspector already describes the next pair, but the
    // heard mix's tail is still sounding under the incoming song. Hold until that
    // song stops being the playing track (skip/seek away), the next mix starts
    // running, or this mix is captured again above. A seek back to the outgoing
    // song has liveCurrentId == outId, so it releases instead of holding.
    if (held != null && held.mixKey != null && liveCurrentId != null &&
        held.mixKey.inId == liveCurrentId && liveMixKey != held.mixKey &&
        inspectorPhase != MixInspectorPhase.RUNNING
    ) return held to held
    return AutomixCaptionHeld(liveHeadline, liveDetail) to null
}

data class AutomixReceiptRow(val label: String, val value: String)

/** Short receipt overlap copy; an unmeasured value is shown as absent, never as 0 ms. */
fun formatReceiptOverlapMs(ms: Long?): String {
    if (ms == null || ms < 0L) return "—"
    val tenths = (ms + 50L) / 100L
    return "${tenths / 10}.${tenths % 10} s"
}

/**
 * Both-audible length as one short estimate value. It comes from the planner's
 * lane simulation, not a measurement, so it always carries "about".
 */
internal fun formatAudibleOverlap(sec: Double?, bars: Double?): String {
    if (sec == null && bars == null) return "—"
    val secText = sec?.takeIf { it.isFinite() }?.let { formatReceiptOverlapMs((it * 1000.0).roundToLong()) }
    return when {
        bars != null && bars >= 1.0 -> {
            val n = bars.roundToInt().coerceAtLeast(1)
            "about $n ${if (n == 1) "bar" else "bars"}"
        }
        secText != null -> "about $secText"
        else -> "under 1 bar"
    }
}

/** Plain words for how the blend was made; engine tier names stay out of the sheet. */
internal fun receiptBlendWords(assist: com.music.bitchord.playback.smart.AutomixDspAssist?): String =
    when (assist) {
        com.music.bitchord.playback.smart.AutomixDspAssist.ERB_24_BAND -> "EQ shaping"
        com.music.bitchord.playback.smart.AutomixDspAssist.VOCALS_2_STEM -> "Vocals separated out"
        com.music.bitchord.playback.smart.AutomixDspAssist.SCNET_4_STEM -> "Song parts separated out"
        com.music.bitchord.playback.smart.AutomixDspAssist.FILTER -> "Filter sweep"
        com.music.bitchord.playback.smart.AutomixDspAssist.GAPLESS -> "No crossfade"
        null -> "—"
    }

/**
 * Read-only EngineMixReceipt sheet rows. Values come from the engine snapshot, not the UI.
 * A fallback receipt names the crossfade that was heard, never the planned move.
 */
fun automixReceiptRows(
    receipt: AutomixReceiptUi?,
    inspector: MixInspectorState?,
): List<AutomixReceiptRow> {
    val fallback = receipt?.safetyNet == true || receipt?.outcome == "FALLBACK"
    if (fallback) {
        // The planned mix never played, so its numbers say nothing here. Only the
        // crossfade that did play is described, and only as far as it is known.
        return buildList {
            add(AutomixReceiptRow("Move", "Fallback crossfade"))
            receipt?.actualHeardOverlapMs?.takeIf { it >= 0L }?.let {
                add(AutomixReceiptRow("Crossfade that played", formatReceiptOverlapMs(it)))
            }
        }
    }
    // Played straight through: a planned move that never sounded must not be listed.
    if (receipt?.dspAssist == com.music.bitchord.playback.smart.AutomixDspAssist.GAPLESS) {
        return listOf(AutomixReceiptRow("Move", "No mix, straight into the next song"))
    }
    val plannedMove = receipt?.move?.trim().orEmpty().ifBlank {
        inspector?.honestMoveName?.trim().orEmpty().ifBlank {
            inspector?.recipeName?.trim().orEmpty().ifBlank { "—" }
        }
    }
    val move = automixMoveTitle(plannedMove) ?: plannedMove
    return listOf(
        AutomixReceiptRow(
            "Both together",
            formatAudibleOverlap(receipt?.audibleOverlapSec, receipt?.audibleOverlapBars),
        ),
        AutomixReceiptRow("Move", move),
        AutomixReceiptRow("How it was blended", receiptBlendWords(receipt?.dspAssist)),
    )
}

/** Visible readiness retains text and symbols, independent of the palette. */
fun inspectorReadinessText(state: MixInspectorState): String {
    fun mark(done: Boolean) = if (done) "✓" else "✗"
    val required = state.stemCount?.coerceAtLeast(0)
    val stems = when {
        required == null -> "—"
        required == 0 -> "not required"
        state.stemsReady == true -> "$required/$required"
        state.stemsReady == false -> "0/$required"
        else -> "—/$required"
    }
    return "Analysis ${mark(analysisReady(state))} · Plan ${mark(planReady(state))} · " +
        "Stems $stems · Renderer ${mark(rendererReady(state))}"
}

/** Worded readiness for TalkBack; a cancelled phase cannot imply completed work. */
fun inspectorReadinessContentDescription(state: MixInspectorState): String {
    fun status(done: Boolean) = if (done) "ready" else "not ready"
    val required = state.stemCount?.coerceAtLeast(0)
    val stems = when {
        required == null -> "Stems readiness unknown"
        required == 0 -> "Stems not required"
        state.stemsReady == true -> "Stems $required of $required ready"
        state.stemsReady == false -> "Stems 0 of $required ready"
        else -> "Stems readiness unknown, $required required"
    }
    return "Readiness: Analysis ${status(analysisReady(state))}. " +
        "Plan ${status(planReady(state))}. $stems. Renderer ${status(rendererReady(state))}."
}

/** Compose supplies the live system duration scale on Android and other hosts. */
fun automixReducedMotionEnabled(reduceAnimation: Boolean, systemDurationScale: Float): Boolean =
    reduceAnimation || systemDurationScale == 0f

/** The inspector snaps to measured progress when either motion preference disables animation. */
fun automixPlayheadAnimationDurationMillis(reducedMotion: Boolean): Int = if (reducedMotion) 0 else 250

private fun analysisReady(state: MixInspectorState): Boolean =
    state.analysisMs != null || state.phase in PLANNED_OR_LATER_PHASES

private fun planReady(state: MixInspectorState): Boolean =
    state.planMs != null || state.phase in PLANNED_OR_LATER_PHASES

private fun rendererReady(state: MixInspectorState): Boolean =
    state.buildMs != null || !state.path.isNullOrBlank() || state.phase in RENDERER_READY_PHASES

private fun preparationLabel(rawProgress: Float): String {
    val progress = rawProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
    return "Preparing mix · ${(progress * 100f).roundToInt()}%"
}

private val INACTIVE_INSPECTOR_PHASES = setOf(
    MixInspectorPhase.IDLE, MixInspectorPhase.DONE, MixInspectorPhase.CANCELLED,
)
private val PLANNED_OR_LATER_PHASES = setOf(
    MixInspectorPhase.PLANNED, MixInspectorPhase.STEMMING, MixInspectorPhase.PREPARED,
    MixInspectorPhase.BUILDING, MixInspectorPhase.ARMED, MixInspectorPhase.RUNNING, MixInspectorPhase.DONE,
)
private val RENDERER_READY_PHASES = setOf(
    MixInspectorPhase.ARMED, MixInspectorPhase.RUNNING, MixInspectorPhase.DONE,
)
private val COUNTDOWN = Regex("\\bin\\s+(\\d+:\\d{2})(?=\\s|[·.]|$)")
private val MOVED_TARGET = Regex("^Moved to (\\d+:\\d{2})(?=\\s|[·.]|$)")
private val PREPARATION_STAGE_PREFIXES = listOf(
    "Analyzing tracks · ", "Planning mix · ", "Decoding overlap · ", "Separating stems (", "Building mix · ",
)
