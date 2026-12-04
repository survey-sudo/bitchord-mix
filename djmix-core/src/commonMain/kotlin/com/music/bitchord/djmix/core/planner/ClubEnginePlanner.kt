package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjPhraseRole
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.InstrumentalBedCarry
import com.music.bitchord.djmix.core.contracts.LinkedBassEdge
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TempoKnot
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionPortfolio
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.math.abs
import kotlin.math.roundToLong

internal object ClubEnginePlanner {
    private val peakMoves = listOf(DjTechnique.DROP_SWAP, DjTechnique.DOUBLE_DROP,
        DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE)
    private val layeredMoves = listOf(DjTechnique.STEM_MASHUP_VOCAL_OVER, DjTechnique.STAGGERED_STEM_SHUFFLE,
        DjTechnique.SPLIT_TIMELINE_LOOP_CARRY_V2)

    fun portfolio(request: PlannerRequest, catalog: List<RecipeCatalogEntry>, limit: Int): TransitionPortfolio? {
        val out = request.outTrack
        val incoming = request.inTrack
        val level = request.djLevel
        val glide = TempoBridgePlanner.sharedGlide(out.bpm, incoming.bpm, level)
        val fading = fadingStart(out)
        if (level == DjLevel.SUBTLE && fading == null) return null
        if (!out.isUsable || !incoming.isUsable || limit == 0) return TransitionPortfolio(emptyList(), RefusalReason.WAITING_ON_ANALYSIS)
        val recipes = catalog.filter { it.enabled && it.id !in request.excludedRecipeIds && ForbiddenFxGuard.refusal(it) == null }
            .associateBy { it.id }
        val ratio = TempoBridgePlanner.ratioBridge(out.bpm, incoming.bpm)
        val gap = if (out.bpm > 1 && incoming.bpm > 1) abs(incoming.bpm / out.bpm - 1) else Double.POSITIVE_INFINITY
        val festival = level == DjLevel.FESTIVAL
        val base = when {
            glide != null -> Vc108Choreography(DjTechnique.VELVET_BLEND, glide.outgoingRate,
                approachSeconds = glide.approachSeconds, incomingRate = glide.incomingRate, tempoGlide = glide, beatMatched = true)
            festival && gap <= .18 -> Vc108Choreography(DjTechnique.DROP_SWAP, incoming.bpm / out.bpm,
                approachSeconds = (12 + (gap - .12) * 100).coerceIn(12.0, 24.0), beatMatched = true)
            festival -> Vc108Choreography(DjTechnique.LOOP_ROLL_DROP_SLAM, nativeDrop = true)
            level == DjLevel.SUBTLE -> Vc108Choreography(DjTechnique.BREATH_CROSSFADE)
            ratio != null -> ratio.copy(technique = if (ratio.echoBeats == .75f) DjTechnique.POLYRHYTHMIC_ECHO_LOCK
                else DjTechnique.HALF_DOUBLE_TIME_LOCK, harmonicWash = true)
            else -> Vc108Choreography(DjTechnique.DUB_ECHO_FREEZE, harmonicWash = true, nativeDrop = true)
        }
        val recent = request.recentTechniques.ifEmpty {
            request.recentRecipeIds.mapNotNull { id -> DjTechnique.entries.firstOrNull { it.name == id || it.festivalRecipeId == id } }
        }.takeLast(3).map { if (it == DjTechnique.BASS_TRADE) DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE else it }.toSet()
        val rotation = (request.generation % layeredMoves.size).toInt()
        val layered = layeredMoves.drop(rotation) + layeredMoves.take(rotation)
        val shaped = when {
            TrackSignalOps.effectiveBuilds(out).isNotEmpty() -> peakMoves + layered
            out.vocalPresence50fps.any { it > .6f } -> listOf(DjTechnique.STEM_MASHUP_VOCAL_OVER) + layered + peakMoves
            else -> layered + peakMoves
        }.distinct()
        val choices = when {
            !festival -> listOf(if (level == DjLevel.CLUB && glide != null) DjTechnique.LR4_BASS_SWAP else base.technique)
            base.nativeDrop -> listOfNotNull(ratio?.technique, DjTechnique.LOOP_ROLL_DROP_SLAM) + peakMoves + layered
            gap > .03 -> peakMoves + layered + DjTechnique.LOOP_ROLL_DROP_SLAM
            else -> shaped + DjTechnique.LOOP_ROLL_DROP_SLAM
        }
        val picked = choices.asSequence().filter { !festival || it !in recent }.mapNotNull { technique ->
            val id = technique.festivalRecipeId ?: when (technique) {
                DjTechnique.VELVET_BLEND -> "S1"
                DjTechnique.BREATH_CROSSFADE -> "S4"
                DjTechnique.DUB_ECHO_FREEZE, DjTechnique.POLYRHYTHMIC_ECHO_LOCK, DjTechnique.HALF_DOUBLE_TIME_LOCK -> "C2"
                else -> "S2"
            }
            val recipe = recipes[id] ?: return@mapNotNull null
            if (ForbiddenFxGuard.modeRefusal(level, id, technique) != null) return@mapNotNull null
            val move = when (technique) {
                DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE -> ratio ?: return@mapNotNull null
                DjTechnique.LOOP_ROLL_DROP_SLAM -> Vc108Choreography(technique, nativeDrop = true)
                else -> base.copy(technique = technique)
            }
            // A legal late phrase can still fail on its actual PCM. Try an
            // earlier placement before discarding the move for the whole song.
            val rejected = mutableSetOf<Pair<Long, Long>>()
            var winner: TransitionPlanV1? = null
            for (attempt in 0 until 3) {
                val plan = place(request, recipe, move, fading, rejected) ?: break
                val verified = if (request.acousticProbeProvider != null) AcousticMixVerifier.verifyWithRepair(request, plan)
                    else if (request.deferAcousticVerification) plan
                    else plan.copy(acousticVerification = AcousticMixVerifier.verify(request, plan))
                if (request.acousticProbeProvider == null || verified.acousticVerification?.passed == true) {
                    winner = verified
                    break
                }
                rejected += plan.frozenExitMs to plan.frozenEntryMs
            }
            winner
        }.distinctBy { it.choreography?.technique }.take(limit).toList()
        if (!festival && picked.isEmpty()) return null
        return TransitionPortfolio(picked, RefusalReason.CHOREOGRAPHY_UNAVAILABLE.takeIf { picked.isEmpty() },
            "No mode-compatible phrase geometry".takeIf { picked.isEmpty() })
    }

    internal fun pivot(request: PlannerRequest, plan: TransitionPlanV1, technique: DjTechnique): TransitionPlanV1? {
        val id = technique.festivalRecipeId ?: if (technique == DjTechnique.CLEAN_PHRASE_HANDOVER) "S5" else "C2"
        val recipe = BuiltInRecipeCatalog.byId(id) ?: return null
        if (ForbiddenFxGuard.modeRefusal(request.djLevel, id, technique) != null) return null
        val move = when (technique) {
            DjTechnique.LOOP_ROLL_DROP_SLAM -> Vc108Choreography(technique, nativeDrop = true)
            DjTechnique.DUB_ECHO_FREEZE -> Vc108Choreography(technique, harmonicWash = true, nativeDrop = true)
            DjTechnique.CLEAN_PHRASE_HANDOVER -> Vc108Choreography(technique)
            else -> (plan.choreography ?: return null).copy(technique = technique)
        }
        return place(request, recipe, move, fadingStart(request.outTrack))
    }

    private fun place(request: PlannerRequest, recipe: RecipeCatalogEntry, move: Vc108Choreography, fading: Long?,
        rejected: Set<Pair<Long, Long>> = emptySet()): TransitionPlanV1? {
        val out = request.outTrack
        val incoming = request.inTrack
        val beat = 60_000 / out.bpm.takeIf { it > 1 }.orDefault(120.0) / move.outgoingRate
        val incomingBeat = 60_000 / incoming.bpm.takeIf { it > 1 }.orDefault(120.0) / move.incomingRate
        val incomingNativeBeat = incomingBeat * move.incomingRate
        val autoTrim = (out.loudSectionP90Lufs - incoming.loudSectionP90Lufs)
            .takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
        val settleRunwayMs = maxOf((move.tempoGlide?.settleSeconds ?: 0.0) * 1_030,
            (if (autoTrim == 0f) 8 else 32) * incomingNativeBeat)
        val bar = (4 * beat).roundToLong()
        val approach = (move.approachSeconds * 1000).roundToLong()
        val lead = approach * (1 + move.outgoingRate) / 2
        val outBar = TrackSignalOps.barDurationMs(out)
        val outPhrase = outBar * TrackSignalOps.phraseBars(out)
        val economyFloor = if (fading != null || request.djLevel == DjLevel.FESTIVAL)
            PlacementEvaluator.minMusicalExitMs(out, outBar, outPhrase) else PlacementEvaluator.routineExitFloorMs(out, outBar, outPhrase)
        val structurelessFloor = if (fading == null && request.djLevel == DjLevel.CLUB &&
            out.structure.sections.isEmpty() && out.structure.phrases.isEmpty())
            PlacementEvaluator.finishedMaterialFromMs(out, outBar, outPhrase) else 0L
        val hardFloor = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS, request.minExitMs ?: 0,
            out.minSafeExitMs, request.outDecodeRangeMs?.startMs ?: 0)
        // The solo approach preserves A's material; evaluate the musical floor where the
        // overlap actually starts, while retaining the existing 62% absolute exit floor.
        val minimum = maxOf(hardFloor, (economyFloor - lead).roundToLong(),
            (structurelessFloor - lead).roundToLong(), (TrackSignalOps.safeOutEndMs(out) * .62).roundToLong())
        val outEnd = minOf(TrackSignalOps.safeOutEndMs(out), request.outDecodeRangeMs?.endMs ?: Long.MAX_VALUE) - 550
        val inEnd = minOf(TrackSignalOps.safeInEndMs(incoming), request.inDecodeRangeMs?.endMs ?: Long.MAX_VALUE) - 550
        val baseInFloor = maxOf(incoming.silentIntroEndMs, incoming.recommendedCueInMs, request.inDecodeRangeMs?.startMs ?: 0)
        val entryLimit = (request.djLevel.maxEntrySkipSec * 1000).roundToLong()
        val incomingBar = TrackSignalOps.barDurationMs(incoming)
        val incomingGroove = if (request.djLevel != DjLevel.SUBTLE && (out.energyCurve.maxOrNull() ?: .7f) >= .55f)
            TrackSignalOps.firstGrooveArrivalMs(incoming, incomingBar, entryLimit) ?:
                TrackSignalOps.headBuildup(incoming)?.startMs?.takeIf {
                    (TrackSignalOps.meanEnergyInWindow(incoming, baseInFloor, baseInFloor + 2 * incomingBar) ?: 1.0) < .48
                } else null
        val inFloor = maxOf(baseInFloor, incomingGroove ?: 0)
        val drops = TrackSignalOps.effectiveDrops(incoming).map { it.timeMs }
            .filter { it in inFloor until inEnd }.distinct().sorted()
        val marks = out.downbeatsMs.ifEmpty { generateSequence(0L) { it + TrackSignalOps.barDurationMs(out) }.takeWhile { it <= outEnd }.toList() }
        val forcedCarry = move.technique == DjTechnique.SPLIT_TIMELINE_LOOP_CARRY_V2
        val roll = move.technique == DjTechnique.LOOP_ROLL_DROP_SLAM
        val maxBars = if (move.technique == DjTechnique.STAGGERED_STEM_SHUFFLE) 16 else 8
        // Prefer the full phrase, but short real-song runways can still support
        // a four-bar Festival move. Geometry, lyric and acoustic guards still apply.
        for (bars in maxBars downTo 4) {
            val active = (bars * 4 * beat).roundToLong()
            val tail = (if (roll || move.nativeDrop) incomingBeat else beat * 4).roundToLong().coerceAtMost(active / 2)
            val beforeStrike = active - tail
            val hold = if (move.nativeDrop) approach + beforeStrike else approach
            val doubleDrop = move.technique == DjTechnique.DOUBLE_DROP && !move.nativeDrop
            val strikeInAdvance = if (doubleDrop) 0 else ((approach + beforeStrike - hold) * move.incomingRate).roundToLong()
            fun safeVocalCue(cue: Long) = !request.preferNoStemVariant ||
                (TrackSignalOps.vocalAtMs(incoming, cue) ?: 0f) <= .4f ||
                incoming.lyricSpans.any { abs(it.startMs - cue) <= 40 }
            val dropCues = drops.filter { it - strikeInAdvance >= baseInFloor && it + tail * move.incomingRate < inEnd &&
                it <= baseInFloor + entryLimit && safeVocalCue(it - strikeInAdvance) &&
                TrackSignalOps.entryAllowed(incoming, it - strikeInAdvance, true, request.djLevel) }.map { it - strikeInAdvance }
            val otherCues = incoming.downbeatsMs.filter { it >= inFloor && safeVocalCue(it) && TrackSignalOps.entryAllowed(incoming, it, false, request.djLevel) }
            // An acoustic rejection must try another arrival, rather than spend
            // the entire retry budget moving the exit around the same bad intro.
            val cue = (dropCues + otherCues + listOfNotNull(baseInFloor.takeIf {
                it >= inFloor && safeVocalCue(it) && TrackSignalOps.entryAllowed(incoming, it, false, request.djLevel)
            })).distinct().filter { it + (approach + active - hold) * move.incomingRate + settleRunwayMs <= inEnd }
                .minByOrNull { next -> rejected.count { it.second == next } }
                ?: continue
            // Starting a documented phrase preserves its first word; cutting into
            // an already active phrase without stems remains a hard rejection.
            val release = approach + active
            if (cue + (release - hold) * move.incomingRate + settleRunwayMs > inEnd) continue
            val leadAndActive = lead + active * move.outgoingRate
            val sourceBeforeStrike = lead + beforeStrike * move.outgoingRate
            val outgoingDrops = TrackSignalOps.effectiveDrops(out)
            val preferredStarts = if (doubleDrop) outgoingDrops.map { (it.timeMs - lead).roundToLong() }.asReversed()
                else if (move.technique == DjTechnique.DROP_SWAP) TrackSignalOps.effectiveBuilds(out).map { (it.endMs - sourceBeforeStrike).roundToLong() }.asReversed()
                else emptyList()
            val starts = if (doubleDrop && outgoingDrops.isNotEmpty()) preferredStarts.asSequence() else
                preferredStarts.asSequence() + marks.asReversed().asSequence().map { (it - sourceBeforeStrike).roundToLong() }
             var body: Pair<Long, Int>? = null
             val exit = starts.firstOrNull { start ->
                val landmark = start in preferredStarts && start + sourceBeforeStrike >= economyFloor &&
                    start >= TrackSignalOps.safeOutEndMs(out) * .62
                // A beatless breakdown is a real energy collapse too. Retain
                // an instrumental body before it, rather than muting the only
                // surviving keys while waiting for the incoming drop.
                val collapse = listOfNotNull(fading,
                    out.phraseSpans.firstOrNull { it.role == DjPhraseRole.BREAKDOWN_BEATLESS &&
                        it.endMs > start && it.startMs < start + leadAndActive }?.startMs).minOrNull()
                body = collapse?.let { fullEnergyBed(out, marks, it, (start + lead).roundToLong(),
                    minOf(outEnd, (start + sourceBeforeStrike).roundToLong())) }
                (start to cue) !in rejected && start >= hardFloor && (start >= minimum || landmark) && start + leadAndActive <= outEnd &&
                    (collapse == null || collapse >= start + leadAndActive || (body != null && !roll)) &&
                    !request.outgoingPhraseAt((start + leadAndActive).roundToLong()).exitBlocked &&
                    (!roll || !request.outgoingPhraseAt((start + sourceBeforeStrike - minOf(16.5 * beat, beforeStrike.toDouble()) * move.outgoingRate).roundToLong()).exitBlocked)
            } ?: continue
            val swap = approach + beforeStrike
            val bed = when {
                roll -> null
                body != null -> body.let { InstrumentalBedCarry((approach + (it.first - exit - lead) / move.outgoingRate).roundToLong(), it.second) }
                forcedCarry -> InstrumentalBedCarry(approach, if (bars >= 4) 16 else 8.coerceAtMost(bars * 4))
                else -> null
            }
            val localMove = move.copy(approachSeconds = approach / 1000.0, bedCarry = bed, deckBAutoTrimDb = autoTrim)
            val stemTargets = if (request.preferNoStemVariant) emptySet() else buildSet {
                addAll(recipe.requiredStems)
                if (bed != null && (out.lyricSpans.isNotEmpty() || out.vocalPresence50fps.any { it > .4f })) {
                    add(DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS))
                    add(DeckStemRequirement(DeckTarget.OUT, StemKind.OTHER))
                }
            }
            val plan = TransitionPlanV1(
                planId = "plan-${request.generation}-${recipe.id}-${move.technique}-$exit-$cue", generation = request.generation,
                outTrackId = out.trackId, inTrackId = incoming.trackId, outTitle = request.outTitle, inTitle = request.inTitle,
                djLevel = request.djLevel, geometry = TransitionGeometry.STRAIGHT, frozenExitMs = exit, frozenEntryMs = cue,
                swapDownbeatMs = exit + swap, overlapDurationMs = release, barDurationMs = bar,
                tempoKnots = listOfNotNull(TempoKnot(0, exit, out.bpm),
                    TempoKnot(approach, (exit + lead).roundToLong(), 60_000 / beat).takeIf { approach > 0 },
                    TempoKnot(release, (exit + leadAndActive).roundToLong(), 60_000 / beat)),
                recipeId = recipe.id, recipeName = move.technique.displayName, recipeDescription = recipe.description,
                recipeParams = mapOf("overlapBars" to bars.toDouble(), "incomingHoldSec" to hold / 1000.0,
                    "clubEngine" to 1.0, "incomingBeatSec" to incomingNativeBeat / 1000.0),
                incomingKeyCamelot = incoming.keyCamelot, lastPhraseDownbeatMs = (exit + sourceBeforeStrike).roundToLong(),
                requiredStems = stemTargets,
                choreography = localMove, placementReasons = listOfNotNull(move.technique.displayName,
                    CandidateGenerator.ENTRY_GROOVE_TAG.takeIf { incomingGroove != null },
                    CandidateGenerator.ENTRY_BUILDUP_TAG.takeIf { TrackSignalOps.headBuildup(incoming)?.startMs == cue },
                    "Outro energy rescue".takeIf { bed != null && body != null }),
            )
            return harmonicAndBass(request, plan, localMove, swap, release)
        }
        return null
    }

    private fun harmonicAndBass(request: PlannerRequest, plan: TransitionPlanV1, move: Vc108Choreography,
        swap: Long, release: Long): TransitionPlanV1 {
        val out = request.outTrack
        val incoming = request.inTrack
        val outAt = plan.outgoingAt(swap.toDouble())
        val inAt = plan.incomingAt(swap.toDouble())
        val outStem = out.structure.stemBarChroma.getOrNull(out.beatIndexAt(outAt) / 4)
        val inStem = incoming.structure.stemBarChroma.getOrNull(incoming.beatIndexAt(inAt) / 4)
        val melody = outStem?.vocal?.takeIf { (outStem?.vocalDb ?: -90f) > -75f && it.size == 12 && it.any { v -> v > 0f } }
            ?: outStem?.other?.takeIf { it.size == 12 && it.any { v -> v > 0f } }
            ?: out.perBeatChroma.getOrNull(out.beatIndexAt(outAt))
            ?: out.structure.barChroma12.getOrNull(out.beatIndexAt(outAt) / 4)
        val backing = inStem?.other?.takeIf { it.size == 12 } ?: incoming.perBeatChroma.getOrNull(incoming.beatIndexAt(inAt))
            ?: incoming.structure.barChroma12.getOrNull(incoming.beatIndexAt(inAt) / 4)
        val harmony = if (melody != null && backing != null) VocalChordConsonance.evaluateHarmonyOptions(melody, backing) else null
        val vocalDelta = if (outStem != null && inStem != null && minOf(outStem.vocalDb, inStem.vocalDb) > -75f)
            outStem.vocalDb - inStem.vocalDb else 0f
        val finish = request.outgoingPhraseAt(outAt).phraseFinishMs?.let { finishAt ->
            (swap + (finishAt - outAt) / move.outgoingRate).roundToLong().takeIf { it in 0..(release - 450) }
        }
        val approach = plan.approachMs.roundToLong()
        val beatMs = plan.barDurationMs / 4.0
        val incomingHoldMs = (plan.recipeParams["incomingHoldSec"] ?: 0.0) * 1000
        val swaps = when (move.technique) {
            DjTechnique.DOUBLE_DROP -> listOf((approach + 16 * beatMs).roundToLong() to DeckTarget.IN)
            DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE -> listOf((approach + 16 * beatMs).roundToLong() to DeckTarget.IN,
                (approach + 24 * beatMs).roundToLong() to DeckTarget.OUT, swap to DeckTarget.IN)
            DjTechnique.STAGGERED_STEM_SHUFFLE -> listOf(approach + (release - approach) / 4 to DeckTarget.IN)
            else -> listOf(swap to DeckTarget.IN)
        }.filter { (time, _) -> time in (incomingHoldMs.roundToLong() + 20)..(release - 20) }.sortedBy { it.first }
        var bassOwner = DeckTarget.OUT
        val bassEdges = if (move.nativeDrop) emptyList() else swaps.mapNotNull { (time, target) ->
            val outgoingBass = out.bassAt(plan.outgoingAt(time.toDouble()))
            val incomingBass = incoming.bassAt(plan.incomingAt(time.toDouble()))
            if (target != bassOwner && outgoingBass != null && incomingBass != null &&
                minOf(outgoingBass, incomingBass) > -55 && abs(outgoingBass - incomingBass) <= 12
            ) {
                bassOwner = target
                LinkedBassEdge(time, target)
            } else null
        }.distinctBy { it.mixMs }
        return plan.copy(outgoingPitchSemitones = harmony?.bestShiftSemitones?.takeIf {
            !harmony.recommendMelodySwap && request.djLevel != DjLevel.SUBTLE
        } ?: 0, choreography = move.copy(bassSwap = bassEdges.isNotEmpty(), bassEdges = bassEdges,
            melodySwap = harmony?.recommendMelodySwap ?: run {
                val a = CamelotKey.parse(out.keyCamelot)
                val b = CamelotKey.parse(incoming.keyCamelot)
                a != null && b != null && a.compatibilityScore(b) < .5
            },
            vocalFinishOffsetMs = finish,
            incomingVocalDelayMs = maxOf(finish ?: 0, release.takeIf { (move.tempoGlide?.settleSeconds ?: 0.0) > 0 } ?: 0),
            outgoingVocalMatchDb = (-vocalDelta).coerceIn(-8f, 0f), incomingVocalMatchDb = vocalDelta.coerceIn(-8f, 0f)))
    }

    private fun fadingStart(track: TrackAnalysisV3): Long? {
        track.phraseSpans.lastOrNull { it.role == DjPhraseRole.OUTRO_FADING }?.let { return it.startMs }
        val last = track.structure.sections.lastOrNull { it.type == SectionType.OUTRO || it.type == SectionType.FADE_OUT }
        // Section energy is a normalized classifier score, not an amplitude or LUFS
        // measurement. Only measured loudness loss or an explicit fade marks a rescue.
        if (last?.type == SectionType.FADE_OUT) return last.startMs
        track.shortTermLufsCurve.takeIf { it.size >= 8 }?.let { curve ->
            val cap = track.loudSectionP90Lufs - 4f
            val index = curve.indexOfLast { it >= cap } + 1
            if (index in 1..(curve.size - 3)) return track.durationMs * index / curve.size
        }
        val bass = track.perBeatSubBassRmsDb
        if (bass.size >= 32 && bass.size == track.beatsMs.size && bass.dropLast(16).takeLast(16).any { it > -42f } &&
            bass.takeLast(8).all { it < -54f }) {
            val dropout = bass.indexOfLast { it > -54f } + 1
            return track.beatsMs.getOrNull(dropout)
        }
        return null
    }

    private fun fullEnergyBed(track: TrackAnalysisV3, marks: List<Long>, fading: Long, start: Long, end: Long): Pair<Long, Int>? {
        val beat = TrackSignalOps.beatDurationMs(track)
        for (beats in listOf(16)) for (anchor in marks.asReversed()) {
            if (anchor < start || anchor + beats * beat > minOf(fading, end)) continue
            val section = TrackSignalOps.sectionAt(track, anchor)
            if (section?.type in setOf(SectionType.SILENCE, SectionType.BREAKDOWN, SectionType.FADE_OUT)) continue
            return anchor to beats
        }
        return null
    }

    private fun Double?.orDefault(default: Double) = this ?: default
}
