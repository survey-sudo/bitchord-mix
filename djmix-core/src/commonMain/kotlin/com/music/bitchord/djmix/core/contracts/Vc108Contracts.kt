package com.music.bitchord.djmix.core.contracts

import kotlinx.serialization.Serializable

@Serializable
enum class DjArchetypeFamily {
    VELVET_ORGANIC_FLOW,
    GROOVE_ISOLATOR_SCULPTING,
    VOCAL_STEM_MASTERY,
    SUSTAINED_LOOP_TENSION,
    FESTIVAL_PEAK_DROP,
    TEMPO_BRIDGE,
    CLEAN_PHRASE_HANDOVER,
}

@Serializable
enum class DjTechnique(val family: DjArchetypeFamily, val displayName: String) {
    VELVET_BLEND(DjArchetypeFamily.VELVET_ORGANIC_FLOW, "Velvet Organic Blend"),
    LR4_BASS_SWAP(DjArchetypeFamily.GROOVE_ISOLATOR_SCULPTING, "LR4 Bass Swap"),
    GROOVE_TRADE(DjArchetypeFamily.GROOVE_ISOLATOR_SCULPTING, "Groove Trade"),
    BASS_TRADE(DjArchetypeFamily.GROOVE_ISOLATOR_SCULPTING, "Call-and-Response Bass Trade"),
    SPLIT_MID_SWEEP(DjArchetypeFamily.GROOVE_ISOLATOR_SCULPTING, "Split-Mid Filter Sweep"),
    ACAPELLA_RIDE(DjArchetypeFamily.VOCAL_STEM_MASTERY, "Acapella Ride"),
    INSTRUMENTAL_BED(DjArchetypeFamily.VOCAL_STEM_MASTERY, "Instrumental Bed"),
    VOCAL_RELAY(DjArchetypeFamily.VOCAL_STEM_MASTERY, "Vocal Relay"),
    GRACEFUL_RELEASE_V2(DjArchetypeFamily.VOCAL_STEM_MASTERY, "Graceful Release v2"),
    SPLIT_TIMELINE_LOOP_CARRY(DjArchetypeFamily.SUSTAINED_LOOP_TENSION, "Split-Timeline Loop Carry"),
    LOOP_TEASE(DjArchetypeFamily.SUSTAINED_LOOP_TENSION, "Loop Tease"),
    FILTERED_LOOP_EXTEND(DjArchetypeFamily.SUSTAINED_LOOP_TENSION, "Filtered Loop Extend"),
    DOUBLE_DROP(DjArchetypeFamily.FESTIVAL_PEAK_DROP, "Double Drop"),
    TENSION_SWAP(DjArchetypeFamily.FESTIVAL_PEAK_DROP, "Buildup-to-Drop Tension Swap"),
    HARMONIC_RISER(DjArchetypeFamily.FESTIVAL_PEAK_DROP, "Tuned Riser and Impact"),
    STEM_SHUFFLE(DjArchetypeFamily.FESTIVAL_PEAK_DROP, "High-Energy Stem Shuffle"),
    APPROACH_TEMPO_RAMP(DjArchetypeFamily.TEMPO_BRIDGE, "Approach Tempo Ramp"),
    POLYRHYTHMIC_ECHO_LOCK(DjArchetypeFamily.TEMPO_BRIDGE, "3:2 Polyrhythmic Echo Lock"),
    HALF_DOUBLE_TIME_LOCK(DjArchetypeFamily.TEMPO_BRIDGE, "Half/Double-Time Lock"),
    DUB_ECHO_FREEZE(DjArchetypeFamily.TEMPO_BRIDGE, "Post-Fader Dub Echo / Freeze Bridge"),
    BREATH_CROSSFADE(DjArchetypeFamily.CLEAN_PHRASE_HANDOVER, "Clean Phrase Handover"),
    CLEAN_PHRASE_HANDOVER(DjArchetypeFamily.CLEAN_PHRASE_HANDOVER, "Clean Phrase Handover"),
    DROP_SWAP(DjArchetypeFamily.FESTIVAL_PEAK_DROP, "Drop Swap"),
    STEM_MASHUP_VOCAL_OVER(DjArchetypeFamily.VOCAL_STEM_MASTERY, "Vocal-Over Stem Mashup"),
    LOOP_ROLL_DROP_SLAM(DjArchetypeFamily.SUSTAINED_LOOP_TENSION, "Loop Roll Drop Slam"),
    CALL_RESPONSE_BASS_DRUM_TRADE(DjArchetypeFamily.GROOVE_ISOLATOR_SCULPTING, "Call-and-Response Bass and Drums"),
    SPLIT_TIMELINE_LOOP_CARRY_V2(DjArchetypeFamily.SUSTAINED_LOOP_TENSION, "Split-Timeline Loop Carry v2"),
    STAGGERED_STEM_SHUFFLE(DjArchetypeFamily.FESTIVAL_PEAK_DROP, "Staggered Stem Shuffle"),
    POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE(DjArchetypeFamily.TEMPO_BRIDGE, "Polyrhythmic Drop Bridge"),
    // Append only: old serialized names and enum ordinals remain stable.
    MUFFLE_FILTER_OPEN(DjArchetypeFamily.GROOVE_ISOLATOR_SCULPTING, "Muffle-In & Drop Open"),
    RISER_BUILD_DROP(DjArchetypeFamily.FESTIVAL_PEAK_DROP, "Riser Build & Impact Drop"),
    LOOP_EXTEND_RIDE(DjArchetypeFamily.SUSTAINED_LOOP_TENSION, "Loop-Extend & Filter Ride"),
    HOOK_INTERPOLATION_TEASE(DjArchetypeFamily.SUSTAINED_LOOP_TENSION, "Hook Interpolation Tease"),
    /**
     * The DJ's everyday move: a beat-matched 16-bar (or 8/4) blend on a phrase line. B's mids and
     * highs come in under A, the bass lines swap over one beat at the middle (on B's drop when it
     * has one), and A thins out with a rising high-pass over its last bars. No stems.
     */
    PHRASE_BLEND(DjArchetypeFamily.CLEAN_PHRASE_HANDOVER, "Phrase Blend"),
    ;

    val festivalRecipeId: String? get() = when (this) {
        DROP_SWAP -> "F1"
        DOUBLE_DROP -> "F8"
        STEM_MASHUP_VOCAL_OVER -> "F4"
        LOOP_ROLL_DROP_SLAM -> "F11"
        CALL_RESPONSE_BASS_DRUM_TRADE -> "F12"
        SPLIT_TIMELINE_LOOP_CARRY_V2 -> "F_LOOP_CARRY"
        STAGGERED_STEM_SHUFFLE -> "F3"
        POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE -> "F10"
        else -> null
    }

    /** Canonical identities for cooldown; aliases never count as a new move. */
    val signatureMove: DjTechnique get() = when (this) {
        FILTERED_LOOP_EXTEND, SPLIT_TIMELINE_LOOP_CARRY, SPLIT_TIMELINE_LOOP_CARRY_V2 -> LOOP_EXTEND_RIDE
        LOOP_TEASE -> HOOK_INTERPOLATION_TEASE
        HARMONIC_RISER, TENSION_SWAP -> RISER_BUILD_DROP
        STEM_SHUFFLE -> STAGGERED_STEM_SHUFFLE
        BASS_TRADE -> CALL_RESPONSE_BASS_DRUM_TRADE
        POLYRHYTHMIC_ECHO_LOCK, HALF_DOUBLE_TIME_LOCK -> POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE
        else -> this
    }

    /** Shared native recipe, independently of which modes may select the gesture. */
    val trueDjRecipeId: String get() = festivalRecipeId ?: when (signatureMove) {
        MUFFLE_FILTER_OPEN -> "S2"
        LR4_BASS_SWAP -> "S2"
        PHRASE_BLEND -> "S2"
        RISER_BUILD_DROP -> "F1"
        LOOP_EXTEND_RIDE -> "C5"
        HOOK_INTERPOLATION_TEASE -> "C8"
        ACAPELLA_RIDE -> "C3"
        INSTRUMENTAL_BED -> "C4"
        GROOVE_TRADE -> "C1"
        SPLIT_MID_SWEEP -> "C2"
        CALL_RESPONSE_BASS_DRUM_TRADE -> if (this == BASS_TRADE) "S2" else "F12"
        VELVET_BLEND -> "S1"
        BREATH_CROSSFADE, CLEAN_PHRASE_HANDOVER -> "S5"
        else -> "C2"
    }
}

@Serializable
data class Vc108Choreography(
    val technique: DjTechnique,
    /** Constant overlap rate on legacy plans; A's endpoint when [blendTempoClock] is present. */
    val outgoingRate: Double = 1.0,
    val approachSeconds: Double = 0.0,
    val echoBeats: Float = 1f,
    val bassSwap: Boolean = false,
    val beatMatched: Boolean = false,
    val hardVocalCut: Boolean = false,
    val vocalFinishOffsetMs: Long? = null,
    val outgoingVocalMuteMs: Long? = null,
    val incomingVocalDelayMs: Long = 0,
    val incomingCueOffsetMs: Long = 0,
    val energyCompensationDb: Double = 0.0,
    val harmonicWash: Boolean = false,
    val requiresVocalStem: Boolean = false,
    val tempoGlide: SharedTempoGlide? = null,
    /** Constant overlap rate on legacy plans; B's starting rate when [blendTempoClock] is present. */
    val incomingRate: Double = 1.0,
    val bedCarry: InstrumentalBedCarry? = null,
    val melodySwap: Boolean = false,
    val deckBAutoTrimDb: Float = 0f,
    val outgoingVocalMatchDb: Float = 0f,
    val incomingVocalMatchDb: Float = 0f,
    val nativeDrop: Boolean = false,
    val bassEdges: List<LinkedBassEdge>? = null,
    /** Sample-accurate source-position correction, retained as milliseconds across sample rates. */
    val incomingSourceNudgeMs: Double = 0.0,
    val wetReturnDb: Float = 0f,
    val soleBassOwner: DeckTarget? = null,
    val energyGain: List<EnergyGainPoint> = emptyList(),
    /** Absolute source seconds on A; loop activation does not interrupt the solo tempo approach. */
    val outgoingLoopStartSec: Double? = null,
    val outgoingLoopEndSec: Double? = null,
    val outgoingLoopStartMixSec: Double? = null,
    val outgoingLoopReleaseMixSec: Double? = null,
    /**
     * Riser-chop repeat lengths in source seconds: every repeat restarts at the loop attack,
     * shortening over a verified rising build (see MarriedTiming.riserChopLensBeats). Null
     * keeps steady whole-loop repeats and is bit-identical to legacy playback.
     */
    val loopRepeatLensSec: List<Double>? = null,
    /** The rhythmic bed loops; a separated vocal, when available, retains its source clock. */
    val splitTimelineLoopCarry: Boolean = false,
    /** Absolute source seconds on B. Whole-loop release runs forward from the source loop end. */
    val incomingLoopStartSec: Double? = null,
    val incomingLoopEndSec: Double? = null,
    val incomingLoopStartMixSec: Double? = null,
    val incomingLoopReleaseMixSec: Double? = null,
    val incomingLoopLowPassHz: Float = 450f,
    /** Exact source clock for straight shared-glide blends; null preserves legacy loop/ratio timing. */
    val blendTempoClock: BlendTempoClock? = null,
    /** End of A's final sung phrase on the mix clock, when B's instrumental intro carries it. */
    val outgoingCodaEndMs: Long? = null,
    /** The sparsely pulsed deck in a native-rate phrase bridge. */
    val sparseBridgeDeck: DeckTarget? = null,
    /** How much of A's bass a phrase blend keeps through the breath before B's bass lands; 0 is a full breath. */
    val bassBreathFloor: Float = 0f,
    /**
     * A 16-bar blend for songs too far apart in tempo for an ordinary one: both change speed together, gradually.
     * A plays alone for four bars, one sliding crossover hands the sound over in the middle eight, and B's new
     * section lands as A leaves, with four bars left to settle at its own speed.
     */
    val longSweep: Boolean = false,
    /** Where exactly one song is singing; the other dips only in the bands that would cover the voice. */
    val vocalForeground: List<VocalForegroundSpan> = emptyList(),
    /** A three-phase blend (tease, landing, carry) with its own curves; null for every other move. */
    val craft: CraftBlend? = null,
) {
    val family: DjArchetypeFamily get() = technique.family

    /** Small loudness matches need two bars, not the eight-bar recovery used for >=1 dB changes. */
    fun trimRecoverySeconds(incomingBeatSec: Double): Double = if (deckBAutoTrimDb == 0f) 0.0 else
        32 * kotlin.math.abs(deckBAutoTrimDb).coerceIn(.25f, 1f) * incomingBeatSec
}

@Serializable
data class SharedTempoGlide(
    val overlapBpm: Double,
    val outgoingRate: Double,
    val incomingRate: Double,
    val approachSeconds: Double,
    val settleSeconds: Double,
)

/** Unit-agnostic smoothstep rate and its exact integral, shared by planning and playback. */
object TempoGlideCurve {
    fun rate(startRate: Double, endRate: Double, progress: Double): Double {
        val u = progress.coerceIn(0.0, 1.0)
        return startRate + (endRate - startRate) * u * u * (3.0 - 2.0 * u)
    }

    // Keep in sync with native ApproachTempoRamp::advanceTo. Both endpoints are exact.
    fun advance(startRate: Double, endRate: Double, duration: Double, elapsed: Double): Double {
        if (duration <= 0.0) return 0.0
        val u = (elapsed / duration).coerceIn(0.0, 1.0)
        val integral = u * u * u * (1.0 - u / 2.0)
        return duration * (startRate * u + (endRate - startRate) * integral)
    }
}

@Serializable
data class InstrumentalBedCarry(val startMixMs: Long, val beats: Int)

@Serializable
data class LinkedBassEdge(val mixMs: Long, val owner: DeckTarget)

@Serializable
data class VocalForegroundSpan(val deck: DeckTarget, val startMs: Long, val endMs: Long)

/** Measured broadband gain correction, independent of deck ownership/faders. */
@Serializable
data class EnergyGainPoint(val mixMs: Long, val gainDb: Double)

@Serializable
enum class AcousticGate { G1_PHRASE, G2_DUAL_VOCAL, G3_SUB_BASS, G4_ENERGY, G5_KICK_LOCK, G6_HARMONY }

@Serializable
enum class AcousticProbeSource { ENVELOPE_SIMULATION, NATIVE_PCM, CUSTOM }

@Serializable
enum class AcousticVerdict { PASSED, REPAIRED, FAILED, NO_PROBE }

@Serializable
enum class AcousticHardDefect { NON_FINITE_PCM, ENERGY_HOLE, ENERGY_JUMP, CLIPPING }

@Serializable
data class AcousticVerificationReport(
    val gates: Map<AcousticGate, Boolean>,
    val metrics: Map<String, Double>,
    val source: AcousticProbeSource,
    val unavailableEvidence: Set<AcousticGate> = emptySet(),
    val repairsApplied: List<String> = emptyList(),
    val repairPasses: Int = 0,
    val verdict: AcousticVerdict,
    val energyCorrection: List<EnergyGainPoint> = emptyList(),
    /** Continuous musical ranking in [0, 1]; missing evidence is neutral, never a veto. */
    val qualityScore: Double = 0.5,
    val hardDefects: Set<AcousticHardDefect> = emptySet(),
    /** Source-aligned local arrival match, with p90 fallback when unavailable. */
    val recommendedDeckBAutoTrimDb: Float? = null,
    /** Measured: A's bass that has to stay for the breath not to become a loudness hole. */
    val recommendedBassBreathFloor: Float? = null,
    /**
     * Why this report is not a native measurement. Set when a native probe returned nothing
     * (`no_probe:<branch>`) so the planner's own envelope report, kept in its place, is read as
     * simulated evidence and never as a measured pass.
     */
    val probeNote: String? = null,
) {
    val passed: Boolean get() = verdict == AcousticVerdict.PASSED || verdict == AcousticVerdict.REPAIRED
}

/**
 * Single measured-safety admission decision shared by planning, native preparation and
 * every report-bearing readiness/upgrade callback.
 *
 * Only measured output faults refuse a candidate: non-finite PCM and clipping. A measured
 * energy hole or jump is repaired by the verifier's bounded `ENERGY_GAIN` and ranked, never
 * vetoed: its controls are the raw, unfiltered sources weighted by fader alone, so every planned
 * filter, isolator or bass carve reads as missing energy. On vc149, the first build whose phone
 * probe measured at all, that veto refused ordinary plans and then their floor, ending in the
 * Classic matched-loudness crossfade.
 *
 * An absent measurement — no report at all, no probe windows (`NO_PROBE`), or a
 * simulated (non-native) probe — is evidence *about the diagnostic probe*, not
 * about the audio. It is a ranking input, never a veto: the compiled rack bounds
 * the output at -1 dBTP regardless. Treating a missing probe as a safety fault is
 * what made every mix on a device whose probe render yields nothing end in
 * "no mode-compatible placement" / "native_measurement_missing".
 */
sealed interface NativeSessionAdmissionDecision {
    data object Admitted : NativeSessionAdmissionDecision
    data object NonFinitePcm : NativeSessionAdmissionDecision
    data class PeakClipping(val truePeakDbtp: Double?) : NativeSessionAdmissionDecision

    val admitted: Boolean get() = this is Admitted

    companion object {
        val SAFETY_DEFECTS: Set<AcousticHardDefect> =
            setOf(AcousticHardDefect.NON_FINITE_PCM, AcousticHardDefect.CLIPPING)

        fun of(report: AcousticVerificationReport?): NativeSessionAdmissionDecision = when {
            report == null -> Admitted
            AcousticHardDefect.NON_FINITE_PCM in report.hardDefects -> NonFinitePcm
            AcousticHardDefect.CLIPPING in report.hardDefects -> PeakClipping(report.metrics["truePeakDbtp"])
            else -> Admitted
        }

        fun safetyDefects(report: AcousticVerificationReport?): Set<AcousticHardDefect> = when (val decision = of(report)) {
            Admitted -> emptySet()
            NonFinitePcm -> setOf(AcousticHardDefect.NON_FINITE_PCM)
            is PeakClipping -> setOf(AcousticHardDefect.CLIPPING)
        }
    }
}

@Serializable
data class TransitionPortfolio(
    val candidates: List<TransitionPlanV1>,
    val refusalReason: RefusalReason? = null,
    val refusalDetail: String? = null,
) {
    val winner: TransitionPlanV1? get() = candidates.firstOrNull()
}

@Serializable
enum class Vc108FilterMode(val nativeId: Int) { BYPASS(0), HPF(1), LPF(2), SPLIT_MID(3), LPF24(4) }

@Serializable
enum class Vc109LaneKind(val nativeId: Int) {
    LR4_LOW_GAIN(20), LR4_LOW_MID_GAIN(21), LR4_HIGH_MID_GAIN(22), LR4_AIR_GAIN(23), HARMONIC_RISER_LEVEL(24), ENERGY_GAIN(25),
    /** 0..1 while this deck has the only voice; the other deck dips where it would mask it. */
    VOCAL_FOREGROUND(26),
    /** 0..0.55 extended flanger wet; any flanger lane on a deck activates the native flanger. */
    FLANGER_LANE_WET(27),
    /** 0..0.72 flanger feedback (tanh soft-clipped and clamped natively). */
    FLANGER_LANE_FEEDBACK(28),
    /** LFO period in seconds (0.05..30); the LFO phase stays continuous when the period changes. */
    FLANGER_LANE_PERIOD(29),
    ;

    companion object {
        const val FLANGER_MAX_WET = 0.55f
        const val FLANGER_MAX_FEEDBACK = 0.72f
        const val FLANGER_MIN_PERIOD_SEC = 0.05f
        const val FLANGER_MAX_PERIOD_SEC = 30.0f
    }
}

@Serializable
data class Vc109AutomationLane(
    val kind: Vc109LaneKind,
    val timesSec: List<Double>,
    val values: List<Float>,
)

@Serializable
data class Vc108TempoRamp(
    val startFrame: Long,
    val endFrame: Long,
    val startRate: Double = 1.0,
    val endRate: Double,
    val sCurve: Boolean = true,
)

@Serializable
data class Vc108DeckConfig(
    val bandGains: List<Float>? = null,
    val filterMode: Vc108FilterMode = Vc108FilterMode.BYPASS,
    val filterStartHz: Float = 280f,
    val filterEndHz: Float = 280f,
    val filterStartFrame: Long = 0,
    val filterEndFrame: Long = 0,
    val filterResonance: Float = 0.707f,
    val echoSend: Float = 0f,
    val echoReturn: Float = 0f,
    val echoBeats: Float = 1f,
    val echoFeedback: Float = 0.42f,
    val hallSend: Float = 0f,
    val hallReturn: Float = 0f,
    val hallFreezeFrame: Long? = null,
    val tempoRamp: Vc108TempoRamp? = null,
    val pitchSemitones: Float = 0f,
    val vocalMatchDb: Float = 0f,
    val riserLevel: Float = 0f,
    val riserPitchClass: Int = 0,
    val riserStartFrame: Long = 0,
    val riserEndFrame: Long = 0,
    val splitTimelineLoopCarry: Boolean = false,
    val lanes: List<Vc109AutomationLane> = emptyList(),
    val riserImpactEnabled: Boolean = false,
    val riserImpactFrame: Long = -1L,
    val muffleWarmth: Float = 1f,
    /** Loop-wrap seam crossfade in ms (native clamp 4..32, host and phone share the core). */
    val microCrossfadeMs: Double = 5.0,
    /**
     * Scheduled loop repeats in region frames: per-segment source lengths from the loop start,
     * and the seam ring (frames of source continuation) at each segment start after the first.
     * Empty keeps steady whole-loop repeats.
     */
    val loopScheduleEnds: List<Long> = emptyList(),
    val loopScheduleSeams: List<Long> = emptyList(),
    /** Craft-only: clear the 150 Hz LR4 crossover skirt from low-mid when low band is cut. */
    val lowCutSkirt: Boolean = false,
)

@Serializable
data class Vc108RackConfig(
    val beatSec: Double,
    val outgoing: Vc108DeckConfig = Vc108DeckConfig(),
    val incoming: Vc108DeckConfig = Vc108DeckConfig(),
    val vocalUnmaskAmount: Float = 0f,
    val truePeakLimiter: Boolean = true,
    val vocalReleaseEndFrame: Long? = null,
    val unified: Boolean = false,
    val deckBAutoTrimDb: Float = 0f,
    val postHandoverTrimGlideSec: Double = 0.0,
    val handoverFrame: Long? = null,
    val dryReleaseFrame: Long? = null,
)
