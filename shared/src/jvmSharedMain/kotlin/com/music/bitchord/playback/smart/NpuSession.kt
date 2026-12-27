package com.music.bitchord.playback.smart

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

/**
 * Session factory using the official ONNX Runtime Java interfaces:
 * https://onnxruntime.ai/docs/api/java/ai/onnxruntime/OrtSession.SessionOptions.html
 *
 * Android analysis models run on the CPU execution provider (optionally with XNNPACK). The
 * dormant QNN signatures remain for compatibility, not as an alternative way around the release
 * gate. Session creation belongs on the analysis/preparation worker, never on the audio thread.
 */
object NpuSession {
    /**
     * Try the XNNPACK execution provider before the CPU EP. The official
     * `onnxruntime-android:1.31.0` AAR ships XNNPACK, but it stays idle until
     * [OrtSession.SessionOptions.addXnnpack] is called. JVM unit tests use the CPU-only
     * Maven jar, where that call throws; [openCpu] then stays on the CPU EP.
     * Set false to A/B the same graph on CPU versus CPU+XNNPACK.
     */
    @Volatile var preferXnnpack: Boolean = true

    /** Threads for one analysis model. Two each when Nirovi and Syvenu run together; four when one runs alone. */
    fun analysisIntraOpThreads(concurrentSibling: Boolean): Int =
        if (concurrentSibling) CONCURRENT_INTRA_OP_THREADS else SOLO_INTRA_OP_THREADS

    internal fun isAndroidRuntime(
        vmName: String? = System.getProperty("java.vm.name"),
        vendor: String? = System.getProperty("java.vendor"),
    ): Boolean = vmName?.contains("dalvik", ignoreCase = true) == true ||
        vmName?.contains("art", ignoreCase = true) == true ||
        vendor?.contains("android", ignoreCase = true) == true

    /** The EP and threading a given model resolves to, before any session is opened. */
    internal data class ExecutionPlan(
        val threads: Int,
        val description: String,
        /** Value the caller asked for, before any cap or verified-model override. */
        val requestedThreads: Int = threads,
        /** Value actually applied to the session. May be lower than [requestedThreads]. */
        val effectiveThreads: Int = threads,
        /** CPU (with or without XNNPACK) or a runtime-verified GPU execution provider. */
        val executionProvider: String = "CPU",
    )

    /** Single source of truth for execution-plan selection, so open() and diagnostics agree. */
    internal fun resolveExecutionPlan(
        modelPath: String,
        requestedThreads: Int,
        androidRuntime: Boolean = isAndroidRuntime(),
    ): ExecutionPlan {
        val asked = requestedThreads
        val fileName = File(modelPath).name
        val capped = requestedThreads.coerceIn(1, 4)
        val provider = cpuProviderLabel(useXnnpackFor(fileName))
        // Verified CNN analysis models (Nirovi, Syvenu) take the caller's thread count, up to 4.
        // The old hard cap of 2 assumed ~50 ms; on a Helio G99 each model is ~1.3–1.5 s.
        if (VERIFIED_CPU_MODELS.any { it.equals(fileName, ignoreCase = true) }) {
            return ExecutionPlan(
                threads = capped,
                description = "$provider (ORT ${capped}T; verified)",
                requestedThreads = asked,
                effectiveThreads = capped,
                executionProvider = provider,
            )
        }
        if (NpuRuntime.isCpuOnlyModel(fileName)) {
            return ExecutionPlan(
                threads = capped,
                description = "$provider (recurrent/LSTM model)",
                requestedThreads = asked,
                effectiveThreads = capped,
                executionProvider = provider,
            )
        }
        if (androidRuntime) {
            return ExecutionPlan(
                threads = capped,
                description = "$provider (ORT ${capped}T; verified)",
                requestedThreads = asked,
                effectiveThreads = capped,
                executionProvider = provider,
            )
        }
        return ExecutionPlan(
            threads = capped,
            description = "$provider (non-Android JVM)",
            requestedThreads = asked,
            effectiveThreads = capped,
            executionProvider = provider,
        )
    }

    internal fun cpuProviderLabel(xnnpack: Boolean = preferXnnpack): String =
        if (xnnpack) PROVIDER_CPU_XNNPACK else PROVIDER_CPU

    /**
     * Measured on POCO M6 Pro (Helio G99, ORT 1.31.0): FP32 CNNs (`syvenu.ort`) run ~2x faster
     * on XNNPACK (0.9-1.9 s), whereas int8/q8 models (`nirovi_int8.ort`, `beat_this_final0_q8.onnx`)
     * execute their quantized kernels on ORT's MLAS CPU EP and ran 2-4x slower when XNNPACK left
     * ORT's intra-op pool at 1 thread (30-53 s on `beat_this`). Recurrent/LSTM stem models
     * (`scnet.int8.onnx`) also stay on pure MLAS CPU EP so two 4-thread pools do not fight for
     * big.LITTLE cores.
     */
    internal fun isXnnpackModel(fileName: String): Boolean {
        if (fileName.isBlank()) return false
        if (NpuRuntime.isCpuOnlyModel(fileName)) return false
        val lower = fileName.lowercase()
        return !lower.contains("int8") && !lower.contains("_q8") && !lower.contains(".q8")
    }

    /**
     * True when [fileName] should open on CPU+XNNPACK. Without a recorded certification this is
     * exactly [preferXnnpack] && [isXnnpackModel]. Once [AcceleratorCertifier] has a decision for
     * the active device fingerprint + this model, a `CPU` certification disables XNNPACK for that
     * model on that device and a `CPU_XNNPACK` certification keeps it enabled.
     */
    internal fun useXnnpackFor(fileName: String): Boolean {
        if (!preferXnnpack || !isXnnpackModel(fileName)) return false
        return when (AcceleratorCertifier.activeRecordFor(fileName)?.provider) {
            CertifiedProvider.CPU -> false
            CertifiedProvider.CPU_XNNPACK -> true
            // QNN GPU/HTP and WEBGPU certifications never enable XNNPACK; this open()
            // path only runs CPU/XNNPACK, so an accelerator-certified model still
            // fails closed to plain CPU here until a split-backed session exists.
            CertifiedProvider.QNN_GPU_FP16,
            CertifiedProvider.QNN_HTP_W8A16,
            CertifiedProvider.WEBGPU,
            -> false
            null -> true
        }
    }

    /**
     * Binds the device fingerprint + optional persistence file used by [AcceleratorCertifier],
     * loading any previously certified model decisions so [useXnnpackFor] honors them immediately.
     */
    fun configureAcceleratorCertification(fingerprint: String, storageFile: File?) {
        AcceleratorCertifier.configure(fingerprint, storageFile)
    }

    /**
     * Binds certification by multi-driver certKey (see [AcceleratorCertifier.buildCertKey]):
     * any driver/runtime/model/version change invalidates prior decisions automatically.
     */
    fun configureAcceleratorCertification(certKeyInputs: CertKeyInputs, storageFile: File?) {
        AcceleratorCertifier.configure(AcceleratorCertifier.buildCertKey(certKeyInputs), storageFile)
    }

    /**
     * Runtime inference guard for sessions opened through this object: delegates to
     * [AcceleratorCertifier.checkRuntimeInference], which revokes a non-CPU certification
     * (persisted CPU + `REVOKED_RUNTIME` + listener/telemetry) on exception, non-finite
     * output, or a >3x latency stall. Returns true when the certification was revoked.
     */
    fun checkRuntimeInference(
        modelKey: String,
        elapsedMs: Long,
        hasNonFinite: Boolean,
        exception: Throwable? = null,
        baselineLatencyMs: Long? = null,
    ): Boolean = AcceleratorCertifier.checkRuntimeInference(
        modelKey = modelKey,
        elapsedMs = elapsedMs,
        hasNonFinite = hasNonFinite,
        exception = exception,
        baselineLatencyMs = baselineLatencyMs,
    )

    // --- optional QNN split presence (fail closed; no base-APK native dependency) -------------

    /** True when `libQnnGpu.so` is present in any of [libDirs] (optional QNN split). */
    internal fun qnnGpuLibraryPresent(libDirs: List<File>): Boolean =
        libDirs.any { dir -> dir.isDirectory && File(dir, "libQnnGpu.so").isFile }

    /**
     * True when `libQnnHtp.so` plus at least one per-generation
     * `libQnnHtpV{73,75,79,81}Stub.so` are present in any of [libDirs]. FastRPC/Unsigned-PD
     * init success can only be proven by an actual probe; absence here fails closed.
     */
    internal fun qnnHtpLibraryPresent(libDirs: List<File>): Boolean =
        libDirs.any { dir ->
            dir.isDirectory && File(dir, "libQnnHtp.so").isFile &&
                QNN_HTP_STUB_NAMES.any { name -> File(dir, name).isFile }
        }

    /**
     * Providers available for certification given the native library dirs that actually
     * contain the optional QNN split. XNNPACK is always offered (it ships with ORT);
     * QNN entries appear only when their libraries are present on disk, so an absent
     * split is never probed and never linked into the base APK.
     */
    internal fun availableCertificationProviders(libDirs: List<File>): Set<CertifiedProvider> = buildSet {
        add(CertifiedProvider.CPU_XNNPACK)
        if (qnnGpuLibraryPresent(libDirs)) add(CertifiedProvider.QNN_GPU_FP16)
        if (qnnHtpLibraryPresent(libDirs)) add(CertifiedProvider.QNN_HTP_W8A16)
    }

    internal val QNN_HTP_STUB_NAMES: List<String> = listOf(
        "libQnnHtpV73Stub.so",
        "libQnnHtpV75Stub.so",
        "libQnnHtpV79Stub.so",
        "libQnnHtpV81Stub.so",
    )

    /**
     * Records `CPU` / `xnnpack_unavailable` without touching ORT when [modelPath] is not
     * XNNPACK-eligible (quantized or recurrent); returns null when a live probe is needed.
     */
    internal fun certifyIneligibleModelWithoutSession(
        modelPath: String,
        fingerprint: String,
        storageFile: File? = null,
    ): CertificationRecord? {
        val modelKey = File(modelPath).name
        if (isXnnpackModel(modelKey)) return null
        if (fingerprint != AcceleratorCertifier.activeFingerprint() ||
            storageFile != AcceleratorCertifier.configuredStorageFile()
        ) {
            AcceleratorCertifier.configure(fingerprint, storageFile)
        }
        return AcceleratorCertifier.certifyOrCached(fingerprint, modelKey) {
            BenchmarkSample(
                cpuElapsedMs = 0L,
                xnnpackElapsedMs = 0L,
                rmsError = Double.NaN,
                allFinite = false,
                xnnpackAvailable = false,
            )
        }
    }

    /**
     * Blocking CPU vs CPU+XNNPACK certification for one real model on the worker thread, never on
     * an audio thread. If a valid certification already exists for [fingerprint] + this model's
     * file name, no session is opened and the cached record is returned. Otherwise both sessions
     * are opened with [threads], [runInference] is invoked [warmupRuns] warmup times plus one timed
     * run on each provider, the outputs are compared with [AcceleratorCertifier.computeRmsError],
     * and the resulting decision is persisted to [storageFile] when provided. Models that are not
     * XNNPACK-eligible (quantized/recurrent) record `CPU` / `xnnpack_unavailable` without opening
     * a session.
     */
    fun certifyModelXnnpack(
        modelPath: String,
        fingerprint: String,
        storageFile: File? = null,
        threads: Int = SOLO_INTRA_OP_THREADS,
        warmupRuns: Int = 1,
        runInference: (OrtSession) -> FloatArray,
    ): CertificationRecord {
        certifyIneligibleModelWithoutSession(modelPath, fingerprint, storageFile)?.let { return it }
        val modelKey = File(modelPath).name
        if (fingerprint != AcceleratorCertifier.activeFingerprint() ||
            storageFile != AcceleratorCertifier.configuredStorageFile()
        ) {
            AcceleratorCertifier.configure(fingerprint, storageFile)
        }
        return AcceleratorCertifier.certifyOrCached(fingerprint, modelKey) {
            if (!isXnnpackModel(modelKey)) {
                return@certifyOrCached BenchmarkSample(
                    cpuElapsedMs = 0L,
                    xnnpackElapsedMs = 0L,
                    rmsError = Double.NaN,
                    allFinite = false,
                    xnnpackAvailable = false,
                )
            }
            val warmups = warmupRuns.coerceIn(0, 8)
            val cpuOpened = openCpuResolved(modelPath, threads, useXnnpack = false)
            var xnnOpened: OpenedCpu? = null
            try {
                repeat(warmups) { runInference(cpuOpened.session) }
                val cpuStart = System.nanoTime()
                val reference = runInference(cpuOpened.session)
                val cpuMs = elapsedMillis(cpuStart)
                val openedXnn = try {
                    openCpuResolved(modelPath, threads, useXnnpack = true)
                } catch (failure: Throwable) {
                    if (failure is CancellationException) throw failure
                    null
                }
                if (openedXnn == null || openedXnn.providerLabel != PROVIDER_CPU_XNNPACK) {
                    runCatching { openedXnn?.let { close(it.session) } }
                    return@certifyOrCached BenchmarkSample(
                        cpuElapsedMs = cpuMs,
                        xnnpackElapsedMs = 0L,
                        rmsError = Double.NaN,
                        allFinite = false,
                        xnnpackAvailable = false,
                    )
                }
                xnnOpened = openedXnn
                val candidate = try {
                    repeat(warmups) { runInference(openedXnn.session) }
                    val xnnStart = System.nanoTime()
                    val output = runInference(openedXnn.session)
                    Triple(output, elapsedMillis(xnnStart), true)
                } catch (failure: Throwable) {
                    if (failure is CancellationException) throw failure
                    Triple(FloatArray(0), 0L, false)
                }
                if (!candidate.third) {
                    return@certifyOrCached BenchmarkSample(
                        cpuElapsedMs = cpuMs,
                        xnnpackElapsedMs = 0L,
                        rmsError = Double.NaN,
                        allFinite = false,
                        xnnpackAvailable = false,
                    )
                }
                val (rms, finite) = AcceleratorCertifier.computeRmsError(reference, candidate.first)
                BenchmarkSample(
                    cpuElapsedMs = cpuMs,
                    xnnpackElapsedMs = candidate.second,
                    rmsError = rms,
                    allFinite = finite,
                    xnnpackAvailable = true,
                )
            } finally {
                runCatching { xnnOpened?.let { close(it.session) } }
                runCatching { close(cpuOpened.session) }
            }
        }
    }

    private fun elapsedMillis(startNanos: Long): Long =
        ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)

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

    internal const val PROVIDER_CPU = "CPU"
    internal const val PROVIDER_CPU_XNNPACK = "CPU+XNNPACK"
    internal const val CONCURRENT_INTRA_OP_THREADS = 2
    internal const val SOLO_INTRA_OP_THREADS = 4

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
        legacyVocalOk: Boolean = false,
    ): OrtSession {
        val fileName = File(modelPath).name
        if (!legacyVocalOk && AutomixV2Stems.legacyVocalSuppressed && isLegacyVocalModel(fileName)) {
            throw IllegalStateException("vocals_umxhq suppressed; SCNet is the resolved stem model")
        }
        val plan = resolveExecutionPlan(modelPath, threads)
        val useXnnpack = useXnnpackFor(fileName)
        val opened = openCpuResolved(modelPath, plan.threads, useXnnpack)
        val session = opened.session
        val description = opened.providerLabel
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

    /** One CPU EP, up to four intra-op workers, one inter-op worker. */
    fun openCpu(modelPath: String, threads: Int): OrtSession =
        openCpuResolved(modelPath, threads, useXnnpack = false).session

    /**
     * Opens on XNNPACK when [useXnnpack] is set and this build has the EP, otherwise the CPU EP.
     * CNN graphs (Nirovi, Syvenu) keep the ORT intra-op pool at 1 so it does not fight XNNPACK's
     * own pool of [threads] workers. Recurrent graphs (SCNet, UMX) keep that same worker count on
     * the ORT pool, because LSTM is not an XNNPACK op, and still offer XNNPACK the convs it can take.
     */
    internal fun openCpuResolved(modelPath: String, threads: Int, useXnnpack: Boolean): OpenedCpu {
        val workers = threads.coerceIn(1, 4)
        val recurrent = NpuRuntime.isCpuOnlyModel(File(modelPath).name)
        if (useXnnpack) {
            val ortThreads = if (recurrent) workers else 1
            try {
                val session = createSession(modelPath, ortThreads, xnnThreads = workers)
                return OpenedCpu(session, PROVIDER_CPU_XNNPACK)
            } catch (failure: Throwable) {
                if (failure is CancellationException || (failure is Error && failure !is NoSuchMethodError)) throw failure
                if (!isXnnpackUnavailable(failure)) throw failure
                warnSafely("XNNPACK unavailable for ${File(modelPath).name}; CPU EP", failure)
            }
        }
        return OpenedCpu(createSession(modelPath, workers, xnnThreads = null), PROVIDER_CPU)
    }

    internal data class OpenedCpu(val session: OrtSession, val providerLabel: String)

    internal fun isLegacyVocalModel(fileName: String): Boolean =
        fileName.startsWith("vocals_umx", ignoreCase = true)

    /**
     * Whether [fileName] keeps ORT's CPU arena allocator and memory-pattern optimization.
     * No session opened through [NpuSession] does. Recurrent stem graphs (SCNet/Open-Unmix)
     * needed this first: a 476-frame SCNet computation coincided with a +2,245,694 KB native
     * Heap Alloc jump on device, and karaoke SCNet measured ~1.6 GB peak with the arena vs
     * ~0.85 GB without. Analysis graphs retain the same way while warm (models stay open for
     * the analysis idle-reap window): host probes measured `syvenu.ort` holding ~211 MB
     * over baseline after a forward with arena + memory pattern vs ~58 MB without, and
     * releasing the three warm analysis sessions reclaimed ~118 MB PSS. Mirrors karaoke
     * `StemSeparator` and `InferenceBackend.CpuOrtBackend`. The predicate stays a function so
     * session wiring and tests have one source of truth if an arena-eligible model ever returns.
     */
    @Suppress("UNUSED_PARAMETER")
    internal fun useCpuArenaAllocator(fileName: String): Boolean = false

    /** One stage of [StagedStemModel]: the CPU session the whole model gets, from bytes. Close it with [close]. */
    internal fun openCpuStage(model: ByteArray, threads: Int): OrtSession {
        val options = OrtSession.SessionOptions()
        try {
            options.setIntraOpNumThreads(threads.coerceIn(1, 4))
            options.setInterOpNumThreads(1)
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            options.setCPUArenaAllocator(false)
            options.setMemoryPatternOptimization(false)
            runCatching { options.addConfigEntry("session.intra_op.allow_spinning", "0") }
            return OrtEnvironment.getEnvironment().createSession(model, options).also { retainOptions(it, options) }
        } catch (failure: Throwable) {
            runCatching { options.close() }
            throw failure
        }
    }

    private fun createSession(modelPath: String, ortThreads: Int, xnnThreads: Int?): OrtSession {
        val options = OrtSession.SessionOptions()
        try {
            options.setIntraOpNumThreads(ortThreads.coerceIn(1, 4))
            options.setInterOpNumThreads(1)
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            val arena = useCpuArenaAllocator(File(modelPath).name)
            options.setCPUArenaAllocator(arena)
            options.setMemoryPatternOptimization(arena)
            try {
                options.addConfigEntry("session.intra_op.allow_spinning", "0")
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
            }
            if (xnnThreads != null) {
                options.addXnnpack(mapOf("intra_op_num_threads" to xnnThreads.coerceIn(1, 4).toString()))
            }
            val session = OrtEnvironment.getEnvironment().createSession(modelPath, options)
            retainOptions(session, options)
            if (File(modelPath).name.startsWith("scnet", ignoreCase = true)) {
                AutomixV2Stems.qualityStemModelReady = true
            }
            return session
        } catch (failure: Throwable) {
            runCatching { options.close() }
            throw failure
        }
    }

    private fun isXnnpackUnavailable(failure: Throwable): Boolean {
        if (failure is UnsupportedOperationException || failure is NoSuchMethodError || failure is OrtException) {
            return true
        }
        val message = failure.message.orEmpty()
        return message.contains("XNNPACK", ignoreCase = true) ||
            message.contains("not supported", ignoreCase = true)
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
