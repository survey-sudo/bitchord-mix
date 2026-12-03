package com.music.bitchord.playback.smart

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import ai.onnxruntime.providers.NNAPIFlags
import java.io.File
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.EnumSet
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

/**
 * Session factory using the official ONNX Runtime Java interfaces:
 * https://onnxruntime.ai/docs/api/java/ai/onnxruntime/OrtSession.SessionOptions.html
 *
 * Android analysis models can use the NNAPI delegate with CPU fallback. The dormant QNN
 * signatures remain for compatibility, not as an alternative way around the release gate.
 * Session creation belongs on the analysis/preparation worker, never on the audio thread.
 */
object NpuSession {
    internal fun isAndroidRuntime(
        vmName: String? = System.getProperty("java.vm.name"),
        vendor: String? = System.getProperty("java.vendor"),
    ): Boolean = vmName?.contains("dalvik", ignoreCase = true) == true ||
        vmName?.contains("art", ignoreCase = true) == true ||
        vendor?.contains("android", ignoreCase = true) == true

    /**
     * NNAPI is dormant by default: models.json pins the verified beat/vocal models to
     * `"backends": ["cpu-ort"]`. Only an explicit opt-in re-enables the legacy eligibility
     * check, and even then it is limited to non-recurrent models on an Android runtime.
     */
    internal fun isNnapiEligible(
        modelPath: String,
        androidRuntime: Boolean = isAndroidRuntime(),
        allowUnverifiedNnapi: Boolean = false,
    ): Boolean {
        if (!allowUnverifiedNnapi) return false
        if (!androidRuntime) return false
        val fileName = File(modelPath).name
        return fileName.isNotBlank() && !NpuRuntime.isCpuOnlyModel(fileName)
    }

    /** The EP and threading a given model resolves to, before any session is opened. */
    internal data class ExecutionPlan(
        val useNnapi: Boolean,
        val threads: Int,
        val description: String,
        /** Value the caller asked for, before any cap or verified-model override. */
        val requestedThreads: Int = threads,
        /** Value actually applied to the session. May be lower than [requestedThreads]. */
        val effectiveThreads: Int = threads,
        /** CPU, NNAPI, or a runtime-verified GPU execution provider. */
        val executionProvider: String = if (useNnapi) "NNAPI" else "CPU",
    )

    /** Single source of truth for execution-plan selection, so open() and diagnostics agree. */
    internal fun resolveExecutionPlan(
        modelPath: String,
        requestedThreads: Int,
        androidRuntime: Boolean = isAndroidRuntime(),
        allowUnverifiedNnapi: Boolean = false,
    ): ExecutionPlan {
        val asked = requestedThreads
        if (isNnapiEligible(modelPath, androidRuntime, allowUnverifiedNnapi)) {
            val effective = requestedThreads.coerceIn(1, 4)
            return ExecutionPlan(
                useNnapi = true,
                threads = effective,
                description = "NNAPI (Android NPU/DSP delegate; FP16)",
                requestedThreads = asked,
                effectiveThreads = effective,
                executionProvider = "NNAPI",
            )
        }
        val fileName = File(modelPath).name
        val capped = requestedThreads.coerceIn(1, 4)
        // vc103: cap verified background analysis models to 2 intra-op threads on CPU (~50 ms,
        // still >600x real-time) so background ML never starves big cores during audio callbacks.
        // The cap is reported: requestedThreads stays the caller's value, effectiveThreads is 2.
        if (VERIFIED_CPU_MODELS.any { it.equals(fileName, ignoreCase = true) }) {
            return ExecutionPlan(
                useNnapi = false,
                threads = 2,
                description = "CPU (ORT 2T; verified)",
                requestedThreads = asked,
                effectiveThreads = 2,
                executionProvider = "CPU",
            )
        }
        if (NpuRuntime.isCpuOnlyModel(fileName)) {
            return ExecutionPlan(
                useNnapi = false,
                threads = capped,
                description = "CPU (recurrent/LSTM model)",
                requestedThreads = asked,
                effectiveThreads = capped,
                executionProvider = "CPU",
            )
        }
        if (androidRuntime) {
            val description = if (capped == 4) {
                "CPU (ORT 4T; verified)"
            } else {
                "CPU (ORT ${capped}T; verified)"
            }
            return ExecutionPlan(
                useNnapi = false,
                threads = capped,
                description = description,
                requestedThreads = asked,
                effectiveThreads = capped,
                executionProvider = "CPU",
            )
        }
        return ExecutionPlan(
            useNnapi = false,
            threads = capped,
            description = "CPU (non-Android JVM)",
            requestedThreads = asked,
            effectiveThreads = capped,
            executionProvider = "CPU",
        )
    }

    /** Providers a device may expose. A failed or slower probe is blacklisted and never reused. */
    internal enum class GpuExecutionProvider { XNNPACK, QNN_GPU, VULKAN, OPENCL, FP16 }

    internal data class GpuProbeSample(
        val provider: GpuExecutionProvider,
        val rmsError: Double,
        val elapsedMs: Long,
        val cpuElapsedMs: Long,
    )

    /** In-memory device-fingerprint blacklist. Process-lived; a failing EP stays on CPU. */
    internal object GpuEpBlacklist {
        private val blocked = ConcurrentHashMap.newKeySet<String>()

        fun key(fingerprint: String, provider: GpuExecutionProvider): String = "$fingerprint|${provider.name}"

        fun isBlocked(fingerprint: String, provider: GpuExecutionProvider): Boolean = key(fingerprint, provider) in blocked

        fun block(fingerprint: String, provider: GpuExecutionProvider) {
            blocked.add(key(fingerprint, provider))
        }

        fun clear() {
            blocked.clear()
        }
    }

    /**
     * One-second warmup gate. Accept the GPU provider only when numerical error stays under
     * 1e-2 versus the CPU reference and the probe is strictly faster than CPU. Anything else
     * is blacklisted for [fingerprint] and the caller stays on CPU.
     */
    internal fun verifyGpuProbe(
        sample: GpuProbeSample,
        fingerprint: String,
        blacklist: GpuEpBlacklist = GpuEpBlacklist,
    ): String {
        if (blacklist.isBlocked(fingerprint, sample.provider)) return "CPU"
        val withinWarmup = sample.elapsedMs in 0..1_000L
        val accurate = sample.rmsError.isFinite() && sample.rmsError < 1e-2
        val faster = sample.elapsedMs < sample.cpuElapsedMs
        if (withinWarmup && accurate && faster) return sample.provider.name
        blacklist.block(fingerprint, sample.provider)
        return "CPU"
    }

    internal fun describePlan(plan: ExecutionPlan): String =
        "provider=${plan.executionProvider} requestedThreads=${plan.requestedThreads} effectiveThreads=${plan.effectiveThreads} ${plan.description}"

    private val VERIFIED_CPU_MODELS = listOf("nirovi_int8.ort", "syvenu.ort")

    private val sessionEp: MutableMap<OrtSession, String> =
        Collections.synchronizedMap(WeakHashMap())
    private val lastByModel = ConcurrentHashMap<String, String>()
    private class SessionOptionsRef(session: OrtSession, queue: ReferenceQueue<OrtSession>) :
        WeakReference<OrtSession>(session, queue) {
        @Volatile var options: OrtSession.SessionOptions? = null
    }

    private val sessionQueue = ReferenceQueue<OrtSession>()
    private val retainedOptions = ConcurrentHashMap<SessionOptionsRef, Boolean>()
    private val reaperStarted = AtomicBoolean(false)

    @Suppress("UNUSED_PARAMETER")
    fun open(
        modelPath: String,
        threads: Int,
        config: NpuSupport.NpuConfig,
        vendor: NpuSupport.Vendor,
        backendPath: String?,
        cacheDir: File?,
        socModel: String? = null,
        acceptsFixedShape: Boolean = false,
        allowUnverifiedNnapi: Boolean = false,
    ): OrtSession {
        val fileName = File(modelPath).name
        val plan = resolveExecutionPlan(modelPath, threads, allowUnverifiedNnapi = allowUnverifiedNnapi)
        val (session, description) = if (plan.useNnapi) {
            try {
                openNnapi(modelPath, plan.threads) to plan.description
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                warnSafely("BitChordNPU NNAPI open failed for $fileName; falling back to CPU", failure)
                openCpu(modelPath, plan.threads) to "CPU (NNAPI fallback: ${failure.javaClass.simpleName})"
            }
        } else {
            openCpu(modelPath, plan.threads) to plan.description
        }
        sessionEp[session] = description
        lastByModel[fileName] = describePlan(plan).let { honest ->
            if (plan.requestedThreads == plan.effectiveThreads) description else "$description; $honest"
        }
        // Best-effort success diagnostic only. The session above is already created and is
        // about to be handed to the caller as its owned session, so a throwing AnalysisLog
        // sink must not turn a successful open into a failure: direct callers such as
        // VocalTracker/OrtStemEngine would catch it, discard the session and never close it.
        // Deliberately contained at this one call site; the global sink policy is not changed
        // here and remains D4's accounting item.
        warnSafely("BitChordNPU session $fileName ep=$description")
        return session
    }

    fun openNnapi(modelPath: String, threads: Int): OrtSession {
        val options = OrtSession.SessionOptions()
        try {
            options.setIntraOpNumThreads(threads.coerceIn(1, 4))
            options.setInterOpNumThreads(1)
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            options.setCPUArenaAllocator(true)
            options.setMemoryPatternOptimization(true)
            try {
                options.addNnapi(EnumSet.of(NNAPIFlags.USE_FP16))
            } catch (unsupported: UnsupportedOperationException) {
                options.addNnapi()
            } catch (missing: NoSuchFieldError) {
                options.addNnapi()
            }
            val session = OrtEnvironment.getEnvironment().createSession(modelPath, options)
            retainOptions(session, options)
            return session
        } catch (failure: Throwable) {
            runCatching { options.close() }
            throw failure
        }
    }

    /** One CPU EP, up to four intra-op workers, one inter-op worker, no NNAPI/delegate. */
    fun openCpu(modelPath: String, threads: Int): OrtSession {
        val options = OrtSession.SessionOptions()
        try {
            options.setIntraOpNumThreads(threads.coerceIn(1, 4))
            options.setInterOpNumThreads(1)
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            options.setCPUArenaAllocator(true)
            options.setMemoryPatternOptimization(true)
            val session = OrtEnvironment.getEnvironment().createSession(modelPath, options)
            retainOptions(session, options)
            return session
        } catch (failure: Throwable) {
            runCatching { options.close() }
            throw failure
        }
    }

    /** Closes a session opened here, then releases the options retained for its lifetime. */
    fun close(session: OrtSession) {
        try {
            session.close()
        } finally {
            val ref = retainedOptions.keys.firstOrNull { it.get() === session }
            if (ref != null && retainedOptions.remove(ref) != null) closeOptions(ref.options)
            sessionEp.remove(session)
        }
    }

    private fun retainOptions(session: OrtSession, options: OrtSession.SessionOptions) {
        val ref = SessionOptionsRef(session, sessionQueue)
        ref.options = options
        retainedOptions[ref] = true
        if (reaperStarted.compareAndSet(false, true)) {
            Thread({
                while (true) {
                    try {
                        val collected = sessionQueue.remove() as SessionOptionsRef
                        if (retainedOptions.remove(collected) != null) closeOptions(collected.options)
                    } catch (interrupted: InterruptedException) {
                        // The reaper is process-lived; an interrupt only restarts the wait.
                    }
                }
            }, "BitChord-ORT-options").apply { isDaemon = true }.start()
        }
    }

    private fun closeOptions(options: OrtSession.SessionOptions?) {
        if (options == null) return
        try {
            options.close()
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            warnSafely("ORT SessionOptions close failed", failure)
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun openQnn(
        modelPath: String,
        threads: Int,
        config: NpuSupport.NpuConfig,
        backendPath: String?,
        cacheDir: File?,
        socModel: String? = null,
        provider: NpuSupport.InferenceProvider = NpuSupport.InferenceProvider.QNN_HTP_QDQ,
    ): OrtSession {
        check(NpuRuntime.RUNTIME_AVAILABLE && NpuSupport.QNN_ENABLED) { "QNN is not supplied in djmix52" }
        throw UnsupportedOperationException("A separately licensed runtime and verified model must implement this entry point")
    }

    fun openQnnDiagnostic(
        modelPath: String,
        threads: Int,
        config: NpuSupport.NpuConfig,
        backendPath: String?,
        cacheDir: File?,
        socModel: String? = null,
        provider: NpuSupport.InferenceProvider = NpuSupport.InferenceProvider.QNN_HTP_QDQ,
    ): OrtSession = openQnn(modelPath, threads, config, backendPath, cacheDir, socModel, provider)

    fun describe(): String = if (lastByModel.isEmpty()) "no sessions opened" else {
        lastByModel.entries.sortedBy { it.key }.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun describe(session: OrtSession): String =
        sessionEp[session] ?: "unknown (not opened through NpuSession)"

    /** Metadata query only, using the official Java TensorInfo interface. */
    fun fixedInputFrames(session: OrtSession): Int? = runCatching {
        val info = session.inputInfo.values.firstOrNull()?.info as? TensorInfo ?: return@runCatching null
        val shape = info.shape
        if (shape.size < 2) null else shape[1].takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt()
    }.getOrNull()

    private fun warnSafely(message: String, failure: Throwable? = null) {
        try {
            if (failure == null) AnalysisLog.warn(message) else AnalysisLog.warn(message, failure)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            // Optional diagnostics must not discard a session or block CPU fallback.
        }
    }
}
