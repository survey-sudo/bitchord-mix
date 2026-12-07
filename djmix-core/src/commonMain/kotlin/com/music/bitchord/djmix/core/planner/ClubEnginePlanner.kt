package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.MIX_MAX_ENTRY_SKIP_SECONDS
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy
import com.music.bitchord.djmix.core.contracts.AbruptnessClass
import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjPhraseRole
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.InstrumentalBedCarry
import com.music.bitchord.djmix.core.contracts.LinkedBassEdge
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TempoKnot
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionPortfolio
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import com.music.bitchord.djmix.core.planner.maestro.isStemDependentMove
import com.music.bitchord.djmix.core.planner.maestro.isVocalStemMove
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong

internal object ClubEnginePlanner {
    private val arrivalMoves = setOf(DjTechnique.DROP_SWAP, DjTechnique.DOUBLE_DROP, DjTechnique.RISER_BUILD_DROP)
    private val glideMoves = listOf(DjTechnique.PHRASE_BLEND, DjTechnique.VELVET_BLEND, DjTechnique.LR4_BASS_SWAP,
        DjTechnique.LOOP_EXTEND_RIDE, DjTechnique.HOOK_INTERPOLATION_TEASE, DjTechnique.ACAPELLA_RIDE,
        DjTechnique.STEM_MASHUP_VOCAL_OVER, DjTechnique.STAGGERED_STEM_SHUFFLE, DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE)

    @Suppress("UNUSED_PARAMETER")
    fun portfolio(request: PlannerRequest, catalog: List<RecipeCatalogEntry>, limit: Int,
        includeSubtle: Boolean = false): TransitionPortfolio {
        val generated = generateCandidates(request, catalog)
        val ranked = MaestroJointRanker.rank(request, generated.candidates, limit)
        return if (ranked.isNotEmpty()) TransitionPortfolio(ranked) else generated.copy(candidates = emptyList())
    }

    fun generateCandidates(request: PlannerRequest, catalog: List<RecipeCatalogEntry>,
        trace: PlanTrace? = null): TransitionPortfolio {
        val out = request.outTrack
        val incoming = request.inTrack
        val why = trace ?: PlanTrace()
        val keys = LayeringHarmony.forPair(request)
        val grid = minOf(out.gridConfidence, incoming.gridConfidence)
        val glide = TempoBridgePlanner.sharedGlide(out.bpm, incoming.bpm).takeIf { grid >= MIN_BLEND_GRID_CONFIDENCE }
        val fading = fadingStart(out)
        if (!out.isUsable || !incoming.isUsable) return TransitionPortfolio(emptyList(), RefusalReason.WAITING_ON_ANALYSIS)
        val earliestExit = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS, request.minExitMs ?: 0,
            absoluteExitFloor(out))
        val earliestEntry = maxOf(incoming.silentIntroEndMs, incoming.recommendedCueInMs)
        if (request.outDecodeRangeMs?.let { it.endMs <= maxOf(it.startMs, earliestExit) + 550 } == true ||
            request.inDecodeRangeMs?.let { it.endMs <= maxOf(it.startMs, earliestEntry) + 550 } == true) {
            return TransitionPortfolio(emptyList(), RefusalReason.HANDOFF_PCM_BEFORE_PROTECTED_EVENT,
                "Decoded PCM ends before the earliest permitted musical handover")
        }
        val recipes = catalog.filter { it.enabled && it.abruptness != AbruptnessClass.ABRUPT &&
            it.id !in request.excludedRecipeIds && ForbiddenFxGuard.refusal(it) == null }
            .associateBy { it.id }
        val bridgeGrid = minOf(out.gridConfidence, incoming.gridConfidence) >=
            TempoBridgePlanner.MIN_BRIDGE_GRID_CONFIDENCE
        val ratio = TempoBridgePlanner.ratioBridge(out.bpm, incoming.bpm).takeIf { bridgeGrid && glide == null }
        if (glide == null) why.reject(DjTechnique.PHRASE_BLEND, if (grid < MIN_BLEND_GRID_CONFIDENCE) "low-grid" else "no-glide")
        val choices = buildList {
            if (glide != null) addAll(glideMoves)
            else {
                if (ratio != null) add(ratio.technique)
                if (bridgeGrid) add(DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE)
            }
            add(DjTechnique.MUFFLE_FILTER_OPEN)
            add(DjTechnique.DUB_ECHO_FREEZE)
            add(DjTechnique.SPLIT_MID_SWEEP)
            if (!request.preferNoStemVariant && request.stemsExpected) add(DjTechnique.INSTRUMENTAL_BED)
            if (bridgeGrid) {
                add(DjTechnique.GROOVE_TRADE)
                add(DjTechnique.BASS_TRADE)
            }
            addAll(arrivalMoves)
            add(DjTechnique.LOOP_ROLL_DROP_SLAM)
            add(DjTechnique.HARMONIC_RISER)
        }
        val picked = choices.flatMap { technique ->
            if (request.preferNoStemVariant && technique.isStemDependentMove) return@flatMap why.skip(technique, "stem-pref")
            if (technique in setOf(DjTechnique.GROOVE_TRADE, DjTechnique.BASS_TRADE) && glide == null) {
                return@flatMap why.skip(technique, "trade-requires-matched-rhythm")
            }
            val id = technique.trueDjRecipeId
            val recipe = recipes[id] ?: return@flatMap why.skip(technique, "no-recipe")
            ForbiddenFxGuard.transitionRefusal(id, technique)?.let {
                return@flatMap why.skip(technique, "guard:" + it.substringBefore(':'))
            }
            val move = when {
                technique == ratio?.technique -> ratio.copy(nativeDrop = true, harmonicWash = true)
                glide != null -> Vc108Choreography(technique, glide.outgoingRate, approachSeconds = glide.approachSeconds,
                    incomingRate = glide.incomingRate, tempoGlide = glide, beatMatched = true,
                    requiresVocalStem = technique.isVocalStemMove)
                else -> Vc108Choreography(technique, nativeDrop = true, harmonicWash = true)
            }
            val rejected = mutableSetOf<Pair<Long, Long>>()
            val gates = PlacementGates()
            buildList {
                for (attempt in 0 until 3) {
                    val plan = place(request, recipe, move, fading, rejected)
                        ?: place(request, recipe, move, fading, rejected, compact = true, gates = gates)
                        ?: break
                    rejected += plan.frozenExitMs to plan.frozenEntryMs
                    val qualified = keys?.qualify(plan) ?: plan
                    add(qualified.copy(tasteAdjustment = PairPlanner.tasteAdjustment(request, id)))
                }
            }.also { placed ->
                if (placed.isEmpty()) why.reject(technique, "place-null:" + (gates.dominant() ?: "none"))
                why.gates.add(gates)
            }
        }
        return TransitionPortfolio(picked, RefusalReason.CHOREOGRAPHY_UNAVAILABLE, why.detail(request))
    }

    private fun PlanTrace.skip(technique: DjTechnique, cause: String): List<TransitionPlanV1> {
        reject(technique, cause)
        return emptyList()
    }

    private fun absoluteExitFloor(track: TrackAnalysisV3): Long = (TrackSignalOps.safeOutEndMs(track) * .62).toLong()

    internal fun pivot(request: PlannerRequest, plan: TransitionPlanV1, technique: DjTechnique): TransitionPlanV1? {
        val id = technique.trueDjRecipeId
        val recipe = BuiltInRecipeCatalog.byId(id) ?: return null
        if (!recipe.enabled || id in request.excludedRecipeIds || ForbiddenFxGuard.modeRefusal(request.djLevel, id, technique) != null) return null
        val move = when (technique) {
            DjTechnique.LOOP_ROLL_DROP_SLAM -> Vc108Choreography(technique, nativeDrop = true)
            DjTechnique.DUB_ECHO_FREEZE -> Vc108Choreography(technique, harmonicWash = true, nativeDrop = true)
            DjTechnique.CLEAN_PHRASE_HANDOVER -> Vc108Choreography(technique)
            else -> (plan.choreography ?: return null).copy(technique = technique)
        }
        val placed = place(request, recipe, move, fadingStart(request.outTrack)) ?: return null
        val keys = LayeringHarmony.forPair(request)
        return keys?.qualify(placed) ?: placed
    }

    private fun place(request: PlannerRequest, recipe: RecipeCatalogEntry, requestedMove: Vc108Choreography, fading: Long?,
        rejected: Set<Pair<Long, Long>> = emptySet(), compact: Boolean = false, gates: PlacementGates = PlacementGates(),
        blendClock: Boolean = true): TransitionPlanV1? {
        // A pivot may hand us an already frozen blend. Reconstruct its legacy
        // seed from the track tempos; dividing its endpoint rates would square
        // the intended gap on every re-placement.
        val originalMove = if (requestedMove.blendTempoClock != null) {
            val legacy = TempoBridgePlanner.sharedGlide(request.outTrack.bpm, request.inTrack.bpm, request.djLevel) ?: return null
            requestedMove.copy(outgoingRate = legacy.outgoingRate, incomingRate = legacy.incomingRate,
                approachSeconds = legacy.approachSeconds, tempoGlide = legacy, blendTempoClock = null)
        } else requestedMove
        val shared = originalMove.tempoGlide
        val duringBlend = blendClock && shared != null && originalMove.beatMatched &&
            originalMove.family != com.music.bitchord.djmix.core.contracts.DjArchetypeFamily.TEMPO_BRIDGE &&
            abs(shared.outgoingRate / shared.incomingRate - 1.0) > 1e-6 && originalMove.outgoingLoopStartSec == null &&
            originalMove.incomingLoopStartSec == null && originalMove.bedCarry == null && !originalMove.splitTimelineLoopCarry
        // Protect loop/teaser choices before changing geometry. Their source cycles
        // and releases stay on exactly the placement they already used.
        val established = if (duringBlend) place(request, recipe, originalMove, fading, rejected, compact,
            PlacementGates(), blendClock = false) else null
        val establishedMove = established?.choreography
        if (establishedMove != null && (establishedMove.outgoingLoopStartSec != null ||
                establishedMove.incomingLoopStartSec != null || establishedMove.bedCarry != null ||
                establishedMove.splitTimelineLoopCarry || established?.recipeParams?.get("beatRollSafe") == 1.0)) return established
        val move = if (duringBlend && shared != null) {
            val endRate = shared.outgoingRate / shared.incomingRate
            val startRate = 1.0 / endRate
            originalMove.copy(outgoingRate = endRate, incomingRate = startRate, approachSeconds = 0.0,
                tempoGlide = shared.copy(overlapBpm = request.outTrack.bpm * (1.0 + endRate) / 2.0,
                    outgoingRate = endRate, incomingRate = startRate, approachSeconds = 0.0, settleSeconds = 0.0))
        } else originalMove
        fun legacyPlacement() = established
        if (request.preferNoStemVariant && move.technique.isStemDependentMove) return null
        val out = request.outTrack.withExternalLyrics(request.lyricsOut)
        val incoming = request.inTrack.withExternalLyrics(request.lyricsIn)
        val beat = if (duringBlend) 60_000 / move.tempoGlide!!.overlapBpm else
            60_000 / out.bpm.takeIf { it > 1 }.orDefault(120.0) / move.outgoingRate
        val incomingBeat = 60_000 / incoming.bpm.takeIf { it > 1 }.orDefault(120.0) / move.incomingRate
        val incomingNativeBeat = incomingBeat * move.incomingRate
        val autoTrim = (out.loudSectionP90Lufs - incoming.loudSectionP90Lufs)
            .takeIf { it.isFinite() }?.coerceIn(-9f, 9f) ?: 0f
        val settleRunwayMs = maxOf((move.tempoGlide?.settleSeconds ?: 0.0) * 1_030,
            if (compact) incomingNativeBeat else maxOf(8 * incomingNativeBeat,
                move.copy(deckBAutoTrimDb = autoTrim).trimRecoverySeconds(incomingNativeBeat / 1000.0) * 1000))
        val bar = (4 * beat).roundToLong()
        val outBar = TrackSignalOps.barDurationMs(out)
        val approachMeanRate = (1 + move.outgoingRate) / 2
        val sourceBar = 4 * beat * move.outgoingRate
        val approach = if (move.tempoGlide != null && move.approachSeconds > 0) {
            (ceil(move.approachSeconds * 1000 * approachMeanRate / sourceBar) * sourceBar / approachMeanRate).roundToLong()
        } else (move.approachSeconds * 1000).roundToLong()
        val lead = approach * approachMeanRate
        val outPhrase = outBar * TrackSignalOps.phraseBars(out)
        val economyFloor = PlacementEvaluator.minMusicalExitMs(out, outBar, outPhrase)
        val structurelessFloor = if (fading == null &&
            out.structure.sections.isEmpty() && out.structure.phrases.isEmpty())
            PlacementEvaluator.finishedMaterialFromMs(out, outBar, outPhrase) else 0L
        // minSafeExitMs is an integrity floor that must never outrank having room for a blend, or a song that
        // ends on its final chorus could not be mixed out (see TrackSignalOps.exitFloorMs).
        val hardFloor = maxOf(request.positionMs + TrackSignalOps.MIN_COMMIT_LEAD_MS, request.minExitMs ?: 0,
            absoluteExitFloor(out),
            TrackSignalOps.exitFloorMs(out, lead.roundToLong()), request.outDecodeRangeMs?.startMs ?: 0,
            (structurelessFloor - lead).roundToLong())
        // The solo approach preserves A's material; evaluate the musical floor where the
        // overlap actually starts, while retaining the existing 62% absolute exit floor.
        val modern = out.durationMs < 195_000
        val preferredMinimum = (out.durationMs * .74).roundToLong()
        val preferredMaximum = (out.durationMs * .90).roundToLong()
        val minimum = if (compact) hardFloor else maxOf(hardFloor, preferredMinimum,
            if (modern) 0 else minOf((economyFloor - lead).roundToLong(), preferredMaximum))
        val outEnd = minOf(TrackSignalOps.safeOutEndMs(out), request.outDecodeRangeMs?.endMs ?: Long.MAX_VALUE) - 550
        val inEnd = minOf(TrackSignalOps.safeInEndMs(incoming), request.inDecodeRangeMs?.endMs ?: Long.MAX_VALUE) - 550
        val openingFloor = maxOf(incoming.silentIntroEndMs, request.inDecodeRangeMs?.startMs ?: 0)
        val baseInFloor = maxOf(openingFloor, incoming.recommendedCueInMs)
        val entryLimit = (MIX_MAX_ENTRY_SKIP_SECONDS * 1000).roundToLong()
        val incomingBar = TrackSignalOps.barDurationMs(incoming)
        val incomingGroove = if ((out.energyCurve.maxOrNull() ?: .7f) >= .55f)
            TrackSignalOps.firstGrooveArrivalMs(incoming, incomingBar, entryLimit) ?:
                TrackSignalOps.headBuildup(incoming)?.startMs?.takeIf {
                    (TrackSignalOps.meanEnergyInWindow(incoming, baseInFloor, baseInFloor + 2 * incomingBar) ?: 1.0) < .48
                } else null
        val inFloor = maxOf(baseInFloor, incomingGroove ?: 0)
        val drops = TrackSignalOps.musicalArrivals(incoming)
            .filter { it in inFloor until inEnd }.distinct().sorted()
        val marks = loopDownbeats(out)
        val outPhraseMarks = phraseMarks(out, marks, outBar)
        val incomingMarks = loopDownbeats(incoming)
        val inPhraseMarks = phraseMarks(incoming, incomingMarks, incomingBar)
        val openingCue = inPhraseMarks.firstOrNull { it >= openingFloor }
            ?: incomingMarks.firstOrNull { it >= openingFloor }
            ?: openingFloor
        val openingTeaser = if (openingCue - openingFloor <= incomingBar) {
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
        val roll = move.technique == DjTechnique.LOOP_ROLL_DROP_SLAM
        val pairedArrival = move.technique == DjTechnique.DOUBLE_DROP
        val needsArrival = move.technique.signatureMove in arrivalMoves ||
            (move.nativeDrop && move.technique == DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE)
        val hook = move.technique == DjTechnique.HOOK_INTERPOLATION_TEASE
        if ((needsArrival && drops.isEmpty()) || (hook && openingTeaser == null)) return null
        val phraseBlend = move.technique == DjTechnique.PHRASE_BLEND
        val maxBars = if (phraseBlend || move.technique in setOf(DjTechnique.STAGGERED_STEM_SHUFFLE,
                DjTechnique.LOOP_EXTEND_RIDE, DjTechnique.INSTRUMENTAL_BED, DjTechnique.GROOVE_TRADE)) 16 else 8
        // Prefer the full phrase, but short real-song runways can still support
        // a four-bar Festival move. Geometry, lyric and acoustic guards still apply.
        val longest = if (openingTeaser != null && move.nativeDrop) minOf(maxBars, 8) else maxBars
        val lengths = listOf(longest, 8, 4).distinct() + if (compact) listOf(2, 1) else emptyList()
        for (bars in lengths) {
            // A phrase blend plays B's own intro under A; no muffled teaser loop.
            val opening = (landingTeaser ?: openingTeaser)?.takeIf { bars >= 4 && (hook || move.nativeDrop) }
            // Native arrivals strike at the end of an OUT phrase. Their IN-beat
            // landing runway follows that event; subtracting it from an OUT-bar
            // duration put the actual swap between outgoing beats at unequal BPM.
            val active = (bars * 4 * beat + when {
                move.nativeDrop -> incomingBeat
                bars == 4 && needsArrival -> 4 * beat
                else -> 0.0
            }).roundToLong()
            // A phrase blend swaps the bass lines halfway through, so its strike is mid-blend.
            val tail = if (move.nativeDrop) active - (bars * 4 * beat).roundToLong()
                else if (phraseBlend) active - (bars * 2 * beat).roundToLong()
                else (beat * 4).roundToLong().coerceAtMost(active / 2)
            // A teaser releases from its source END, not its opening cue. Place
            // that end so the intervening run-on reaches the drop at the swap.
            // If no whole analyzed loop fits, use the existing straight drop cue.
            val teaser = if (bars >= 4 && !move.nativeDrop && needsArrival) {
                val runOn = ((maxOf(active - tail, (16 * beat).roundToLong()) - (16 * beat).roundToLong()) * move.incomingRate).roundToLong()
                drops.asSequence().mapNotNull { drop -> AutoIntroTeaser.beforeLanding(incoming, openingFloor, drop - runOn) }
                    .firstOrNull { it.startMs <= baseInFloor + entryLimit &&
                        it.endMs + runOn + tail * move.incomingRate + settleRunwayMs < inEnd }
            } else if (needsArrival) null else opening
            // A captured loop needs its established constant overlap clock. Re-place
            // the entire move rather than grafting loop geometry onto a varying clock.
            if (duringBlend && teaser != null) return legacyPlacement()
            if (hook && teaser == null) continue
            val hookCycleMs = teaser?.takeIf { hook }?.let { (it.endMs - it.startMs) / move.incomingRate }
            val rawBeforeStrike = if (hookCycleMs != null) {
                val cycles = ((active - tail) / hookCycleMs).toInt().coerceAtLeast(1)
                (cycles * hookCycleMs).roundToLong().takeIf { it < active } ?: continue
            } else maxOf(active - tail, if (teaser == null) 0 else (16 * beat).roundToLong())
            // A half-time B needs two OUT bars to complete one IN bar. Keep
            // sustained matched blends on that shared bar pulse; native and
            // polyrhythmic pivots retain their own intentional event mapping.
            val jointBar = maxOf(4 * beat, 4 * incomingBeat)
            val candidateBeforeStrike = if (!duringBlend && move.beatMatched && !move.nativeDrop && hookCycleMs == null) {
                (floor(rawBeforeStrike / jointBar + 1e-6) * jointBar).roundToLong()
                    .takeIf { it > 0 && it < active } ?: rawBeforeStrike
            } else rawBeforeStrike
            val teaserHold = teaser?.let { (approach + 16 * beat).roundToLong() }
            val hold = when {
                teaserHold != null -> if (move.nativeDrop || hook) approach + candidateBeforeStrike else teaserHold
                move.nativeDrop -> approach + (candidateBeforeStrike - incomingBeat.roundToLong()).coerceAtLeast(0)
                else -> approach
            }
            val release = approach + active
            val tempoClock = if (duringBlend) BlendTempoClock.create(hold / 1000.0, release / 1000.0,
                move.outgoingRate, move.incomingRate) ?: return legacyPlacement() else null
            val beforeStrike = if (tempoClock != null && !move.nativeDrop) {
                val sourceBarMs = maxOf(240_000 / out.bpm, 240_000 / incoming.bpm * move.outgoingRate)
                val sourceAtStrike = tempoClock.advance(DeckTarget.OUT, candidateBeforeStrike / 1000.0) * 1000.0
                val sourceBeat = (sourceAtStrike / sourceBarMs).roundToLong() * sourceBarMs
                if (sourceBeat > 0) (tempoClock.mixTimeAtAdvance(DeckTarget.OUT, sourceBeat / 1000.0) * 1000).roundToLong()
                    .coerceIn(1, active - 1) else candidateBeforeStrike
            } else candidateBeforeStrike
            val strikeInAdvance = (tempoClock?.advance(DeckTarget.IN, (approach + beforeStrike) / 1000.0)?.times(1000)
                ?: ((approach + beforeStrike - hold) * move.incomingRate)).roundToLong()
            val incomingAdvance = tempoClock?.advance(DeckTarget.IN, release / 1000.0)?.times(1000)
                ?: ((release - hold) * move.incomingRate)
            fun safeVocalCue(cue: Long) = !request.preferNoStemVariant ||
                (TrackSignalOps.vocalAtMs(incoming, cue) ?: 0f) <= .4f ||
                cue <= baseInFloor + 40 ||
                incoming.lyricSpans.any { abs(it.startMs - cue) <= 40 }
            val dropCues = drops.filter { drop ->
                val cue = drop - strikeInAdvance
                val quietPreroll = incomingGroove != null && cue < incomingGroove &&
                    (TrackSignalOps.meanEnergyInWindow(incoming, cue, cue + 4 * incomingBar) ?: 1.0) < .58
                cue >= baseInFloor && !quietPreroll && drop + incomingAdvance - strikeInAdvance < inEnd &&
                    drop <= baseInFloor + entryLimit && safeVocalCue(if (move.nativeDrop) drop else cue) &&
                    TrackSignalOps.entryAllowed(incoming, cue, true)
            }.map { it - strikeInAdvance }
            fun eligibleOtherCue(atMs: Long): Boolean = atMs in inFloor..(baseInFloor + entryLimit) &&
                safeVocalCue(atMs) && TrackSignalOps.entryAllowed(incoming, atMs, false)
            fun cueForMark(mark: Long): Long = if (move.nativeDrop) mark - strikeInAdvance else mark
            val otherCues = inPhraseMarks.map(::cueForMark).filter(::eligibleOtherCue)
                .ifEmpty { incomingMarks.map(::cueForMark).filter(::eligibleOtherCue) }
            val fitLimit = inEnd - (incomingAdvance + settleRunwayMs)
            val eligiblePrimary = (if (needsArrival) dropCues else otherCues + dropCues).distinct().filter { it <= fitLimit }
            val cueOrNull = (if (teaser != null) listOf(teaser.startMs).filter { teaser.endMs <= fitLimit } else {
                eligiblePrimary.ifEmpty {
                    if (needsArrival) emptyList() else (listOf(baseInFloor) + if (compact) listOf(openingCue) else emptyList())
                        .distinct()
                        .filter { eligibleOtherCue(it) && it <= fitLimit }
                }
            }).minByOrNull { next -> rejected.count { it.second == next } }
            if (cueOrNull == null) {
                gates.cue++
                continue
            }
            val cue: Long = cueOrNull
            // Starting a documented phrase preserves its first word; cutting into
            // an already active phrase without stems remains a hard rejection.
            if ((teaser?.endMs ?: cue) + incomingAdvance + settleRunwayMs > inEnd) {
                gates.cue++
                continue
            }
            val leadAndActive = tempoClock?.advance(DeckTarget.OUT, release / 1000.0)?.times(1000)
                ?: (lead + active * move.outgoingRate)
            val sourceBeforeStrike = tempoClock?.advance(DeckTarget.OUT, (approach + beforeStrike) / 1000.0)?.times(1000)
                ?: (lead + beforeStrike * move.outgoingRate)
            val outgoingArrivals = TrackSignalOps.musicalArrivals(out)
            val buildEnds = if (needsArrival) TrackSignalOps.effectiveBuilds(out).map { it.endMs } else emptyList()
            val preferredArrivals = if (pairedArrival) buildEnds.filter { end -> outgoingArrivals.any { abs(it - end) <= 40 } } + outgoingArrivals
                else buildEnds
            // Structural labels are coarse; resolve the outgoing event against
            // its own analyzed rhythm before projecting back through the ramp.
            val preferredStarts = preferredArrivals.distinct().map {
                (TrackSignalOps.musicalArrivalAt(out, it) - sourceBeforeStrike).roundToLong()
            }
            // Blends start on a phrase; native pivots resolve at a phrase/bar.
            // Project that audible event back through the actual source ramp.
            val phraseAnchors = outPhraseMarks
            fun startsAt(anchors: List<Long>) = anchors.map {
                (it - if (move.nativeDrop) sourceBeforeStrike else lead).roundToLong()
            }
            val target = out.durationMs * .82
            val phraseStarts = startsAt(phraseAnchors).sortedBy { abs(it - target) }
            val allStarts = (preferredStarts + if (pairedArrival) emptyList() else
                phraseStarts + startsAt(marks).sortedBy { abs(it - target) } +
                    if (compact && marks.isEmpty()) listOf(hardFloor) else emptyList()).distinct()
            var body: QuantizedLoopSlice? = null
            var autoOutro: QuantizedLoopSlice? = null
            var loopReleaseMixMs: Double? = null
            val exit = allStarts.firstOrNull { start ->
                if ((start to cue) in rejected) { gates.rejected++; return@firstOrNull false }
                if (start < minimum) { gates.floor++; return@firstOrNull false }
                if (start + lead >= outEnd) { gates.end++; return@firstOrNull false }
                if (!compact && start + lead > preferredMaximum) { gates.ceiling++; return@firstOrNull false }
                // A beatless breakdown is a real energy collapse too. Retain
                // an instrumental body before it, rather than muting the only
                // surviving keys while waiting for the incoming drop.
                val collapse = listOfNotNull(fading,
                    out.phraseSpans.firstOrNull { it.role == DjPhraseRole.BREAKDOWN_BEATLESS &&
                        it.endMs > start && it.startMs < start + leadAndActive }?.startMs).minOrNull()
                val afterApproach = ceil(start + lead).toLong()
                body = collapse?.let {
                    AutoOutroExtender.capture(out, afterApproach,
                        minOf(it, outEnd, (start + sourceBeforeStrike).roundToLong()))
                }
                val runwayEnd = minOf(outEnd, collapse ?: outEnd)
                val naturalRunway = runwayEnd - (start + lead)
                val neededRunway = if (tempoClock != null) leadAndActive - lead else
                    (if (modern) maxBars * 4 * beat else active.toDouble()) * move.outgoingRate
                val needsLoop = naturalRunway < neededRunway
                autoOutro = if (needsLoop && !pairedArrival) AutoOutroExtender.capture(out,
                    afterApproach, minOf(runwayEnd, (start + leadAndActive).roundToLong())) else null
                loopReleaseMixMs = autoOutro?.let { slice ->
                    val startMix = (approach + (slice.startMs - start - lead) / move.outgoingRate)
                        .coerceAtLeast(approach.toDouble())
                    quantizedLoopReleaseMixMs(slice, startMix, release.toDouble(), move.outgoingRate)
                }
                val acousticEnd = (start + leadAndActive).roundToLong()
                val protected = !request.outgoingPhraseAt(acousticEnd).exitBlocked
                val loopEnd = autoOutro?.endMs
                val loopRelease = loopReleaseMixMs
                val loopFits = loopEnd != null && loopRelease != null &&
                    loopEnd + (release - loopRelease) * move.outgoingRate <= runwayEnd + 1
                if (!loopFits) loopReleaseMixMs = null
                val fits = loopFits || acousticEnd <= (if (compact) outEnd else runwayEnd)
                if (!(protected || compact)) gates.phrase++ else if (!fits) gates.fit++
                (protected || compact) && fits
            } ?: continue
            val swap = approach + beforeStrike
            val usableOutro = autoOutro.takeIf { loopReleaseMixMs != null }
            val bed = body?.takeIf { !roll && usableOutro == null }?.let { slice ->
                val start = approach + (slice.startMs - exit - lead) / move.outgoingRate
                val cycle = slice.beats * beat
                val cycles = ((release - start) / cycle).roundToLong()
                if (cycles > 0 && abs(start + cycles * cycle - release) <= 1 &&
                    abs(cycle * move.outgoingRate - (slice.endMs - slice.startMs)) <= 2) {
                    InstrumentalBedCarry(start.roundToLong(), slice.beats)
                } else null
            }
            if (duringBlend && (usableOutro != null || bed != null)) return legacyPlacement()
            val localMove = move.copy(approachSeconds = approach / 1000.0, bedCarry = bed, deckBAutoTrimDb = autoTrim,
                blendTempoClock = tempoClock,
                outgoingLoopStartSec = usableOutro?.startMs?.div(1000.0), outgoingLoopEndSec = usableOutro?.endMs?.div(1000.0),
                outgoingLoopStartMixSec = usableOutro?.let { (approach + (it.startMs - exit - lead) / move.outgoingRate).coerceAtLeast(approach.toDouble()) / 1000.0 },
                outgoingLoopReleaseMixSec = loopReleaseMixMs?.div(1000.0),
                incomingLoopStartSec = teaser?.startMs?.div(1000.0), incomingLoopEndSec = teaser?.endMs?.div(1000.0),
                incomingLoopStartMixSec = teaser?.let { approach / 1000.0 },
                incomingLoopReleaseMixSec = teaser?.let { hold / 1000.0 })
            val plan = TransitionPlanV1(
                planId = "plan-${request.generation}-${recipe.id}-${move.technique}-$exit-$cue", generation = request.generation,
                outTrackId = out.trackId, inTrackId = incoming.trackId, outTitle = request.outTitle, inTitle = request.inTitle,
                djLevel = legacyLevelForEnergy(request.mixEnergy), mixEnergy = request.mixEnergy,
                geometry = TransitionGeometry.STRAIGHT, frozenExitMs = exit, frozenEntryMs = cue,
                swapDownbeatMs = exit + swap, overlapDurationMs = release, barDurationMs = bar,
                tempoKnots = listOfNotNull(TempoKnot(0, exit, out.bpm),
                    TempoKnot(approach, (exit + lead).roundToLong(), 60_000 / beat).takeIf { approach > 0 },
                    TempoKnot(release, (exit + leadAndActive).roundToLong(),
                        if (tempoClock != null) out.bpm * move.outgoingRate else 60_000 / beat)),
                recipeId = recipe.id, recipeName = move.technique.displayName, recipeDescription = recipe.description,
                hasNoStemVariant = move.technique != DjTechnique.INSTRUMENTAL_BED,
                recipeParams = mapOf("overlapBars" to bars.toDouble(), "incomingHoldSec" to hold / 1000.0,
                    "clubEngine" to 1.0, "incomingBeatSec" to incomingNativeBeat / 1000.0),
                incomingKeyCamelot = incoming.keyCamelot, lastPhraseDownbeatMs = (exit + sourceBeforeStrike).roundToLong(),
                choreography = localMove, placementReasons = listOfNotNull(move.technique.displayName,
                    CandidateGenerator.ENTRY_GROOVE_TAG.takeIf { incomingGroove != null },
                    CandidateGenerator.ENTRY_BUILDUP_TAG.takeIf { TrackSignalOps.headBuildup(incoming)?.startMs == cue },
                    "Outro energy rescue".takeIf { bed != null },
                    "Auto-outro ${usableOutro?.beats?.div(4)}-bar rhythmic loop".takeIf { usableOutro != null },
                    "Muffled auto-intro hook teaser".takeIf { teaser != null }),
            )
            // Freeze source/event identity as well as a wall-clock timestamp.
            // Final render geometry can then prove that it plays the chosen
            // musical event, including native-rate/open-format arrivals.
            val eventPlan = MusicalEventAlignment.freeze(plan, out, incoming)
            val safePlan = if (roll || move.technique == DjTechnique.HARMONIC_RISER) {
                val curves = ClubEngineCurves(eventPlan, localMove)
                val startMs = eventPlan.outgoingRhythmAt(curves.rollStart * 1000.0)
                val endMs = eventPlan.outgoingRhythmAt(curves.gapStart * 1000.0)
                val vocal = loopVocalEvidence(out, startMs, endMs)
                val safe = out.gridConfidence >= .65f && usableOutro == null && vocal != null &&
                    vocal.mean < .22f && vocal.peak < .45f && loopSectionIsSafe(out, startMs, endMs) &&
                    out.lyricSpans.none { it.startMs < endMs && it.endMs > startMs }
                if (!safe && roll) continue
                if (safe && duringBlend) return legacyPlacement()
                if (safe) eventPlan.copy(recipeParams = eventPlan.recipeParams + ("beatRollSafe" to 1.0)) else eventPlan
            } else eventPlan
            val placed = harmonicAndBass(request, safePlan, localMove, swap, release) ?: continue
            // A long native hold may span a real outgoing breakdown or fade.
            // Try the next shorter phrase here, rather than spending every
            // placement attempt on eight bars that cannot carry their energy.
            if (move.nativeDrop) {
                val report = AcousticMixVerifier.verify(request, placed, EnvelopeAcousticProbeProvider)
                if (report.verdict == com.music.bitchord.djmix.core.contracts.AcousticVerdict.FAILED) continue
            }
            return placed
        }
        return if (duringBlend) legacyPlacement() else null
    }

    private fun harmonicAndBass(request: PlannerRequest, plan: TransitionPlanV1, move: Vc108Choreography,
        swap: Long, release: Long): TransitionPlanV1? {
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
        val bed = move.technique == DjTechnique.INSTRUMENTAL_BED
        val holdMs = ((plan.recipeParams["incomingHoldSec"] ?: 0.0) * 1000).roundToLong()
        val tempoClock = BlendTempoClock.from(plan)
        val vocalEntry = if (bed) {
            // vc94 C4 clears A's voice one bar before B's actual vocal entry.
            // Use detected entries, never a made-up section/genre assumption.
            val from = plan.incomingAt(holdMs.toDouble())
            val until = plan.incomingAt(release.toDouble())
            val entries = incoming.withExternalLyrics(request.lyricsIn).lyricSpans.map { it.startMs } +
                incoming.beatsMs.filter { it in from..until &&
                    (TrackSignalOps.vocalAtMs(incoming, it) ?: 0f) >= .45f &&
                    (TrackSignalOps.vocalAtMs(incoming, (it - 250).coerceAtLeast(0)) ?: 0f) < .45f }
            entries.asSequence().filter { it in from..until }.map {
                tempoClock?.mixTimeAtAdvance(DeckTarget.IN, (it - plan.frozenEntryMs) / 1000.0)
                    ?.times(1000)?.roundToLong() ?: (holdMs + ((it - from) / move.incomingRate).roundToLong())
            }.filter { it >= holdMs + plan.barDurationMs && it < release - 40 }.minOrNull() ?: return null
        } else null
        val finish = if (bed) null else request.outgoingPhraseAt(outAt).phraseFinishMs?.let { finishAt ->
            (tempoClock?.mixTimeAtAdvance(DeckTarget.OUT, (finishAt - plan.frozenExitMs) / 1000.0)
                ?.times(1000)?.roundToLong() ?: (swap + (finishAt - outAt) / move.outgoingRate).roundToLong())
                .takeIf { it in 0..(release - 450) }
        }
        val stemTargets = if (request.preferNoStemVariant) emptySet() else buildSet {
            when (move.technique) {
                DjTechnique.INSTRUMENTAL_BED -> {
                    add(DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS))
                    add(DeckStemRequirement(DeckTarget.OUT, StemKind.OTHER))
                }
                DjTechnique.GROOVE_TRADE -> if (request.stemsExpected) {
                    for (deck in DeckTarget.entries) StemKind.entries.forEach { add(DeckStemRequirement(deck, it)) }
                }
                DjTechnique.ACAPELLA_RIDE, DjTechnique.STEM_MASHUP_VOCAL_OVER ->
                    StemKind.entries.forEach { add(DeckStemRequirement(DeckTarget.OUT, it)) }
                DjTechnique.LOOP_EXTEND_RIDE -> if (finish != null) add(DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS)) else Unit
                DjTechnique.STAGGERED_STEM_SHUFFLE, DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE -> {
                    for (deck in DeckTarget.entries) {
                        add(DeckStemRequirement(deck, StemKind.DRUMS))
                        if (move.technique == DjTechnique.STAGGERED_STEM_SHUFFLE) {
                            add(DeckStemRequirement(deck, StemKind.OTHER))
                            if (finish != null) add(DeckStemRequirement(deck, StemKind.VOCALS))
                        }
                    }
                }
                else -> Unit
            }
        }
        val approach = plan.approachMs.roundToLong()
        val beatMs = plan.barDurationMs / 4.0
        val incomingHoldMs = (plan.recipeParams["incomingHoldSec"] ?: 0.0) * 1000
        val swaps = when (move.technique) {
            DjTechnique.DOUBLE_DROP -> listOf(swap to DeckTarget.IN)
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
        if (move.technique == DjTechnique.BASS_TRADE && bassEdges.isEmpty()) return null
        return plan.copy(requiredStems = stemTargets,
            recipeParams = plan.recipeParams + (vocalEntry?.let { mapOf("vocalEntrySec" to it / 1000.0) } ?: emptyMap()),
            outgoingPitchSemitones = 0, choreography = move.copy(bassSwap = bassEdges.isNotEmpty(), bassEdges = bassEdges,
            melodySwap = harmony?.let { it.recommendMelodySwap || it.bestShiftSemitones != 0 } ?: run {
                val a = CamelotKey.parse(out.keyCamelot)
                val b = CamelotKey.parse(incoming.keyCamelot)
                a != null && b != null && a.compatibilityScore(b) < .5
            },
            vocalFinishOffsetMs = finish,
            outgoingVocalMuteMs = vocalEntry?.minus(40) ?: move.outgoingVocalMuteMs,
            incomingVocalDelayMs = if (bed || move.technique == DjTechnique.GROOVE_TRADE) 0 else
                maxOf(finish ?: 0, release.takeIf { (move.tempoGlide?.settleSeconds ?: 0.0) > 0 } ?: 0),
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

    private fun Double?.orDefault(default: Double) = this ?: default

    /** Weakest beat grid a 16-bar phrase blend is trusted to hold together on. */
    private const val MIN_BLEND_GRID_CONFIDENCE = .45f
}

private fun TrackAnalysisV3.withExternalLyrics(lyrics: List<LyricSpanMs>): TrackAnalysisV3 =
    if (lyrics.isEmpty()) this else copy(lyricSpans = lyricSpans + lyrics.map { LyricPhraseSpan(it.startMs, it.endMs) })

/** Absolute source bounds; both ends are analyzed downbeats, never rounded seconds. */
data class QuantizedLoopSlice(val startMs: Long, val endMs: Long, val beats: Int)

private fun loopDownbeats(track: TrackAnalysisV3): List<Long> = track.downbeatsMs.ifEmpty {
    track.beatsMs.filterIndexed { index, _ -> index % track.beatsPerBar.coerceIn(2, 12) == 0 }
}.distinct().sorted()

private fun phraseMarks(track: TrackAnalysisV3, marks: List<Long>, barMs: Long): List<Long> {
    val phraseBars = TrackSignalOps.phraseBars(track)
    val anchor = track.structure.phraseAnchorBar.coerceAtLeast(0)
    val snappedPhrases = track.structure.phrases.map { TrackSignalOps.snapToDownbeat(track, it.timeMs, barMs) }
    val stridedMarks = marks.filterIndexed { index, _ -> ((index - anchor) % phraseBars + phraseBars) % phraseBars == 0 }
    return (snappedPhrases + stridedMarks).distinct().sorted().ifEmpty { marks }
}

internal fun quantizedLoopReleaseMixMs(
    slice: QuantizedLoopSlice,
    startMixMs: Double,
    releaseMixMs: Double,
    outgoingRate: Double,
): Double? {
    val cycleMs = (slice.endMs - slice.startMs) / outgoingRate
    if (!cycleMs.isFinite() || cycleMs <= 0.0 || !startMixMs.isFinite() || startMixMs >= releaseMixMs) return null
    val cycles = kotlin.math.floor((releaseMixMs - startMixMs + 1e-6) / cycleMs).toLong()
    if (cycles < 1) return null
    return (startMixMs + cycles * cycleMs).coerceAtMost(releaseMixMs)
}

private data class LoopVocalEvidence(val mean: Float, val peak: Float)

private fun loopVocalEvidence(track: TrackAnalysisV3, startMs: Long, endMs: Long): LoopVocalEvidence? {
    val curve = track.vocalPresence50fps
    if (curve.isEmpty() || endMs <= startMs) return null
    val first = (startMs / 20L).toInt().coerceAtLeast(0)
    val requestedLast = ((endMs - 1L) / 20L).toInt()
    if (first >= curve.size || requestedLast > curve.lastIndex) return null
    val last = requestedLast
    var sum = 0.0
    var peak = 0f
    var count = 0
    for (frame in first..last) {
        val at = frame * 20L
        if (track.vocalCoverageMs.isNotEmpty() && track.vocalCoverageMs.none { at >= it.startMs && at < it.endMs }) return null
        val value = curve[frame]
        if (!value.isFinite() || value !in 0f..1f) return null
        sum += value
        peak = maxOf(peak, value)
        count++
    }
    return if (count > 0) LoopVocalEvidence((sum / count).toFloat(), peak) else null
}

private fun phraseWorthyStart(track: TrackAnalysisV3, startMs: Long, sliceBeats: Int): Boolean {
    val toleranceMs = (TrackSignalOps.beatDurationMs(track) / 3L).coerceAtLeast(40L)
    if (track.structure.phrases.any { abs(it.timeMs - startMs) <= toleranceMs }) return true
    if (track.structure.sections.isEmpty()) return false
    val downs = track.downbeatsMs.distinct().sorted()
    val index = downs.indexOfFirst { abs(it - startMs) <= toleranceMs }
    val barsPerLoop = sliceBeats / track.beatsPerBar.coerceIn(2, 12)
    val anchor = track.structure.phraseAnchorBar
    return index >= 0 && barsPerLoop in setOf(1, 2, 4) &&
        ((index - anchor) % 4 + 4) % 4 == 0
}

private fun loopSectionIsSafe(track: TrackAnalysisV3, startMs: Long, endMs: Long): Boolean {
    if (track.structure.breakdowns.any { it.startMs < endMs && it.endMs > startMs } ||
        TrackSignalOps.effectiveDrops(track).any { it.timeMs in startMs until endMs } ||
        track.phraseSpans.any { it.startMs < endMs && it.endMs > startMs &&
            it.role in setOf(DjPhraseRole.BREAKDOWN_BEATLESS, DjPhraseRole.DEAD_SILENCE, DjPhraseRole.OUTRO_FADING,
                DjPhraseRole.VERSE_VOCAL) }
    ) return false
    val overlapping = track.structure.sections.filter { it.startMs < endMs && it.endMs > startMs }
    if (overlapping.size != 1) return false
    val section = overlapping.single()
    if (section.startMs > startMs || section.endMs < endMs || section.type in setOf(
            SectionType.SILENCE, SectionType.BREAKDOWN, SectionType.BUILD, SectionType.PRE_CHORUS, SectionType.FADE_OUT,
        )
    ) return false
    val grooveSection = section.loopable || section.type in setOf(
        SectionType.OUTRO, SectionType.INSTRUMENTAL, SectionType.CHORUS, SectionType.POST_CHORUS,
        SectionType.HOOK, SectionType.DROP,
    )
    val energy = section.energy.takeIf { it.isFinite() && it > 0f }?.toDouble()
        ?: TrackSignalOps.meanEnergyInWindow(track, startMs, endMs)
    return grooveSection && energy != null && energy >= .35
}

private fun loopEnergySeamIsSmooth(track: TrackAnalysisV3, startMs: Long, endMs: Long): Boolean {
    val barMs = minOf(TrackSignalOps.barDurationMs(track), (endMs - startMs) / 2)
    val headLufs = track.shortTermLufsAt(startMs + barMs / 2)
    val tailLufs = track.shortTermLufsAt(endMs - barMs / 2)
    if (headLufs != null && tailLufs != null && abs(headLufs - tailLufs) > 3.0) return false
    val head = TrackSignalOps.meanEnergyInWindow(track, startMs, startMs + barMs - 1) ?: return false
    val tail = TrackSignalOps.meanEnergyInWindow(track, endMs - barMs, endMs - 1) ?: return false
    return abs(head - tail) <= .18
}

private fun wrapChromaIsConsonant(track: TrackAnalysisV3, startMs: Long, endMs: Long): Boolean {
    val chroma = track.perBeatChroma
    if (chroma.isEmpty()) return true
    val headIndex = track.beatIndexAt(startMs)
    val tailTime = (endMs - TrackSignalOps.beatDurationMs(track)).coerceAtLeast(startMs)
    val tailIndex = track.beatIndexAt(tailTime)
    val head = chroma.getOrNull(headIndex)?.takeIf { it.size == 12 } ?: return false
    val tail = chroma.getOrNull(tailIndex)?.takeIf { it.size == 12 } ?: return false
    if ((head + tail).any { !it.isFinite() }) return false
    val dot = head.indices.sumOf { head[it].toDouble() * tail[it] }
    val norms = kotlin.math.sqrt(head.sumOf { it.toDouble() * it } * tail.sumOf { it.toDouble() * it })
    return norms > 1e-9 && dot / norms >= .72
}

private fun cleanPhraseSlice(track: TrackAnalysisV3, slice: QuantizedLoopSlice): Boolean {
    val vocal = loopVocalEvidence(track, slice.startMs, slice.endMs) ?: return false
    val lyricOverlap = track.lyricSpans.any { it.startMs < slice.endMs && it.endMs > slice.startMs }
    val beatStart = track.beatIndexAt(slice.startMs)
    val beatEnd = track.beatIndexAt(slice.endMs)
    if (beatEnd - beatStart != slice.beats || track.beatsMs.getOrNull(beatStart) != slice.startMs ||
        track.beatsMs.getOrNull(beatEnd) != slice.endMs) return false
    return vocal.mean < .22f && vocal.peak < .45f && !lyricOverlap &&
        phraseWorthyStart(track, slice.startMs, slice.beats) &&
        loopSectionIsSafe(track, slice.startMs, slice.endMs) &&
        loopEnergySeamIsSmooth(track, slice.startMs, slice.endMs) &&
        wrapChromaIsConsonant(track, slice.startMs, slice.endMs)
}

object AutoOutroExtender {
    fun capture(track: TrackAnalysisV3, earliestMs: Long, latestMs: Long): QuantizedLoopSlice? {
        if (!(track.gridConfidence >= .65f) || track.downbeatsMs.isEmpty()) return null
        val downbeats = track.downbeatsMs.distinct().sorted()
        val beatsPerBar = track.beatsPerBar.coerceIn(2, 12)
        val slices = listOf(4, 2, 1).map { it * beatsPerBar }.flatMap { beats -> downbeats.indices.mapNotNull { index ->
            if (beats % beatsPerBar != 0) return@mapNotNull null
            val bars = beats / beatsPerBar
            val start = downbeats[index]
            val end = downbeats.getOrNull(index + bars) ?: return@mapNotNull null
            if (start < earliestMs || end > latestMs || end <= start) return@mapNotNull null
            QuantizedLoopSlice(start, end, beats).takeIf { cleanPhraseSlice(track, it) }
        } }
        return slices.minByOrNull { slice ->
            val vocal = loopVocalEvidence(track, slice.startMs, slice.endMs)?.mean ?: 1f
            val energy = TrackSignalOps.meanEnergyInWindow(track, slice.startMs, slice.endMs) ?: 0.0
            val bar = TrackSignalOps.barDurationMs(track)
            val head = TrackSignalOps.meanEnergyInWindow(track, slice.startMs, slice.startMs + bar) ?: energy
            val tail = TrackSignalOps.meanEnergyInWindow(track, slice.endMs - bar, slice.endMs) ?: energy
            vocal * 4.0 + abs(head - tail) - energy - (if (slice.beats == 16) .15 else 0.0)
        }
    }
}

object AutoIntroTeaser {
    internal fun beforeLanding(track: TrackAnalysisV3, openingFloor: Long, landing: Long): QuantizedLoopSlice? {
        if (!(track.gridConfidence >= .65f) || track.downbeatsMs.isEmpty()) return null
        val marks = track.downbeatsMs.distinct().sorted()
        val index = marks.indexOfFirst { abs(it - landing) <= 40 }
        if (index < 0) return null
        val beatsPerBar = track.beatsPerBar.coerceIn(2, 12)
        return listOf(2, 4, 1).asSequence().map { it * beatsPerBar }.mapNotNull { beats ->
            val start = marks.getOrNull(index - beats / beatsPerBar) ?: return@mapNotNull null
            if (start < openingFloor) return@mapNotNull null
            QuantizedLoopSlice(start, marks[index], beats).takeIf { cleanPhraseSlice(track, it) }
        }.firstOrNull()
    }

    fun capture(track: TrackAnalysisV3, cueMs: Long, latestMs: Long = track.durationMs): QuantizedLoopSlice? {
        if (!(track.gridConfidence >= .65f) || track.downbeatsMs.isEmpty()) return null
        val beat = TrackSignalOps.beatDurationMs(track)
        val cueEnd = minOf(latestMs, cueMs + 4 * beat)
        if (track.vocalPresence50fps.isEmpty() || loopVocalEvidence(track, cueMs, cueEnd)?.let { it.peak >= .45f } != false ||
            track.lyricSpans.any { it.startMs < cueEnd && it.endMs > cueMs }) return null
        val marks = track.downbeatsMs.distinct().sorted()
        val index = marks.indexOfFirst { it >= cueMs }
        if (index < 0) return null
        val beatsPerBar = track.beatsPerBar.coerceIn(2, 12)
        for (beats in listOf(2, 4, 1).map { it * beatsPerBar }) {
            if (beats % beatsPerBar != 0) continue
            val end = marks.getOrNull(index + beats / beatsPerBar) ?: continue
            if (end <= latestMs) {
                val slice = QuantizedLoopSlice(marks[index], end, beats)
                if (cleanPhraseSlice(track, slice)) return slice
            }
        }
        return null
    }
}
