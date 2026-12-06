package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.analysis.PerBeatFeatures
import com.music.bitchord.djmix.core.analysis.VocalPhraseTracker
import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticHardDefect
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnergyGainPoint
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TempoGlideCurve
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import com.music.bitchord.djmix.core.recipes.ChoreoGuard
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

data class AcousticProbeWindow(
    val startFrame: Long,
    val frameCount: Int,
    val outgoingDryRms: Double,
    val incomingDryRms: Double,
    val outgoingVocalRms: Double,
    val incomingVocalRms: Double,
    val outgoingSubBassRms: Double,
    val incomingSubBassRms: Double,
    val outgoingKickOnsetPeak: Double,
    val incomingKickOnsetPeak: Double,
    val summedLufs: Double,
    val truePeakDbtp: Double,
    val summedSubBassRms: Double? = null,
    val kickLagMs: Double? = null,
    val harmonicRoughness: Double? = null,
    val contextFlag: Double = 0.0,
) {
    val masterShortTermLufs: Double get() = summedLufs
    val masterTruePeakDbtp: Double get() = truePeakDbtp

    companion object {
        const val NATIVE_STRIDE = 16

        fun decodeNative(packed: DoubleArray): List<AcousticProbeWindow> {
            // Preserve non-finite measured signal values so the verifier can report
            // a hard PCM defect instead of mislabelling it as missing evidence.
            if (packed.size % NATIVE_STRIDE != 0) return emptyList()
            if ((packed.indices step NATIVE_STRIDE).any { start ->
                    !packed[start].isFinite() || !packed[start + 1].isFinite() ||
                        packed[start + 1] <= 0 || !packed[start + 15].isFinite()
                }) return emptyList()
            return List(packed.size / NATIVE_STRIDE) { index ->
                val start = index * NATIVE_STRIDE
                AcousticProbeWindow(
                    startFrame = packed[start].toLong(), frameCount = packed[start + 1].toInt(),
                    outgoingDryRms = packed[start + 2], incomingDryRms = packed[start + 3],
                    outgoingVocalRms = packed[start + 4], incomingVocalRms = packed[start + 5],
                    outgoingSubBassRms = packed[start + 6], incomingSubBassRms = packed[start + 7],
                    summedSubBassRms = packed[start + 8],
                    outgoingKickOnsetPeak = packed[start + 9], incomingKickOnsetPeak = packed[start + 10],
                    kickLagMs = packed[start + 11].takeIf { it.isFinite() }, harmonicRoughness = packed[start + 12].takeIf { it.isFinite() },
                    summedLufs = packed[start + 13], truePeakDbtp = packed[start + 14], contextFlag = packed[start + 15],
                )
            }
        }
    }
}

data class AcousticProbe(
    val sampleRateHz: Int,
    val windows: List<AcousticProbeWindow>,
    val source: AcousticProbeSource = AcousticProbeSource.CUSTOM,
)

fun interface AcousticProbeProvider {
    fun probe(request: PlannerRequest, plan: TransitionPlanV1): AcousticProbe?
}

internal fun TrackAnalysisV3.beatIndexAt(ms: Long): Int {
    val exact = beatsMs.binarySearch(ms)
    return if (exact >= 0) exact else -exact - 2
}

internal fun TrackAnalysisV3.bassAt(ms: Long): Double? =
    perBeatSubBassRmsDb.getOrNull(beatIndexAt(ms))?.toDouble()?.takeIf { it.isFinite() }

internal fun TrackAnalysisV3.shortTermLufsAt(ms: Long): Double? {
    if (shortTermLufsCurve.isEmpty()) return null
    val index = ((ms - 1_500) / 1_000.0).coerceIn(0.0, shortTermLufsCurve.lastIndex.toDouble())
    val lower = index.toInt()
    val start = shortTermLufsCurve[lower].toDouble().takeIf { it.isFinite() } ?: return null
    val end = shortTermLufsCurve.getOrNull(lower + 1)?.toDouble()?.takeIf { it.isFinite() } ?: start
    return start + (end - start) * (index - lower)
}

internal fun PlannerRequest.outgoingPhraseAt(ms: Long) = VocalPhraseTracker.resolveVocalPhraseFinishMs(
    exitMs = ms,
    lyricSpans = outTrack.lyricSpans + lyricsOut.map { LyricPhraseSpan(it.startMs, it.endMs) },
    vocalPresence50fps = outTrack.vocalPresence50fps,
    barMs = TrackSignalOps.barDurationMs(outTrack),
    phraseBoundariesMs = outTrack.structure.phrases.map { it.timeMs },
    breathPocketsMs = outTrack.breathPocketsMs,
)

internal val TransitionPlanV1.approachMs: Double get() = (choreography?.approachSeconds ?: 0.0) * 1_000

internal fun TransitionPlanV1.outgoingAt(ms: Double): Long {
    val rate = choreography?.outgoingRate ?: 1.0
    val approach = approachMs
    val advance = when {
        approach <= 0 -> ms * rate
        ms <= 0 -> ms
        ms >= approach -> approach * (1 + rate) / 2 + (ms - approach) * rate
        else -> TempoGlideCurve.advance(1.0, rate, approach, ms)
    }
    return frozenExitMs + advance.roundToLong()
}

internal fun TransitionPlanV1.incomingAt(ms: Double): Long {
    val move = choreography
    val hold = (move?.incomingLoopReleaseMixSec ?: recipeParams["incomingHoldSec"])?.times(1000) ?: approachMs
    val rate = move?.incomingRate ?: 1.0
    val settle = (move?.tempoGlide?.settleSeconds ?: 0.0) * 1000
    val afterRelease = (ms - overlapDurationMs).coerceAtLeast(0.0)
    val elapsed = if (settle > 0 && afterRelease > 0) ms - afterRelease else ms
    val settling = if (settle > 0) TempoGlideCurve.advance(rate, 1.0, settle, afterRelease) +
        (afterRelease - settle).coerceAtLeast(0.0) else 0.0
    val start = move?.incomingLoopStartSec?.times(1000)
    val end = move?.incomingLoopEndSec?.times(1000)
    val from = move?.incomingLoopStartMixSec?.times(1000)
    if (start != null && end != null && from != null && end > start && hold > from) {
        if (elapsed >= hold) return (end + (elapsed - hold) * rate + settling).roundToLong()
        // Match freezeVc108DeckRates: the teaser consumes whole source loops,
        // then native resumes from their END. The frozen cue is not replayed.
        val length = end - start
        val loops = ((hold - from) * rate / length).roundToLong().coerceAtLeast(1)
        val advance = loops * length * ((ms - from) / (hold - from)).coerceIn(0.0, 1.0)
        return (start + advance % length).roundToLong()
    }
    return frozenEntryMs + ((elapsed - hold).coerceAtLeast(0.0) * rate + settling).roundToLong()
}

internal fun TransitionPlanV1.outgoingRhythmAt(ms: Double): Long {
    val source = outgoingAt(ms)
    val move = choreography ?: return source
    val start = move.outgoingLoopStartSec?.times(1000)?.roundToLong() ?: return source
    val length = (move.outgoingLoopEndSec?.times(1000)?.roundToLong() ?: return source) - start
    val until = move.outgoingLoopReleaseMixSec?.times(1000) ?: return source
    return when {
        source < start || length <= 0 -> source
        ms < until -> start + (source - start) % length
        else -> start + length + (source - outgoingAt(until))
    }
}

internal fun acousticRoughness(request: PlannerRequest, plan: TransitionPlanV1, ms: Double): Double? {
    val out = request.outTrack.perBeatChroma.getOrNull(request.outTrack.beatIndexAt(plan.outgoingRhythmAt(ms))) ?: return null
    val inn = request.inTrack.perBeatChroma.getOrNull(request.inTrack.beatIndexAt(plan.incomingAt(ms))) ?: return null
    if (out.size != 12 || inn.size != 12 || out.none { it > 0f } || inn.none { it > 0f }) return null
    val pitchOut = plan.outgoingPitchSemitones
    val pitchIn = plan.incomingPitchSemitones
    return PerBeatFeatures.computeWindowHarmonicConsonance(
        FloatArray(12) { out[(it - pitchOut + 12) % 12] },
        FloatArray(12) { inn[(it - pitchIn + 12) % 12] },
    ).roughness.toDouble()
}

object EnvelopeAcousticProbeProvider : AcousticProbeProvider {
    override fun probe(request: PlannerRequest, plan: TransitionPlanV1): AcousticProbe {
        val move = plan.choreography
        val duration = plan.overlapDurationMs.coerceIn(1, 120_000)
        val swap = (plan.swapDownbeatMs - plan.frozenExitMs).coerceIn(0, duration)
        val aLevel = request.outTrack.integratedLufs.toDouble()
        val bLevel = request.inTrack.integratedLufs.toDouble()
        val targetLevel = minOf(aLevel, bLevel)
        // The unified engine holds A at full level until the authored arrival.
        // A generic cosine fade predicted a 25 LU hole while B was still held.
        val curves = move?.takeIf { plan.recipeParams["clubEngine"] == 1.0 }?.let { ClubEngineCurves(plan, it) }
            ?.takeIf { it.dropArrival || move?.nativeDrop == true || it.hold > (move?.approachSeconds ?: 0.0) }
        val outFader = curves?.fader(DeckTarget.OUT)
        val inFader = curves?.fader(DeckTarget.IN)
        val windows = (-1_000L until duration + 1_000L step 100).map { start ->
            val t = start + 50.0
            val progress = ((t - plan.approachMs) / (duration - plan.approachMs).coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
            val outGain = outFader?.let { ChoreoGuard.evaluateLaneAt(it, t / 1000.0).toDouble() } ?: cos(progress * PI / 2)
            val teaserStart = move?.incomingLoopStartMixSec?.times(1000)
            val teaserRelease = move?.incomingLoopReleaseMixSec?.times(1000)
            val teaserActive = teaserStart != null && teaserRelease != null && t >= teaserStart && t < teaserRelease
            val hold = (plan.recipeParams["incomingHoldSec"] ?: 0.0) * 1000
            val inGain = inFader?.let { ChoreoGuard.evaluateLaneAt(it, t / 1000.0).toDouble() } ?: (sin(progress * PI / 2) * when {
                teaserActive -> .45
                t < hold -> 0.0
                else -> 1.0
            })
            val aAt = plan.outgoingRhythmAt(t)
            val bAt = plan.incomingAt(t)
            val dryA = amp(request.outTrack.shortTermLufsAt(aAt) ?: aLevel) * outGain
            val dryB = amp(request.inTrack.shortTermLufsAt(bAt) ?: bLevel) * inGain
            val keptVocal = move?.vocalFinishOffsetMs?.let { (1.0 - (t - it) / 450.0).coerceIn(0.0, 1.0) }
            val aVocal = vocal(request.outTrack, aAt) * when {
                move?.outgoingVocalMuteMs?.let { t >= it } == true -> 0.0
                keptVocal != null -> maxOf(outGain, keptVocal)
                else -> outGain
            }
            val bVocal = if (teaserActive || t < (move?.incomingVocalDelayMs ?: 0)) 0.0 else vocal(request.inTrack, bAt) * inGain
            val aBassGain = if (move?.bassSwap == true && t >= swap) .025 else 1.0
            val bBassGain = if (move?.bassSwap == true && t < swap) .025 else 1.0
            val wash = move?.harmonicWash == true && t >= plan.approachMs
            val aBass = amp(request.outTrack.bassAt(aAt) ?: -120.0) * outGain * aBassGain * if (wash) .08 else 1.0
            val bBass = if (teaserActive) 0.0 else amp(request.inTrack.bassAt(bAt) ?: -120.0) * inGain * bBassGain
            val energy = db(sqrt(dryA * dryA + dryB * dryB)) +
                (if (curves == null) move?.energyCompensationDb ?: 0.0 else 0.0) * sin(progress * PI)
            AcousticProbeWindow(start, 100, dryA, dryB, aVocal, bVocal, aBass, bBass, 0.0, 0.0,
                if (energy.isFinite()) energy else targetLevel, minOf(-1.0, energy + 8.0),
                summedSubBassRms = sqrt(aBass * aBass + bBass * bBass),
                kickLagMs = null,
                harmonicRoughness = if (wash) 0.0 else acousticRoughness(request, plan, t))
        }
        return AcousticProbe(1_000, windows, AcousticProbeSource.ENVELOPE_SIMULATION)
    }

    private fun vocal(track: TrackAnalysisV3, ms: Long): Double =
        if (ms !in 0 until track.durationMs) 0.0
        else maxOf(TrackSignalOps.vocalAtMs(track, ms)?.toDouble() ?: 0.0,
            if (track.lyricSpans.any { it.contains(ms) }) .8 else 0.0) * .25
}

private fun amp(db: Double): Double = 10.0.pow(db / 20.0)
private fun db(amp: Double): Double = 20 * log10(amp.coerceAtLeast(1e-6))

object AcousticMixVerifier {
    const val MAX_REPAIR_PASSES = 1

    internal fun recentSignatures(request: PlannerRequest): Set<DjTechnique> {
        // Everyday blends do not spend the last-three-tricks window at any energy.
        val everyday = { move: DjTechnique -> move == DjTechnique.PHRASE_BLEND }
        val recent = request.recentTechniques.map { it.signatureMove }.filterNot(everyday)
            .takeLast(3).ifEmpty {
            request.recentRecipeIds.asReversed().asSequence().flatMap { rawId ->
                val id = rawId.trim().uppercase()
                if (id == DjTechnique.PHRASE_BLEND.trueDjRecipeId) emptyList() else
                    DjTechnique.entries.filter { it.name == id || it.festivalRecipeId == id || it.trueDjRecipeId == id }
            }.map { it.signatureMove }.filterNot(everyday).distinct().take(3).toList()
        }
        return recent.toSet()
    }

    fun verify(
        request: PlannerRequest,
        plan: TransitionPlanV1,
        provider: AcousticProbeProvider = request.acousticProbeProvider ?: EnvelopeAcousticProbeProvider,
    ): AcousticVerificationReport {
        val probe = provider.probe(request, plan)
        if (probe == null || probe.sampleRateHz <= 0 || probe.windows.isEmpty()) {
            return AcousticVerificationReport(AcousticGate.entries.associateWith { false }, emptyMap(),
                probe?.source ?: AcousticProbeSource.CUSTOM, AcousticGate.entries.toSet(), verdict = AcousticVerdict.NO_PROBE)
        }
        val duration = plan.overlapDurationMs.toDouble()
        val native = probe.source == AcousticProbeSource.NATIVE_PCM
        val measured = probe.source != AcousticProbeSource.ENVELOPE_SIMULATION
        val move = plan.choreography
        val cut = move?.outgoingVocalMuteMs?.toDouble() ?: move?.vocalFinishOffsetMs?.toDouble() ?: duration
        val blocked = request.outgoingPhraseAt(plan.outgoingAt(cut)).exitBlocked
        val beatMs = 60_000.0 / request.inTrack.bpm.takeIf { it > 1 }.orDefault(120.0)
        val scale = 1_000.0 / probe.sampleRateHz
        val unavailable = mutableSetOf<AcousticGate>()
        val metrics = mutableMapOf<String, Double>()
        val windows = probe.windows.filter { it.frameCount > 0 }.sortedBy { it.startFrame }
        val nonFinitePcm = windows.any { w -> listOf(w.outgoingDryRms, w.incomingDryRms,
            w.outgoingVocalRms, w.incomingVocalRms, w.outgoingSubBassRms, w.incomingSubBassRms,
            w.summedLufs, w.truePeakDbtp).any { !it.isFinite() } }
        val isolatedVocals = !request.preferNoStemVariant && listOf(DeckTarget.OUT, DeckTarget.IN).all { deck ->
            plan.requiredStems.any { it.deck == deck && it.stem == StemKind.VOCALS }
        }
        val lyricEvidence = (request.outTrack.lyricSpans.isNotEmpty() || request.lyricsOut.isNotEmpty()) &&
            (request.inTrack.lyricSpans.isNotEmpty() || request.lyricsIn.isNotEmpty())
        val outgoingLyrics = request.outTrack.lyricSpans + request.lyricsOut.map { LyricPhraseSpan(it.startMs, it.endMs) }
        val incomingLyrics = request.inTrack.lyricSpans + request.lyricsIn.map { LyricPhraseSpan(it.startMs, it.endMs) }
        val vocalEvidence = isolatedVocals || lyricEvidence
        if (!vocalEvidence) unavailable += AcousticGate.G2_DUAL_VOCAL
        val pre = windows.filter { it.summedLufs.isFinite() &&
            if (native) it.contextFlag == -1.0 else (it.startFrame + it.frameCount) * scale <= 0 }
        val post = windows.filter { it.summedLufs.isFinite() &&
            if (native) it.contextFlag == 1.0 else it.startFrame * scale >= duration }
        fun meanLufs(items: List<AcousticProbeWindow>): Double? {
            val frames = items.sumOf { it.frameCount.toLong() }
            if (frames <= 0) return null
            return 10 * log10((items.sumOf { 10.0.pow(it.summedLufs / 10) * it.frameCount } / frames).coerceAtLeast(1e-12))
        }
        val preBaseline = meanLufs(pre) ?: meanLufs(post) ?: request.outTrack.integratedLufs.toDouble()
        val postBaseline = meanLufs(post) ?: meanLufs(pre) ?: request.inTrack.integratedLufs.toDouble()
        // A short overlap can have a long audible run-on/tempo recovery. Include
        // every actual master window, otherwise a 250ms pivot hides later holes.
        val energyDuration = if (native) maxOf(duration, windows.filter { it.contextFlag == 0.0 }
            .maxOfOrNull { (it.startFrame + it.frameCount) * scale } ?: duration) else duration
        fun baselineAt(time: Double) = preBaseline + (postBaseline - preBaseline) * (time / energyDuration).coerceIn(0.0, 1.0)
        var cutPeak = -120.0
        var vocalRun = 0.0
        var longestVocal = 0.0
        var bassRun = 0.0
        var longestBass = 0.0
        var bassDelta = 0.0
        var maxRoughness = 0.0
        var harmonyRun = 0.0
        var longestHarmony = 0.0
        var previousEnd = Double.NEGATIVE_INFINITY
        var foundBass = false
        var foundHarmonic = false
        for (window in windows) {
            val start = window.startFrame * scale
            val end = (window.startFrame + window.frameCount) * scale
            if (start > previousEnd + scale) {
                vocalRun = 0.0
                bassRun = 0.0
                harmonyRun = 0.0
            }
            previousEnd = end
            if (start < cut && end >= cut - 100) cutPeak = maxOf(cutPeak, db(window.outgoingVocalRms))
            if (native && window.contextFlag != 0.0) continue
            val span = minOf(end, duration) - maxOf(start, 0.0)
            if (span <= 0) continue
            val t = (start + end) / 2
            val lyricClash = lyricEvidence &&
                outgoingLyrics.any { it.contains(plan.outgoingAt(t)) } &&
                incomingLyrics.any { it.contains(plan.incomingAt(t)) } &&
                window.outgoingDryRms > amp(-30.0) && window.incomingDryRms > amp(-30.0)
            val stemClash = isolatedVocals && window.outgoingVocalRms > amp(-22.0) && window.incomingVocalRms > amp(-22.0)
            vocalRun = if (stemClash || lyricClash) vocalRun + span else 0.0
            longestVocal = maxOf(longestVocal, vocalRun)
            val subReference = maxOf(window.outgoingSubBassRms, window.incomingSubBassRms)
            val comparable = minOf(window.outgoingSubBassRms, window.incomingSubBassRms) > amp(-55.0) &&
                abs(db(window.outgoingSubBassRms) - db(window.incomingSubBassRms)) <= 12.0
            if (window.summedSubBassRms != null) foundBass = true
            if (comparable) {
                val delta = window.summedSubBassRms?.let { db(it) - db(subReference) }
                if (delta != null && (delta > 2.5 || delta < -3.5)) {
                    bassRun += span
                    if (abs(delta) > abs(bassDelta)) bassDelta = delta
                } else bassRun = 0.0
                longestBass = maxOf(longestBass, bassRun)
            } else {
                bassRun = 0.0
            }
            val roughness = window.harmonicRoughness ?: if (native) null else acousticRoughness(request, plan, t)
            if (roughness != null) foundHarmonic = true
            val bothPitched = window.outgoingDryRms > amp(-36.0) && window.incomingDryRms > amp(-36.0)
            harmonyRun = if (bothPitched && roughness != null && roughness > .60) harmonyRun + span else 0.0
            if (bothPitched && roughness != null) maxRoughness = maxOf(maxRoughness, roughness)
            longestHarmony = maxOf(longestHarmony, harmonyRun)
        }
        val mix = windows.filter { (!native || it.contextFlag == 0.0) && it.startFrame * scale < energyDuration &&
            (it.startFrame + it.frameCount) * scale > 0.0 }
        var rollingFirst = 0
        val rollingEnergy = mix.mapIndexedNotNull { index, window ->
            val end = minOf((window.startFrame + window.frameCount) * scale, energyDuration)
            val start = maxOf(0.0, end - 400)
            var covered = 0.0
            var power = 0.0
            while (rollingFirst < index && (mix[rollingFirst].startFrame + mix[rollingFirst].frameCount) * scale <= start) rollingFirst++
            for (sampleIndex in rollingFirst..index) {
                val sample = mix[sampleIndex]
                val overlap = (minOf(end, (sample.startFrame + sample.frameCount) * scale) -
                    maxOf(start, sample.startFrame * scale)).coerceAtLeast(0.0)
                covered += overlap
                power += 10.0.pow(sample.summedLufs / 10) * overlap
            }
            if (covered + scale < minOf(400.0, energyDuration)) null else
                ((start + end) / 2) to (10 * log10((power / covered).coerceAtLeast(1e-12)) - baselineAt((start + end) / 2))
        }
        val rollingDeltas = rollingEnergy.map { it.second }
        val dip = (-(rollingDeltas.minOrNull() ?: 0.0)).coerceAtLeast(0.0)
        val spike = (rollingDeltas.maxOrNull() ?: 0.0).coerceAtLeast(0.0)
        // Raw <150 Hz cross-correlation follows syncopated kicks/808s, not the
        // metrical grid. Only analyzed beats/downbeat phase may describe lock.
        val expectedLags = if (move?.beatMatched == true) gridKickLags(request, plan) else emptyList()
        val lag = expectedLags.maxByOrNull { abs(it) }
        val lagSpread = if (expectedLags.size >= 2) expectedLags.max() - expectedLags.min() else 0.0
        // The pre-isolator onset taps measure absence too. Quiet/beatless sources
        // and non-beatmatched bridges have no kick-coincidence obligation.
        val kickApplicable = move?.beatMatched == true
        if (!foundBass) unavailable += AcousticGate.G3_SUB_BASS
        if (rollingDeltas.isEmpty() || native && pre.isEmpty() && post.isEmpty()) unavailable += AcousticGate.G4_ENERGY
        if (kickApplicable && expectedLags.isEmpty()) unavailable += AcousticGate.G5_KICK_LOCK
        if (!foundHarmonic) unavailable += AcousticGate.G6_HARMONY
        if (!native && request.outTrack.lyricSpans.isEmpty() && request.lyricsOut.isEmpty() && request.outTrack.vocalPresence50fps.isEmpty()) {
            unavailable += AcousticGate.G1_PHRASE
        }
        if (mix.isEmpty()) unavailable += AcousticGate.entries
        val cutAt = plan.outgoingAt(cut)
        val phraseEnd = (request.outTrack.lyricSpans.map { it.endMs } + request.lyricsOut.map { it.endMs })
            .any { abs(it - cutAt) <= 40 }
        val breath = request.outTrack.breathPocketsMs.any { it.endMs - it.startMs >= 40 && cutAt in it.startMs..it.endMs } ||
            windows.any { it.startFrame * scale < cut && (it.startFrame + it.frameCount) * scale >= cut &&
                it.frameCount * scale >= 40 && db(it.outgoingVocalRms) <= -35 }
        val peak = mix.filter { it.truePeakDbtp.isFinite() }.maxOfOrNull { it.truePeakDbtp } ?: -120.0
        metrics += mapOf("outVocalNearCutDbfs" to cutPeak, "dualVocalMs" to longestVocal,
            "dualBassViolationMs" to longestBass, "subBassDeltaDb" to bassDelta,
            "energyDipLu" to dip, "energySpikeLu" to spike,
            "energySpikeAtMs" to (rollingEnergy.maxByOrNull { it.second }?.first ?: 0.0), "kickLagSpreadMs" to lagSpread,
            "kickLockApplicable" to if (kickApplicable) 1.0 else 0.0, "kickLagObservations" to expectedLags.size.toDouble(),
            "harmonicRoughness" to maxRoughness, "harmonicClashMs" to longestHarmony,
            "preMixBaselineLufs" to preBaseline, "postMixBaselineLufs" to postBaseline,
            "outSubBassDbfs" to db(mix.maxOfOrNull { it.outgoingSubBassRms } ?: 0.0),
            "inSubBassDbfs" to db(mix.maxOfOrNull { it.incomingSubBassRms } ?: 0.0),
            "truePeakDbtp" to peak)
        if (lag != null) metrics["kickLagMs"] = lag
        val gates = mapOf(
            AcousticGate.G1_PHRASE to (!blocked || phraseEnd || isolatedVocals && (cutPeak <= -20 || breath)),
            AcousticGate.G2_DUAL_VOCAL to (longestVocal <= 400),
            AcousticGate.G3_SUB_BASS to (longestBass <= beatMs),
            AcousticGate.G4_ENERGY to (!nonFinitePcm && dip <= 7.5 && spike <= 4.5 && peak <= -.95),
            AcousticGate.G5_KICK_LOCK to (!kickApplicable || lag != null && abs(lag) <= 15),
            AcousticGate.G6_HARMONY to (longestHarmony <= 2 * beatMs),
        )
        val hardDefects = buildSet {
            if (measured && nonFinitePcm) add(AcousticHardDefect.NON_FINITE_PCM)
            if (AcousticGate.G4_ENERGY !in unavailable && dip > if (measured) 7.5 else 12.0) add(AcousticHardDefect.ENERGY_HOLE)
            if (AcousticGate.G4_ENERGY !in unavailable && spike > if (measured) 4.5 else 8.0) add(AcousticHardDefect.ENERGY_JUMP)
            if (measured && peak > -.95) add(AcousticHardDefect.CLIPPING)
        }
        val verdict = if (hardDefects.isNotEmpty()) AcousticVerdict.FAILED else AcousticVerdict.PASSED
        // Preserve intentional breakdowns/builds up to 5 LU. Broad, bounded gain
        // balancing fixes actual holes/jumps without flattening musical tension.
        val energyCorrection = if (native && !nonFinitePcm && AcousticGate.G4_ENERGY !in unavailable && (dip > 5.0 || spike > 1.5))
             rollingEnergy.map { (time, delta) -> EnergyGainPoint(time.roundToLong().coerceAtLeast(0),
                when {
                    delta > 1.5 -> (1.0 - delta).coerceAtLeast(-6.0)
                    delta < -5.0 -> {
                        val safetyLift = ((-6.0 - delta) * .6).coerceIn(0.0, 3.0)
                        (-3.5 - delta + safetyLift).coerceAtMost(11.0)
                    }
                    else -> 0.0
                }) }.distinctBy { it.mixMs }
             else emptyList()
        val stretch = maxOf(abs((move?.outgoingRate ?: 1.0) - 1), abs((move?.incomingRate ?: 1.0) - 1))
        val phasePenalty = lag?.let { (abs(it) / beatMs).coerceAtMost(.5) } ?: 0.0
        val smoothness = (1 - stretch / .18 - phasePenalty).coerceIn(0.0, 1.0)
        val harmony = if (foundHarmonic) (1 - maxRoughness).coerceIn(0.0, 1.0) else .5
        val phrase = if (AcousticGate.G1_PHRASE in unavailable) .5 else if (gates[AcousticGate.G1_PHRASE] == true) 1.0 else .35
        val vocals = if (!vocalEvidence) .5 else (1 - longestVocal / 4_000).coerceIn(0.0, 1.0)
        val loudness = if (AcousticGate.G4_ENERGY in unavailable) .5 else
            (1 - maxOf(0.0, dip - 5.0) / 7.5 - spike / 9).coerceIn(0.0, 1.0)
        val technique = move?.technique?.signatureMove
        val diversity = if (technique in recentSignatures(request)) .1 else 1.0
        val excitement = if (ForbiddenFxGuard.transitionRefusal(plan.recipeId, move?.technique) != null) 0.0
        else if (move?.beatMatched == true || move?.nativeDrop == true) 1.0 else .6
        val quality = (.18 * smoothness + .17 * harmony + .17 * phrase + .16 * vocals + .18 * loudness + .08 * diversity + .06 * excitement)
            .takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.0
        val trim = (request.outTrack.loudSectionP90Lufs - request.inTrack.loudSectionP90Lufs)
            .takeIf { it.isFinite() }?.coerceIn(-9f, 9f)
        return AcousticVerificationReport(gates, metrics.filterValues { it.isFinite() }, probe.source, unavailable,
            verdict = verdict, energyCorrection = energyCorrection,
            qualityScore = if (hardDefects.isNotEmpty()) 0.0 else if (gates[AcousticGate.G4_ENERGY] == false) minOf(quality, .5) else quality,
            hardDefects = hardDefects, recommendedDeckBAutoTrimDb = trim)
    }

    fun verifyWithRepair(
        request: PlannerRequest,
        plan: TransitionPlanV1,
        provider: AcousticProbeProvider = request.acousticProbeProvider ?: EnvelopeAcousticProbeProvider,
    ): TransitionPlanV1 {
        // One native render of the chosen musical candidate. Warnings cannot
        // trigger repeated render/search loops or silently change its signature.
        val report = verify(request, plan, provider)
        val move = plan.choreography ?: return plan.copy(acousticVerification = report)
        if (report.source != AcousticProbeSource.NATIVE_PCM || report.verdict == AcousticVerdict.NO_PROBE)
            return plan.copy(acousticVerification = report)
        val trim = report.recommendedDeckBAutoTrimDb ?: move.deckBAutoTrimDb
        val gains = report.energyCorrection.ifEmpty { move.energyGain }
        val tuned = move.copy(deckBAutoTrimDb = trim, energyGain = gains)
        val changed = tuned != move
        return plan.copy(choreography = tuned, acousticVerification = report.copy(
            repairsApplied = if (changed) listOf("Native loudness calibration: p90 deck trim, gentle ENERGY_GAIN, -1 dBTP rack ceiling") else emptyList(),
            repairPasses = 1,
            // Hard defects remain visible until measured again. Applying a gain
            // recommendation is not evidence that clipped/corrupt PCM is safe.
            verdict = if (changed && report.passed) AcousticVerdict.REPAIRED else report.verdict))
    }

    private fun gridKickLags(request: PlannerRequest, plan: TransitionPlanV1): List<Double> {
        val move = plan.choreography ?: return emptyList()
        val incomingBeat = 60_000.0 / (request.inTrack.bpm * move.incomingRate)
        if (!incomingBeat.isFinite() || incomingBeat <= 0) return emptyList()
        val outgoingBeat = 60_000.0 / (request.outTrack.bpm * move.outgoingRate)
        val coincidence = when (move.technique) {
            DjTechnique.POLYRHYTHMIC_ECHO_LOCK -> maxOf(incomingBeat, outgoingBeat) * 2
            DjTechnique.HALF_DOUBLE_TIME_LOCK -> maxOf(incomingBeat, outgoingBeat)
            else -> incomingBeat
        }
        if (!coincidence.isFinite() || coincidence <= 0.0) return emptyList()
        val out = request.outTrack.beatsMs
        val inn = request.inTrack.beatsMs
        if (out.isEmpty() || inn.isEmpty()) return emptyList()
        val bridgeAnchor = if (move.harmonicWash) (plan.swapDownbeatMs - plan.frozenExitMs).toDouble() else
            maxOf(plan.approachMs, (move.incomingLoopReleaseMixSec ?: plan.recipeParams["incomingHoldSec"] ?: 0.0) * 1000)
        fun nearest(beats: List<Long>, time: Long): Long {
            val index = beats.binarySearch(time)
            if (index >= 0) return beats[index]
            val next = -index - 1
            return listOfNotNull(beats.getOrNull(next - 1), beats.getOrNull(next)).minBy { abs(it - time) }
        }
        return generateSequence(bridgeAnchor) { it + coincidence }.takeWhile { it <= plan.overlapDurationMs }.map { time ->
            val a = plan.outgoingRhythmAt(time)
            val b = plan.incomingAt(time)
            (nearest(inn, b) - b) / move.incomingRate - (nearest(out, a) - a) / move.outgoingRate
        }.toList()
    }

    private fun Double?.orDefault(fallback: Double): Double = this ?: fallback
}
