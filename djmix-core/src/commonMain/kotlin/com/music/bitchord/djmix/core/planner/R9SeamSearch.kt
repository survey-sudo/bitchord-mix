package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.*
import kotlin.math.abs
import kotlin.math.roundToLong

/** Evidence-only challenger. No title, genre, mode, taste, or protected-pair exceptions. */
internal class R9SeamSearch(private val request: PlannerRequest) {
    private val a = request.outTrack
    private val b = request.inTrack
    private val aBar = TrackSignalOps.barDurationMs(a)
    private val bBar = TrackSignalOps.barDurationMs(b)
    private val floor = maxOf(b.silentIntroEndMs, request.inDecodeRangeMs?.startMs ?: 0L)
    private val aEnd = minOf(TrackSignalOps.safeOutEndMs(a), request.outDecodeRangeMs?.endMs ?: a.durationMs) - 550L
    private val bEnd = minOf(TrackSignalOps.safeInEndMs(b), request.inDecodeRangeMs?.endMs ?: b.durationMs) - 550L
    private val limit = minOf(bEnd, floor + (MIX_MAX_ENTRY_SKIP_SECONDS * 1000).roundToLong())
    private val groove = TrackSignalOps.firstGrooveArrivalMs(b, bBar, limit)
    private val opening = b.downbeatsMs.firstOrNull { it in floor..limit }
    private val boundaries = (b.structure.sections.filter { it.endMs > it.startMs && it.confidence > 0f }.map { it.startMs } +
        b.structure.phrases.filter { it.confidence > 0f }.map { it.timeMs } + listOfNotNull(groove))
        .filter { it in floor..limit }.distinct().sorted()
    val entries: List<Long> = (listOfNotNull(opening) + boundaries).distinct().sorted().ifEmpty {
        // Only genuinely evidence-free tracks use the old strided grid. Zero-confidence phrases
        // do not turn an ordinary downbeat into detected phrase evidence.
        b.downbeatsMs.filterIndexed { i, _ -> i % TrackSignalOps.phraseBars(b) == 0 }.filter { it in floor..limit }
    }
    private val aEnergy = energyScale(a)
    private val bEnergy = energyScale(b)
    private val aDensity = densityScale(a)
    private val bDensity = densityScale(b)

    private fun energyScale(track: TrackAnalysisV3): Double {
        val values = track.energyCurve.filter { it.isFinite() && it > 0f }.sorted()
        return values.getOrNull(((values.size - 1) * .90).toInt())?.toDouble()?.coerceAtLeast(.001) ?: 1.0
    }

    private fun densityScale(track: TrackAnalysisV3): Double = track.structure.sections
        .map { it.onsetRate.toDouble() }.filter { it.isFinite() && it > 0.0 }.maxOrNull() ?: 0.0

    private fun energy(track: TrackAnalysisV3, from: Long, to: Long, scale: Double): Double? =
        TrackSignalOps.meanEnergyInWindow(track, from, to)?.div(scale)?.coerceIn(0.0, 1.0)

    private fun density(track: TrackAnalysisV3, from: Long, to: Long, scale: Double): Double? {
        if (scale <= 0.0) return null
        val sections = track.structure.sections.filter { it.onsetRate > 0f && it.startMs < to && it.endMs > from }
        val length = sections.sumOf { minOf(to, it.endMs) - maxOf(from, it.startMs) }
        if (length <= 0L) return null
        return sections.sumOf { it.onsetRate * (minOf(to, it.endMs) - maxOf(from, it.startMs)).toDouble() } / length / scale
    }

    fun evidenced(at: Long): Boolean = at == opening || at in boundaries

    private fun lineEndMs(plan: TransitionPlanV1): Long = plan.outgoingAt(
        (plan.choreography?.outgoingCodaEndMs ?: plan.overlapDurationMs).toDouble())

    private fun takeoverMs(plan: TransitionPlanV1): Long = plan.recipeParams[MusicalEventAlignment.IN_SOURCE_MS]
        ?.roundToLong() ?: plan.incomingAt((plan.swapDownbeatMs - plan.frozenExitMs).toDouble())

    /** Compare the resolving A line to B when B takes over, not its deliberately quiet entry. */
    fun energyContinuity(plan: TransitionPlanV1): Double {
        val end = lineEndMs(plan).coerceAtMost(aEnd)
        val takeover = takeoverMs(plan)
        val ae = energy(a, maxOf(plan.frozenExitMs, end - aBar), end, aEnergy)
        val be = energy(b, takeover, minOf(bEnd, takeover + bBar), bEnergy)
        return if (ae != null && be != null) 1.0 - abs(ae - be) else .5
    }

    /** B is a bed under the tail: a quieter entry is not an energy discontinuity. */
    fun bedFit(plan: TransitionPlanV1): Double {
        val end = minOf(lineEndMs(plan), plan.frozenExitMs + 2 * aBar)
        val bEndOfBed = plan.incomingAt(minOf(plan.choreography?.outgoingCodaEndMs ?: plan.overlapDurationMs,
            2 * aBar).toDouble())
        val ae = energy(a, plan.frozenExitMs, end, aEnergy)
        val be = energy(b, plan.frozenEntryMs, bEndOfBed, bEnergy)
        val level = if (ae != null && be != null) 1.0 - (be - ae).coerceIn(0.0, 1.0) else .5
        val vocal = if (b.lyricSpans.any { it.startMs < bEndOfBed && it.endMs > plan.frozenEntryMs }) 1.0 else
            TrackSignalOps.meanVocalInWindow(b, plan.frozenEntryMs, bEndOfBed)?.toDouble() ?: .5
        return level * (1.0 - vocal.coerceIn(0.0, 1.0))
    }

    /** Normalisation and role-specific evidence never change the legacy score path. */
    fun fit(plan: TransitionPlanV1): Double {
        val end = lineEndMs(plan).coerceAtMost(aEnd)
        val takeover = takeoverMs(plan)
        val ad = density(a, maxOf(plan.frozenExitMs, end - aBar), end, aDensity)
        val bd = density(b, takeover, minOf(bEnd, takeover + bBar), bDensity)
        var collision = 0.0
        var observations = 0
        for (time in plan.approachMs.toLong() until plan.overlapDurationMs.coerceAtMost(24_000L) step 200L) {
            val av = TrackSignalOps.meanVocalInWindow(a, plan.outgoingAt(time.toDouble()), plan.outgoingAt((time + 200).toDouble()))
            val bv = TrackSignalOps.meanVocalInWindow(b, plan.incomingAt(time.toDouble()), plan.incomingAt((time + 200).toDouble()))
            if (av != null && bv != null) { collision += av * bv; observations++ }
        }
        val vocal = if (observations > 0) 1.0 - collision / observations else .5
        val densityFit = if (ad != null && bd != null) 1.0 - abs(ad - bd).coerceAtMost(1.0) else .5
        val phrase = when {
            b.structure.phrases.any { it.confidence > 0f && abs(it.timeMs - plan.frozenEntryMs) <= 40 } -> 1.0
            evidenced(plan.frozenEntryMs) -> .8
            else -> 0.0
        }
        // Same seam-term scale as v1. Split its energy weight between takeover continuity and
        // bed suitability; do not buy a quiet intro by penalising another candidate's energy.
        return .35 * (.5 * energyContinuity(plan) + .5 * bedFit(plan)) + .40 * vocal + .15 * densityFit + .10 * phrase
    }

    /** Collision is simultaneous ownership, not the loudest B vocal anywhere after A has finished. */
    fun vocalProtection(plan: TransitionPlanV1): Double {
        val move = plan.choreography
        val coda = move?.outgoingCodaEndMs?.takeIf { move.technique == DjTechnique.ROLE_HANDOFF }
        val until = coda ?: plan.overlapDurationMs
        var collision = 0.0
        var count = 0
        for (time in plan.approachMs.toLong() until until step 100L) {
            val av = TrackSignalOps.meanVocalInWindow(a, plan.outgoingAt(time.toDouble()), plan.outgoingAt((time + 300).toDouble()))
            val bv = TrackSignalOps.meanVocalInWindow(b, plan.incomingAt(time.toDouble()), plan.incomingAt((time + 300).toDouble()))
            if (av != null && bv != null) {
                collision = maxOf(collision, (av * bv).toDouble())
                count++
            }
        }
        return if (count > 0) (1.0 - collision).coerceIn(0.0, 1.0) else .5
    }

    private fun lead(track: TrackAnalysisV3, from: Long, to: Long, threshold: Float = .55f): Boolean =
        track.lyricSpans.any { it.startMs < to && it.endMs > from } ||
            (from until to step 100L).any { at ->
                (TrackSignalOps.meanVocalInWindow(track, at, minOf(to, at + 400L)) ?: 0f) >= threshold
            }

    /** A measured quiet release, or an actual lyric line end; never a section label cutting a word. */
    private fun lineEnd(start: Long, latest: Long): Long? {
        a.lyricSpans.filter { it.startMs < latest && it.endMs in (start + 400)..latest }
            .firstOrNull { line -> a.lyricSpans.none { it !== line && it.startMs < line.endMs + 400 && it.endMs > line.endMs } }
            ?.let { return it.endMs }
        if (a.vocalPresence50fps.isEmpty()) return null
        var heardLead = false
        for (at in start..latest step 100L) {
            val before = TrackSignalOps.meanVocalInWindow(a, at, at + 400L) ?: return null
            if (before >= .40f) heardLead = true
            if (heardLead && before < .28f &&
                (TrackSignalOps.meanVocalInWindow(a, at + 400, at + 800) ?: 1f) < .30f) {
                // Include the last non-quiet frame and a short natural release, not just a low mean.
                val last = (at + 400 downTo maxOf(start, at - 400) step 20L).firstOrNull {
                    (TrackSignalOps.vocalAtMs(a, it) ?: 0f) >= .35f
                } ?: at
                return maxOf(at, last + 100).coerceAtMost(latest)
            }
        }
        return null
    }

    fun roleHandoffs(exits: List<Long>, recipe: RecipeCatalogEntry?): List<TransitionPlanV1> {
        if (recipe == null || !recipe.enabled || recipe.id in request.excludedRecipeIds) return emptyList()
        val exitFloor = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS, request.minExitMs ?: 0,
            (TrackSignalOps.safeOutEndMs(a) * .62).toLong(), TrackSignalOps.exitFloorMs(a), request.outDecodeRangeMs?.startMs ?: 0)
        val trim = (a.loudSectionP90Lufs - b.loudSectionP90Lufs).takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
        val canUseStems = request.stemsExpected && !request.preferNoStemVariant
        val plans = buildList {
            for (stemmed in if (canUseStems) listOf(false, true) else listOf(false)) {
                val maximum = minOf(if (stemmed) 24_000L else 12_000L, (if (stemmed) 12 else 8) * aBar)
                val lineStarts = a.lyricSpans.map { it.startMs } +
                    a.breathPocketsMs.map { it.endMs }
                for (exit in (exits + lineStarts).distinct().filter { it in exitFloor until aEnd }.sortedDescending()) {
                    val end = lineEnd(exit, minOf(aEnd - 400, exit + maximum - 400)) ?: continue
                    val sung = end - exit
                    if (sung < 400L || !lead(a, exit, end, .40f)) continue
                    for (entry in entries) {
                        // Native A preserves its delivery. Lock B only within the 8% budget, including
                        // octave/triplet pulse relationships. A genuinely unlike pulse keeps free clocks.
                        val fold = TempoBridgePlanner.octaveFold(a.bpm, b.bpm)
                        val direct = a.bpm / (b.bpm * fold)
                        val triplet = TempoBridgePlanner.tripletRate(a.bpm, b.bpm)?.let { 1.0 / it }
                        val bRate = direct.takeIf { abs(it - 1) <= .08 } ?: triplet?.takeIf { abs(it - 1) <= .08 } ?: 1.0
                        val locked = abs(direct - 1) <= .08 || triplet?.let { abs(it - 1) <= .08 } == true
                        val sparse = energy(b, entry, entry + minOf(2 * bBar, sung), bEnergy)?.let { it <= .60 } == true ||
                            density(b, entry, entry + minOf(2 * bBar, sung), bDensity)?.let { it <= .40 } == true
                        if (!sparse || !evidenced(entry)) continue
                        val codaB = entry + (sung * bRate).roundToLong()
                        if (!covered(b, entry, codaB) || lead(b, entry, codaB + 100)) continue
                        val bass = boundaries.firstOrNull { it > entry + 100 && (it - entry) / bRate < maximum - 200 } ?: continue
                        val strike = ((bass - entry) / bRate).roundToLong()
                        val release = maxOf(sung + minOf(aBar / 2, 1_200L), strike + minOf(bBar / 4, 500L))
                        if (release > maximum || exit + release > aEnd || release <= strike || strike < 100) continue
                        if (lead(a, end + 200, exit + release)) continue
                        val bRelease = entry + (release * bRate).roundToLong()
                        val incomingBeat = 60.0 / b.bpm
                        val settle = abs(bRate - 1) / TempoBridgePlanner.RATE_PER_BAR * bBar / 1000.0
                        val move = Vc108Choreography(DjTechnique.ROLE_HANDOFF, incomingRate = bRate,
                            beatMatched = locked && triplet == null, bassSwap = true,
                            outgoingCodaEndMs = sung, sparseBridgeDeck = if (locked) null else DeckTarget.IN,
                            deckBAutoTrimDb = trim,
                            tempoGlide = if (abs(bRate - 1) > 1e-6) SharedTempoGlide(a.bpm, 1.0, bRate, 0.0, settle) else null)
                        val runway = (1000 * maxOf(8 * incomingBeat, move.trimRecoverySeconds(incomingBeat), settle)).roundToLong()
                        if (bRelease + runway > bEnd || !covered(a, exit, exit + release)) continue
                        val stems = if (stemmed) DeckTarget.entries.flatMap { deck ->
                            StemKind.entries.map { DeckStemRequirement(deck, it) }
                        }.toSet() else emptySet()
                        val plan = TransitionPlanV1(
                            planId = "plan-${request.generation}-${recipe.id}-r9-role-$exit-$entry-$release" + if (stemmed) "-stems" else "",
                            generation = request.generation, outTrackId = a.trackId, inTrackId = b.trackId,
                            outTitle = request.outTitle, inTitle = request.inTitle, djLevel = legacyLevelForEnergy(request.mixEnergy),
                            mixEnergy = request.mixEnergy, geometry = TransitionGeometry.STRAIGHT,
                            frozenExitMs = exit, frozenEntryMs = entry, swapDownbeatMs = exit + strike,
                            overlapDurationMs = release, barDurationMs = aBar,
                            tempoKnots = listOf(TempoKnot(0, exit, a.bpm), TempoKnot(release, exit + release, a.bpm)),
                            recipeId = recipe.id, recipeName = DjTechnique.ROLE_HANDOFF.displayName,
                            recipeDescription = "A finishes its line; B foreshadows, then takes rhythm, bass and lead.",
                            requiredStems = stems, hasNoStemVariant = !stemmed, incomingKeyCamelot = b.keyCamelot,
                            outgoingPitchSemitones = 0, incomingPitchSemitones = 0,
                            recipeParams = mapOf("clubEngine" to 1.0, "r9RoleHandoff" to 1.0,
                                "r9RoleStems" to if (stemmed) 1.0 else 0.0,
                                "incomingHoldSec" to 0.0, "incomingBeatSec" to incomingBeat,
                                "overlapBars" to release.toDouble() / aBar),
                            choreography = move, placementReasons = listOf("Seam-searched role handoff", if (locked) "Related pulse" else "Free clocks; sparse B"),
                        )
                        // The exact native-clock event is authoritative here: snapping A to a
                        // nearby beat would colour its rubato line or create a local rate spike.
                        add(plan.copy(recipeParams = plan.recipeParams + mapOf(
                            MusicalEventAlignment.OUT_SOURCE_MS to (exit + strike).toDouble(),
                            MusicalEventAlignment.IN_SOURCE_MS to (entry + strike * bRate))))
                    }
                }
            }
        }
        // Same bounded shortlist principle as ordinary placement, not a winning-move quota.
        return plans.sortedByDescending(::fit).take(12)
    }

    private fun covered(track: TrackAnalysisV3, from: Long, to: Long): Boolean =
        (from until to step 100L).all { TrackSignalOps.vocalAtMs(track, it) != null }
}
