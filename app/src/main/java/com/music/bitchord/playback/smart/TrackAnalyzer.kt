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

import android.content.Context
import android.net.Uri
import android.os.Build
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
import com.music.bitchord.djmix.core.analysis.BeatGridSnap
import com.music.bitchord.djmix.core.analysis.BeatGridVerifier
import com.music.bitchord.djmix.core.analysis.BeatVerificationRequest
import com.music.bitchord.djmix.core.analysis.PerBeatFeatures
import com.music.bitchord.djmix.core.analysis.VocalPhraseTracker
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.AutomixTelemetry
import com.music.bitchord.playback.mediaIdIn
import com.music.bitchord.playback.djmix.DjmixHeavyJobLock
import com.music.bitchord.playback.djmix.PrepPriority
import com.music.bitchord.playback.djmix.PrepThermalGate
import com.music.bitchord.playback.djmix.StemWindowPlanner
import com.music.bitchord.playback.djmix.npu.InferenceBackend
import com.music.bitchord.playback.djmix.npu.NpuAddon
import com.music.bitchord.playback.djmix.npu.SelfTestRecord
import com.music.bitchord.playback.djmix.store.TrackStoreBridge
import com.music.bitchord.playback.djmix.work.QueuePrepDelegate
import com.music.bitchord.playback.djmix.work.QueuePrepRegistry
import com.music.bitchord.playback.smart.structure.AutomixV2Structure
import com.music.bitchord.playback.smart.structure.OrtStructureModel
import com.music.bitchord.playback.smart.structure.TrackStructureAnalyzer
import com.music.bitchord.playback.smart.structure.TrackStructureRequest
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

@UnstableApi
class TrackAnalyzer(private val context: Context, private val cache: AudioCache) {

    /**
     * Dedicated bounded I/O pool for [AnalysisStore.load] and head fetches.
     * Cache restores must never queue behind 10-30s compute passes on the
     * whole-track / head executors.
     */
    private val ioExecutor = Executors.newFixedThreadPool(3) { runnable ->
        Thread(runnable, "bitchord-smart-analysis-io").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY
        }
    }

    private val stopped: Boolean get() = ListenTogether.state.value.inParty

    /** The last thermal status the system reported; see [overheated]. */
    @Volatile private var thermalStatus = 0

    /**
     * Registered on first use rather than at construction, for the reason
     * [resolver] gives: there is no base context to ask for a service yet.
     */
    private val thermalWatch by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.getSystemService(PowerManager::class.java)?.let { power ->
                thermalStatus = power.currentThermalStatus
                power.addThermalStatusListener(Runnable::run) {
                    thermalStatus = it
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
    private val overheated: Boolean
        get() {
            thermalWatch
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
            // Stem separation is background work: at most 2 ORT intra-op threads (OrtStemEngine also
            // clamps to 1..2), so the audio callback, UI, analysis and decode keep the other cores.
            inferenceThreads = { STEM_INFERENCE_THREADS },
            npuVendor = { npuStemBridge.npuVendor },
            npuBackendPath = { npuStemBridge.npuBackendPath },
            npuCacheDir = { npuStemBridge.npuCacheDir },
        )
    }
    val stemSeparator by lazy {
        StemSeparator(
            engine = { stemEngines.current() },
            legacy = LegacyTwoStem { l, r, rate -> vocals.separateBothWindows(l, r, rate) },
            cache = StemCache({ File(context.cacheDir, "stems") }),
            modelLock = stemLock,
            shouldStop = { stopped || overheated },
            legacyLock = vocalLock,
        )
    }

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
    private val reaperLock = Any()
    private var modelReaper: java.util.concurrent.ScheduledFuture<*>? = null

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
            val tag = structureModel.activeModelVersionTag()
            if (tag != null) "${AutomixV2Structure.NEURAL_VERSION}:$tag" else AutomixV2Structure.NEURAL_VERSION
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
            stemSeparator.forTrack(trackId, abort).separate(left, right, rate, start)
        },
        elapsedNow = ::elapsedNow,
        copyToRead = { trackId, uri, durationSeconds -> headAnalyzer.copyToRead(trackId, uri, durationSeconds) },
        structureModel = { structureModel },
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

    private fun hasUsableFull(trackId: String): Boolean = results[trackId]?.let {
        it.quality == TrackAnalysis.QUALITY_FULL && it.isUsable && trackId !in provisional && trackId !in sourcePending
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

    private data class PendingStemWindow(val trackId: String, val source: BackgroundTrackResolver.Source,
        val start: Double, val end: Double)

    /** Current/next queue entry, independent of the live pair preparation deadline. */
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
     * Why background stems must hold off right now, or null. Analysis of the pair, its required
     * decodes, a native session build and a rendering mix all outrank stem separation.
     */
    private fun currentStemYieldReason(): String? = stemYieldReason(
        mixCritical = AudioCriticalWindow.isActive(),
        renderBuilding = DjmixHeavyJobLock.renderBuildActive,
        analysisPending = running.isNotEmpty(),
        decodePending = PrepPriority.decodePending,
    )

    /**
     * Queue-worker pair prep warms actual CPU stems after FULL analysis.
     *
     * Priority: next-pair analysis and decode always beat stems. A window is only admitted while
     * nothing pair-critical is pending (the wait holds no permit and no lane), and a window that is
     * running when analysis arrives stops at its next chunk boundary, releases the shared heavy-job
     * permit and is resumed afterwards. Nothing here disables stems or shortens a window.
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
            // Warm the likely exit and first incoming cue before filling either deck's remaining span.
            deckWindows += (if (outgoing) windows.reversed() else windows).map { (start, end) ->
                PendingStemWindow(id, source, start, end)
            }
        }
        val pending = (0 until (deckWindows.maxOfOrNull { it.size } ?: 0)).flatMap { index ->
            deckWindows.mapNotNull { it.getOrNull(index) }
        }
        for ((id, source, start, end) in pending) {
            val window = start to end
            val wantFourForWindow = requireFourStems && stemSeparator.fourStemAllowed()
            val wanted = { stillWanted?.invoke() ?: (id !in cancelled) }
            // Already separated and cached: nothing to queue, no permit to take, no decode to pay.
            val version = loopAssetVersion(id, source.uri)
            if (version != null && stemSeparator.hasCachedCoverage(stemAssetKey(id, version), sampleRate, start, end, wantFourForWindow)) {
                stemTelemetry(outId, inId, id, start, "window", 0, "covered")
                continue
            }
            val thermalInterrupted = AtomicBoolean(false)
            val yielded = AtomicBoolean(false)
            val windowReady = AtomicBoolean(false)
            do {
                thermalInterrupted.set(false)
                yielded.set(false)
                if (!PrepThermalGate.awaitReady({ PrepThermalGate.currentStatus(context) }) {
                        released || stopped || !stemsEnabled() || memoryGeneration != stemMemoryGeneration.get()
                    }) return false
                // Hold off, holding nothing, while the pair's analysis/decode, a session build or a mix needs the cores.
                if (!awaitStemAdmission(
                        yieldReason = ::currentStemYieldReason,
                        giveUp = {
                            released || stopped || !stemsEnabled() || !wanted() ||
                                memoryGeneration != stemMemoryGeneration.get()
                        },
                        onWaiting = { reason -> stemTelemetry(outId, inId, id, start, "yield", 0, reason) },
                    )) return false
                if (!stemMemorySufficient(128L * 1024 * 1024)) return false
                // One process-wide stem lane + shared analysis memory permit. No 18 s live wrapper.
                suspendCancellableCoroutine<Unit> { continuation ->
                    val abortCause = AtomicReference<String?>(null)
                    val future = DjmixHeavyJobLock.submitStems(block = { token ->
                        val abort = {
                            val thermalPause = PrepThermalGate.shouldPause(PrepThermalGate.currentStatus(context))
                            if (thermalPause) thermalInterrupted.set(true)
                            // Pair-critical work arriving mid-window stops it at the next chunk boundary:
                            // analysis queues for the permit this job holds, and a decode that lingers is
                            // waiting for bytes or cores. Render/mix only gate admission of the next window.
                            val analysisPending = running.isNotEmpty()
                            val decodeStalled = PrepPriority.decodeStalled(STEM_DECODE_GRACE_MS)
                            val cause = when {
                                !continuation.isActive -> "cancelled"
                                released || stopped -> "stopped"
                                !wanted() -> "pair_changed"
                                memoryGeneration != stemMemoryGeneration.get() -> "memory_generation"
                                !npuStemBridge.canPrepareStems() -> "stems_unavailable"
                                token.isCancelled -> "token_cancelled"
                                thermalPause -> "thermal"
                                analysisPending -> "yield_analysis"
                                decodeStalled -> "yield_decode"
                                !stemMemorySufficient(32L * 1024 * 1024) -> "low_memory"
                                else -> null
                            }
                            if (cause != null) {
                                abortCause.compareAndSet(null, cause)
                                if (cause == "yield_analysis" || cause == "yield_decode") yielded.set(true)
                            }
                            cause != null
                        }
                        val oldPriority = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrDefault(Process.THREAD_PRIORITY_BACKGROUND)
                        val oldJavaPriority = Thread.currentThread().priority
                        try {
                            Thread.currentThread().priority = Thread.MIN_PRIORITY
                            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_LOWEST) }
                            passAbort.set(abort)
                            var began = elapsedNow()
                            prefetchStemWindows(
                                windows = listOf(window), enabled = ::stemsEnabled, shouldAbort = abort,
                                decode = { start, end ->
                                    began = elapsedNow()
                                    AudioCriticalWindow.awaitIfCritical(abort)
                                    if (abort()) null else StemWindowPlanner.sliceLoopRegion(
                                        loopRegion(id, source.uri, source.durationSeconds, start, end, sampleRate),
                                        sampleRate, start, end,
                                    )
                                },
                                cached = { pcm -> pcm.assetVersion?.let { asset ->
                                    stemSeparator.cachedOnly(stemAssetKey(id, asset),
                                        requireFourStems = wantFourForWindow && stemSeparator.fourStemAllowed(),
                                    ).separate(pcm.left, pcm.right, sampleRate, pcm.start)
                                } },
                                separate = { pcm -> separateTwoStage(id, pcm.left, pcm.right, sampleRate, pcm.start, abort,
                                    background = true,
                                    cacheTrackId = pcm.assetVersion?.let { stemAssetKey(id, it) } ?: id,
                                    onStage = { stage, ms, status ->
                                        stemTelemetry(outId, inId, id, window.first, stage, ms, status,
                                            detail = abortCause.get())
                                    },
                                ) },
                                onResult = { start, status, stems ->
                                    // Stage A remains usable and notifies the live pair, but it cannot
                                    // permanently complete prefetch while Stage B is still available.
                                    windowReady.set(stems != null && !abort() &&
                                        (stems.stemCount >= 4 || !wantFourForWindow || !stemSeparator.fourStemAllowed()))
                                    stemTelemetry(outId, inId, id, start, "window", elapsedNow() - began, status,
                                        stems?.stemCount ?: 0, detail = abortCause.get())
                                    if (stems != null && !abort()) runCatching { onStemCacheUpdated?.invoke(id) }
                                },
                            )
                            if (continuation.isActive) continuation.resume(Unit)
                        } catch (error: Throwable) {
                            if (continuation.isActive) continuation.resumeWithException(error)
                        } finally {
                            passAbort.remove()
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
                if (memoryGeneration != stemMemoryGeneration.get() || !stemsEnabled()) return false
            } while (thermalInterrupted.get() || yielded.get())
            complete = complete && windowReady.get()
        }
        return complete && anyPlanned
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
        ms: Long, status: String, count: Int = 0, detail: String? = null) {
        val base = mapOf("outId" to outId, "inId" to inId, "trackId" to id,
            "startSec" to start, "stage" to stage, "status" to status, "elapsedMs" to ms.coerceAtLeast(0),
            "stemCount" to count, "backend" to "cpu")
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
                    if (abort()) return@runCatching
                    // Optional stages never queue for the foreground memory permit. They
                    // release it only after the actual stage returns, including native work.
                    val perceived = DjmixHeavyJobLock.tryWithHeavyJobLock {
                        enrichPassWithPerception(trackId, uri, WholeTrack(baseline), abort).analysis
                    } ?: baseline
                    val refined = if (npuStemBridge.canRefineBoundaryVocals()) {
                        wholeTrackPipeline.refineBoundaryVocals(trackId, uri, perceived, {
                            abort() || !npuStemBridge.canRefineBoundaryVocals()
                        })
                    } else perceived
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
            results[trackId]?.isUsable == true || !lookaheadQueued.compareAndSet(false, true)) return false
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
        synchronized(reaperLock) {
            try {
                modelReaper?.cancel(false)
            } catch (error: Throwable) {
                recordAnalysisFailure(AnalysisFailure(AnalysisFailureStage.MODEL, "reaper_cancel", "", error.javaClass.name), error)
            }
            modelReaper = null
        }
    }

    /** Releases ORT sessions after [MODEL_IDLE_REAP_MS] idle (cancelled by new work). */
    private fun scheduleModelReaper() {
        if (running.isNotEmpty()) return
        synchronized(reaperLock) {
            if (running.isNotEmpty()) return
            try {
                modelReaper?.cancel(false)
                modelReaper = reaperExecutor.schedule(
                    {
                        if (running.isEmpty()) {
                            try {
                                tracker.release()
                                vocalPresence.release()
                                vocals.release()
                                if (structureModelDelegate.isInitialized()) structureModel.release()
                            } catch (error: Throwable) {
                                recordAnalysisFailure(
                                    AnalysisFailure(AnalysisFailureStage.MODEL, "reaper_release", "", error.javaClass.name), error,
                                )
                            }
                        }
                    },
                    MODEL_IDLE_REAP_MS,
                    TimeUnit.MILLISECONDS,
                )
            } catch (error: Throwable) {
                recordAnalysisFailure(AnalysisFailure(AnalysisFailureStage.MODEL, "reaper_schedule", "", error.javaClass.name), error)
            }
        }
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
     * Never overwrites `full`.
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
        if (existing != null && existing.quality == TrackAnalysis.QUALITY_FULL) return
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
        val retryKey = "$analysisUri:$modelGeneration:$inputVersion"
        if (!transientRetries.allow(trackId, retryKey, elapsedNow())) return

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
            requireFull && recorded.isUsable && recorded.quality != TrackAnalysis.QUALITY_FULL -> usableComplete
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
        if (recorded != null && !supersedable && !needsStructure) {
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
                    "queueMs" to elapsedNow() - work.queuedAtMs))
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
                if (!refreshing && !usableComplete && trackId !in provisional && !results.containsKey(trackId)) {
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
                            val provenance = enriched!!.provenance.copy(
                                declaredModelVersions = landed.provenance?.declaredModelVersions.orEmpty())
                            persistAnalysis(trackId, landed.copy(provenance = provenance))
                            transientRetries.reset(trackId)
                            emitUpdate(trackId)
                        } else if (!abort()) transientRetries.failed(trackId, retryKey, elapsedNow())
                        return@execute // Never broaden this missing-only pass into whole analysis.
                    }
                    if (landed?.isUsable == true &&
                        ((!requireFull && !usableComplete) ||
                            (trackId !in provisional && (!requireFull || hasUsableFull(trackId))))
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
                                try {
                                    store.save(trackId, whole)
                                } catch (error: Throwable) {
                                    recordAnalysisFailure(
                                        AnalysisFailure(AnalysisFailureStage.STORE, "legacy_save", trackId, error.javaClass.name), error,
                                    )
                                }
                                try {
                                    persistAnalysis(trackId, whole)
                                } catch (error: Throwable) {
                                    recordAnalysisFailure(
                                        AnalysisFailure(AnalysisFailureStage.STORE, "djmix_save", trackId, error.javaClass.name), error,
                                    )
                                }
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
                            transientRetries.failed(trackId, retryKey, elapsedNow())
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
                    transientRetries.failed(trackId, retryKey, elapsedNow())
                    headRendition?.let { headAnalyzer.headAttempts.remove(it.key) }
                    emitUpdate(trackId)
                }
            } catch (error: Throwable) {
                if (abort()) return@execute
                val stage = if (usableComplete) AnalysisFailureStage.WHOLE else AnalysisFailureStage.HEAD
                recordAnalysisFailure(AnalysisFailure(stage, "worker", trackId, error.javaClass.name), error)
                Log.w(TAG, "Analysis of $trackId failed", error)
                transientRetries.failed(trackId, retryKey, elapsedNow())
                emitUpdate(trackId)
            } finally {
                if (work.cancelled || (requireFull && backgroundActive?.invoke() != true)) {
                    if (headRendition != null && headAttempt != null) headAnalyzer.headAttempts.remove(headRendition.key, headAttempt)
                }
                if (work.expired(elapsedNow(), deadlineOf(usableComplete)) && running.isCurrent(work)) {
                    transientRetries.failed(trackId, retryKey, elapsedNow())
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
                    "usable" to (results[trackId]?.isUsable == true)))
                emitUpdate(trackId)
                if (running.isEmpty()) scheduleModelReaper()
            }
        } } catch (error: java.util.concurrent.RejectedExecutionException) {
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
        beatGridVerifier = BeatThisGridVerifier(
            modelPath = {
                AutomixModels.verifiedPathOrNull(AutomixModels.BEAT) ?: beatVerifierModelPath()
            },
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

    /**
     * Enriches one whole-track pass in place under the same heavy-job lock.
     * Any failure degrades to the unenriched baseline: perception adds
     * evidence, it never gates the analysis.
     */
    private fun enrichPassWithPerception(trackId: String, analysisUri: Uri, pass: WholeTrack, shouldAbort: () -> Boolean): WholeTrack {
        val baseline = pass.analysis ?: return pass
        if (pass.aborted || baseline.quality != TrackAnalysis.QUALITY_FULL || !baseline.isUsable) return pass
        val enriched = runCatching { computePerception(trackId, analysisUri, baseline, shouldAbort) }
            .onFailure { AnalysisLog.warn("Perception enrichment skipped for $trackId", it) }
            .getOrDefault(baseline)
        return if (enriched === baseline) pass else WholeTrack(enriched, pass.decodedShort, pass.aborted)
    }

    /**
     * The perception pass over one FULL analysis: kick-transient micro-snap,
     * per-beat sub-bass RMS and
     * 12-bin chroma, DJ phrase roles, and the anti-butchering integrity
     * window — all over a fresh mono decode of the same copy the pipeline
     * analysed (the pipeline's own buffer is released before this runs).
     */
    private fun computePerception(trackId: String, analysisUri: Uri, baseline: TrackAnalysis, shouldAbort: () -> Boolean): TrackAnalysis {
        if (stopped || released || overheated || shouldAbort()) return baseline
        val durationMs = (baseline.duration * 1000.0).roundToLong()
        if (durationMs <= 0L || durationMs > MAX_PERCEPTION_TRACK_MS) return baseline
        val beatsPerBar = baseline.beatsPerBar.coerceIn(2, 12)
        val beatsSec = baseline.wholeTrackBeats.ifEmpty {
            (baseline.headBeats?.beats.orEmpty() + baseline.tailBeats?.beats.orEmpty())
                .filter { it.isFinite() && it >= 0.0 }
        }.ifEmpty {
            if (baseline.bpm > 1.0 && baseline.downbeats.isNotEmpty()) {
                // Expand each downbeat into its bar beats, as the V3 mapper does.
                val beatSec = 60.0 / baseline.bpm
                baseline.downbeats.flatMapIndexed { index, down ->
                    val next = baseline.downbeats.getOrNull(index + 1) ?: (down + beatSec * beatsPerBar)
                    (0 until beatsPerBar).map { step -> down + step * beatSec }.filter { it < next }
                }
            } else {
                emptyList()
            }
        }.filter { it.isFinite() && it >= 0.0 }.distinct().sorted()
        if (beatsSec.isEmpty()) return baseline

        AudioCriticalWindow.awaitIfCritical(shouldAbort)
        if (shouldAbort()) return baseline
        val copy = headAnalyzer.copyToRead(trackId, analysisUri, baseline.duration) ?: return baseline
        val decoded = runCatching {
            copy.open()?.use {
                AudioDecoder.decodeRegion(it, 0.0, baseline.duration, trackId, "perception") { shouldAbort() || yieldOrStopped() }
            }
        }.getOrNull() ?: return baseline
        val (decodedPcm, actualStart) = decoded
        // Comb fitting and the per-beat DSP below take global beat timestamps
        // but no PCM offset. Honour a genuinely late first PTS here as well.
        val pcm = AudioDecoder.atTrackOrigin(decodedPcm, actualStart) ?: return baseline
        val rate = pcm.sampleRate.toInt()
        if (rate < 8_000 || pcm.samples.size < rate) return baseline
        val samples = pcm.samples
        if (stopped || released || overheated) return baseline

        val beatsMs = beatsSec.map { (it * 1000.0).roundToLong() }.distinct().sorted()
        val downbeatsMs = baseline.downbeats.filter { it.isFinite() && it >= 0.0 }
            .map { (it * 1000.0).roundToLong() }.distinct().sorted()

        AudioCriticalWindow.awaitIfCritical(shouldAbort)
        if (shouldAbort()) return baseline
        // Syvenu is already RMS-gated/calibrated by WholeTrackPipeline before
        // baseline publication. Recalibration here would subtract its floor twice.
        // 2. Beat This! replaces a weak or 2:3-ambiguous grid, then a 1 ms comb
        //    fit locks beats to kick onsets. Downbeats are indices of that beat array.
        val verified = consultBeatGridVerifier(trackId, baseline, beatsMs, downbeatsMs, samples, rate, shouldAbort)
        if (shouldAbort()) return baseline
        var gridBeatsMs = verified?.beatsMs ?: beatsMs
        var gridBpm = verified?.bpm ?: baseline.bpm
        var gridConfidence = verified?.confidence ?: baseline.beatConfidence
        val fit = BeatGridSnap.snapBeatsWithCombFit(gridBeatsMs, samples, rate, beatsPerBar,
            downbeatsMs = verified?.downbeatsMs ?: downbeatsMs)
        if (shouldAbort()) return baseline
        val snappedBeatsMs = fit.beatsMs
        val snappedDownbeatsMs = fit.downbeatsMs

        // 3. Per-beat sub-bass (<120 Hz) RMS and 12-bin chroma.
        val perBeatSubBass = PerBeatFeatures.perBeatSubBassRmsDb(samples, rate, snappedBeatsMs)
        if (shouldAbort()) return baseline
        val perBeatChroma = PerBeatFeatures.perBeatChroma(samples, rate, snappedBeatsMs)

        AudioCriticalWindow.awaitIfCritical(shouldAbort)
        if (shouldAbort()) return baseline
        // 4. Phrase roles + the anti-butchering integrity window. The neural
        //    structure model is consulted through its existing StructureModel
        //    slot only when it is already available.
        val structure = TrackStructureAnalyzer(
            neural = { runCatching { structureModel }.getOrNull()?.takeIf { it.isModelAvailable() } },
        ).analyze(
            TrackStructureRequest(
                pcm = samples,
                sampleRate = rate,
                durationMs = durationMs,
                bpm = baseline.bpm,
                beatsMs = snappedBeatsMs,
                downbeatsMs = snappedDownbeatsMs,
                beatsPerBar = beatsPerBar,
                vocalPresence50fps = baseline.vocalPresence50fps.toFloatArray(),
                audibleEndMs = (baseline.contentEndTime.takeIf { it > 0.0 } ?: baseline.duration)
                    .let { (it * 1000.0).roundToLong() },
            ),
        )

        // 5. Synced LRC / word spans, then snap each edge onto a real breath pocket.
        val rawLyricSpans = lyricPhraseSpansSource?.let { source ->
            runCatching { source(trackId, durationMs) }.getOrNull()
        }.orEmpty().filter { it.endMs > it.startMs }
        if (shouldAbort()) return baseline
        val breathPockets = VocalPhraseTracker.detectBreathPockets(samples, rate)
        val loudP90 = PerBeatFeatures.computeLoudSectionP90Lufs(samples, rate)
        val shortTermLufs = PerBeatFeatures.shortTermLufsCurve(samples, rate)
        val lyricSpans = rawLyricSpans.map { span ->
            val resolution = VocalPhraseTracker.resolveVocalPhraseFinishMs(
                exitMs = (span.endMs - 1L).coerceAtLeast(span.startMs),
                lyricSpans = listOf(span),
                breathPocketsMs = breathPockets,
                barMs = if (gridBpm > 1.0) (60_000.0 / gridBpm * beatsPerBar).roundToLong() else 2_000L,
            )
            val entryPocket = VocalPhraseTracker.nearestBreathPocket(span.startMs, breathPockets)
            val finishPocket = VocalPhraseTracker.nearestBreathPocket(span.endMs, breathPockets)
            val entry = (if (entryPocket != null) resolution.snappedEntryMs else null) ?: span.startMs
            val finish = (if (finishPocket != null) resolution.phraseFinishMs else null) ?: span.endMs
            com.music.bitchord.djmix.core.contracts.LyricPhraseSpan(
                entry.coerceAtLeast(0L),
                finish.coerceAtLeast(entry),
            )
        }

        val snappedBeatsSec = snappedBeatsMs.map { it / 1000.0 }
        val seamed = SeamedBeats(
            snappedBeatsSec,
            snappedDownbeatsMs.map { it / 1000.0 },
            gridConfidence,
            beatsPerBar,
        )
        val midSec = baseline.duration / 2.0
        val headSide = AudioMath.beatSide(seamed, 0.0, midSec)
        val tailSide = AudioMath.beatSide(seamed, midSec, baseline.duration)

        return baseline.copy(
            bpm = if (gridBpm.isFinite() && gridBpm > 0.0) gridBpm else baseline.bpm,
            beatInterval = if (gridBpm.isFinite() && gridBpm > 1.0) 60.0 / gridBpm else baseline.beatInterval,
            beatConfidence = gridConfidence.coerceIn(0.0, 1.0),
            wholeTrackBeats = snappedBeatsSec,
            downbeats = seamed.downbeats,
            headBeats = headSide ?: baseline.headBeats,
            tailBeats = tailSide ?: baseline.tailBeats,
            perBeatSubBassRmsDb = perBeatSubBass,
            perBeatChroma = perBeatChroma.map { it.toList() },
            phraseSpans = structure.phraseSpans,
            lyricSpans = lyricSpans,
            minSafeExitMs = structure.minSafeExitMs,
            recommendedCueInMs = structure.recommendedCueInMs,
            breathPocketsMs = breathPockets,
            loudSectionP90Lufs = loudP90.takeIf { it.isFinite() },
            shortTermLufsCurve = shortTermLufs,
        )
    }

    private data class ReplacedGrid(
        val beatsMs: List<Long>,
        val downbeatsMs: List<Long>,
        val bpm: Double?,
        val confidence: Double,
    )

    /**
     * When confidence is under 0.85, BPM is outside 70–180, or the meter is
     * ambiguous, a successful Beat This! grid replaces [beatsMs] and the downbeats.
     * A missing model leaves the nirovi grid unchanged.
     */
    private fun consultBeatGridVerifier(
        trackId: String,
        baseline: TrackAnalysis,
        beatsMs: List<Long>,
        downbeatsMs: List<Long>,
        pcmMono: FloatArray,
        sampleRate: Int,
        shouldAbort: () -> Boolean,
    ): ReplacedGrid? {
        if (!BeatGridSnap.shouldConsultVerifier(baseline.beatConfidence, baseline.bpm, baseline.beatsPerBar)) return null
        val verifier = beatGridVerifier
        if (verifier == null || !runCatching { verifier.isAvailable() }.getOrDefault(false)) {
            Log.d(
                TAG,
                "Beat grid for $trackId weak (conf=${baseline.beatConfidence} bpm=${baseline.bpm}); " +
                    "keeping nirovi grid, no verifier installed",
            )
            return null
        }
        val result = runCatching {
            val request = BeatVerificationRequest(
                    beatsMs = beatsMs,
                    downbeatsMs = downbeatsMs,
                    bpm = baseline.bpm,
                    beatsPerBar = baseline.beatsPerBar,
                    gridConfidence = baseline.beatConfidence.toFloat(),
                    pcmMono = pcmMono,
                    sampleRate = sampleRate,
                )
            if (verifier is BeatThisGridVerifier) verifier.verify(request, shouldAbort) else verifier.verify(request)
        }.getOrNull() ?: return null
        if (!result.trusted || result.adjustedBeatsMs.size < 4) {
            Log.d(
                TAG,
                "Beat grid for $trackId kept nirovi grid after ${verifier.id}: trusted=${result.trusted} ${result.note}",
            )
            return null
        }
        Log.d(
            TAG,
            "Beat grid for $trackId replaced by ${verifier.id}: beats=${result.adjustedBeatsMs.size} " +
                "bpm=${result.adjustedBpm} conf=${result.confidence} ${result.note}",
        )
        return ReplacedGrid(
            beatsMs = result.adjustedBeatsMs,
            downbeatsMs = result.adjustedDownbeatsMs.ifEmpty { result.adjustedBeatsMs },
            bpm = result.adjustedBpm,
            confidence = result.confidence.toDouble().coerceIn(0.0, 1.0),
        )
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

    private fun contentHashForUri(trackId: String, uri: Uri, forTape: Boolean = false): String? {
        val path = uri.path
        val file = path?.let(::File)?.takeIf { it.isFile }
        val fingerprint = if (file != null) {
            "file:${file.canonicalPath}:${file.length()}:${file.lastModified()}"
        } else if (uri.scheme == "content") {
            // Keep ordinary analysis/provenance keys unchanged during the E1 trial.
            ContentSourceFingerprint.of(resolver, uri, forTape) ?: return null
        } else {
            return null // No local file/content metadata: never guess a remote cache rendition.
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
        val stageAReady = stemModels.resolveTwoStage().stageA != null ||
            runCatching { AutomixModels.verifiedPathOrNull(AutomixModels.VOCALS) != null }.getOrDefault(false)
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

    // Tapes alone opt into the MediaStore version. Do not widen loopAssetVersion:
    // that changes analysis restoration and P4 planner/stem eligibility.
    private fun tapeAssetVersionFor(
        trackId: String,
        resolvedUri: Uri,
        rendition: AudioCache.Rendition? = null,
    ): String? {
        if (LocalAudioSource.isLocal(resolvedUri)) {
            return contentHashForUri(trackId, resolvedUri, forTape = true)?.let { "$resolvedUri|$it" }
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
        vocals.release()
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
        runCatching { stemSeparator.trim() }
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

        /** Background stem separation never uses more ORT intra-op threads than this. */
        const val STEM_INFERENCE_THREADS = 2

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

        /** vc108 Wave 1-C: perception runs only on normal-length tracks; longer ones keep the plain analysis. */
        const val MAX_PERCEPTION_TRACK_MS = 600_000L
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
