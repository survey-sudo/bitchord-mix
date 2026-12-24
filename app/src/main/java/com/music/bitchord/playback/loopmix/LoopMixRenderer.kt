package com.music.bitchord.playback.loopmix

import android.util.Log
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108RackConfig
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.djmix.core.planner.AcousticProbe
import com.music.bitchord.djmix.core.planner.AcousticProbeProvider
import com.music.bitchord.djmix.core.planner.AcousticProbeWindow
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.playback.AudioOutputStatus
import com.music.bitchord.playback.djmix.AudioThread
import com.music.bitchord.playback.djmix.MainThread
import com.music.bitchord.playback.djmix.PrepThread
import com.music.bitchord.playback.smart.StemKind
import com.music.bitchord.playback.smart.StemSet
import kotlin.math.pow
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceArray

/** Retired bit and reader count change in one CAS domain: retirement cannot miss an acquisition. */
internal class NativeRendererLifetime(
    private val handle: Long,
    private val signal: () -> Unit,
    private val destroy: (Long) -> Unit,
) {
    private val users = AtomicLong(0L)
    private val destroyed = AtomicBoolean(false)
    val isOpen: Boolean get() = handle != 0L && users.get() >= 0

    fun acquire(): Long {
        if (handle == 0L) return 0L
        while (true) {
            val current = users.get()
            if (current < 0 || current == Long.MAX_VALUE) return 0L
            if (users.compareAndSet(current, current + 1)) return handle
        }
    }

    fun release() {
        if (users.decrementAndGet() == Long.MIN_VALUE) signal()
    }

    fun retire() {
        while (true) {
            val current = users.get()
            if (current < 0) return
            if (users.compareAndSet(current, current or Long.MIN_VALUE)) {
                if (current == 0L) signal()
                return
            }
        }
    }

    /** Only the retirement worker calls this; never from a JNI user's finally block. */
    fun destroyIfQuiescent(): Boolean {
        if (users.get() == TRANSFERRED) return true
        if (users.get() != Long.MIN_VALUE || !destroyed.compareAndSet(false, true)) return false
        if (handle != 0L) destroy(handle)
        return true
    }

    /** A prepared, unborrowed renderer moves to the engine; Kotlin can never acquire it again. */
    fun take(): Long {
        if (!users.compareAndSet(0L, TRANSFERRED)) return 0L
        signal()
        return handle
    }
    private companion object { const val TRANSFERRED = Long.MIN_VALUE + (1L shl 62) }
}

/** Bounded slots reserve retirement capacity BEFORE native creation; no per-close tasks or threads. */
internal object NativeRendererRetirement {
    private const val CAPACITY = 64
    private val slots = AtomicReferenceArray<NativeRendererLifetime?>(CAPACITY)
    private val pending = AtomicBoolean(false)
    private val wake = Semaphore(0)
    private val registrationLock = Any()
    private val signal: () -> Unit = {
        if (pending.compareAndSet(false, true)) wake.release()
    }
    private val worker = Thread({
        while (true) {
            wake.acquireUninterruptibly()
            pending.set(false)
            for (i in 0 until CAPACITY) {
                val lifetime = slots.get(i) ?: continue
                // Keep the sole worker alive if a failed JNI destroy throws.
                try {
                    if (lifetime.destroyIfQuiescent()) slots.compareAndSet(i, lifetime, null)
                } catch (_: Throwable) {
                    slots.compareAndSet(i, lifetime, null)
                }
            }
        }
    }, "loopmix-retire").apply { isDaemon = true; start() }

    fun create(createHandle: () -> Long, destroy: (Long) -> Unit): NativeRendererLifetime =
        synchronized(registrationLock) {
            val slot = (0 until CAPACITY).firstOrNull { slots.get(it) == null }
            if (slot == null) return@synchronized NativeRendererLifetime(0L, {}, {})
            val lifetime = NativeRendererLifetime(createHandle(), signal, destroy)
            slots.set(slot, lifetime)
            lifetime
        }
}

/**
 * The native loop-mix renderer (native/loopmix/): two Signalsmith Stretch
 * decks, each a decoded region of one song, looped on whole bars and following
 * the mix's tempo ramp beat by beat, mixed to one stereo stream.
 *
 * Built and filled on a worker thread; after [prepare] only [render] (the
 * playback thread, inside the outgoing sink) and the small setters touch it.
 */
class LoopMixRenderer internal constructor(
    val sampleRate: Int, private val readout: Readout?, lifetimeOverride: NativeRendererLifetime? = null,
) : AutoCloseable {
    constructor(sampleRate: Int) : this(sampleRate, null)

    /** Native measurements and optional rendering substituted by JVM tests. */
    internal interface Readout {
        fun firstFrame(): Long
        fun heard(index: Int): Double
        fun exitGateViolations(): Int
        fun limiterLatencyFrames(): Int = 0
        fun setEnvelope(index: Int, kind: Int, times: DoubleArray, values: FloatArray, exponential: Boolean) = Unit
        fun setLoudnessMatch(enabled: Boolean, targetLufs: Float) = Unit
        fun setTruePeakLimiter(enabled: Boolean) = Unit
        fun setVc108Rack(rack: Vc108RackConfig): Boolean = true
        fun setVc110DeckSound(
            index: Int,
            riserImpactEnabled: Boolean,
            riserImpactFrame: Long,
            muffleWarmth: Float,
            microCrossfadeMs: Double,
            loopStartFrame: Long,
            loopEndFrame: Long,
            loopReleaseFrame: Long,
        ): Boolean = true
        fun setTruePeakCeilingDb(ceilingDbtp: Float) = Unit
        fun setPhaserEx(index: Int, rateBeats: Double, depth: Float, feedback: Float, stages: Int, stereoOffsetDeg: Float) = Unit
        fun setPhaser(index: Int, rateBeats: Double, depth: Float, feedback: Float) = Unit
        fun setLoudnessDropWindow(exemptStartSec: Double, exemptEndSec: Double, dropBumpLu: Float) = Unit
        fun setCaptureEnabled(enabled: Boolean) = Unit
        fun setVc105Rack(
            profile: String,
            beatSec: Double,
            swapSec: Double,
            endSec: Double,
            rootHz: Double,
            outPitchSemi: Double,
            inPitchSemi: Double,
            hallWet: Double,
            echoWet: Double,
            washWet: Double,
            unmaskSub: Double,
            unmaskVoc: Double,
            isolator4Band: Boolean,
            outPhaseDelayMs: Double = 0.0,
            inPhaseDelayMs: Double = 0.0,
            quarter: Boolean = false,
            graceVocalStartSec: Double = -1.0,
            graceVocalDurationSec: Double = 0.4,
            graceBackingStartSec: Double = 0.0,
            graceBackingEndSec: Double = 1.0,
            graceIncomingVocalStartSec: Double = 0.0,
            graceIncomingVocalDurationSec: Double = 0.7,
        ) = Unit
        fun render(frame: Long, interleaved: FloatArray, offset: Int, frames: Int) {
            error("This readout does not substitute rendering")
        }
    }


    private val lifetime = lifetimeOverride ?: NativeRendererRetirement.create(
        createHandle = { if (readout != null) 1L else if (available) nativeCreate(sampleRate) else 0L },
        destroy = { if (readout == null) nativeDestroy(it) },
    )
    private val captureSetupLock = Any()
    @Volatile private var captureConfigurationFrozen = false

    val isValid: Boolean get() = readout == null && lifetime.isOpen
    internal fun takeForEngine(): Long = if (readout == null) lifetime.take() else 0L

    /** Inline so render acquires/releases without a lease or capturing-lambda allocation. */
    private inline fun <T> withHandle(ifClosed: T, use: (Long) -> T): T {
        val handle = lifetime.acquire()
        if (handle == 0L) return ifClosed
        try {
            return use(handle)
        } finally {
            lifetime.release()
        }
    }

    private inline fun withHandle(use: (Long) -> Unit) { withHandle(Unit, use) }

    /** One deck: the region (planar, at [sampleRate]), its loop, and its beat knots. */
    class DeckSetup(
        val left: FloatArray,
        val right: FloatArray,
        /** Track seconds of sample 0. */
        val regionStart: Double,
        /** Loop bounds in region samples. */
        val loopStart: Long,
        val loopEnd: Long,
        /** Unwrapped region-sample position at which the loop lets go; huge for never. */
        val releaseAt: Double,
        /** Mix frames (0 = t0) and the unwrapped region-sample position heard at each. */
        val knotFrames: DoubleArray,
        val knotPositions: DoubleArray,
        /** After the last knot: carry on at rate 1 (true) or stop. */
        val runOn: Boolean,
        /** Mix seconds after which the deck renders nothing. */
        val stopAt: Double,
        val preroll: Double,
        val level: Float,
    )

    // AUTOMIX-V2(C): the region each deck holds, so setDeckStems can refuse a misaligned StemSet.
    private val deckFrames = IntArray(2) { -1 }
    private val deckRegionStart = DoubleArray(2) { Double.NaN }

    fun setDeck(index: Int, deck: DeckSetup) = withHandle { handle ->
        if (index in 0..1) {
            deckFrames[index] = minOf(deck.left.size, deck.right.size)
            deckRegionStart[index] = deck.regionStart
        }
        nativeSetDeck(
            handle, index, deck.left, deck.right, deck.regionStart, deck.loopStart, deck.loopEnd, deck.releaseAt,
            deck.knotFrames, deck.knotPositions, deck.runOn, deck.stopAt, deck.preroll, deck.level,
        )
    }

    /**
     * Automation over mix seconds: [KIND_GAIN] (linear), [KIND_LOW_DB] (250 Hz shelf),
     * [KIND_HIGH_PASS_HZ], [KIND_LOW_PASS_HZ] (TPT low-pass).
     */
    fun setEnvelope(index: Int, kind: Int, times: DoubleArray, values: FloatArray, exponential: Boolean = false) = withHandle { handle ->
        if (readout != null) readout.setEnvelope(index, kind, times, values, exponential)
        else nativeSetEnvelope(handle, index, kind, times, values, exponential)
    }

    /** Signalsmith's default preset when [high], the cheaper one otherwise. Call before [prepare]. */
    fun setHighQuality(high: Boolean) = withHandle { handle -> nativeSetHighQuality(handle, high) }

    /** Tempo-synced ping-pong on [index]. A non-positive delay turns it off. The tail is not faded with the dry signal. */
    fun setEcho(index: Int, delaySeconds: Double, feedback: Float, wet: Float) = withHandle { handle ->
        nativeSetEcho(handle, index, delaySeconds, feedback, wet)
    }

    /** Beat-synced flanger on [index]'s exit tail (wet comb rides the deck's gain, so it dissolves with it). */
    fun setFlanger(index: Int, lfoHz: Double, depthSeconds: Double, feedback: Float, wet: Float) = withHandle { handle ->
        nativeSetFlanger(handle, index, lfoHz, depthSeconds, feedback, wet)
    }

    /** How many times a deck went silent while still audible at its stopAt (djmix11 exit gate). */
    fun exitGateViolations(): Int = withHandle(0) { handle -> readout?.exitGateViolations() ?: nativeExitGateViolations(handle) }

    /** LR4 isolator on a phrase mix. Off for the djmix6 envelopes. */
    fun setIsolate(index: Int, on: Boolean) = withHandle { handle -> nativeSetIsolate(handle, index, on) }

    fun prepare() = withHandle { handle ->
        synchronized(captureSetupLock) {
            captureConfigurationFrozen = true
            if (readout == null) {
                // Phone-speaker trim: 240 Hz bass swap on PHONE, legacy 150 Hz elsewhere,
                // unless an explicit setBassSwapHz() call already configured this renderer.
                if (!bassSwapHzOverridden) {
                    nativeSetBassSwapHz(handle, AudioOutputStatus.mixTransducerTrim().bassSwapHz)
                }
                nativeSetFlangerFeedbackCap(handle, AudioOutputStatus.mixTransducerTrim().flangerFeedbackCap)
                nativePrepare(handle)
            }
        }
    }

    /** The earliest mix frame anything renders at; negative, before t0. */
    fun firstFrame(): Long = withHandle(0L) { handle -> readout?.firstFrame() ?: nativeFirstFrame(handle) }

    /**
     * Renders [frames] stereo frames from mix frame [frame] into [interleaved] at frame [offset].
     *
     * Realtime audio thread: atomic lifetime lease only. No allocation, no logging, no
     * locks the setup path may hold; everything expensive was built on a
     * [PrepThread] during READY (see `tools/check_audiothread_alloc.py`).
     */
    @AudioThread
    fun render(frame: Long, interleaved: FloatArray, offset: Int, frames: Int) {
        if (!isValidRenderRange(interleaved.size, offset, frames)) return
        withHandle { handle ->
            if (readout != null) readout.render(frame, interleaved, offset, frames)
            else nativeRender(handle, frame, interleaved, offset, frames)
        }
    }

    /** Fade [index] out over 25 ms once it plays track second [trackSeconds] after its release. */
    fun setFadeOut(index: Int, trackSeconds: Double) = withHandle { handle -> nativeSetFadeOut(handle, index, trackSeconds) }

    /** Track seconds [index] played at the end of the last rendered block. */
    fun heard(index: Int): Double = withHandle(0.0) { handle -> readout?.heard(index) ?: nativeHeard(handle, index) }

    override fun close() {
        lifetime.retire()
    }

    /** djmix24 beat-quantized loop roll (native tightening). */
    fun setLoopRoll(index: Int, enabled: Boolean, rollStartSec: Double, beatSec: Double, releaseSec: Double, totalRollBeats: Double) = withHandle { handle ->
        nativeSetLoopRoll(handle, index, enabled, rollStartSec, beatSec, releaseSec, totalRollBeats)
    }

    /** djmix24 stereo plate reverb wash (pre-allocated in prepare). */
    fun setReverb(index: Int, roomSize: Float, damping: Float, wet: Float) = withHandle { handle ->
        nativeSetReverb(handle, index, roomSize, damping, wet)
    }

    /** djmix24 Cytomic SVF Q (0.707 default, ~0.95 musical buildup). */
    fun setSvfQ(index: Int, q: Float) = withHandle { handle -> nativeSetSvfQ(handle, index, q) }

    // ---- AUTOMIX-V2(C) ---------------------------------------------------------------------

    /**
     * Per-deck stems. Call after [setDeck], before [prepare]. The deck then renders
     * `sum_k gain_k(t) * stem_k` (gains from [KIND_STEM_VOCALS]..[KIND_STEM_OTHER], linear,
     * default 1) through its normal chain: one stretcher, stems summed before it with the
     * gains evaluated at the moment each input sample is heard (latency-compensated).
     * OTHER is never uploaded: native derives it as dry - (V + D + B), so all-unity gains
     * are bit-identical to the dry deck. A 2-stem set (VOCALS + OTHER) works the same.
     *
     * Null, [AutomixV2Render.stems] off, or a set that does not match the deck's region
     * (rate, frame count, start within 1.5 samples) leaves the deck dry. Returns whether
     * stems were attached.
     */
    fun setDeckStems(index: Int, stems: StemSet?): Boolean = withHandle(false) { handle ->
        if (index !in 0..1) return@withHandle false
        nativeClearDeckStems(handle, index)
        if (stems == null || !AutomixV2Render.stems) return@withHandle false
        val frames = deckFrames[index]
        if (frames <= 0 || stems.sampleRate != sampleRate || stems.frames != frames) return@withHandle false
        val start = deckRegionStart[index]
        if (!start.isFinite() || kotlin.math.abs(stems.regionStartSec - start) > 1.5 / sampleRate) return@withHandle false
        var attached = 0
        for ((kind, slot) in STEM_SLOTS) {
            val l = stems.left[kind] ?: continue
            val r = stems.right[kind] ?: continue
            if (l.size != frames || r.size != frames) {
                nativeClearDeckStems(handle, index)
                return@withHandle false
            }
            if (nativeSetDeckStem(handle, index, slot, l, r)) attached++
        }
        if (attached == 0) nativeClearDeckStems(handle, index)
        attached > 0
    }

    /** Phaser on [index]: LFO cycle [rateBeats] (1/16..64 beats, DJM PHASER), sweep [depth] 0..1, [feedback] -0.85..0.85. Wet = [KIND_PHASER_WET]. */
    fun setPhaser(index: Int, rateBeats: Double, depth: Float, feedback: Float) = withHandle { handle ->
        if (AutomixV2Render.fx) {
            if (readout != null) readout.setPhaser(index, rateBeats, depth, feedback)
            else nativeSetPhaser(handle, index, rateBeats, depth, feedback)
        }
    }

    /**
     * Beat gate (DJM TRANS / trance gate) on [index]: [division] gate steps per beat
     * (1/16..16; 4 = sixteenth notes, 50 % duty, 2 ms / 8 ms edges), [swing] 0..0.33.
     * A negative [division] selects stutter: the first step after the depth opens is
     * captured and repeated every step. Depth = [KIND_GATE_DEPTH]. [beatSec] is only the
     * fallback when the knots are not a beat grid.
     */
    fun setGate(index: Int, beatSec: Double, division: Float, swing: Float = 0f) = withHandle { handle ->
        if (AutomixV2Render.fx) nativeSetGate(handle, index, beatSec, division, swing)
    }

    /**
     * EDM noise riser on [index]: decorrelated white noise through a rising resonant band
     * (HPF 350 Hz -> 9 kHz) over [lengthBeats], with an accelerating tremolo. Starts where
     * [KIND_RISER_LEVEL] first rises above 0; level 1 is about -20 dBFS RMS. Not under the
     * deck's gain; it fades in the last 20 ms before stopAt.
     */
    fun setRiser(index: Int, beatSec: Double, lengthBeats: Double) = withHandle { handle ->
        if (AutomixV2Render.fx) nativeSetRiser(handle, index, beatSec, lengthBeats)
    }

    /**
     * Beat-locked sidechain-style pump on [index]: ducks the deck's low band (< 120 Hz) on
     * every beat (4 ms attack, recovered by 0.6 beat) so the other deck's kick never fights
     * this bass; [fullBand] ducks the whole deck (EDM pump, -10.5 dB at depth 1). Depth = [KIND_PUMP_DEPTH].
     */
    fun setPump(index: Int, beatSec: Double, fullBand: Boolean = false) = withHandle { handle ->
        if (AutomixV2Render.fx) nativeSetPump(handle, index, beatSec, fullBand)
    }

    /**
     * Vinyl brake (DJM VINYL BRAKE) or [spinback] on [index] from mix second [startSec] over
     * [lengthSec] (brake <= 8 s, spinback <= 3 s). A varispeed read of the deck's own output:
     * pitch falls with speed and the level follows stylus velocity to exactly 0. One-shot.
     * [KIND_BRAKE] (0..1 progress) overrides the linear timing when set. A completed brake
     * does not count as an exit-gate violation.
     */
    fun setBrake(index: Int, startSec: Double, lengthSec: Double, spinback: Boolean = false) = withHandle { handle ->
        if (AutomixV2Render.fx) nativeSetBrake(handle, index, startSec, lengthSec, spinback)
    }

    /**
     * K-weighted (BS.1770-4) loudness tracking: during overlaps each deck is nudged
     * (half-way, max 1.5 dB) toward the line between the two songs' loudness, and the summed
     * bus is held on that line ("no dip / no bump", -4..+3 dB, 8 dB/s, deliberate dips over
     * 8 LU ignored). [targetLufs] is the static normalisation reference (e.g. -14): a bump may
     * not pass max(A, B, target) + 1 LU; 0 or NaN = no cap. Turns on the true-peak limiter.
     */
    fun setLoudnessMatch(enabled: Boolean, targetLufs: Float) = withHandle { handle ->
        if (readout != null) readout.setLoudnessMatch(enabled && AutomixV2Render.loudness, targetLufs)
        else nativeSetLoudnessMatch(handle, enabled && AutomixV2Render.loudness, targetLufs)
    }

    /**
     * Festival drop exemption: [exemptStartSec]..[exemptEndSec] is exempt from the
     * "no dip" upward boost (build tension), and the drop impact bar immediately
     * following allows +[dropBumpLu] LU above the ceiling.
     */
    fun setLoudnessDropWindow(exemptStartSec: Double, exemptEndSec: Double, dropBumpLu: Float) = withHandle { handle ->
        if (readout != null) readout.setLoudnessDropWindow(exemptStartSec, exemptEndSec, dropBumpLu)
        else if (AutomixV2Render.loudness) {
            nativeSetLoudnessDropWindow(handle, exemptStartSec, exemptEndSec, dropBumpLu)
        }
    }

    /** Enables the true-peak limiter with 4x oversampling and 3 ms of lookahead. */
    fun setTruePeakLimiter(enabled: Boolean) = withHandle { handle ->
        if (readout != null) readout.setTruePeakLimiter(enabled)
        else nativeSetTruePeak(handle, enabled)
    }

    fun limiterLatencyFrames(): Int = withHandle(0) { handle -> readout?.limiterLatencyFrames() ?: nativeLimiterLatencyFrames(handle) }

    /** EBU R128 short-term (3 s) loudness: [OUT], [IN] (programme, pre-fader) or [BUS] (output). -120 when unknown or off. */
    fun shortTermLufs(which: Int): Double = withHandle(-120.0) { handle -> nativeShortTermLufs(handle, which) }

    /** The bus loudness guard's gain right now, dB. */
    fun loudnessGuardDb(): Float = withHandle(0f) { handle -> nativeLoudnessGuardDb(handle) }

    // ---- M4 Part A §5 FX & 40 s capture ------------------------------------------------
    // Setup-time setters (PrepThread / MainThread). Each is a no-op on a dead handle or
    // when the fx switch is off, matching the AUTOMIX-V2(C) wrappers above.

    /** Loop seam crossfade length in ms on [index]. */
    @PrepThread
    fun setLoopSeamMs(index: Int, seamMs: Double) = withHandle { handle ->
        nativeSetLoopSeamMs(handle, index, seamMs)
    }

    /** Beat-quantised loop roll with HPF sweep, boost and optional downbeat stop. [scheduleBeats] may be null. */
    @PrepThread
    fun setLoopRollEx(
        index: Int, enabled: Boolean, rollStartSec: Double, beatSec: Double, releaseSec: Double,
        totalRollBeats: Double, hpfStartHz: Float, hpfEndHz: Float, boostDb: Float,
        stopOnDownbeat: Boolean, scheduleBeats: DoubleArray?,
    ) = withHandle { handle ->
        if (AutomixV2Render.fx) {
            nativeSetLoopRollEx(
                handle, index, enabled, rollStartSec, beatSec, releaseSec, totalRollBeats,
                hpfStartHz, hpfEndHz, boostDb, stopOnDownbeat, scheduleBeats,
            )
        }
    }

    /** Extended ping-pong echo: wet HPF/LPF and ping-pong toggle. */
    @PrepThread
    fun setEchoEx(
        index: Int, delaySeconds: Double, feedback: Float, wet: Float,
        wetHpfHz: Float, wetLpfHz: Float, pingPong: Boolean,
    ) = withHandle { handle ->
        nativeSetEchoEx(handle, index, delaySeconds, feedback, wet, wetHpfHz, wetLpfHz, pingPong)
    }

    /** Extended flanger with stereo offset. */
    @PrepThread
    fun setFlangerEx(index: Int, lfoHz: Double, depthSeconds: Double, feedback: Float, wet: Float, stereoOffsetDeg: Float) = withHandle { handle ->
        if (AutomixV2Render.fx) nativeSetFlangerEx(handle, index, lfoHz, depthSeconds, feedback, wet, stereoOffsetDeg)
    }

    /** Extended phaser with stage count and stereo offset. */
    @PrepThread
    fun setPhaserEx(index: Int, rateBeats: Double, depth: Float, feedback: Float, stages: Int, stereoOffsetDeg: Float) = withHandle { handle ->
        if (readout != null) readout.setPhaserEx(index, rateBeats, depth, feedback, stages, stereoOffsetDeg)
        else if (AutomixV2Render.fx) nativeSetPhaserEx(handle, index, rateBeats, depth, feedback, stages, stereoOffsetDeg)
    }

    /** Extended riser: noise band, level, uplifter, optional snare roll and reverse reverb. */
    @PrepThread
    fun setRiserEx(
        index: Int, beatSec: Double, lengthBeats: Double, noiseStartHz: Float, noiseEndHz: Float,
        noiseLevelPeak: Float, uplifterOctaves: Float, includeSnareRoll: Boolean,
        reverseReverbBeats: Double, startSec: Double,
    ) = withHandle { handle ->
        if (AutomixV2Render.fx) {
            nativeSetRiserEx(
                handle, index, beatSec, lengthBeats, noiseStartHz, noiseEndHz, noiseLevelPeak,
                uplifterOctaves, includeSnareRoll, reverseReverbBeats, startSec,
            )
        }
    }

    /** One-shot impact hit at [triggerMixSec]. */
    @PrepThread
    fun setImpact(index: Int, triggerMixSec: Double, peakDbfs: Float, lowThumpHz: Float, noiseBurstMs: Double) = withHandle { handle ->
        if (AutomixV2Render.fx) nativeSetImpact(handle, index, triggerMixSec, peakDbfs, lowThumpHz, noiseBurstMs)
    }

    /** Gate with separate start/end division and a time window. */
    @PrepThread
    fun setGateEx(index: Int, beatSec: Double, divStart: Float, divEnd: Float, swing: Float, startSec: Double, endSec: Double) = withHandle { handle ->
        if (AutomixV2Render.fx) nativeSetGateEx(handle, index, beatSec, divStart, divEnd, swing, startSec, endSec)
    }

    /** Vinyl brake with end rate, LPF sweep and end fade. */
    @PrepThread
    fun setBrakeEx(index: Int, startSec: Double, lengthSec: Double, endRate: Float, lpfStartHz: Float, lpfEndHz: Float, endFadeMs: Double) = withHandle { handle ->
        if (AutomixV2Render.fx) nativeSetBrakeEx(handle, index, startSec, lengthSec, endRate, lpfStartHz, lpfEndHz, endFadeMs)
    }

    /** Tape stop with wow depth/rate and LPF sweep. */
    @PrepThread
    fun setTapeStop(index: Int, startSec: Double, lengthSec: Double, wowDepth: Float, wowRateHz: Float, lpfStartHz: Float, lpfEndHz: Float, endFadeMs: Double) = withHandle { handle ->
        if (AutomixV2Render.fx) {
            nativeSetTapeStop(handle, index, startSec, lengthSec, wowDepth, wowRateHz, lpfStartHz, lpfEndHz, endFadeMs)
        }
    }

    /** Spinback (reverse varispeed) with peak reverse speed and silence gap. */
    @PrepThread
    fun setSpinback(index: Int, startSec: Double, lengthSec: Double, peakReverseSpeed: Double, silenceGapSec: Double) = withHandle { handle ->
        if (AutomixV2Render.fx) nativeSetSpinback(handle, index, startSec, lengthSec, peakReverseSpeed, silenceGapSec)
    }

    /** Filter sweep (HPF or LPF) with Q ramp over [startSec, endSec]. */
    @PrepThread
    fun setSweep(index: Int, isHighPass: Boolean, startHz: Float, endHz: Float, qStart: Float, qEnd: Float, startSec: Double, endSec: Double, exponential: Boolean) = withHandle { handle ->
        if (AutomixV2Render.fx) {
            nativeSetSweep(handle, index, isHighPass, startHz, endHz, qStart, qEnd, startSec, endSec, exponential)
        }
    }

    /** True-peak limiter ceiling in dBTP. */
    @PrepThread
    fun setTruePeakCeilingDb(ceilingDbtp: Float) = withHandle { handle ->
        if (readout != null) readout.setTruePeakCeilingDb(ceilingDbtp)
        else nativeSetTruePeakCeilingDb(handle, ceilingDbtp)
    }

    @Volatile private var bassSwapHzOverridden = false

    /** LR4 isolator low crossover for the bass swap (Hz); 150 is the legacy default, 240 is phone-speaker trim. */
    @PrepThread
    fun setBassSwapHz(hz: Float) = withHandle { handle ->
        bassSwapHzOverridden = true
        if (readout == null) nativeSetBassSwapHz(handle, hz)
    }

    /** Batch 10C: Deck-A flanger feedback cap for the output route (0.65 legacy BT, else 0.72). */
    @PrepThread
    fun setFlangerFeedbackCap(cap: Float) = withHandle { handle ->
        if (readout == null) nativeSetFlangerFeedbackCap(handle, cap)
    }

    /** Batch 8C: STEM_CAPPED surgical floor for one deck's stem gains (0 = certified). */
    @PrepThread
    fun setStemGainFloor(index: Int, floor: Float) = withHandle { handle ->
        if (readout == null) nativeSetStemGainFloor(handle, index, floor)
    }

    @PrepThread
    fun setVc108Rack(rack: Vc108RackConfig): Boolean = withHandle(false) { handle ->
        synchronized(captureSetupLock) {
            if (captureConfigurationFrozen) return@synchronized false
            val decks = listOf(rack.outgoing, rack.incoming)
            if (decks.any { deck ->
                    deck.lanes.map { it.kind }.distinct().size != deck.lanes.size || deck.lanes.any { lane ->
                        val validValues = when (lane.kind) {
                            Vc109LaneKind.FLANGER_LANE_WET -> lane.values.all { it in 0f..Vc109LaneKind.FLANGER_MAX_WET }
                            Vc109LaneKind.FLANGER_LANE_FEEDBACK -> lane.values.all { it in 0f..Vc109LaneKind.FLANGER_MAX_FEEDBACK }
                            Vc109LaneKind.FLANGER_LANE_PERIOD -> lane.values.all {
                                it in Vc109LaneKind.FLANGER_MIN_PERIOD_SEC..Vc109LaneKind.FLANGER_MAX_PERIOD_SEC
                            }
                            Vc109LaneKind.HARMONIC_RISER_LEVEL, Vc109LaneKind.VOCAL_FOREGROUND ->
                                lane.values.all { it in 0f..1f }
                            else -> lane.values.all { it in 0f..4f }
                        }
                        lane.timesSec.isEmpty() || lane.timesSec.size != lane.values.size ||
                            lane.timesSec.any { !it.isFinite() } ||
                            lane.timesSec.zipWithNext().any { (left, right) -> left > right } ||
                            !validValues
                    }
                }) return@synchronized false
            if (readout != null) return@synchronized readout.setVc108Rack(rack)
            // Phone-speaker trim: 240 Hz bass swap on PHONE, legacy 150 Hz elsewhere,
            // unless setBassSwapHz() explicitly configured this renderer.
            if (!bassSwapHzOverridden) {
                nativeSetBassSwapHz(handle, AudioOutputStatus.mixTransducerTrim().bassSwapHz)
            }
            nativeSetFlangerFeedbackCap(handle, AudioOutputStatus.mixTransducerTrim().flangerFeedbackCap)
            if (!nativeSetVc108Rack(handle, rack.beatSec, rack.vocalUnmaskAmount, rack.truePeakLimiter,
                    rack.vocalReleaseEndFrame ?: -1L, rack.unified, rack.deckBAutoTrimDb,
                    rack.postHandoverTrimGlideSec, rack.handoverFrame ?: -1L,
                    rack.dryReleaseFrame ?: -1L)) return@synchronized false
            val accepted = decks.withIndex().all { (index, config) ->
                val ramp = config.tempoRamp
                nativeSetVc108Deck(handle, index, config.bandGains?.toFloatArray(), config.filterMode.nativeId,
                    config.filterStartHz, config.filterEndHz, config.filterStartFrame, config.filterEndFrame,
                    config.filterResonance, config.echoSend, config.echoReturn, config.echoBeats, config.echoFeedback,
                    config.hallSend, config.hallReturn, config.hallFreezeFrame ?: -1L,
                    ramp?.startFrame ?: 0L, ramp?.endFrame ?: 0L, ramp?.startRate ?: 1.0,
                    ramp?.endRate ?: 1.0, ramp?.sCurve ?: true, config.pitchSemitones, config.vocalMatchDb,
                    config.riserLevel, config.riserPitchClass, config.riserStartFrame, config.riserEndFrame,
                    config.splitTimelineLoopCarry)
            }
            if (accepted) decks.forEachIndexed { index, config ->
                Vc109LaneKind.entries.forEach { kind ->
                    val lane = config.lanes.firstOrNull { it.kind == kind }
                    nativeSetEnvelope(handle, index, kind.nativeId, lane?.timesSec?.toDoubleArray() ?: doubleArrayOf(),
                        lane?.values?.toFloatArray() ?: floatArrayOf(), false)
                }
            }
            if (accepted) decks.forEachIndexed { index, config ->
                nativeSetLoopSchedule(handle, index,
                    config.loopScheduleEnds.toLongArray(), config.loopScheduleSeams.toLongArray())
            }
            accepted
        }
    }

    /**
     * vc110 Phase 3A sound design for one ClubEngine deck. Kept as an additive
     * call so the frozen [setVc108Rack] signature keeps working.
     *
     * @param riserImpactEnabled tuned 70 -> 30 Hz sub-impact on the drop
     * @param riserImpactFrame absolute mix frame of the hit; -1 falls back to riserEndFrame
     * @param muffleWarmth 0..1 depth of the +1.5 dB mid warmth on the 24 dB/oct muffle
     * @param microCrossfadeMs 5 ms equal-power loop-wrap micro-crossfade
     * @param loopStartFrame/-1 keeps the deck geometry; region samples
     */
    @PrepThread
    fun setVc110DeckSound(
        index: Int,
        riserImpactEnabled: Boolean = false,
        riserImpactFrame: Long = -1L,
        muffleWarmth: Float = 1f,
        microCrossfadeMs: Double = 5.0,
        loopStartFrame: Long = -1L,
        loopEndFrame: Long = -1L,
        loopReleaseFrame: Long = -1L,
        lowCutSkirt: Boolean = false,
    ): Boolean = withHandle(false) { handle ->
        synchronized(captureSetupLock) {
            if (captureConfigurationFrozen || index !in 0..1) return@synchronized false
            if (readout != null) {
                return@synchronized readout.setVc110DeckSound(
                    index, riserImpactEnabled, riserImpactFrame, muffleWarmth, microCrossfadeMs,
                    loopStartFrame, loopEndFrame, loopReleaseFrame,
                )
            }
            nativeSetVc110Deck(
                handle, index, riserImpactEnabled, riserImpactFrame, muffleWarmth, microCrossfadeMs,
                loopStartFrame, loopEndFrame, loopReleaseFrame, lowCutSkirt,
            )
        }
    }

    @PrepThread
    fun renderAcousticProbe(startFrame: Long, frameCount: Long): AcousticProbe? = withHandle(null) { handle ->
        synchronized(captureSetupLock) {
            if (captureConfigurationFrozen || readout != null || frameCount <= 0) return@synchronized null
            nativeRenderAcousticProbe(handle, startFrame, frameCount)?.let(AcousticProbeWindow::decodeNative)
                ?.takeIf { it.isNotEmpty() }?.let { AcousticProbe(sampleRate, it, AcousticProbeSource.NATIVE_PCM) }
        }
    }

    /**
     * [renderAcousticProbe] for a probe-only renderer that will never play. Every session build ends in
     * [prepare], which freezes capture, so the guarded probe returned null on every device mix (vc144 M6:
     * 53/53 renderAcousticProbe_null). The native probe prepares and resets itself; only a renderer that is
     * live or attached to a readout must not be probed.
     */
    @PrepThread
    internal fun renderDetachedAcousticProbe(startFrame: Long, frameCount: Long): AcousticProbe? = withHandle(null) { handle ->
        synchronized(captureSetupLock) {
            if (readout != null || frameCount <= 0) return@synchronized null
            nativeRenderAcousticProbe(handle, startFrame, frameCount)?.let(AcousticProbeWindow::decodeNative)
                ?.takeIf { it.isNotEmpty() }?.let { AcousticProbe(sampleRate, it, AcousticProbeSource.NATIVE_PCM) }
        }
    }

    /** Configures the vc105 DJ FX rack (profile, timing, pitch morph, wet levels, unmasking, 4-band isolator, optional graceful phrase release). */
    @PrepThread
    fun setVc105Rack(
        profile: String,
        beatSec: Double,
        swapSec: Double,
        endSec: Double,
        rootHz: Double,
        outPitchSemi: Double,
        inPitchSemi: Double,
        hallWet: Double,
        echoWet: Double,
        washWet: Double,
        unmaskSub: Double,
        unmaskVoc: Double,
        isolator4Band: Boolean,
        outPhaseDelayMs: Double = 0.0,
        inPhaseDelayMs: Double = 0.0,
        quarter: Boolean = false,
        graceVocalStartSec: Double = -1.0,
        graceVocalDurationSec: Double = 0.4,
        graceBackingStartSec: Double = 0.0,
        graceBackingEndSec: Double = 1.0,
        graceIncomingVocalStartSec: Double = 0.0,
        graceIncomingVocalDurationSec: Double = 0.7,
    ) = withHandle { handle ->
        if (readout != null) {
            readout.setVc105Rack(
                profile, beatSec, swapSec, endSec, rootHz, outPitchSemi, inPitchSemi,
                hallWet, echoWet, washWet, unmaskSub, unmaskVoc, isolator4Band,
                outPhaseDelayMs, inPhaseDelayMs, quarter,
                graceVocalStartSec, graceVocalDurationSec, graceBackingStartSec,
                graceBackingEndSec, graceIncomingVocalStartSec, graceIncomingVocalDurationSec,
            )
        } else {
            nativeSetVc105Rack(
                handle, profile, beatSec, swapSec, endSec, rootHz, outPitchSemi, inPitchSemi,
                hallWet, echoWet, washWet, unmaskSub, unmaskVoc, isolator4Band,
                outPhaseDelayMs, inPhaseDelayMs, quarter,
                graceVocalStartSec, graceVocalDurationSec, graceBackingStartSec,
                graceBackingEndSec, graceIncomingVocalStartSec, graceIncomingVocalDurationSec,
            )
        }
    }

    /**
     * Arms or disarms capture before [prepare]. Calls after preparation are ignored:
     * capture configuration must not race audio-thread writes to the native ring buffer.
     */
    @MainThread
    fun setCaptureEnabled(enabled: Boolean) {
        synchronized(captureSetupLock) {
            if (captureConfigurationFrozen) return
            withHandle { handle ->
                if (readout != null) readout.setCaptureEnabled(enabled)
                else nativeSetCaptureEnabled(handle, enabled)
            }
        }
    }

    /** Requests a capture freeze at the next safe render block boundary. No-op if not armed/frozen. */
    @MainThread
    fun requestCaptureFreeze() = withHandle { handle ->
        if (readout == null) nativeRequestCaptureFreeze(handle)
    }

    /** Capture snapshot status, polled by worker/controller. */
    enum class CaptureReadStatus(val nativeValue: Int) {
        UNAVAILABLE(0),
        PENDING(1),
        FROZEN(2),
        NO_DATA(3);

        companion object {
            fun fromNative(value: Int): CaptureReadStatus =
                entries.firstOrNull { it.nativeValue == value } ?: UNAVAILABLE
        }
    }

    data class CaptureSnapshotInfo(
        val status: CaptureReadStatus,
        val snapshotId: Long,
        val sampleRate: Int,
        val channels: Int,
        val firstMixFrame: Long,
        val lastMixFrame: Long,
        val frameCount: Int,
        val totalWrittenFrames: Long,
    )

    /** Polls capture snapshot metadata. Never copies sample payload. */
    @MainThread
    fun getCaptureSnapshotInfo(): CaptureSnapshotInfo = withHandle(
        CaptureSnapshotInfo(CaptureReadStatus.UNAVAILABLE, 0L, sampleRate, 2, -1L, -1L, 0, 0L),
    ) { handle ->
        if (readout != null) {
            CaptureSnapshotInfo(CaptureReadStatus.UNAVAILABLE, 0L, sampleRate, 2, -1L, -1L, 0, 0L)
        } else {
            val raw = nativeGetCaptureSnapshotInfo(handle)
            if (raw == null || raw.size < 8) {
                CaptureSnapshotInfo(CaptureReadStatus.UNAVAILABLE, 0L, sampleRate, 2, -1L, -1L, 0, 0L)
            } else {
                CaptureSnapshotInfo(
                    status = CaptureReadStatus.fromNative(raw[0].toInt()),
                    snapshotId = raw[1],
                    sampleRate = raw[2].toInt(),
                    channels = raw[3].toInt(),
                    firstMixFrame = raw[4],
                    lastMixFrame = raw[5],
                    frameCount = raw[6].toInt(),
                    totalWrittenFrames = raw[7],
                )
            }
        }
    }

    /** Frames available in frozen snapshot (0 when not frozen/empty/unavailable). */
    @MainThread
    fun capturedFrames(): Long = withHandle(0L) { handle ->
        val info = if (readout == null) nativeGetCaptureSnapshotInfo(handle) else null
        if (info != null && info.size >= 7 && info[0].toInt() == CaptureReadStatus.FROZEN.nativeValue) info[6] else 0L
    }

    /**
     * Legacy read path. Safe-refusal unless capture is frozen: returns 0 when pending/unavailable.
     * Never copies live ring data while render may still write it.
     */
    @MainThread
    fun readCapturedAudio(out: FloatArray, maxFrames: Int): Int =
        withHandle(0) { handle ->
            if (readout != null) 0 else nativeReadCapturedAudio(handle, out, maxFrames)
        }

    /**
     * Reads frozen snapshot samples into [out] (interleaved, length >= 2*maxFrames).
     * Returns frames copied, or 0 if not frozen/empty/unavailable. Does not block on render thread.
     */
    @MainThread
    fun readFrozenCapture(out: FloatArray, maxFrames: Int): Int =
        withHandle(0) { handle ->
            if (readout != null) 0 else nativeReadFrozenCapture(handle, out, maxFrames)
        }

    companion object {
        /** Allocation-free overflow-safe range check shared by render and pure-JVM tests. */
        internal fun isValidRenderRange(outputSize: Int, offset: Int, frames: Int): Boolean =
            offset >= 0 && frames > 0 && 2L * (offset.toLong() + frames.toLong()) <= outputSize.toLong()

        /** Legacy one-winner assertion seam; production uses the in-flight lifetime protocol above. */
        internal fun closeNativeHandle(handle: AtomicLong, destroy: (Long) -> Unit) {
            val owned = handle.getAndSet(0L)
            if (owned != 0L) destroy(owned)
        }

        const val OUT = 0
        const val IN = 1
        /** [shortTermLufs] index of the output bus. */
        const val BUS = 2
        const val KIND_GAIN = 0
        const val KIND_LOW_DB = 1
        const val KIND_HIGH_PASS_HZ = 2
        const val KIND_LOW_PASS_HZ = 3
        /** 0..1 into the echo. Kind 4. Shut until the envelope says otherwise. */
        const val KIND_ECHO_SEND = 4
        /** djmix24 LR4 isolator mid gain (dB). Used for vocal handoff carve. */
        const val KIND_MID_DB = 5
        /** djmix24 LR4 isolator high gain (dB). */
        const val KIND_HIGH_DB = 6
        /** djmix24 flanger wet ramp (0..1 multiplier) + tail ring. */
        const val KIND_FLANGER_WET = 7
        /** djmix24 reverb wash send (0..1). */
        const val KIND_REVERB_SEND = 8

        // AUTOMIX-V2(C) envelope kinds (native v2::Kind). Linear 0..1 unless noted.
        /** Stem gains, linear, default 1 (values up to 4 accepted). Need [setDeckStems]. */
        const val KIND_STEM_VOCALS = 9
        const val KIND_STEM_DRUMS = 10
        const val KIND_STEM_BASS = 11
        const val KIND_STEM_OTHER = 12
        /** Q multiplier (0.25..8) on the high-/low-pass (and knob) filters: resonant sweeps. */
        const val KIND_FILTER_RES = 13
        /** Phaser wet 0..1 (needs [setPhaser]). */
        const val KIND_PHASER_WET = 14
        /** Gate / stutter depth 0..1 (needs [setGate]). */
        const val KIND_GATE_DEPTH = 15
        /** Riser level 0..2 (needs [setRiser]). */
        const val KIND_RISER_LEVEL = 16
        /** Pump depth 0..1 (needs [setPump]). */
        const val KIND_PUMP_DEPTH = 17
        /** Brake progress 0..1 (needs [setBrake]). */
        const val KIND_BRAKE = 18
        /** DJM single filter knob -1 (LPF, muffle) .. 0 (flat) .. +1 (HPF); combines with the HP/LP envelopes. */
        const val KIND_FILTER_KNOB = 19
        const val KIND_LR4_LOW_GAIN = 20
        const val KIND_LR4_LOW_MID_GAIN = 21
        const val KIND_LR4_HIGH_MID_GAIN = 22
        const val KIND_LR4_AIR_GAIN = 23
        const val KIND_HARMONIC_RISER_LEVEL = 24

        // Capability bits (native v2::Capability).
        const val CAP_STEMS = 1 shl 0
        const val CAP_FILTER_RES = 1 shl 1
        const val CAP_FILTER_KNOB = 1 shl 2
        const val CAP_PHASER = 1 shl 3
        const val CAP_GATE = 1 shl 4
        const val CAP_STUTTER = 1 shl 5
        const val CAP_RISER = 1 shl 6
        const val CAP_PUMP = 1 shl 7
        const val CAP_BRAKE = 1 shl 8
        const val CAP_SPINBACK = 1 shl 9
        const val CAP_LOUDNESS = 1 shl 10
        const val CAP_TRUE_PEAK = 1 shl 11

        /**
         * What this build's renderer implements (compile-time, mirrors native
         * v2::kCapabilities). Gate moves with [v2Capabilities], which also honours the
         * runtime flags and a library that failed to load.
         */
        const val V2_CAPABILITIES: Int = (1 shl 12) - 1

        /** [V2_CAPABILITIES] as the loaded native library reports it, masked by [AutomixV2Render]; 0 if unavailable. */
        fun v2Capabilities(): Int {
            if (!available) return 0
            val native = try {
                nativeV2Capabilities()
            } catch (e: UnsatisfiedLinkError) {
                Log.w("BitChordLoopMix", "v2 renderer entry points missing", e)
                0
            }
            var caps = native and V2_CAPABILITIES
            if (!AutomixV2Render.stems) caps = caps and CAP_STEMS.inv()
            if (!AutomixV2Render.fx) {
                caps = caps and (CAP_PHASER or CAP_GATE or CAP_STUTTER or CAP_RISER or CAP_PUMP or CAP_BRAKE or CAP_SPINBACK).inv()
            }
            if (!AutomixV2Render.loudness) caps = caps and CAP_LOUDNESS.inv()
            return caps
        }

        private val STEM_SLOTS: List<Pair<StemKind, Int>> = listOf(
            StemKind.VOCALS to 0,
            StemKind.DRUMS to 1,
            StemKind.BASS to 2,
        )

        val available: Boolean = runCatching { System.loadLibrary("bitchord_loopmix") }
            .onFailure { Log.w("BitChordLoopMix", "Loop mix renderer unavailable", it) }
            .isSuccess

        @JvmStatic private external fun nativeV2Capabilities(): Int
        @JvmStatic private external fun nativeSetDeckStem(handle: Long, index: Int, kind: Int, left: FloatArray, right: FloatArray): Boolean
        @JvmStatic private external fun nativeClearDeckStems(handle: Long, index: Int)
        @JvmStatic private external fun nativeSetPhaser(handle: Long, index: Int, rateBeats: Double, depth: Float, feedback: Float)
        @JvmStatic private external fun nativeSetGate(handle: Long, index: Int, beatSec: Double, division: Float, swing: Float)
        @JvmStatic private external fun nativeSetRiser(handle: Long, index: Int, beatSec: Double, lengthBeats: Double)
        @JvmStatic private external fun nativeSetPump(handle: Long, index: Int, beatSec: Double, fullBand: Boolean)
        @JvmStatic private external fun nativeSetBrake(handle: Long, index: Int, startSec: Double, lengthSec: Double, spinback: Boolean)
        @JvmStatic private external fun nativeSetLoudnessMatch(handle: Long, enabled: Boolean, targetLufs: Float)
        @JvmStatic private external fun nativeSetLoudnessDropWindow(
            handle: Long, exemptStartSec: Double, exemptEndSec: Double, dropBumpLu: Float,
        )
        @JvmStatic private external fun nativeSetTruePeak(handle: Long, on: Boolean)
        @JvmStatic private external fun nativeLimiterLatencyFrames(handle: Long): Int
        @JvmStatic private external fun nativeShortTermLufs(handle: Long, which: Int): Double
        @JvmStatic private external fun nativeLoudnessGuardDb(handle: Long): Float
        @JvmStatic private external fun nativeCreate(sampleRate: Int): Long
        @JvmStatic private external fun nativeDestroy(handle: Long)
        @JvmStatic private external fun nativeSetDeck(
            handle: Long, index: Int, left: FloatArray, right: FloatArray, regionStart: Double,
            loopStart: Long, loopEnd: Long, releaseAt: Double, knotFrames: DoubleArray, knotPositions: DoubleArray,
            runOn: Boolean, stopAt: Double, preroll: Double, level: Float,
        )
        @JvmStatic private external fun nativeSetEnvelope(
            handle: Long, index: Int, kind: Int, times: DoubleArray, values: FloatArray, exponential: Boolean,
        )
        @JvmStatic private external fun nativeSetHighQuality(handle: Long, high: Boolean)
        @JvmStatic private external fun nativeSetEcho(handle: Long, index: Int, delaySeconds: Double, feedback: Float, wet: Float)
        @JvmStatic private external fun nativeSetIsolate(handle: Long, index: Int, on: Boolean)
        @JvmStatic private external fun nativePrepare(handle: Long)
        @JvmStatic private external fun nativeFirstFrame(handle: Long): Long
        @JvmStatic private external fun nativeRender(handle: Long, frame: Long, interleaved: FloatArray, offset: Int, frames: Int)
        @JvmStatic private external fun nativeSetFadeOut(handle: Long, index: Int, trackSeconds: Double)
        @JvmStatic private external fun nativeHeard(handle: Long, index: Int): Double
        @JvmStatic private external fun nativeSetFlanger(handle: Long, index: Int, lfoHz: Double, depthSeconds: Double, feedback: Float, wet: Float)
        @JvmStatic private external fun nativeSetLoopRoll(handle: Long, index: Int, enabled: Boolean, rollStartSec: Double, beatSec: Double, releaseSec: Double, totalRollBeats: Double)
        @JvmStatic private external fun nativeSetReverb(handle: Long, index: Int, roomSize: Float, damping: Float, wet: Float)
        @JvmStatic private external fun nativeSetSvfQ(handle: Long, index: Int, q: Float)
        @JvmStatic private external fun nativeExitGateViolations(handle: Long): Int

        // ---- M4 Part A §5 FX & 40 s capture ---------------------------------------------

        @JvmStatic private external fun nativeSetLoopSeamMs(handle: Long, index: Int, seamMs: Double)
        @JvmStatic private external fun nativeSetLoopRollEx(
            handle: Long, index: Int, enabled: Boolean, rollStartSec: Double, beatSec: Double,
            releaseSec: Double, totalRollBeats: Double, hpfStartHz: Float, hpfEndHz: Float,
            boostDb: Float, stopOnDownbeat: Boolean, scheduleBeats: DoubleArray?,
        )
        @JvmStatic private external fun nativeSetEchoEx(
            handle: Long, index: Int, delaySeconds: Double, feedback: Float, wet: Float,
            wetHpfHz: Float, wetLpfHz: Float, pingPong: Boolean,
        )
        @JvmStatic private external fun nativeSetFlangerEx(
            handle: Long, index: Int, lfoHz: Double, depthSeconds: Double, feedback: Float,
            wet: Float, stereoOffsetDeg: Float,
        )
        @JvmStatic private external fun nativeSetPhaserEx(
            handle: Long, index: Int, rateBeats: Double, depth: Float, feedback: Float,
            stages: Int, stereoOffsetDeg: Float,
        )
        @JvmStatic private external fun nativeSetRiserEx(
            handle: Long, index: Int, beatSec: Double, lengthBeats: Double, noiseStartHz: Float,
            noiseEndHz: Float, noiseLevelPeak: Float, uplifterOctaves: Float,
            includeSnareRoll: Boolean, reverseReverbBeats: Double, startSec: Double,
        )
        @JvmStatic private external fun nativeSetImpact(
            handle: Long, index: Int, triggerMixSec: Double, peakDbfs: Float,
            lowThumpHz: Float, noiseBurstMs: Double,
        )
        @JvmStatic private external fun nativeSetGateEx(
            handle: Long, index: Int, beatSec: Double, divStart: Float, divEnd: Float,
            swing: Float, startSec: Double, endSec: Double,
        )
        @JvmStatic private external fun nativeSetBrakeEx(
            handle: Long, index: Int, startSec: Double, lengthSec: Double, endRate: Float,
            lpfStartHz: Float, lpfEndHz: Float, endFadeMs: Double,
        )
        @JvmStatic private external fun nativeSetTapeStop(
            handle: Long, index: Int, startSec: Double, lengthSec: Double, wowDepth: Float,
            wowRateHz: Float, lpfStartHz: Float, lpfEndHz: Float, endFadeMs: Double,
        )
        @JvmStatic private external fun nativeSetSpinback(
            handle: Long, index: Int, startSec: Double, lengthSec: Double,
            peakReverseSpeed: Double, silenceGapSec: Double,
        )
        @JvmStatic private external fun nativeSetSweep(
            handle: Long, index: Int, isHighPass: Boolean, startHz: Float, endHz: Float,
            qStart: Float, qEnd: Float, startSec: Double, endSec: Double, exponential: Boolean,
        )
        @JvmStatic private external fun nativeSetTruePeakCeilingDb(handle: Long, ceilingDbtp: Float)
        @JvmStatic private external fun nativeSetCaptureEnabled(handle: Long, enabled: Boolean)
        @JvmStatic private external fun nativeRequestCaptureFreeze(handle: Long)
        @JvmStatic private external fun nativeGetCaptureSnapshotInfo(handle: Long): LongArray?
        @JvmStatic private external fun nativeCapturedFrames(handle: Long): Long
        @JvmStatic private external fun nativeReadCapturedAudio(
            handle: Long, outInterleaved: FloatArray, maxFrames: Int,
        ): Int
        @JvmStatic private external fun nativeReadFrozenCapture(
            handle: Long, outInterleaved: FloatArray, maxFrames: Int,
        ): Int
        fun acousticProbeProvider(
            openCandidate: (PlannerRequest, TransitionPlanV1) -> LoopMixRenderer?,
        ): AcousticProbeProvider = AcousticProbeProvider { request, plan ->
            openCandidate(request, plan)?.use { renderer ->
                // Native extends this minimum through its configured geometry,
                // landing and trim recovery using only already-decoded PCM.
                val frames = plan.overlapDurationMs * renderer.sampleRate / 1_000
                renderer.renderAcousticProbe(0, frames)
            }
        }

        @JvmStatic private external fun nativeSetBassSwapHz(handle: Long, hz: Float)
        @JvmStatic private external fun nativeSetFlangerFeedbackCap(handle: Long, cap: Float)
        @JvmStatic private external fun nativeSetStemGainFloor(handle: Long, index: Int, floor: Float)
        @JvmStatic private external fun nativeSetVc108Rack(
            handle: Long, beatSec: Double, vocalUnmaskAmount: Float, truePeakLimiter: Boolean, vocalReleaseEndFrame: Long,
            unified: Boolean, deckBAutoTrimDb: Float, postHandoverTrimGlideSec: Double, handoverFrame: Long,
            dryReleaseFrame: Long,
        ): Boolean
        @JvmStatic private external fun nativeSetVc108Deck(
            handle: Long, index: Int, bandGains: FloatArray?, filterMode: Int,
            filterStartHz: Float, filterEndHz: Float, filterStartFrame: Long, filterEndFrame: Long, filterResonance: Float,
            echoSend: Float, echoReturn: Float, echoBeats: Float, echoFeedback: Float,
            hallSend: Float, hallReturn: Float, hallFreezeFrame: Long,
            rampStartFrame: Long, rampEndFrame: Long, startRate: Double, endRate: Double, sCurve: Boolean, pitchSemitones: Float,
            vocalMatchDb: Float, riserLevel: Float, riserPitchClass: Int, riserStartFrame: Long, riserEndFrame: Long,
            splitTimelineLoopCarry: Boolean,
        ): Boolean
        @JvmStatic private external fun nativeSetVc110Deck(
            handle: Long, index: Int, riserImpactEnabled: Boolean, riserImpactFrame: Long,
            muffleWarmth: Float, microCrossfadeMs: Double,
            loopStartFrame: Long, loopEndFrame: Long, loopReleaseFrame: Long,
            lowCutSkirt: Boolean,
        ): Boolean
        @JvmStatic private external fun nativeSetLoopSchedule(
            handle: Long, index: Int, ends: LongArray, seams: LongArray,
        ): Boolean
        @JvmStatic private external fun nativeRenderAcousticProbe(handle: Long, startFrame: Long, frameCount: Long): DoubleArray?

        @JvmStatic private external fun nativeSetVc105Rack(
            handle: Long, profile: String, beatSec: Double, swapSec: Double, endSec: Double,
            rootHz: Double, outPitchSemi: Double, inPitchSemi: Double,
            hallWet: Double, echoWet: Double, washWet: Double,
            unmaskSub: Double, unmaskVoc: Double, isolator4Band: Boolean,
            outPhaseDelayMs: Double, inPhaseDelayMs: Double, quarter: Boolean,
            graceVocalStartSec: Double, graceVocalDurationSec: Double,
            graceBackingStartSec: Double, graceBackingEndSec: Double,
            graceIncomingVocalStartSec: Double, graceIncomingVocalDurationSec: Double,
        )
    }
}

/** The loop-mix renderer, under the name the rest of Automix uses for every rung on this clock. */
typealias AutomixRenderer = LoopMixRenderer

/**
 * AUTOMIX-V2(C) runtime switches for the renderer's v2 features. Every v2
 * feature is also inert until its setter or envelope is used, so with these on
 * and nothing called, the renderer is the vc80 renderer bit for bit. Turning a
 * switch off makes the matching wrappers no-ops (dry deck, no FX, no guard).
 */
object AutomixV2Render {
    @Volatile var stems: Boolean = true
    @Volatile var fx: Boolean = true
    @Volatile var loudness: Boolean = true
}

/**
 * AUTOMIX-V2(C) envelope builders for [LoopMixRenderer.setEnvelope]. Pure
 * functions; times are mix seconds, strictly increasing.
 *
 * Pick the crossfade law by how correlated the two decks are: [equalPower]
 * keeps the summed power flat for uncorrelated material (e.g. a harmonic or
 * vocal blend); for beatmatched, phase-aligned material amplitudes add, so use
 * [constantSum], usually with [bassSwap] (low band swaps fast, mids and highs
 * ride the slower fader).
 */
object LoopMixCurves {
    class Curve(val times: DoubleArray, val values: FloatArray)

    /** OUT (cos) and IN (sin) [LoopMixRenderer.KIND_GAIN] curves over [startSec, endSec]. */
    fun equalPower(startSec: Double, endSec: Double, points: Int = 17): Pair<Curve, Curve> {
        val n = points.coerceIn(2, 129)
        val end = if (endSec > startSec) endSec else startSec + 1e-3
        val t = DoubleArray(n) { startSec + (end - startSec) * it / (n - 1) }
        val out = FloatArray(n) { kotlin.math.cos(kotlin.math.PI / 2 * it / (n - 1)).toFloat() }
        val inn = FloatArray(n) { kotlin.math.sin(kotlin.math.PI / 2 * it / (n - 1)).toFloat() }
        out[n - 1] = 0f
        inn[n - 1] = 1f
        return Curve(t, out) to Curve(t.copyOf(), inn)
    }

    /** OUT (1 - u) and IN (u) [LoopMixRenderer.KIND_GAIN] curves: constant amplitude sum for beatmatched material. */
    fun constantSum(startSec: Double, endSec: Double): Pair<Curve, Curve> {
        val end = if (endSec > startSec) endSec else startSec + 1e-3
        val t = doubleArrayOf(startSec, end)
        return Curve(t, floatArrayOf(1f, 0f)) to Curve(t.copyOf(), floatArrayOf(0f, 1f))
    }

    /**
     * Bass swap on [LoopMixRenderer.KIND_LOW_DB]: OUT's low shelf falls to [killDb] while
     * IN's rises from it, over [swapSec, swapSec + lengthSec] (a quarter to one beat is a
     * DJ's swap). -26 dB is the DJM EQ floor.
     */
    fun bassSwap(swapSec: Double, lengthSec: Double, killDb: Float = -26f): Pair<Curve, Curve> {
        val len = lengthSec.coerceAtLeast(0.005)
        val kill = killDb.coerceIn(-40f, 0f)
        val t = doubleArrayOf(swapSec, swapSec + len / 2, swapSec + len)
        // Equal-power-ish in dB: OUT is already 6 dB down at the midpoint, IN is 6 dB up from the floor.
        val out = floatArrayOf(0f, -6f, kill)
        val inn = floatArrayOf(kill, -6f, 0f)
        if (kill > -6f) { out[1] = kill / 2; inn[1] = kill / 2 }
        return Curve(t, out) to Curve(t.copyOf(), inn)
    }

    /**
     * Kotlin mirror of native `v2::djmKnob`: [knob] -1..+1 -> (hpHz, lpHz, qBoost).
     * hpHz <= 20 and lpHz >= 18000 mean the filter is bypassed.
     */
    fun djmKnob(knob: Float): FloatArray {
        val k = if (knob.isNaN()) 0f else knob.coerceIn(-1f, 1f)
        val a = kotlin.math.abs(k)
        val dead = 0.04f
        if (a <= dead) return floatArrayOf(0f, 20000f, 1f)
        val c = ((a - dead) / (1f - dead)).toDouble().pow(1.4).toFloat()
        val q = 1f + 0.6f * c
        return if (k < 0f) {
            floatArrayOf(0f, (20000.0 * (150.0 / 20000.0).pow(c.toDouble())).toFloat(), q)
        } else {
            floatArrayOf((20.0 * (10000.0 / 20.0).pow(c.toDouble())).toFloat(), 20000f, q)
        }
    }

    /**
     * [LoopMixRenderer.KIND_FILTER_KNOB] muffle: the knob eases (sin^2) from 0 to -[depth]
     * over [startSec, endSec], so the low-pass closes gently and then dives. [demuffle]
     * reverses it (-depth back to 0). A positive [depth] muffles, a negative one thins
     * (high-pass). 0.7 lands the low-pass near 1.1 kHz; 0.9 near 300 Hz.
     */
    fun muffle(startSec: Double, endSec: Double, depth: Float = 0.7f, points: Int = 9, demuffle: Boolean = false): Curve {
        val n = points.coerceIn(2, 65)
        val end = if (endSec > startSec) endSec else startSec + 1e-3
        val d = depth.coerceIn(-1f, 1f)
        val t = DoubleArray(n) { startSec + (end - startSec) * it / (n - 1) }
        val v = FloatArray(n) {
            val u = it.toDouble() / (n - 1)
            val e = kotlin.math.sin(kotlin.math.PI / 2 * u).let { s -> s * s }
            val x = if (demuffle) 1.0 - e else e
            (-d * x).toFloat()
        }
        return Curve(t, v)
    }

    /** A 0 -> [peak] -> 0 send/wet envelope (phaser, gate, pump, riser): ramps of [rampSec] at both ends, held between. */
    fun window(startSec: Double, endSec: Double, peak: Float = 1f, rampSec: Double = 0.05): Curve {
        val end = if (endSec > startSec) endSec else startSec + 1e-3
        val ramp = minOf(rampSec.coerceAtLeast(1e-4), (end - startSec) * 0.45)
        return Curve(
            doubleArrayOf(startSec, startSec + ramp, end - ramp, end),
            floatArrayOf(0f, peak, peak, 0f),
        )
    }
}
