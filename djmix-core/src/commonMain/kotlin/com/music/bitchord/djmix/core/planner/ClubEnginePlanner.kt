package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjPhraseRole
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.InstrumentalBedCarry
import com.music.bitchord.djmix.core.contracts.LinkedBassEdge
import com.music.bitchord.djmix.core.contracts.NativeSessionAdmissionDecision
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

    fun portfolio(request: PlannerRequest, catalog: List<RecipeCatalogEntry>, limit: Int,
        includeSubtle: Boolean = false): TransitionPortfolio? {
        val out = request.outTrack
        val incoming = request.inTrack
        val level = request.djLevel
        val glide = TempoBridgePlanner.sharedGlide(out.bpm, incoming.bpm, level)
        val fading = fadingStart(out)
        if (level == DjLevel.SUBTLE && !includeSubtle && fading == null && glide != null) return null
        if (!out.isUsable || !incoming.isUsable || limit == 0) return TransitionPortfolio(emptyList(), RefusalReason.WAITING_ON_ANALYSIS)
        val recipes = catalog.filter { it.enabled && it.id !in request.excludedRecipeIds && ForbiddenFxGuard.refusal(it) == null }
            .associateBy { it.id }
        val ratio = TempoBridgePlanner.ratioBridge(out.bpm, incoming.bpm)
        val festival = level == DjLevel.FESTIVAL
        val wideGap = TempoBridgePlanner.isWideGap(out.bpm, incoming.bpm)
        val base = when {
            glide != null -> Vc108Choreography(DjTechnique.VELVET_BLEND, glide.outgoingRate,
                approachSeconds = glide.approachSeconds, incomingRate = glide.incomingRate, tempoGlide = glide, beatMatched = true)
            festival -> Vc108Choreography(DjTechnique.LOOP_ROLL_DROP_SLAM, nativeDrop = true)
            level == DjLevel.SUBTLE -> Vc108Choreography(DjTechnique.BREATH_CROSSFADE)
            ratio != null -> ratio.copy(harmonicWash = true, nativeDrop = true)
            else -> Vc108Choreography(DjTechnique.MUFFLE_FILTER_OPEN, nativeDrop = true)
        }
        val recent = AcousticMixVerifier.recentSignatures(request)
        val rotation = (request.generation % layeredMoves.size).toInt()
        val layered = layeredMoves.drop(rotation) + layeredMoves.take(rotation)
        val shaped = when {
            TrackSignalOps.effectiveBuilds(out).isNotEmpty() -> peakMoves + layered
            out.vocalPresence50fps.any { it > .6f } -> listOf(DjTechnique.STEM_MASHUP_VOCAL_OVER) + layered + peakMoves
            else -> layered + peakMoves
        }.distinct()
        val clubBase = listOf(DjTechnique.MUFFLE_FILTER_OPEN, DjTechnique.LR4_BASS_SWAP, DjTechnique.LOOP_EXTEND_RIDE,
            DjTechnique.HOOK_INTERPOLATION_TEASE, DjTechnique.ACAPELLA_RIDE, DjTechnique.STAGGERED_STEM_SHUFFLE)
        val clubRot = (request.generation % clubBase.size).toInt().coerceAtLeast(0)
        val club = clubBase.drop(clubRot) + clubBase.take(clubRot)
        val choices = when {
            level == DjLevel.SUBTLE -> listOf(DjTechnique.VELVET_BLEND, DjTechnique.MUFFLE_FILTER_OPEN, DjTechnique.DUB_ECHO_FREEZE)
            wideGap -> if (festival) listOfNotNull(ratio?.technique, DjTechnique.LOOP_ROLL_DROP_SLAM)
                else listOfNotNull(ratio?.technique, DjTechnique.LOOP_ROLL_DROP_SLAM, DjTechnique.DUB_ECHO_FREEZE)
            !festival -> club + DjTechnique.LOOP_ROLL_DROP_SLAM
            base.nativeDrop -> listOfNotNull(ratio?.technique, DjTechnique.LOOP_ROLL_DROP_SLAM, DjTechnique.RISER_BUILD_DROP) + club + peakMoves
            TrackSignalOps.effectiveBuilds(out).isNotEmpty() -> listOf(DjTechnique.RISER_BUILD_DROP) + shaped + club + DjTechnique.LOOP_ROLL_DROP_SLAM
            else -> shaped + club + listOf(DjTechnique.RISER_BUILD_DROP, DjTechnique.LOOP_ROLL_DROP_SLAM)
        }.map { it.signatureMove }.distinct()
        fun candidates(compact: Boolean, allowRepeat: Boolean = false) = choices.asSequence().filterNot {
            request.preferNoStemVariant && it in setOf(DjTechnique.ACAPELLA_RIDE, DjTechnique.STEM_MASHUP_VOCAL_OVER)
        }.mapNotNull { technique ->
            if (!allowRepeat && level != DjLevel.SUBTLE && technique in recent) return@mapNotNull null
            val id = technique.trueDjRecipeId
            val recipe = recipes[id] ?: return@mapNotNull null
            if (ForbiddenFxGuard.modeRefusal(level, id, technique) != null) return@mapNotNull null
            val move = when (technique) {
                DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE -> ratio?.copy(nativeDrop = true, harmonicWash = true)
                    ?: return@mapNotNull null
                DjTechnique.LOOP_ROLL_DROP_SLAM -> base.copy(technique = technique, nativeDrop = glide == null)
                else -> base.copy(technique = technique,
                    nativeDrop = base.nativeDrop || glide == null && level != DjLevel.SUBTLE,
                    requiresVocalStem = technique == DjTechnique.ACAPELLA_RIDE)
            }
            val rejected = mutableSetOf<Pair<Long, Long>>()
            for (attempt in 0 until 3) {
                val plan = place(request, recipe, move, fading, rejected, compact) ?: break
                val verified = AcousticMixVerifier.verifyWithRepair(request, plan)
                // Measured safety only. An advisory energy hole/jump (FAILED verdict) and
                // a probe that measured nothing are not vetoes; otherwise every candidate
                // is rejected and the whole mode reports "no mode-compatible placement".
                if (NativeSessionAdmissionDecision.of(verified.acousticVerification).admitted) {
                    return@mapNotNull verified
                }
                rejected += plan.frozenExitMs to plan.frozenEntryMs
            }
            null
        }.map { it.copy(tasteAdjustment = PairPlanner.tasteAdjustment(request, it.recipeId)) }
            .sortedWith(compareBy<TransitionPlanV1> { level != DjLevel.SUBTLE && it.choreography?.technique?.signatureMove in recent }
                .thenBy { if (level == DjLevel.CLUB && !wideGap && it.choreography?.technique == DjTechnique.LOOP_ROLL_DROP_SLAM) 1 else 0 }
                .thenByDescending { if (wideGap && ratio != null && it.choreography?.technique == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE) 1 else 0 }
                .thenByDescending { (it.acousticVerification?.qualityScore ?: .5) + it.tasteAdjustment }).take(limit).toList()
        val picked = candidates(compact = false).ifEmpty { candidates(compact = true) }.ifEmpty {
            if (recent.isEmpty() || level == DjLevel.SUBTLE) emptyList() else
                candidates(compact = true, allowRepeat = true)
        }
        if (level == DjLevel.SUBTLE && picked.isEmpty() && !includeSubtle) return null
        return TransitionPortfolio(picked, RefusalReason.CHOREOGRAPHY_UNAVAILABLE.takeIf { picked.isEmpty() },
            "No mode-compatible placement without a measured acoustic defect".takeIf { picked.isEmpty() })
    }

    internal fun pivot(request: PlannerRequest, plan: TransitionPlanV1, technique: DjTechnique): TransitionPlanV1? {
        val id = technique.trueDjRecipeId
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
        rejected: Set<Pair<Long, Long>> = emptySet(), compact: Boolean = false): TransitionPlanV1? {
        val out = request.outTrack
        val incoming = request.inTrack
        val beat = 60_000 / out.bpm.takeIf { it > 1 }.orDefault(120.0) / move.outgoingRate
        val incomingBeat = 60_000 / incoming.bpm.takeIf { it > 1 }.orDefault(120.0) / move.incomingRate
        val incomingNativeBeat = incomingBeat * move.incomingRate
        val autoTrim = (out.loudSectionP90Lufs - incoming.loudSectionP90Lufs)
            .takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
        val settleRunwayMs = maxOf((move.tempoGlide?.settleSeconds ?: 0.0) * 1_030,
            (if (compact) 1 else if (autoTrim == 0f) 8 else 32) * incomingNativeBeat)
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
            out.minSafeExitMs, request.outDecodeRangeMs?.startMs ?: 0, (structurelessFloor - lead).roundToLong())
        // The solo approach preserves A's material; evaluate the musical floor where the
        // overlap actually starts, while retaining the existing 62% absolute exit floor.
        val modern = request.djLevel != DjLevel.SUBTLE && out.durationMs < 195_000
        val preferredFrom = if (request.djLevel == DjLevel.SUBTLE) .82 else .74
        val preferredTo = if (request.djLevel == DjLevel.SUBTLE) .94 else .90
        val preferredMinimum = (out.durationMs * preferredFrom).roundToLong()
        val preferredMaximum = (out.durationMs * preferredTo).roundToLong()
        val minimum = if (compact) hardFloor else maxOf(hardFloor, preferredMinimum,
            if (modern) 0 else minOf((economyFloor - lead).roundToLong(), preferredMaximum))
        val outEnd = minOf(TrackSignalOps.safeOutEndMs(out), request.outDecodeRangeMs?.endMs ?: Long.MAX_VALUE) - 550
        val inEnd = minOf(TrackSignalOps.safeInEndMs(incoming), request.inDecodeRangeMs?.endMs ?: Long.MAX_VALUE) - 550
        val openingFloor = maxOf(incoming.silentIntroEndMs, request.inDecodeRangeMs?.startMs ?: 0)
        val baseInFloor = maxOf(openingFloor, incoming.recommendedCueInMs)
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
        val marks = loopDownbeats(out)
        val incomingMarks = loopDownbeats(incoming)
        val openingCue = incomingMarks.firstOrNull { it >= openingFloor } ?: openingFloor
        val openingTeaser = if (request.djLevel != DjLevel.SUBTLE && openingCue - openingFloor <= incomingBar) {
            AutoIntroTeaser.capture(incoming, openingCue, inEnd)
        } else null
        val landingTeaser = if (openingTeaser != null && move.nativeDrop &&
            TempoBridgePlanner.isWideGap(out.bpm, incoming.bpm)) {
            incoming.structure.sections.asSequence()
                .filter { it.type == SectionType.DROP || it.type == SectionType.CHORUS }
                .filter { it.startMs in (openingTeaser.endMs + 1)..minOf(inEnd, baseInFloor + entryLimit) }
                .mapNotNull { AutoIntroTeaser.beforeLanding(incoming, openingFloor, it.startMs) }
                .firstOrNull()
        } else null
        val forcedCarry = move.technique == DjTechnique.SPLIT_TIMELINE_LOOP_CARRY_V2
        val roll = move.technique == DjTechnique.LOOP_ROLL_DROP_SLAM
        val maxBars = if (move.technique in setOf(DjTechnique.STAGGERED_STEM_SHUFFLE, DjTechnique.LOOP_EXTEND_RIDE)) 16 else 8
        // Prefer the full phrase, but short real-song runways can still support
        // a four-bar Festival move. Geometry, lyric and acoustic guards still apply.
        val longest = if (openingTeaser != null && move.nativeDrop) minOf(maxBars, 8) else maxBars
        val lengths = listOf(longest, 8, 4).distinct() + if (compact) listOf(2, 1) else emptyList()
        for (bars in lengths) {
            val opening = (landingTeaser ?: openingTeaser)?.takeIf { bars >= 4 }
            val active = (bars * 4 * beat + if (bars == 4 && opening != null) incomingBeat else 0.0).roundToLong()
            val tail = (if (roll || move.nativeDrop) incomingBeat else beat * 4).roundToLong().coerceAtMost(active / 2)
            // A teaser releases from its source END, not its opening cue. Place
            // that end so the intervening run-on reaches the drop at the swap.
            // If no whole analyzed loop fits, use the existing straight drop cue.
            val teaser = if (opening != null && !move.nativeDrop && drops.isNotEmpty() &&
                move.technique.signatureMove in setOf(DjTechnique.DROP_SWAP, DjTechnique.DOUBLE_DROP, DjTechnique.RISER_BUILD_DROP)) {
                val runOn = ((maxOf(active - tail, (16 * beat).roundToLong()) - (16 * beat).roundToLong()) * move.incomingRate).roundToLong()
                drops.asSequence().mapNotNull { drop -> AutoIntroTeaser.beforeLanding(incoming, openingFloor, drop - runOn) }
                    .firstOrNull { it.startMs <= baseInFloor + entryLimit &&
                        it.endMs + runOn + tail * move.incomingRate + settleRunwayMs < inEnd }
            } else opening
            val beforeStrike = maxOf(active - tail, if (teaser == null) 0 else (16 * beat).roundToLong())
            val teaserHold = teaser?.let { (approach + 16 * beat).roundToLong() }
            val hold = if (move.nativeDrop) approach + beforeStrike else teaserHold ?: approach
            val doubleDrop = move.technique == DjTechnique.DOUBLE_DROP && !move.nativeDrop && teaser == null
            val strikeInAdvance = if (doubleDrop) 0 else ((approach + beforeStrike - hold) * move.incomingRate).roundToLong()
            fun safeVocalCue(cue: Long) = !request.preferNoStemVariant ||
                (TrackSignalOps.vocalAtMs(incoming, cue) ?: 0f) <= .4f ||
                incoming.lyricSpans.any { abs(it.startMs - cue) <= 40 }
            val dropCues = drops.filter { it - strikeInAdvance >= baseInFloor && it + tail * move.incomingRate < inEnd &&
                it <= baseInFloor + entryLimit && safeVocalCue(it - strikeInAdvance) &&
                TrackSignalOps.entryAllowed(incoming, it - strikeInAdvance, true, request.djLevel) }.map { it - strikeInAdvance }
            val otherCues = incomingMarks.filter { it >= inFloor && it <= baseInFloor + entryLimit &&
                safeVocalCue(it) && TrackSignalOps.entryAllowed(incoming, it, false, request.djLevel) }
            val cueCandidates = (if (teaser != null) listOf(teaser.startMs) else dropCues + otherCues + listOfNotNull(baseInFloor.takeIf {
                it >= inFloor && safeVocalCue(it) && TrackSignalOps.entryAllowed(incoming, it, false, request.djLevel)
            }) + if (compact) listOf(openingCue, baseInFloor) else emptyList())
                .distinct().filter { (teaser?.endMs ?: it) + (approach + active - hold) * move.incomingRate + settleRunwayMs <= inEnd }
                .sortedBy { next -> rejected.count { it.second == next } }
                .take(5)
            if (cueCandidates.isEmpty()) continue
            // Starting a documented phrase preserves its first word; cutting into
            // an already active phrase without stems remains a hard rejection.
            val release = approach + active
            val leadAndActive = lead + active * move.outgoingRate
            val sourceBeforeStrike = lead + beforeStrike * move.outgoingRate
            val outgoingDrops = TrackSignalOps.effectiveDrops(out)
            val preferredStarts = if (doubleDrop) outgoingDrops.map { (it.timeMs - lead).roundToLong() }.asReversed()
                else if (move.technique == DjTechnique.DROP_SWAP) TrackSignalOps.effectiveBuilds(out).map { (it.endMs - sourceBeforeStrike).roundToLong() }.asReversed()
                else emptyList()
            // Modern radio edits need their exit *start* on an earned 8/16-bar
            // downbeat. Searching backwards from 95% used to starve every move.
            val phraseAnchors = out.structure.phrases.map { it.timeMs } + marks.filterIndexed { index, _ -> index % 8 == 0 }
            fun startsAt(anchors: List<Long>) = anchors.map { (it - lead).roundToLong() }
            val target = out.durationMs * if (request.djLevel == DjLevel.SUBTLE) .88 else .80
            val phraseStarts = startsAt(phraseAnchors).sortedBy { abs(it - target) }
            val allStarts = (phraseStarts + preferredStarts + startsAt(marks).sortedBy { abs(it - target) } +
                if (compact) listOf(hardFloor) else emptyList()).distinct()

            data class ScoredPair(
                val exit: Long,
                val cue: Long,
                val body: Pair<Long, Int>?,
                val autoOutro: QuantizedLoopSlice?,
                val score: Double,
            )

            // Maestro Joint Cue-Pair Optimizer: evaluate valid (exit, cue) pairs jointly
            // on phrase sovereignty, vocal sentence clarity, harmonic/stem compatibility,
            // energy arc (including earned early exits), and cue payoff.
            val validExits = mutableListOf<Triple<Long, Pair<Long, Int>?, QuantizedLoopSlice?>>()
            for (start in allStarts) {
                if (validExits.size >= 8) break
                if (start < minimum || start + lead >= outEnd ||
                    !compact && start + lead > preferredMaximum) continue
                val collapse = listOfNotNull(fading,
                    out.phraseSpans.firstOrNull { it.role == DjPhraseRole.BREAKDOWN_BEATLESS &&
                        it.endMs > start && it.startMs < start + leadAndActive }?.startMs).minOrNull()
                val candBody = collapse?.let { fullEnergyBed(out, marks, it, (start + lead).roundToLong(),
                    minOf(outEnd, (start + sourceBeforeStrike).roundToLong())) }
                val runwayEnd = minOf(outEnd, collapse ?: outEnd)
                val naturalRunway = runwayEnd - (start + lead)
                val needsLoop = naturalRunway < (if (modern) maxBars * 4 * beat else active.toDouble()) * move.outgoingRate
                val candAutoOutro = if (needsLoop && request.djLevel != DjLevel.SUBTLE) AutoOutroExtender.capture(out,
                    (start + lead).roundToLong(), minOf(runwayEnd, (start + leadAndActive).roundToLong()),
                    allowVocals = !request.preferNoStemVariant) else null
                val acousticEnd = (start + leadAndActive).roundToLong()
                val protected = request.djLevel != DjLevel.SUBTLE || !request.outgoingPhraseAt(acousticEnd).exitBlocked
                if ((protected || compact) && (candAutoOutro != null || acousticEnd <= (if (compact) outEnd else runwayEnd))) {
                    validExits += Triple(start, candBody, candAutoOutro)
                }
            }
            val bestPair = validExits.flatMap { (start, candBody, candAutoOutro) ->
                cueCandidates.mapNotNull { candCue ->
                    if ((start to candCue) in rejected) return@mapNotNull null
                    if ((teaser?.endMs ?: candCue) + (release - hold) * move.incomingRate + settleRunwayMs > inEnd) return@mapNotNull null
                    val score = scoreCuePair(request, out, incoming, move, start, candCue, lead, sourceBeforeStrike,
                        strikeInAdvance, outBar, incomingBar, drops, phraseAnchors)
                    ScoredPair(start, candCue, candBody, candAutoOutro, score)
                }
            }.maxByOrNull { it.score } ?: continue

            val exit = bestPair.exit
            val cue = bestPair.cue
            val body = bestPair.body
            val autoOutro = bestPair.autoOutro
            val swap = approach + beforeStrike
            val bed = when {
                roll || autoOutro != null -> null
                body != null -> body.let { InstrumentalBedCarry((approach + (it.first - exit - lead) / move.outgoingRate).roundToLong(), it.second) }
                forcedCarry -> InstrumentalBedCarry(approach, if (bars >= 4) 16 else 8.coerceAtMost(bars * 4))
                else -> null
            }
            val splitTimeline = autoOutro != null && !request.preferNoStemVariant
            // Maestro Dual-Horizon Local Short-Term LUFS Landing Match (eliminates jump scares):
            // measure Deck A's 4-bar pre-transition local LUFS vs Deck B's 2-bar post-landing LUFS.
            val landingSourceMs = (teaser?.endMs ?: cue) + strikeInAdvance
            val outLocalLufs = localLufsAt(out, (exit - 2 * outBar).coerceAtLeast(0L), (exit + lead).roundToLong())
            val inLocalLufs = localLufsAt(incoming, landingSourceMs, landingSourceMs + 2 * incomingBar)
            val isFestivalDrop = request.djLevel == DjLevel.FESTIVAL &&
                (move.nativeDrop || move.technique.signatureMove in setOf(
                    DjTechnique.DROP_SWAP, DjTechnique.RISER_BUILD_DROP, DjTechnique.LOOP_ROLL_DROP_SLAM, DjTechnique.DOUBLE_DROP))
            val targetLiftLu = if (isFestivalDrop) 1.5f else 0.0f
            val localAutoTrim = if (outLocalLufs != null && inLocalLufs != null) {
                (outLocalLufs + targetLiftLu - inLocalLufs).coerceIn(-9f, 9f)
            } else {
                autoTrim.coerceIn(-9f, 9f)
            }
            // Measure whether Track B already has a strong kick/808 at its landing bar so we
            // NEVER collide a synthetic sub-impact onto a mastered EDM/hip-hop/K-pop drop.
            // Falls back to local energy/section when perBeatSubBassRmsDb is absent.
            val landingBass0 = incoming.bassAt(landingSourceMs)
            val landingBass1 = incoming.bassAt(landingSourceMs + incomingNativeBeat.roundToLong())
            val landingEnergy = TrackSignalOps.meanEnergyInWindow(incoming, landingSourceMs, landingSourceMs + incomingBar)
            val landingSection = TrackSignalOps.sectionAt(incoming, landingSourceMs)?.type
            val hasLandingKick = when {
                landingBass0 != null || landingBass1 != null -> maxOf(landingBass0 ?: -120.0, landingBass1 ?: -120.0) > -34.0
                landingEnergy != null -> landingEnergy >= .42
                else -> landingSection in setOf(SectionType.DROP, SectionType.CHORUS, SectionType.HOOK, SectionType.VERSE)
            }
            val localMove = move.copy(approachSeconds = approach / 1000.0, bedCarry = bed, deckBAutoTrimDb = localAutoTrim,
                incomingHasLandingKick = hasLandingKick,
                outgoingLoopStartSec = autoOutro?.startMs?.div(1000.0), outgoingLoopEndSec = autoOutro?.endMs?.div(1000.0),
                outgoingLoopStartMixSec = autoOutro?.let { (approach + (it.startMs - exit - lead) / move.outgoingRate).coerceAtLeast(approach.toDouble()) / 1000.0 },
                outgoingLoopReleaseMixSec = autoOutro?.let { release / 1000.0 },
                splitTimelineLoopCarry = splitTimeline,
                incomingLoopStartSec = teaser?.startMs?.div(1000.0), incomingLoopEndSec = teaser?.endMs?.div(1000.0),
                incomingLoopStartMixSec = teaser?.let { approach / 1000.0 },
                incomingLoopReleaseMixSec = teaser?.let { hold / 1000.0 })
            val stemTargets = if (request.preferNoStemVariant) emptySet() else buildSet {
                addAll(recipe.requiredStems)
                if (move.requiresVocalStem) {
                    add(DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS))
                    add(DeckStemRequirement(DeckTarget.IN, StemKind.VOCALS))
                }
                if (splitTimeline || bed != null && (out.lyricSpans.isNotEmpty() || out.vocalPresence50fps.any { it > .4f })) {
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
                    "Outro energy rescue".takeIf { bed != null && body != null },
                    "Auto-outro ${autoOutro?.beats?.div(4)}-bar rhythmic loop".takeIf { autoOutro != null },
                    "Muffled auto-intro hook teaser".takeIf { teaser != null }),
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
        val melody = outStem?.vocal?.takeIf { outStem.vocalDb > -75f && it.size == 12 && it.any { v -> v > 0f } }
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

    private fun localLufsAt(track: TrackAnalysisV3, startMs: Long, endMs: Long): Float? {
        val curve = track.shortTermLufsCurve
        if (curve.isEmpty() || track.durationMs <= 0L) return track.loudSectionP90Lufs.takeIf { it.isFinite() }
        val i0 = ((startMs.coerceIn(0L, track.durationMs).toDouble() / track.durationMs) * curve.size)
            .toInt().coerceIn(0, curve.lastIndex)
        val i1 = ((endMs.coerceIn(startMs, track.durationMs).toDouble() / track.durationMs) * curve.size)
            .toInt().coerceIn(i0, curve.lastIndex)
        val finite = (i0..i1).map { curve[it] }.filter { it.isFinite() && it > -70f }
        if (finite.isEmpty()) return track.loudSectionP90Lufs.takeIf { it.isFinite() }
        return finite.average().toFloat()
    }

    /**
     * Maestro interpretable joint cue-pair objective:
     *   1.5 * phrase + 1.4 * vocalClarity + 1.1 * stemCompat + 1.0 * energyArc + 0.7 * cuePayoff
     */
    private fun scoreCuePair(
        request: PlannerRequest,
        out: TrackAnalysisV3,
        incoming: TrackAnalysisV3,
        move: Vc108Choreography,
        exitMs: Long,
        cueMs: Long,
        leadMs: Double,
        sourceBeforeStrikeMs: Double,
        strikeInAdvanceMs: Long,
        outBarMs: Long,
        inBarMs: Long,
        drops: List<Long>,
        phraseAnchors: List<Long>,
    ): Double {
        val outStrikeMs = (exitMs + sourceBeforeStrikeMs).roundToLong()
        val inLandingMs = cueMs + strikeInAdvanceMs

        // 1. Phrase sovereignty & structural boundary alignment
        val nearOutPhrase = phraseAnchors.any { abs(it - (exitMs + leadMs).roundToLong()) <= outBarMs / 4 }
        val outSection = TrackSignalOps.sectionAt(out, outStrikeMs)?.type
        val inSection = TrackSignalOps.sectionAt(incoming, inLandingMs)?.type
        val sPhrase = (if (nearOutPhrase) .65 else .25) +
            (if (outSection in setOf(SectionType.OUTRO, SectionType.CHORUS, SectionType.DROP)) .20 else .05) +
            (if (inSection in setOf(SectionType.DROP, SectionType.CHORUS, SectionType.BUILD, SectionType.INTRO)) .15 else .05)

        // 2. Vocal sentence protection & breath pockets
        val phraseState = request.outgoingPhraseAt(outStrikeMs)
        val isVocalCarry = move.technique.signatureMove in setOf(DjTechnique.ACAPELLA_RIDE, DjTechnique.STEM_MASHUP_VOCAL_OVER)
        val outBreath = out.breathPocketsMs.any { outStrikeMs in it.startMs..it.endMs }
        val inVocalAtEntry = TrackSignalOps.vocalAtMs(incoming, cueMs) ?: 0f
        val sVocal = when {
            phraseState.exitBlocked && !isVocalCarry -> 0.05
            outBreath && inVocalAtEntry < .30f -> 1.0
            inVocalAtEntry < .35f -> .80
            else -> .50
        }

        // 3. Harmonic / spectral compatibility at exact overlap window
        val outChroma = out.perBeatChroma.getOrNull(out.beatIndexAt(outStrikeMs))
        val inChroma = incoming.perBeatChroma.getOrNull(incoming.beatIndexAt(inLandingMs))
        val sCompat = if (outChroma != null && inChroma != null && outChroma.size == 12 && inChroma.size == 12) {
            ((VocalChordConsonance.evaluateHarmonyOptions(outChroma, inChroma).bestScore + 1.0) / 2.0).coerceIn(0.0, 1.0)
        } else {
            val a = CamelotKey.parse(out.keyCamelot)
            val b = CamelotKey.parse(incoming.keyCamelot)
            if (a != null && b != null) a.compatibilityScore(b) else .60
        }

        // 4. Energy arc & earned early exits
        val outEnergy = TrackSignalOps.meanEnergyInWindow(out, (exitMs - outBarMs).coerceAtLeast(0L), outStrikeMs) ?: .60
        val inEnergy = TrackSignalOps.meanEnergyInWindow(incoming, inLandingMs, inLandingMs + 2 * inBarMs) ?: .60
        val energyDiff = abs(inEnergy - outEnergy)
        val sEnergy = if (request.djLevel == DjLevel.FESTIVAL) {
            // Reward matching or lifting energy into Track B; penalize crashing into an ambient dead intro.
            if (inEnergy >= outEnergy - .12) (1.0 - (inEnergy - outEnergy).coerceAtLeast(0.0) * .3).coerceIn(.5, 1.0)
            else (1.0 - energyDiff * 1.4).coerceIn(.05, .8)
        } else {
            (1.0 - energyDiff).coerceIn(.15, 1.0)
        }

        // 5. Cue payoff (land on real drops/grooves in Festival/Club; avoid quiet ambient intros)
        val hitsDrop = drops.any { abs(it - inLandingMs) <= inBarMs / 2 }
        val sPayoff = when {
            hitsDrop && request.djLevel == DjLevel.FESTIVAL -> 1.0
            hitsDrop -> .85
            inEnergy >= .45 -> .65
            request.djLevel == DjLevel.SUBTLE -> .70
            else -> .25
        }

        // Mild preference for natural phrase timing near the track's late groove (without banning earned early exits)
        val exitFrac = exitMs.toDouble() / out.durationMs.coerceAtLeast(1L)
        val positionBonus = if (exitFrac in .68..0.90) .15 else 0.0

        return 1.5 * sPhrase + 1.4 * sVocal + 1.1 * sCompat + 1.0 * sEnergy + 0.7 * sPayoff + positionBonus
    }

    private fun Double?.orDefault(default: Double) = this ?: default
}

/** Absolute source bounds; both ends are analyzed downbeats, never rounded seconds. */
data class QuantizedLoopSlice(val startMs: Long, val endMs: Long, val beats: Int)

private fun loopDownbeats(track: TrackAnalysisV3): List<Long> = track.downbeatsMs.ifEmpty {
    track.beatsMs.filterIndexed { index, _ -> index % track.beatsPerBar.coerceIn(2, 12) == 0 }
}.distinct().sorted()

object AutoOutroExtender {
    fun capture(track: TrackAnalysisV3, earliestMs: Long, latestMs: Long, allowVocals: Boolean = false): QuantizedLoopSlice? {
        val downbeats = loopDownbeats(track)
        val beatsPerBar = track.beatsPerBar.coerceIn(2, 12)
        val slices = listOf(16, 8).flatMap { beats -> downbeats.indices.mapNotNull { index ->
            if (beats % beatsPerBar != 0) return@mapNotNull null
            val bars = beats / beatsPerBar
            val start = downbeats[index]
            val end = downbeats.getOrNull(index + bars) ?: return@mapNotNull null
            if (start < earliestMs || end > latestMs || end <= start) return@mapNotNull null
            if (track.structure.sections.any { it.startMs < end && it.endMs > start &&
                    it.type in setOf(SectionType.SILENCE, SectionType.FADE_OUT) }) return@mapNotNull null
            QuantizedLoopSlice(start, end, beats)
        } }
        return slices.minByOrNull { slice ->
            val vocal = (0 until slice.beats).map { beat ->
                val at = slice.startMs + (slice.endMs - slice.startMs) * beat / slice.beats
                maxOf(TrackSignalOps.vocalAtMs(track, at)?.toDouble() ?: .25,
                    if (track.lyricSpans.any { it.contains(at) }) 1.0 else 0.0)
            }.average()
            val energy = TrackSignalOps.meanEnergyInWindow(track, slice.startMs, slice.endMs) ?: .5
            val bar = TrackSignalOps.barDurationMs(track)
            val head = TrackSignalOps.meanEnergyInWindow(track, slice.startMs, slice.startMs + bar) ?: energy
            val tail = TrackSignalOps.meanEnergyInWindow(track, slice.endMs - bar, slice.endMs) ?: energy
            vocal * (if (allowVocals) .15 else 2.0) - energy + abs(head - tail) - (if (slice.beats == 16) .15 else 0.0)
        }
    }
}

object AutoIntroTeaser {
    internal fun beforeLanding(track: TrackAnalysisV3, openingFloor: Long, landing: Long): QuantizedLoopSlice? {
        val marks = loopDownbeats(track)
        val index = marks.indexOfFirst { abs(it - landing) <= 40 }
        val beatsPerBar = track.beatsPerBar.coerceIn(2, 12)
        return listOf(8, 16).asSequence().filter { it % beatsPerBar == 0 }.mapNotNull { beats ->
            val start = marks.getOrNull(index - beats / beatsPerBar) ?: return@mapNotNull null
            if (start < openingFloor) null else QuantizedLoopSlice(start, marks[index], beats)
        }.firstOrNull()
    }

    fun capture(track: TrackAnalysisV3, cueMs: Long, latestMs: Long = track.durationMs): QuantizedLoopSlice? {
        val beat = TrackSignalOps.beatDurationMs(track)
        val immediate = track.lyricSpans.any { it.startMs < cueMs + 4 * beat && it.endMs > cueMs } ||
            (0..3).any { (TrackSignalOps.vocalAtMs(track, cueMs + it * beat) ?: 0f) > .4f } ||
            TrackSignalOps.effectiveDrops(track).any { it.timeMs in cueMs..(cueMs + 4 * beat) }
        if (!immediate) return null
        val marks = loopDownbeats(track)
        val index = marks.indexOfFirst { it >= cueMs }
        if (index < 0) return null
        val beatsPerBar = track.beatsPerBar.coerceIn(2, 12)
        for (beats in listOf(8, 16)) {
            if (beats % beatsPerBar != 0) continue
            val end = marks.getOrNull(index + beats / beatsPerBar) ?: continue
            if (end <= latestMs) return QuantizedLoopSlice(marks[index], end, beats)
        }
        return null
    }
}
