/*
 * Modeled on Orchard's own TrackAnalyzer (https://github.com/SFG5453/Orchard).
 * Phase 1 was the DSP-only pass (native/analyzer/audio_analysis.cpp); Phase 2/3
 * run Nirovi ([BeatTracker]) and Syvenu ([VocalPresence]) over a single shared
 * mono [MelSpectrogram], removing open-unmix from analysis ([VocalTracker] stays
 * only for the 2-stem render fallback).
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
 *
 * You should have received a copy of the GNU General Public License along
 * with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.music.bitchord.playback.smart

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import com.music.bitchord.playback.engine.Tape
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.SourceResolver
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.djmix.core.analysis.BeatGridVerifier
import com.music.bitchord.djmix.core.analysis.BeatVerificationRequest
import com.music.bitchord.djmix.core.analysis.BeatVerificationResult
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.BuildConfig
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.AutomixTelemetry
import com.music.bitchord.playback.ProcessMemory
import com.music.bitchord.playback.engine.EngineQaMetrics
import com.music.bitchord.playback.mediaIdIn
import com.music.bitchord.playback.djmix.DjmixHeavyJobLock
import com.music.bitchord.playback.djmix.PrepPriority
import com.music.bitchord.playback.djmix.PrepThermalGate
import com.music.bitchord.playback.djmix.StemBudgetGate
import com.music.bitchord.playback.djmix.StemWindowPlanner
import com.music.bitchord.playback.djmix.npu.InferenceBackend
import com.music.bitchord.playback.djmix.npu.NpuAddon
import com.music.bitchord.playback.djmix.npu.OrchardNpuBridge
import com.music.bitchord.playback.djmix.npu.SelfTestRecord
import com.music.bitchord.playback.djmix.store.TrackStoreBridge
import com.music.bitchord.playback.djmix.work.QueuePrepDelegate
import com.music.bitchord.playback.djmix.work.QueuePrepRegistry
import com.music.bitchord.playback.smart.structure.AutomixV2Structure
import com.music.bitchord.playback.smart.structure.OrtStructureModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Produces [TrackAnalysis] for tracks that are about to be mixed, and hands it
 * to [TransitionPlanner].
 *
 * [analysisFor] is called from the crossfade watcher every tick, so it never
 * blocks or computes: it returns what is already known, and an unanalysed
 * track simply reads as no evidence, which the policy ladder answers with a
 * plain fade.
 */
/** vc74 (djmix32): whole-track analysis pool - exactly one pass at a time.
 * Whole-track passes share [modelLock] and ORT's per-model threads, and on a
 * hot or backgrounded phone concurrent passes produced a uniform 6x slowdown in
 * both mel (native DSP) and infer. Pinned as an internal factory so the pool
 * size is unit-testable in Djmix32AppTest. */
internal fun wholeTrackExecutor(): java.util.concurrent.ExecutorService =
    Executors.newSingleThreadExecutor { runnable ->
        Thread({
            // vc104 PR-4: the whole-track worker is a heavy job; it runs at background priority
            // from its first task so it can never contend with the URGENT_AUDIO sink thread.
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            runnable.run()
        }, "bitchord-smart-analysis").apply {
            isDaemon = true
        }
    }

internal enum class AnalysisFailureStage(val wireName: String) { HEAD("head"), WHOLE("whole"), STORE("store"), MODEL("model") }

internal data class AnalysisFailure(
    val stage: AnalysisFailureStage,
    val operation: String,
    val trackId: String,
    val exceptionClass: String,
)

internal fun recordAnalysisFailure(failure: AnalysisFailure, error: Throwable) {
    runCatching {
        AnalysisLog.warn(
            "analysis_failure stage=${failure.stage.wireName} operation=${failure.operation} " +
                "track=${failure.trackId} exception=${failure.exceptionClass}",
            error,
        )
    }
}

/** Composes the `structure_neural` cache tag, omitting `SECTIONS` whenever it is absent or unverified. */
internal fun buildStructureNeuralVersion(
    sectionsSha8: String?,
    structureModelTag: String?,
): String = listOfNotNull(AutomixV2Structure.NEURAL_VERSION, sectionsSha8, structureModelTag).joinToString(":")

@UnstableApi
class TrackAnalyzer(
    private val context: Context,
    private val cache: AudioCache,
    /** Main-thread-owned playback identity snapshot; absent evidence fails closed. */
    private val playbackTrackId: () -> String? = { null },
    /** Main-thread-owned playback position snapshot (ms); absent evidence fails closed. */
    private val playbackPositionMs: () -> Long? = { null },
    /** True while audio is actually advancing; while paused the schedule estimate must not refuse. */
    private val playbackActive: () -> Boolean = { true },
) {

    /**
     * Dedicated bounded I/O pool for [AnalysisStore.load] and head fetches.
     * Cache restores must never queue behind 10-30s compute passes on the
     * whole-track / head executors.
     */
    private val ioExecutor = Executors.newFixedThreadPool(3) { runnable ->
        // Background priority like every other analysis pool: this pool decodes
        // heads and loads caches, and at NORM it competed with the audio
        // render thread during cold analysis (the 42 ms callback outliers).
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            runnable.run()
        }, "bitchord-smart-analysis-io").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    /**
     * Karaoke (upstream 1.11.1) holds the mix the same way a party does, and its own stem
     * model needs every bit of the CPU it can get to stay ahead of playback.
     */
    private val stopped: Boolean
        get() = ListenTogether.state.value.inParty || AppSettings.karaokeEnabled.value

    /** The last thermal status the system reported; see [overheated]. */
    @Volatile private var thermalStatus = 0

    /**
     * Registered on first use rather than at construction, for the reason
     * [resolver] gives: there is no base context to ask for a service yet.
     */
    private val thermalWatch by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.getSystemService(PowerManager::class.java)?.let { power ->
                noteThermal(power.currentThermalStatus)
                power.addThermalStatusListener(Runnable::run) {
                    noteThermal(it)
                    backgroundUpdates.update { generation -> generation + 1 }
                }
            }
        }
    }

    /**
     * Whether the phone has asked apps to shed load. No new pass is started
     * while it has: a pass is tens of seconds of decoding and inference, and
     * started on a phone already throttled to half its clocks it is the load
     * that keeps it there — measured, a session of back-to-back analyses held
     * a phone at SEVERE with every frame of the UI missing its vsync. A track
     * left unmeasured gets a plain crossfade, and is measured on a later tick
     * once the phone has cooled. A pass already running finishes.
     */
    private fun noteThermal(status: Int) {
        thermalStatus = status
        // The player says "waiting for the phone to cool down" while this holds.
        AppSettings.automixCooling.value = status >= PowerManager.THERMAL_STATUS_SEVERE
    }

    private val acceleratorCertConfigured = AtomicBoolean(false)

    /**
     * Batch 9B: bind accelerator certification lazily once the Service has an attached
     * base context (never in `<init>`, where `context.cacheDir` is null). Latches true only
     * once a non-null `cacheDir` is observed so persisted decisions are always loaded.
     * Certification is bound by the multi-driver certKey (see [acceleratorCertKey]), never
     * raw `Build.FINGERPRINT` alone, and runtime revocations emit `ACCEL_REVOKED` telemetry.
     */
    internal fun ensureAcceleratorCertificationConfigured() {
        if (acceleratorCertConfigured.get()) return
        val cacheDir = runCatching { context.cacheDir }.getOrNull() ?: return
        if (!acceleratorCertConfigured.compareAndSet(false, true)) return
        runCatching {
            AcceleratorCertifier.revocationListener = { record ->
                AutomixTelemetry.accelRevoked(record.modelKey, record.provider.name, record.reason)
                AnalysisLog.warn("accel_revoked model=${record.modelKey} reason=${record.reason}")
            }
            NpuSession.configureAcceleratorCertification(
                acceleratorCertKey(),
                File(cacheDir, "ort-accelerator-cert.txt"),
            )
            AcceleratorCertifier.onCertified = { record, wallMs ->
                runCatching {
                    AutomixTelemetry.event("mix.certifier", mapOf(
                        "stage" to "probe",
                        "modelKey" to record.modelKey,
                        "provider" to record.provider.name,
                        "reason" to record.reason,
                        "cpuElapsedMs" to record.cpuElapsedMs,
                        "xnnpackElapsedMs" to record.xnnpackElapsedMs,
                        "certifyElapsedMs" to (record.cpuElapsedMs + record.xnnpackElapsedMs),
                        "probeWallMs" to wallMs,
                        "rmsError" to record.rmsError.takeIf { it.isFinite() },
                        "recordCount" to AcceleratorCertifier.recordsSnapshot().size,
                    ) + ProcessMemory.snapshotFields() + EngineQaMetrics.erbFields())
                }
            }
        }.onFailure {
            AcceleratorCertifier.revocationListener = null
            acceleratorCertConfigured.set(false)
            Log.w(TAG, "accelerator certification setup skipped", it)
        }
    }

    /**
     * Multi-driver `certKey = sha256(fingerprint | socModel | glOrVulkanDriver | openClVersion |
     * ortVersion | qnnVersion | modelSha256 | appVersionCode)` (Master Plan §3.3), so any OS OTA,
     * GPU/OpenCL driver update, ORT/QNN runtime change, Syvenu model SHA change, or app
     * `versionCode` bump invalidates prior certifications. Unknown fields use the spec'd
     * `"unknown"`/`"none"` sentinels. Detection is presence-only (no QNN classes or native
     * libraries are linked into the base APK).
     */
    internal fun acceleratorCertKey(): String {
        val fingerprint = Build.FINGERPRINT ?: "unknown"
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL ?: Build.HARDWARE ?: "unknown"
        } else {
            Build.HARDWARE ?: "unknown"
        }
        val glEsVersion = runCatching {
            context.getSystemService(ActivityManager::class.java)?.deviceConfigurationInfo?.glEsVersion
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "unknown"
        val modelSha256 = runCatching {
            val model = File(AutomixModels.path(AutomixModels.SYVENU))
            if (model.isFile && model.length() > 0L) AcceleratorCertifier.sha256Hex(model) else "none"
        }.getOrDefault("none")
        return AcceleratorCertifier.buildCertKey(
            CertKeyInputs(
                fingerprint = fingerprint,
                socModel = socModel,
                glOrVulkanDriver = "gles:$glEsVersion",
                openClVersion = "unknown",
                ortVersion = ortRuntimeVersion(),
                qnnVersion = qnnSplitVersion(),
                modelSha256 = modelSha256,
                appVersionCode = BuildConfig.VERSION_CODE.toLong(),
            ),
        )
    }

    /** Installed optional QNN split version for the certKey, or `"none"` when absent. */
    private fun qnnSplitVersion(): String = runCatching {
        OrchardNpuBridge.resolveAddon(context)?.let { "split:${it.packageName}@${it.versionCode}" } ?: "none"
    }.getOrDefault("none")

    /** ORT runtime version via reflection (no compile-time dependency beyond the shipped ORT). */
    private fun ortRuntimeVersion(): String = runCatching {
        val environmentClass = Class.forName("ai.onnxruntime.OrtEnvironment")
        val environment = environmentClass.getMethod("getEnvironment").invoke(null)
        val version = runCatching { environmentClass.getMethod("getVersion").invoke(environment) }
            .recoverCatching { environmentClass.getMethod("version").invoke(environment) }
            .getOrNull()
        version?.toString()?.takeIf { it.isNotBlank() } ?: "unknown"
    }.getOrDefault("unknown")

    private val overheated: Boolean
        get() {
            thermalWatch
            ensureAcceleratorCertificationConfigured()
            return thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        }

    private val npuStemBridge = NpuAndStemBridge(
        context = context,
        ioExecutor = ioExecutor,
        isStopped = { stopped },
        isOverheated = { overheated },
    )

    private val beatLock = Any()
    private val presenceLock = Any()
    private val vocalLock = Any()
    val stemLock = Any()

    private val tracker = BeatTracker(
        modelPath = { AutomixModels.path(AutomixModels.NIROVI) },
        inferenceThreads = { BeatTracker.DEFAULT_INTRA_OP_THREADS },
        npuVendor = { npuStemBridge.npuVendor },
        npuBackendPath = { npuStemBridge.npuBackendPath },
        npuCacheDir = { npuStemBridge.npuCacheDir },
        fallbackModelPath = { AutomixModels.verifiedPathOrNull(AutomixModels.BEAT) },
    )
    private val vocalPresence = VocalPresence(
        modelPath = { AutomixModels.path(AutomixModels.SYVENU) },
        inferenceThreads = { VocalPresence.DEFAULT_INTRA_OP_THREADS },
        npuVendor = { npuStemBridge.npuVendor },
        npuBackendPath = { npuStemBridge.npuBackendPath },
        npuCacheDir = { npuStemBridge.npuCacheDir },
    )
    /** UMX vocal model kept ONLY for 2-stem render fallback (detached from analysis). */
    private val vocals = VocalTracker(
        modelPath = { AutomixModels.path(AutomixModels.VOCALS) },
        inferenceThreads = { AppSettings.automixPerformanceMode.value.inferenceThreads },
        npuVendor = { npuStemBridge.npuVendor },
        npuBackendPath = { npuStemBridge.npuBackendPath },
        npuCacheDir = { npuStemBridge.npuCacheDir },
    )
    private val sectionModel = SectionModel(modelPath = { AutomixModels.path(AutomixModels.SECTIONS) })
    private val structureModelDelegate = lazy {
        OrtStructureModel.fromDirectory(
            filesDir = { runCatching { context.applicationContext.filesDir }.getOrNull() },
            threads = OrtStructureModel.DEFAULT_INTRA_OP_THREADS,
            onEnterInference = { runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) } },
        )
    }
    private val structureModel: OrtStructureModel by structureModelDelegate

    // 4-stem separation uses the coordinator's verified SCNet copy, with the umxhq 2-stem fallback.
    // All lazy: modelLock/executor are declared later in the class, and nothing may touch
    // the context before the service is attached.
    val stemModels by lazy {
        StemModelStore(
            directory = { File(context.filesDir, "stems").apply { mkdirs() } },
            coordinator = AutomixModels,
        )
    }
    private val stemEngines by lazy {
        StemEngines(
            store = stemModels,
            dsp = { StemNative },
            // Stem separation is background work: the legacy 2-thread request is raised by OrtStemEngine
            // to its device ceiling (2..4; capped by available processors above 2), so a 4+ core phone
            // requests 4 non-spinning ORT intra-op threads. Mode wiring is staged on
            // test/stem-thread-modes pending phone A/B.
            inferenceThreads = { STEM_INFERENCE_THREADS },
            npuVendor = { npuStemBridge.npuVendor },
            npuBackendPath = { npuStemBridge.npuBackendPath },
            npuCacheDir = { npuStemBridge.npuCacheDir },
            openPath = { file ->
                val scnet = file.name == StemModels.SCNET_INT8.files.single().fileName
                (if (scnet) runCatching { lowMemoryStemModel.pathFor(file.absolutePath) }.getOrNull() else null)
                    ?: file.absolutePath
            },
            stagedPath = { file ->
                if (file.name == StemModels.SCNET_INT8.files.single().fileName) stagedStemModel.builtPathFor(file.absolutePath) else null
            },
        )
    }
    private val stagedStemModel by lazy {
        ModelPatch(requireNotNull(context.cacheDir), ModelPatch.Kind.SCNET_STAGES, context.assets::open)
    }
    // In the cache folder, like the beat model: Android may clear it, and the next separation rebuilds it.
    private val lowMemoryStemModel by lazy {
        ModelPatch(requireNotNull(context.cacheDir), ModelPatch.Kind.SCNET, context.assets::open)
    }
    // Held as an explicit delegate so the idle reap can trim the separator
    // only when stems were actually used this process — touching the lazy
    // value just to trim it would create the StemCache/engine it then frees.
    private val stemSeparatorDelegate = lazy {
        StemSeparator(
            engine = { stemEngines.current() },
            legacy = LegacyTwoStem { l, r, rate -> vocals.separateBothWindows(l, r, rate, legacyVocalOk = true) },
            cache = StemCache({ File(context.cacheDir, "stems") }),
            modelLock = stemLock,
            shouldStop = { stopped || overheated },
            legacyLock = vocalLock,
        )
    }
    val stemSeparator by stemSeparatorDelegate

    /** The trusted add-on resolved this session, or null (M7 glue / diagnostics). */
    fun npuAddon(): NpuAddon? = npuStemBridge.npuAddon()

    /** The persisted self-test verdict consulted this session (M7 glue / diagnostics). */
    fun npuSelfTestVerdict(): SelfTestRecord? = npuStemBridge.npuSelfTestVerdict()

    /** M6 status line for Settings / the Mix Inspector; mirrors [NpuSelfTestRunner.statusLabel]. */
    fun npuStatusLabel(): String = npuStemBridge.npuStatusLabel()

    /** Human-readable reason for the most recent backend decision (diagnostics). */
    fun npuSelectionDetail(): String = npuStemBridge.npuSelectionDetail()

    /** The M6 inference backend for [role] ("beat" / "vocal"), defaulting cleanly to CPU ORT. */
    fun selectInferenceBackend(role: String): InferenceBackend = npuStemBridge.selectInferenceBackend(role)

    /** Whether v2 stems are enabled and allowed on this device and analyzer isn't stopped/thermal-throttled. */
    fun canUseStems(): Boolean = npuStemBridge.canUseStems()

    fun stemsEnabled(): Boolean = npuStemBridge.stemsEnabled()

    private fun stemAssetKey(trackId: String, version: String): String = "$trackId|$version"

    fun mayHaveCachedStems(trackId: String, version: String, rate: Int, kinds: Collection<StemKind>): Boolean =
        stemsEnabled() && stemSeparator.mayHaveCachedStems(stemAssetKey(trackId, version), rate, kinds)

    fun lookupCachedStems(trackId: String, region: com.music.bitchord.playback.loopmix.LoopRegion,
        rate: Int, kinds: Collection<StemKind>): StemSet? {
        val version = region.assetVersion ?: return null
        return if (!stemsEnabled()) null else stemSeparator.lookupCached(
            stemAssetKey(trackId, version), region.left, region.right, rate, region.start, kinds)
    }

    /** AUTOMIX-V2(orch): per-deck provider; null when stems are not allowed on this device. */
    fun stemProviderFor(trackId: String, cachedOnly: Boolean): StemProvider? {
        if (!AutomixV2Stems.enabled || !npuStemBridge.canUseV2Stems()) return null
        return if (cachedOnly) stemSeparator.cachedOnly(trackId) else stemSeparator.forTrack(trackId)
    }

    /** Queues the coordinator's gated batch; true only when SCNet is already verified. No independent HTTP. */
    fun installStemModel(): Boolean = runCatching { stemModels.install(StemModels.SCNET_INT8) }.getOrDefault(false)

    init {
        // The shared trackers report model failures and their timings through
        // this; with no sink they went nowhere on the phone, which is how a
        // beat model that found nothing went unnoticed.
        AnalysisLog.install { message, error -> Log.w(TAG, message, error) }
        // AE3 M6: the bundled vc93 QNN runtime preflight / self-test scheduling
        // that used to run here is replaced by the add-on bridge above. It is
        // deliberately NOT armed in <init>: this analyzer is constructed
        // before the service's base context is attached (vc70).
        // 9B accelerator certification is configured lazily via
        // [ensureAcceleratorCertificationConfigured] once the base context is attached.
    }

    /**
     * Resolved on first use, not at construction, for the reason [AnalysisStore]
     * documents about its own directory: this class is a field initializer on
     * the playback service, which runs before the service has a base context
     * attached, and asking a context for anything there returns null.
     */
    private val resolver by lazy { context.contentResolver }

    private val results = ConcurrentHashMap<String, TrackAnalysis>()
    private val running = AnalysisWorkRegistry()
    private val transientRetries = AnalysisRetryGate()
    private val structureAttempts = ConcurrentHashMap<String, String>()
    private val structureRestoreMisses = StructureRestoreMisses()
    private val passAbort = ThreadLocal<() -> Boolean>()
    private val loopDecodeRecovery = LoopDecodeRecovery()
    @Volatile private var foregroundOccurrence: String? = null

    /**
     * Emitted (`trackId`) whenever any analysis state changes: cache restore,
     * grid-ready intermediate, head publish, whole-track complete, or terminal
     * failure/stalled. Collectors (Wave 2 L2/L3) re-read [analysisFor] on emit
     * instead of polling every tick.
     */
    private val _analysisUpdates = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val analysisUpdates: SharedFlow<String> = _analysisUpdates
    private val backgroundUpdates = MutableStateFlow(0L)
    @Volatile private var released = false

    /** Terminal-failure / stalled ids for this session (bounded; retried only on explicit change). */
    private val failed = ConcurrentHashMap.newKeySet<String>()
    private val stalled = ConcurrentHashMap.newKeySet<String>()
    /** Ids [cancel] was called for; checked between Pass-2 regions. */
    private val cancelled = ConcurrentHashMap.newKeySet<String>()

    /** The two foreground tracks whose whole-track passes must not evict each other. */
    private val requestSeq = AtomicLong(0L)
    @Volatile private var foregroundTrackA: String? = null
    @Volatile private var foregroundTrackB: String? = null

    /** True on the Pass-1 (head) thread: bounded DEFAULT-priority boost, restored in finally. */
    private val urgentPass1Thread = ThreadLocal<Boolean>()

    /** Delayed ORT-session release: models stay loaded across tracks, reaped after idle. */
    private val reaperExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "bitchord-smart-analysis-reaper").apply { isDaemon = true }
    }
    private val idleModelRelease = IdleReleaseScheduler(
        delayMs = MODEL_IDLE_REAP_MS,
        executor = reaperExecutor,
        release = {
            try {
                tracker.release()
                vocalPresence.release()
                sectionModel.release()
                vocals.release()
                // The beat-this verifier's private tracker session: owned by
                // nobody else, so without this it stayed resident for the
                // life of the process after the first consultation.
                beatGridVerifier?.release()
                if (structureModelDelegate.isInitialized()) structureModel.release()
                // Wave 5 PSS: the reap used to stop here, leaving the stem
                // RAM cache (up to the 32 MiB StemCache budget, disk copy
                // intact), the loop-region cache (up to 16 MiB) and every
                // freed native page resident at idle. Trimming the stem
                // separator also closes its open ORT sessions; the next
                // separation reopens them lazily, outputs unchanged. The
                // isInitialized guard keeps an unused separator uncreated.
                runCatching { loopCache.clear() }
                if (stemSeparatorDelegate.isInitialized()) {
                    runCatching { stemSeparator.trim() }
                }
                runCatching {
                    coil3.SingletonImageLoader.get(context).memoryCache?.clear()
                }
                // Evict the tape files no engine maps from the page cache. That
                // is system memory, not our PSS: the mapped tapes in Other mmap
                // are released by the engine during a pause, not here.
                runCatching {
                    val tapes = com.music.bitchord.playback.engine.dropAllTapePageCaches(
                        File(context.cacheDir, "automix/tapes"),
                    )
                    if (tapes > 0) Log.i(TAG, "idle reap: tape page-cache drop attempted for $tapes file(s)")
                }
                // Return freed allocator pages (Scudo free lists held ~50 MB
                // of Native Heap PSS at Wave 4 idle) to the OS. Only freed
                // pages move; live allocations are untouched. GC first so
                // tensor-session cleanups have landed before the purge, and
                // log the result: at Wave 5 idle the heap Size never moved,
                // and nothing recorded whether this call even issued.
                runCatching { System.gc() }
                runCatching {
                    val issued = NativeMemoryTrim.purgeNativeHeap()
                    Log.i(TAG, "idle reap: native purge issued=$issued")
                }
                // Playback has now been idle a full reap window — the same
                // moment the device left ~184 MB of native alloc and ~600 MB
                // of GL mtrack untouched. Let HWUI purge its freed layer
                // caches here too (main thread: UI teardown work).
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    com.music.bitchord.ui.player.GraphicsMemoryTrim.trim(
                        android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
                    )
                }
            } catch (error: Throwable) {
                recordAnalysisFailure(
                    AnalysisFailure(AnalysisFailureStage.MODEL, "reaper_release", "", error.javaClass.name), error,
                )
            }
        },
    )

    /** Tracks analysing a source/playback URI as an in-memory provisional while a canonical match is pending/failed. */
    private val sourcePending = ConcurrentHashMap.newKeySet<String>()
    /** trackId -> rendition key the provisional is tagged with (never persisted). */
    private val sourceProvisionalKeys = ConcurrentHashMap<String, String>()
    private val sourceAnalysisUris = ConcurrentHashMap<String, Uri>()
    /** Last canonical analysis URI, used to pin persisted rows to a rendition fingerprint. */
    private val analysisUris = ConcurrentHashMap<String, Uri>()
    private val analysisDurations = ConcurrentHashMap<String, Double>()
    private val sourceResolutions = ConcurrentHashMap.newKeySet<String>()
    private val sourceResolutionAttempted = ConcurrentHashMap.newKeySet<String>()
    private val sourceResolutionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Tracks whose result came from [HeadAnalyzer.analyzeHead] and are waiting to be superseded. */
    private val provisional = ConcurrentHashMap.newKeySet<String>()

    /**
     * Tracks whose cached analysis was discarded because no plan could be placed from
     * it. The next request must re-earn the analysis instead of restoring the same row.
     */
    private val forceRefresh = ConcurrentHashMap.newKeySet<String>()

    /** How many times each track's whole-track pass has been refused for decoding short. */
    private val shortDecodes = ConcurrentHashMap<String, Int>()

    /** Tracks already looked for on disk this session; see [restoreOnce]. */
    private val restoreAttempted = ConcurrentHashMap.newKeySet<String>()

    /** Results that survive the process, so a track is measured once and stays measured. */
    private val store = AnalysisStore { context.filesDir }

    private val storeBridge = TrackStoreBridge(
        context = context,
        ioExecutor = ioExecutor,
        results = results,
        provisional = provisional,
        restoreAttempted = restoreAttempted,
        onAnalysisUpdated = ::emitUpdate,
        contentHashForTrack = ::contentHashForTrack,
        isRemoteTrack = { trackId ->
            val uri = analysisUris[trackId] ?: sourceAnalysisUris[trackId]
            uri != null && !LocalAudioSource.isLocal(uri)
        },
        expectedDurationSec = { analysisDurations[it] },
        structureNeuralVersion = {
            val sectionsTag = AutomixModels.verifiedPathOrNull(AutomixModels.SECTIONS)?.let {
                AutomixModels.SECTIONS.sha256.take(8)
            }
            buildStructureNeuralVersion(sectionsTag, structureModel.activeModelVersionTag())
        },
    )

    private val queuePrepLock = Any()

    /** Cache keys of renditions that decoded short despite the cache calling them complete. */
    private val badRenditions = ConcurrentHashMap.newKeySet<String>()

    /** Cache keys already put through the whole-track pass, whatever came of it. */
    private val triedRenditions = ConcurrentHashMap.newKeySet<String>()
    /** Bytes + model availability of the last actual attempt, never an unavailable-model request. */
    private val renditionInputVersions = ConcurrentHashMap<String, String>()

    /** How many times each rendition has been thrown off disk for being undecodable. */
    private val discarded = ConcurrentHashMap<String, Int>()

    /** `(trackId, model generation)` pairs already waiting on model readiness, bounded. */
    private val modelResubmits = ConcurrentHashMap.newKeySet<Pair<String, Long>>()

    // Explicit types: headAnalyzer and wholeTrackPipeline call into each other's lambdas,
    // which otherwise makes Kotlin's property-type inference recursive (M9 T-1..T-5 extraction).
    private val headAnalyzer: HeadAnalyzer = HeadAnalyzer(
        cache = cache,
        resolver = { resolver },
        badRenditions = badRenditions,
        isStopped = { stopped },
        playbackFirst = ::playbackFirst,
        analysisUriFor = ::analysisUriFor,
        captureProvenance = ::producerProvenance,
        analyzeMonoWindow = { openSource, startSeconds, endSeconds, deriveFeatures, includeVocals, timings ->
            wholeTrackPipeline.analyzeMonoWindow(openSource, startSeconds, endSeconds, deriveFeatures, includeVocals, timings,
                shouldAbort = { passAbort.get()?.invoke() == true })
        },
    )

    private val wholeTrackPipeline: WholeTrackPipeline = WholeTrackPipeline(
        context = context,
        cache = cache,
        tracker = tracker,
        vocalPresence = vocalPresence,
        beatLock = beatLock,
        presenceLock = presenceLock,
        badRenditions = badRenditions,
        triedRenditions = triedRenditions,
        shortDecodes = shortDecodes,
        discarded = discarded,
        isStopped = { stopped },
        isOverheated = { overheated },
        playbackFirst = ::playbackFirst,
        yieldOrStopped = ::yieldOrStopped,
        canUseWindowedStems = {
            AutomixV2Stems.enabled && AutomixV2Stems.fourStemEnabled &&
                npuStemBridge.canUseWindowedStems() && !released && !stopped && !overheated &&
                !PrepThermalGate.shouldPause(PrepThermalGate.currentStatus(context)) && elapsedNow() >= yieldUntilElapsed
        },
        separateBoundaryStems = { trackId, left, right, rate, start, abort ->
            // Separation-time recheck of the same memory rule the queue gate
            // applied before decode: while fresh SCNet work is refused this
            // lane answers from four-stem cache only (the step rejects
            // two-stem results anyway) and never opens a model.
            if (boundaryStemMemoryRefusal() != null) {
                stemSeparator.cachedOnly(trackId, requireFourStems = true)
            } else {
                stemSeparator.forTrack(trackId, abort)
            }.separate(left, right, rate, start)
        },
        elapsedNow = ::elapsedNow,
        copyToRead = { trackId, uri, durationSeconds -> headAnalyzer.copyToRead(trackId, uri, durationSeconds) },
        structureModel = { structureModel },
        verifyBeatGrid = ::verifyBeatGrid,
        lyricSpansSource = { trackId, durationMs -> lyricPhraseSpansSource?.invoke(trackId, durationMs).orEmpty() },
        sectionModel = sectionModel,
    )

    /** ID-only workers resolve disk-backed sources on IO and await real FULL/terminal updates. */
    suspend fun ensureFullAnalysis(trackId: String): Boolean = withContext(Dispatchers.IO) {
        withTimeoutOrNull(WHOLE_TRACK_DEADLINE_MS) {
            try {
                currentCoroutineContext().ensureActive()
                if (trackId.isBlank() || backgroundRefused() || trackId in cancelled) return@withTimeoutOrNull false
                storeBridge.triggerDjmixMigrationOnce()
                ensureQueuePrepRegistered()
                npuStemBridge.scheduleNpuBridgeSetupOnce()
                if (hasUsableFull(trackId)) {
                    // Scalar readiness remains true while a missing structure pass is queued.
                    val source = BackgroundTrackResolver(context, cache).resolve(trackId,
                        sourceAnalysisUris[trackId] ?: analysisUris[trackId], results[trackId]?.duration)
                    if (source != null) {
                        request(trackId, source.uri, source.durationSeconds, backgroundActive = { !backgroundRefused() })
                    }
                    return@withTimeoutOrNull true
                }
                val source = BackgroundTrackResolver(context, cache).resolve(
                    trackId, sourceAnalysisUris[trackId] ?: analysisUris[trackId],
                    analysisDurations[trackId] ?: results[trackId]?.duration,
                ) ?: return@withTimeoutOrNull false
                // An ordinary head pass may already own this ID; join it before requesting FULL.
                if (trackId in running && awaitBackgroundPass(trackId)) return@withTimeoutOrNull true
                currentCoroutineContext().ensureActive()
                if (backgroundRefused() || trackId in cancelled) {
                    return@withTimeoutOrNull false
                }
                val job = currentCoroutineContext().job
                request(trackId, source.uri, source.durationSeconds, backgroundActive = { job.isActive && !backgroundRefused() })
                awaitBackgroundPass(trackId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AnalysisLog.warn("Background FULL analysis unavailable for $trackId", error)
                false
            }
        } ?: false
    }

    fun hasUsableFull(trackId: String): Boolean = results[trackId]?.let {
        it.isComplete && it.isUsable && trackId !in provisional && trackId !in sourcePending
    } == true

    private fun backgroundRefused(): Boolean {
        if (released || stopped) return true
        val thermalRefused = PrepThermalGate.shouldPause(PrepThermalGate.currentStatus(context))
        return thermalRefused || overheated || !AutomixModels.isReady()
    }

    private suspend fun awaitBackgroundPass(trackId: String): Boolean =
        combine(backgroundUpdates, AutomixModels.state, ListenTogether.state) { _, _, _ ->
            when {
                backgroundRefused() || trackId in cancelled -> false
                hasUsableFull(trackId) -> true
                trackId in failed || trackId in stalled || trackId !in running -> false
                else -> null
            }
        }.first { it != null } == true

    @Volatile private var stemPrefetchJob: Job? = null
    @Volatile private var stemPrefetchPair: Triple<String, String, Int>? = null
    @Volatile private var stemPrefetchComplete = false
    private val stemMemoryGeneration = AtomicLong(0)
    @Volatile var onStemCacheUpdated: ((String) -> Unit)? = null

    internal data class PendingStemWindow(val trackId: String, val start: Double, val end: Double,
        val version: () -> String?, val read: () -> com.music.bitchord.playback.loopmix.LoopRegion?)

    // Speculative tiles yield to the current renderer's specific, versioned tape spans.
    private val liveStemRequests = AtomicLong()

    /**
     * Stem scheduling (see StemSchedule): every separation lane carries an
     * explicit purpose, an attempt token (pair+generation), and a cutoff.
     * The gate stops prefetch once its pair's target is issued, stops a closed
     * attempt at miss/commit/start/handover without ever touching a newer
     * attempt for the same pair, keeps later-pair prefetch off the cores
     * between commit and handover of the committed generation only, and
     * refuses a target whose measured remaining work (remaining windows +
     * measured replan) cannot beat its cutoff.
     */
    private val stemSchedule = StemSchedule(StemTimingTracker(
        // Without it every start of the app assumes twice this phone's time and gives up on lookahead work that fits.
        remembered = { stemTimingPrefs()?.getFloat(STEM_MS_PER_CHUNK, 0f)?.toDouble() },
        remember = { rate -> stemTimingPrefs()?.edit()?.putFloat(STEM_MS_PER_CHUNK, rate.toFloat())?.apply() },
    ))

    private fun stemTimingPrefs() =
        runCatching { context.getSharedPreferences("stem_timing", Context.MODE_PRIVATE) }.getOrNull()

    /** EnginePlayer issued the exact target windows for this attempt (stem_target). */
    internal fun onStemTargetIssued(outId: String, inId: String, generation: Long): StemToken =
        stemSchedule.onTargetIssued(outId to inId, generation)

    /** This attempt missed/committed/started/handed over: closes only itself. */
    internal fun onStemAttemptClosed(token: StemToken) = stemSchedule.onAttemptClosed(token)

    fun onStemAttemptClosed(outId: String, inId: String, generation: Long) =
        stemSchedule.onAttemptClosed(outId to inId, generation)

    /** SCRIPT_COMMITTED: pair purpose ends; prefetch waits until handover. */
    fun onStemCommit(outId: String, inId: String, generation: Long) =
        stemSchedule.onCommit(outId to inId, generation)

    /** HANDOVER: the handed-over attempt closes and the commit hold ends. */
    fun onStemHandover(outId: String, inId: String, generation: Long) =
        stemSchedule.onHandover(outId to inId, generation)

    /** Player generation moved (seek/stop/replan/new pair): expires any commit hold. */
    fun onStemGeneration(generation: Long) = stemSchedule.onGeneration(generation)

    /** Measured replan+build time after stems were ready, from EnginePlayer. */
    fun recordStemReplanMs(elapsedMs: Long, frozenPlan: Boolean) = stemSchedule.replan.record(elapsedMs, frozenPlan)

    /** In-place seek back with the script kept armed: this attempt's purpose returns. */
    fun onStemAttemptRevived(outId: String, inId: String, generation: Long) =
        stemSchedule.onAttemptRevived(outId to inId, generation)

    /**
     * Stem separations currently executing (prefetch lane and live two-stage).
     * The idle reap must never fire while this is non-zero: its release closes
     * the stem engine's sessions and clears the caches a running separation
     * is about to populate. Incremented in [runStemWindows] and around
     * [separateTwoStage]; every exit path decrements in `finally`.
     */
    private val stemWorkActive = AtomicInteger(0)

    internal suspend fun prepareEngineStems(
        a: Tape, b: Tape, outBounds: Pair<Double, Double>?, inBounds: Pair<Double, Double>?,
        stillWanted: () -> Boolean,
        cutoffMs: Long? = null,
        transitionStartMs: Long? = null,
        token: StemToken? = null,
        frozenPlan: Boolean = false,
    ): StemPrepOutcome {
        if (!stemsEnabled() || !stillWanted()) return StemPrepOutcome.INCOMPLETE
        fun window(tape: Tape, bounds: Pair<Double, Double>) = PendingStemWindow(
            tape.id, bounds.first, bounds.second, { tape.asset }, { tape.region(bounds) })
        val windows = listOfNotNull(outBounds?.let { window(a, it) }, inBounds?.let { window(b, it) })
        if (windows.isEmpty()) return StemPrepOutcome.INCOMPLETE
        liveStemRequests.incrementAndGet()
        try {
            // Intent telemetry: what was wanted, for which recipe window, against
            // which cutoff — execution outcomes carry the same detail keys.
            windows.forEach { w ->
                stemTelemetry(a.id, b.id, w.trackId, w.start, "schedule", 0, "target_wanted",
                    detail = "purpose=target cutoffMs=$cutoffMs transitionStartMs=$transitionStartMs windowSec=${w.end - w.start} " +
                        "qaScnetGuardOff=${com.music.bitchord.playback.djmix.DevOverrides.qaScnetGuardOff()}")
            }
            val outcome = runStemWindows(a.id, b.id, 48_000, windows,
                stemMemoryGeneration.get(), fourStemWanted(background = true), stillWanted, live = true,
                purpose = StemPurpose.TARGET, cutoffMs = cutoffMs, transitionStartMs = transitionStartMs,
                token = token, frozenPlan = frozenPlan,
                positionMs = { if (playbackTrackId() == a.id && playbackActive()) playbackPositionMs() else null })
            return when {
                outcome.scheduleRefused -> StemPrepOutcome.SCHEDULE_REFUSED
                outcome.budgetDeferred -> StemPrepOutcome.BUDGET_DEFERRED
                outcome.ready -> StemPrepOutcome.READY
                else -> StemPrepOutcome.INCOMPLETE
            }
        } finally {
            liveStemRequests.decrementAndGet()
        }
    }

    /** Measured per-chunk rate for a lookahead window, or the conservative cold assumption. */
    internal fun estimateStemWindowMs(spanSeconds: Double): Long? {
        if (!spanSeconds.isFinite() || spanSeconds <= 0.0) return null
        stemSchedule.timings.rememberedEstimateMs(spanSeconds)?.let { return it }
        val chunks = StemChunks.count(spanSeconds)
        if (chunks <= 0) return null
        return (42_000.0 * (chunks + FIRST_CHUNK_EXTRA_RATIO)).toLong()
    }

    /** Whether the exact lookahead window for this tape's asset is already cached as four stems. */
    internal fun lookaheadWindowCovered(tape: Tape, window: Pair<Double, Double>?): Boolean {
        if (window == null) return false
        if (!window.first.isFinite() || !window.second.isFinite() || window.second <= window.first) return false
        return stemSeparator.hasCachedCoverage(
            stemAssetKey(tape.id, tape.asset), 48_000, window.first, window.second,
            fourStemWanted(background = true),
        )
    }

    /**
     * Speculative exact windows for the next pair (B -> C) on the background stem lane.
     * Same tape asset keys as [prepareEngineStems]; live=false, purpose PREFETCH and a
     * pair-scoped prefetch token. Never issues a target, arms, replans or touches selection.
     * OUT (B) runs first, then IN (C). [remainingMs] is all the time the pair still has, on both sides of the
     * current mix: work the commit stops keeps its finished chunks and goes on after the handover. Windows
     * that cannot all fit are not started, a mix that names both songs takes nothing less.
     */
    internal suspend fun prepareLookaheadStems(
        b: Tape,
        c: Tape,
        windows: Pair<Pair<Double, Double>?, Pair<Double, Double>?>,
        stillWanted: () -> Boolean,
        remainingMs: () -> Long? = { null },
        unwantedReason: () -> String? = { null },
        onWindowOutcome: ((PendingStemWindow, String, String?, Long) -> Unit)? = null,
    ): StemPrepOutcome {
        if (!stemsEnabled() || !stillWanted()) return StemPrepOutcome.INCOMPLETE
        fun window(tape: Tape, bounds: Pair<Double, Double>?): PendingStemWindow? = bounds?.let {
            PendingStemWindow(tape.id, it.first, it.second, { tape.asset }, { tape.region(it) })
        }
        val pending = listOfNotNull(window(b, windows.first), window(c, windows.second))
        if (pending.isEmpty()) return StemPrepOutcome.INCOMPLETE
        val token = stemSchedule.beginPrefetch(b.id to c.id,
            throughMix = com.music.bitchord.playback.djmix.DevOverrides.qaStemsThroughMix())
        val memoryGeneration = stemMemoryGeneration.get()
        val outcome = runStemWindows(
            b.id, c.id, 48_000, pending, memoryGeneration, fourStemWanted(background = true),
            stillWanted, live = false, purpose = StemPurpose.PREFETCH, token = token,
            windowGate = { w ->
                val left = remainingMs()
                val needed = uncoveredRemainingSecs(pending.map { it.start to it.end }, pending.indexOf(w),
                    chunksDone = { chunksDone(pending[it]) }) { idx ->
                    val other = pending[idx]
                    other.version()?.let { stemSeparator.hasCachedCoverage(stemAssetKey(other.trackId, it), 48_000,
                        other.start, other.end, fourStemWanted(background = true)) } == true
                }.sumOf { estimateStemWindowMs(it) ?: 0L }
                if (left != null && needed > left) "no_time_before_deadline" else null
            },
            onWindowOutcome = onWindowOutcome,
            unwantedReason = unwantedReason,
        )
        return when {
            outcome.scheduleRefused -> StemPrepOutcome.SCHEDULE_REFUSED
            outcome.budgetDeferred -> StemPrepOutcome.BUDGET_DEFERRED
            outcome.ready -> StemPrepOutcome.READY
            else -> StemPrepOutcome.INCOMPLETE
        }
    }

    /** Current/next queue entry, independent of the live pair preparation deadline. */
    /**
     * Craft 7 fresh-stem budget for the pair's outgoing track: NOMINAL thermal, battery > 20%,
     * and >= 45 s lead to the transition start (prefetch: the analysis exit; a cold
     * target at admission and again at the fresh-separation boundary: the real
     * transition start when known — never the commit deadline). The lead rule
     * never kills an already-admitted target mid-window (its cutoff deadline and
     * measured estimate govern it). Cached windows never consult this.
     * The peak is what this phone's model takes for a chunk ([freshStemPeakBytes]): the staged SCNet fits the
     * stem memory budget, anything else defers with `stem_memory_budget` (telemetry detail
     * `budget_stem_memory_budget`) before any decode or session opens. Whether the app has room for it right now is
     * asked separately, while the window waits its turn ([appMemoryWait]).
     */
    private fun analysisExitMs(outId: String): Long? {
        val out = results[outId] ?: return null
        val exitSec = out.mixOutTime.takeIf { it.isFinite() && it > 0.0 }
            ?: out.outroStartTime.takeIf { it.isFinite() && it > 0.0 }
        return exitSec?.let { (it * 1000.0).roundToLong() }
    }

    private fun freshStemDeferReason(
        outId: String,
        purpose: StemPurpose = StemPurpose.PREFETCH,
        admission: Boolean = true,
        transitionStartMs: Long? = null,
        positionMs: () -> Long? = { null },
    ): String? {
        val analysisLeadMs = StemBudgetGate.leadTimeMs(
            playbackTrackId(), outId, playbackPositionMs(), analysisExitMs(outId),
        )
        // Cold-target admission judges the real transition start when the target
        // supplied one: the analysis exit can be stale in both directions (a
        // stale-early exit would veto a target that really has >= 45 s). Real
        // timing unavailable (no transition start, position supplier null while
        // paused/inactive) keeps the analysis lead — the existing fallback.
        val effectiveLeadMs = if (purpose == StemPurpose.TARGET && admission) {
            targetLeadMs(transitionStartMs, positionMs()) ?: analysisLeadMs
        } else analysisLeadMs
        val leadMs = leadTimeForPurpose(
            purpose,
            effectiveLeadMs,
            rateMeasured = stemSchedule.timings.estimateMs(1.0) != null,
            admission = admission,
        )
        return StemBudgetGate.deferReason(
            StemBudgetGate.thermalStatus(context),
            StemBudgetGate.batteryPercent(context),
            leadMs,
            // Settled at admission. The abort poll asks again ten times a second, and a running chunk's peak is no news.
            peakIncrementBytes = if (admission) freshStemPeakBytes() else 0L,
            // QA-only override (see DevOverrides.qaScnetGuardOff): lets a test
            // build run fresh SCNet past the memory budget. Logged at admission.
            acceleratorCertified = com.music.bitchord.playback.djmix.DevOverrides.qaScnetGuardOff(),
        )
    }

    /**
     * Fresh-separation boundary recheck (review-2 N2 remainder): same budget
     * guard as admission, but a cold target's lead is judged on its real
     * transition-start timing ([boundaryLeadMs]) at the moment separation is
     * about to start — after the admission wait, the stem lane, the shared
     * permit and decode. Prefetch keeps the analysis lead; cached windows
     * never reach here. Never called from the mid-window abort poll.
     */
    private fun freshSeparationDeferReason(
        outId: String,
        purpose: StemPurpose,
        transitionStartMs: Long?,
        positionMs: () -> Long?,
    ): String? {
        val leadMs = boundaryLeadMs(
            purpose,
            transitionStartMs,
            positionMs(),
            StemBudgetGate.leadTimeMs(playbackTrackId(), outId, playbackPositionMs(), analysisExitMs(outId)),
            rateMeasured = stemSchedule.timings.estimateMs(1.0) != null,
        )
        return StemBudgetGate.deferReason(
            StemBudgetGate.thermalStatus(context),
            StemBudgetGate.batteryPercent(context),
            leadMs,
            peakIncrementBytes = freshStemPeakBytes(),
            acceleratorCertified = com.music.bitchord.playback.djmix.DevOverrides.qaScnetGuardOff(),
        )
    }

    /** What one chunk really takes here: the staged model where this phone has it, else the figure that always refuses. */
    private fun freshStemPeakBytes(): Long =
        if (com.music.bitchord.playback.djmix.DevOverrides.qaScnetGuardOff()) 0L // the guard is off: nothing to look up
        else if (stemEngines.runsStaged()) StemBudgetGate.STAGED_SCNET_PEAK_INCREMENT_BYTES
        else StemBudgetGate.SCNET_CPU_PEAK_INCREMENT_BYTES

    @Volatile private var appPssReading: Pair<Long, Long>? = null

    /** The app's PSS in bytes, at most [APP_PSS_MAX_AGE_MS] old: one reading walks every mapping of the process. */
    private fun appPssBytes(): Long {
        val now = System.nanoTime() / 1_000_000L
        appPssReading?.takeIf { now - it.first < APP_PSS_MAX_AGE_MS }?.let { return it.second }
        return (android.os.Debug.getPss() * 1024L).also { appPssReading = now to it }
    }

    /** [heldBytes]: tracks of this same window the app already holds from an interrupted run. */
    private fun appMemoryWait(windowSec: Double, heldBytes: Long): String? =
        if (com.music.bitchord.playback.djmix.DevOverrides.qaScnetGuardOff()) null
        else StemBudgetGate.appMemoryWait((appPssBytes() - heldBytes).coerceAtLeast(1L), windowSec)

    /** The window whose interrupted separation the engine holds. */
    @Volatile private var interruptedStems: Pair<Triple<String, Double, Double>, ParkedJob>? = null

    private fun interruptedJob(window: PendingStemWindow): ParkedJob? {
        val (key, job) = interruptedStems ?: return null
        return job.takeIf { key == Triple(window.trackId, window.start, window.end) && stemEngines.resumable() === job }
    }

    private fun chunksDone(window: PendingStemWindow): Int = interruptedJob(window)?.chunks ?: 0

    /**
     * The plan for this pair is known to want no stems: stop its speculative prefetch and keep it
     * from restarting for the same pair. The cache is untouched, so stems already separated can
     * still serve another mix. Exact target work (if a later plan wants stems) is a separate lane.
     */
    @Synchronized
    fun stopStemPrefetchForPair(outId: String, inId: String) {
        val pair = stemPrefetchPair ?: return
        if (pair.first != outId || pair.second != inId) return
        if (stemPrefetchComplete) return
        stemPrefetchComplete = true
        stemPrefetchJob?.cancel()
    }

    @Synchronized
    fun requestStemPrefetch(outId: String, inId: String, sampleRate: Int = 48_000) {
        if (released || !stemsEnabled() || outId.isBlank() || inId.isBlank()) return
        val pair = Triple(outId, inId, sampleRate)
        if (stemPrefetchPair == pair && (stemPrefetchComplete || stemPrefetchJob?.isActive == true)) return
        stemPrefetchJob?.cancel()
        stemPrefetchPair = pair
        stemPrefetchComplete = false
        stemPrefetchJob = sourceResolutionScope.launch {
            try {
                // The prefetch owns its relevance: it stays wanted until a different pair replaces it.
                // An analysis cancel (a timed-out or retried prep) is not a reason to throw away SCNet.
                // Wave 6: the schedule gate (inside preparePairAndStems) additionally
                // stops this lane at admission/abort when its purpose is gone.
                if (preparePairAndStems(outId, inId, sampleRate, stillWanted = { stemPrefetchPair == pair })) synchronized(this@TrackAnalyzer) {
                    if (stemPrefetchPair == pair) stemPrefetchComplete = true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AnalysisLog.warn("Queue stems unavailable for $outId->$inId", error)
            }
        }
    }

    /**
     * Why background stems must hold off right now, or null. Analysis of the pair, the pair's floor
     * preparation (analysis restore through PREPARED), its required decodes, a native session build
     * and a rendering mix all outrank stem separation.
     */
    private fun currentStemYieldReason(): String? = stemYieldReason(
        mixCritical = AudioCriticalWindow.isActive(),
        renderBuilding = DjmixHeavyJobLock.renderBuildActive,
        analysisPending = running.isNotEmpty(),
        decodePending = PrepPriority.decodePending,
        planningPending = PrepPriority.planningPending,
        floorPending = PrepPriority.floorPending(),
    )

    /** Targeted stems for an already-armed pair yield only to the audio path, an active
     * render build, or analysis of their own pair — never to later tracks or other pairs. */
    private fun liveStemYieldReason(outId: String, inId: String): String? = stemYieldReason(
        mixCritical = AudioCriticalWindow.isActive(),
        renderBuilding = DjmixHeavyJobLock.renderBuildActive,
        analysisPending = outId in running || inId in running,
        decodePending = false,
        planningPending = false,
        floorPending = false,
    )

    /**
     * Queue-worker pair prep warms actual CPU stems after FULL analysis.
     *
     * Priority: next-pair analysis, floor preparation and decode always beat stems. A window is only
     * admitted while nothing pair-critical is pending (the wait holds no permit and no lane), and a
     * window that is running when analysis or a floor preparation arrives stops at once (a chunk in
     * flight is preempted, see [OrtStemEngine]), releases the shared heavy-job permit and is resumed
     * afterwards. Nothing here disables stems or shortens a window.
     *
     * [stillWanted] says whether the pair that asked for these stems is still the one that matters;
     * by default a track the analyzer has cancelled stops being wanted.
     */
    suspend fun preparePairAndStems(
        outId: String,
        inId: String,
        sampleRate: Int = 48_000,
        stillWanted: (() -> Boolean)? = null,
    ): Boolean {
        if (released || sampleRate <= 0) return false
        if (!PrepThermalGate.awaitReady({ PrepThermalGate.currentStatus(context) }) {
                released || stopped
            }) return false
        val outReady = ensureFullAnalysis(outId)
        val inReady = ensureFullAnalysis(inId)
        if (!stemsEnabled()) return false
        var complete = outReady && inReady
        val memoryGeneration = stemMemoryGeneration.get()
        // A cached 2-stem split does not satisfy a wanted 4-stem model (it is only the resumable Stage A).
        // Same predicate as the separation below, so coverage never demands what this lane won't produce.
        val requireFourStems = fourStemWanted(background = true)
        var anyPlanned = false
        val deckWindows = mutableListOf<List<PendingStemWindow>>()
        for ((id, outgoing) in listOf(outId to true, inId to false)) {
            if (!(if (outgoing) outReady else inReady)) continue
            currentCoroutineContext().ensureActive()
            val source = BackgroundTrackResolver(context, cache).resolve(
                id, sourceAnalysisUris[id] ?: analysisUris[id], results[id]?.duration,
            )
            if (source == null) { complete = false; continue }
            val analysis = results[id]
            if (analysis == null) { complete = false; continue }
            // Plan around what the cache already holds: tiles shift whenever the track's audible end is
            // refined or the prefetch is retried, and a shifted tile is not contained by an earlier one.
            val windows = stemPrefetchWindows(analysis.duration, analysis.contentEndTime, outgoing) { from, span ->
                val version = loopAssetVersion(id, source.uri)
                version?.let { stemSeparator.cachedCoverageEndSec(stemAssetKey(id, it), sampleRate, from, span, requireFourStems) }
            }
            if (windows.isNotEmpty()) anyPlanned = true
            else if (stemPrefetchWindows(analysis.duration, analysis.contentEndTime, outgoing).isEmpty()) complete = false
            else {
                anyPlanned = true
                stemTelemetry(outId, inId, id, 0.0, "window", 0, "covered")
            }
            // Warm the likely exit and first incoming cue before filling either
            // deck's remaining span: order each deck's tiles by proximity to its
            // analysed anchor (mix-out outgoing, mix-in incoming) instead of a
            // blind reverse. Same window set — order only, stems unaffected.
            val anchorSec = if (outgoing) {
                analysis.mixOutTime.takeIf { it.isFinite() && it > 0.0 }
                    ?: analysis.outroStartTime.takeIf { it.isFinite() && it > 0.0 }
                    ?: analysis.duration
            } else {
                analysis.mixInTime.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            }
            deckWindows += orderStemWindowsByAnchor(windows, anchorSec).map { (start, end) ->
                PendingStemWindow(id, start, end, { loopAssetVersion(id, source.uri) }) {
                    StemWindowPlanner.sliceLoopRegion(
                        loopRegion(id, source.uri, source.durationSeconds, start, end, sampleRate),
                        sampleRate, start, end,
                    )
                }
            }
        }
        val pending = (0 until (deckWindows.maxOfOrNull { it.size } ?: 0)).flatMap { index ->
            deckWindows.mapNotNull { it.getOrNull(index) }
        }
        if (pending.isNotEmpty()) {
            val deferReason = freshStemDeferReason(outId)
            if (deferReason != null) {
                // No decode, no ORT, no waiting for the battery/thermal state: cached stems stay
                // available and the planner uses the zero-latency filter/ERB fallback instead.
                stemTelemetry(outId, inId, outId, pending.first().start, "window", 0, "deferred",
                    detail = "budget_$deferReason")
                return false
            }
        }
        if (pending.isNotEmpty() && com.music.bitchord.playback.djmix.DevOverrides.qaScnetGuardOff()) {
            stemTelemetry(outId, inId, outId, pending.first().start, "schedule", 0, "scnet_guard_override",
                detail = "qaScnetGuardOff=true backend=cpu")
        }
        val token = stemSchedule.beginPrefetch(outId to inId)
        val outcome = runStemWindows(outId, inId, sampleRate, pending, memoryGeneration, requireFourStems, stillWanted,
            purpose = StemPurpose.PREFETCH, token = token)
        return complete && anyPlanned && outcome.ready
    }

    private suspend fun runStemWindows(
        outId: String, inId: String, sampleRate: Int, pending: List<PendingStemWindow>,
        memoryGeneration: Long, requireFourStems: Boolean, stillWanted: (() -> Boolean)?, live: Boolean = false,
        purpose: StemPurpose = StemPurpose.PREFETCH, cutoffMs: Long? = null,
        transitionStartMs: Long? = null,
        token: StemToken? = null,
        frozenPlan: Boolean = false,
        positionMs: () -> Long? = { null },
        /** Lookahead-only gate: returns a skip reason when this window must not start. */
        windowGate: ((PendingStemWindow) -> String?)? = null,
        /** Lookahead-only per-window outcome: computed/covered/aborted + reason + seconds. */
        onWindowOutcome: ((PendingStemWindow, String, String?, Long) -> Unit)? = null,
        /** Lookahead-only reason when [stillWanted] turns false. */
        unwantedReason: (() -> String?)? = null,
    ): StemRunOutcome {
        // No token (defensive): mint a prefetch token so decide() still works;
        // the live lane always passes the EnginePlayer-issued token.
        val gateToken = token ?: stemSchedule.beginPrefetch(outId to inId)
        val scheduleStopped = AtomicBoolean(false)
        // Remaining time before this job's cutoff DEADLINE, in the caller's
        // timeline; null when unknown (estimate then never refuses). The 45 s
        // lead rule judges transitionStartMs instead — see freshStemDeferReason
        // and freshSeparationDeferReason; this estimate endpoint is unchanged.
        fun remainingMs(): Long? {
            val cutoff = cutoffMs ?: return null
            val pos = positionMs() ?: return null
            return (cutoff - pos).coerceAtLeast(0L)
        }
        fun refusal(reason: String, trackId: String, startSec: Double, estMs: Long?) {
            stemTelemetry(outId, inId, trackId, startSec, "schedule", 0, "refused",
                detail = "purpose=${purpose.name.lowercase()} decision=$reason gen=${gateToken.generation} " +
                    "estMs=$estMs remainingMs=${remainingMs()} cutoffMs=$cutoffMs")
        }
        // Wave 5 PSS: hold the idle reap off for the whole stem lane, then
        // re-arm it on exit (below) — stem completion is a reap trigger the
        // analysis-finish path cannot see.
        stemWorkActive.incrementAndGet()
        try {
        var complete = true
        // The first separation of this run pays the cold first-chunk premium; later windows are warm.
        var separatedAny = false
        fun yieldToLive() = !live && liveStemRequests.get() > 0
        for ((windowIndex, pendingWindow) in pending.withIndex()) {
            val (id, start, end, assetVersion, read) = pendingWindow
            val window = start to end
            val windowBeganAt = elapsedNow()
            var windowOutcome: Pair<String, String?>? = null
            val lastAbortReason = AtomicReference<String?>(null)
            val lastResultStatus = AtomicReference<String?>(null)
            fun reportWindow(result: String, reason: String?) {
                if (windowOutcome != null) return
                windowOutcome = result to reason
                onWindowOutcome?.invoke(pendingWindow, result, reason, elapsedNow() - windowBeganAt)
            }
            try {
            val wantFourForWindow = requireFourStems && stemSeparator.fourStemAllowed()
            val wanted = { stillWanted?.invoke() ?: (id !in cancelled) }
            fun exactWindowCached(): Boolean {
                val v = assetVersion()
                return v != null && stemSeparator.hasCachedCoverage(
                    stemAssetKey(id, v), sampleRate, start, end, wantFourForWindow,
                )
            }
            // Already separated and cached: nothing to queue, no permit to take, no decode to pay.
            val version = assetVersion()
            if (version != null && stemSeparator.hasCachedCoverage(stemAssetKey(id, version), sampleRate, start, end, wantFourForWindow)) {
                stemTelemetry(outId, inId, id, start, "window", 0, "covered")
                reportWindow("covered", null)
                continue
            }
            val lookaheadGateReason = windowGate?.invoke(pendingWindow)
            if (lookaheadGateReason != null) {
                reportWindow("aborted", lookaheadGateReason)
                complete = false
                continue
            }
            // Wave 6 schedule gate: never start a window whose purpose is gone
            // (target issued for this pair, pair closed) or whose measured
            // estimate cannot beat the target cutoff. Cached coverage above
            // never consults the gate, and cached later windows are excluded
            // from the estimate (they cost no separation). Partial-overlap
            // reuse is deliberately not attempted for the uncovered remainder:
            // separation chunk framing depends on the region start, so splicing
            // a cached tile's stems with a fresh remainder would change samples
            // at the seam — only full containment (the covered check) is exact.
            // A prefetch under the commit→handover hold does NOT refuse here:
            // it falls through to awaitStemAdmission, which waits out the hold
            // (yield) and then runs — the request is never lost.
            // A target is judged whole: a mix that names both songs takes nothing less, so one song's
            // stems alone would be work for nobody.
            fun uncoveredSecs() = uncoveredRemainingSecs(
                pending.map { it.start to it.end }, windowIndex, chunksDone = { chunksDone(pending[it]) },
            ) { idx ->
                val w = pending[idx]
                val v = w.version()
                v != null && stemSeparator.hasCachedCoverage(
                    stemAssetKey(w.trackId, v), sampleRate, w.start, w.end,
                    requireFourStems && stemSeparator.fourStemAllowed(),
                )
            }
            var remainingUncoveredSecs = uncoveredSecs()
            val firstChunkExtraAtAdmission = !separatedAny
            val gate = stemSchedule.admission(
                purpose, gateToken, remainingUncoveredSecs, remainingMs(), frozenPlan, firstChunkExtraAtAdmission,
            )
            if (gate != StemGateDecision.RUN && gate != StemGateDecision.STOP_COMMIT_HANDOVER) {
                refusal(gate.name, id, start,
                    stemSchedule.estimatedRemainingMs(remainingUncoveredSecs, 0L, frozenPlan, firstChunkExtraAtAdmission))
                scheduleStopped.set(true)
                reportWindow("aborted", gate.name)
                return StemRunOutcome(ready = false, scheduleRefused = true)
            }
            val deferReason = freshStemDeferReason(
                outId, purpose, transitionStartMs = transitionStartMs, positionMs = positionMs,
            )
            if (deferReason != null) {
                stemTelemetry(outId, inId, id, start, "window", 0, "deferred", detail = "budget_$deferReason")
                // The target window is wider than the plan's own. Cached stems around its middle may
                // still cover the exact one, so only a target with nothing cached is settled here.
                val middle = (start + end) / 2
                val cachedInside = version != null && stemSeparator.hasCachedCoverage(
                    stemAssetKey(id, version), sampleRate, maxOf(start, middle - .5), minOf(end, middle + .5), wantFourForWindow)
                reportWindow("aborted", "budget_$deferReason")
                return StemRunOutcome(ready = false, scheduleRefused = false, budgetDeferred = !cachedInside)
            }
            val memoryTrace = ProcessMemory.Trace.start()
            val thermalInterrupted = AtomicBoolean(false)
            val yielded = AtomicBoolean(false)
            val windowReady = AtomicBoolean(false)
            val boundaryDeferred = AtomicBoolean(false)
            separatedAny = true
            var firstChunkOfAttempt = firstChunkExtraAtAdmission
            try {
            do {
                thermalInterrupted.set(false)
                yielded.set(false)
                if (!PrepThermalGate.awaitReady({ PrepThermalGate.currentStatus(context) }) {
                        released || stopped || !stemsEnabled() || !wanted() || memoryGeneration != stemMemoryGeneration.get()
                    }) {
                    reportWindow("aborted", unwantedReason?.invoke() ?: lastAbortReason.get() ?: "thermal_wait")
                    return StemRunOutcome(ready = false, scheduleRefused = scheduleStopped.get())
                }
                // Hold off, holding nothing, while higher-priority work needs the cores.
                // A prefetch under the commit→handover hold waits here (yield) and
                // resumes by itself at handover — never refused, never lost, and
                // cancellable via giveUp when the pair is superseded. The wait does
                // not count as active stem work, so the idle reaper may still drop
                // an idle loaded model while a paused blend holds the wait open.
                stemWorkActive.decrementAndGet()
                val admitted = try {
                    awaitStemAdmission(
                        yieldReason = {
                            if (!live && stemSchedule.decide(purpose, gateToken, null, null) == StemGateDecision.STOP_COMMIT_HANDOVER) {
                                "commit_handover"
                            } else (if (live) liveStemYieldReason(outId, inId)
                            else currentStemYieldReason() ?: if (yieldToLive()) "live_stems" else null)
                                // Last: it reads the process's memory. Bounded like the others, by [wanted].
                                ?: appMemoryWait(end - start, interruptedJob(pendingWindow)?.bytes ?: 0L)
                        },
                        giveUp = {
                            released || stopped || !stemsEnabled() || !wanted() ||
                                memoryGeneration != stemMemoryGeneration.get()
                        },
                        coverageReady = ::exactWindowCached,
                        onWaiting = { reason ->
                            Log.i(TAG, "stem window held: reason=$reason track=$id start=${"%.1f".format(Locale.ROOT, start)}s")
                            stemTelemetry(outId, inId, id, start, "yield", 0, reason,
                                memoryFields = memoryTrace.fields())
                        },
                    )
                } finally {
                    stemWorkActive.incrementAndGet()
                }
                if (!admitted) {
                    reportWindow("aborted", unwantedReason?.invoke() ?: lastAbortReason.get() ?: "not_admitted")
                    return StemRunOutcome(ready = false, scheduleRefused = scheduleStopped.get())
                }
                if (exactWindowCached()) {
                    stemTelemetry(outId, inId, id, start, "window", 0, "covered")
                    reportWindow("covered", null)
                    windowReady.set(true)
                    lastResultStatus.set("covered")
                    break
                }
                if (!stemMemorySufficient(128L * 1024 * 1024)) {
                    reportWindow("aborted", "low_memory")
                    return StemRunOutcome(ready = false, scheduleRefused = scheduleStopped.get())
                }
                val retryGateReason = windowGate?.invoke(pendingWindow)
                if (retryGateReason != null) {
                    reportWindow("aborted", retryGateReason)
                    return StemRunOutcome(ready = false, scheduleRefused = scheduleStopped.get())
                }
                val heldBefore = stemEngines.resumable()
                val passSecs = secondsAfterChunks(end - start, chunksDone(pendingWindow))
                remainingUncoveredSecs = uncoveredSecs()
                val analysisSince = AtomicLong()
                // One process-wide stem lane + shared analysis memory permit. No 18 s live wrapper.
                suspendCancellableCoroutine<Unit> { continuation ->
                    val abortCause = AtomicReference<String?>(null)
                    val future = DjmixHeavyJobLock.submitStems(generation = gateToken.generation, block = { token ->
                        var began = elapsedNow()
                        val abort = {
                            val thermalPause = PrepThermalGate.shouldPause(PrepThermalGate.currentStatus(context))
                            if (thermalPause) thermalInterrupted.set(true)
                            val budgetDeferred = freshStemDeferReason(outId, purpose, admission = false)
                            val scheduleCause = stemSchedule.abortCause(
                                purpose, gateToken, remainingUncoveredSecs,
                                elapsedNow() - began, remainingMs(), frozenPlan, firstChunkOfAttempt,
                            )
                            if (scheduleCause == "schedule_stop") scheduleStopped.set(true)
                            // Pair-critical work arriving mid-window stops it: analysis queues for the
                            // permit this job holds, a floor preparation (analysis restore through PREPARED)
                            // needs every core, and a decode that lingers is waiting for bytes or cores.
                            // Render/mix only gate admission of the next window.
                            // An analysis restored from the store is over in a tenth of a second and needs no cores.
                            val analysisPending = if (if (live) (outId in running || inId in running) else running.isNotEmpty()) {
                                analysisSince.compareAndSet(0L, elapsedNow())
                                elapsedNow() - analysisSince.get() >= STEM_ANALYSIS_GRACE_MS
                            } else { analysisSince.set(0L); false }
                            val floorPending = !live && PrepPriority.floorPending()
                            val decodeStalled = !live && PrepPriority.decodeStalled(STEM_DECODE_GRACE_MS)
                            val planningStalled = !live && PrepPriority.planningStalled(STEM_DECODE_GRACE_MS)
                            val cause = when {
                                !continuation.isActive -> "cancelled"
                                released || stopped -> "stopped"
                                !wanted() -> unwantedReason?.invoke() ?: "pair_changed"
                                // Wave 6: purpose gone (schedule_stop), or estimated
                                // REMAINING work (full estimate minus elapsed, plus
                                // later uncached windows and the measured replan) no
                                // longer beats the cutoff. An admitted job is never
                                // killed by its full-window estimate; the hard cutoff
                                // still applies via wanted(). A commit hold yields
                                // (yield_commit_handover) and retries after handover.
                                scheduleCause != null -> scheduleCause
                                memoryGeneration != stemMemoryGeneration.get() -> "memory_generation"
                                !npuStemBridge.canPrepareStems() -> "stems_unavailable"
                                token.isCancelled -> "token_cancelled"
                                budgetDeferred != null -> "budget_$budgetDeferred"
                                thermalPause -> "thermal"
                                yieldToLive() -> "yield_live_stems"
                                analysisPending -> "yield_analysis"
                                floorPending -> "yield_floor"
                                planningStalled -> "yield_planning"
                                decodeStalled -> "yield_decode"
                                !stemMemorySufficient(32L * 1024 * 1024) -> "low_memory"
                                else -> null
                            }
                            if (cause != null) {
                                abortCause.compareAndSet(null, cause)
                                lastAbortReason.compareAndSet(null, cause)
                                if (cause.startsWith("yield_")) yielded.set(true)
                            }
                            cause != null
                        }
                        val oldPriority = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrDefault(Process.THREAD_PRIORITY_BACKGROUND)
                        val oldJavaPriority = Thread.currentThread().priority
                        try {
                            Thread.currentThread().priority = Thread.MIN_PRIORITY
                            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_LOWEST) }
                            passAbort.set(abort)
                            began = elapsedNow()
                            prefetchStemWindows(
                                windows = listOf(window), enabled = ::stemsEnabled, shouldAbort = abort,
                                decode = { _, _ ->
                                    began = elapsedNow()
                                    AudioCriticalWindow.awaitIfCritical(abort)
                                    if (abort()) null else read()
                                },
                                cached = { pcm -> pcm.assetVersion?.let { asset ->
                                    stemSeparator.cachedOnly(stemAssetKey(id, asset),
                                        requireFourStems = wantFourForWindow && stemSeparator.fourStemAllowed(),
                                    ).separate(pcm.left, pcm.right, sampleRate, pcm.start)
                                } },
                                separate = { pcm ->
                                    // Fresh-separation boundary: every wait is over (admission
                                    // poll, stem lane, shared permit, decode) and the cache just
                                    // missed, so a cold target gets its last lead check here,
                                    // on real transition-start timing (never the commit
                                    // deadline), before any separation burns cores. Once
                                    // inside separateTwoStage the mid-window abort poll
                                    // (admission=false) governs and the lead rule never fires.
                                    val boundaryDefer = if (purpose == StemPurpose.TARGET) {
                                        freshSeparationDeferReason(outId, purpose, transitionStartMs, positionMs)
                                    } else null
                                    if (boundaryDefer != null) {
                                        boundaryDeferred.set(true)
                                        abortCause.compareAndSet(null, "budget_$boundaryDefer")
                                        lastAbortReason.compareAndSet(null, "budget_$boundaryDefer")
                                        stemTelemetry(outId, inId, id, window.first, "window", 0, "deferred",
                                            detail = "budget_$boundaryDefer boundary=fresh_separation purpose=target")
                                        null
                                    } else separateTwoStage(id, pcm.left, pcm.right, sampleRate, pcm.start, abort,
                                        background = true,
                                        cacheTrackId = pcm.assetVersion?.let { stemAssetKey(id, it) } ?: id,
                                        onStage = { stage, ms, status ->
                                            stemTelemetry(outId, inId, id, window.first, stage, ms, status,
                                                detail = abortCause.get(), memoryFields = memoryTrace.fields())
                                        },
                                    )
                                },
                                onResult = { start, status, stems ->
                                    lastResultStatus.set(status)
                                    // Stage A remains usable and notifies the live pair, but it cannot
                                    // permanently complete prefetch while Stage B is still available.
                                    val completeWindow = stems != null &&
                                        (stems.stemCount >= 4 || !wantFourForWindow || !stemSeparator.fourStemAllowed())
                                    windowReady.set(completeWindow && !abort())
                                    // Timing sample: only a freshly computed, complete window
                                    // of the CURRENT attempt. Cache hits and partial Stage-A
                                    // results never sample; a window that finished too late
                                    // for its cutoff still samples (dropping slow samples
                                    // would bias the rate fast), but a stale attempt's does not.
                                    if (shouldRecordTimingSample(status, completeWindow,
                                            stemSchedule.isCurrentAttempt(purpose, gateToken))) {
                                        stemSchedule.timings.record(
                                            passSecs, elapsedNow() - began, firstChunk = firstChunkOfAttempt,
                                        )
                                    }
                                    stemTelemetry(outId, inId, id, start, "window", elapsedNow() - began, status,
                                        stems?.stemCount ?: 0, detail = abortCause.get(),
                                        memoryFields = memoryTrace.fields())
                                    if (stems != null && !abort()) runCatching { onStemCacheUpdated?.invoke(id) }
                                },
                            )
                            if (continuation.isActive) continuation.resume(Unit)
                        } catch (error: Throwable) {
                            if (continuation.isActive) continuation.resumeWithException(error)
                        } finally {
                            passAbort.remove()
                            // On this thread: a cancelled caller is no longer there to note it.
                            stemEngines.resumable()?.takeIf { it !== heldBefore && it.chunks > 0 }?.let {
                                interruptedStems = Triple(id, start, end) to it
                            }
                            Thread.currentThread().priority = oldJavaPriority
                            runCatching { Process.setThreadPriority(oldPriority) }
                        }
                    }, onSkipped = { if (continuation.isActive) continuation.resume(Unit) })
                    continuation.invokeOnCancellation {
                        future.cancel(false) // native owner retains its memory permit until it returns
                        AudioCriticalWindow.wakeWaiters()
                    }
                }
                currentCoroutineContext().ensureActive()
                if (memoryGeneration != stemMemoryGeneration.get() || !stemsEnabled()) {
                    reportWindow("aborted", "memory_generation")
                    return StemRunOutcome(ready = false, scheduleRefused = scheduleStopped.get())
                }
                // Boundary budget defer: same outcome as the loop-top budget
                // defer (not a schedule refusal); stopping here avoids queuing
                // later windows behind a lead that has already collapsed.
                if (boundaryDeferred.get()) {
                    reportWindow("aborted", lastAbortReason.get() ?: "budget_deferred")
                    return StemRunOutcome(ready = false, scheduleRefused = scheduleStopped.get())
                }
                firstChunkOfAttempt = false
            } while (thermalInterrupted.get() || yielded.get())
            } finally {
                memoryTrace.close()
            }
            val windowReadyNow = windowReady.get()
            complete = complete && windowReadyNow
            if (windowReadyNow) {
                reportWindow(if (lastResultStatus.get() == "computed") "computed" else "covered", null)
            } else {
                reportWindow("aborted", unwantedReason?.invoke() ?: lastAbortReason.get()
                    ?: lastResultStatus.get() ?: "incomplete")
            }
            } catch (cancelled: CancellationException) {
                reportWindow("aborted", unwantedReason?.invoke() ?: lastAbortReason.get() ?: "cancelled")
                throw cancelled
            } catch (error: Throwable) {
                reportWindow("aborted", lastAbortReason.get() ?: error.javaClass.simpleName)
                throw error
            } finally {
                if (windowOutcome == null) {
                    reportWindow("aborted", unwantedReason?.invoke() ?: lastAbortReason.get() ?: "cancelled")
                }
            }
        }
        return StemRunOutcome(ready = complete, scheduleRefused = scheduleStopped.get())
        } finally {
            stemWorkActive.decrementAndGet()
            if (!released) scheduleModelReaper()
        }
    }

    private fun stemMemorySufficient(heapReserveBytes: Long): Boolean = runCatching {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            ?: return@runCatching false
        val info = android.app.ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        val runtime = Runtime.getRuntime()
        !info.lowMemory && info.availMem > 512L * 1024 * 1024 &&
            runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory()) > heapReserveBytes
    }.getOrDefault(false)

    private fun stemTelemetry(outId: String, inId: String, id: String, start: Double, stage: String,
        ms: Long, status: String, count: Int = 0, detail: String? = null,
        memoryFields: Map<String, Any?> = ProcessMemory.snapshotFields()) {
        val base: Map<String, Any?> = mapOf("outId" to outId, "inId" to inId, "trackId" to id,
            "startSec" to start, "stage" to stage, "status" to status, "elapsedMs" to ms.coerceAtLeast(0),
            "stemCount" to count, "backend" to "cpu") + memoryFields + EngineQaMetrics.erbFields()
        // `detail` is why a window stopped (e.g. yield_analysis, pair_changed, low_memory), so a wasted
        // SCNet run is attributable from telemetry instead of looking like "absent".
        AutomixTelemetry.event("mix.stems", if (detail != null) base + ("detail" to detail) else base)
    }

    /** [QueuePrepDelegate] for [QueuePrepRegistry]; registered by PlaybackService. */
    val queuePrepDelegate: QueuePrepDelegate = object : QueuePrepDelegate {
        override suspend fun ensureFullAnalysis(trackId: String): Boolean =
            this@TrackAnalyzer.ensureFullAnalysis(trackId)

        override suspend fun preparePairAndStems(outId: String, inId: String) {
            this@TrackAnalyzer.preparePairAndStems(outId, inId)
        }
    }

    @Volatile private var queuePrepRegistered = false

    /** Registers [queuePrepDelegate] once; safe to call from any thread. */
    fun ensureQueuePrepRegistered() {
        if (queuePrepRegistered) return
        synchronized(queuePrepLock) {
            if (queuePrepRegistered) return
            if (QueuePrepRegistry.delegate == null) {
                QueuePrepRegistry.delegate = queuePrepDelegate
            }
            queuePrepRegistered = true
        }
    }

    private val executor = wholeTrackExecutor()
    private val boundaryVocalExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(1),
        { runnable -> Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            runnable.run()
        }, "djmix-boundary-vocals").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } },
    )
    private val lookaheadQueued = AtomicBoolean(false)

    /**
     * Memory part of [StemBudgetGate] for the boundary-vocal lane, with the
     * same constants and the same accelerator exception as every other fresh
     * stem lane ([freshStemDeferReason]): CPU SCNet's measured peak exceeds
     * the stem budget, so fresh work is refused here. Thermal, battery and
     * lead stay with the abort/[canRefineBoundaryVocals] checks around this
     * lane; memory is the only part consulted here. No second rule.
     */
    private fun boundaryStemMemoryRefusal(): String? =
        StemBudgetGate.memoryRefusal(
            acceleratorCertified = com.music.bitchord.playback.djmix.DevOverrides.qaScnetGuardOff(),
        )

    /** Once per refused song: timestamp is the telemetry `ts` every event carries. */
    private fun boundaryVocalTelemetry(trackId: String, reason: String, cachedStemsUsed: Boolean) {
        AutomixTelemetry.event(
            "mix.stems",
            mapOf(
                "trackId" to trackId,
                "lane" to "boundary_vocals",
                "stage" to "memory_refused",
                "reason" to reason,
                "cachedStemsUsed" to cachedStemsUsed,
                "backend" to "cpu",
            ) + ProcessMemory.snapshotFields() + EngineQaMetrics.erbFields(),
        )
    }

    /** Publish/store baseline readiness first; optional SCNet must never own a prep deadline. */
    private fun queueBoundaryVocalRefinement(trackId: String, uri: Uri, baseline: TrackAnalysis) {
        if (!baseline.isUsable || backgroundRefused()) return
        runCatching {
            boundaryVocalExecutor.execute {
                runCatching {
                    val optionalDeadline = elapsedNow() + 12_000L
                    val abort = { released || stopped || trackId in cancelled || results[trackId] !== baseline ||
                        elapsedNow() >= optionalDeadline ||
                        running.any { it != trackId } ||
                        (foregroundTrackA != null && trackId != foregroundTrackA && trackId != foregroundTrackB) }
                    if (abort() || !npuStemBridge.canRefineBoundaryVocals()) return@runCatching
                    // Ask the stem memory rule before any stereo decode and
                    // before the heavy-job lock inside refineBoundaryVocals:
                    // fresh SCNet work refused on memory continues only from
                    // already-cached four-stem windows, otherwise the baseline
                    // already stored and published above stands unchanged.
                    val memoryReason = boundaryStemMemoryRefusal()
                    if (memoryReason != null) {
                        // Continue only when every needed window is already
                        // cached as four stems (any decode rate).
                        val windows = BoundaryVocalCurve.windows(baseline.duration)
                        val cachedStemsUsed = windows.isNotEmpty() && windows.all { (from, to) ->
                            stemSeparator.hasCachedFourStemCoverage(trackId, from, to)
                        }
                        boundaryVocalTelemetry(trackId, memoryReason, cachedStemsUsed)
                        Log.i(
                            TAG,
                            "boundary_vocals ${if (cachedStemsUsed) "cached_only" else "skipped"} " +
                                "track=$trackId reason=$memoryReason cachedStemsUsed=$cachedStemsUsed",
                        )
                        if (!cachedStemsUsed) return@runCatching
                    }
                    val refined = wholeTrackPipeline.refineBoundaryVocals(trackId, uri, baseline) {
                        abort() || !npuStemBridge.canRefineBoundaryVocals()
                    }
                    if (refined === baseline || abort() || !results.replace(trackId, baseline, refined)) return@runCatching
                    PhraseMaps.get(trackId)?.let { map -> PhraseMaps.put(trackId, SongMapEnrichment.enrich(map, refined)) }
                    if (trackId !in provisional && trackId !in sourcePending) {
                        runCatching { store.save(trackId, refined) }
                            .onFailure { AnalysisLog.warn("SCNet legacy analysis save failed for $trackId", it) }
                        runCatching { persistAnalysis(trackId, refined) }
                            .onFailure { AnalysisLog.warn("SCNet djmix analysis save failed for $trackId", it) }
                    }
                    emitUpdate(trackId)
                }.onFailure { AnalysisLog.warn("Optional SCNet analysis failed for $trackId", it) }
            }
        }.onFailure { AnalysisLog.warn("Optional SCNet analysis deferred for $trackId", it) }
    }

    /** One optional next+1 pass, admitted only after foreground analyses drain. */
    fun requestLookahead(trackId: String, uri: Uri, durationSeconds: Double): Boolean {
        if (trackId.isBlank() || lookaheadRefused() || running.isNotEmpty() ||
            hasUsableFull(trackId) || !lookaheadQueued.compareAndSet(false, true)) return false
        val foregroundSequence = requestSeq.get()
        return runCatching {
            executor.execute {
                try {
                    if (requestSeq.get() == foregroundSequence && running.isEmpty() && !lookaheadRefused()) {
                        val analysisUri = if (uri.authority == "source" && uri.getQueryParameter("v") == null) {
                            sourceAnalysisUris[trackId] ?: return@execute
                        } else uri
                        request(trackId, analysisUri, durationSeconds, { !lookaheadRefused() }, lookahead = true)
                    }
                } finally {
                    lookaheadQueued.set(false)
                }
            }
            true
        }.getOrElse {
            lookaheadQueued.set(false)
            false
        }
    }

    private fun lookaheadRefused(): Boolean {
        if (released || stopped || !AutomixModels.isReady()) return true
        val status = PrepThermalGate.currentStatus(context) ?: return true
        return status >= PowerManager.THERMAL_STATUS_MODERATE || PrepThermalGate.shouldPause(status)
    }

    /**
     * The next track's opening. It does not wait behind a whole-song decode.
     * Inference still takes [modelLock], so the two passes never share a session.
     */
    private val headExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            // vc104 PR-4: pin the head-analysis worker to background priority from creation.
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            runnable.run()
        }, "bitchord-smart-analysis-head").apply {
            isDaemon = true
        }
    }

    /**
     * Elapsed-realtime deadline until which analysis stays off the cores.
     * Written from the playback tick, read from the analysis threads.
     */
    @Volatile private var yieldUntilElapsed = 0L

    // djmix14: in-RAM PCM region cache (4 entries, ~24 MB).
    private val loopCache = LoopRegionCache()
    /** Exposed for the controller's cold-lead budget gate. */
    fun loopRegionCached(trackId: String, sampleRate: Int, fromSec: Double, toSec: Double): Boolean =
        (analysisUris[trackId] ?: sourceAnalysisUris[trackId])?.let { uri ->
            loopAssetVersion(trackId, uri)?.let { loopCache.contains("$trackId|$it", sampleRate, fromSec, toSec) }
        } == true
    /** The cache itself (tests + budget gate). */
    fun loopRegionCache(): LoopRegionCache = loopCache

    /**
     * What is known about [trackId] right now: never a computation, never a
     * block. Returns an empty analysis for anything not yet finished.
     */
    fun analysisFor(trackId: String): TrackAnalysis = results[trackId] ?: TrackAnalysis(trackId = trackId)

    /**
     * Discards a cached analysis so the next request re-earns it. A stored analysis that
     * cannot produce any placement must not leave that pair without a mix for the song.
     * Returns false when there was nothing to discard.
     */
    fun invalidateAnalysis(trackId: String): Boolean {
        if (trackId.isBlank() || stopped) return false
        running.cancel(trackId)
        transientRetries.reset(trackId)
        structureRestoreMisses.reset(trackId)
        val hadAnalysis = results.remove(trackId) != null || store.load(trackId) != null
        provisional.remove(trackId)
        restoreAttempted.remove(trackId)
        shortDecodes.remove(trackId)
        failed.remove(trackId)
        stalled.remove(trackId)
        cancelled.remove(trackId)
        renditionInputVersions.remove(trackId)
        forceRefresh.add(trackId)
        structureAttempts.remove(trackId)
        runCatching { store.invalidate(trackId) }
        Log.i(TAG, "Invalidated cached analysis for $trackId (hadAnalysis=$hadAnalysis)")
        return true
    }

    /** Looks [trackId] up on disk, once, off the playback thread. */
    private fun restoreOnce(trackId: String) {
        if (results.containsKey(trackId)) return
        if (trackId in forceRefresh) return
        if (!restoreAttempted.add(trackId)) return
        ioExecutor.execute {
            try {
                // AE3 djmix.db first: a fresh HEAD_TAIL/FULL row restores without ORT.
                if (storeBridge.restoreFromDjmixStore(trackId) || results.containsKey(trackId)) return@execute
                // When djmix.db is active, a DB miss or stale row must earn a fresh row
                // instead of reviving legacy JSON (which lacks source hash and whole-track
                // beats) into a QUALITY_FULL scalar that bypasses sections_int8.ort.
                // Keep the legacy JSON fallback only when djmix.db is unavailable.
                if (storeBridge.djmixStore != null) return@execute
                val stored = store.load(trackId)?.let {
                    it.copy(provenance = it.provenance?.detached() ?: TrackAnalysisProvenance.UNKNOWN)
                } ?: return@execute
                if (results.putIfAbsent(trackId, stored) == null) {
                    Log.d(TAG, "Restored analysis for $trackId: bpm=${stored.bpm} conf=${stored.beatConfidence}")
                    emitUpdate(trackId)
                }
            } catch (error: Throwable) {
                recordAnalysisFailure(
                    AnalysisFailure(AnalysisFailureStage.STORE, "restore", trackId, error.javaClass.name), error,
                )
                Log.w(TAG, "Restore of $trackId failed", error)
            }
        }
    }

    /** Emits [trackId] on [analysisUpdates] (never blocks; buffer is 64). */
    /**
     * Bundled analysis models verify asynchronously after service start. A foreground request that
     * arrives before readiness used to be dropped silently, which left the mix machine PREPARING
     * until the near-EOF watchdog. Wait for the next availability generation and resubmit exactly
     * once per `(trackId, generation)`; a model set that never becomes ready simply never resubmits.
     */
    private fun resubmitWhenModelsReady(
        trackId: String,
        uri: Uri,
        durationSeconds: Double,
        backgroundActive: (() -> Boolean)?,
        lookahead: Boolean,
    ) {
        if (stopped || released) return
        val key = trackId to AutomixModels.availabilityGeneration.value
        if (!modelResubmits.add(key)) return
        if (modelResubmits.size > MODEL_RESUBMIT_CAP) {
            // Bounded memory: forget the oldest generation keys rather than growing forever.
            modelResubmits.removeAll { it.second < key.second - 8L }
            if (modelResubmits.size > MODEL_RESUBMIT_CAP) modelResubmits.clear()
        }
        sourceResolutionScope.launch {
            val next = runCatching {
                withTimeoutOrNull(MODEL_RESUBMIT_TIMEOUT_MS) {
                    AutomixModels.availabilityGeneration.first { it > key.second }
                }
            }.getOrNull() ?: run {
                // Never became ready: allow one later request to try again, but do not spin here.
                modelResubmits.remove(key)
                return@launch
            }
            if (stopped || released) return@launch
            if (backgroundActive == null && !lookahead &&
                (foregroundTrackA != null || foregroundTrackB != null) &&
                trackId != foregroundTrackA && trackId != foregroundTrackB) return@launch
            if (!AutomixModels.isReady()) {
                // A newer generation can arrive without readiness (partial verification). Wait for
                // the following generation instead of re-entering `request` in a loop.
                modelResubmits.remove(key)
                resubmitWhenModelsReady(trackId, uri, durationSeconds, backgroundActive, lookahead)
                return@launch
            }
            if (next <= key.second) return@launch
            request(trackId, uri, durationSeconds, backgroundActive, lookahead)
        }
    }

    private fun emitUpdate(trackId: String) {
        backgroundUpdates.update { it + 1 }
        _analysisUpdates.tryEmit(trackId)
    }

    /** Disk load from a compute thread, via the I/O pool with a hard timeout. */
    private fun loadFromDisk(trackId: String): TrackAnalysis? = try {
        ioExecutor.submit<TrackAnalysis?> {
            store.load(trackId)?.let {
                it.copy(provenance = it.provenance?.detached() ?: TrackAnalysisProvenance.UNKNOWN)
            }
        }.get(STORE_LOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    } catch (error: Throwable) {
        recordAnalysisFailure(AnalysisFailure(AnalysisFailureStage.STORE, "load", trackId, error.javaClass.name), error)
        null
    }

    /** Head-byte fetches run on the I/O pool, not the audio thread. */
    private fun requestHeadAsync(analysisUri: Uri) {
        try {
            ioExecutor.execute {
                try {
                    cache.requestAnalysisHead(analysisUri)
                } catch (error: Throwable) {
                    recordAnalysisFailure(
                        AnalysisFailure(AnalysisFailureStage.HEAD, "request", analysisUri.toString(), error.javaClass.name), error,
                    )
                }
            }
        } catch (error: Throwable) {
            recordAnalysisFailure(
                AnalysisFailure(AnalysisFailureStage.HEAD, "dispatch", analysisUri.toString(), error.javaClass.name), error,
            )
            try {
                cache.requestAnalysisHead(analysisUri)
            } catch (fallbackError: Throwable) {
                recordAnalysisFailure(
                    AnalysisFailure(AnalysisFailureStage.HEAD, "fallback_request", analysisUri.toString(), fallbackError.javaClass.name),
                    fallbackError,
                )
            }
        }
    }

    /** Cancels pending ORT release (a new analysis arrived). */
    private fun cancelModelReaper() {
        idleModelRelease.cancel()
    }

    /**
     * Releases ORT sessions after [MODEL_IDLE_REAP_MS] idle (cancelled by new
     * work). A check that fires mid-pass reschedules itself — see
     * [IdleReleaseScheduler] — so the release cannot be lost to one busy fire.
     */
    private fun scheduleModelReaper() {
        try {
            // Wave 5 PSS: stem work is not in the analysis registry, so the
            // old predicate (`running.isEmpty()` alone) fired the reap in
            // the middle of a stem separation — releasing analysis sessions
            // early and, worse, never re-arming afterwards, so caches and
            // sessions populated by that stem work stayed resident through
            // the +135 s idle sample. busy=true ⇔ not idle, for stems too:
            // a busy fire reschedules (IdleReleaseScheduler), and stem
            // completion / playback pause re-schedule explicitly.
            idleModelRelease.scheduleIfIdle {
                running.isEmpty() && stemWorkActive.get() == 0 && liveStemRequests.get() == 0L
            }
        } catch (error: Throwable) {
            recordAnalysisFailure(AnalysisFailure(AnalysisFailureStage.MODEL, "reaper_schedule", "", error.javaClass.name), error)
        }
    }

    /**
     * Arms the idle reap from outside the analyzer (playback paused/stopped).
     * Analysis completion alone could not re-arm it after a reap consumed
     * during stem work; pause is the moment idle PSS is measured from.
     */
    fun scheduleIdleModelRelease() {
        if (!released) scheduleModelReaper()
    }

    private fun rememberTerminal(set: MutableSet<String>, trackId: String) {
        if (set.size >= 512) set.clear()
        set.add(trackId)
    }

    private fun elapsedNow(): Long = SystemClock.elapsedRealtime()

    /** Every analyzer-side store write may supply the map a recorded restore miss was missing. */
    private fun persistAnalysis(trackId: String, analysis: TrackAnalysis) {
        storeBridge.persistToDjmixStore(trackId, analysis)
        structureRestoreMisses.reset(trackId)
    }

    private fun deadlineOf(usableComplete: Boolean): Long =
        if (usableComplete) WHOLE_TRACK_DEADLINE_MS else HEAD_DEADLINE_MS

    /**
     * Publishes a grid-ready intermediate (`QUALITY_HEAD`, never persisted).
     * Never overwrites a complete analysis.
     */
    private fun publishIntermediate(
        trackId: String,
        effectiveDuration: Double,
        grid: BeatTracker.Grid?,
        feats: TrackFeatures.Features?,
        level: CurveWindow?,
        provenance: TrackAnalysisProvenance,
    ) {
        if (grid == null && feats == null) return
        val bpm = grid?.bpm ?: feats?.bpm ?: 0.0
        if (bpm <= 0.0) return
        val existing = results[trackId]
        if (existing != null && existing.isComplete) return
        val intermediate = TrackAnalysis(
            status = TrackAnalysis.STATUS_READY,
            trackId = trackId,
            duration = effectiveDuration,
            quality = TrackAnalysis.QUALITY_HEAD,
            bpm = bpm,
            beatInterval = grid?.beatInterval ?: feats?.beatInterval ?: 0.0,
            beatConfidence = grid?.beatConfidence ?: feats?.beatConfidence ?: 0.0,
            downbeats = grid?.downbeats ?: feats?.downbeats.orEmpty(),
            firstBeat = grid?.firstBeat ?: feats?.firstBeat ?: 0.0,
            key = feats?.key.orEmpty(),
            keyConfidence = feats?.keyConfidence ?: 0.0,
            audibleStartTime = feats?.audibleStartTime,
            pickupTime = feats?.pickupTime,
            introEndTime = feats?.introEndTime ?: 0.0,
            mixInTime = feats?.mixInTime ?: 0.0,
            mixInCandidates = feats?.mixInCandidates.orEmpty(),
            headBeats = grid?.let { BeatSide(it.beats, it.downbeats, it.bpm, it.beatConfidence, it.beatsPerBar) },
            levelWindows = listOfNotNull(level),
            provenance = provenance,
            beatsPerBar = grid?.beatsPerBar ?: 4,
        )
        provisional.add(trackId)
        results[trackId] = intermediate
        emitUpdate(trackId)
    }

    /** Marks [trackId] cancelled; any in-flight pass abandons between Pass-2 regions. */
    fun cancel(trackId: String) {
        if (trackId.isBlank()) return
        rememberTerminal(cancelled, trackId)
        running.cancel(trackId)
        AudioCriticalWindow.wakeWaiters()
        emitUpdate(trackId)
    }

    /** One queue occurrence owns foreground work; skipped IDs cannot strand the serialized lane. */
    @Synchronized
    fun setForegroundPair(outId: String, inId: String, occurrenceToken: String?) {
        if (foregroundTrackA == outId && foregroundTrackB == inId && foregroundOccurrence == occurrenceToken) return
        foregroundTrackA = outId
        foregroundTrackB = inId
        foregroundOccurrence = occurrenceToken
        requestSeq.incrementAndGet()
        running.retain(setOf(outId, inId)).forEach(::emitUpdate)
        for (id in setOf(outId, inId)) {
            cancelled.remove(id)
            transientRetries.reset(id)
            structureRestoreMisses.reset(id)
            stalled.remove(id)
        }
        AudioCriticalWindow.wakeWaiters()
    }

    /** The rendition key a source-provisional is tagged with, or null when it is not provisional. */
    fun provisionalRenditionOf(trackId: String): String? = sourceProvisionalKeys[trackId]

    /** True once [trackId] has a result, including a failure. Nothing more will arrive. */
    fun isAnalysed(trackId: String): Boolean = results.containsKey(trackId)

    /** True while a decode and inference for [trackId] is actually in flight. */
    fun isAnalysing(trackId: String): Boolean = trackId in running

    /** True while a whole-track (or head) analysis pass is queued or running. */
    fun wholeTrackBusy(): Boolean = running.isNotEmpty()

    /**
     * Holds new analysis work for [forMs] so a handover's decoder and the mix
     * renderer get the cores.
     */
    fun yieldToPlayback(forMs: Long = PLAYBACK_FIRST_MS) {
        val until = SystemClock.elapsedRealtime() + forMs
        if (until > yieldUntilElapsed) yieldUntilElapsed = until
    }

    /** [playbackFirst], then the party's stop flag. Safe to poll from a decode loop. */
    private fun yieldOrStopped(): Boolean {
        if (Thread.currentThread().name.startsWith("bitchord-smart-analysis") ||
            Thread.currentThread().name == DjmixHeavyJobLock.STEM_THREAD) {
            AudioCriticalWindow.awaitIfCritical { stopped || released || Thread.currentThread().isInterrupted || passAbort.get()?.invoke() == true }
        }
        playbackFirst()
        return stopped || released || Thread.currentThread().isInterrupted || passAbort.get()?.invoke() == true
    }

    private fun playbackFirst() {
        if (elapsedNow() >= yieldUntilElapsed) return
        runCatching {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        }
        while (!stopped && !released && passAbort.get()?.invoke() != true && elapsedNow() < yieldUntilElapsed) {
            val left = yieldUntilElapsed - elapsedNow()
            if (left <= 0L) break
            try {
                Thread.sleep(left.coerceAtMost(200L))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
    }

    /**
     * Queues [trackId] (playing at [uri]) for analysis if it is not already
     * done or in flight. Cheap to call repeatedly; callers re-request as
     * caching progresses.
     *
     * Runs in up to two passes (Pass-1 head/grid on [headExecutor] vs Pass-2
     * whole-track on [executor]).
     */
    fun request(trackId: String, uri: Uri, durationSeconds: Double) = request(trackId, uri, durationSeconds, null)

    private fun request(
        trackId: String,
        uri: Uri,
        durationSeconds: Double,
        backgroundActive: (() -> Boolean)?,
        lookahead: Boolean = false,
    ) {
        val requireFull = backgroundActive != null
        if (trackId.isBlank()) return
        if (!lookahead && !requireFull && trackId != foregroundTrackA && trackId != foregroundTrackB) {
            foregroundTrackA = foregroundTrackB
            foregroundTrackB = trackId
            running.retain(setOfNotNull(foregroundTrackA, foregroundTrackB)).forEach(::emitUpdate)
        }
        if (requireFull && backgroundActive?.invoke() != true) return
        if (stopped || released) return
        storeBridge.triggerDjmixMigrationOnce()
        ensureQueuePrepRegistered()
        npuStemBridge.scheduleNpuBridgeSetupOnce()
        // A restored analysis is not proof that its audio is still cached. Start B's
        // full canonical copy when the queue/pair is known, before model/analysis gates
        // and well before a plan's decode deadline. The cache deduplicates live writers.
        val analysisUri = analysisUriFor(trackId, uri) ?: return
        if (!requireFull && !LocalAudioSource.isLocal(analysisUri)) requestHeadAsync(analysisUri)
        if (trackId in running) return
        if (overheated) {
            rememberAnalysisSource(trackId, uri, durationSeconds)
            restoreOnce(trackId)
            return
        }
        rememberAnalysisSource(trackId, analysisUri, durationSeconds)
        restoreOnce(trackId)
        if (!AutomixModels.isReady()) {
            // Bundled models verify asynchronously at startup. Dropping a foreground request here
            // used to leave the mix machine PREPARING until its near-EOF watchdog, because nothing
            // ever asked again. Resubmit once per availability generation, deduplicated per track,
            // so a failed/absent model cannot turn into a retry loop.
            resubmitWhenModelsReady(trackId, uri, durationSeconds, backgroundActive, lookahead)
            return
        }
        val modelGeneration = AutomixModels.availabilityGeneration.value
        val inputVersion = if (LocalAudioSource.isLocal(analysisUri)) analysisUri.toString()
            else cache.analysisSourceVersion(analysisUri)
        // A pass without a length is deferred, not failed (WholeTrackPipeline): learning the length
        // later is a new input, so its retries are not spent on the attempts made without it.
        val retryKey = "$analysisUri:$modelGeneration:$inputVersion"
        val lengthKnown = durationSeconds.isFinite() && durationSeconds > 0
        val gateKey = "$retryKey:${if (lengthKnown) "len" else "nolen"}"
        if (!transientRetries.allow(trackId, gateKey, elapsedNow())) return

        val local = LocalAudioSource.isLocal(analysisUri)

        val complete = if (local) {
            emptyList()
        } else {
            headAnalyzer.availableRenditions(analysisUri).filter { it.isComplete }
        }
        val usableComplete = local || complete.isNotEmpty()
        // Background resolution never starts a speculative head fetch or source match.
        if (requireFull && !usableComplete) return
        if (requireFull) sourcePending.remove(trackId)

        val recorded = results[trackId]
        val untried = renditionInputVersions[trackId] != retryKey || if (local) {
            uri.toString() !in triedRenditions
        } else {
            complete.any { it.key !in triedRenditions }
        }
        val supersedable = when {
            recorded == null -> false
            requireFull && recorded.isUsable && !recorded.isComplete -> usableComplete
            // A lookahead aborted by a foreground pass can leave a usable HEAD/HEAD_TAIL
            // intermediate behind. It is not a finished whole-song analysis; finish it.
            lookahead && recorded.isUsable && !recorded.isComplete -> usableComplete
            trackId in provisional && trackId in sourcePending -> analysisUri != uri && usableComplete
            trackId in provisional -> usableComplete
            else -> !recorded.isUsable && untried
        }
        val residentMap = PhraseMaps.get(trackId)
        val needsStructure = recorded?.isUsable == true && recorded.quality == TrackAnalysis.QUALITY_FULL &&
            trackId !in provisional && trackId !in sourcePending && usableComplete &&
            // Eviction admits a store lookup even after a prior pass. Only the worker,
            // after restoring V3, can decide whether another PCM pass is missing.
            // An unchanged lookup that already found nothing is not re-claimed on every tick.
            (residentMap == null && (structureAttempts[trackId] != retryKey ||
                !structureRestoreMisses.recorded(trackId, retryKey, elapsedNow())) ||
                (residentMap != null && StructureRestorePolicy.needsEnrichment(residentMap, (recorded.duration * 1000).toLong()) &&
                    structureAttempts[trackId] != retryKey))
        // A finished long song has no structure pass to run, but its stored map can still be evicted.
        val needsStoredMap = residentMap == null && recorded?.isUsable == true && recorded.provenance?.boundedHeadTail == true &&
            trackId !in provisional && trackId !in sourcePending && usableComplete &&
            !structureRestoreMisses.recorded(trackId, retryKey, elapsedNow())
        if (recorded != null && !supersedable && !needsStructure && !needsStoredMap) {
            if (trackId in provisional && !usableComplete) requestHeadAsync(analysisUri)
            return
        }
        if (recorded != null && !recorded.isUsable) shortDecodes.remove(trackId)
        failed.remove(trackId)
        stalled.remove(trackId)
        cancelled.remove(trackId)
        val headRendition = if (usableComplete) null else headAnalyzer.headWorthTrying(trackId, analysisUri, durationSeconds)
        val headAttempt = headRendition?.let { headAnalyzer.headAttempts[it.key] }
        if (!usableComplete && headRendition == null) {
            requestHeadAsync(analysisUri)
            return
        }
        val work = running.claim(trackId, elapsedNow()) ?: return
        renditionInputVersions[trackId] = retryKey
        val seqAtQueue = requestSeq.incrementAndGet()
        cancelModelReaper()

        val pool = if (usableComplete) executor else headExecutor
        val urgentPass1 = !usableComplete
        val memTrace = ProcessMemory.Trace.start()
        try { pool.execute {
            urgentPass1Thread.set(urgentPass1)
            // Keep foreground pair analysis out of Android's throttled bg cgroup (where
            // 9,000 MediaCodec Opus Binder IPC round-trips stall to 16-20s), while staying
            // below default UI/audio priorities and yielding on AudioCriticalWindow.
            val workerPriority = if (!lookahead && !requireFull) {
                Process.THREAD_PRIORITY_LESS_FAVORABLE
            } else {
                Process.THREAD_PRIORITY_BACKGROUND
            }
            runCatching { Process.setThreadPriority(workerPriority) }
            val abort = {
                released || stopped || !running.isCurrent(work) || Thread.currentThread().isInterrupted ||
                    (requireFull && backgroundActive?.invoke() != true) ||
                    (lookahead && requestSeq.get() != seqAtQueue) || work.expired(elapsedNow(), deadlineOf(usableComplete))
            }
            passAbort.set(abort)
            try {
                if (!running.start(work, elapsedNow()) || abort()) return@execute
                Log.i(TAG, "analysis.work.start track=$trackId task=$seqAtQueue queueMs=${elapsedNow() - work.queuedAtMs}")
                AutomixTelemetry.event("mix.analysis.work", mapOf("trackId" to trackId, "task" to seqAtQueue,
                    "stage" to "start", "completeSource" to usableComplete,
                    "queueMs" to elapsedNow() - work.queuedAtMs) + memTrace.fields() + EngineQaMetrics.erbFields())
                // A newly requested current pair always supersedes queued lookahead.
                if (lookahead && (requestSeq.get() != seqAtQueue || running.any { it != trackId })) return@execute
                if (!AutomixModels.isReady()) {
                    headRendition?.let { headAnalyzer.headAttempts.remove(it.key) }
                    // The worker admitted this track and then found the models gone/not yet verified.
                    // Resubmit once readiness returns instead of stranding the caller.
                    resubmitWhenModelsReady(trackId, uri, durationSeconds, backgroundActive, lookahead)
                    return@execute
                }
                playbackFirst()
                if (abort()) return@execute
                // A fresh djmix.db row takes precedence over the legacy cache before decode/ORT —
                // unless this track was invalidated, in which case the stored row is exactly what
                // must not be restored again.
                val refreshing = trackId in forceRefresh
                if (!refreshing) storeBridge.restoreFromDjmixStore(trackId)
                if (!refreshing && storeBridge.djmixStore == null && !usableComplete &&
                    trackId !in provisional && !results.containsKey(trackId)
                ) {
                    loadFromDisk(trackId)?.let {
                        if (results.putIfAbsent(trackId, it) == null) {
                            Log.d(TAG, "Restored analysis for $trackId: bpm=${it.bpm} conf=${it.beatConfidence}")
                            emitUpdate(trackId)
                        }
                    }
                }
                try {
                    val landed = results[trackId]
                    // restoreFromDjmixStore above rehydrates an evicted V3 map first. A map that is
                    // still absent after that has no PCM-enriched structure anywhere (e.g. a legacy
                    // AnalysisStore scalar FULL), which is exactly the missing pass to schedule.
                    val landedMap = PhraseMaps.get(trackId)
                    if (!refreshing && landedMap == null && landed?.isUsable == true) {
                        structureRestoreMisses.miss(trackId, retryKey, elapsedNow())
                    }
                    if (!refreshing && landed?.isUsable == true && landed.quality == TrackAnalysis.QUALITY_FULL &&
                        trackId !in provisional && trackId !in sourcePending && usableComplete &&
                        StructureRestorePolicy.needsEnrichment(landedMap, (landed.duration * 1000).toLong()) &&
                        structureAttempts[trackId] != retryKey
                    ) {
                        val enriched = DjmixHeavyJobLock.withHeavyJobLock(abort) {
                            wholeTrackPipeline.enrichRestoredStructure(trackId, analysisUri, landed) {
                                AudioCriticalWindow.awaitIfCritical(abort)
                                abort() || overheated
                            }
                        }
                        val currentInput = if (local) analysisUri.toString() else cache.analysisSourceVersion(analysisUri)
                        val currentCopy = headAnalyzer.copyToRead(trackId, analysisUri, landed.duration)
                        val matchingCopy = enriched != null && currentCopy?.key == enriched.copyKey &&
                            currentCopy.provenance.sourceHash == enriched.provenance.sourceHash
                        if (!abort() && currentInput == inputVersion && analysisUris[trackId] == analysisUri && matchingCopy &&
                            results[trackId] === landed && running.publishIfCurrent(work) {
                                PhraseMaps.put(trackId, enriched!!.map)
                            }) {
                            structureAttempts[trackId] = retryKey // including capped partial/skipped: never tight-loop
                            val baseDeclared = landed.provenance?.declaredModelVersions.orEmpty()
                            val provenance = enriched!!.provenance.copy(
                                declaredModelVersions = if (enriched.sectionsAttemptedAndMissed) {
                                    stripSectionsVersion(baseDeclared).orEmpty()
                                } else {
                                    baseDeclared
                                },
                            )
                            persistAnalysis(trackId, landed.copy(provenance = provenance))
                            transientRetries.reset(trackId)
                            emitUpdate(trackId)
                        } else if (!abort()) transientRetries.failed(trackId, gateKey, elapsedNow())
                        return@execute // Never broaden this missing-only pass into whole analysis.
                    }
                    if (landed?.isUsable == true &&
                        ((!requireFull && !usableComplete) ||
                            (trackId !in provisional && ((!requireFull && !lookahead) || hasUsableFull(trackId))))
                    ) return@execute
                    if (requireFull && backgroundActive?.invoke() != true) return@execute
                    if (abort()) return@execute
                    if (usableComplete) {
                        // vc104 PR-4: whole-track analysis is one of the three heavy jobs that
                        // must never overlap SCNet separation or native session prep (LMK safety).
                        val outcome = DjmixHeavyJobLock.withHeavyJobLock(abort) {
                            wholeTrackPipeline.analyze(
                                trackId,
                                analysisUri,
                                durationSeconds,
                                onGridReady = { effective, grid, feats, level, provenance ->
                                    if (!abort()) running.publishIfCurrent(work) {
                                        publishIntermediate(trackId, effective, grid, feats, level, provenance)
                                    }
                                },
                                shouldAbort = {
                                    AudioCriticalWindow.awaitIfCritical(abort)
                                    abort()
                                },
                            )
                        } ?: WholeTrack(null, aborted = true)
                        if (!running.isCurrent(work)) return@execute
                        val whole = outcome.analysis?.takeUnless { !it.isUsable && results[trackId]?.isUsable == true }
                        if (whole != null) {
                            val wasSource = trackId in sourcePending
                            if (!running.publishIfCurrent(work) {
                                results[trackId] = whole
                                if (wasSource) {
                                    provisional.add(trackId)
                                } else {
                                    provisional.remove(trackId)
                                    sourcePending.remove(trackId)
                                }
                            }) return@execute
                            shortDecodes.remove(trackId)
                            failed.remove(trackId)
                            stalled.remove(trackId)
                            transientRetries.reset(trackId)
                            forceRefresh.remove(trackId)
                            if (!wasSource) {
                                var legacyStored = false
                                try {
                                    store.save(trackId, whole)
                                    legacyStored = true
                                } catch (error: Throwable) {
                                    recordAnalysisFailure(
                                        AnalysisFailure(AnalysisFailureStage.STORE, "legacy_save", trackId, error.javaClass.name), error,
                                    )
                                }
                                var djmixStored = false
                                try {
                                    persistAnalysis(trackId, whole)
                                    djmixStored = true
                                } catch (error: Throwable) {
                                    recordAnalysisFailure(
                                        AnalysisFailure(AnalysisFailureStage.STORE, "djmix_save", trackId, error.javaClass.name), error,
                                    )
                                }
                                // Same event as analysis.work start/end, so a fresh
                                // song reads start -> stored -> end in one stream.
                                AutomixTelemetry.event("mix.analysis.work", mapOf("trackId" to trackId, "task" to seqAtQueue,
                                    "stage" to "stored", "legacyStored" to legacyStored,
                                    "djmixStored" to djmixStored) + EngineQaMetrics.erbFields())
                                Log.i(TAG, "analysis.work.stored track=$trackId task=$seqAtQueue legacyStored=$legacyStored djmixStored=$djmixStored")
                            }
                            restoreAttempted.add(trackId)
                            emitUpdate(trackId)
                            queueBoundaryVocalRefinement(trackId, analysisUri, whole)
                        } else if (outcome.aborted) {
                            // Priority/cancellation abort: the grid-ready intermediate stays.
                        } else if (outcome.decodedShort &&
                            shortDecodes.merge(trackId, 1, Int::plus)!! >= MAX_SHORT_DECODE_ATTEMPTS
                        ) {
                            Log.w(TAG, "Giving up on $trackId after $MAX_SHORT_DECODE_ATTEMPTS short decodes")
                            if (trackId !in provisional || results[trackId]?.isUsable != true) {
                                results[trackId] = TrackAnalysis(
                                    status = TrackAnalysis.STATUS_READY,
                                    trackId = trackId,
                                    duration = durationSeconds,
                                )
                                provisional.remove(trackId)
                            }
                            rememberTerminal(failed, trackId)
                            emitUpdate(trackId)
                        } else if (!outcome.decodedShort && !abort()) {
                            transientRetries.failed(trackId, gateKey, elapsedNow())
                        }
                    } else {
                        if (abort()) return@execute
                        val head = DjmixHeavyJobLock.withHeavyJobLock(abort) {
                            headAnalyzer.analyzeHead(trackId, analysisUri, durationSeconds, headRendition!!)
                        }
                        if (head != null && !abort() && running.publishIfCurrent(work) {
                            provisional.add(trackId)
                            results[trackId] = head
                        }) {
                            try {
                                persistAnalysis(trackId, head)
                            } catch (error: Throwable) {
                                recordAnalysisFailure(
                                    AnalysisFailure(AnalysisFailureStage.STORE, "head_save", trackId, error.javaClass.name), error,
                                )
                            }
                            emitUpdate(trackId)
                        }
                    }
                } catch (error: Throwable) {
                    if (abort()) return@execute
                    val stage = if (usableComplete) AnalysisFailureStage.WHOLE else AnalysisFailureStage.HEAD
                    recordAnalysisFailure(AnalysisFailure(stage, "analyze", trackId, error.javaClass.name), error)
                    Log.w(TAG, "Analysis of $trackId failed", error)
                    // Infrastructure/model/decode failures are transient; never replace a
                    // usable cache/intermediate with empty READY or poison this rendition.
                    transientRetries.failed(trackId, gateKey, elapsedNow())
                    headRendition?.let { headAnalyzer.headAttempts.remove(it.key) }
                    emitUpdate(trackId)
                }
            } catch (error: Throwable) {
                if (abort()) return@execute
                val stage = if (usableComplete) AnalysisFailureStage.WHOLE else AnalysisFailureStage.HEAD
                recordAnalysisFailure(AnalysisFailure(stage, "worker", trackId, error.javaClass.name), error)
                Log.w(TAG, "Analysis of $trackId failed", error)
                transientRetries.failed(trackId, gateKey, elapsedNow())
                emitUpdate(trackId)
            } finally {
                if (work.cancelled || (requireFull && backgroundActive?.invoke() != true)) {
                    if (headRendition != null && headAttempt != null) headAnalyzer.headAttempts.remove(headRendition.key, headAttempt)
                }
                if (work.expired(elapsedNow(), deadlineOf(usableComplete)) && running.isCurrent(work)) {
                    transientRetries.failed(trackId, gateKey, elapsedNow())
                    headRendition?.let { headAnalyzer.headAttempts.remove(it.key) }
                }
                Log.i(TAG, "analysis.work.end track=$trackId task=$seqAtQueue cancelled=${work.cancelled} deadline=${work.expired(elapsedNow(), deadlineOf(usableComplete))}")
                passAbort.remove()
                urgentPass1Thread.remove()
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                running.finish(work)
                AutomixTelemetry.event("mix.analysis.work", mapOf("trackId" to trackId, "task" to seqAtQueue,
                    "stage" to "end", "cancelled" to work.cancelled,
                    "deadline" to work.expired(elapsedNow(), deadlineOf(usableComplete)),
                    "usable" to (results[trackId]?.isUsable == true)) + memTrace.fields() + EngineQaMetrics.erbFields())
                memTrace.close()
                emitUpdate(trackId)
                if (running.isEmpty()) scheduleModelReaper()
            }
        } } catch (error: java.util.concurrent.RejectedExecutionException) {
            memTrace.close()
            running.finish(work)
            headRendition?.let { headAnalyzer.headAttempts.remove(it.key) }
            emitUpdate(trackId)
            if (!released) recordAnalysisFailure(AnalysisFailure(AnalysisFailureStage.WHOLE, "dispatch", trackId, error.javaClass.name), error)
        }
    }

    // ---- vc108 Wave 1-C: deep musical perception ---------------------------

    /**
     * Production Beat This! verifier. Assigned below from the pinned
     * `beat_this_final0_q8.onnx` path. Null only in tests that clear it.
     */
    @Volatile var beatGridVerifier: BeatGridVerifier? = null

    /**
     * Fires when Stage A (vocal/residual) or Stage B (4-stem) finishes a window,
     * so breath pockets and stem VMR can replace Syvenu before the 4-stem upgrade returns.
     */
    @Volatile var onSeparatedStem: (
        (
            trackId: String,
            stems: StemSet,
            mixLeft: FloatArray,
            mixRight: FloatArray,
            sampleRate: Int,
            regionStartSec: Double,
        ) -> Unit
    )? = null

    init {
        // In the cache folder: Android may clear it, and the next song rebuilds it. Lazy, because the
        // context has no cache folder yet while this class is being constructed.
        val splitBeatModel by lazy {
            ModelPatch(requireNotNull(context.cacheDir), ModelPatch.Kind.BEAT_THIS, context.assets::open)
        }
        beatGridVerifier = BeatThisGridVerifier(
            modelPath = {
                val original = AutomixModels.verifiedPathOrNull(AutomixModels.BEAT) ?: beatVerifierModelPath()
                runCatching { splitBeatModel.pathFor(original) }.getOrDefault(original)
            },
            inferenceThreads = { NpuSession.analysisIntraOpThreads(concurrentSibling = false) },
        )
    }

    /**
     * Optional synced-lyric span source for hard vocal phrase protection.
     * Given (trackId, durationMs) returns LRC-derived lyric line spans, or an
     * empty list when none apply. Wave 2 wires the app's lyric providers here.
     */
    @Volatile var lyricPhraseSpansSource: ((trackId: String, durationMs: Long) -> List<LyricPhraseSpan>)? = null

    /** The optional verifier model's path when it is installed on disk, else null. */
    fun beatVerifierModelPath(): String? = runCatching {
        File(
            runCatching { context.applicationContext.filesDir }.getOrNull(),
            BeatGridVerifier.DEFAULT_MODEL_FILE,
        )
    }.getOrNull()?.takeIf { it.isFile }?.absolutePath

    /** Verification is optional; the inline producer still owns the grid if the model declines. */
    private fun verifyBeatGrid(
        request: BeatVerificationRequest,
        spectrogram: MelSpectrogram.Spectrogram?,
        shouldAbort: () -> Boolean,
    ): BeatVerificationResult? {
        val verifier = beatGridVerifier ?: return null
        if (shouldAbort() || !runCatching { verifier.isAvailable() }.getOrDefault(false)) return null
        // On this analysis thread, directly before the checker opens its
        // model (verify -> tracker.track): freed native pages from the stages
        // already run must not stack under the Beat This footprint. Live
        // allocations are untouched; the duration tells the phone run what
        // the call itself costs.
        runCatching {
            val purgeBegan = elapsedNow()
            val purgeIssued = NativeMemoryTrim.purgeNativeHeap()
            Log.i(TAG, "analysis.beat_verify.purge ms=${elapsedNow() - purgeBegan} issued=$purgeIssued")
        }
        val result = runCatching {
            if (verifier is BeatThisGridVerifier) {
                verifier.verify(request, spectrogram, shouldAbort)
            } else {
                verifier.verify(request)
            }
        }.getOrNull()
        // Wave 6 Batch 8A: free the verifier session now that this pass's verdict is
        // in, so the sections stage that follows does not stack on its footprint.
        // Release closes only the inner cached session and is lock-serialized inside
        // BeatTracker; the next consultation reopens it. Result is unaffected.
        runCatching { verifier.release() }
        return result
    }

    private fun rememberAnalysisSource(trackId: String, uri: Uri, durationSeconds: Double) {
        analysisUris[trackId] = uri
        if (durationSeconds.isFinite() && durationSeconds > 0.0) {
            analysisDurations[trackId] = durationSeconds
        } else {
            analysisDurations.remove(trackId)
        }
    }

    /** The URI analysis reads for [trackId]. */
    private fun analysisUriFor(trackId: String, playbackUri: Uri): Uri? {
        if (playbackUri.getQueryParameter("v") != null || playbackUri.authority != "source") return playbackUri
        if (SourceResolver.isPickedAddonRow(playbackUri)) return null
        sourceAnalysisUris[trackId]?.let {
            sourcePending.remove(trackId)
            return it
        }
        if (trackId !in sourceResolutionAttempted && sourceResolutions.add(trackId)) {
            val target = SourceResolver.targetIn(playbackUri)
            sourceResolutionScope.launch {
                var match: com.music.bitchord.data.model.Song? = null
                try {
                    var attempt = 0
                    while (attempt < SOURCE_RESOLUTION_ATTEMPTS && match == null) {
                        attempt++
                        match = findYouTubeMatch(target)
                        if (match == null && attempt < SOURCE_RESOLUTION_ATTEMPTS) {
                            Log.d(TAG, "YouTube match attempt $attempt timed out for $trackId; retrying")
                            delay(1_000)
                        }
                    }
                    if (match != null) {
                        val matchedUri = Uri.parse(AutomixAnalysisSource.opusUri(match.videoId))
                        sourceAnalysisUris[trackId] = matchedUri
                        // Source matching completes asynchronously: do not wait for another
                        // prep attempt to request the newly known canonical recording.
                        if (!released && !stopped) requestHeadAsync(matchedUri)
                        sourcePending.remove(trackId)
                        Log.d(TAG, "Automix analysis for $trackId will use YouTube Opus ${match.videoId}")
                        emitUpdate(trackId)
                    } else {
                        Log.d(TAG, "No YouTube match for Automix analysis of $trackId")
                    }
                } catch (error: Throwable) {
                    recordAnalysisFailure(
                        AnalysisFailure(AnalysisFailureStage.MODEL, "source_match", trackId, error.javaClass.name), error,
                    )
                    Log.d(TAG, "YouTube match failed for Automix analysis of $trackId: ${error.message}")
                } finally {
                    sourceResolutionAttempted.add(trackId)
                    sourceResolutions.remove(trackId)
                }
            }
        }
        sourcePending.add(trackId)
        sourceProvisionalKeys.putIfAbsent(
            trackId,
            runCatching { cache.cacheKeyOf(playbackUri) }.getOrElse { playbackUri.toString() },
        )
        return playbackUri
    }

    /** Capture the selected local copy, never the playback URI's possibly different rendition. */
    private fun producerProvenance(
        trackId: String,
        uri: Uri,
        rendition: AudioCache.Rendition?,
    ): TrackAnalysisProvenance {
        val hash = runCatching {
            when {
                rendition != null -> contentHashForRendition(trackId, rendition)
                LocalAudioSource.isLocal(uri) -> contentHashForUri(trackId, uri)
                else -> null // No exact local rendition: do not fingerprint a guessed URI/cache key.
            }
        }.getOrNull()
        val provenance = TrackAnalysisProvenance.producerCaptured(
            sourceFingerprintHash = hash,
            declaredModelVersions = storeBridge.currentModelVersions(),
        )
        return if (hash != null) provenance else provenance.copy(sourceHashRole = AnalysisSourceHashRole.UNKNOWN)
    }

    private fun contentHashForTrack(trackId: String): String? {
        val uri = analysisUris[trackId] ?: sourceAnalysisUris[trackId] ?: return null
        if (LocalAudioSource.isLocal(uri)) return contentHashForUri(trackId, uri)
        // Restore compares against the same eligible copy selection as a new whole-track pass.
        // With no exact complete local rendition, compatibility remains unknown.
        val rendition = headAnalyzer.chooseRendition(trackId, uri, analysisDurations[trackId] ?: 0.0) ?: return null
        return contentHashForRendition(trackId, rendition)
    }

    private fun contentHashForRendition(trackId: String, rendition: AudioCache.Rendition): String? =
        rendition.takeIf { it.key.isNotBlank() && it.contentLength > 0L }?.let {
            TrackStoreBridge.contentHashFromFingerprint(trackId, "rendition:${it.key}:${it.contentLength}")
        }

    private fun contentHashForUri(trackId: String, uri: Uri): String? {
        val fingerprint = when (uri.scheme) {
            "content" -> ContentSourceFingerprint.of(resolver, uri) ?: return null
            "file" -> {
                val file = uri.path?.let(::File)?.takeIf { it.isFile } ?: return null
                "file:${file.canonicalPath}:${file.length()}:${file.lastModified()}"
            }
            else -> return null // No local metadata: never guess a remote cache rendition.
        }
        return TrackStoreBridge.contentHashFromFingerprint(trackId, fingerprint)
    }

    private suspend fun findYouTubeMatch(target: TrackMatcher.Target): com.music.bitchord.data.model.Song? {
        if (target.title.isBlank()) return null
        for (query in TrackMatcher.queries(target)) {
            val candidates = withTimeoutOrNull(YOUTUBE_MATCH_QUERY_TIMEOUT_MS) {
                YtMusicRepository.search(query, SearchFilter.SONGS).getOrNull()
            }?.filterIsInstance<SearchResult.Track>()?.map { it.song }.orEmpty()
            TrackMatcher.best(candidates, target)?.let { return it }
        }
        return null
    }

    /** 2-stem UMX fallback for render transition decks (not used in analysis). */
    fun separateTransitionWindow(
        left: FloatArray,
        right: FloatArray,
        sampleRate: Int,
        keepVocals: Boolean,
    ): Pair<FloatArray, FloatArray>? {
        if (yieldOrStopped()) return null
        return synchronized(vocalLock) {
            if (yieldOrStopped()) null else vocals.separateWindow(left, right, sampleRate.toDouble(), keepVocals)
        }
    }

    fun separateTransitionBothWindows(
        left: FloatArray,
        right: FloatArray,
        sampleRate: Int,
    ): Pair<Pair<FloatArray, FloatArray>, Pair<FloatArray, FloatArray>>? {
        return synchronized(vocalLock) {
            if (yieldOrStopped()) null else vocals.separateBothWindows(left, right, sampleRate.toDouble())
        }
    }

    /**
     * Single owner of "does this lane want Stage B (4-stem)?" for both separation and prefetch coverage.
     * Includes the separator's failure latch: once SCNet has genuinely failed, 4-stem coverage can never
     * arrive, so prefetch must accept the cached 2-stem windows instead of recomputing them forever.
     */
    private fun fourStemWanted(background: Boolean): Boolean = runCatching {
        stemSeparator.fourStemAllowed() && stemModels.resolveTwoStage().stageB != null &&
            stageBMayRun(background, npuStemBridge.selectInferenceBackend("stems"))
    }.getOrDefault(false)

    /**
     * Stage A (`vocals_umxhq_int8.onnx`) publishes a vocal/residual split immediately.
     * Stage B (`scnet.int8.onnx`) then upgrades to vocals+drums+bass+residual when that
     * pin is installed. [AudioCriticalWindow] is polled between the two stages.
     */
    fun separateTwoStage(
        trackId: String,
        left: FloatArray,
        right: FloatArray,
        sampleRate: Int,
        regionStartSec: Double,
        shouldAbort: () -> Boolean = { false },
        background: Boolean = false,
        cacheTrackId: String = trackId,
        onStage: (String, Long, String) -> Unit = { _, _, _ -> },
    ): StemSet? {
        // Wave 5 PSS: count live separations so the idle reap (which closes
        // the stem engine) cannot fire underneath this call, and re-arm the
        // reap when the last one finishes.
        stemWorkActive.incrementAndGet()
        try {
            return separateTwoStageBody(
                trackId, left, right, sampleRate, regionStartSec,
                shouldAbort, background, cacheTrackId, onStage,
            )
        } finally {
            stemWorkActive.decrementAndGet()
            if (!released) scheduleModelReaper()
        }
    }

    private fun separateTwoStageBody(
        trackId: String,
        left: FloatArray,
        right: FloatArray,
        sampleRate: Int,
        regionStartSec: Double,
        shouldAbort: () -> Boolean = { false },
        background: Boolean = false,
        cacheTrackId: String = trackId,
        onStage: (String, Long, String) -> Unit = { _, _, _ -> },
    ): StemSet? {
        // The live gate continues to refuse fresh CPU inference. Only the queue lane opts in.
        if (!(if (background) npuStemBridge.canPrepareStems() else canUseStems()) ||
            left.isEmpty() || left.size != right.size || sampleRate <= 0) return null
        val abort = { shouldAbort() || released || !npuStemBridge.canPrepareStems() ||
            Thread.currentThread().isInterrupted }
        val began = elapsedNow()
        stemSeparator.cachedOnly(cacheTrackId, requireFourStems = true)
            .separate(left, right, sampleRate, regionStartSec)?.let {
                onStage("scnet", elapsedNow() - began, "cached")
                return it
            }
        AudioCriticalWindow.awaitIfCritical(abort)
        playbackFirst()
        if (abort()) return null
        // Stage A is not attempted while SCNet is the resolved model: NpuSession refuses vocals_umxhq
        // then, so asking only raised, logged and discarded that refusal for every window.
        val stageAReady = !AutomixV2Stems.legacyVocalSuppressed &&
            (stemModels.resolveTwoStage().stageA != null ||
                runCatching { AutomixModels.verifiedPathOrNull(AutomixModels.VOCALS) != null }.getOrDefault(false))
        val stageAStart = elapsedNow()
        val cachedA = stemSeparator.cachedOnly(cacheTrackId).separate(left, right, sampleRate, regionStartSec)
        val stageA = cachedA ?: if (stageAReady) {
            separateVocalResidual(left, right, sampleRate, regionStartSec, abort)
        } else {
            null
        }
        onStage("umx", elapsedNow() - stageAStart, if (cachedA != null) "cached" else if (stageA != null) "computed" else "absent")
        if (stageA != null) {
            if (cachedA == null && !abort()) stemSeparator.cacheVocalResidual(cacheTrackId, stageA, left, right)
            if (!background) runCatching { onSeparatedStem?.invoke(trackId, stageA, left, right, sampleRate, regionStartSec) }
        }
        AudioCriticalWindow.awaitIfCritical(abort)
        playbackFirst()
        if (abort()) return stageA
        // On CPU-only devices the live lane returns Stage A (~6s vocal/residual) immediately instead
        // of blocking 30-45s on 4-stem CPU SCNet inside a commit deadline. Cached 4-stem windows are
        // still returned at the top of this method; the background lane is what computes them.
        val stageBStart = elapsedNow()
        val stageB = if (fourStemWanted(background)) {
            runCatching {
                stemSeparator.separateFor(cacheTrackId, left, right, sampleRate, regionStartSec) {
                    // ORT polls between chunks. Playback gets the cores without losing completed stages.
                    playbackFirst()
                    abort()
                }
            }.getOrNull()
        } else {
            null
        }
        onStage("scnet", elapsedNow() - stageBStart, if (stageB != null) "computed" else "absent")
        if (stageB != null && stageB.stemCount >= (stageA?.stemCount ?: 0)) {
            if (!background) runCatching { onSeparatedStem?.invoke(trackId, stageB, left, right, sampleRate, regionStartSec) }
            return stageB
        }
        return stageB ?: stageA
    }

    /** Stage A vocal/residual split. OTHER is `mix - vocals` so the pair stays bit-exact. */
    private fun separateVocalResidual(
        left: FloatArray,
        right: FloatArray,
        sampleRate: Int,
        regionStartSec: Double,
        shouldAbort: () -> Boolean,
    ): StemSet? {
        val n = left.size
        // The model's fixed frame count caps a piece at ~21.5 s. Pieces overlap and crossfade (the same
        // 1.5 s seam the legacy 2-stem path uses); butt-joined pieces click at every 21.5 s boundary.
        val window = (STAGE_A_WINDOW_SECONDS * sampleRate).toInt().coerceAtLeast(1)
        val (vocalLeft, vocalRight) = StemMath.crossfadedWindows(
            n, window, sampleRate, { shouldAbort() || stopped || released },
        ) { from, length ->
            AudioCriticalWindow.awaitIfCritical { stopped || released || shouldAbort() }
            val pieceL = left.copyOfRange(from, from + length)
            val pieceR = right.copyOfRange(from, from + length)
            synchronized(vocalLock) {
                if (shouldAbort() || yieldOrStopped()) null else vocals.separateBothWindows(pieceL, pieceR, sampleRate.toDouble())
            }?.first
        } ?: return null
        val otherLeft = FloatArray(n)
        val otherRight = FloatArray(n)
        StemMath.foldResidualIntoOther(left, vocalLeft, null, null, otherLeft)
        StemMath.foldResidualIntoOther(right, vocalRight, null, null, otherRight)
        return StemSet(
            sampleRate = sampleRate,
            frames = n,
            regionStartSec = regionStartSec,
            left = mapOf(StemKind.VOCALS to vocalLeft, StemKind.OTHER to otherLeft),
            right = mapOf(StemKind.VOCALS to vocalRight, StemKind.OTHER to otherRight),
            stemCount = 2,
            confidence = 0.72f,
        )
    }

    /**
     * A loop-region decode that produced no PCM. Returns null so callers can `return loopMiss(...)`.
     * The reason separates "the source bytes never arrived" from "the decoder gave up" in telemetry,
     * which a bare null (prepared_pcm_missing, inDecoded=null) cannot.
     */
    private fun loopMiss(trackId: String, reason: String, fromSec: Double, toSec: Double, sourceReady: Boolean?,
        durationSec: Double = 0.0, renditions: String = ""):
        com.music.bitchord.playback.loopmix.LoopRegion? {
        AutomixTelemetry.event(
            "mix.decode.miss",
            mapOf(
                "trackId" to trackId, "reason" to reason, "fromSec" to fromSec, "toSec" to toSec,
                "sourceReady" to sourceReady, "durationSec" to durationSec, "renditions" to renditions,
                "thread" to Thread.currentThread().name,
            ),
        )
        return null
    }

    /** Cached renditions of a track as `key:prefix/length`, `C` when complete, `!bad` when thrown out. */
    private fun renditionSummary(vararg uris: Uri?): String = runCatching {
        uris.filterNotNull().distinct().flatMap { cache.renditionsOf(it) }.distinctBy { it.key }.take(4)
            .joinToString(",") {
                "${it.key}:${it.cachedPrefix}/${it.contentLength}" +
                    (if (it.isComplete) "C" else "") + (if (it.key in badRenditions) "!bad" else "")
            }
    }.getOrDefault("?")

    internal data class TapeInput(
        val copy: AudioCopy,
        val asset: String,
        val streaming: Boolean,
        val resolvedUri: Uri,
        val cacheKey: String,
        val gateMediaId: String?,
        val sourceHash: String?,
        val canonical: Boolean,
        val cacheEpochBefore: Long = -1L,
    )

    internal data class CompletedTapeIdentity(
        val asset: String,
        val sourceHash: String?,
    )

    /** Read-only analysis URI lookup; never triggers network matching or mutates sourcePending. */
    private fun peekAnalysisUri(trackId: String, playbackUri: Uri): Uri {
        if (playbackUri.getQueryParameter("v") != null || playbackUri.authority != "source") return playbackUri
        if (SourceResolver.isPickedAddonRow(playbackUri)) return playbackUri
        return sourceAnalysisUris[trackId] ?: playbackUri
    }

    private fun tapeAssetVersionFor(
        trackId: String,
        resolvedUri: Uri,
        rendition: AudioCache.Rendition? = null,
    ): String? {
        if (LocalAudioSource.isLocal(resolvedUri)) {
            return contentHashForUri(trackId, resolvedUri)?.let { "$resolvedUri|$it" }
        }
        val version = if (rendition != null) {
            cache.renditionSourceVersion(rendition)
        } else {
            cache.analysisSourceVersion(resolvedUri).takeIf { it.isNotBlank() && it != "uninitialised" }
        }
        return version?.let { "canonical:${resolvedUri.getQueryParameter("v") ?: resolvedUri}|$it" }
    }

    /**
     * Reconciles tape playback with the analysis source and cache key.
     * Completed local/cached copies keep their versioned identity; uncached remote tracks
     * stream through the exact canonical cache entry (never `#alt` or a mismatched source row).
     * Network-free: callers that want asynchronous source matching call [request].
     */
    internal fun tapeInput(
        id: String,
        uri: Uri,
        duration: Double,
        abort: () -> Boolean = { false },
        forPreflight: Boolean = false,
    ): TapeInput? {
        val local = LocalAudioSource.isLocal(uri)
        val resolved = if (local) uri else peekAnalysisUri(id, uri)
        // Use the same snapshot that selected the bytes. A match can land immediately
        // after peekAnalysisUri; rereading the map here would mislabel the original copy.
        val isPendingSource = !local && resolved == uri && uri.authority == "source" &&
            uri.getQueryParameter("v") == null && !SourceResolver.isPickedAddonRow(uri)
        val copy = headAnalyzer.copyToRead(id, resolved, duration)
        if (copy != null && (local || copy.rendition?.isComplete == true)) {
            val rendition = copy.rendition
            val asset = tapeAssetVersionFor(id, resolved, rendition)
            if (asset != null) {
                val tapeCopy = if (rendition != null) {
                    AudioCopy(copy.key, rendition, copy.provenance) {
                        cache.tapeRenditionDataSource(resolved, rendition)
                    }
                } else {
                    copy
                }
                return TapeInput(
                    copy = tapeCopy,
                    asset = asset,
                    streaming = false,
                    resolvedUri = resolved,
                    cacheKey = copy.key,
                    gateMediaId = null,
                    sourceHash = copy.provenance.sourceHash,
                    canonical = !isPendingSource,
                )
            }
        }
        if (local) return null
        val videoId = resolved.getQueryParameter("v")
        val route = resolveLiveTapeRoute(
            trackId = id,
            resolvedUriString = resolved.toString(),
            scheme = resolved.scheme,
            videoId = videoId,
            sourceMediaId = mediaIdIn(resolved),
            playbackCacheKey = if (videoId != null) videoId else cache.cacheKeyOf(resolved),
        )
        val streamUri = if (videoId != null) Uri.parse(route.streamUri) else resolved
        if (!cache.canStreamTape(streamUri)) return null
        val epochBefore = if (forPreflight) -1L else cache.cacheKeyEpoch(route.cacheKey)
        val live = AudioCopy(route.cacheKey, null) {
            cache.tapeMediaDataSource(streamUri, route.cacheKey, abort)
        }
        return TapeInput(
            copy = live,
            asset = "live:${java.util.UUID.randomUUID()}",
            streaming = true,
            resolvedUri = resolved,
            cacheKey = route.cacheKey,
            gateMediaId = route.gateMediaId,
            sourceHash = null,
            canonical = !isPendingSource,
            cacheEpochBefore = epochBefore,
        )
    }

    /** True when live tape decode will itself fill the canonical YouTube cache key, so
     * starting an analysis-head fetch first would race on that key and duplicate bytes. */
    internal fun shouldDeferAnalysisForLiveTape(id: String, uri: Uri, duration: Double): Boolean {
        if (LocalAudioSource.isLocal(uri)) return false
        val resolved = peekAnalysisUri(id, uri)
        val videoId = resolved.getQueryParameter("v") ?: return false
        if (cache.completedRendition(videoId) != null) return false
        return cache.canStreamTape(Uri.parse(AutomixAnalysisSource.opusUri(videoId)))
    }

    /** DirectSourceGate id only when [uri] genuinely needs a live gated stream. Network-free. */
    internal fun tapeGateMediaId(id: String, uri: Uri, duration: Double): String? {
        if (uri.scheme != "bitchord") return null
        val resolved = peekAnalysisUri(id, uri)
        if (resolved.getQueryParameter("v") != null) return null
        return tapeInput(id, uri, duration, forPreflight = true)?.gateMediaId
    }

    internal fun assetVersionStillMatches(id: String, input: TapeInput): Boolean {
        if (LocalAudioSource.isLocal(input.resolvedUri)) {
            return tapeAssetVersionFor(id, input.resolvedUri) == input.asset
        }
        val rendition = cache.completedRendition(input.cacheKey) ?: return false
        return tapeAssetVersionFor(id, input.resolvedUri, rendition) == input.asset
    }

    /**
     * Resolves a completed live tape's stable versioned identity only when its exact
     * cache key completed cleanly without span eviction/replacement during the decode.
     */
    internal fun completedTapeIdentity(id: String, input: TapeInput): CompletedTapeIdentity? {
        if (!input.streaming) return CompletedTapeIdentity(input.asset, input.sourceHash)
        if (input.cacheEpochBefore < 0L) return null
        if (cache.cacheKeyEpoch(input.cacheKey) != input.cacheEpochBefore) return null
        val rendition = cache.completedRendition(input.cacheKey) ?: return null
        val asset = tapeAssetVersionFor(id, input.resolvedUri, rendition) ?: return null
        return CompletedTapeIdentity(asset, contentHashForRendition(id, rendition))
    }

    internal fun hasCanonicalTapeSource(id: String): Boolean = sourceAnalysisUris.containsKey(id)

    internal fun analysisMatchesSource(
        trackId: String,
        sourceKey: String,
        sourceHash: String?,
        canonical: Boolean,
    ): Boolean = tapeMatchesAnalysis(
        tapeSourceKey = sourceKey,
        tapeSourceHash = sourceHash,
        tapeCanonical = canonical,
        analysis = results[trackId],
        analysisIsSourcePending = trackId in sourcePending,
        analysisIsProvisional = trackId in provisional,
        provisionalKey = sourceProvisionalKeys[trackId],
        hasCanonicalSourceMatch = sourceAnalysisUris.containsKey(trackId),
    )

    fun loopAssetVersion(trackId: String, uri: Uri): String? {
        if (LocalAudioSource.isLocal(uri)) return contentHashForUri(trackId, uri)?.let { "$uri|$it" }
        val source = analysisUriFor(trackId, uri) ?: uri
        // PCM identity must not track download progress. The byte-snapshot version moved every
        // few seconds while a streamed song cached, so prepared pairs read as "asset_changed",
        // decoded overlaps were never cached, and prep looped between decoding and planning.
        return cache.pcmSourceVersion(source).takeIf { it.isNotBlank() && it != "uninitialised" }
            ?.let { version -> "canonical:${source.getQueryParameter("v") ?: source}|$version" }
    }

    /**
     * Stereo audio of [fromSeconds]..[toSeconds] of [trackId] at [sampleRate] for a loop mix deck.
     * Blocking — call off the main thread.
     */
    fun loopRegion(
        trackId: String,
        uri: Uri,
        durationSeconds: Double,
        fromSeconds: Double,
        toSeconds: Double,
        sampleRate: Int,
        onStep: ((String) -> Unit)? = null,
    ): com.music.bitchord.playback.loopmix.LoopRegion? {
        val asset = loopAssetVersion(trackId, uri)
        val pcmKey = asset?.let { "$trackId|$it" }
        pcmKey?.let { loopCache.get(it, sampleRate, max(0.0, fromSeconds), toSeconds) }?.let { slice ->
            Log.d(TAG, "Loop region $trackId cache hit ${slice.startSec}s..${slice.endSec}s at ${sampleRate}Hz")
            return com.music.bitchord.playback.loopmix.LoopRegion(slice.left, slice.right, slice.startSec, asset)
        }
        val began = SystemClock.elapsedRealtime()
        onStep?.invoke("stream")
        val analysisUri = if (LocalAudioSource.isLocal(uri)) null else analysisUriFor(trackId, uri)
        val sourceVersion = cache.analysisSourceVersion(analysisUri ?: uri)
        val requestKey = LoopDecodeRecovery.Key(trackId, sampleRate, max(0.0, fromSeconds), toSeconds)
        var sourceReady: Boolean? = null
        var decodePath = "cached"
        var missReason = "no_source_bytes"
        fun decode(copy: AudioCopy) = run {
            sourceReady = copy.rendition?.isComplete
            missReason = "${decodePath}_open_returned_null:${copy.key}"
            copy.open()?.use { source ->
                missReason = "${decodePath}_decode_returned_null:${copy.key}"
                onStep?.invoke("decode")
                AudioDecoder.decodeRegionStereo(source, max(0.0, fromSeconds), toSeconds) { yieldOrStopped() }
            }?.let { decoded ->
                val (pcm, start) = decoded
                val sourceComplete = decodePath == "upstream" || LocalAudioSource.isLocal(uri) || copy.rendition?.isComplete == true
                if (loopPcmCovers(
                        requestedFrom = max(0.0, fromSeconds),
                        requestedTo = toSeconds,
                        decodedFrom = start,
                        frames = minOf(pcm.left.size, pcm.right.size),
                        sampleRate = pcm.sampleRate,
                        durationSeconds = durationSeconds,
                        sourceComplete = sourceComplete,
                    )
                ) copy to decoded
                else {
                    // A non-null truncated decode used to bypass upstream recovery and be
                    // repeated by the prep coverage timer. Refuse it at the reader boundary.
                    missReason = "${decodePath}_coverage_incomplete:${copy.key}"
                    null
                }
            }
        }
        val decoded = loopDecodeRecovery.decode(
            key = requestKey,
            sourceVersion = sourceVersion,
            shouldAbort = ::yieldOrStopped,
            cached = {
                runCatching { headAnalyzer.copyToRead(trackId, analysisUri ?: uri, durationSeconds)?.let(::decode) }
                    .onFailure { error ->
                        missReason = "cached_decode_exception:${error.javaClass.simpleName}"
                        recordAnalysisFailure(AnalysisFailure(AnalysisFailureStage.HEAD, "loop_cached_decode", trackId, error.javaClass.name), error)
                    }.getOrNull()
            },
            streaming = if (LocalAudioSource.isLocal(uri)) null else ({
                decodePath = "upstream"
                missReason = "upstream_source_unavailable"
                runCatching { headAnalyzer.streamingCopyForLoop(trackId, uri)?.let(::decode) }
                    .onFailure { error ->
                        missReason = "upstream_decode_exception:${error.javaClass.simpleName}"
                        recordAnalysisFailure(AnalysisFailure(AnalysisFailureStage.HEAD, "loop_stream_decode", trackId, error.javaClass.name), error)
                    }.getOrNull()
            }),
        ) ?: return loopMiss(trackId, if (yieldOrStopped()) "stopped_during_decode" else missReason,
            fromSeconds, toSeconds, sourceReady, durationSeconds, renditionSummary(uri, analysisUri))
        val (loopCopy, pcm) = decoded
        val (stereo, start) = pcm
        if (stereo.left.isEmpty()) return loopMiss(trackId, "decode_empty:${loopCopy.key}", fromSeconds, toSeconds, sourceReady)
        var rawLeft = stereo.left
        var rawRight = stereo.right
        var startOut = start
        // handoff_pcm_before_protected_event: prepend priming zeros when fresh decode wasn't padded.
        if (fromSeconds <= 0.05 && start > 0.0 && start <= 0.080 && stereo.sampleRate > 0.0) {
            val pad = (start * stereo.sampleRate).roundToInt()
            if (pad > 0) {
                rawLeft = FloatArray(pad) + rawLeft
                rawRight = FloatArray(pad) + rawRight
                startOut = 0.0
            }
        }
        val rate = sampleRate.toDouble()
        val left: FloatArray
        val right: FloatArray
        if (abs(stereo.sampleRate - rate) > 0.5) {
            onStep?.invoke("resample")
            left = MelSpectrogram.resample(rawLeft, stereo.sampleRate, rate) ?: return null
            right = MelSpectrogram.resample(rawRight, stereo.sampleRate, rate) ?: return null
        } else {
            left = rawLeft
            right = rawRight
        }
        val decodedEndSec = startOut + minOf(left.size, right.size) / rate
        Log.d(
            TAG,
            "Loop region $trackId from ${loopCopy.key}: asked ${"%.2f".format(Locale.ROOT, fromSeconds)}s, " +
                "got ${"%.3f".format(Locale.ROOT, startOut)}s + ${"%.2f".format(Locale.ROOT, left.size / rate)}s " +
                "at ${stereo.sampleRate.toInt()}->$sampleRate Hz in ${SystemClock.elapsedRealtime() - began}ms",
        )
        val stableAsset = asset?.takeIf { it == loopAssetVersion(trackId, uri) &&
            (LocalAudioSource.isLocal(uri) || loopCopy.rendition?.let { rendition ->
                AutomixAnalysisSource.isCanonicalYouTubeRendition((analysisUri ?: uri).getQueryParameter("v"), rendition.key)
            } == true) }
        if (stableAsset != null && pcmKey != null &&
            (loopCopy.rendition?.isComplete != false || decodedEndSec >= toSeconds - 0.5)) {
            loopCache.put(pcmKey, sampleRate, startOut, decodedEndSec, left, right)
        }
        return com.music.bitchord.playback.loopmix.LoopRegion(left, right, startOut, stableAsset)
    }

    /**
     * A three-band waveform of [fromSeconds]..[toSeconds] of [trackId] for the Automix popup.
     * Blocking — call off the main thread.
     */
    fun mixWaveform(
        trackId: String,
        uri: Uri,
        durationSeconds: Double,
        fromSeconds: Double,
        toSeconds: Double,
        bins: Int,
    ): MixWaveform.Bands? {
        val analysisUri = if (uri.getQueryParameter("v") != null || uri.authority != "source") {
            uri
        } else {
            sourceAnalysisUris[trackId] ?: return null
        }
        val began = SystemClock.elapsedRealtime()
        val copy = try {
            headAnalyzer.copyToRead(trackId, analysisUri, durationSeconds)
        } catch (error: Throwable) {
            recordAnalysisFailure(AnalysisFailure(AnalysisFailureStage.HEAD, "waveform_copy", trackId, error.javaClass.name), error)
            null
        } ?: return null
        val chosen = SystemClock.elapsedRealtime()
        val bands = copy.open()?.use { source ->
            MixWaveform.build(source, fromSeconds, toSeconds, bins, trackId) { stopped }
        }
        Log.d(
            TAG,
            "Mix waveform $trackId: copy ${chosen - began}ms, decode ${SystemClock.elapsedRealtime() - chosen}ms, " +
                "asked ${"%.1f".format(Locale.ROOT, fromSeconds)}s, decoder started " +
                "${bands?.decodedFrom?.let { "%.1f".format(Locale.ROOT, it) } ?: "-"}s",
        )
        return bands
    }

    fun release() {
        released = true
        backgroundUpdates.update { it + 1 }
        cancelModelReaper()
        try {
            reaperExecutor.shutdownNow()
        } catch (_: Throwable) {
        }
        executor.shutdownNow()
        boundaryVocalExecutor.shutdownNow()
        headExecutor.shutdownNow()
        ioExecutor.shutdownNow()
        sourceResolutionScope.cancel()
        sourceAnalysisUris.clear()
        analysisUris.clear()
        analysisDurations.clear()
        sourceResolutions.clear()
        sourceResolutionAttempted.clear()
        headAnalyzer.clear()
        loopDecodeRecovery.clear()
        provisional.clear()
        restoreAttempted.clear()
        shortDecodes.clear()
        badRenditions.clear()
        triedRenditions.clear()
        renditionInputVersions.clear()
        discarded.clear()
        failed.clear()
        stalled.clear()
        cancelled.clear()
        sourcePending.clear()
        sourceProvisionalKeys.clear()
        _analysisUpdates.tryEmit("") // best-effort terminal signal (buffered, non-blocking)
        tracker.release()
        vocalPresence.release()
        sectionModel.release()
        vocals.release()
        beatGridVerifier?.release()
        if (structureModelDelegate.isInitialized()) structureModel.release()
        runCatching { stemSeparator.trim() } // AUTOMIX-V2(orch)
    }

    /** Releases in-memory PCM/stem caches and idle ORT sessions on Android memory pressure. */
    fun trimMemory() {
        stemMemoryGeneration.incrementAndGet()
        stemPrefetchComplete = false
        stemPrefetchJob?.cancel()
        AudioCriticalWindow.wakeWaiters()
        runCatching { loopCache.clear() }
        runCatching { beatGridVerifier?.release() }
        runCatching { stemSeparator.trim() }
        // Wave 5 PSS: system memory pressure is the other reap trigger —
        // return freed native pages to the OS here too, not only at idle.
        runCatching { NativeMemoryTrim.purgeNativeHeap() }
    }

    private companion object {
        const val TAG = "BitChordTrackAnalyzer"

        /**
         * A requested loop window ending within this of the track's own duration is
         * the file ending: decode to the real end and silence-pad the remainder, the
         * same contract the coverage qualification assumes for loop/echo tails.
         */

        /** How long a handover keeps analysis off the cores, from the moment it is asked. */
        const val PLAYBACK_FIRST_MS = 2_000L

        /** Refusals before a track is written off as truncated rather than still filling in. */
        const val MAX_SHORT_DECODE_ATTEMPTS = 3

        /** Legacy stem request: OrtStemEngine raises 2 to its device ceiling (2..4) on background work. */
        const val STEM_INFERENCE_THREADS = 2
        const val APP_PSS_MAX_AGE_MS = 2_000L
        const val STEM_MS_PER_CHUNK = "ms_per_chunk"
        const val STEM_ANALYSIS_GRACE_MS = 300L

        /** Stage A (`vocals_umxhq_int8`) piece length: the longest its fixed-frame model accepts. */
        const val STAGE_A_WINDOW_SECONDS = 21.5

        /** A required pair decode this long in flight is waiting on bytes or cores: a running stem window yields. */
        const val STEM_DECODE_GRACE_MS = 3_000L

        /** Hard deadline for a head (Pass-1) pass. */
        const val HEAD_DEADLINE_MS = 45_000L

        /** Hard deadline for a whole-track pass. */
        const val WHOLE_TRACK_DEADLINE_MS = 480_000L

        /** Disk loads from compute threads never block longer than this. */
        const val STORE_LOAD_TIMEOUT_SECONDS = 10L

        /** Idle time before ORT sessions are reaped (90-120s; cancelled by new work). */
        const val MODEL_IDLE_REAP_MS = 100_000L

        /** Per-query timeout for the YouTube matching search. */
        const val YOUTUBE_MATCH_QUERY_TIMEOUT_MS = 8_000L

        /** Attempts for one source resolution before staying provisional. */
        const val SOURCE_RESOLUTION_ATTEMPTS = 2

        /** Bounded wait for the next model availability generation before resubmitting analysis. */
        const val MODEL_RESUBMIT_TIMEOUT_MS = 30_000L

        /** Upper bound on pending readiness resubmissions. */
        const val MODEL_RESUBMIT_CAP = 64
    }
}

internal data class LiveTapeRoute(
    val streamUri: String,
    val cacheKey: String,
    val gateMediaId: String?,
)

/**
 * Reconciles a live tape's stream URI, pinned cache key, and DirectSourceGate requirement
 * against the resolved analysis URI so live playback and analysis read/write the same
 * recording without duplicate downloads or `#alt` substitution drift.
 */
internal fun resolveLiveTapeRoute(
    trackId: String,
    resolvedUriString: String,
    scheme: String?,
    videoId: String?,
    sourceMediaId: String?,
    playbackCacheKey: String,
): LiveTapeRoute {
    if (videoId != null) {
        return LiveTapeRoute(
            streamUri = AutomixAnalysisSource.opusUri(videoId),
            cacheKey = videoId,
            gateMediaId = null,
        )
    }
    return LiveTapeRoute(
        streamUri = resolvedUriString,
        cacheKey = playbackCacheKey,
        gateMediaId = if (scheme == "bitchord") (sourceMediaId ?: trackId) else null,
    )
}

/**
 * Guards against mixing beat grid, stems, or audibleStartTime trim across renditions
 * (e.g. a pending source row tape vs a canonical YouTube match analysis, or vice versa).
 */
internal fun tapeMatchesAnalysis(
    tapeSourceKey: String,
    tapeSourceHash: String?,
    tapeCanonical: Boolean,
    analysis: TrackAnalysis?,
    analysisIsSourcePending: Boolean,
    analysisIsProvisional: Boolean,
    provisionalKey: String?,
    hasCanonicalSourceMatch: Boolean,
): Boolean {
    if (analysis == null || (!analysis.isUsable && analysis.audibleStartTime == null)) return true
    val analysisHash = analysis.provenance?.sourceHash?.takeIf { it.isNotBlank() }
    if (analysisHash != null) {
        return tapeSourceHash != null && analysisHash == tapeSourceHash
    }
    if (analysisIsSourcePending) {
        return !tapeCanonical && provisionalKey != null && tapeSourceKey == provisionalKey
    }
    if (provisionalKey != null && analysisIsProvisional && tapeSourceKey != provisionalKey) {
        return false
    }
    if (!tapeCanonical) return false
    if (hasCanonicalSourceMatch && tapeSourceKey == provisionalKey) return false
    return true
}
