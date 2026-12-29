/*
 * AUTOMIX-V2(B): ONNX Runtime engine for 4-stem networks (SCNet / Open-Unmix x4).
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

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The native DSP around a stem network (native/analyzer/stem_dsp.h), implemented on Android by
 * `StemNative` (app module, JNI into libbitchord_analysis). An interface so this shared engine
 * does not depend on the app module, and so the desktop build can simply have none.
 *
 * Buffers from [allocate] are native memory exposed as direct ByteBuffers; they must be released
 * with [free] exactly once. Stems are in canonical order (StemKind.ordinal).
 */
interface StemDsp {
    val available: Boolean
    fun createJob(
        left: FloatArray,
        right: FloatArray,
        layout: Int,
        frames: Int,
        segmentSamples: Int,
        minOverlap: Double,
        postFilter: Int,
        normalize: Boolean,
    ): Long
    fun destroyJob(job: Long)
    fun chunkCount(job: Long): Int
    fun inputFloats(job: Long): Int
    fun outputFloats(job: Long): Int
    fun outputBuffers(job: Long): Int
    fun prepareChunk(job: Long, index: Int, input: ByteBuffer): Boolean
    fun consumeChunk(
        job: Long,
        index: Int,
        input: ByteBuffer,
        out0: ByteBuffer?,
        out1: ByteBuffer?,
        out2: ByteBuffer?,
        out3: ByteBuffer?,
    ): Boolean
    /** Frames [from, to) of the output, in order; the whole chunk counts only after its last frame. Needs [POST_DIRECT]. */
    fun consumeFrames(job: Long, index: Int, from: Int, to: Int, output: ByteBuffer): Boolean = false
    fun residualRatio(job: Long): Double
    fun copyStem(job: Long, stem: Int, channel: Int, out: FloatArray): Boolean
    fun allocate(floats: Int): ByteBuffer?
    fun free(buffer: ByteBuffer)

    companion object {
        const val POST_DIRECT = 0
        const val POST_WIENER_EM1 = 1
        const val BINS = 2049
    }
}

/**
 * Runs one [StemModelSpec] through ONNX Runtime, chunk by chunk, on the calling (worker) thread.
 *
 * Sessions open through [NpuSession.open] (Stream A owns that path): CPU unless
 * [AutomixV2Stems.allowNpu] and the vendor allow QNN, with each model file getting its own QNN
 * context-cache directory. Tensors stay in native memory and outputs are written in place
 * (ORT pinned outputs), so a 30 s region never puts the 62 MB SCNet output on the Java heap.
 */
class OrtStemEngine(
    private val spec: StemModelSpec,
    private val files: List<File>,
    private val dsp: StemDsp,
    private val inferenceThreads: () -> Int,
    private val npuConfig: () -> NpuSupport.NpuConfig = { NpuSupport.NpuConfig() },
    private val npuVendor: () -> NpuSupport.Vendor = { NpuSupport.Vendor.NONE },
    private val npuBackendPath: () -> String? = { null },
    private val npuCacheDir: () -> File? = { null },
    /** The file to open for a verified model, for example its low-memory form. Called where the session opens. */
    private val openPath: (File) -> String = { it.absolutePath },
    /** The staged form of a verified model ([StagedStemModel]), or null to run it whole. */
    private val stagedPath: (File) -> String? = { null },
) : StemEngine {

    override val tag: String get() = spec.cacheTag
    override val modelRate: Int get() = MODEL_RATE
    override val baseConfidence: Float get() = spec.baseConfidence

    private val lock = Any()
    @Volatile private var sessions: List<OrtSession>? = null
    private var inFlight = 0
    @Volatile private var releasePending = false
    private var idleClose: ScheduledFuture<*>? = null
    private var parked: ParkedJob? = null

    /** The separation a stop interrupted, or null. Resumed when the same audio is asked for again. */
    val resumable: ParkedJob? get() = synchronized(lock) { parked }

    /** Keeps [stopped] for a later call in place of an older one, for [PARK_MS] at most. */
    private fun park(stopped: ParkedJob) {
        val old = synchronized(lock) { parked.also { parked = stopped } }
        old?.let { dsp.destroyJob(it.job) }
        idleScheduler.schedule({ takeParked { it === stopped }?.let { dsp.destroyJob(it.job) } }, PARK_MS, TimeUnit.MILLISECONDS)
    }

    /** Whoever takes it owns the native job. */
    private fun takeParked(wanted: (ParkedJob) -> Boolean): ParkedJob? = synchronized(lock) {
        parked?.takeIf(wanted)?.also { parked = null }
    }

    /**
     * Stem inference must never compete with the audio callback (Wave 5 cbMax):
     * lower this thread to THREAD_PRIORITY_BACKGROUND before any ORT session
     * is created or run, so ORT's intra-op pool inherits +10 instead of 0,
     * then restore the caller's priority. Reflective like
     * SharedSpectrogramInference (this module has no Android dependency).
     */
    private fun lowerToBackgroundPriority(): Int? = runCatching {
        val process = Class.forName("android.os.Process")
        val myTid = process.getMethod("myTid").invoke(null) as Int
        val previous = process.getMethod("getThreadPriority", Int::class.javaPrimitiveType).invoke(null, myTid) as Int
        process.getMethod("setThreadPriority", Int::class.javaPrimitiveType).invoke(null, 10)
        previous
    }.getOrNull()

    private fun restoreThreadPriority(previous: Int?) {
        if (previous == null) return
        runCatching {
            Class.forName("android.os.Process")
                .getMethod("setThreadPriority", Int::class.javaPrimitiveType)
                .invoke(null, previous)
        }
    }

    /** QA-only native-heap snapshot (KiB); reflective like [lowerToBackgroundPriority] so this
     *  shared module gains no Android dependency. Returns -1 off Android. */
    private fun qaNativeHeapKb(): Long = runCatching {
        val debug = Class.forName("android.os.Debug")
        (debug.getMethod("getNativeHeapAllocatedSize").invoke(null) as Long) / 1024L
    }.getOrDefault(-1L)

    override fun separate(left: FloatArray, right: FloatArray, shouldStop: () -> Boolean): RawStems? {
        val previous = lowerToBackgroundPriority()
        try {
            return separateInternal(left, right, shouldStop)
        } finally {
            restoreThreadPriority(previous)
        }
    }

    private fun separateInternal(left: FloatArray, right: FloatArray, shouldStop: () -> Boolean): RawStems? {
        if (shouldStop() || releasePending || Thread.currentThread().isInterrupted ||
            !dsp.available || left.isEmpty() || left.size != right.size) return null
        val staged = stagedModel()
        val active = if (staged != null) { synchronized(lock) { releasePending = false; inFlight++ }; emptyList() }
            else acquireSessions() ?: return null
        val post = when (spec.layout) {
            StemLayout.SCNET_CAC -> if (AutomixV2Stems.scnetWiener) StemDsp.POST_WIENER_EM1 else StemDsp.POST_DIRECT
            StemLayout.UMX_MAGNITUDE -> if (AutomixV2Stems.umxWiener) StemDsp.POST_WIENER_EM1 else StemDsp.POST_DIRECT
        }
        val started = System.currentTimeMillis()
        var job = 0L
        var qaNativeBeforeCreateKb = -1L
        var qaNativeAfterCreateKb = -1L
        var input: ByteBuffer? = null
        val outputs = arrayOfNulls<ByteBuffer>(4)
        try {
            if (shouldStop() || releasePending || Thread.currentThread().isInterrupted) return null
            qaNativeBeforeCreateKb = qaNativeHeapKb()
            val audio = if (staged != null) fingerprint(left, right) else 0L
            val resumed = if (staged != null) takeParked { it.audio == audio && it.frames == left.size } else null
            job = resumed?.job ?: dsp.createJob(
                left, right, spec.layout.native, spec.frames, spec.segmentSamples,
                AutomixV2Stems.minChunkOverlap, post, spec.normalize,
            )
            if (job == 0L) {
                AnalysisLog.warn("stem job refused (${spec.id}, ${left.size} frames)")
                return null
            }
            qaNativeAfterCreateKb = qaNativeHeapKb()
            val chunks = dsp.chunkCount(job)
            if (chunks < 0) return null
            if (staged != null) {
                val workers = stemWorkerThreads(inferenceThreads())
                val stop = { shouldStop() || releasePending || Thread.currentThread().isInterrupted }
                if (resumed != null) AnalysisLog.warn("stem job resumed after ${resumed.chunks}/$chunks chunks (${spec.id})")
                for (index in (resumed?.chunks ?: 0) until chunks) {
                    val chunkStarted = System.currentTimeMillis()
                    var begunOutput = false
                    val done = staged.run(workers, dsp, stop, { dsp.prepareChunk(job, index, it) }) { from, to, output ->
                        begunOutput = true
                        dsp.consumeFrames(job, index, from, to, output)
                    }
                    if (!done) {
                        // The finished chunks are 20 s of work each: keep them for the next call. Not once this
                        // chunk's own output has begun to be added, which cannot be taken back.
                        if (index > 0 && !begunOutput && !releasePending && stop()) {
                            park(ParkedJob(job, index, left.size, audio))
                            job = 0L
                        }
                        return null
                    }
                    AnalysisLog.warn("stem chunk ${index + 1}/$chunks (${spec.id}, staged) in ${System.currentTimeMillis() - chunkStarted}ms")
                }
            } else if (chunks > 0) {
                val inFloats = dsp.inputFloats(job)
                val outFloats = dsp.outputFloats(job)
                val buffers = dsp.outputBuffers(job)
                if (inFloats <= 0 || outFloats <= 0 || buffers != active.size || buffers > 4) return null
                val cell = StemDsp.BINS.toLong() * spec.frames
                val inShape = longArrayOf(1, inFloats / cell, StemDsp.BINS.toLong(), spec.frames.toLong())
                val outShape = longArrayOf(1, outFloats / cell, StemDsp.BINS.toLong(), spec.frames.toLong())
                val inBuffer = dsp.allocate(inFloats)?.order(ByteOrder.nativeOrder()) ?: return null
                input = inBuffer
                for (b in 0 until buffers) {
                    outputs[b] = dsp.allocate(outFloats)?.order(ByteOrder.nativeOrder()) ?: return null
                }
                val environment = OrtEnvironment.getEnvironment()
                for (index in 0 until chunks) {
                    AudioCriticalWindow.awaitIfCritical { shouldStop() || releasePending }
                    if (shouldStop() || releasePending || Thread.currentThread().isInterrupted) return null
                    val chunkStarted = System.currentTimeMillis()
                    if (!dsp.prepareChunk(job, index, inBuffer)) return null
                    // A fresh FloatBuffer view per tensor (see VocalTracker on Android's
                    // missing covariant Buffer overrides): never rewind/position a view.
                    OnnxTensor.createTensor(environment, inBuffer.asFloatBuffer(), inShape).use { tensor ->
                        for (b in 0 until buffers) {
                            AudioCriticalWindow.awaitIfCritical { shouldStop() || releasePending }
                            if (shouldStop() || releasePending || Thread.currentThread().isInterrupted) return null
                            if (!runInto(environment, active[b], tensor, outputs[b]!!, outShape, outFloats, arenaShrinkageEntry(files[b].name)) { shouldStop() || releasePending }) return null
                        }
                    }
                    // Native inference has now returned and closed its tensors. A superseded
                    // pass can skip costly postprocessing without freeing a live native owner.
                    if (shouldStop() || releasePending || Thread.currentThread().isInterrupted) return null
                    if (!dsp.consumeChunk(job, index, inBuffer, outputs[0], outputs[1], outputs[2], outputs[3])) return null
                    AnalysisLog.warn("stem chunk ${index + 1}/$chunks (${spec.id}) in ${System.currentTimeMillis() - chunkStarted}ms")
                }
            }
            val n = left.size
            val outLeft = arrayOfNulls<FloatArray>(4)
            val outRight = arrayOfNulls<FloatArray>(4)
            for (stem in 0 until 4) {
                // Copying takes milliseconds; a staged job is not thrown away for a stop this late.
                if (staged == null && (shouldStop() || Thread.currentThread().isInterrupted) || releasePending) return null
                val l = FloatArray(n)
                val r = FloatArray(n)
                if (!dsp.copyStem(job, stem, 0, l) || !dsp.copyStem(job, stem, 1, r)) return null
                outLeft[stem] = l
                outRight[stem] = r
            }
            AnalysisLog.warn("stems ${spec.id}: $chunks chunk(s), ${n} frames in ${System.currentTimeMillis() - started}ms")
            return RawStems(outLeft, outRight, dsp.residualRatio(job))
        } catch (failure: Throwable) {
            AnalysisLog.warn("stem inference failed (${spec.id})", failure)
            return null
        } finally {
            if (job != 0L) dsp.destroyJob(job)
            input?.let { dsp.free(it) }
            for (buffer in outputs) buffer?.let { dsp.free(it) }
            if (job != 0L) {
                runCatching {
                    AnalysisLog.warn(
                        "stemjob ${spec.id} job=$job frames=${left.size} durMs=${System.currentTimeMillis() - started} " +
                            "t=${System.currentTimeMillis()} nativeBeforeKb=$qaNativeBeforeCreateKb " +
                            "nativeAfterCreateKb=$qaNativeAfterCreateKb nativeAfterDestroyKb=${qaNativeHeapKb()}",
                    )
                }
            }
            releaseInFlight(closeAfterUse = AutomixV2Stems.releaseSessionsAfterUse)
        }
    }

    /**
     * Runs [session] writing straight into [output] (pinned output). Falls back to ORT-allocated
     * output plus one copy only when the pinned run throws and the heap can take the copy.
     */
    private fun runInto(
        environment: OrtEnvironment,
        session: OrtSession,
        input: OnnxTensor,
        output: ByteBuffer,
        shape: LongArray,
        floats: Int,
        arenaShrinkage: Pair<String, String>?,
        isCancelled: () -> Boolean,
    ): Boolean {
        val inName = session.inputNames.first()
        val outName = session.outputNames.first()
        val preempted = AtomicBoolean(false)
        val pinnedFailure = OnnxTensor.createTensor(environment, output.asFloatBuffer(), shape).use { target ->
            runCatching {
                OrtSession.RunOptions().use { options ->
                    // Shrink the CPU arena after each chunk (arena sessions only; stem
                    // sessions run arena-off, see arenaShrinkageEntry).
                    arenaShrinkage?.let { options.addRunConfigEntry(it.first, it.second) }
                    // One SCNet chunk is a single 12-22 s native call that polls nothing, so a stop
                    // raised during it would otherwise wait the whole chunk out. Terminating the run
                    // hands the cores back within one graph node; the partial chunk is discarded.
                    preemptibleRun(
                        isCancelled = isCancelled,
                        terminate = { preempted.set(true); options.setTerminate(true) },
                    ) {
                        session.run(mapOf(inName to input), emptySet(), mapOf(outName to target), options).close()
                    }
                }
            }.exceptionOrNull()
        } ?: return true
        if (preempted.get() || isCancelled()) {
            if (preempted.get()) AnalysisLog.warn("stem chunk preempted (${spec.id}): the cores go back to the stop request")
            return false
        }
        val runtime = Runtime.getRuntime()
        val headroom = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        if (headroom < floats.toLong() * 4L * 2L) {
            AnalysisLog.warn("pinned stem output failed and heap too small to copy", pinnedFailure)
            return false
        }
        AnalysisLog.warn("pinned stem output failed; copying output", pinnedFailure)
        AudioCriticalWindow.awaitIfCritical(isCancelled)
        if (isCancelled() || Thread.currentThread().isInterrupted) return false
        OrtSession.RunOptions().use { options ->
            arenaShrinkage?.let { options.addRunConfigEntry(it.first, it.second) }
            session.run(mapOf(inName to input), options).use { result ->
                val tensor = result.get(0) as? OnnxTensor ?: return false
                val source = tensor.floatBuffer
                val destination = output.asFloatBuffer()
                if (source.remaining() != destination.remaining()) return false
                destination.put(source)
            }
        }
        return true
    }

    /** The staged model when this device has it and the output is used frame by frame (the Wiener filter needs it whole). */
    private fun stagedModel(): StagedStemModel? {
        if (spec.layout != StemLayout.SCNET_CAC || AutomixV2Stems.scnetWiener || AutomixV2Stems.allowNpu) return null
        val path = runCatching { stagedPath(files.single()) }.getOrNull() ?: return null
        return runCatching { StagedStemModel(File(path)) }
            .onFailure { AnalysisLog.warn("staged stem model unreadable", it) }.getOrNull()
    }

    private fun acquireSessions(): List<OrtSession>? {
        synchronized(lock) {
            sessions?.let { existing ->
                cancelIdleCloseLocked()
                inFlight++
                return existing
            }
            val opened = ArrayList<OrtSession>(files.size)
            val workers = stemWorkerThreads(inferenceThreads())
            try {
                for ((index, file) in files.withIndex()) {
                    val vendor = if (AutomixV2Stems.allowNpu) npuVendor() else NpuSupport.Vendor.NONE
                    // NpuSession caches its QNN context as <cacheDir>/ctx.onnx: one dir per graph.
                    val cache = npuCacheDir()?.let { File(it, "stems_${spec.cacheTag}_$index").apply { mkdirs() } }
                    val session = NpuSession.open(
                        openPath(file), workers, npuConfig(), vendor, npuBackendPath(), cache,
                        legacyVocalOk = true,
                    )
                    opened += session
                    if (!shapeMatches(session)) {
                        throw IllegalStateException("unexpected tensor shape in ${file.name}")
                    }
                }
            } catch (failure: Throwable) {
                AnalysisLog.warn("stem model unavailable (${spec.id})", failure)
                for (session in opened) runCatching { NpuSession.close(session) }
                return null
            }
            sessions = opened
            releasePending = false
            inFlight++
            return opened
        }
    }

    private fun releaseInFlight(closeAfterUse: Boolean) {
        val toClose: List<OrtSession>? = synchronized(lock) {
            if (inFlight > 0) inFlight--
            if (inFlight == 0 && (releasePending || closeAfterUse)) {
                cancelIdleCloseLocked()
                val active = sessions
                sessions = null
                releasePending = false
                active
            } else if (inFlight == 0 && sessions != null) {
                armIdleCloseLocked()
                null
            } else {
                null
            }
        }
        toClose?.forEach { runCatching { NpuSession.close(it) } }
    }

    private fun armIdleCloseLocked() {
        cancelIdleCloseLocked()
        val delay = AutomixV2Stems.sessionIdleMillis.coerceAtLeast(1L)
        idleClose = idleScheduler.schedule({
            val closing = synchronized(lock) {
                if (inFlight > 0 || releasePending) return@synchronized null
                val active = sessions
                sessions = null
                idleClose = null
                active
            }
            closing?.forEach { runCatching { NpuSession.close(it) } }
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun cancelIdleCloseLocked() {
        idleClose?.cancel(false)
        idleClose = null
    }

    /** The graph must have this spec's static [1, *, 2049, frames] input. */
    private fun shapeMatches(session: OrtSession): Boolean {
        val info = session.inputInfo.values.firstOrNull()?.info as? TensorInfo ?: return false
        val shape = info.shape
        return shape.size == 4 && shape[2] == StemDsp.BINS.toLong() && shape[3] == spec.frames.toLong()
    }

    override fun release() {
        takeParked { true }?.let { dsp.destroyJob(it.job) }
        val toClose: List<OrtSession>? = synchronized(lock) {
            cancelIdleCloseLocked()
            if (inFlight > 0) {
                // Defer native OrtSession.close() until active OrtSession.run() finishes;
                // closing mid-run triggers FORTIFY pthread_mutex_lock on a destroyed mutex (SIGABRT).
                releasePending = true
                null
            } else {
                val active = sessions
                sessions = null
                releasePending = false
                active
            }
        }
        toClose?.forEach { runCatching { NpuSession.close(it) } }
    }

    companion object {
        const val MODEL_RATE = 44_100

        /** Longer than a mix takes from commit to handover plus the planning after it. */
        private const val PARK_MS = 180_000L

        private fun fingerprint(left: FloatArray, right: FloatArray): Long {
            var h = 1L
            for (i in left.indices) h = (h * 31 + left[i].toRawBits()) * 31 + right[i].toRawBits()
            return h
        }

        private val idleScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "BitChord-stem-idle").apply { isDaemon = true }
        }

        private val preemptScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "BitChord-stem-preempt").apply { isDaemon = true }
        }

        /** How often a running chunk looks for a stop request. A node finishes well within this. */
        internal const val PREEMPT_POLL_MS = 100L

        /**
         * Runs [body], and calls [terminate] once if [isCancelled] turns true while it is still running.
         * [terminate] must make the blocked call return (for ORT, `RunOptions.setTerminate`). The check
         * rides one shared timer thread, so a chunk costs no thread of its own.
         */
        internal fun <T> preemptibleRun(
            isCancelled: () -> Boolean,
            terminate: () -> Unit,
            pollMs: Long = PREEMPT_POLL_MS,
            body: () -> T,
        ): T {
            val gate = Any()
            var finished = false
            var fired = false
            val watch = preemptScheduler.scheduleWithFixedDelay({
                if (!fired && runCatching(isCancelled).getOrDefault(false)) synchronized(gate) {
                    // Under the gate so [terminate] can never run once the call has returned and its
                    // RunOptions are being closed.
                    if (!finished && !fired) {
                        fired = true
                        runCatching(terminate)
                    }
                }
            }, pollMs, pollMs, TimeUnit.MILLISECONDS)
            try {
                return body()
            } finally {
                watch.cancel(false)
                synchronized(gate) { finished = true }
            }
        }

        /**
         * SCNet workers. A caller still passing the old hard cap of 2 is raised to the device
         * ceiling (2..4, derived from the available processors) so an 8-core phone is not stuck on
         * the outdated 2-thread limit. An explicit request above 2 is kept and clamped to 4 and to
         * that ceiling.
         * (Honoring AutomixPerformanceMode exactly is staged on test/stem-thread-modes
         * pending a phone A/B; Balanced must not silently drop 4→2 threads here.)
         */
        internal const val ARENA_SHRINKAGE_KEY = "memory.enable_memory_arena_shrinkage"
        internal const val ARENA_SHRINKAGE_VALUE = "cpu:0"

        /**
         * The arena-shrinkage run-config entry for [fileName]'s session, or null when that
         * session runs without the CPU arena (all sessions opened through [NpuSession], see
         * [NpuSession.useCpuArenaAllocator]): ORT may reject a shrinkage request when there is
         * no arena to shrink, failing the run. Both the pinned and fallback run paths apply
         * exactly this entry.
         */
        internal fun arenaShrinkageEntry(fileName: String): Pair<String, String>? =
            if (NpuSession.useCpuArenaAllocator(fileName)) ARENA_SHRINKAGE_KEY to ARENA_SHRINKAGE_VALUE else null

        internal fun stemWorkerThreads(
            requested: Int,
            processors: Int = Runtime.getRuntime().availableProcessors(),
        ): Int {
            val ceiling = processors.coerceIn(2, 4)
            val asked = if (requested <= 2) ceiling else requested
            return asked.coerceIn(2, 4).coerceAtMost(ceiling)
        }
    }
}

/** A native separation job with its first [chunks] chunks done, for the audio with this fingerprint. */
class ParkedJob internal constructor(
    internal val job: Long, val chunks: Int, internal val frames: Int, internal val audio: Long,
) {
    /** Its tracks: the mix and three stems, stereo floats. */
    val bytes: Long get() = frames * 4L * 8L
}

/**
 * Resolves the best installed 4-stem model into one long-lived [OrtStemEngine] (sessions open
 * lazily inside it). Pass [current] as StemSeparator's `engine`. A model installed, removed or
 * replaced at runtime is picked up on the next separation.
 */
class StemEngines(
    private val store: StemModelStore,
    private val dsp: () -> StemDsp?,
    private val inferenceThreads: () -> Int,
    private val npuConfig: () -> NpuSupport.NpuConfig = { NpuSupport.NpuConfig() },
    private val npuVendor: () -> NpuSupport.Vendor = { NpuSupport.Vendor.NONE },
    private val npuBackendPath: () -> String? = { null },
    private val npuCacheDir: () -> File? = { null },
    private val openPath: (File) -> String = { it.absolutePath },
    private val stagedPath: (File) -> String? = { null },
) {
    private val lock = Any()
    private var engine: OrtStemEngine? = null
    private var engineKey: String? = null

    /**
     * True when the next separation would run the staged model. Slow the first time: call it off Main. A lookup that
     * fails says no, which keeps fresh stems off; it must never end the attempt that asked.
     */
    fun runsStaged(): Boolean = runCatching {
        if (AutomixV2Stems.scnetWiener || AutomixV2Stems.allowNpu) return false
        val (spec, files) = store.firstReady() ?: return false
        spec.layout == StemLayout.SCNET_CAC && files.size == 1 && stagedPath(files.single()) != null
    }.getOrDefault(false)

    /** The interrupted separation the engine still holds, or null. Never opens anything. */
    fun resumable(): ParkedJob? = synchronized(lock) { engine }?.resumable

    fun current(): StemEngine? {
        if (!AutomixV2Stems.fourStemEnabled) return null
        val native = runCatching { dsp() }.getOrNull() ?: return null
        if (!native.available) return null
        val (spec, files) = store.firstReady() ?: return null
        if (spec.files.any { it.fileName.startsWith("scnet", ignoreCase = true) }) {
            AutomixV2Stems.qualityStemModelReady = true
        }
        val key = spec.id + "|" + files.joinToString("|") { it.absolutePath }
        synchronized(lock) {
            if (key == engineKey) engine?.let { return it }
            engine?.release()
            val created = OrtStemEngine(
                spec, files, native, inferenceThreads, npuConfig, npuVendor, npuBackendPath, npuCacheDir,
                openPath, stagedPath,
            )
            engine = created
            engineKey = key
            return created
        }
    }
}
