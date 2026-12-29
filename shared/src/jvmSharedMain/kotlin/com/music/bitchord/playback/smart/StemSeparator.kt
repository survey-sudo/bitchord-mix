/*
 * AUTOMIX-V2(B): StemProvider implementation - 4-stem separation with a legacy 2-stem fallback.
 *
 * Copyright (C) 2026 Kushagra Singh
 *
 * This program is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by the
 * Free Software Foundation, either version 3 of the License, or (at your
 * option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General
 * Public License for more details.
 */

package com.music.bitchord.playback.smart

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * A 4-stem network at its own sample rate. Stems come back in canonical order
 * (StemKind.ordinal: vocals, drums, bass, other), each exactly the input's length.
 */
interface StemEngine {
    /** Cache tag: identifies the weights + DSP that produced a cached region. */
    val tag: String
    val modelRate: Int
    val baseConfidence: Float
    /** Worker thread only. [shouldStop] is polled between chunks; null = unavailable or aborted. */
    fun separate(left: FloatArray, right: FloatArray, shouldStop: () -> Boolean): RawStems?
    fun release()
}

/** Model-rate stems; slots are nulled as they are consumed so peak heap stays one copy. */
class RawStems(
    val left: Array<FloatArray?>,
    val right: Array<FloatArray?>,
    /** Spectral energy of (mixture - sum of raw estimates) / mixture energy, frame by frame. Diagnostic only: see [StemSeparator]. */
    val residualRatio: Double,
)

/**
 * The legacy vocal split: (vocals, instrumental) planar pairs at the input's rate and length,
 * or null. Matches `VocalTracker.separateBothWindows` exactly, and is limited like it to one
 * ~22 s model window, which is why [StemSeparator] chunks longer regions itself.
 */
fun interface LegacyTwoStem {
    fun separate(
        left: FloatArray,
        right: FloatArray,
        rate: Double,
    ): Pair<Pair<FloatArray, FloatArray>, Pair<FloatArray, FloatArray>>?
}

/**
 * Stream B's [StemProvider]: real 4-stem separation (SCNet, or Open-Unmix x4) for a transition
 * region, cached, with a 2-stem fallback (umxhq vocals, OTHER = dry - vocals, stemCount 2) when no
 * 4-stem model is usable, and null when neither works, so the caller plays dry exactly as vc80.
 *
 * Threading: [separate] blocks for seconds (inference) and must run on the analysis worker; it
 * holds [modelLock] (share TrackAnalyzer's, so stems never run concurrently with beat/vocal
 * inference) and serialises separations internally. Called on a playback/audio thread it never
 * computes: it answers from the cache or returns null.
 *
 * Track identity: [forTrack] gives a provider bound to a track id, so prefetched regions are
 * found again by containment (see [StemCache]); the plain [separate] keys by audio fingerprint.
 */
class StemSeparator(
    /** The current 4-stem engine, or null when no model is installed/verified. Called per separation. */
    private val engine: () -> StemEngine?,
    private val legacy: LegacyTwoStem?,
    private val cache: StemCache,
    /** Planar resampler (the native windowed sinc, which floors its output length). */
    private val resample: (FloatArray, Double, Double) -> FloatArray? = { samples, from, to ->
        MelSpectrogram.resample(samples, from, to)
    },
    private val modelLock: Any = Any(),
    /** Polled between chunks: party mode, thermal, the pass being cancelled. */
    private val shouldStop: () -> Boolean = { false },
    /** Longest window the legacy path is handed at once (umxhq graph is 960 frames ~ 22.3 s). */
    private val legacyWindowSeconds: Double = 21.5,
    /** Dedicated lock for legacy 2-stem fallback (VocalTracker), independent of 4-stem [modelLock]. */
    private val legacyLock: Any = modelLock,
) : StemProvider {

    private val runLock = Any()
    @Volatile private var fourStemFailures = 0

    override fun separate(left: FloatArray, right: FloatArray, sampleRate: Int, regionStartSec: Double): StemSet? =
        separateFor(null, left, right, sampleRate, regionStartSec)

    /** A provider bound to [trackId]: hand this to the loop mix for that deck. */
    fun forTrack(trackId: String, shouldAbort: () -> Boolean = { false }): StemProvider = StemProvider { left, right, rate, start ->
        separateFor(trackId, left, right, rate, start, shouldAbort)
    }

    /** Cache-only provider for [trackId]: never computes, never blocks on inference. */
    fun cachedOnly(trackId: String, requireFourStems: Boolean = false): StemProvider = StemProvider { left, right, rate, start ->
        if (!AutomixV2Stems.enabled) null else lookup(trackId, left, right, rate, start, allowTwoStem = !requireFourStems)
            ?.takeIf { !requireFourStems || it.stemCount >= 4 }
    }

    fun lookupCached(trackId: String, left: FloatArray, right: FloatArray, rate: Int, start: Double,
        kinds: Collection<StemKind>): StemSet? = if (!AutomixV2Stems.enabled) null else
        lookup(trackId, left, right, rate, start, allowTwoStem = true, requiredKinds = kinds)

    fun mayHaveCachedStems(trackId: String, rate: Int, kinds: Collection<StemKind>): Boolean {
        if (!AutomixV2Stems.enabled) return false
        val tag = if (fourStemAllowed()) runCatching { engine()?.tag }.getOrNull() else null
        return (tag != null && cache.mayHaveWindow(trackId, tag, rate)) ||
            (kinds.none { it == StemKind.DRUMS || it == StemKind.BASS } && AutomixV2Stems.legacyFallbackEnabled &&
                cache.mayHaveWindow(trackId, LEGACY_TAG, rate))
    }

    /** Geometry-only planning hint; cachedOnly validates dry alignment before any stem is attached. */
    fun hasCachedCoverage(
        trackId: String,
        rate: Int,
        start: Double,
        end: Double,
        /** True when a cached 2-stem result must not count (a 4-stem model is installed and wanted). */
        requireFourStems: Boolean = false,
    ): Boolean {
        if (!AutomixV2Stems.enabled) return false
        val tag = if (fourStemAllowed()) runCatching { engine()?.tag }.getOrNull() else null
        return (tag != null && cache.hasCoverage(trackId, tag, rate, start, end)) ||
            (!requireFourStems && AutomixV2Stems.legacyFallbackEnabled &&
                cache.hasCoverage(trackId, LEGACY_TAG, rate, start, end))
    }

    /**
     * Rate-agnostic four-stem coverage probe for [startSec]..[endSec]: some
     * cached 4-stem region of [trackId] (any sample rate) contains the window.
     * The boundary-vocal lane asks this before decoding, when the decode rate
     * (the source rate) is not yet known, unlike [hasCachedCoverage] whose
     * caller already decoded at a known rate. Four-stem only, like
     * `cachedOnly(trackId, requireFourStems = true)`; exact reuse still
     * verifies the caller's dry samples in [lookup].
     */
    fun hasCachedFourStemCoverage(trackId: String, startSec: Double, endSec: Double): Boolean {
        if (!AutomixV2Stems.enabled || !fourStemAllowed()) return false
        val tag = runCatching { engine()?.tag }.getOrNull() ?: return false
        return cache.hasCoverageAnyRate(trackId, tag, startSec, endSec)
    }

    /**
     * Latest end (track seconds) of a cached region that contains [startSec]..[startSec] + [spanSec],
     * or null. Same model-tag rules as [hasCachedCoverage]. Lets a prefetch plan around regions an
     * earlier, differently aligned plan already separated.
     */
    fun cachedCoverageEndSec(
        trackId: String,
        rate: Int,
        startSec: Double,
        spanSec: Double,
        requireFourStems: Boolean = false,
    ): Double? {
        if (!AutomixV2Stems.enabled) return null
        val tag = if (fourStemAllowed()) runCatching { engine()?.tag }.getOrNull() else null
        val four = tag?.let { cache.coverageEndSec(trackId, it, rate, startSec, spanSec) }
        val two = if (!requireFourStems && AutomixV2Stems.legacyFallbackEnabled) {
            cache.coverageEndSec(trackId, LEGACY_TAG, rate, startSec, spanSec)
        } else null
        return if (four != null && two != null) maxOf(four, two) else four ?: two
    }

    /** Persist Stage A before SCNet starts, so cancellation can resume from the vocal split. */
    fun cacheVocalResidual(trackId: String, stems: StemSet, left: FloatArray, right: FloatArray) {
        if (AutomixV2Stems.enabled && stems.stemCount == 2) cache.put(trackId, LEGACY_TAG, stems, left, right)
    }

    /**
     * Separates ahead of time (e.g. the incoming track's intro while the outgoing one still plays)
     * so the later [forTrack] call is a cache hit. Same blocking contract as [separate].
     */
    fun prefetch(trackId: String, left: FloatArray, right: FloatArray, sampleRate: Int, regionStartSec: Double): Boolean =
        separateFor(trackId, left, right, sampleRate, regionStartSec) != null

    /** Drops memory caches and open sessions (onTrimMemory). */
    fun trim() {
        cache.clearMemory()
        runCatching { engine()?.release() }
    }

    fun separateFor(
        trackId: String?,
        left: FloatArray,
        right: FloatArray,
        sampleRate: Int,
        regionStartSec: Double,
        shouldAbort: () -> Boolean = { false },
    ): StemSet? {
        if (!AutomixV2Stems.enabled) return null
        if (left.isEmpty() || left.size != right.size || sampleRate <= 0) return null
        if (left.size > AutomixV2Stems.maxRegionSeconds * sampleRate) {
            AnalysisLog.warn("stem region of ${left.size / sampleRate.toDouble()} s exceeds the ${AutomixV2Stems.maxRegionSeconds} s cap")
            return null
        }
        val id = trackId ?: ("fp:" + java.lang.Long.toHexString(StemMath.fingerprint(left, right)))
        lookup(id, left, right, sampleRate, regionStartSec)?.let { return it }
        if (onPlaybackThread()) return null
        // A stop request is sticky for this separation. A preempted ORT chunk returns null through the
        // engine, and [compute] asks again whether that was a stop or a failure: a cause that clears
        // in between (an analysis blip) must not be recorded as a 4-stem failure.
        val stopLatched = java.util.concurrent.atomic.AtomicBoolean(false)
        val stopCheck: () -> Boolean = {
            if (!stopLatched.get() && (shouldStop() || shouldAbort())) stopLatched.set(true)
            stopLatched.get()
        }
        if (stopCheck()) return null
        return runCatching { compute(id, left, right, sampleRate, regionStartSec, stopCheck) }
            .onFailure { AnalysisLog.warn("stem separation failed", it) }
            .getOrNull()
    }

    /** False once the 4-stem model has genuinely failed [MAX_FOUR_STEM_FAILURES] times (yields do not count). */
    fun fourStemAllowed(): Boolean =
        AutomixV2Stems.fourStemEnabled && fourStemFailures < MAX_FOUR_STEM_FAILURES

    private fun lookup(id: String, left: FloatArray, right: FloatArray, rate: Int, start: Double, allowTwoStem: Boolean = false,
        requiredKinds: Collection<StemKind> = emptyList()): StemSet? {
        if (fourStemAllowed()) {
            val tag = runCatching { engine()?.tag }.getOrNull()
            if (tag != null) {
                cache.lookup(id, tag, left, right, rate, start, requiredKinds)?.let { return it }
                // A 4-stem model is installed: a cached 2-stem result is not good enough to skip it.
                if (!allowTwoStem) return null
            }
        }
        if (!AutomixV2Stems.legacyFallbackEnabled) return null
        return cache.lookup(id, LEGACY_TAG, left, right, rate, start, requiredKinds)
    }

    private fun compute(
        id: String,
        left: FloatArray,
        right: FloatArray,
        rate: Int,
        start: Double,
        stopCheck: () -> Boolean,
    ): StemSet? {
        synchronized(runLock) {
            // Another worker may have produced it while this one waited.
            lookup(id, left, right, rate, start)?.let { return it }
            if (stopCheck()) return null
            val active = if (fourStemAllowed()) engine() else null
            if (active != null) {
                val four = fourStem(active, left, right, rate, start, stopCheck)
                if (four != null) {
                    fourStemFailures = 0
                    // Deliberate: a job that finished its native work caches its stems
                    // under its own asset/window key even if abort landed meanwhile —
                    // the result is valid for that key and dry-probe-checked on lookup.
                    // Publishing to the *caller* is a separate decision: callers re-check
                    // abort/generation before any stem-ready callback or resume.
                    cache.put(id, active.tag, four, left, right)
                    cache.remove(id, LEGACY_TAG, four)
                    return four
                }
                if (stopCheck()) return null
                fourStemFailures++
                // Once 4-stem is latched off SCNet is no longer the resolved model, so the Stage A refusal
                // lifts for good (the old fallback also left it cleared in exactly this case).
                if (!fourStemAllowed()) AutomixV2Stems.qualityStemModelReady = false
                AnalysisLog.warn("4-stem separation failed ($fourStemFailures); trying the 2-stem fallback")
            }
            if (!AutomixV2Stems.legacyFallbackEnabled || stopCheck()) return null
            // Stage A is refused while SCNet is the resolved model. This fallback is the one caller that
            // may still open vocals_umxhq, and it says so on its own call (the `legacy` splitter opts in
            // when it opens the session), so no process-wide flag is ever dropped for other threads.
            val two = twoStem(left, right, rate, start, stopCheck) ?: return null
            cache.put(id, LEGACY_TAG, two, left, right)
            return two
        }
    }

    // --- 4 stems ----------------------------------------------------------------------------

    private fun fourStem(
        active: StemEngine,
        left: FloatArray,
        right: FloatArray,
        rate: Int,
        start: Double,
        stopCheck: () -> Boolean,
    ): StemSet? {
        val modelRate = active.modelRate.toDouble()
        val sameRate = abs(rate - modelRate) < 0.5
        val modelLeft = if (sameRate) left else resample(left, rate.toDouble(), modelRate) ?: return null
        val modelRight = if (sameRate) right else resample(right, rate.toDouble(), modelRate) ?: return null
        if (modelLeft.isEmpty() || modelLeft.size != modelRight.size) return null
        val raw = synchronized(modelLock) {
            if (stopCheck()) null else active.separate(modelLeft, modelRight, stopCheck)
        } ?: return null

        val n = left.size
        val outLeft = HashMap<StemKind, FloatArray>(8)
        val outRight = HashMap<StemKind, FloatArray>(8)
        for (kind in StemKind.values()) {
            val k = kind.ordinal
            val l = raw.left.getOrNull(k) ?: return null
            val r = raw.right.getOrNull(k) ?: return null
            raw.left[k] = null
            raw.right[k] = null
            outLeft[kind] = backToRegion(l, modelRate, rate, n, sameRate) ?: return null
            outRight[kind] = backToRegion(r, modelRate, rate, n, sameRate) ?: return null
        }
        val otherLeft = outLeft.getValue(StemKind.OTHER)
        val otherRight = outRight.getValue(StemKind.OTHER)
        if (!allFinite(outLeft.values) || !allFinite(outRight.values)) {
            AnalysisLog.warn("stem network produced non-finite samples; discarding")
            return null
        }
        val residualLeft = StemMath.foldResidualIntoOther(
            left, outLeft[StemKind.VOCALS], outLeft[StemKind.DRUMS], outLeft[StemKind.BASS], otherLeft,
        )
        val residualRight = StemMath.foldResidualIntoOther(
            right, outRight[StemKind.VOCALS], outRight[StemKind.DRUMS], outRight[StemKind.BASS], otherRight,
        )
        // Judged on the audio, not on the network's spectra ([RawStems.residualRatio]). SCNet's frames come out
        // shaped like a Hann window: they sum to the song once overlapped (error 0.0004-0.002 on real songs), yet
        // frame by frame they differ from its rectangular analysis by 0.88, which rejected every good separation.
        val residual = 0.5 * (residualLeft + residualRight)
        val confidence = confidenceFor(active.baseConfidence, residual)
        return StemSet(
            sampleRate = rate,
            frames = n,
            regionStartSec = start,
            left = outLeft,
            right = outRight,
            stemCount = 4,
            confidence = confidence,
            residualRatio = residual,
        )
    }

    /**
     * Model-rate stem -> region rate and exact region length. The resampler floors its length,
     * so the round trip may lose up to ceil(rate/modelRate) + 1 tail samples; those are zero here
     * and OTHER's residual fold restores them from the dry. Anything further off is malformed.
     */
    private fun backToRegion(stem: FloatArray, modelRate: Double, rate: Int, frames: Int, sameRate: Boolean): FloatArray? {
        val back = if (sameRate) stem else resample(stem, modelRate, rate.toDouble()) ?: return null
        if (back.size == frames) return back
        val slack = ceil(rate / modelRate).toInt() + 1
        if (abs(back.size - frames) > slack) return null
        return back.copyOf(frames)
    }

    // --- 2 stems (legacy) -------------------------------------------------------------------

    private fun twoStem(
        left: FloatArray,
        right: FloatArray,
        rate: Int,
        start: Double,
        stopCheck: () -> Boolean,
    ): StemSet? {
        val split = legacy ?: return null
        val n = left.size
        val window = floor(legacyWindowSeconds * rate).toInt().coerceAtLeast(1)
        // ~1.5 s crossfades between windows; a region that fits is one window, no seams.
        val (vocalLeft, vocalRight) = StemMath.crossfadedWindows(n, window, rate, stopCheck) { from, length ->
            val pieceLeft = left.copyOfRange(from, from + length)
            val pieceRight = right.copyOfRange(from, from + length)
            synchronized(legacyLock) {
                if (stopCheck()) null else split.separate(pieceLeft, pieceRight, rate.toDouble())
            }?.first
        } ?: return null
        if (!allFinite(listOf(vocalLeft, vocalRight))) return null
        val otherLeft = FloatArray(n)
        val otherRight = FloatArray(n)
        StemMath.foldResidualIntoOther(left, vocalLeft, null, null, otherLeft)
        StemMath.foldResidualIntoOther(right, vocalRight, null, null, otherRight)
        return StemSet(
            sampleRate = rate,
            frames = n,
            regionStartSec = start,
            left = mapOf(StemKind.VOCALS to vocalLeft, StemKind.OTHER to otherLeft),
            right = mapOf(StemKind.VOCALS to vocalRight, StemKind.OTHER to otherRight),
            stemCount = 2,
            confidence = LEGACY_CONFIDENCE,
            // 2-stem umxhq defines OTHER := dry - VOCALS directly (no separate OTHER estimate).
            residualRatio = 0.0,
        )
    }

    private fun allFinite(arrays: Collection<FloatArray>): Boolean {
        for (array in arrays) {
            for (value in array) if (!value.isFinite()) return false
        }
        return true
    }

    private fun onPlaybackThread(): Boolean {
        val name = Thread.currentThread().name
        return name.startsWith("ExoPlayer:Playback") || name.contains("AudioTrack") || name.startsWith("AAudio")
    }

    companion object {
        const val LEGACY_TAG = "umxhq2"
        const val LEGACY_CONFIDENCE = 0.5f
        private const val MAX_FOUR_STEM_FAILURES = 3

        /**
         * Network confidence scaled down when its raw estimates did not add up to the mixture
         * (spectral residual) or the time-domain fold had to move a lot of energy into OTHER.
         */
        internal fun confidenceFor(base: Float, residual: Double): Float {
            val factor = (1.0 - 2.0 * sqrt(residual.coerceAtLeast(0.0))).coerceIn(0.3, 1.0)
            return (base * factor).toFloat()
        }
    }
}
