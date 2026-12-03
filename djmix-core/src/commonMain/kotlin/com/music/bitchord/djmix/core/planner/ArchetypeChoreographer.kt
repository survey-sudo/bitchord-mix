package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjArchetypeFamily
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TempoKnot
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionPortfolio
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.math.abs
import kotlin.math.roundToLong

object ArchetypeChoreographer {
    private val recipeTechniques = mapOf(
        "S2" to DjTechnique.LR4_BASS_SWAP, "S3" to DjTechnique.SPLIT_MID_SWEEP,
        "S4" to DjTechnique.DUB_ECHO_FREEZE, "S5" to DjTechnique.BREATH_CROSSFADE,
        "C1" to DjTechnique.GROOVE_TRADE, "C2" to DjTechnique.DUB_ECHO_FREEZE,
        "C3" to DjTechnique.ACAPELLA_RIDE, "C4" to DjTechnique.INSTRUMENTAL_BED,
        "C5" to DjTechnique.FILTERED_LOOP_EXTEND, "C6" to DjTechnique.GROOVE_TRADE,
        "C7" to DjTechnique.TENSION_SWAP, "C8" to DjTechnique.LOOP_TEASE, "C9" to DjTechnique.SPLIT_MID_SWEEP,
        "F1" to DjTechnique.HARMONIC_RISER, "F3" to DjTechnique.STEM_SHUFFLE,
        "F4" to DjTechnique.VOCAL_RELAY, "F5" to DjTechnique.DUB_ECHO_FREEZE,
        "F6" to DjTechnique.GROOVE_TRADE, "F8" to DjTechnique.DOUBLE_DROP,
        "F10" to DjTechnique.DUB_ECHO_FREEZE, "F11" to DjTechnique.HARMONIC_RISER,
        "F12" to DjTechnique.BASS_TRADE, "F_LOOP_CARRY" to DjTechnique.SPLIT_TIMELINE_LOOP_CARRY,
    )

    internal fun isEnabled(request: PlannerRequest): Boolean = request.acousticProbeProvider != null ||
        request.upcomingTracks.isNotEmpty() || listOf(request.outTrack, request.inTrack).any {
            it.phraseSpans.isNotEmpty() || it.lyricSpans.isNotEmpty() || it.perBeatChroma.isNotEmpty() ||
                it.perBeatSubBassRmsDb.isNotEmpty() || it.minSafeExitMs > 0 || it.recommendedCueInMs > 0
        } || TempoBridgePlanner.tripletRate(request.outTrack.bpm, request.inTrack.bpm) != null

    fun shouldSwapBass(request: PlannerRequest, plan: TransitionPlanV1): Boolean {
        val beat = TrackSignalOps.beatDurationMs(request.inTrack)
        val span = plan.overlapDurationMs.coerceIn(1, 120_000)
        val audible = plan.approachMs.roundToLong().coerceIn(0, span - 1)
        val swap = (plan.swapDownbeatMs - plan.frozenExitMs).coerceIn(audible, span - 1)
        fun comparable(time: Long): Boolean {
            val out = request.outTrack.bassAt(plan.outgoingAt(time.toDouble())) ?: return false
            val incoming = request.inTrack.bassAt(plan.incomingAt(time.toDouble())) ?: return false
            return minOf(out, incoming) > -55.0 && abs(out - incoming) <= 12.0
        }
        return comparable(swap) && (audible until span step beat).let { samples ->
            samples.count(::comparable) * 2 >= samples.count()
        }
    }

    internal fun portfolio(
        request: PlannerRequest,
        catalog: List<RecipeCatalogEntry>,
        ranked: List<TransitionPlanV1>,
        limit: Int,
        refusal: Pair<RefusalReason, String>?,
    ): TransitionPortfolio {
        if (limit == 0) return TransitionPortfolio(emptyList())
        if (!request.outTrack.isUsable || !request.inTrack.isUsable || TrackSignalOps.safeOutEndMs(request.outTrack) < 4_000 ||
            TrackSignalOps.safeInEndMs(request.inTrack) - request.inTrack.silentIntroEndMs < 4_000
        ) return TransitionPortfolio(emptyList(), refusal?.first ?: RefusalReason.TRACK_TOO_SHORT, refusal?.second)

        val recipes = catalog.filter { it.enabled && it.id !in request.excludedRecipeIds && ForbiddenFxGuard.refusal(it) == null }
            .associateBy { it.id }
        val preferredBridge = (if (request.djLevel == DjLevel.SUBTLE) listOf("S4") else listOf("C2", "S4"))
            .firstNotNullOfOrNull { recipes[it] }
        val fallback = recipes["S5"]
        val assessed = ranked.mapNotNull { plan -> recipes[plan.recipeId]?.let { decorate(request, plan, it) } }
        val bridges = TempoBridgePlanner.candidates(request)
        val delta = TrackSignalOps.tempoDeltaPct(request.outTrack.bpm, request.inTrack.bpm)
        val bridgeFirst = delta > request.djLevel.maxStretch * 100 || bridges.any {
            it.technique == DjTechnique.POLYRHYTHMIC_ECHO_LOCK || it.technique == DjTechnique.HALF_DOUBLE_TIME_LOCK ||
                it.technique == DjTechnique.APPROACH_TEMPO_RAMP
        }
        val bridgePlans = preferredBridge?.let { recipe -> bridges.mapNotNull { synthesize(request, recipe, it) } }.orEmpty()
        val softFloor = fallback?.let { synthesize(request, it, Vc108Choreography(DjTechnique.BREATH_CROSSFADE)) }
        val recent = request.recentRecipeIds.takeLast(5).mapNotNull { id ->
            DjTechnique.entries.firstOrNull { it.name == id } ?: recipeTechniques[id]
        }
        val breather = request.upcomingTracks.take(5).mapIndexed { index, track ->
            val chill = track.genre?.uppercase() in setOf("BALLAD", "AMBIENT", "ACOUSTIC") || (track.energy ?: 1f) < .35f
            if (chill) 1.0 / (index + 1) else 0.0
        }.sum() >= .5
        val ordered = when {
            bridgeFirst -> bridgePlans + assessed + listOfNotNull(softFloor)
            request.djLevel == DjLevel.SUBTLE -> assessed + listOfNotNull(softFloor) + bridgePlans
            else -> assessed + bridgePlans + listOfNotNull(softFloor)
        }
        val candidates = ordered
            .sortedBy { plan ->
                val technique = plan.choreography?.technique
                val repeats = if (request.djLevel == DjLevel.FESTIVAL && technique in recent) recent.count { it == technique } else 0
                val arcPenalty = if (breather && technique?.family == DjArchetypeFamily.FESTIVAL_PEAK_DROP) 2 else 0
                val personality = when (request.djLevel) {
                    DjLevel.SUBTLE -> if (!bridgeFirst && technique != DjTechnique.VELVET_BLEND &&
                        technique != DjTechnique.BREATH_CROSSFADE) 1 else 0
                    DjLevel.CLUB -> if (!bridgeFirst && technique == DjTechnique.VELVET_BLEND) 1 else 0
                    DjLevel.FESTIVAL -> 0
                }
                repeats + arcPenalty + personality
            }
        val seen = mutableSetOf<Triple<DjTechnique?, Long, Long>>()
        val creative = mutableListOf<TransitionPlanV1>()
        val simple = mutableListOf<TransitionPlanV1>()
        fun TransitionPlanV1.simpleMove() = recipeId == "S1" || recipeId == "S5" ||
            choreography?.family in setOf(DjArchetypeFamily.VELVET_ORGANIC_FLOW, DjArchetypeFamily.CLEAN_PHRASE_HANDOVER)
        for (candidate in candidates) {
            val technique = candidate.choreography?.technique
            if (request.djLevel == DjLevel.FESTIVAL && recent.lastOrNull() == technique && technique != null &&
                !candidate.simpleMove()
            ) continue
            if (candidate.simpleMove() && request.djLevel == DjLevel.FESTIVAL && creative.isNotEmpty()) continue
            val verified = AcousticMixVerifier.verifyWithRepair(request, candidate)
            if (verified.acousticVerification?.passed != true) continue
            if (!seen.add(Triple(verified.choreography?.technique, verified.frozenExitMs, verified.frozenEntryMs))) continue
            if (verified.simpleMove() && request.djLevel == DjLevel.FESTIVAL) simple += verified else creative += verified
            if (creative.size >= limit) break
        }
        val winners = creative.ifEmpty { simple }.take(limit)
        return if (winners.isNotEmpty()) TransitionPortfolio(winners) else TransitionPortfolio(emptyList(),
            refusal?.first ?: RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
            refusal?.second ?: "No vc108 candidate passed the acoustic gates")
    }

    private fun decorate(request: PlannerRequest, plan: TransitionPlanV1, recipe: RecipeCatalogEntry): TransitionPlanV1? {
        val floor = maxOf(request.minExitMs ?: 0L, request.outTrack.minSafeExitMs)
        val cueFloor = maxOf(request.inTrack.silentIntroEndMs, request.inTrack.recommendedCueInMs)
        if (plan.frozenExitMs < floor || plan.frozenEntryMs < cueFloor) return null
        if (request.djLevel == DjLevel.SUBTLE && recipe.isCut && recipe.id != "S5") return null
        var technique = recipeTechniques[recipe.id] ?: DjTechnique.VELVET_BLEND
        if (technique == DjTechnique.BREATH_CROSSFADE || technique == DjTechnique.DUB_ECHO_FREEZE) return null
        if (request.preferNoStemVariant) {
            if (technique.family == DjArchetypeFamily.VOCAL_STEM_MASTERY ||
                technique in setOf(DjTechnique.STEM_SHUFFLE, DjTechnique.SPLIT_TIMELINE_LOOP_CARRY)
            ) technique = DjTechnique.GROOVE_TRADE
        }
        val rate = if (recipe.requiresBeatMatch && request.outTrack.bpm > 1 && request.inTrack.bpm > 1)
            request.inTrack.bpm / TrackSignalOps.alignedFold(request.outTrack.bpm, request.inTrack.bpm) / request.outTrack.bpm else 1.0
        if (abs(rate - 1) > request.djLevel.maxStretch + 1e-9) return null
        val vocalStem = plan.requiredStems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.VOCALS }
        val phrase = request.outgoingPhraseAt(plan.swapDownbeatMs)
        val finish = if (vocalStem && !request.preferNoStemVariant) phrase.phraseFinishMs?.let {
            ((it - plan.frozenExitMs) / rate).roundToLong().takeIf { offset ->
                offset in 0..plan.overlapDurationMs && it + 450 * rate <= TrackSignalOps.safeOutEndMs(request.outTrack)
            }
        } else null
        if (finish != null && technique == DjTechnique.GROOVE_TRADE) technique = DjTechnique.GRACEFUL_RELEASE_V2
        val decorated = plan.copy(choreography = Vc108Choreography(technique, rate,
            beatMatched = recipe.requiresBeatMatch, hardVocalCut = recipe.isCut && finish == null,
            vocalFinishOffsetMs = finish, requiresVocalStem = technique.family == DjArchetypeFamily.VOCAL_STEM_MASTERY ||
                technique == DjTechnique.SPLIT_TIMELINE_LOOP_CARRY),
            recipeName = if (technique == DjTechnique.GROOVE_TRADE && request.preferNoStemVariant) technique.displayName else plan.recipeName)
        return decorated.copy(choreography = decorated.choreography?.copy(
            bassSwap = (recipe.swapsBass || technique in setOf(DjTechnique.LR4_BASS_SWAP, DjTechnique.BASS_TRADE)) &&
                shouldSwapBass(request, decorated)))
    }

    private fun synthesize(request: PlannerRequest, recipe: RecipeCatalogEntry, move: Vc108Choreography): TransitionPlanV1? {
        val out = request.outTrack
        val incoming = request.inTrack
        val bar = TrackSignalOps.barDurationMs(out)
        val overlap = if (move.technique == DjTechnique.APPROACH_TEMPO_RAMP) {
            TrackSignalOps.barDurationMs(incoming) * 2
        } else if (move.technique == DjTechnique.BREATH_CROSSFADE) 250L else 300L
        val approach = (move.approachSeconds * 1000).roundToLong()
        val leadSourceMs = (approach * (1.0 + move.outgoingRate) / 2).roundToLong()
        val span = approach + overlap
        val latestLanding = minOf(TrackSignalOps.safeOutEndMs(out), request.outDecodeRangeMs?.endMs ?: Long.MAX_VALUE) -
            (overlap * move.outgoingRate).roundToLong()
        val earliestLanding = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS, request.minExitMs ?: 0L,
            out.minSafeExitMs, request.outDecodeRangeMs?.startMs ?: 0L) + leadSourceMs
        if (latestLanding < earliestLanding) return null
        val phrases = out.structure.phrases.map { it.timeMs }.asReversed()
        val downbeats = out.downbeatsMs.asReversed()
        val breath = move.technique == DjTechnique.BREATH_CROSSFADE
        val landmarks = if (breath || move.technique == DjTechnique.DUB_ECHO_FREEZE) phrases + downbeats + latestLanding
            else downbeats + phrases
        val landing = landmarks.firstOrNull { time ->
            time in earliestLanding..latestLanding && !request.outgoingPhraseAt(time).exitBlocked &&
                !request.outgoingPhraseAt(time + (overlap * move.outgoingRate).roundToLong()).exitBlocked
        } ?: return null
        val exit = landing - leadSourceMs
        val cueFloor = maxOf(incoming.silentIntroEndMs, incoming.recommendedCueInMs, request.inDecodeRangeMs?.startMs ?: 0L)
        val cue = if (move.beatMatched) incoming.downbeatsMs.firstOrNull { it >= cueFloor } ?: cueFloor else cueFloor
        if (cue + overlap > minOf(TrackSignalOps.safeInEndMs(incoming), request.inDecodeRangeMs?.endMs ?: Long.MAX_VALUE)) return null
        val swap = approach + if (move.technique == DjTechnique.APPROACH_TEMPO_RAMP) overlap / 2 else 0L
        val targetBpm = (out.bpm * move.outgoingRate).coerceAtLeast(1.0)
        val plan = TransitionPlanV1(
            planId = "plan-${request.generation}-${recipe.id}-${move.technique}-$exit-$cue",
            generation = request.generation, outTrackId = out.trackId, inTrackId = incoming.trackId,
            outTitle = request.outTitle, inTitle = request.inTitle, djLevel = request.djLevel,
            geometry = TransitionGeometry.STRAIGHT, frozenExitMs = exit, frozenEntryMs = cue, swapDownbeatMs = exit + swap,
            overlapDurationMs = span, barDurationMs = bar,
            tempoKnots = listOfNotNull(TempoKnot(0, exit, out.bpm),
                TempoKnot(approach, landing, targetBpm).takeIf { approach > 0 },
                TempoKnot(span, landing + (overlap * move.outgoingRate).roundToLong(), targetBpm)),
            recipeId = recipe.id, recipeName = move.technique.displayName, recipeDescription = recipe.description,
            recipeParams = mapOf("overlapBars" to if (breath) 0.0 else overlap.toDouble() / bar,
                "incomingHoldSec" to approach / 1000.0),
            incomingKeyCamelot = incoming.keyCamelot, lastPhraseDownbeatMs = landing,
            choreography = move, placementReasons = listOf(move.technique.displayName),
        )
        val pitch = if (move.technique == DjTechnique.APPROACH_TEMPO_RAMP) bestPitch(request, plan) else 0
        return plan.copy(outgoingPitchSemitones = pitch, choreography = move.copy(
            bassSwap = !move.harmonicWash && shouldSwapBass(request, plan)))
    }

    private fun bestPitch(request: PlannerRequest, plan: TransitionPlanV1): Int {
        val baseline = averageRoughness(request, plan) ?: return 0
        return listOf(-1, 1, -2, 2).mapNotNull { shift ->
            averageRoughness(request, plan.copy(outgoingPitchSemitones = shift))?.let { shift to it }
        }.minByOrNull { it.second }?.takeIf { it.second < baseline - .15 }?.first ?: 0
    }

    private fun averageRoughness(request: PlannerRequest, plan: TransitionPlanV1): Double? =
        ((plan.approachMs.toLong()) until plan.overlapDurationMs step TrackSignalOps.beatDurationMs(request.inTrack))
            .mapNotNull { acousticRoughness(request, plan, it.toDouble()) }.takeIf { it.isNotEmpty() }?.average()

    internal fun repair(
        request: PlannerRequest,
        plan: TransitionPlanV1,
        report: AcousticVerificationReport,
        actions: MutableList<String>,
    ): TransitionPlanV1? {
        var candidate = plan
        var move = plan.choreography ?: return null
        val beat = TrackSignalOps.beatDurationMs(request.inTrack)
        val vocalStem = !request.preferNoStemVariant && plan.requiredStems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.VOCALS }
        if (report.gates[AcousticGate.G1_PHRASE] == false) {
            val current = move.outgoingVocalMuteMs ?: plan.overlapDurationMs
            val phrase = request.outgoingPhraseAt(plan.outgoingAt(current.toDouble()))
            val maxOut = minOf(TrackSignalOps.safeOutEndMs(request.outTrack), request.outDecodeRangeMs?.endMs ?: Long.MAX_VALUE)
            val shift = (1L..4L).map { it * plan.barDurationMs }.firstOrNull { offset ->
                plan.outgoingAt(plan.overlapDurationMs.toDouble()) + offset <= maxOut &&
                    !request.outgoingPhraseAt(plan.outgoingAt(current.toDouble()) + offset).exitBlocked
            }
            if (shift != null) {
                candidate = candidate.copy(frozenExitMs = candidate.frozenExitMs + shift,
                    swapDownbeatMs = candidate.swapDownbeatMs + shift,
                    tempoKnots = candidate.tempoKnots.map { knot -> knot.copy(trackPosMs = knot.trackPosMs + shift,
                        exactTrackPosSec = knot.exactTrackPosSec?.plus(shift / 1000.0)) })
                actions += "G1: moved exit by $shift ms"
            } else if (vocalStem && phrase.phraseFinishMs != null) {
                val finish = ((phrase.phraseFinishMs - plan.frozenExitMs) / move.outgoingRate).roundToLong()
                if (plan.outgoingAt(finish + 450.0) <= maxOut && finish != move.vocalFinishOffsetMs) {
                    move = move.copy(hardVocalCut = false, vocalFinishOffsetMs = finish, outgoingVocalMuteMs = null)
                    actions += "G1: retained the unlooped vocal through its phrase finish"
                }
            }
        }
        if (report.gates[AcousticGate.G2_DUAL_VOCAL] == false && vocalStem && move.incomingVocalDelayMs == 0L &&
            plan.requiredStems.any { it.deck == DeckTarget.IN && it.stem == StemKind.VOCALS }
        ) {
            val clean = (minOf(plan.overlapDurationMs - beat, move.vocalFinishOffsetMs ?: plan.overlapDurationMs / 2))
                .coerceAtLeast(0)
            move = move.copy(incomingVocalDelayMs = (clean + maxOf(450, beat)).coerceAtMost(plan.overlapDurationMs),
                outgoingVocalMuteMs = clean.takeUnless { request.outgoingPhraseAt(plan.outgoingAt(it.toDouble())).exitBlocked })
            actions += "G2: separated vocal lanes"
        }
        if (report.gates[AcousticGate.G3_SUB_BASS] == false) {
            val swap = shouldSwapBass(request, candidate)
            if (move.bassSwap != swap) {
                move = move.copy(bassSwap = swap)
                actions += "G3: ${if (swap) "aligned the LR4 low-band swap" else "left the sole bass uncut"}"
            }
        }
        if (report.gates[AcousticGate.G4_ENERGY] == false) {
            val dip = report.metrics["energyDipLu"] ?: 0.0
            val spike = report.metrics["energySpikeLu"] ?: 0.0
            val compensation = (move.energyCompensationDb + if (dip > 4.5) (dip - 2) else (2 - spike)).coerceIn(-6.0, 6.0)
            if (compensation != move.energyCompensationDb) {
                move = move.copy(energyCompensationDb = compensation)
                actions += "G4: compensated the overlap gain"
            }
        }
        if (report.gates[AcousticGate.G5_KICK_LOCK] == false && (report.metrics["kickLagSpreadMs"] ?: 0.0) <= 12) {
            val lag = (report.metrics["kickLagMs"] ?: 0.0).roundToLong().coerceIn(-100, 100)
            val cue = candidate.frozenEntryMs + lag
            if (cue >= maxOf(request.inTrack.silentIntroEndMs, request.inTrack.recommendedCueInMs, request.inDecodeRangeMs?.startMs ?: 0L) &&
                cue + candidate.overlapDurationMs - candidate.approachMs <= minOf(TrackSignalOps.safeInEndMs(request.inTrack),
                    request.inDecodeRangeMs?.endMs ?: Long.MAX_VALUE) && abs(move.incomingCueOffsetMs + lag) <= 100
            ) {
                candidate = candidate.copy(frozenEntryMs = cue)
                move = move.copy(incomingCueOffsetMs = move.incomingCueOffsetMs + lag)
                actions += "G5: advanced the incoming source by $lag ms"
            }
        }
        if (report.gates[AcousticGate.G6_HARMONY] == false) {
            val shift = if (request.djLevel == DjLevel.SUBTLE) 0 else bestPitch(request, candidate)
            if (shift != 0 && shift != candidate.outgoingPitchSemitones) {
                candidate = candidate.copy(outgoingPitchSemitones = shift)
                actions += "G6: nudged outgoing pitch by $shift semitones"
            } else if (!move.harmonicWash && move.technique.family == DjArchetypeFamily.TEMPO_BRIDGE) {
                move = move.copy(harmonicWash = true)
                actions += "G6: washed out the outgoing harmonic bed"
            }
        }
        return candidate.copy(choreography = move).takeIf { it != plan }
    }
}
