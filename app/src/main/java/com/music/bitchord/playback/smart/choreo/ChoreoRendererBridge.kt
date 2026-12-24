package com.music.bitchord.playback.smart.choreo

import android.util.Log
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.smart.StemSet

/**
 * AUTOMIX-V2(E) -> C adapter: the ONLY place the choreographer touches stream
 * C's renderer additions (V2_CAPABILITIES, KIND_STEM_*, KIND_FILTER_RES ..
 * KIND_BRAKE, setDeckStems, setPhaser/Gate/Riser/Pump/Brake, setLoudnessDropWindow).
 *
 * Worker thread only (called from LoopMixSession.build before prepare()).
 */
internal object ChoreoRendererBridge {
    private const val TAG = "BitChordChoreo"

    // Stream C's native capability bits (native/loopmix/dj_fx.h `Capability`),
    // which LoopMixRenderer.V2_CAPABILITIES mirrors 1:1 with ChoreoCaps.
    private const val C_STEMS = 1 shl 0
    private const val C_FILTER_RES = 1 shl 1
    private const val C_FILTER_KNOB = 1 shl 2
    private const val C_PHASER = 1 shl 3
    private const val C_GATE = 1 shl 4
    private const val C_STUTTER = 1 shl 5
    private const val C_RISER = 1 shl 6
    private const val C_PUMP = 1 shl 7
    private const val C_BRAKE = 1 shl 8
    private const val C_SPINBACK = 1 shl 9
    private const val C_LOUDNESS = 1 shl 10
    private const val C_TRUE_PEAK = 1 shl 11

    /** The renderer's v2 abilities in [ChoreoCaps] bits; 0 when the library or the constant is missing. */
    fun capabilities(): Int {
        if (!LoopMixRenderer.available) return 0
        val native = runCatching { LoopMixRenderer.v2Capabilities() }.getOrDefault(0)
        var caps = 0
        if ((native and C_STEMS) != 0) caps = caps or ChoreoCaps.STEMS
        if ((native and C_FILTER_RES) != 0) caps = caps or ChoreoCaps.FILTER_RES
        if ((native and C_FILTER_KNOB) != 0) caps = caps or ChoreoCaps.FILTER_KNOB
        if ((native and C_PHASER) != 0) caps = caps or ChoreoCaps.PHASER
        if ((native and C_GATE) != 0) caps = caps or ChoreoCaps.GATE
        if ((native and C_STUTTER) != 0) caps = caps or ChoreoCaps.STUTTER
        if ((native and C_RISER) != 0) caps = caps or ChoreoCaps.RISER
        if ((native and C_PUMP) != 0) caps = caps or ChoreoCaps.PUMP
        if ((native and C_BRAKE) != 0) caps = caps or ChoreoCaps.BRAKE
        if ((native and C_SPINBACK) != 0) caps = caps or ChoreoCaps.SPINBACK
        if ((native and C_LOUDNESS) != 0) caps = caps or ChoreoCaps.LOUDNESS
        if ((native and C_TRUE_PEAK) != 0) caps = caps or ChoreoCaps.TRUE_PEAK
        return caps
    }

    fun rendererKind(kind: EnvKind): Int = when (kind) {
        EnvKind.GAIN -> LoopMixRenderer.KIND_GAIN
        EnvKind.LOW_DB -> LoopMixRenderer.KIND_LOW_DB
        EnvKind.MID_DB -> LoopMixRenderer.KIND_MID_DB
        EnvKind.HIGH_DB -> LoopMixRenderer.KIND_HIGH_DB
        EnvKind.HIGH_PASS_HZ -> LoopMixRenderer.KIND_HIGH_PASS_HZ
        EnvKind.LOW_PASS_HZ -> LoopMixRenderer.KIND_LOW_PASS_HZ
        EnvKind.ECHO_SEND -> LoopMixRenderer.KIND_ECHO_SEND
        EnvKind.REVERB_SEND -> LoopMixRenderer.KIND_REVERB_SEND
        EnvKind.FLANGER_WET -> LoopMixRenderer.KIND_FLANGER_WET
        EnvKind.STEM_VOCALS -> LoopMixRenderer.KIND_STEM_VOCALS
        EnvKind.STEM_DRUMS -> LoopMixRenderer.KIND_STEM_DRUMS
        EnvKind.STEM_BASS -> LoopMixRenderer.KIND_STEM_BASS
        EnvKind.STEM_OTHER -> LoopMixRenderer.KIND_STEM_OTHER
        EnvKind.FILTER_RES -> LoopMixRenderer.KIND_FILTER_RES
        EnvKind.PHASER_WET -> LoopMixRenderer.KIND_PHASER_WET
        EnvKind.GATE_DEPTH -> LoopMixRenderer.KIND_GATE_DEPTH
        EnvKind.RISER_LEVEL -> LoopMixRenderer.KIND_RISER_LEVEL
        EnvKind.PUMP_DEPTH -> LoopMixRenderer.KIND_PUMP_DEPTH
        EnvKind.BRAKE -> LoopMixRenderer.KIND_BRAKE
    }

    /** Hands [stems] to deck [index]; false when the renderer refused (the deck then stays dry). */
    fun attachStems(renderer: LoopMixRenderer, index: Int, stems: StemSet?): Boolean {
        if (stems == null) return false
        return runCatching { renderer.setDeckStems(index, stems) }
            .onFailure { Log.w(TAG, "setDeckStems($index) failed", it) }
            .getOrDefault(false)
    }

    /** Back to a dry deck (contract: null = dry). */
    fun detachStems(renderer: LoopMixRenderer, index: Int) {
        runCatching { renderer.setDeckStems(index, null) }
    }

    /**
     * Writes [script] over whatever the vc80 code already set: every vc80 kind
     * on both decks (so the script owns the transition), v2 kinds only where
     * [caps] has the bit, stem kinds only on decks whose stems were attached.
     */
    fun apply(
        renderer: LoopMixRenderer,
        script: ChoreoScript,
        caps: Int,
        outStemsAttached: Boolean,
        inStemsAttached: Boolean,
    ) {
        // Fail closed before any renderer mutation: the legacy model has no
        // CanonicalScript guard, so a forced/prepared ChoreoScript carrying the
        // banned brake/spinback family must never reach native. Checked on
        // actual effect producers only (BRAKE lane, DeckFx brake/spinback),
        // independent of caps, so a capability miss cannot turn it into a
        // silent skip-and-play. The exception closes the renderer via
        // LoopMixSession's finally and is reported by the build caller.
        rejectForbiddenLegacyFx(script)
        writeDeck(renderer, LoopMixRenderer.OUT, script.outLanes, caps, outStemsAttached)
        writeDeck(renderer, LoopMixRenderer.IN, script.inLanes, caps, inStemsAttached)
        writeFx(renderer, LoopMixRenderer.OUT, script.outFx, caps)
        writeFx(renderer, LoopMixRenderer.IN, script.inFx, caps)
        if (script.isolate) {
            renderer.setIsolate(LoopMixRenderer.OUT, true)
            renderer.setIsolate(LoopMixRenderer.IN, true)
        }
        if (ChoreoCaps.has(caps, ChoreoCaps.LOUDNESS)) {
            renderer.setLoudnessMatch(true, LOUDNESS_TARGET_LUFS)
            if (script.dropExemptEndSec > script.dropExemptStartSec && script.dropBumpLu > 0f) {
                renderer.setLoudnessDropWindow(script.dropExemptStartSec, script.dropExemptEndSec, script.dropBumpLu)
            }
        }
    }

    /**
     * Installs the executable canonical script without going through the legacy
     * choreography model. The caller must have validated the frozen script and
     * attached every declared stem before invoking this overload.
     */
    fun apply(
        renderer: LoopMixRenderer,
        script: TransitionScriptV1,
        caps: Int = LoopMixRenderer.V2_CAPABILITIES,
        outStemsAttached: Boolean = true,
        inStemsAttached: Boolean = true,
    ) {
        fun deck(target: DeckTarget): Int = if (target == DeckTarget.OUT) LoopMixRenderer.OUT else LoopMixRenderer.IN
        fun cap(kind: EnvelopeKind): Int? = when (kind) {
            EnvelopeKind.STEM_VOCALS, EnvelopeKind.STEM_DRUMS, EnvelopeKind.STEM_BASS,
            EnvelopeKind.STEM_OTHER -> ChoreoCaps.STEMS
            EnvelopeKind.FILTER_RES -> ChoreoCaps.FILTER_RES
            EnvelopeKind.FILTER_KNOB -> ChoreoCaps.FILTER_KNOB
            EnvelopeKind.PHASER_WET -> ChoreoCaps.PHASER
            EnvelopeKind.GATE_DEPTH -> ChoreoCaps.GATE
            EnvelopeKind.RISER_LEVEL -> ChoreoCaps.RISER
            EnvelopeKind.PUMP_DEPTH -> ChoreoCaps.PUMP
            EnvelopeKind.BRAKE -> ChoreoCaps.BRAKE
            else -> null
        }
        // Defensive precondition: canonical compiled spinback gap must be resolved before
        // any renderer mutation. Normal session path validates via ScriptExecutionGuard;
        // direct internal callers must also fail before partial renderer setup.
        val spinbackGapSec: Double? = script.fxParams.spinback?.takeIf { it.enabled }?.let { spin ->
            require(ChoreoCaps.has(caps, ChoreoCaps.SPINBACK))
            if (spin.silenceGapSec > 0.0 || spin.silenceGapBeats <= 0.0) {
                spin.silenceGapSec
            } else {
                error("spinback enabled with silenceGapBeats=${spin.silenceGapBeats} but no compiled silenceGapSec")
            }
        }
        for (lane in script.envelopes) {
            val stemLane = lane.kind.isStem
            val stemsAttached = if (lane.deck == DeckTarget.OUT) outStemsAttached else inStemsAttached
            if (stemLane && !stemsAttached) {
                throw IllegalStateException("canonical stem lane without attached stems: ${lane.deck}/${lane.kind}")
            }
            val capAvailable = when (lane.kind) {
                EnvelopeKind.GATE_DEPTH -> ChoreoCaps.has(caps, ChoreoCaps.GATE) || ChoreoCaps.has(caps, ChoreoCaps.STUTTER)
                EnvelopeKind.BRAKE -> ChoreoCaps.has(caps, ChoreoCaps.BRAKE) || ChoreoCaps.has(caps, ChoreoCaps.SPINBACK)
                else -> cap(lane.kind)?.let { ChoreoCaps.has(caps, it) } ?: true
            }
            if (!capAvailable) {
                throw IllegalStateException("canonical lane capability unavailable: ${lane.kind}")
            }
            renderer.setEnvelope(
                deck(lane.deck), lane.kind.nativeId,
                lane.timesSec.toDoubleArray(), lane.values.toFloatArray(), lane.exponential,
            )
        }
        val fx = script.fxParams
        fx.outSvfQ?.let { renderer.setSvfQ(LoopMixRenderer.OUT, it) }
        fx.inSvfQ?.let { renderer.setSvfQ(LoopMixRenderer.IN, it) }
        fx.loop?.takeIf { it.enabled }?.let {
            renderer.setLoopSeamMs(LoopMixRenderer.OUT, it.seamCrossfadeMs)
        }
        fx.roll?.takeIf { it.enabled }?.let {
            renderer.setLoopRollEx(deck(it.deck), true, it.startMixSec, it.beatSec, it.releaseMixSec,
                it.totalBeats, it.hpfStartHz, it.hpfEndHz, it.boostDb, it.stopOnDownbeat,
                it.scheduleBeats.toDoubleArray())
        }
        fx.sweep?.takeIf { it.enabled }?.let {
            renderer.setSweep(deck(it.deck), it.isHighPass, it.startHz, it.endHz, it.qStart, it.qEnd,
                it.startMixSec ?: 0.0, it.endMixSec ?: 0.0, it.exponential)
        }
        fx.incomingSweep?.takeIf { it.enabled }?.let {
            renderer.setSweep(deck(it.deck), it.isHighPass, it.startHz, it.endHz, it.qStart, it.qEnd,
                it.startMixSec ?: 0.0, it.endMixSec ?: 0.0, it.exponential)
        }
        fx.echo?.takeIf { it.enabled }?.let {
            renderer.setEchoEx(deck(it.deck), it.delaySec, it.feedback, it.wet, it.wetHpfHz, it.wetLpfHz, it.pingPong)
        }
        fx.reverb?.takeIf { it.enabled }?.let { renderer.setReverb(deck(it.deck), it.roomSize, it.damping, it.wet) }
        fx.flanger?.takeIf { it.enabled }?.let {
            renderer.setFlangerEx(deck(it.deck), it.lfoHz, it.depthSec, it.feedback, it.wetPeak, it.stereoOffsetDeg)
        }
        fx.phaser?.takeIf { it.enabled }?.let {
            require(ChoreoCaps.has(caps, ChoreoCaps.PHASER))
            renderer.setPhaserEx(deck(it.deck), it.rateBeats, it.depth, it.feedback, it.stages, it.stereoOffsetDeg)
        }
        fx.riser?.takeIf { it.enabled }?.let {
            require(ChoreoCaps.has(caps, ChoreoCaps.RISER))
            renderer.setRiserEx(deck(it.deck), it.beatSec, it.lengthBeats, it.noiseSweepStartHz, it.noiseSweepEndHz,
                it.noiseLevelPeak, it.uplifterOctaves, it.includeSnareRoll, it.reverseReverbTailBeats, 0.0)
        }
        fx.impact?.takeIf { it.enabled }?.let {
            require(ChoreoCaps.has(caps, ChoreoCaps.RISER))
            renderer.setImpact(deck(it.deck), it.triggerMixSec, it.peakDbfs, it.lowThumpHz, it.noiseBurstMs)
        }
        fx.gate?.takeIf { it.enabled }?.let {
            val required = if (it.isStutter) ChoreoCaps.STUTTER else ChoreoCaps.GATE
            require(ChoreoCaps.has(caps, required))
            renderer.setGate(deck(it.deck), it.beatSec,
                if (it.isStutter) -kotlin.math.abs(it.divisionStepsPerBeat) else kotlin.math.abs(it.divisionStepsPerBeat), it.swing)
        }
        fx.pump?.takeIf { it.enabled }?.let {
            require(ChoreoCaps.has(caps, ChoreoCaps.PUMP))
            renderer.setPump(deck(it.deck), it.beatSec, it.fullBand)
        }
        fx.brake?.takeIf { it.enabled }?.let {
            require(ChoreoCaps.has(caps, ChoreoCaps.BRAKE))
            renderer.setBrakeEx(deck(it.deck), it.startMixSec, it.lengthSec, it.endRate, it.lpfStartHz, it.lpfEndHz, it.endFadeMs)
        }
        fx.tapeStop?.takeIf { it.enabled }?.let {
            require(ChoreoCaps.has(caps, ChoreoCaps.BRAKE))
            renderer.setTapeStop(deck(it.deck), it.startMixSec, it.lengthSec, it.wowDepth, it.wowRateHz, it.lpfStartHz, it.lpfEndHz, it.endFadeMs)
        }
        fx.spinback?.takeIf { it.enabled }?.let {
            val gapSec = checkNotNull(spinbackGapSec) {
                "spinback enabled but compiled silenceGapSec precondition missing"
            }
            renderer.setSpinback(deck(it.deck), it.startMixSec, it.lengthSec, it.peakReverseSpeed, gapSec)
        }
        if (fx.isolate) {
            renderer.setIsolate(LoopMixRenderer.OUT, true)
            renderer.setIsolate(LoopMixRenderer.IN, true)
        }
        script.vc108Rack?.let { rack ->
            check(renderer.setVc108Rack(rack.copy(unified = true))) { "Native renderer rejected ClubEngine rack or lanes" }
            listOf(rack.outgoing, rack.incoming).forEachIndexed { index, deck ->
                check(applyVc110SoundDesign(renderer, index, deck.riserImpactEnabled, deck.riserImpactFrame, deck.muffleWarmth,
                    microCrossfadeMs = deck.microCrossfadeMs, lowCutSkirt = deck.lowCutSkirt)) {
                    "Native renderer rejected ClubEngine deck sound"
                }
            }
        }
        script.vc105Rack?.let { rack ->
            val grace = rack.gracefulRelease
            renderer.setVc105Rack(
                profile = rack.profile,
                beatSec = rack.beatSec,
                swapSec = rack.swapSec,
                endSec = rack.endSec,
                rootHz = rack.rootHz,
                outPitchSemi = rack.outPitchSemi,
                inPitchSemi = rack.inPitchSemi,
                hallWet = rack.hallWet,
                echoWet = rack.echoWet,
                washWet = rack.washWet,
                unmaskSub = rack.unmaskSub,
                unmaskVoc = rack.unmaskVoc,
                isolator4Band = rack.isolator4Band,
                outPhaseDelayMs = rack.outPhaseDelayMs,
                inPhaseDelayMs = rack.inPhaseDelayMs,
                quarter = rack.quarter,
                graceVocalStartSec = grace?.vocalStartSec ?: -1.0,
                graceVocalDurationSec = grace?.vocalDurationSec ?: 0.4,
                graceBackingStartSec = grace?.backingStartSec ?: 0.0,
                graceBackingEndSec = grace?.backingEndSec ?: 1.0,
                graceIncomingVocalStartSec = grace?.incomingVocalStartSec ?: 0.0,
                graceIncomingVocalDurationSec = grace?.incomingVocalDurationSec ?: 0.7,
            )
        }
        if (script.vc108Rack != null) return
        if (script.loudness.enabled || script.dropWindowMs != null || script.loudness.dropBumpLu != 0f) {
            require(ChoreoCaps.has(caps, ChoreoCaps.LOUDNESS)) { "canonical loudness capability unavailable" }
        }
        if (script.loudness.truePeakLimiter) {
            require(ChoreoCaps.has(caps, ChoreoCaps.TRUE_PEAK)) { "canonical true-peak capability unavailable" }
        }
        renderer.setLoudnessMatch(script.loudness.enabled, script.loudness.targetLufs)
        script.dropWindowMs?.let {
            renderer.setLoudnessDropWindow(it.startMs / 1000.0, it.endMs / 1000.0, script.loudness.dropBumpLu)
        }
        renderer.setTruePeakLimiter(script.loudness.truePeakLimiter)
        renderer.setTruePeakCeilingDb(script.loudness.truePeakCeilingDbtp)
    }

    /**
     * vc110 Phase 3A pass-through for the ClubEngine sound-design layer. Call
     * after the vc108 rack is installed and before prepare(). Adds the tuned
     * drop sub-impact, the 24 dB/oct muffle warmth, and the incoming Auto-Intro
     * hook-tease loop bounds (5 ms equal-power loop-wrap micro-crossfade).
     */
    fun applyVc110SoundDesign(
        renderer: LoopMixRenderer,
        index: Int,
        riserImpactEnabled: Boolean = false,
        riserImpactFrame: Long = -1L,
        muffleWarmth: Float = 1f,
        microCrossfadeMs: Double = 5.0,
        loopStartFrame: Long = -1L,
        loopEndFrame: Long = -1L,
        loopReleaseFrame: Long = -1L,
        lowCutSkirt: Boolean = false,
    ): Boolean = renderer.setVc110DeckSound(
        index, riserImpactEnabled, riserImpactFrame, muffleWarmth, microCrossfadeMs,
        loopStartFrame, loopEndFrame, loopReleaseFrame, lowCutSkirt,
    )

    /** Static normalisation reference for the loudness guard's bump cap (streaming-typical). */
    private const val LOUDNESS_TARGET_LUFS = -14f

    /**
     * Refuses legacy scripts carrying the banned brake / vinyl-stop / spinback
     * family, matching the detail strings of
     * `com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard`. Only actual
     * effect producers are checked: a [EnvKind.BRAKE] lane (its sole purpose
     * is brake progress) or an enabled [DeckFx.brake]/[DeckFx.brakeSpinback],
     * any of which would otherwise reach `setEnvelope(KIND_BRAKE)` or
     * `setBrake`. Recipe/move identifiers alone are deliberately not refused:
     * a de-braked script (brake substituted upstream) produces no banned
     * audio and must still play. No legitimate producer sets `brakeSpinback`
     * without `brake` (MoveCatalog sets them together from FxType.BRAKE), so
     * refusing the marker alone changes no allowed script.
     */
    private fun rejectForbiddenLegacyFx(script: ChoreoScript) {
        if (EnvKind.BRAKE in script.outLanes) {
            throw IllegalStateException("forbidden_effect_lane:brake:OUT")
        }
        if (EnvKind.BRAKE in script.inLanes) {
            throw IllegalStateException("forbidden_effect_lane:brake:IN")
        }
        if (script.outFx.brake || script.outFx.brakeSpinback) {
            throw IllegalStateException(
                "forbidden_effect_family:${if (script.outFx.brakeSpinback) "spinback" else "brake"}:OUT",
            )
        }
        if (script.inFx.brake || script.inFx.brakeSpinback) {
            throw IllegalStateException(
                "forbidden_effect_family:${if (script.inFx.brakeSpinback) "spinback" else "brake"}:IN",
            )
        }
    }

    private fun writeDeck(renderer: LoopMixRenderer, index: Int, lanes: Map<EnvKind, Env>, caps: Int, stems: Boolean) {
        for ((kind, env) in lanes) {
            val capOk = when (kind) {
                EnvKind.GATE_DEPTH -> ChoreoCaps.has(caps, ChoreoCaps.GATE) || ChoreoCaps.has(caps, ChoreoCaps.STUTTER)
                EnvKind.BRAKE -> ChoreoCaps.has(caps, ChoreoCaps.BRAKE) || ChoreoCaps.has(caps, ChoreoCaps.SPINBACK)
                else -> ChoreoCaps.has(caps, kind.cap)
            }
            if (kind.v2 && !capOk) continue
            if (kind.isStem && !stems) continue
            renderer.setEnvelope(index, rendererKind(kind), env.times, env.values, env.exponential)
        }
    }

    private fun writeFx(renderer: LoopMixRenderer, index: Int, fx: DeckFx, caps: Int) {
        if (fx.echoDelaySec > 0.0) renderer.setEcho(index, fx.echoDelaySec, fx.echoFeedback, fx.echoWet)
        if (fx.reverb) renderer.setReverb(index, fx.reverbRoom, fx.reverbDamping, fx.reverbWet)
        if (fx.flanger) renderer.setFlanger(index, fx.flangerLfoHz, fx.flangerDepthSec, fx.flangerFeedback, fx.flangerWet)
        if (index == LoopMixRenderer.OUT) {
            if (fx.loopRoll) {
                renderer.setLoopRoll(index, true, fx.rollStartSec, fx.rollBeatSec, fx.rollReleaseSec, fx.rollTotalBeats)
            } else {
                renderer.setLoopRoll(index, false, 0.0, fx.rollBeatSec, 0.0, 0.0)
            }
            renderer.setSvfQ(index, fx.svfQ ?: 0.707f)
        } else {
            fx.svfQ?.let { renderer.setSvfQ(index, it) }
        }
        if (fx.phaser && ChoreoCaps.has(caps, ChoreoCaps.PHASER)) {
            renderer.setPhaser(index, fx.phaserRateBeats, fx.phaserDepth, fx.phaserFeedback)
        }
        val gateCap = if (fx.gateDivision < 0f) ChoreoCaps.STUTTER else ChoreoCaps.GATE
        if (fx.gate && ChoreoCaps.has(caps, gateCap)) {
            renderer.setGate(index, fx.gateBeatSec, fx.gateDivision, fx.gateSwing)
        }
        if (fx.riser && ChoreoCaps.has(caps, ChoreoCaps.RISER)) {
            renderer.setRiser(index, fx.riserBeatSec, fx.riserLengthBeats)
        }
        if (fx.pump && ChoreoCaps.has(caps, ChoreoCaps.PUMP)) {
            renderer.setPump(index, fx.pumpBeatSec, fx.pumpFullBand)
        }
        val brakeCap = if (fx.brakeSpinback) ChoreoCaps.SPINBACK else ChoreoCaps.BRAKE
        if (fx.brake && ChoreoCaps.has(caps, brakeCap)) {
            renderer.setBrake(index, fx.brakeStartSec, fx.brakeLengthSec, fx.brakeSpinback)
        }
    }
}
