package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.analysis.PerBeatFeatures
import com.music.bitchord.djmix.core.analysis.VocalPhraseTracker
import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.EnergyGainPoint
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToLong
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
            if (packed.size % NATIVE_STRIDE != 0 || packed.indices.any { index ->
                    val value = packed[index]
                    !value.isFinite() && (index % NATIVE_STRIDE != 11 || !value.isNaN())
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
                    kickLagMs = packed[start + 11].takeIf { it.isFinite() }, harmonicRoughness = packed[start + 12],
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
        else -> {
            val progress = ms / approach
            val integral = if (choreography?.tempoGlide != null) progress * progress / 2
                else progress.pow(3) * (1.0 - .5 * progress)
            ms + (rate - 1) * approach * integral
        }
    }
    return frozenExitMs + advance.roundToLong()
}

internal fun TransitionPlanV1.incomingAt(ms: Double): Long {
    val hold = recipeParams["incomingHoldSec"]?.times(1000) ?: approachMs
    return frozenEntryMs + ((ms - hold).coerceAtLeast(0.0) * (choreography?.incomingRate ?: 1.0)).roundToLong()
}

internal fun acousticRoughness(request: PlannerRequest, plan: TransitionPlanV1, ms: Double): Double? {
    val out = request.outTrack.perBeatChroma.getOrNull(request.outTrack.beatIndexAt(plan.outgoingAt(ms))) ?: return null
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
        val windows = (-1_000L until duration + 1_000L step 100).map { start ->
            val t = start + 50.0
            val progress = ((t - plan.approachMs) / (duration - plan.approachMs).coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
            val outGain = cos(progress * PI / 2)
            val inGain = sin(progress * PI / 2)
            val aAt = plan.outgoingAt(t)
            val bAt = plan.incomingAt(t)
            val dryA = amp(aLevel) * outGain
            val dryB = amp(bLevel) * inGain
            val keptVocal = move?.vocalFinishOffsetMs?.let { (1.0 - (t - it) / 450.0).coerceIn(0.0, 1.0) }
            val aVocal = vocal(request.outTrack, aAt) * when {
                move?.outgoingVocalMuteMs?.let { t >= it } == true -> 0.0
                keptVocal != null -> maxOf(outGain, keptVocal)
                else -> outGain
            }
            val bVocal = if (t < (move?.incomingVocalDelayMs ?: 0)) 0.0 else vocal(request.inTrack, bAt) * inGain
            val aBassGain = if (move?.bassSwap == true && t >= swap) .025 else 1.0
            val bBassGain = if (move?.bassSwap == true && t < swap) .025 else 1.0
            val wash = move?.harmonicWash == true && t >= plan.approachMs
            val aBass = amp(request.outTrack.bassAt(aAt) ?: -120.0) * outGain * aBassGain * if (wash) .08 else 1.0
            val bBass = amp(request.inTrack.bassAt(bAt) ?: -120.0) * inGain * bBassGain
            val energy = db(sqrt(dryA * dryA + dryB * dryB)) +
                (move?.energyCompensationDb ?: 0.0) * sin(progress * PI)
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
    const val MAX_REPAIR_PASSES = 3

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
        val move = plan.choreography
        val cut = move?.outgoingVocalMuteMs?.toDouble() ?: move?.vocalFinishOffsetMs?.toDouble() ?: duration
        val blocked = request.outgoingPhraseAt(plan.outgoingAt(cut)).exitBlocked
        val beatMs = 60_000.0 / request.inTrack.bpm.takeIf { it > 1 }.orDefault(120.0)
        val scale = 1_000.0 / probe.sampleRateHz
        val unavailable = mutableSetOf<AcousticGate>()
        val metrics = mutableMapOf<String, Double>()
        val windows = probe.windows.filter { it.frameCount > 0 }.sortedBy { it.startFrame }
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
        val lags = mutableListOf<Double>()
        var foundBass = false
        var foundHarmonic = false
        var coverage = 0.0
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
            coverage += span
            val t = (start + end) / 2
            vocalRun = if (window.outgoingVocalRms > amp(-22.0) && window.incomingVocalRms > amp(-22.0)) vocalRun + span else 0.0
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
            window.kickLagMs?.takeIf { it.isFinite() }?.let(lags::add)
            val roughness = window.harmonicRoughness ?: if (native) null else acousticRoughness(request, plan, t)
            if (roughness != null) foundHarmonic = true
            val bothPitched = window.outgoingDryRms > amp(-36.0) && window.incomingDryRms > amp(-36.0)
            harmonyRun = if (bothPitched && roughness != null && roughness > .60) harmonyRun + span else 0.0
            if (bothPitched && roughness != null) maxRoughness = maxOf(maxRoughness, roughness)
            longestHarmony = maxOf(longestHarmony, harmonyRun)
        }
        val mix = windows.filter { (!native || it.contextFlag == 0.0) && it.startFrame * scale < energyDuration }
        val rollingEnergy = mix.mapNotNull { window ->
            val end = minOf((window.startFrame + window.frameCount) * scale, energyDuration)
            val start = maxOf(0.0, end - 400)
            var covered = 0.0
            var power = 0.0
            for (sample in mix) {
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
        val expectedLags = if (!native && lags.isEmpty() && move?.beatMatched == true) gridKickLags(request, plan) else lags
        val lag = expectedLags.maxByOrNull { abs(it) }
        val lagSpread = if (expectedLags.size >= 2) expectedLags.max() - expectedLags.min() else 0.0
        // The pre-isolator onset taps measure absence too. Quiet/beatless sources
        // and non-beatmatched bridges have no kick-coincidence obligation.
        val activeKicks = mix.maxOfOrNull { it.outgoingKickOnsetPeak }?.let { it >= .001 } == true &&
            mix.maxOfOrNull { it.incomingKickOnsetPeak }?.let { it >= .001 } == true
        val kickApplicable = move?.beatMatched == true && (!native || activeKicks)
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
        val peak = mix.maxOfOrNull { it.truePeakDbtp } ?: -120.0
        val nativeComplete = !native || ((pre.isNotEmpty() || post.isNotEmpty()) && rollingDeltas.isNotEmpty() &&
            mix.all { it.summedSubBassRms?.isFinite() == true && it.harmonicRoughness?.isFinite() == true })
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
            AcousticGate.G1_PHRASE to (cutPeak <= -20 || if (native) breath || phraseEnd else !blocked),
            AcousticGate.G2_DUAL_VOCAL to (longestVocal <= 400),
            AcousticGate.G3_SUB_BASS to (longestBass <= beatMs),
            AcousticGate.G4_ENERGY to (AcousticGate.G4_ENERGY !in unavailable && dip <= 3.0 && spike <= 2.5 && peak <= -.95),
            AcousticGate.G5_KICK_LOCK to (!kickApplicable || lag != null && abs(lag) <= 15),
            AcousticGate.G6_HARMONY to (longestHarmony <= 2 * beatMs),
        )
        val verdict = when {
            !nativeComplete || native && unavailable.isNotEmpty() || coverage + scale < duration -> AcousticVerdict.NO_PROBE
            gates.values.all { it } -> AcousticVerdict.PASSED
            else -> AcousticVerdict.FAILED
        }
        val energyCorrection = if (native && AcousticGate.G4_ENERGY !in unavailable && (dip > 1.3 || spike > 1.2))
            rollingEnergy.map { (time, delta) -> EnergyGainPoint(time.roundToLong().coerceAtLeast(0),
                when { delta > 1.2 -> .5 - delta; delta < -1.3 -> -.5 - delta; else -> 0.0 }) }.distinctBy { it.mixMs }
            else emptyList()
        return AcousticVerificationReport(gates, metrics, probe.source, unavailable, verdict = verdict, energyCorrection = energyCorrection)
    }

    fun verifyWithRepair(
        request: PlannerRequest,
        plan: TransitionPlanV1,
        provider: AcousticProbeProvider = request.acousticProbeProvider ?: EnvelopeAcousticProbeProvider,
    ): TransitionPlanV1 {
        var candidate = plan
        val repairs = mutableListOf<String>()
        val attempted = mutableSetOf(plan.choreography?.technique)
        // Each candidate gets at most three surgical passes. Festival's bounded
        // second/third candidates are sideways alternatives, never passive fades.
        repeat(3) { index ->
            var report = verify(request, candidate, provider)
            var passes = 0
            while ((report.verdict == AcousticVerdict.FAILED || report.passed && report.energyCorrection.isNotEmpty()) && passes < MAX_REPAIR_PASSES) {
                val fixed = ArchetypeChoreographer.repair(request, candidate, report, repairs) ?: break
                if (fixed == candidate) break
                candidate = fixed
                passes++
                report = verify(request, candidate, provider)
            }
            val result = candidate.copy(acousticVerification = report.copy(repairsApplied = repairs.toList(), repairPasses = passes,
                verdict = if (repairs.isNotEmpty() && report.passed) AcousticVerdict.REPAIRED else report.verdict))
            if (report.passed || request.djLevel != DjLevel.FESTIVAL || index == 2 ||
                report.verdict != AcousticVerdict.FAILED ||
                (report.gates[AcousticGate.G5_KICK_LOCK] != false && report.gates[AcousticGate.G6_HARMONY] != false)) return result
            attempted += candidate.choreography?.technique
            val sideways = if (index == 0) listOf(DjTechnique.STAGGERED_STEM_SHUFFLE, DjTechnique.DROP_SWAP)
                else listOf(DjTechnique.LOOP_ROLL_DROP_SLAM, DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE)
            val next = sideways
                .filter { it !in attempted }.firstNotNullOfOrNull { technique ->
                    ClubEnginePlanner.pivot(request, candidate, technique)?.takeIf { it.recipeId !in request.excludedRecipeIds }
                } ?: return result
            attempted += next.choreography?.technique
            repairs += "Festival sideways candidate ${index + 2}: ${next.choreography?.technique}"
            candidate = next
        }
        error("bounded native candidate search exhausted")
    }

    private fun gridKickLags(request: PlannerRequest, plan: TransitionPlanV1): List<Double> {
        val move = plan.choreography ?: return emptyList()
        val incomingBeat = 60_000.0 / request.inTrack.bpm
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
        val bridgeAnchor = if (move.harmonicWash) (plan.swapDownbeatMs - plan.frozenExitMs).toDouble() else plan.approachMs
        fun nearest(beats: List<Long>, time: Long): Long {
            val index = beats.binarySearch(time)
            if (index >= 0) return beats[index]
            val next = -index - 1
            return listOfNotNull(beats.getOrNull(next - 1), beats.getOrNull(next)).minBy { abs(it - time) }
        }
        return generateSequence(bridgeAnchor) { it + coincidence }.takeWhile { it <= plan.overlapDurationMs }.map { time ->
            val a = plan.outgoingAt(time)
            val b = plan.incomingAt(time)
            (nearest(inn, b) - b) - (nearest(out, a) - a) / move.outgoingRate
        }.toList()
    }

    private fun Double?.orDefault(fallback: Double): Double = this ?: fallback
}
