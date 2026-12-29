package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.analysis.PerBeatFeatures
import com.music.bitchord.djmix.core.analysis.VocalPhraseTracker
import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticHardDefect
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnergyGainPoint
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.RenderGeometryV1
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TempoGlideCurve
import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import com.music.bitchord.djmix.core.recipes.ChoreoGuard
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import com.music.bitchord.djmix.core.recipes.RecipeInterpreter
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/** Tri-state signal evidence: unknown is never silently treated as quiet or neutral. */
enum class SignalEvidenceState { OBSERVED_ACTIVE, OBSERVED_QUIET, UNKNOWN }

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
    val finalGeometry: RenderGeometryV1? = null,
)

fun interface AcousticProbeProvider {
    fun probe(request: PlannerRequest, plan: TransitionPlanV1): AcousticProbe?
}

internal fun TrackAnalysisV3.beatIndexAt(ms: Long): Int {
    val exact = beatsMs.binarySearch(ms)
    return if (exact >= 0) exact else -exact - 2
}

/**
 * Sub-bass level (dB) of the beat at [ms]. More than a beat past the detected one that level is stale: percussion has
 * stopped (a recorded fade-out tail, a beatless break), so it is attenuated by however far the short-term loudness has
 * fallen since that beat and never claims more than [BASS_TAIL_ABOVE_LUFS_DB] over the current loudness. With no loudness
 * curve to say how the stretch evolved, the level beyond two beats is unknown, not a copy of the last beat heard.
 */
internal fun TrackAnalysisV3.bassAt(ms: Long): Double? {
    val idx = beatIndexAt(ms)
    val heard = perBeatSubBassRmsDb.getOrNull(idx)?.toDouble()?.takeIf { it.isFinite() } ?: return null
    val since = ms - (beatsMs.getOrNull(idx) ?: return heard)
    val beatMs = TrackSignalOps.beatDurationMs(this).coerceAtLeast(250L)
    // A beat and a half: half-beat jitter between detections is not a hole.
    if (since <= beatMs * 3 / 2) return heard
    val now = shortTermLufsAt(ms)?.takeIf { it.isFinite() }
    val then = shortTermLufsAt(beatsMs[idx])?.takeIf { it.isFinite() }
    if (now == null || then == null) return if (since > 2 * beatMs) null else heard
    return minOf(heard + minOf(0.0, now - then), now + BASS_TAIL_ABOVE_LUFS_DB)
}

/** Top of the telephone voice band: below it a low-passed voice is muffled. */
private const val VOICE_BAND_TOP_HZ = 3_400f

/** A high-pass from here up leaves no body of a voice: the clash double drop starts A at 1.7 kHz. */
private const val TOP_ONLY_HZ = 1_650f
private const val BASS_TAIL_ABOVE_LUFS_DB = 6.0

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

/** The separated outgoing voice takes this long to fade once its line is over. */
internal const val VOCAL_RELEASE_MS = 450L

/**
 * Where the outgoing voice should stop when it hands over at [ms], in source time. Words are timed one by one, so the
 * end of a word is not the end of a line: the voice sings its line to the end when that comes by [latestMs]. When it
 * does not, the voice leaves with the line before, faded out before this one starts, unless this one was already
 * being sung at [earliestMs]. Lyrics timed only by the line guess where a line ends; there the phrase evidence decides the end.
 */
internal fun PlannerRequest.outgoingVocalFinishAt(ms: Long, earliestMs: Long, latestMs: Long): Long? {
    val phrase = outgoingPhraseAt(ms).phraseFinishMs ?: return null
    val line = lyricsOut.lastOrNull { ms >= it.startMs && ms < it.endMs } ?: return phrase
    val wordTimed = outTrack.lyricSpans.any { it.startMs >= line.startMs && it.endMs < line.endMs }
    val end = if (wordTimed) line.endMs else phrase
    if (end <= latestMs) return end
    val quiet = line.startMs - VOCAL_RELEASE_MS
    if (quiet < earliestMs) return phrase
    if (!wordTimed) return quiet
    val before = lyricsOut.filter { it.endMs <= line.startMs }.maxOfOrNull { it.endMs } ?: earliestMs
    return before.coerceIn(earliestMs, quiet)
}

internal val TransitionPlanV1.approachMs: Double get() = (choreography?.approachSeconds ?: 0.0) * 1_000

internal fun TransitionPlanV1.outgoingAt(ms: Double): Long {
    BlendTempoClock.from(this)?.let { return frozenExitMs + (it.advance(DeckTarget.OUT, ms / 1000) * 1000).roundToLong() }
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
    val nudge = move?.incomingSourceNudgeMs ?: 0.0
    val nudgeRamp = maxOf(20.0, abs(nudge) * 10 / rate)
    val correction = nudge * ((ms - hold) / nudgeRamp).coerceIn(0.0, 1.0)
    BlendTempoClock.from(this)?.let {
        return frozenEntryMs + (it.advance(DeckTarget.IN, ms / 1000) * 1000 - correction).roundToLong()
    }
    return frozenEntryMs + ((elapsed - hold).coerceAtLeast(0.0) * rate + settling - correction).roundToLong()
}

internal fun TransitionPlanV1.outgoingRhythmAt(ms: Double): Long {
    val source = outgoingAt(ms)
    val move = choreography ?: return source
    val start = move.outgoingLoopStartSec?.times(1000)?.roundToLong() ?: return source
    val length = (move.outgoingLoopEndSec?.times(1000)?.roundToLong() ?: return source) - start
    val until = move.outgoingLoopReleaseMixSec?.times(1000) ?: return source
    // Scheduled riser-chop repeats: each segment restarts at the loop attack; past the last
    // scheduled segment the source continues naturally through the open final beat.
    val lensMs = move.loopRepeatLensSec?.map { it * 1000.0 }
    if (!lensMs.isNullOrEmpty() && length > 0 && source >= start) {
        return scheduledSourcePosition(start.toDouble(), lensMs, source.toDouble()).roundToLong()
    }
    return when {
        source < start || length <= 0 -> source
        ms < until -> start + (source - start) % length
        else -> start + length + (source - outgoingAt(until))
    }
}

/** Maps an absolute (virtual) source position through scheduled riser-chop repeats. */
internal fun scheduledSourcePosition(startMs: Double, lensMs: List<Double>, sourceMs: Double): Double {
    var elapsed = sourceMs - startMs
    if (elapsed < 0.0) return sourceMs
    var lastLenMs = 0.0
    for (lenMs in lensMs) {
        if (elapsed < lenMs) return startMs + elapsed
        elapsed -= lenMs
        lastLenMs = lenMs
    }
    // Past the last repeat the source continues from the end of that repeat (the open
    // final beat), matching native Deck::sampleAt's last-segment walk.
    return startMs + lastLenMs + elapsed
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

internal fun bassClashAt(request: PlannerRequest, plan: TransitionPlanV1, ms: Double): Double? {
    val out = request.outTrack.perBeatBassChroma.getOrNull(request.outTrack.beatIndexAt(plan.outgoingRhythmAt(ms))) ?: return null
    val inn = request.inTrack.perBeatBassChroma.getOrNull(request.inTrack.beatIndexAt(plan.incomingAt(ms))) ?: return null
    if (out.size != 12 || inn.size != 12 || out.none { it > 0f } || inn.none { it > 0f }) return null
    val pitchOut = plan.outgoingPitchSemitones
    val pitchIn = plan.incomingPitchSemitones
    return PerBeatFeatures.computeBassClash(
        FloatArray(12) { out[(it - pitchOut + 12) % 12] },
        FloatArray(12) { inn[(it - pitchIn + 12) % 12] },
    ).toDouble()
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
        // Evaluate actual compiled fader, LR4 isolator, and filter lanes instead of boolean guesses.
        val curves = move?.takeIf { plan.recipeParams["clubEngine"] == 1.0 }
            ?.let { ClubEngineCurves(plan, it, hasFullGrooveStems(request, plan)) }
        val lanes = curves?.compiledLanes()
        val windows = (-1_000L until duration + 1_000L step 100).map { start ->
            val t = start + 50.0
            val tSec = t / 1000.0
            val progress = ((t - plan.approachMs) / (duration - plan.approachMs).coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
            val outGain = lanes?.outDryGain(tSec) ?: cos(progress * PI / 2)
            val teaserStart = move?.incomingLoopStartMixSec?.times(1000)
            val teaserRelease = move?.incomingLoopReleaseMixSec?.times(1000)
            val teaserActive = teaserStart != null && teaserRelease != null && t >= teaserStart && t < teaserRelease
            val hold = (plan.recipeParams["incomingHoldSec"] ?: 0.0) * 1000
            val inGain = lanes?.inDryGain(tSec) ?: (sin(progress * PI / 2) * when {
                teaserActive -> .45
                t < hold -> 0.0
                else -> 1.0
            })
            val aAt = plan.outgoingRhythmAt(t)
            val bAt = plan.incomingAt(t)
            // One sliding crossover splits a long sweep's spectrum, so its two decks share the power of one song.
            val craft = move?.craft
            val below = lanes?.takeIf { move?.longSweep == true && craft == null }?.outFilter
                ?.let { powerShareBelow(ChoreoGuard.evaluateLaneAt(it, tSec)) }
            val dryA = if (craft != null) {
                val share = spectralShare(lanes?.outFilter, tSec)
                val bands = lanes?.outBandPower(tSec) ?: 1.0
                amp(request.outTrack.shortTermLufsAt(aAt) ?: aLevel) * outGain * sqrt(share * bands)
            } else amp(request.outTrack.shortTermLufsAt(aAt) ?: aLevel) * outGain * sqrt(below ?: 1.0)
            val dryB = if (craft != null) {
                val share = spectralShare(lanes?.inFilter, tSec)
                val bands = lanes?.inBandPower(tSec) ?: 1.0
                amp(request.inTrack.shortTermLufsAt(bAt) ?: bLevel) * inGain * sqrt(share * bands)
            } else amp(request.inTrack.shortTermLufsAt(bAt) ?: bLevel) * inGain *
                sqrt(if (below == null || t >= swap) 1.0 else 1 - below)
            val keptVocal = move?.vocalFinishOffsetMs?.let { (1.0 - (t - it) / 450.0).coerceIn(0.0, 1.0) }
            val outVocalBand = lanes?.outHighMidGain(tSec) ?: 1.0
            val inVocalBand = lanes?.inHighMidGain(tSec) ?: 1.0
            val aVocal = vocal(request.outTrack, aAt) * when {
                move?.outgoingVocalMuteMs?.let { t >= it } == true -> 0.0
                keptVocal != null && curves?.voicesApart == true && t >= (move?.vocalFinishOffsetMs ?: 0) -> keptVocal
                keptVocal != null -> maxOf(outGain * outVocalBand, keptVocal)
                else -> outGain * outVocalBand
            }
            val bVocal = if (teaserActive || t < (move?.incomingVocalDelayMs ?: 0)) 0.0
                else vocal(request.inTrack, bAt) * inGain * inVocalBand
            val aBassGain = lanes?.outBassGain(tSec) ?: if (move?.bassSwap == true && t >= swap) .025 else 1.0
            val bBassGain = lanes?.inBassGain(tSec) ?: if (move?.bassSwap == true && t < swap) .025 else 1.0
            val wash = move?.harmonicWash == true && t >= plan.approachMs
            // Only apply coarse wash attenuation when native filter isn't represented as an EnvelopeLane (e.g. SPLIT_MID_SWEEP).
            val washAtten = if (wash && lanes?.outFilter == null) .08 else 1.0
            val aBass = amp(request.outTrack.bassAt(aAt) ?: -120.0) * outGain * aBassGain * washAtten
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

    /** Rough share of a song's loudness below [hz]: equal power per octave from 40 Hz to 16 kHz. */
    private fun powerShareBelow(hz: Float): Double =
        (ln(hz.coerceAtLeast(40f) / 40.0) / ln(16_000.0 / 40.0)).coerceIn(0.0, 1.0)

    /** Power a deck keeps through a craft low-pass or high-pass lane. */
    private fun spectralShare(lane: EnvelopeLane?, tSec: Double): Double {
        if (lane == null) return 1.0
        val hz = ChoreoGuard.evaluateLaneAt(lane, tSec)
        val below = powerShareBelow(hz)
        return when (lane.kind) {
            EnvelopeKind.LOW_PASS_HZ -> below
            EnvelopeKind.HIGH_PASS_HZ -> 1.0 - below
            else -> 1.0
        }
    }

    private fun vocal(track: TrackAnalysisV3, ms: Long): Double =
        if (ms !in 0 until track.durationMs) 0.0
        else maxOf(TrackSignalOps.vocalAtMs(track, ms)?.toDouble() ?: 0.0,
            if (track.lyricSpans.any { it.contains(ms) }) .8 else 0.0) * .25
}

private fun amp(db: Double): Double = 10.0.pow(db / 20.0)
private fun db(amp: Double): Double = 20 * log10(amp.coerceAtLeast(1e-6))
internal fun hasFullGrooveStems(request: PlannerRequest, plan: TransitionPlanV1): Boolean =
    !request.preferNoStemVariant && DeckTarget.entries.all { deck ->
        StemKind.entries.all { kind -> plan.requiredStems.any { it.deck == deck && it.stem == kind } }
    }

object AcousticMixVerifier {
    /** One calibration for every mix; the rest only for a mix whose loudness is still outside the limits. */
    const val MAX_REPAIR_PASSES = 3
    private const val MAX_ENERGY_BOOST_DB = 6.0
    private const val MAX_ENERGY_CUT_DB = -9.0
    private const val MAX_LOCAL_RISE_LU = 4.5
    private const val MAX_LOCAL_FALL_LU = -7.5
    private const val STEP_REPAIR_FLOOR_LU = -3.0
    /** Bounded harmony-cost weight for an audible bass-register clash; ranking only, never a gate. */
    private const val BASS_CLASH_COST = 0.20
    private val ENERGY_DEFECTS = setOf(AcousticHardDefect.ENERGY_HOLE, AcousticHardDefect.ENERGY_JUMP)

    /** Below the -70 LUFS gate of BS.1770 everything is silence: residue over a digital pause is not a jump. */
    private fun audiblePower(lufs: Double) = 10.0.pow(maxOf(lufs, -70.0) / 10)

    /** How far outside the loudness limits a measured mix is, in LU. 0 when it is inside all of them. */
    private fun energyExcess(report: AcousticVerificationReport): Double {
        fun m(key: String) = report.metrics[key] ?: 0.0
        return maxOf(0.0, maxOf(m("energyDipLu") - 7.5, m("energySpikeLu") - 4.5),
            maxOf(m("localExcessRiseLu") - MAX_LOCAL_RISE_LU, MAX_LOCAL_FALL_LU - m("localExcessFallLu")))
    }

    internal fun recentSignatures(request: PlannerRequest, window: Int = 3): Set<DjTechnique> {
        // Everyday blends do not spend a trick cooldown slot at any energy.
        if (window <= 0) return emptySet()
        val everyday = { move: DjTechnique -> move == DjTechnique.PHRASE_BLEND }
        val recent = request.recentTechniques.map { it.signatureMove }.filterNot(everyday)
            .takeLast(window).ifEmpty {
            request.recentRecipeIds.asReversed().asSequence().flatMap { rawId ->
                val id = rawId.trim().uppercase()
                if (id == DjTechnique.PHRASE_BLEND.trueDjRecipeId) emptyList() else
                    DjTechnique.entries.filter { it.name == id || it.festivalRecipeId == id || it.trueDjRecipeId == id }
            }.map { it.signatureMove }.filterNot(everyday).distinct().take(window).toList()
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
            val branch = when {
                probe == null -> "provider_returned_null"
                probe.sampleRateHz <= 0 -> "invalid_sample_rate"
                else -> "empty_window_set"
            }
            return AcousticVerificationReport(AcousticGate.entries.associateWith { false }, emptyMap(),
                probe?.source ?: AcousticProbeSource.CUSTOM, AcousticGate.entries.toSet(), verdict = AcousticVerdict.NO_PROBE,
                probeNote = "no_probe:$branch")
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
        val nonFinitePcm = windows.filter { !native || it.contextFlag == 0.0 }.any { w -> listOf(w.outgoingDryRms, w.incomingDryRms,
            w.outgoingVocalRms, w.incomingVocalRms, w.outgoingSubBassRms, w.incomingSubBassRms,
            w.summedLufs, w.truePeakDbtp).any { !it.isFinite() } }
        val outVocalStemmed = !request.preferNoStemVariant &&
            plan.requiredStems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.VOCALS }
        val inVocalStemmed = !request.preferNoStemVariant &&
            plan.requiredStems.any { it.deck == DeckTarget.IN && it.stem == StemKind.VOCALS }
        val isolatedVocals = outVocalStemmed && inVocalStemmed
        val lyricEvidence = (request.outTrack.lyricSpans.isNotEmpty() || request.lyricsOut.isNotEmpty()) &&
            (request.inTrack.lyricSpans.isNotEmpty() || request.lyricsIn.isNotEmpty())
        val outgoingLyrics = request.outTrack.sungSpans(request.lyricsOut)
        val incomingLyrics = request.inTrack.sungSpans(request.lyricsIn)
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
        val referencesA = windows.filter { it.contextFlag == 2.0 && it.summedLufs.isFinite() }.associateBy { it.startFrame }
        val referencesB = windows.filter { it.contextFlag == 3.0 && it.summedLufs.isFinite() }.associateBy { it.startFrame }
        val curves = move?.takeIf { plan.recipeParams["clubEngine"] == 1.0 }
            ?.let { ClubEngineCurves(plan, it, hasFullGrooveStems(request, plan)) }
        val lanes = curves?.compiledLanes()
        val bassSwapAt = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
        val outFader = curves?.fader(DeckTarget.OUT)
        val inFader = curves?.fader(DeckTarget.IN)
        // Before a true double drop B is only a filtered tease: its lyrics are no second singer until the
        // filter passes the whole voice band. The last bar before the drop and all after it count in full.
        val teaseFilter = curves?.takeIf { plan.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM] == 1.0 }
            ?.filterLane(DeckTarget.IN)
        fun voiceFiltered(tMs: Double): Boolean {
            val lane = teaseFilter ?: return false
            val hz = ChoreoGuard.evaluateLaneAt(lane, tMs / 1000)
            return if (lane.kind == EnvelopeKind.LOW_PASS_HZ) hz < VOICE_BAND_TOP_HZ else hz > VOICE_BAND_TOP_HZ
        }
        // After a clashing-keys drop A keeps only its top end: consonants and air, not a second singer. The owner
        // heard 17 s of both songs singing in this shape (27 Dec) and liked it.
        val topOnlyFilter = curves?.takeIf { plan.recipeParams[ForbiddenFxGuard.DOUBLE_DROP_CLASH_PARAM] == 1.0 }
            ?.filterLane(DeckTarget.OUT)
        fun topOnly(tMs: Double): Boolean = topOnlyFilter != null &&
            ChoreoGuard.evaluateLaneAt(topOnlyFilter, tMs / 1000) >= TOP_ONLY_HZ
        fun alignedBaseline(window: AcousticProbeWindow): Double? {
            val t = (window.startFrame + window.frameCount / 2.0) * scale
            val progress = ((t - plan.approachMs) / (duration - plan.approachMs).coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
            val a = outFader?.let { ChoreoGuard.evaluateLaneAt(it, t / 1000).toDouble() } ?: cos(progress * PI / 2)
            val b = inFader?.let { ChoreoGuard.evaluateLaneAt(it, t / 1000).toDouble() } ?: sin(progress * PI / 2)
            val ra = referencesA[window.startFrame]?.takeIf { it.frameCount == window.frameCount }
            val rb = referencesB[window.startFrame]?.takeIf { it.frameCount == window.frameCount }
            if (a * a + b * b < .0001) return (if (t < duration) ra else rb)?.summedLufs
            if (a > .01 && ra == null || b > .01 && rb == null) return null
            val recovery = move?.trimRecoverySeconds(plan.recipeParams["incomingBeatSec"] ?: beatMs / 1000)?.times(1000) ?: 0.0
            val phase = if (recovery > 0) ((t - duration) / recovery).coerceIn(0.0, 1.0) else 1.0
            val trim = (move?.deckBAutoTrimDb ?: 0f) * (1 - phase * phase * (3 - 2 * phase))
            val powerA = ra?.let { 10.0.pow(it.summedLufs / 10) } ?: 0.0
            val powerB = rb?.let { 10.0.pow((it.summedLufs + trim) / 10) } ?: 0.0
            return 10 * log10(((powerA * a * a + powerB * b * b) / (a * a + b * b)).coerceAtLeast(1e-12))
        }
        // A short overlap can have a long audible run-on/tempo recovery. Include
        // every actual master window, otherwise a 250ms pivot hides later holes.
        val energyDuration = if (native) maxOf(duration, windows.filter { it.contextFlag == 0.0 }
            .maxOfOrNull { (it.startFrame + it.frameCount) * scale } ?: duration) else duration
        fun baselineAt(time: Double) = preBaseline + (postBaseline - preBaseline) * (time / energyDuration).coerceIn(0.0, 1.0)
        var cutPeak = -120.0
        var vocalRun = 0.0
        var dualVoiceMs = 0.0
        var dualLowMs = 0.0
        var longestVocal = 0.0
        var bassRun = 0.0
        var longestBass = 0.0
        var bassDelta = 0.0
        var maxRoughness = 0.0
        var maxBassClash = 0.0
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
            val outVocalActive = if (outVocalStemmed) window.outgoingVocalRms > amp(-22.0)
                else outgoingLyrics.any { it.contains(plan.outgoingRhythmAt(t)) } && window.outgoingDryRms > amp(-30.0) &&
                    !topOnly(t)
            val inVocalActive = if (inVocalStemmed) window.incomingVocalRms > amp(-22.0)
                else incomingLyrics.any { it.contains(plan.incomingAt(t)) } && window.incomingDryRms > amp(-30.0) &&
                    !voiceFiltered(t)
            val lyricClash = lyricEvidence && outVocalActive && inVocalActive
            val stemClash = isolatedVocals && window.outgoingVocalRms > amp(-22.0) && window.incomingVocalRms > amp(-22.0)
            if (stemClash || lyricClash) dualVoiceMs += span
            vocalRun = if (stemClash || lyricClash) vocalRun + span else 0.0
            longestVocal = maxOf(longestVocal, vocalRun)
            val subReference = maxOf(window.outgoingSubBassRms, window.incomingSubBassRms)
            val comparable = minOf(window.outgoingSubBassRms, window.incomingSubBassRms) > amp(-55.0) &&
                abs(db(window.outgoingSubBassRms) - db(window.incomingSubBassRms)) <= 12.0
            if (window.summedSubBassRms != null) foundBass = true
            if (comparable) {
                dualLowMs += span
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
            if (bothPitched) bassClashAt(request, plan, t)?.let { clash ->
                val tSec = t / 1000.0
                val outBass = lanes?.outBassGain(tSec)
                    ?: if (move?.bassSwap == true && t >= bassSwapAt) .025 else 1.0
                val inBass = lanes?.inBassGain(tSec)
                    ?: if (move?.bassSwap == true && t < bassSwapAt) .025 else 1.0
                maxBassClash = maxOf(maxBassClash, clash * minOf(outBass, inBass))
            }
            longestHarmony = maxOf(longestHarmony, harmonyRun)
        }
        val mix = windows.filter { (!native || it.contextFlag == 0.0) && it.startFrame * scale < energyDuration &&
            (it.startFrame + it.frameCount) * scale > 0.0 }
        val alignedBaselines = if (native) mix.mapNotNull { w -> alignedBaseline(w)?.let { w.startFrame to it } }.toMap() else emptyMap()
        var alignedEnergyWindows = 0
        var rollingFirst = 0
        val rollingEnergy = mix.mapIndexedNotNull { index, window ->
            val end = minOf((window.startFrame + window.frameCount) * scale, energyDuration)
            val start = maxOf(0.0, end - 400)
            var covered = 0.0
            var power = 0.0
            var referencePower = 0.0
            var referenceCovered = 0.0
            while (rollingFirst < index && (mix[rollingFirst].startFrame + mix[rollingFirst].frameCount) * scale <= start) rollingFirst++
            for (sampleIndex in rollingFirst..index) {
                val sample = mix[sampleIndex]
                val overlap = (minOf(end, (sample.startFrame + sample.frameCount) * scale) -
                    maxOf(start, sample.startFrame * scale)).coerceAtLeast(0.0)
                covered += overlap
                power += audiblePower(sample.summedLufs) * overlap
                alignedBaselines[sample.startFrame]?.let { baseline ->
                    referencePower += audiblePower(baseline) * overlap
                    referenceCovered += overlap
                }
            }
            if (covered + scale < minOf(400.0, energyDuration)) null else {
                val aligned = referenceCovered + scale >= covered
                if (aligned) alignedEnergyWindows++
                // Broad pre/post context remains diagnostic. It cannot establish
                // an energy defect in a different source passage or post-FX tail.
                if (native && !aligned) null else ((start + end) / 2) to
                    (10 * log10((power / covered).coerceAtLeast(1e-12)) -
                        if (aligned) 10 * log10((referencePower / covered).coerceAtLeast(1e-12)) else baselineAt((start + end) / 2))
            }
        }
        val rollingDeltas = rollingEnergy.map { it.second }
        // Stamped double drops: the pre-strike fade (ride, chop, half-beat air) is the
        // designed shape, not a hole. Judge ENERGY_HOLE from the strike onwards only;
        // spike and the per-beat local checks keep their full windows.
        val dipDeltas = if (plan.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM] == 1.0) {
            val strikeSec = (plan.swapDownbeatMs - plan.frozenExitMs) / 1000.0
            rollingEnergy.filter { it.first >= strikeSec }.map { it.second }
        } else rollingDeltas
        val dip = (-(dipDeltas.minOrNull() ?: 0.0)).coerceAtLeast(0.0)
        val spike = (rollingDeltas.maxOrNull() ?: 0.0).coerceAtLeast(0.0)
        // Compare adjacent beats everywhere, including the strike and first solo
        // bars. Subtract natural source movement; no drop-attack exemption can
        // hide an unexplained master-level step behind the 400 ms average.
        val prefixMaster = DoubleArray(mix.size + 1)
        val prefixReference = DoubleArray(mix.size + 1)
        val prefixFrames = LongArray(mix.size + 1)
        val prefixValid = LongArray(mix.size + 1)
        for ((index, window) in mix.withIndex()) {
            val reference = alignedBaselines[window.startFrame]
            prefixMaster[index + 1] = prefixMaster[index] + audiblePower(window.summedLufs) * window.frameCount
            prefixReference[index + 1] = prefixReference[index] + (reference?.let(::audiblePower) ?: 0.0) * window.frameCount
            prefixFrames[index + 1] = prefixFrames[index] + window.frameCount
            prefixValid[index + 1] = prefixValid[index] + if (reference != null) window.frameCount else 0
        }
        var localStep = 0.0
        var localStepAt = 0.0
        var localRise = 0.0
        var localFall = 0.0
        var before = 0
        var after = 0
        for (index in 1 until mix.size) {
            val boundary = mix[index].startFrame * scale
            while (before < index && mix[before].startFrame * scale < boundary - beatMs) before++
            after = maxOf(after, index)
            while (after < mix.size && (mix[after].startFrame + mix[after].frameCount) * scale <= boundary + beatMs) after++
            fun residual(first: Int, last: Int): Double? {
                val frames = prefixFrames[last] - prefixFrames[first]
                if (frames * scale < .75 * beatMs || prefixValid[last] - prefixValid[first] != frames) return null
                if (last <= first || (mix[last - 1].startFrame + mix[last - 1].frameCount - mix[first].startFrame) * scale > frames * scale + scale) return null
                val reference = prefixReference[last] - prefixReference[first]
                if (reference <= 1e-10 * frames) return null
                return 10 * log10(((prefixMaster[last] - prefixMaster[first]) / reference).coerceAtLeast(1e-12))
            }
            val left = residual(before, index) ?: continue
            val right = residual(index, after) ?: continue
            localRise = maxOf(localRise, right - left)
            localFall = minOf(localFall, right - left)
            if (abs(right - left) > abs(localStep)) { localStep = right - left; localStepAt = boundary }
        }
        // Raw <150 Hz cross-correlation follows syncopated kicks/808s, not the
        // metrical grid. Only analyzed beats/downbeat phase may describe lock.
        val expectedLags = if (move?.beatMatched == true) {
            probe.finalGeometry?.let {
                MusicalEventAlignment.beatLagsMs(plan, it, request.outTrack, request.inTrack, probe.sampleRateHz)
            } ?: gridKickLags(request, plan)
        } else emptyList()
        val lag = expectedLags.maxByOrNull { abs(it) }
        val lagSpread = if (expectedLags.size >= 2) expectedLags.max() - expectedLags.min() else 0.0
        if (native && move?.technique == DjTechnique.DOUBLE_DROP && move.tempoGlide == null) {
            // A cut-style double drop does not need sustained kick lock. It does
            // need two actual attacks together at the selected strike; a grid or
            // an energy spike alone cannot establish that.
            val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
            val strikeLags = windows.filter { window ->
                window.contextFlag == 0.0 && window.startFrame * scale <= strike + 40 &&
                    (window.startFrame + window.frameCount) * scale >= strike - 40 &&
                    minOf(window.outgoingKickOnsetPeak, window.incomingKickOnsetPeak) >= .001
            }.mapNotNull { it.kickLagMs?.takeIf { lagMs -> lagMs.isFinite() } }
            metrics["doubleDropStrikeTransientObservations"] = strikeLags.size.toDouble()
            strikeLags.maxByOrNull { abs(it) }?.let { metrics["doubleDropStrikeTransientLagMs"] = it }
        }
        // The pre-isolator onset taps measure absence too. Quiet/beatless sources
        // and non-beatmatched bridges have no kick-coincidence obligation.
        val kickApplicable = move?.beatMatched == true
        if (!foundBass) unavailable += AcousticGate.G3_SUB_BASS
        if (rollingDeltas.isEmpty()) unavailable += AcousticGate.G4_ENERGY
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
            "harmonicRoughness" to maxRoughness, "bassClash" to maxBassClash, "harmonicClashMs" to longestHarmony,
            "preMixBaselineLufs" to preBaseline, "postMixBaselineLufs" to postBaseline,
            "sourceAlignedEnergyWindows" to alignedEnergyWindows.toDouble(), "probeEndMs" to energyDuration,
            "localExcessStepLu" to localStep, "localExcessStepAtMs" to localStepAt,
            "localExcessRiseLu" to localRise, "localExcessFallLu" to localFall,
            "outSubBassDbfs" to db(mix.maxOfOrNull { it.outgoingSubBassRms } ?: 0.0),
            "inSubBassDbfs" to db(mix.maxOfOrNull { it.incomingSubBassRms } ?: 0.0),
            "truePeakDbtp" to peak)
        if (native) {
            val minimumEnd = maxOf(duration + (move?.tempoGlide?.settleSeconds ?: 0.0) * 1000,
                RecipeInterpreter.landingTailEndSec(plan)?.times(1000) ?: duration,
                duration + (move?.trimRecoverySeconds(plan.recipeParams["incomingBeatSec"] ?: beatMs / 1000) ?: 0.0) * 1000) + 4 * beatMs
            metrics["minimumExpectedProbeEndMs"] = minimumEnd
            metrics["minimumOutputScopeComplete"] = if (energyDuration + scale >= minimumEnd) 1.0 else 0.0
        }
        if (lag != null) metrics["kickLagMs"] = lag
        if (lanes != null && duration > 0.0) {
            val compiled = lanes
            var holeMs = 0.0
            var sampleMs = 50.0
            while (sampleMs < duration) {
                val tSec = sampleMs / 1000.0
                val outDry = compiled.outDryGain(tSec)
                val inDry = compiled.inDryGain(tSec)
                if (maxOf(outDry, inDry) >= 0.15 &&
                    outDry * compiled.outHighMidGain(tSec) < 0.15 &&
                    inDry * compiled.inHighMidGain(tSec) < 0.15
                ) {
                    holeMs += minOf(100.0, duration - (sampleMs - 50.0))
                }
                sampleMs += 100.0
            }
            metrics["highMidHoleSec"] = holeMs / 1000.0
        }
        val gates = mapOf(
            AcousticGate.G1_PHRASE to (!blocked || phraseEnd || isolatedVocals && (cutPeak <= -20 || breath)),
            AcousticGate.G2_DUAL_VOCAL to (longestVocal <= 400),
            AcousticGate.G3_SUB_BASS to (longestBass <= beatMs),
            AcousticGate.G4_ENERGY to (AcousticGate.G4_ENERGY !in unavailable && !nonFinitePcm &&
                dip <= 7.5 && spike <= 4.5 && localFall >= MAX_LOCAL_FALL_LU && localRise <= MAX_LOCAL_RISE_LU && peak <= -.95),
            AcousticGate.G5_KICK_LOCK to (!kickApplicable || lag != null && abs(lag) <= 15),
            AcousticGate.G6_HARMONY to (longestHarmony <= 2 * beatMs),
        )
        val hardDefects = buildSet {
            if (measured && nonFinitePcm) add(AcousticHardDefect.NON_FINITE_PCM)
            if (AcousticGate.G4_ENERGY !in unavailable && dip > if (measured) 7.5 else 12.0) add(AcousticHardDefect.ENERGY_HOLE)
            if (AcousticGate.G4_ENERGY !in unavailable && spike > if (measured) 4.5 else 8.0) add(AcousticHardDefect.ENERGY_JUMP)
            if (native && localRise > MAX_LOCAL_RISE_LU) add(AcousticHardDefect.ENERGY_JUMP)
            if (native && localFall < MAX_LOCAL_FALL_LU) add(AcousticHardDefect.ENERGY_HOLE)
            if (measured && peak > -.95) add(AcousticHardDefect.CLIPPING)
        }
        val verdict = if (hardDefects.isNotEmpty()) AcousticVerdict.FAILED else AcousticVerdict.PASSED
        // Preserve intentional breakdowns/builds up to 5 LU. Broad, bounded gain
        // balancing fixes actual holes/jumps without flattening musical tension.
        // A hole may sit inside that 5 LU and still make B's arrival a rejected step.
        // Then the repair has to aim at what the gate accepts: everything within
        // -3.0..+1.5 LU leaves at most a 4.5 LU step.
        val stepFailed = localRise > MAX_LOCAL_RISE_LU || localFall < MAX_LOCAL_FALL_LU
        val usableEnergy = native && !nonFinitePcm && AcousticGate.G4_ENERGY !in unavailable
        // A phrase blend takes A's bass away before B's lands. On a bass-led song that is most of the
        // level: what is missing there is bass, and master gain would only push the rest into the limiter.
        // Power left without it is p, so keeping g of it measures p + g^2 (1 - p). What a later
        // pass still finds missing is B's held bass, which keeping more of A's cannot replace.
        val breathMs = curves?.breathWindow?.takeIf {
            usableEnergy && move?.bassBreathFloor == 0f && (stepFailed || dip > 7.5)
        }?.let { it.start * 1000..it.endInclusive * 1000 }
        val breathFloor = breathMs?.let { range ->
            val left = 10.0.pow((rollingEnergy.filter { it.first in range }.minOfOrNull { it.second } ?: 0.0) / 10)
            val wanted = 10.0.pow(STEP_REPAIR_FLOOR_LU / 10)
            if (left < wanted) sqrt((wanted - left) / (1 - left)).toFloat() else null
        }
        val energyCorrection = if (usableEnergy && (dip > 5.0 || spike > 1.5 || stepFailed))
             rollingEnergy.map { (time, delta) -> EnergyGainPoint(time.roundToLong().coerceAtLeast(0),
                when {
                    delta > 1.5 -> (1.0 - delta).coerceAtLeast(-6.0)
                    breathFloor != null && time in breathMs -> 0.0
                    stepFailed -> (STEP_REPAIR_FLOOR_LU - delta).coerceIn(0.0, 3.0)
                    delta < -5.0 -> (-3.5 - delta).coerceAtMost(3.0)
                    else -> 0.0
                }) }.distinctBy { it.mixMs }
             else emptyList()
        val stretch = maxOf(abs((move?.outgoingRate ?: 1.0) - 1), abs((move?.incomingRate ?: 1.0) - 1))
        val phasePenalty = lag?.let { (abs(it) / beatMs).coerceAtMost(.5) } ?: 0.0
        val smoothness = (1 - stretch / .18 - phasePenalty).coerceIn(0.0, 1.0)
        val harmony = if (foundHarmonic) (1 - maxRoughness - BASS_CLASH_COST * maxBassClash).coerceIn(0.0, 1.0) else .5
        val phrase = if (AcousticGate.G1_PHRASE in unavailable) .5 else if (gates[AcousticGate.G1_PHRASE] == true) 1.0 else .35
        val vocals = if (!vocalEvidence) .5 else (1 - longestVocal / 4_000).coerceIn(0.0, 1.0)
        val loudness = if (AcousticGate.G4_ENERGY in unavailable) .5 else
            (1 - maxOf(0.0, dip - 5.0) / 7.5 - spike / 9).coerceIn(0.0, 1.0)
        val technique = move?.technique?.signatureMove
        val diversity = if (technique in recentSignatures(request)) .1 else 1.0
        val excitement = if (ForbiddenFxGuard.modeRefusal(plan.djLevel, plan.recipeId) != null) 0.0
        else if (move?.beatMatched == true || move?.nativeDrop == true) 1.0 else .6
        val quality = (.18 * smoothness + .17 * harmony + .17 * phrase + .16 * vocals + .18 * loudness + .08 * diversity + .06 * excitement)
            .takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.0
        val strike = (curves?.strike?.times(1000) ?: (plan.swapDownbeatMs - plan.frozenExitMs).toDouble())
        fun near(items: Collection<AcousticProbeWindow>, start: Double, end: Double) =
            items.filter { it.startFrame * scale >= start && (it.startFrame + it.frameCount) * scale <= end }
        // Diagnostic checks on rendered decks. Missing evidence stays absent. No synthetic score
        // or new playback refusal: a failed check belongs in the listening comparison.
        if (native && move?.craft != null && !nonFinitePcm) {
            val blend = move.craft
            val drop = blend.move == CraftMove.HOOK_BUILD_DROP
            val loop = move.outgoingLoopStartSec != null
            fun check(name: String, ok: Boolean) { metrics["craft" + name + "Pass"] = if (ok) 1.0 else 0.0 }
            check("Geometry", blend.teaseBars >= 4 && blend.teaseBars + blend.carryBars >= 8 &&
                (blend.carryBars >= 4 || drop && blend.carryBars == 0))
            fun relativeB(from: Double, to: Double): Double? {
                var played = 0.0
                var source = 0.0
                for (w in near(mix, from, to)) {
                    val ref = referencesB[w.startFrame]?.takeIf { it.frameCount == w.frameCount } ?: return null
                    played += w.incomingDryRms * w.incomingDryRms * w.frameCount
                    source += ref.incomingDryRms * ref.incomingDryRms * w.frameCount
                }
                return if (!source.isFinite() || source <= 1e-10) null else 10 * log10((played / source).coerceAtLeast(1e-12))
            }
            val early = relativeB(.05 * strike, .45 * strike)
            val late = relativeB(.55 * strike, .95 * strike)
            if (early != null && late != null) {
                metrics["craftEarlyBdb"] = early
                metrics["craftLateBdb"] = late
                check("Tease", late in -10.0..-.5 && late > early)
            }
            val beforeLanding = near(mix, strike - 2 * beatMs, strike)
            val afterLanding = near(mix, strike, strike + 2 * beatMs)
            fun level(group: List<AcousticProbeWindow>) = meanLufs(group)?.takeIf {
                group.sumOf { it.frameCount.toLong() } * scale >= 1.5 * beatMs
            }
            val left = level(beforeLanding)
            val right = level(afterLanding)
            if (left != null && right != null) {
                metrics["craftLandingStepLu"] = right - left
                check("Landing", right - left in (if (drop) -1.5..5.5 else -2.0..2.5))
            }
            if (foundBass) {
                metrics["craftDualBassMs"] = dualLowMs
                check("Bass", dualLowMs <= 350)
            }
            if (vocalEvidence) {
                metrics["craftDualVoiceMs"] = dualVoiceMs
                check("Voice", dualVoiceMs <= 1500)
            }
            val tolerance = if (loop) 15.0 else 20.0
            if (lag != null) check("BeatLock", abs(lag) <= tolerance)
            probe.finalGeometry?.let { geometry ->
                val at = MusicalEventAlignment.sourceAt(geometry.inbound, strike, probe.sampleRateHz)
                val bars = request.inTrack.craft?.barStartMs ?: request.inTrack.downbeatsMs
                if (at != null) bars.minOfOrNull { abs(it - at) }?.let { error ->
                    metrics["craftDownbeatErrorMs"] = error
                    check("Downbeat", error <= tolerance)
                }
            }
            if (loop && request.outTrack.craft != null) check("Loop", CraftPlanner.hooks(request.outTrack, blend.move).any {
                it.startMs / 1000.0 == move.outgoingLoopStartSec && it.endMs / 1000.0 == move.outgoingLoopEndSec
            })
        }
        val localA = meanLufs(near(referencesA.values, maxOf(0.0, strike - 4 * beatMs), strike))
        val localB = meanLufs(near(referencesB.values, strike, strike + 4 * beatMs))
        val measuredTrim = if (localA != null && localB != null && localA > -45 && localB > -45) localA - localB else null
        // A reply can land over a quiet pickup. Its boost outlives the overlap: a loud first
        // solo bar would drive the limiter into sustained reduction. Match across both bars
        // when available, never increasing the original boost or turning it into attenuation.
        val arrivalTrim = if (curves?.hasMuffleReply == true && localA != null && measuredTrim != null && measuredTrim > 0) {
            val solo = near(referencesB.values, duration, duration + 4 * beatMs)
            val throughSolo = if (solo.sumOf { it.frameCount.toLong() } * scale >= 3 * beatMs)
                meanLufs(near(referencesB.values, strike, duration + 4 * beatMs)) else null
            throughSolo?.let { (localA - it).coerceIn(0.0, measuredTrim) } ?: measuredTrim
        } else measuredTrim
        val trim = (arrivalTrim ?: (request.outTrack.loudSectionP90Lufs - request.inTrack.loudSectionP90Lufs).toDouble())
            .takeIf { it.isFinite() }?.coerceIn(-9.0, 9.0)?.toFloat()
        if (measuredTrim != null) {
            metrics["arrivalSourceLevelDeltaLu"] = -measuredTrim
            metrics["arrivalTrimMeasured"] = 1.0
        }
        return AcousticVerificationReport(gates, metrics.filterValues { it.isFinite() }, probe.source, unavailable,
            verdict = verdict, energyCorrection = energyCorrection,
            qualityScore = if (hardDefects.isNotEmpty()) 0.0 else if (gates[AcousticGate.G4_ENERGY] == false) minOf(quality, .5) else quality,
            hardDefects = hardDefects, recommendedDeckBAutoTrimDb = trim,
            recommendedBassBreathFloor = breathFloor)
    }

    fun verifyWithRepair(
        request: PlannerRequest,
        plan: TransitionPlanV1,
        provider: AcousticProbeProvider = request.acousticProbeProvider ?: EnvelopeAcousticProbeProvider,
    ): TransitionPlanV1 {
        // One calibration, then one final native measurement. A recommendation
        // is not evidence that the output which will play has been repaired.
        val report = verify(request, plan, provider)
        // An empty probe says nothing about the audio. Keep the report the planner already holds, labelled
        // with why the probe was empty, instead of overwriting simulated evidence with NO_PROBE. A prior native verdict cannot
        // speak for this build: it may have different PCM, stems, or a different script.
        if (report.verdict == AcousticVerdict.NO_PROBE) {
            val held = plan.acousticVerification?.takeIf {
                it.source == AcousticProbeSource.ENVELOPE_SIMULATION && it.verdict != AcousticVerdict.NO_PROBE
            }
            return plan.copy(acousticVerification = held?.copy(probeNote = report.probeNote) ?: report)
        }
        val move = plan.choreography ?: return plan.copy(acousticVerification = report)
        if (report.source != AcousticProbeSource.NATIVE_PCM)
            return plan.copy(acousticVerification = report)
        // A stamped true double drop keeps the planner's drop-window level match: the
        // whole-overlap recommendation would quiet B's drop against A's again.
        val trueDD = plan.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM] == 1.0
        val trim = if (trueDD) move.deckBAutoTrimDb
            else report.recommendedDeckBAutoTrimDb?.takeIf { abs(it - move.deckBAutoTrimDb) >= .25f } ?: move.deckBAutoTrimDb
        // Stamped true double drops keep the planner's gain shape: repair gains would
        // refill the designed ride/air energy profile the envelope was built around.
        val gains = if (trueDD) move.energyGain else report.energyCorrection.ifEmpty { move.energyGain }
        val tuned = move.copy(deckBAutoTrimDb = trim, energyGain = gains,
            bassBreathFloor = report.recommendedBassBreathFloor ?: move.bassBreathFloor)
        val changed = tuned != move
        if (!changed) return plan.copy(acousticVerification = report.copy(repairPasses = 1))
        val calibrated = plan.copy(choreography = tuned)
        val final = try { verify(request, calibrated, provider) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        // If the re-probe failed, retain the known measurement and original
        // candidate. Never attach an old safe report to unmeasured new gains.
        if (final == null || final.source != AcousticProbeSource.NATIVE_PCM || final.verdict == AcousticVerdict.NO_PROBE ||
            AcousticGate.G4_ENERGY in final.unavailableEvidence) return plan.copy(acousticVerification = report.copy(
            repairPasses = 1, repairsApplied = listOf("Calibration discarded: final native probe unavailable"),
            probeNote = "repair_no_probe:" + (final?.probeNote?.removePrefix("no_probe:")
                ?: if (final == null) "provider_exception" else "no_native_energy_evidence")))
        // A measured pass is the baseline. A gain change that introduces a hard defect
        // must not replace it, even when admission treats loudness as advisory.
        // Nor may one that takes an already failing mix further outside the limits.
        val introduced = final.hardDefects - report.hardDefects - ENERGY_DEFECTS
        val cured = report.hardDefects - final.hardDefects - ENERGY_DEFECTS
        val worse = !final.passed && (report.passed || introduced.isNotEmpty() ||
            cured.isEmpty() && energyExcess(final) > energyExcess(report))
        if (worse && AcousticGate.G4_ENERGY !in report.unavailableEvidence) {
            return plan.copy(acousticVerification = report.copy(
                repairPasses = 1,
                repairsApplied = listOf("Calibration discarded: native regression ${final.hardDefects.joinToString()}")))
        }
        // The first calibration is computed on audio it then changes: the limiter, the trim and the kept
        // bass all move what it measured. Correct what is still left over, from what was rendered last.
        var best = calibrated
        var measured: AcousticVerificationReport = final
        var passes = 1
        while (passes < MAX_REPAIR_PASSES && !trueDD && measured.hardDefects.any { it in ENERGY_DEFECTS }) {
            val current = best.choreography ?: break
            val next = best.copy(choreography = current.copy(
                energyGain = composedGain(current.energyGain, measured.energyCorrection),
                bassBreathFloor = measured.recommendedBassBreathFloor ?: current.bassBreathFloor))
            if (next == best) break
            passes++
            val again = try { verify(request, next, provider) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { break }
            if (again.source != AcousticProbeSource.NATIVE_PCM || again.verdict == AcousticVerdict.NO_PROBE ||
                AcousticGate.G4_ENERGY in again.unavailableEvidence) break
            val broke = again.gates.any { (gate, ok) -> !ok && measured.gates[gate] == true } ||
                (again.hardDefects - measured.hardDefects - ENERGY_DEFECTS).isNotEmpty()
            if (broke || !again.passed && energyExcess(again) >= energyExcess(measured)) break
            best = next
            measured = again
        }
        return best.copy(acousticVerification = measured.copy(
            repairsApplied = listOf("Native arrival-source deck trim and bounded ENERGY_GAIN; final PCM remeasured"),
            repairPasses = passes,
            verdict = if (measured.passed) AcousticVerdict.REPAIRED else measured.verdict))
    }

    /** [correction] was measured with [applied] already playing, so it adds to it. */
    private fun composedGain(applied: List<EnergyGainPoint>, correction: List<EnergyGainPoint>): List<EnergyGainPoint> {
        if (applied.isEmpty() || correction.isEmpty()) return correction.ifEmpty { applied }
        var right = 0
        return correction.map { point ->
            while (right < applied.size && applied[right].mixMs < point.mixMs) right++
            val b = applied.getOrElse(right) { applied.last() }
            val a = applied[maxOf(0, right - 1)]
            val now = if (a.mixMs >= b.mixMs || point.mixMs >= b.mixMs) b.gainDb else
                a.gainDb + (b.gainDb - a.gainDb) * ((point.mixMs - a.mixMs).toDouble() / (b.mixMs - a.mixMs)).coerceIn(0.0, 1.0)
            EnergyGainPoint(point.mixMs, (now + point.gainDb).coerceIn(MAX_ENERGY_CUT_DB, MAX_ENERGY_BOOST_DB))
        }
    }

    /** Loop bounds are whole ms, so the last scheduled repeat may end a few ms after the beat it ends on. */
    private const val SCHEDULE_END_SLACK_MS = 5.0

    internal fun gridKickLags(request: PlannerRequest, plan: TransitionPlanV1): List<Double> {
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
        val tempoClock = BlendTempoClock.from(plan)
        val observations = tempoClock?.let { shared ->
            val (outBeatSec, inBeatSec) = MusicalEventAlignment.coincidenceBeatSeconds(
                plan, request.outTrack, request.inTrack, shared)
            shared.coincidenceTimes(outBeatSec, inBeatSec, bridgeAnchor / 1000)
        }?.map { it * 1000 } ?: generateSequence(bridgeAnchor) { it + coincidence }
        // Hook moves only: observations stop at the outgoing loop's release, past
        // which the deck has let go (and is cut at the landing), so its resume
        // position is not loop groove. Other loop moves keep the full overlap
        // window — scoping this to every stamped release shifted tease scores.
        val loopReleaseMs = if (move.craft?.move == CraftMove.HOOK_BUILD_DROP)
            move.outgoingLoopReleaseMixSec?.times(1000) else null
        val bound = minOf(plan.overlapDurationMs.toDouble(), loopReleaseMs ?: Double.MAX_VALUE)
        // Scheduled repeats: the final open beat continues the source past the last
        // repeat's end, so its kicks sit half a beat off the shared grid by design.
        // Lag evidence covers the scheduled repeats; the strike itself is event-checked.
        val scheduledEndMs = if (!move.loopRepeatLensSec.isNullOrEmpty() && tempoClock != null) {
            val startSec = move.outgoingLoopStartSec
            if (startSec != null) tempoClock.mixTimeAtAdvance(DeckTarget.OUT,
                (startSec - plan.frozenExitMs / 1000.0) + move.loopRepeatLensSec.sum()) * 1000.0
            else null
        } else null
        return observations.takeWhile { time ->
            time <= bound && (loopReleaseMs == null || time < loopReleaseMs) &&
                (scheduledEndMs == null || time < scheduledEndMs - SCHEDULE_END_SLACK_MS)
        }.mapNotNull { time ->
            val a = plan.outgoingRhythmAt(time)
            val b = plan.incomingAt(time)
            val beatA = MusicalEventAlignment.detectedBeatAt(out, a.toDouble(), request.outTrack.bpm) ?: return@mapNotNull null
            val beatB = MusicalEventAlignment.detectedBeatAt(inn, b.toDouble(), request.inTrack.bpm) ?: return@mapNotNull null
            val inRate = tempoClock?.rate(DeckTarget.IN, time / 1000) ?: move.incomingRate
            val outRate = tempoClock?.rate(DeckTarget.OUT, time / 1000) ?: move.outgoingRate
            // The kick about to sound may be the attack of the next scheduled repeat, not the source
            // beat after this one: a beat observed just before a restart belongs to that restart.
            val lagA = beatA - a.toDouble()
            val restart = untilNextRepeatMs(plan, time)
            val restartBeat = move.outgoingLoopStartSec?.times(1000)?.let { start ->
                restart?.let { MusicalEventAlignment.detectedBeatAt(out, start, request.outTrack.bpm)?.let { b0 -> it + b0 - start } }
            }
            val nearestA = if (restartBeat != null && abs(restartBeat) < abs(lagA)) restartBeat else lagA
            (beatB - b) / inRate - nearestA / outRate
        }.toList()
    }

    /** Source ms the outgoing deck still plays before its next scheduled repeat restarts; null when none follows. */
    private fun untilNextRepeatMs(plan: TransitionPlanV1, mixMs: Double): Double? {
        val move = plan.choreography ?: return null
        val lens = move.loopRepeatLensSec?.takeIf { it.isNotEmpty() } ?: return null
        val start = move.outgoingLoopStartSec?.times(1000) ?: return null
        val clock = BlendTempoClock.from(plan) ?: return null
        var left = plan.frozenExitMs + clock.advance(DeckTarget.OUT, mixMs / 1000) * 1000 - start
        if (left < 0) return null
        for ((index, len) in lens.withIndex()) {
            if (left < len * 1000) return if (index < lens.lastIndex) len * 1000 - left else null
            left -= len * 1000
        }
        return null
    }

    private fun Double?.orDefault(fallback: Double): Double = this ?: fallback
}
