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
}

@Serializable
data class Vc108Choreography(
    val technique: DjTechnique,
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
) {
    val family: DjArchetypeFamily get() = technique.family
}

@Serializable
data class SharedTempoGlide(
    val overlapBpm: Double,
    val outgoingRate: Double,
    val incomingRate: Double,
    val approachSeconds: Double,
    val settleSeconds: Double,
)

@Serializable
data class InstrumentalBedCarry(val startMixMs: Long, val beats: Int)

@Serializable
data class LinkedBassEdge(val mixMs: Long, val owner: DeckTarget)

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
data class AcousticVerificationReport(
    val gates: Map<AcousticGate, Boolean>,
    val metrics: Map<String, Double>,
    val source: AcousticProbeSource,
    val unavailableEvidence: Set<AcousticGate> = emptySet(),
    val repairsApplied: List<String> = emptyList(),
    val repairPasses: Int = 0,
    val verdict: AcousticVerdict,
    val energyCorrection: List<EnergyGainPoint> = emptyList(),
) {
    val passed: Boolean get() = verdict == AcousticVerdict.PASSED || verdict == AcousticVerdict.REPAIRED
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
enum class Vc108FilterMode(val nativeId: Int) { BYPASS(0), HPF(1), LPF(2), SPLIT_MID(3) }

@Serializable
enum class Vc109LaneKind(val nativeId: Int) {
    LR4_LOW_GAIN(20), LR4_LOW_MID_GAIN(21), LR4_HIGH_MID_GAIN(22), LR4_AIR_GAIN(23), HARMONIC_RISER_LEVEL(24), ENERGY_GAIN(25),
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
)
