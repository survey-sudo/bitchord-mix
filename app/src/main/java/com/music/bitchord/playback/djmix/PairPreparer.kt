package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.djmix.core.contracts.MixEnergyMode
import com.music.bitchord.djmix.core.contracts.AutoMixEnergyDecision
import com.music.bitchord.djmix.core.contracts.deriveAutoMixEnergy
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy

import android.os.Process
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel as CoreDjLevel
import com.music.bitchord.djmix.core.contracts.FailureKind
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.MixVerdict
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.RecipeV2
import com.music.bitchord.djmix.core.contracts.RenderGeometryV1
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionPortfolio
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.defaultEnergyFor
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.machine.MixMachine
import com.music.bitchord.djmix.core.machine.MixMachineConfig
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.MixEffect
import com.music.bitchord.djmix.core.machine.RendererTier
import com.music.bitchord.djmix.core.analysis.BeatGridSnap
import com.music.bitchord.djmix.core.analysis.VocalPhraseTracker
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.djmix.core.planner.BuiltInRecipeCatalog
import com.music.bitchord.djmix.core.planner.PairPlanner
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.djmix.core.planner.UpcomingTrackSummary
import com.music.bitchord.playback.AutomixTelemetry
import com.music.bitchord.playback.djmix.prep.CanonicalResourceCache
import com.music.bitchord.playback.djmix.prep.performanceStamp
import com.music.bitchord.playback.djmix.store.DjmixAnalysisStore
import com.music.bitchord.playback.djmix.diagnostics.FlagsSnapshot
import com.music.bitchord.djmix.core.learning.TasteSignal
import com.music.bitchord.djmix.core.learning.TasteSnapshot
import java.security.MessageDigest
import java.nio.ByteBuffer
import java.nio.ByteOrder
import com.music.bitchord.playback.engine.Tape
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.djmix.core.planner.StemReadiness
import com.music.bitchord.djmix.core.planner.maestro.isStemDependentMove
import com.music.bitchord.playback.smart.PortfolioCandidateRef
import com.music.bitchord.playback.smart.TryAnotherMoveDecision
import com.music.bitchord.playback.smart.TRY_ANOTHER_MOVE_MIN_LEAD_MS
import com.music.bitchord.playback.smart.decideTryAnotherMove
import com.music.bitchord.playback.smart.describeCommitted
import com.music.bitchord.playback.smart.attachedStemKinds
import com.music.bitchord.playback.smart.plannedStemKinds
import com.music.bitchord.playback.smart.distinctPortfolio
import com.music.bitchord.playback.smart.CommittedExecutionFacts
import com.music.bitchord.playback.smart.CommittedPhase
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.playback.smart.LyricCue
import com.music.bitchord.playback.smart.LastMixFeed
import com.music.bitchord.playback.smart.MixInspectorFeed
import com.music.bitchord.playback.smart.MixInspectorPhase
import com.music.bitchord.playback.smart.MixInspectorRecipeScore
import com.music.bitchord.playback.smart.MixInspectorState
import com.music.bitchord.playback.smart.MixInspectorTrack
import com.music.bitchord.playback.smart.PhraseMaps
import com.music.bitchord.playback.smart.PhraseScript
import com.music.bitchord.playback.smart.SongMap
import com.music.bitchord.playback.smart.SongMaps
import com.music.bitchord.playback.smart.AudioCriticalWindow
import com.music.bitchord.playback.smart.StemKind
import com.music.bitchord.playback.smart.StemSet
import com.music.bitchord.playback.smart.byteSize
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.choreo.AutomixV2Choreo
import com.music.bitchord.playback.smart.choreo.Candidate
import com.music.bitchord.playback.smart.choreo.ChoreoCaps
import com.music.bitchord.playback.smart.choreo.ChoreoRendererBridge
import com.music.bitchord.playback.smart.choreo.ChoreoScript
import com.music.bitchord.playback.smart.choreo.ChoreoSessionGlue
import com.music.bitchord.playback.smart.choreo.DjLevel
import com.music.bitchord.playback.smart.choreo.RecipeId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToLong

/** Overlay a region-local 50 fps stem measurement on the source-clock track curve. */
internal fun mergeStemVocalPresence(
    existing: List<Float>,
    activation: FloatArray,
    regionStartSec: Double,
    regionEndSec: Double,
    durationSec: Double,
): List<Float> {
    if (activation.isEmpty() || !regionStartSec.isFinite() || !regionEndSec.isFinite() ||
        regionEndSec <= regionStartSec
    ) return existing
    val fps = VocalPhraseTracker.FRAME_RATE.toDouble()
    val trackFrames = if (durationSec.isFinite() && durationSec > 0.0) ceil(durationSec * fps) else existing.size.toDouble()
    if (trackFrames > Int.MAX_VALUE) return existing
    val count = maxOf(existing.size, trackFrames.toInt())
    if (count == 0) return existing
    val startFrame = regionStartSec * fps
    // Only global frame timestamps inside [start, end) belong to this region.
    val first = ceil(startFrame).coerceIn(0.0, trackFrames).toInt()
    val end = ceil(regionEndSec * fps).coerceIn(first.toDouble(), trackFrames).toInt()
    if (end <= first) return existing
    val merged = MutableList(count) { existing.getOrNull(it) ?: 0f }
    for (frame in first until end) {
        val local = (frame - startFrame).toInt()
        val value = activation.getOrNull(local) ?: continue
        if (value.isFinite()) merged[frame] = value.coerceIn(0f, 1f)
    }
    return merged
}

/**
 * Lifecycle state machine for background preparation of an upcoming `(outId, inId)` pair.
 */
enum class PrepState {
    IDLE,
    ANALYZING,
    PLANNED,
    STEMMING,
    PREPARED,
    BUILDING,
    ARMED,
    RUNNING,
    DONE,
}

/**
 * Per-transition preparation & execution timing record emitted as `mix.timing` telemetry
 * and exposed for the Mix Inspector.
 */
data class PairTimings(
    val outId: String = "",
    val inId: String = "",
    val prepStartMs: Long = 0L,
    val analysisMs: Long = 0L,
    val planMs: Long = 0L,
    val stemMsOut: Long = 0L,
    val stemMsIn: Long = 0L,
    val preparedLeadSec: Double = 0.0,
    val buildMs: Long = 0L,
    val armLeadMs: Long = 0L,
    val watchdog: Boolean = false,
    val path: String = "",
    val level: String = "",
    val move: String = "",
    val fxCount: Int = 0,
    val stems: Int = 0,
    val fallbackReason: String = "",
    /** Renderer limiter latency the outgoing sink rendered ahead by (frames); 0 before the takeover. */
    val limiterLatencyFrames: Long = 0L,
    /** Frames the deck's pre-roll lags the song it took over from (positive: deck late); null until measured. */
    val spliceLagFrames: Int? = null,
    /** Normalised correlation of deck and song at [spliceLagFrames]; null until measured. */
    val spliceCorrelation: Double? = null,
) {
    fun toTelemetryMap(): Map<String, Any?> = mapOf(
        "outId" to outId,
        "inId" to inId,
        "prepStartMs" to prepStartMs,
        "analysisMs" to analysisMs,
        "planMs" to planMs,
        "stemMsOut" to stemMsOut,
        "stemMsIn" to stemMsIn,
        "preparedLeadSec" to preparedLeadSec,
        "buildMs" to buildMs,
        "armLeadMs" to armLeadMs,
        "watchdog" to watchdog,
        "path" to path,
        "level" to level,
        "move" to move,
        "fxCount" to fxCount,
        "stems" to stems,
        "fallbackReason" to fallbackReason,
        "limiterLatencyFrames" to limiterLatencyFrames,
        "spliceLagFrames" to spliceLagFrames,
        "spliceCorrelation" to spliceCorrelation,
    )
}

data class PrepTrack(
    val id: String,
    val durationSec: Double,
    val title: String = "",
    val artist: String = "",
    val albumTitle: String = "",
    val trackNumber: Int = 0,
    val albumArtist: String = "",
    val mediaItem: MediaItem? = null,
    val uri: Any? = null,
    val genre: String? = null,
)

data class PrepRequest(
    val outTrack: PrepTrack,
    val inTrack: PrepTrack,
    val djLevel: DjLevel,
    val positionSec: Double,
    val sampleRate: Int = 48_000,
    val albumOrder: Boolean = false,
    val preferStraight: Boolean = false,
    val excludedRecipes: Set<RecipeId> = emptySet(),
    val fallbackSeconds: Double = 8.0,
    val lyricsOut: List<LyricCue> = emptyList(),
    val lyricsIn: List<LyricCue> = emptyList(),
    val minExitMs: Long? = null,
    val preferNoStemVariant: Boolean = false,
    val machineGeneration: Long? = null,
    /** Exact registry IDs, including canonical recipes that have no legacy enum entry. */
    val excludedRecipeIds: Set<String> = emptySet(),
    /** Optional next+1 item captured with the pair on the player thread. */
    val lookaheadTrack: PrepTrack? = null,
    /**
     * True when `outTrack.id == inTrack.id` but the two sides are *different adjacent queue
     * occurrences* of the same media (for example a queue holding `[A, A, B]`). A self-pair is
     * then a legitimate transition: the outgoing occurrence's exit window and the incoming
     * occurrence's entry window are different PCM regions of the same track, and analysis/stems
     * are reused. When false, an equal-ID pair is the same occurrence and is refused.
     */
    val sameMediaDistinctOccurrence: Boolean = false,
    /** Tracks after Song B, at most three, for set-arc planning. */
    val upcomingTracks: List<UpcomingTrackSummary> = emptyList(),
    val occurrenceToken: String? = null,
    val mixEnergy: Int = defaultEnergyFor(toCoreDjLevel(djLevel)),
    val energyMode: MixEnergyMode = MixEnergyMode.MANUAL,
    val autoEnergyDecision: AutoMixEnergyDecision? = null,
    val floorFrom: TransitionPlanV1? = null,
    val stemRecoveryFrom: TransitionPlanV1? = null,
)

/**
 * What makes [live] another mix than this one, or empty. The position moves by itself, and the songs after the pair
 * gain an analysis at any moment: neither takes a finished mix away from the pair that is about to play it.
 */
internal fun PrepRequest.changesFor(live: PrepRequest): String {
    val same = live.copy(positionSec = positionSec, lookaheadTrack = lookaheadTrack, upcomingTracks = upcomingTracks)
    if (same == this) return ""
    return listOfNotNull(
        "tracks".takeIf { same.outTrack != outTrack || same.inTrack != inTrack },
        "energy".takeIf { same.mixEnergy != mixEnergy || same.djLevel != djLevel || same.energyMode != energyMode },
        "lyrics".takeIf { same.lyricsOut != lyricsOut || same.lyricsIn != lyricsIn },
        "exclusions".takeIf { same.excludedRecipes != excludedRecipes || same.excludedRecipeIds != excludedRecipeIds },
        "generation".takeIf { same.machineGeneration != machineGeneration },
    ).joinToString("+").ifEmpty { "other" }
}

private fun executionDescriptor(pair: PreparedPair, plan: TransitionPlanV1?) = describeCommitted(
    CommittedExecutionFacts(
        phase = when (pair.state) {
            PrepState.ARMED -> CommittedPhase.ARMED
            PrepState.RUNNING -> CommittedPhase.RUNNING
            PrepState.PREPARED, PrepState.BUILDING -> CommittedPhase.READY
            else -> CommittedPhase.OTHER
        },
        usingNoStemVariant = pair.useNoStemVariant || pair.preparedSessionNoStem,
        rendererTier = pair.rendererTier,
        attachedStemKinds = plan.attachedStemKinds(),
        plannedStemKinds = plan.plannedStemKinds(),
        overlapMs = plan?.overlapDurationMs ?: -1L,
        overlapBars = plan?.let { (it.overlapDurationMs / it.barDurationMs.coerceAtLeast(1L)).toInt() } ?: 0,
        placementCleanHandover = plan?.recipeName?.contains("Clean Handover", ignoreCase = true) == true ||
            plan?.placementReasons?.any { it.contains("clean_handover") } == true,
        recipeId = plan?.recipeId,
        recipeName = plan?.recipeName,
        technique = plan?.choreography?.technique,
        bassSwap = plan?.choreography?.bassSwap == true,
        outgoingBpm = pair.outAnalysis?.bpm?.takeIf { it.isFinite() && it > 0.0 }?.toInt() ?: 0,
        incomingBpm = pair.inAnalysis?.bpm?.takeIf { it.isFinite() && it > 0.0 }?.toInt() ?: 0,
        gates = plan?.acousticVerification?.gates.orEmpty(),
        unavailableGates = plan?.acousticVerification?.unavailableEvidence.orEmpty(),
        acousticReport = plan?.acousticVerification,
        djLevel = plan?.djLevel ?: toCoreDjLevel(pair.djLevel),
        rawDiagnostics = pair.timings.fallbackReason,
    ),
)

data class PreparedPair(
    val outId: String,
    val inId: String,
    val outTitle: String = "",
    val outArtist: String = "",
    val inTitle: String = "",
    val inArtist: String = "",
    val djLevel: DjLevel,
    val state: PrepState,
    val plan: LoopMix.Plan? = null,
    val phraseScript: PhraseScript? = null,
    val v2Prep: ChoreoSessionGlue.Prep? = null,
    val script: ChoreoScript? = null,
    val topCandidates: List<Candidate> = emptyList(),
    val outStems: StemSet? = null,
    val inStems: StemSet? = null,
    val outRegion: LoopRegion? = null,
    val inRegion: LoopRegion? = null,
    val outPcmVersion: String? = null,
    val inPcmVersion: String? = null,
    val sampleRate: Int = 48_000,
    val outAnalysis: TrackAnalysis? = null,
    val inAnalysis: TrackAnalysis? = null,
    val outSongMap: SongMap? = null,
    val inSongMap: SongMap? = null,
    val sungOut: List<LoopMix.Span>? = null,
    val sungIn: List<LoopMix.Span>? = null,
    val albumOrder: Boolean = false,
    val timings: PairTimings = PairTimings(outId = outId, inId = inId, level = djLevel.name),
    val preparedAtMs: Long = 0L,
    val plannedWindowStartSec: Double = 0.0,
    val plannedWindowEndSec: Double = 0.0,
    val entryCueSec: Double = 0.0,
    val generation: Long = 0L,
    val analysisSignature: String = "",
    val straightRateMode: StraightRateMode? = null,
    val transitionPlanV1: TransitionPlanV1? = null,
    /** Detached registry recipe retained with the frozen generation. */
    val frozenRecipe: RecipeV2? = null,
    /** Complete canonical script after host geometry compilation, when available. */
    val canonicalScript: TransitionScriptV1? = null,
    /** Same frozen recipe/geometry compiled with its declared no-stem steps. */
    val canonicalNoStemScript: TransitionScriptV1? = null,
    /** Exact geometry used by [canonicalScript], retained for diagnostics/replay. */
    val renderGeometry: RenderGeometryV1? = null,
    val useNoStemVariant: Boolean = false,
    val preparedSession: LoopMixSession? = null,
    val preparedSessionNoStem: Boolean = false,
    /** Tier-0 session retained so a Tier-1 build can swap without copying PCM. */
    val safeSession: LoopMixSession? = null,
    val rendererTier: RendererTier? = null,
    val lastRefusalReason: RefusalReason? = null,
    internal val outStemWindowStartSec: Double? = null,
    internal val outStemWindowEndSec: Double? = null,
    internal val inStemWindowStartSec: Double? = null,
    internal val inStemWindowEndSec: Double? = null,
    /** Planner V3 inputs frozen with transitionPlanV1, independent of later refinement fields. */
    val frozenOutAnalysisV3: TrackAnalysisV3? = null,
    val frozenInAnalysisV3: TrackAnalysisV3? = null,
    /** Top distinct plans from [com.music.bitchord.djmix.core.planner.PairPlanner.planPortfolio], winner first. */
    val portfolioCandidates: List<TransitionPlanV1> = emptyList(),
    /** Index of the candidate currently committed on this pair. */
    val portfolioCursor: Int = 0,
    /** Changes whenever the frozen execution inputs are replaced within one generation. */
    val variantRevision: Long = 0L,
    val mixEnergy: Int = defaultEnergyFor(toCoreDjLevel(djLevel)),
    val energyMode: MixEnergyMode = MixEnergyMode.MANUAL,
    val autoEnergyDecision: AutoMixEnergyDecision? = null,
    /** The optional build must install the full frozen stem contract, not a partial variant. */
    internal val cachedHeroInputs: Boolean = false,
)

internal fun inspectorTasteAdjustment(value: Double?): Double = when {
    value == null || !value.isFinite() -> 0.0
    else -> value.coerceIn(-0.3, 0.3)
}

internal fun learningGatedPlannerWeights(
    learningEnabled: Boolean,
    genreClass: String,
    provider: (String) -> Map<String, Double>,
): Map<String, Double> = if (learningEnabled) provider(genreClass).toMap() else emptyMap()

internal fun <T> combineInspectorPolicy(
    pair: StateFlow<T>,
    learningEnabled: StateFlow<Boolean>,
): Flow<Pair<T, Boolean>> = combine(pair, learningEnabled) { snapshot, enabled -> snapshot to enabled }

/** Worker-only archival projection of the actual frozen inputs; absent provenance stays absent. */
internal fun retainedContextFor(
    pair: PreparedPair,
    flags: FlagsSnapshot,
    taste: TasteSnapshot,
    hashPcm: (FloatArray) -> String = ::preparedPcmSha256,
): RetainedMixContext? {
    val plan = pair.transitionPlanV1 ?: return null
    if (plan.generation != pair.generation || plan.outTrackId != pair.outId || plan.inTrackId != pair.inId) return null
    val script = if (pair.preparedSessionNoStem || pair.useNoStemVariant) pair.canonicalNoStemScript else pair.canonicalScript
    val assets = linkedMapOf<String, String>()
    fun add(name: String, left: FloatArray, right: FloatArray) {
        assets["${name}_left_f32le"] = hashPcm(left)
        assets["${name}_right_f32le"] = hashPcm(right)
    }
    pair.outRegion?.let { add("prepared_out_region", it.left, it.right) }
    pair.inRegion?.let { add("prepared_in_region", it.left, it.right) }
    for ((name, stems) in listOf("prepared_out" to pair.outStems, "prepared_in" to pair.inStems)) {
        stems ?: continue
        for ((kind, left) in stems.left) stems.right[kind]?.let { add("${name}_${kind.name.lowercase()}", left, it) }
    }
    val mode = pair.frozenOutAnalysisV3?.structure?.mode
        ?.takeIf { it.isNotBlank() && it == pair.frozenInAnalysisV3?.structure?.mode }
    return RetainedMixContext(
        planId = plan.planId, generation = plan.generation, outTrackId = pair.outId, inTrackId = pair.inId,
        transitionPlanV1 = plan, frozenRecipe = pair.frozenRecipe,
        renderGeometry = script?.renderGeometry ?: pair.renderGeometry, transitionScript = script,
        analysisA = pair.frozenOutAnalysisV3,
        analysisB = pair.frozenInAnalysisV3,
        genreClass = mode, flagsSnapshot = flags, tasteSnapshot = taste, assetSha256 = assets,
    )
}

/** Digest exact prepared planar Float32 samples in declared little-endian order, in bounded chunks. */
internal fun preparedPcmSha256(samples: FloatArray): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN)
    for (sample in samples) {
        if (buffer.remaining() < 4) { digest.update(buffer.array(), 0, buffer.position()); buffer.clear() }
        buffer.putInt(sample.toRawBits())
    }
    digest.update(buffer.array(), 0, buffer.position())
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/**
 * Background pipeline that prepares `(outId, inId)` well before the splice:
 * HEAD_TAIL/FULL analysis -> [PairPlanner] freeze -> containment-aware decode on `djmix-prep` ->
 * SCNet stem separation on dedicated `djmix-stems` -> off-thread `LoopMixSession` + `nativePrepare`.
 */
class PairPreparer(
    private val scope: CoroutineScope,
    private val analysisFor: (String) -> TrackAnalysis,
    private val analysisUpdates: SharedFlow<String>,
    private val analysisRunningFor: (String) -> Boolean = { false },
    private val songMapFor: (String, TrackAnalysis) -> SongMap? = { id, analysis ->
        PhraseMaps.get(id) ?: runCatching { SongMaps.fromAnalysis(id, analysis) }.getOrNull()
    },
    private val sungFor: (String) -> List<LoopMix.Span>? = { null },
    private val canUseStems: () -> Boolean = { AutomixV2Choreo.useStems },
    private val planSelector: TransitionPlanSelector,
    private val decodeRegion: (track: PrepTrack, fromSec: Double, toSec: Double, sampleRate: Int) -> LoopRegion?,
    private val separateStems: (
        trackId: String,
        left: FloatArray,
        right: FloatArray,
        sampleRate: Int,
        regionStartSec: Double,
        shouldAbort: () -> Boolean,
    ) -> StemSet?,
    private val stemLock: Any = Any(),
    private val requestAnalysis: (PrepTrack) -> Unit = {},
    /**
     * Drops the cached analysis for [track] so the next prep re-earns it. Used when the
     * planner cannot place any mix from the stored analysis; returns false when the host
     * cannot re-analyse (fakes/tests) or the pair was already refreshed.
     */
    private val forceReanalysis: (PrepTrack) -> Boolean = { false },
    private val onArtworkPrefetch: (MediaItem) -> Unit = {},
    private val capabilities: () -> Int = { runCatching { ChoreoRendererBridge.capabilities() }.getOrDefault(0) },
    private val positionSecProvider: () -> Double = { 0.0 },
    private val nowMs: () -> Long = {
        runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }
    },
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val telemetryEvent: (String, Map<String, Any?>) -> Unit = { name, fields ->
        AutomixTelemetry.event(name, fields)
    },
    private val analysisWaitTimeoutMs: Long = DEFAULT_ANALYSIS_WAIT_MS,
    private val fullPreferredWaitMs: Long = DEFAULT_FULL_PREFERRED_WAIT_MS,
    private val executor: ExecutorService = newPrepExecutor(),
    private val ownsExecutor: Boolean = true,
    private val store: DjmixAnalysisStore? = null,
    private val stemExecutor: ExecutorService = newStemExecutor(),
    private val inspectorLearningEnabled: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow(),
    private val plannerWeightsProvider: (genreClass: String) -> Map<String, Double> = { emptyMap() },
    private val plannerTasteShapeProvider: () -> List<Double>? = { null },
    private val thermalStatus: () -> Int? = { PowerManager.THERMAL_STATUS_NONE },
    private val batteryPercent: () -> Int? = { 100 },
    /** Measured peak native increment of the fresh stem model this lane would open. */
    private val freshStemPeakBytes: () -> Long = { StemBudgetGate.SCNET_CPU_PEAK_INCREMENT_BYTES },
    /** True only when a certified accelerator will actually run the fresh stem graph. */
    // Default false (guarded); the QA-only override (DevOverrides, impossible in
    // prod flavor/release) flips it so a test build can run fresh SCNet past the
    // memory budget. Production wiring passes no explicit value.
    private val freshStemAcceleratorCertified: () -> Boolean = { DevOverrides.qaScnetGuardOff() },
    private val requestLookaheadAnalysis: (PrepTrack) -> Boolean = { false },
    private val fullStructureWaitMs: Long = 12_000L,
    private val planlessPrepDeadlineMs: Long = MixMachineConfig.DEFAULT.planlessPrepDeadlineMs,
    private val customShadowSessionBuilder: ((PreparedPair, Boolean) -> LoopMixSession?)? = null,
    private val memorySufficientForShadowUpgrade: () -> Boolean = ::defaultShadowMemorySufficient,
    private val cancelAnalysis: (String) -> Unit = {},
    private val setAnalysisPair: (String, String, String?) -> Unit = { _, _, _ -> },
    private val stemsEnabled: () -> Boolean = { true },
    private val cachedStemProvider: (String) -> com.music.bitchord.playback.smart.StemProvider? = { null },
    private val cachedStemCoverage: (String, Int, Double, Double, Boolean) -> Boolean = { _, _, _, _, _ -> false },
    private val requestPairStemPrefetch: (PrepRequest) -> Unit = {},
    /** The selected plan needs no stem work: stop this pair's speculative prefetch. */
    private val stopPairStemPrefetch: (String, String) -> Unit = { _, _ -> },
    private val lookupAnalyzerStems: ((String, LoopRegion, Int, Collection<StemKind>) -> StemSet?)? = null,
    private val mayHaveAnalyzerStems: ((String, String, Int, Collection<StemKind>) -> Boolean)? = null,
    private val pcmAssetVersion: (PrepTrack) -> String? = { it.uri?.toString() ?: it.id },
) {
    private val _state = MutableStateFlow<PreparedPair?>(null)
    val state: StateFlow<PreparedPair?> = _state.asStateFlow()

    private val generation = AtomicLong(0L)
    private val maxMachineGeneration = AtomicLong(0L)
    private val activeIsMachine = AtomicBoolean(false)
    private val standaloneSeq = AtomicLong(1L shl 50)
    private val fullStructureWaitTimedOutGen = AtomicLong(-1L)
    private val analysisWaitLock = Any()
    private var analysisWaitJob: Job? = null
    private var analysisWaitStage: AnalysisWaitStage? = null
    private val pcmRetryLock = Any()
    private var pcmRetryJob: Job? = null
    private val historyLock = Any()
    private val readinessRefusalsLogged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val recentRecipeIds = ArrayDeque<String>()
    private var transitionsSinceLastAbrupt: Int = 999
    private var lastRecordedDoneGen: Long = -1L
    // The craft loop move of the armed plan, until its completion is recorded. Next-pair
    // planning snapshots history while the armed transition is still playing (its DONE
    // recording happens at handover/release), so without this the snapshot misses the
    // bold move in flight and CraftPlanner.spaced cannot pace the following transition.
    private var pendingCraftMove: Pair<Long, String>? = null

    @Volatile private var mixExecutor: MixExecutor? = null
    @Volatile private var inLevelProvider: (String, String) -> Float = { _, _ -> 1f }
    @Volatile private var highQualityProvider: () -> Boolean = { true }

    @Volatile private var collectorJob: Job? = null
    @Volatile private var inspectorCollectorJob: Job? = null
    @Volatile private var floorCollectorJob: Job? = null
    @Volatile private var activeRequest: PrepRequest? = null
    /** Identity only: cancelled work stays cancelled until MixMachine admits a new generation. */
    @Volatile private var refusedRequest: PrepRequest? = null
    private val retainedPortfolio = AtomicReference<List<TransitionPlanV1>>(emptyList())
    private val retainedCursor = AtomicReference(0)
    private val verifiedPortfolio = java.util.concurrent.ConcurrentHashMap<String, PreparedPair>()
    private val verifiedInstantSessions = java.util.concurrent.ConcurrentHashMap<String, PreparedPair>()
    private val portfolioBuildKey = AtomicReference("")
    private val pinnedRecipeId = AtomicReference("")
    /** Tracks already re-analysed because no plan could be placed from the stored analysis. */
    private val reanalyzedTracks = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Only the one current stem-recovery request may retain the original PCM for its final floor. */
    @Volatile private var retainedStemAnchor: PreparedPair? = null
    @Volatile private var activeGeneration: Long = 0L
    @Volatile private var generationStartedElapsedMs: Long = 0L
    @Volatile private var released = false
    private val lookaheadLock = Any()
    private var lookaheadGen: Long = Long.MIN_VALUE
    private var lookaheadTrackId: String? = null
    private var lookaheadAttempts: Int = 0
    private var lookaheadNextAtMs: Long = 0L
    private var lookaheadRetryJob: Job? = null
    @Volatile private var retainedMixOwner: DjmixServices? = null
    private var retainedPlayerEpoch = 0L

    /** The controller binds its process owner before any execution/preparation callbacks start. */
    fun attachRetainedMixOwner(owner: DjmixServices, playerEpoch: Long) {
        check(retainedMixOwner == null || retainedMixOwner === owner)
        retainedPlayerEpoch = playerEpoch
        retainedMixOwner = owner
        _state.value?.let(::retainAcceptedPair)
    }

    private fun retainAcceptedPair(pair: PreparedPair) {
        if (released) return
        val plan = pair.transitionPlanV1 ?: return
        val current = mixExecutor?.currentState() ?: return
        if (current.generation != pair.generation || current.plan?.planId != plan.planId) return
        noteArmedCraftMove(plan)
        retainedMixOwner?.retainPreparedPairAsync(pair, retainedPlayerEpoch)
    }

    /** Log windows only after that exact renderer (including a hero) won publication. */
    private fun recordAcceptedStemWindows(pair: PreparedPair) {
        val plan = pair.preparedSession?.acousticVerifiedPlan ?: return
        val kinds = plan.attachedStems?.takeIf { it.isNotEmpty() } ?: return
        fun window(deck: DeckTarget, id: String, from: Double?, to: Double?, stemMs: Long): String? {
            val attached = kinds.filter { it.deck == deck }.map { it.stem.name }.sorted()
            if (attached.isEmpty() || from == null || to == null) return null
            val origin = if (pair.cachedHeroInputs) "late_cache" else if (stemMs > 0L) "computed" else "cache"
            return "$id@$from-$to kinds=${attached.joinToString(",")} origin=$origin"
        }
        telemetryEvent("mix.stems.consumed", mapOf(
            "generation" to plan.generation, "planId" to plan.planId, "recipeId" to plan.recipeId,
            "technique" to plan.choreography?.technique?.name,
            "out" to window(DeckTarget.OUT, pair.outId, pair.outStemWindowStartSec, pair.outStemWindowEndSec, pair.timings.stemMsOut),
            "in" to window(DeckTarget.IN, pair.inId, pair.inStemWindowStartSec, pair.inStemWindowEndSec, pair.timings.stemMsIn),
        ))
    }

    // Lane 0 session assembly owns LoopMixRenderer.acousticProbeProvider and
    // the three-pass native repair gate before READY_SAFE / READY_HERO.
    private val canonicalResources = CanonicalResourceCache()
    private val sessionManager = PreparedSessionManager(
        object : PreparedSessionHost {
            override val stateFlow: MutableStateFlow<PreparedPair?> get() = _state
            override val scope: CoroutineScope get() = this@PairPreparer.scope
            override val executor: ExecutorService get() = this@PairPreparer.executor
            override val publicationDispatcher: CoroutineDispatcher get() = mainDispatcher
            override fun isReleased(): Boolean = released
            override fun currentGeneration(): Long = generation.get()
            override fun awaitPrepThermalBudget(gen: Long): Boolean = this@PairPreparer.awaitThermalBudget(gen) ||
                (mayRecoverAtSevere(gen) && _state.value?.useNoStemVariant == true)
            override fun nowMs(): Long = this@PairPreparer.nowMs()
            override fun mixExecutor(): MixExecutor? = mixExecutor
            override fun inLevel(outId: String, inId: String): Float = inLevelProvider(outId, inId)
            override fun highQuality(): Boolean = highQualityProvider()
            override fun publishIfCurrent(gen: Long, transform: (PreparedPair) -> PreparedPair) {
                this@PairPreparer.publishIfCurrent(gen, transform)
            }
            override fun onSessionPublished(pair: PreparedPair) {
                if (activeRequest?.machineGeneration == pair.generation) retainedStemAnchor = null
                recordAcceptedStemWindows(pair)
                retainAcceptedPair(pair)
                warmVerifiedPortfolio(pair)
            }
            override fun positionMs(): Long = (positionSecProvider() * 1_000.0).roundToLong().coerceAtLeast(0L)
            override fun telemetryEvent(name: String, fields: Map<String, Any?>) = this@PairPreparer.telemetryEvent(name, fields)
            override fun recoveryCandidates(pair: PreparedPair): List<TransitionPlanV1> = ensurePortfolio(pair)
        },
        resources = canonicalResources,
    )

    private val stemWindowHost = object : StemWindowHost {
        override val scope: CoroutineScope get() = this@PairPreparer.scope
        override val mainDispatcher: CoroutineDispatcher get() = this@PairPreparer.mainDispatcher
        override val stemExecutor: ExecutorService get() = this@PairPreparer.stemExecutor
        override val stemLock: Any get() = this@PairPreparer.stemLock
        override fun isAborted(gen: Long): Boolean = released || generation.get() != gen
        override fun awaitPrepThermalBudget(gen: Long): Boolean = this@PairPreparer.awaitThermalBudget(gen)
        override fun nowMs(): Long = this@PairPreparer.nowMs()
        override fun positionSec(): Double = positionSecProvider()
        override fun songMapFor(trackId: String, analysis: TrackAnalysis): SongMap? =
            this@PairPreparer.songMapFor(trackId, analysis)
        override fun sungFor(trackId: String): List<LoopMix.Span>? = this@PairPreparer.sungFor(trackId)
        override fun canUseStems(): Boolean = this@PairPreparer.canUseStems()
        override fun stemsEnabled(): Boolean = this@PairPreparer.stemsEnabled()
        override fun freshStemDeferReason(plan: TransitionPlanV1?, positionSec: Double): String? =
            this@PairPreparer.freshStemDeferReason(plan, positionSec)
        override fun capabilities(): Int = this@PairPreparer.capabilities()
        override fun recentRecipeIdsSnapshot(planningGeneration: Long): List<String> =
            this@PairPreparer.recentRecipeIdsSnapshot(planningGeneration)
        override fun currentTransitionsSinceLastAbrupt(): Int = this@PairPreparer.currentTransitionsSinceLastAbrupt()
        override fun tasteWeights(
            outTrackId: String,
            outAnalysis: TrackAnalysis,
            inTrackId: String,
            inAnalysis: TrackAnalysis,
        ): Map<String, Double> = this@PairPreparer.plannerWeightsFor(outTrackId, outAnalysis, inTrackId, inAnalysis)
        override fun selectPlan(input: PlanInput): SelectedPlan? = PrepPriority.planning {
            val floorFrom = input.floorFrom ?: activeRequest?.takeIf { it.machineGeneration == input.machineGeneration }?.floorFrom
            fun decided(selected: SelectedPlan): SelectedPlan {
                if (floorFrom == null && selectedWantsNoStemWork(selected)) {
                    stopPairStemPrefetch(input.outTrack.id, input.inTrack.id)
                }
                return selected
            }
            val selected = decided(planSelector.select(input.copy(floorFrom = floorFrom)) ?: return@planning null)
            if (floorFrom != null || selected.transitionPlanV1?.isFloor == true) return@planning selected
            val pin = pinnedRecipeId.getAndSet("")
            if (pin.isBlank()) return@planning selected
            val pinned = retainedPortfolio.get().firstOrNull {
                it.recipeId == pin && it.outTrackId == input.outTrack.id && it.inTrackId == input.inTrack.id &&
                    pin !in input.excludedRecipeIds && input.excludedRecipes.none { recipe -> recipe.code == pin }
            } ?: return@planning selected
            decided(selected.copy(transitionPlanV1 = pinned))
        }
        override fun telemetryEvent(name: String, fields: Map<String, Any?>) = this@PairPreparer.telemetryEvent(name, fields)
        override fun resolveTransitionPlanV1(
            selected: SelectedPlan,
            request: PrepRequest,
            gen: Long,
            outA: TrackAnalysis,
            inA: TrackAnalysis,
            script: ChoreoScript?,
        ): TransitionPlanV1? = this@PairPreparer.resolveTransitionPlanV1(selected, request, gen, outA, inA, script)
        override fun pcmVersion(track: PrepTrack): String? = pcmAssetVersion(track)
        override fun decodeRegion(track: PrepTrack, fromSec: Double, toSec: Double, sampleRate: Int): LoopRegion? =
            PrepPriority.decoding {
                val version = pcmVersion(track)
                val key = version?.let { "${track.id}|$it" }
                key?.let { canonicalResources.pcm(it, sampleRate, fromSec, toSec) }
                    ?: this@PairPreparer.decodeRegion(track, fromSec, toSec, sampleRate)?.also {
                        if (key != null && version == pcmVersion(track) &&
                            (lookupAnalyzerStems == null || it.assetVersion == version)) canonicalResources.putPcm(key, sampleRate, it)
                    }
            }
        override fun separateStems(
            trackId: String,
            left: FloatArray,
            right: FloatArray,
            sampleRate: Int,
            regionStartSec: Double,
            shouldAbort: () -> Boolean,
        ): StemSet? {
            val dry = LoopRegion(left, right, regionStartSec)
            return canonicalResources.stems(trackId, sampleRate, dry, emptyList())
                ?: this@PairPreparer.separateStems(trackId, left, right, sampleRate, regionStartSec, shouldAbort)?.also {
                    canonicalResources.putStems(trackId, it, dry)
                }
        }
        override fun lookupStems(id: String, dry: LoopRegion, rate: Int, kinds: Collection<StemKind>): StemSet? =
            lookupExactStems(id, dry, rate, kinds)
        override fun mayHaveStems(track: PrepTrack, analysis: TrackAnalysis, outgoing: Boolean,
            rate: Int, kinds: Collection<StemKind>): Boolean {
            if (canonicalResources.mayHaveStems(track.id, rate, kinds)) return true
            val production = mayHaveAnalyzerStems
            if (production != null) return pcmVersion(track)?.let { production(track.id, it, rate, kinds) } == true
            val coarseCoverage: (String, Int, Double, Double) -> Boolean = { id, sr, from, to ->
                cachedStemCoverage(id, sr, from, to, kinds.any { it == StemKind.DRUMS || it == StemKind.BASS })
            }
            return StemWindowPlanner.hasCachedCoverage(
                coarseCoverage, track.id, rate, analysis.duration, analysis, outgoing,
            )
        }
        override fun publishIfCurrent(gen: Long, transform: (PreparedPair) -> PreparedPair) {
            this@PairPreparer.publishIfCurrent(gen, transform)
        }
        override fun mixExecutor(): MixExecutor? = mixExecutor
        override fun onArtworkPrefetch(item: MediaItem) = this@PairPreparer.onArtworkPrefetch(item)
        override fun scheduleSafeTierBuild(gen: Long, planId: String) {
            if (!com.music.bitchord.playback.loopmix.LoopMixRenderer.available) return
            if (released || generation.get() != gen) return
            prepareRendererOffThread(planId, gen, useNoStemVariant = true, tier = RendererTier.SAFE_TIER0)
        }

        override fun prepareRendererIfCurrent(gen: Long, useNoStemVariant: Boolean) {
            if (!awaitThermalBudget(gen)) {
                activeRequest?.let {
                    abandonPreparation(gen, it, RefusalReason.THERMAL_THROTTLED, "renderer_thermal_throttled", allowPrepared = true)
                }
                return
            }
            _state.value?.takeIf { it.generation == gen }?.let { frozenPair ->
                sessionManager.prepareRenderer(frozenPair, useNoStemVariant = useNoStemVariant)
            }
        }

        override fun schedulePcmRetry(
            gen: Long,
            request: PrepRequest,
            reason: String,
            nextAttempt: Int,
            delayMs: Long,
        ): Boolean = this@PairPreparer.schedulePcmRetry(gen, request, reason, nextAttempt, delayMs)

        override fun forceReanalysis(track: PrepTrack): Boolean {
            if (released) return false
            // Once per track: a genuinely unplaceable analysis must not trigger a re-analysis
            // loop, and a second attempt would see the same result.
            if (!reanalyzedTracks.add(track.id)) return false
            return forceReanalysis(track)
        }

        override fun applyStemPerception(
            analysis: TrackAnalysis,
            stems: StemSet?,
            region: LoopRegion?,
        ): TrackAnalysis = this@PairPreparer.applyStemPerception(analysis, stems, region)
    }
    private val stemWindowPlanner = StemWindowPlanner(stemWindowHost)

    fun attachExecutionBridge(
        executor: MixExecutor?,
        inLevel: (String, String) -> Float = { _, _ -> 1f },
        highQuality: () -> Boolean = { true },
    ) {
        mixExecutor?.onArmedMixExited = null
        mixExecutor = executor
        executor?.onArmedMixExited = { generation -> clearPendingCraftMove(generation) }
        inLevelProvider = inLevel
        highQualityProvider = highQuality
    }

    fun recordCompletedRecipe(recipeId: String?) {
        val id = recipeId?.trim()?.uppercase().takeUnless { it.isNullOrEmpty() } ?: return
        synchronized(historyLock) {
            if (recentRecipeIds.size >= RECIPE_HISTORY_CAP) recentRecipeIds.removeFirst()
            recentRecipeIds.addLast(id)
            transitionsSinceLastAbrupt = if (id in ABRUPT_RECIPE_IDS) {
                0
            } else {
                (transitionsSinceLastAbrupt + 1).coerceAtMost(999)
            }
        }
    }

    /**
     * Completed-recipe history for planning [planningGeneration]. The armed craft loop move is
     * appended only while still armed (or running) for a pair other than [planningGeneration]:
     * replanning this same pair (remix probe, refined re-plan, engine UPGRADE/retake) must not see
     * its own bold move as the previous transition. Compared by generation equality only, because
     * machine and standalone generations belong to disjoint ID spaces and have no shared ordering.
     */
    internal fun recentRecipeIdsSnapshot(planningGeneration: Long): List<String> = synchronized(historyLock) {
        val done = recentRecipeIds.toList()
        val pending = pendingCraftMove
        if (pending != null && pending.first != planningGeneration) {
            done + pending.second
        } else done
    }

    /** Remembers the armed plan's craft loop move (if any) for history snapshots until it is recorded done. */
    internal fun noteArmedCraftMove(plan: TransitionPlanV1?) {
        val name = craftLoopMoveName(plan)
        synchronized(historyLock) {
            pendingCraftMove = if (name != null && plan != null) plan.generation to name else null
        }
    }

    /**
     * Drops the pending armed move for [generation] (cancelled, invalidated, skipped, or
     * fallen back before it ever played). A stale clear for an older generation is a no-op
     * and never removes a newer pending move.
     */
    internal fun clearPendingCraftMove(generation: Long) {
        synchronized(historyLock) {
            if (pendingCraftMove?.first == generation) pendingCraftMove = null
        }
    }

    /** Engine disarmed its mix without completing or falling back: the armed move never played. */
    internal fun clearEngineArmedCraftMove() {
        synchronized(historyLock) {
            pendingCraftMove = null
        }
    }

    private fun craftLoopMoveName(plan: TransitionPlanV1?): String? = when (plan?.choreography?.craft?.move) {
        com.music.bitchord.djmix.core.contracts.CraftMove.PHRASE_LOOP_CARRY,
        com.music.bitchord.djmix.core.contracts.CraftMove.HOOK_BUILD_DROP ->
            plan.choreography?.craft?.move?.name
        else -> null
    }

    private fun currentTransitionsSinceLastAbrupt(): Int = synchronized(historyLock) { transitionsSinceLastAbrupt }

    // FORK-HOOK(mix-inspector): PairPreparer is the only process-global producer of this feed.
    init {
        collectorJob = scope.launch {
            analysisUpdates.collect { trackId ->
                if (trackId.isBlank() || released) return@collect
                onAnalysisUpdated(trackId)
            }
        }
        inspectorCollectorJob = scope.launch {
            combineInspectorPolicy(_state, inspectorLearningEnabled)
                .collect { (pair, learningEnabled) -> publishInspectorSnapshot(pair, learningEnabled) }
        }
        // The floor reservation follows the pair's own state, so it is released by whichever path
        // ends a preparation (PREPARED, refusal, abandon, release) and no path can forget to.
        // Unconfined: the release must not wait on a dispatcher the stems are waiting behind.
        floorCollectorJob = scope.launch(Dispatchers.Unconfined) {
            _state.collect { pair ->
                if (!released && pair != null && pair.state in FLOOR_PENDING_STATES) {
                    // Monotonic: this collector can process a stale pending value after a newer
                    // trigger reserved; going backwards would resurrect the stale generation and
                    // the newer generation's guarded release would then leak the floor.
                    PrepPriority.reserveFloorIfNotStale(this@PairPreparer, pair.generation)
                } else if (pair != null) {
                    // Backstop for the synchronous release at publication. Generation-guarded so a
                    // lagging collector processing a stale terminal value cannot drop a newer
                    // generation's reservation (trigger reserves before it publishes).
                    PrepPriority.releaseFloor(this@PairPreparer, pair.generation)
                } else {
                    PrepPriority.releaseFloor(this@PairPreparer)
                }
            }
        }
    }

    /** True while this preparer's current pair has not reached PREPARED (the floor is still being secured). */
    internal fun floorReserved(): Boolean = PrepPriority.floorReservedBy(this)

    /** Trigger preparation when next track is known (track start, queue edit, skip, seek past window, remix). */
    fun trigger(incomingRequest: PrepRequest, force: Boolean = false) {
        if (released) return
        // An unfrozen UI request must not replace a resolved value within the same generation.
        val active = activeRequest
        val request = if (incomingRequest.energyMode == MixEnergyMode.AUTO &&
            active?.energyMode == MixEnergyMode.AUTO && active.autoEnergyDecision != null &&
            active.outTrack.id == incomingRequest.outTrack.id && active.inTrack.id == incomingRequest.inTrack.id &&
            active.occurrenceToken == incomingRequest.occurrenceToken &&
            active.machineGeneration == incomingRequest.machineGeneration
        ) incomingRequest.copy(mixEnergy = active.mixEnergy, djLevel = active.djLevel, autoEnergyDecision = active.autoEnergyDecision)
        else incomingRequest
        val outId = request.outTrack.id
        val inId = request.inTrack.id
        if (outId.isBlank() || inId.isBlank()) return
        val current = _state.value
        val requestedGen = request.machineGeneration
        // An energy/settings refresh never replaces a renderer that is already committed.
        if (current?.state in COMMITTED_EXECUTION_STATES && current?.outId == outId && current.inId == inId &&
            activeRequest?.occurrenceToken == request.occurrenceToken &&
            (current.energyMode != request.energyMode || current.mixEnergy != request.mixEnergy || current.djLevel != request.djLevel)
        ) return
        val admitted = maxMachineGeneration.get()
        if (requestedGen != null && requestedGen < admitted) {
            mixExecutor?.dispatch(
                MixEvent.PrepAbandoned(
                    generation = requestedGen,
                    reason = RefusalReason.QUEUE_CHANGED,
                    detail = "stale_machine_generation:requested=$requestedGen admitted=$admitted",
                ),
            )
            return
        }
        if (requestedGen == null && activeIsMachine.get() &&
            current?.state !in setOf(null, PrepState.IDLE, PrepState.DONE)
        ) return
        if (outId == inId && !request.sameMediaDistinctOccurrence) {
            // A same-occurrence pair is not a mixable pair. Leaving the previous
            // PreparedPair in place keeps the UI stuck at its stale progress
            // ("Preparing mix · 25%") forever, because nothing will ever
            // advance it. Release the pair so the machine can fall back.
            val cur = _state.value
            if (cur != null) {
                cancelAnalysisWait(cur.generation)
                publishIfCurrent(cur.generation) { it.copy(state = PrepState.IDLE) }
                if (generation.get() == cur.generation) activeIsMachine.set(false)
            }
            // If the machine admitted a generation for this exact pair, terminate it truthfully;
            // the generation guard keeps this inert for anything else.
            request.machineGeneration?.let { gen ->
                mixExecutor?.dispatch(
                    MixEvent.PrepAbandoned(
                        generation = gen,
                        reason = RefusalReason.QUEUE_CHANGED,
                        detail = "same_track_pair",
                    ),
                )
            }
            return
        }

        // Deduplicate only within the same owner's generation; a new machine generation must
        // replace a standalone snapshot even when the track IDs and analyses are identical.
        if (!force && activeRequest?.machineGeneration == requestedGen &&
            shouldDeduplicate(current, activeRequest, request)
        ) return

        if (requestedGen != null) {
            maxMachineGeneration.set(requestedGen)
            generation.set(requestedGen)
            activeIsMachine.set(true)
        } else {
            generation.set(standaloneSeq.incrementAndGet())
            activeIsMachine.set(false)
        }

        val gen = generation.get()
        stemWindowPlanner.cancel()
        sessionManager.cancelObsoleteBuilds()
        val startedElapsedMs = nowMs()
        generationStartedElapsedMs = startedElapsedMs
        cancelAnalysisWait(gen)
        activeRequest = request
        refusedRequest = null
        activeGeneration = gen
        setAnalysisPair(outId, inId, request.occurrenceToken)
        // Reserved before anything can start stem work for this pair: the prefetch below may find the
        // analysis already cached and ask for admission within milliseconds, ahead of the pipeline's
        // own first step.
        PrepPriority.reserveFloor(this, gen)
        if (request.floorFrom == null && request.stemRecoveryFrom == null) requestPairStemPrefetch(request)

        val initialTimings = PairTimings(
            outId = outId,
            inId = inId,
            prepStartMs = startedElapsedMs,
            level = request.djLevel.name,
        )
        val previous = _state.value
        val recovery = request.stemRecoveryFrom
        if (recovery == null) retainedStemAnchor = null
        else if (previous?.transitionPlanV1?.planId == recovery.planId && previous.generation == recovery.generation) {
            retainedStemAnchor = previous.copy(preparedSession = null, safeSession = null, outStems = null, inStems = null)
        }
        val preparationInputs = if (request.floorFrom != null && recovery != null) retainedStemAnchor ?: previous else previous
        clearVerifiedPortfolio()
        sessionManager.retirePreparedPair(previous)
        val retained = if (request.energyMode == MixEnergyMode.AUTO && request.autoEnergyDecision == null) emptyList()
            else retainedPortfolio.get().filter { it.outTrackId == outId && it.inTrackId == inId && it.mixEnergy == request.mixEnergy }
        val pinned = retained.firstOrNull { it.recipeId == pinnedRecipeId.get() }
        _state.value = PreparedPair(
            outId = outId,
            inId = inId,
            outTitle = request.outTrack.title,
            outArtist = request.outTrack.artist,
            inTitle = request.inTrack.title,
            inArtist = request.inTrack.artist,
            djLevel = request.djLevel,
            mixEnergy = request.mixEnergy,
            energyMode = request.energyMode,
            autoEnergyDecision = request.autoEnergyDecision,
            state = PrepState.ANALYZING,
            sampleRate = request.sampleRate,
            albumOrder = request.albumOrder,
            timings = initialTimings,
            generation = gen,
            useNoStemVariant = request.preferNoStemVariant,
            transitionPlanV1 = pinned,
            portfolioCandidates = retained,
            portfolioCursor = retainedCursor.get().let { cursor ->
                if (retained.isEmpty()) 0 else cursor.coerceIn(0, retained.lastIndex)
            },
        )

        runCatching {
            executor.execute {
                executePipeline(gen, request, initialTimings, reuseFrom = preparationInputs)
            }
        }.onFailure {
            abandonPreparation(gen, request, RefusalReason.WAITING_ON_ANALYSIS, "prep_executor_unavailable", FailureKind.ANALYSIS_ERROR)
        }
    }

    fun onTrackStart(request: PrepRequest) = trigger(request, force = false)

    /** Song A has passed 20% and the next track is stable: start stem prep if it is not already running. */
    fun onEarlyStemProgress(positionSec: Double, durationSec: Double) {
        if (durationSec < 1.0 || positionSec / durationSec < EARLY_STEM_PROGRESS) return
        if (AudioCriticalWindow.isActive()) return
        val request = activeRequest ?: return
        // A terminal machine generation can only be re-admitted by MixMachine.
        // Early-progress ticks must not restart it under the old ownership token.
        if (request.machineGeneration != null) return
        if (request.inTrack.id.isBlank()) return
        val current = _state.value
        val alreadyRunning = current != null &&
            current.outId == request.outTrack.id &&
            current.inId == request.inTrack.id &&
            current.state != PrepState.IDLE &&
            current.state != PrepState.DONE
        if (alreadyRunning) return
        trigger(request.copy(positionSec = positionSec), force = false)
    }

    /**
     * Vocal stem (Stage A or Stage B) replaces Syvenu with stem VMR and a 40 ms
     * breath map. A 4-stem set also re-locks beats onto drums+bass.
     */
    /** Stage A/B callback: refresh the live pair's vocal envelope before the other stage returns. */
    fun noteSeparatedStem(
        trackId: String,
        stems: StemSet,
        mixLeft: FloatArray,
        mixRight: FloatArray,
        sampleRate: Int,
        regionStartSec: Double,
    ) {
        if (sampleRate <= 0) return
        val current = _state.value ?: return
        if (current.outId != trackId && current.inId != trackId) return
        val region = LoopRegion(mixLeft, mixRight, regionStartSec)
        publishIfCurrent(current.generation) { pair ->
            when (trackId) {
                pair.outId -> pair.copy(
                    outAnalysis = pair.outAnalysis?.let { applyStemPerception(it, stems, region) } ?: pair.outAnalysis,
                )
                pair.inId -> pair.copy(
                    inAnalysis = pair.inAnalysis?.let { applyStemPerception(it, stems, region) } ?: pair.inAnalysis,
                )
                else -> pair
            }
        }
    }

    fun applyStemPerception(analysis: TrackAnalysis, stems: StemSet?, mix: LoopRegion?): TrackAnalysis {
        if (stems == null || mix == null || stems.frames <= 0 || stems.sampleRate <= 0) return analysis
        val vocal = stemMono(stems, StemKind.VOCALS) ?: return analysis
        val mixMono = mixMono(mix)
        val vmr = VocalPhraseTracker.computeStemVmrEnvelope(vocal, mixMono, stems.sampleRate)
        val offsetMs = (stems.regionStartSec * 1000.0).roundToLong()
        val breaths = VocalPhraseTracker.detectBreathPockets(vocal, stems.sampleRate).map { pocket ->
            TimeRangeMs(pocket.startMs + offsetMs, pocket.endMs + offsetMs)
        }
        var updated = analysis.copy(
            breathPocketsMs = breaths,
            // A bounded long song has no whole-song curve to overlay; zeros around the stem would read as measured silence.
            vocalPresence50fps = if (analysis.provenance?.boundedHeadTail == true) analysis.vocalPresence50fps else mergeStemVocalPresence(
                analysis.vocalPresence50fps,
                vmr.activation,
                stems.regionStartSec,
                stems.regionStartSec + minOf(stems.frames, vocal.size, mixMono.size).toDouble() / stems.sampleRate,
                analysis.duration,
            ),
        )
        val drums = stemMono(stems, StemKind.DRUMS)
        val bass = stemMono(stems, StemKind.BASS)
        if (stems.stemCount >= 4 && drums != null && bass != null && analysis.wholeTrackBeats.size >= 4) {
            val start = stems.regionStartSec
            val end = start + stems.frames.toDouble() / stems.sampleRate.coerceAtLeast(1)
            val windowBeats = analysis.wholeTrackBeats.filter { it in start..end }.map { it - start }
            if (windowBeats.size >= 4) {
                val fit = BeatGridSnap.refineBeatsOnDrumsBass(
                    beatsSec = windowBeats,
                    downbeatsSec = analysis.downbeats.filter { it in start..end }.map { it - start },
                    drumsMono = drums,
                    bassMono = bass,
                    sampleRate = stems.sampleRate,
                    beatsPerBar = analysis.beatsPerBar,
                )
                val snapped = fit.beatsMs.map { start + it / 1000.0 }
                // Refinement preserves beat identity/count, including both window edges.
                val firstGlobalBeat = analysis.wholeTrackBeats.indexOfFirst { it in start..end }
                val merged = analysis.wholeTrackBeats.mapIndexed { index, original ->
                    snapped.getOrNull(index - firstGlobalBeat) ?: original
                }
                val meter = analysis.beatsPerBar.coerceIn(2, 12)
                val phase = BeatGridSnap.globalDownbeatPhase(fit.downbeatPhase, firstGlobalBeat, meter)
                updated = updated.copy(
                    wholeTrackBeats = merged,
                    downbeats = if (fit.downbeatsMs.isEmpty()) analysis.downbeats else
                        merged.filterIndexed { index, _ -> index % meter == phase },
                )
            }
        }
        return updated
    }

    private fun stemMono(stems: StemSet, kind: StemKind): FloatArray? {
        val left = stems.left[kind] ?: return null
        val right = stems.right[kind]
        return FloatArray(left.size) { index ->
            if (right == null || index !in right.indices) left[index] else 0.5f * (left[index] + right[index])
        }
    }

    private fun mixMono(region: LoopRegion): FloatArray {
        val n = minOf(region.left.size, region.right.size)
        return FloatArray(n) { index -> 0.5f * (region.left[index] + region.right[index]) }
    }

    private fun mergeWindowBeats(
        original: List<Double>,
        startSec: Double,
        endSec: Double,
        snappedAbs: List<Double>,
    ): List<Double> {
        if (snappedAbs.isEmpty()) return original
        val kept = original.filter { it < startSec - 0.02 || it > endSec + 0.02 }
        return (kept + snappedAbs).distinct().sorted()
    }

    fun onQueueChange(request: PrepRequest) = trigger(request, force = false)

    fun onSeek(request: PrepRequest) {
        val current = _state.value
        val soughtPastWindow = current != null &&
            current.outId == request.outTrack.id &&
            current.inId == request.inTrack.id &&
            current.plannedWindowStartSec > 0.0 &&
            request.positionSec > current.plannedWindowStartSec + 0.5 &&
            current.state !in ACTIVE_EXECUTION_STATES
        trigger(request, force = soughtPastWindow)
    }

    /** Returns false without invalidating the existing preparation if no other allowed recipe fits. */
    fun onRemixRequested(request: PrepRequest, exclude: RecipeId? = null): Boolean {
        val current = _state.value ?: return false
        if (released || current.state in ACTIVE_EXECUTION_STATES || current.outId != request.outTrack.id ||
            current.inId != request.inTrack.id || current.mixEnergy != request.mixEnergy) return false
        val currentCode = current.transitionPlanV1?.recipeId ?: current.script?.recipeId
        val excluded = exclude ?: RecipeId.fromCode(currentCode)
        val excludedCodes = (request.excludedRecipeIds + request.excludedRecipes.map { it.code } + listOfNotNull(currentCode, excluded?.code)).toSet()
        val outA = current.outAnalysis ?: analysisFor(request.outTrack.id)
        val inA = current.inAnalysis ?: analysisFor(request.inTrack.id)
        if (outA.isUsable && inA.isUsable) {
            val outV3 = toV3ForPlanner(request.outTrack.id, outA, PhraseMaps.get(request.outTrack.id), current.outSongMap, request.outTrack.durationSec)
            val inV3 = toV3ForPlanner(request.inTrack.id, inA, PhraseMaps.get(request.inTrack.id), current.inSongMap, request.inTrack.durationSec)
            val probe = PairPlanner.plan(
                PlannerRequest(
                    generation = current.generation,
                    outTrack = outV3,
                    inTrack = inV3,
                    outTitle = request.outTrack.title,
                    inTitle = request.inTrack.title,
                    djLevel = toCoreDjLevel(request.djLevel),
                    mixEnergy = request.mixEnergy,
                    positionMs = (positionSecProvider().coerceAtLeast(request.positionSec) * 1000.0).roundToLong().coerceAtLeast(0L),
                    minExitMs = request.minExitMs,
                    recentRecipeIds = recentRecipeIdsSnapshot(current.generation),
                    transitionsSinceLastAbrupt = currentTransitionsSinceLastAbrupt(),
                    excludedRecipeIds = excludedCodes,
                    preferNoStemVariant = !liveStemsExpected(request),
                    stemsExpected = liveStemsExpected(request),
                    stemReadiness = stemReadinessFor(request, current),
                    tasteWeights = plannerWeightsFor(request.outTrack.id, outA, request.inTrack.id, inA),
                    tasteShape = plannerTasteShape(),
                    lyricsOut = request.lyricsOut.toCoreLyricSpans(),
                    lyricsIn = request.lyricsIn.toCoreLyricSpans(),
                    upcomingTracks = request.upcomingTracks,
                ),
            )
            when (probe) {
                is MixVerdict.Planned, is MixVerdict.Floor -> Unit
                is MixVerdict.AbstainGapless -> return false
                is MixVerdict.ThermalDeferred -> return false
            }
        } else if (excluded == null) {
            return false
        }
        val nextExcluded = if (excluded != null) request.excludedRecipes + excluded else request.excludedRecipes
        trigger(request.copy(excludedRecipes = nextExcluded, excludedRecipeIds = excludedCodes), force = true)
        return true
    }

    /**
     * Cycles the cached Top-3 portfolio. A short lead or an armed session is refused
     * without re-rolling. An empty portfolio leaves the older remix path available.
     */
    fun tryAnotherMove(positionMs: Long, executionBlocked: Boolean): TryAnotherMoveDecision {
        val current = _state.value ?: return TryAnotherMoveDecision.Unavailable
        if (released || current.outId.isBlank() || current.inId.isBlank()) return TryAnotherMoveDecision.Unavailable
        val plan = current.transitionPlanV1
        val remaining = (plan?.frozenExitMs ?: Long.MAX_VALUE) - positionMs
        val candidates = distinctPortfolio(null, current.portfolioCandidates.ifEmpty { retainedPortfolio.get() }.filter {
            it.generation == current.generation && it.outTrackId == current.outId && it.inTrackId == current.inId &&
                it.mixEnergy == (plan?.mixEnergy ?: current.mixEnergy)
        })
        if (candidates.size < 2 && current.preparedSession != null && !executionBlocked && remaining >= TRY_ANOTHER_MOVE_MIN_LEAD_MS)
            return TryAnotherMoveDecision.Refused("Another verified move is still preparing.")
        val decision = decideTryAnotherMove(
            candidates = candidates.map {
                PortfolioCandidateRef(it.planId, it.recipeId, it.choreography?.technique?.name.orEmpty())
            },
            currentPlanId = plan?.planId,
            currentRecipeId = plan?.recipeId,
            currentTechnique = plan?.choreography?.technique?.name,
            remainingLeadMs = if (plan == null) Long.MAX_VALUE else remaining,
            executionBlocked = executionBlocked || current.state in ACTIVE_EXECUTION_STATES,
        )
        val cycled = decision as? TryAnotherMoveDecision.Cycled ?: return decision
        val next = candidates.firstOrNull { it.planId == cycled.planId } ?: return TryAnotherMoveDecision.Unavailable
        val cached = verifiedPortfolio[next.planId]
        if (cached != null) {
            if (!promotePortfolioCandidate(current, cached, cycled.index))
                return TryAnotherMoveDecision.Refused("This transition is already starting.")
        } else {
            DjmixHeavyJobLock.submitRender {
                val built = buildPortfolioCandidate(current, next) ?: return@submitRender
                if (!promotePortfolioCandidate(current, built, cycled.index))
                    sessionManager.closeSessionAsync(built.preparedSession)
            }
        }
        return decision
    }

    internal fun promotePortfolioCandidate(current: PreparedPair, candidate: PreparedPair, cursor: Int, mixNow: Boolean = false): Boolean {
        val next = candidate.transitionPlanV1 ?: return false
        if (released || generation.get() != current.generation || _state.value?.state in ACTIVE_EXECUTION_STATES) return false
        val promoted = candidate.copy(portfolioCandidates = retainedPortfolio.get(), portfolioCursor = cursor)
        val execution = mixExecutor
        val event = MixEvent.PlanUpgradeReady(current.transitionPlanV1?.planId.orEmpty(), next,
            current.generation, candidate.preparedSessionNoStem, userRequested = true, mixNow = mixNow,
            variantRevision = promoted.variantRevision)
        val accepted = if (execution == null) {
            val live = _state.value ?: return false
            // Validate before the pre-release: a stale `current` must not drop the live floor.
            val liveIsCurrent = live.generation == current.generation &&
                live.transitionPlanV1?.planId == current.transitionPlanV1?.planId
            if (liveIsCurrent && promoted.state !in FLOOR_PENDING_STATES) releaseFloorBeforePublish(promoted)
            liveIsCurrent && _state.compareAndSet(live, promoted)
        } else execution.publishPlanIfAccepted(event) {
            publishIfCurrent(current.generation) { promoted }
        }
        if (!accepted) {
            if (promoted.state !in FLOOR_PENDING_STATES) restoreFloorAfterFailedPublish(current.generation)
            return false
        }
        if (promoted.state !in FLOOR_PENDING_STATES) PrepPriority.releaseFloor(this, promoted.generation)
        // Replacing an already-warmed alternate must retire its displaced renderer too.
        cacheVerifiedPair(promoted)
        if (current.preparedSession != null) cacheVerifiedPair(current)
        retainedCursor.set(cursor)
        retainAcceptedPair(promoted)
        return true
    }

    /** Borrowed from this cache: a refused dev override must not close or claim its session. */
    internal fun verifiedPortfolioCandidate(base: PreparedPair, plan: TransitionPlanV1): PreparedPair? =
        verifiedPortfolio[plan.planId]?.takeIf { cached ->
            cached.generation == base.generation && cached.outId == base.outId && cached.inId == base.inId &&
                cached.mixEnergy == base.mixEnergy && cached.sampleRate == base.sampleRate &&
                cached.preparedSession?.isStillPrepared == true
        }

    internal fun buildPortfolioCandidate(base: PreparedPair, candidate: TransitionPlanV1): PreparedPair? {
        if (released || generation.get() != base.generation || _state.value?.state in ACTIVE_EXECUTION_STATES) return null
        val noStem = base.preparedSessionNoStem || base.useNoStemVariant
        val materialized = sessionManager.materializeCandidate(
            base.copy(transitionPlanV1 = candidate, preparedSession = null, safeSession = null), candidate, noStem, recompile = true,
        ) ?: return null
        val executable = if (candidate.recipeParams["clubEngine"] == 1.0 && candidate.requiredStems.isNotEmpty()) {
            if (noStem) return null
            StemWindowPlanner.attachFrozenCache(materialized, ::lookupExactStems) ?: return null
        } else materialized
        val session = sessionManager.buildShadowSession(executable, noStem) ?: return null
        val report = session.acousticVerifiedPlan?.acousticVerification
        // vc110: a portfolio alternative is admitted on the same rule as the winner —
        // measured safety only, never a soft gate or missing evidence.
        NativeSessionAdmission.refusal(report)?.let {
            sessionManager.closeSessionAsync(session)
            return null
        }
        return executable.withPreparedSession(session, noStem).copy(state = PrepState.PREPARED,
            rendererTier = if (noStem) RendererTier.SAFE_TIER0 else RendererTier.HERO_TIER1)
    }

    private fun warmVerifiedPortfolio(pair: PreparedPair) {
        val plan = pair.transitionPlanV1 ?: return
        if (pair.preparedSession == null || plan.acousticVerification?.source !=
            com.music.bitchord.djmix.core.contracts.AcousticProbeSource.NATIVE_PCM || pair.state != PrepState.PREPARED || pair.rendererTier == null) return
        val key = "${pair.generation}:${pair.rendererTier}"
        if (portfolioBuildKey.getAndSet(key) == key) return
        DjmixHeavyJobLock.submitRender {
            val ranked = ensurePortfolio(pair)
            val verified = mutableListOf(plan)
            cacheVerifiedPair(pair)
            warmInstantSession(pair)
            for (candidate in ranked) {
                if (candidate.planId == plan.planId) continue
                val built = buildPortfolioCandidate(pair, candidate) ?: continue
                if (released || generation.get() != pair.generation || _state.value?.state in ACTIVE_EXECUTION_STATES) {
                    sessionManager.closeSessionAsync(built.preparedSession)
                    break
                }
                val builtPlan = built.transitionPlanV1!!
                if (verified.any { it.choreography?.technique == builtPlan.choreography?.technique }) {
                    sessionManager.closeSessionAsync(built.preparedSession)
                    continue
                }
                cacheVerifiedPair(built)
                verified += builtPlan
                warmInstantSession(built)
            }
            if (generation.get() == pair.generation && !released) {
                retainedPortfolio.set(verified)
                publishIfCurrent(pair.generation) { it.copy(portfolioCandidates = verified) }
            }
        }
    }

    private fun clearVerifiedPortfolio() {
        val old = verifiedPortfolio.values.toList() + verifiedInstantSessions.values.toList()
        verifiedPortfolio.clear()
        verifiedInstantSessions.clear()
        portfolioBuildKey.set("")
        old.forEach { sessionManager.closeSessionAsync(it.preparedSession) }
    }

    private fun cacheVerifiedPair(pair: PreparedPair) {
        val plan = pair.transitionPlanV1 ?: return
        verifiedPortfolio.put(plan.planId, pair)?.let { old ->
            if (old.preparedSession !== pair.preparedSession && old.preparedSession !== _state.value?.preparedSession)
                sessionManager.closeSessionAsync(old.preparedSession)
        }
    }

    private fun warmInstantSession(pair: PreparedPair) {
        val plan = pair.transitionPlanV1 ?: return
        val compressed = com.music.bitchord.playback.smart.compressedFourBarPlan(plan)
        if (compressed === plan) return
        val built = buildPortfolioCandidate(pair, compressed) ?: return
        if (released || generation.get() != pair.generation || _state.value?.state in ACTIVE_EXECUTION_STATES) {
            sessionManager.closeSessionAsync(built.preparedSession)
            return
        }
        verifiedInstantSessions.put(plan.planId, built)?.let { old ->
            if (old.preparedSession !== _state.value?.preparedSession) sessionManager.closeSessionAsync(old.preparedSession)
        }
    }

    /** Only swaps a precompiled, native-verified renderer; never renders or decodes on the UI thread. */
    fun mixNow(positionMs: Long): Boolean {
        val current = _state.value ?: return false
        val plan = current.transitionPlanV1 ?: return false
        if (current.preparedSession == null || current.state in ACTIVE_EXECUTION_STATES ||
            plan.frozenExitMs <= positionMs) return false
        if (plan.overlapDurationMs <= 4 * plan.barDurationMs) return true
        val compressed = verifiedInstantSessions[plan.planId] ?: return false
        return promotePortfolioCandidate(current, compressed, current.portfolioCursor, mixNow = true)
    }

    internal fun ensurePortfolio(pair: PreparedPair): List<TransitionPlanV1> {
        val cached = distinctPortfolio(null, (pair.portfolioCandidates + retainedPortfolio.get()).filter {
            it.outTrackId == pair.outId && it.inTrackId == pair.inId && it.generation == pair.generation &&
                it.mixEnergy == (pair.transitionPlanV1?.mixEnergy ?: pair.mixEnergy)
        })
        if (cached.size >= 3) return cached
        val outA = pair.outAnalysis
        val inA = pair.inAnalysis
        val request = activeRequest
        if (outA == null || inA == null || !outA.isUsable || !inA.isUsable || request == null) {
            return distinctPortfolio(pair.transitionPlanV1, emptyList())
        }
        val ranked = runCatching {
            val outV3 = pair.frozenOutAnalysisV3 ?: toV3ForPlanner(
                request.outTrack.id, outA, PhraseMaps.get(request.outTrack.id), pair.outSongMap, request.outTrack.durationSec,
            )
            val inV3 = pair.frozenInAnalysisV3 ?: toV3ForPlanner(
                request.inTrack.id, inA, PhraseMaps.get(request.inTrack.id), pair.inSongMap, request.inTrack.durationSec,
            )
            val portfolio: TransitionPortfolio = PairPlanner.planPortfolio(
                PlannerRequest(
                    generation = pair.generation,
                    outTrack = outV3,
                    inTrack = inV3,
                    outTitle = request.outTrack.title,
                    inTitle = request.inTrack.title,
                    djLevel = toCoreDjLevel(request.djLevel),
                    mixEnergy = request.mixEnergy,
                    positionMs = (positionSecProvider().coerceAtLeast(request.positionSec) * 1000.0).roundToLong().coerceAtLeast(0L),
                    minExitMs = request.minExitMs,
                    recentRecipeIds = recentRecipeIdsSnapshot(pair.generation),
                    transitionsSinceLastAbrupt = currentTransitionsSinceLastAbrupt(),
                    excludedRecipeIds = request.excludedRecipeIds + request.excludedRecipes.map { it.code },
                    preferNoStemVariant = !liveStemsExpected(request),
                    stemsExpected = liveStemsExpected(request),
                    stemReadiness = stemReadinessFor(request, pair),
                    tasteWeights = plannerWeightsFor(request.outTrack.id, outA, request.inTrack.id, inA),
                    tasteShape = plannerTasteShape(),
                    lyricsOut = request.lyricsOut.toCoreLyricSpans(),
                    lyricsIn = request.lyricsIn.toCoreLyricSpans(),
                    upcomingTracks = request.upcomingTracks,
                ),
            )
            portfolio.candidates
        }.getOrDefault(emptyList())
        return distinctPortfolio(pair.transitionPlanV1, ranked)
    }

    /**
     * Handles analysis updates reactively on `djmix-prep` without calling `trigger(force = true)`
     * and cancels obsolete decode/SCNet/build work when it re-freezes execution inputs.
     * only if refined exit/entry shifts by `>= 1 bar` or breaks recipe requirements.
     */
    fun onAnalysisUpdated(trackId: String) {
        if (released) return
        val req = activeRequest ?: refusedRequest ?: return
        if (trackId != req.outTrack.id && trackId != req.inTrack.id) {
            // The lookahead track's own pass ended/aborted/landed: check whether it still needs
            // another bounded attempt once the foreground pair is idle.
            if (req.lookaheadTrack != null && trackId == req.lookaheadTrack.id) {
                val state = _state.value ?: return
                val lookaheadGen = state.generation
                runCatching {
                    executor.execute {
                        if (released || generation.get() != lookaheadGen) return@execute
                        requestLookaheadIfReady(lookaheadGen, req)
                    }
                }
            }
            return
        }
        val current = _state.value ?: return
        if (current.state in ACTIVE_EXECUTION_STATES && req.lookaheadTrack == null) return
        val targetGen = current.generation
        runCatching {
            executor.execute {
                refineSafely(targetGen, req)
            }
        }.onFailure {
            abandonPreparation(targetGen, req, RefusalReason.WAITING_ON_ANALYSIS, "prep_executor_unavailable", FailureKind.ANALYSIS_ERROR)
        }
    }

    /** A queue cache arrival can enrich the exact frozen READY plan, without selecting or decoding it again. */
    fun onStemCacheUpdated(trackId: String) {
        if (released || !stemsEnabled()) return
        val request = activeRequest ?: return
        if (trackId != request.outTrack.id && trackId != request.inTrack.id) return
        runCatching {
            executor.execute {
                val current = _state.value ?: return@execute
                if (released || current.generation != generation.get() || activeRequest !== request ||
                    current.state in ACTIVE_EXECUTION_STATES || request.preferNoStemVariant ||
                    !AutomixV2Choreo.useStems || !ChoreoCaps.has(capabilities(), ChoreoCaps.STEMS)
                ) return@execute
                val execution = mixExecutor ?: return@execute
                val ready = execution.currentState() as? MixState.Ready ?: return@execute
                if (ready.generation != current.generation || ready.plan != current.transitionPlanV1 ||
                    ready.variantRevision != current.variantRevision
                ) return@execute
                val live = request.copy(positionSec = positionSecProvider().coerceAtLeast(request.positionSec))
                runCatching {
                    if (ready.plan.requiredStems.isNotEmpty()) {
                        if (!ready.usingNoStemVariant || current.preparedSession == null || !current.preparedSessionNoStem ||
                            !memorySufficientForShadowUpgrade()) return@runCatching
                        val reason = stageLateStems(execution, ready, current, request)
                        telemetryEvent("mix.upgrade.result", mapOf(
                            "generation" to ready.generation, "fromPlanId" to ready.plan.planId,
                            "toPlanId" to ready.plan.planId, "accepted" to (reason == "hero_stems_staged"),
                            "reason" to reason,
                        ))
                    } else if (current.outStems == null && current.inStems == null && liveStemsExpected(request) &&
                        live.positionSec * 1000 < MixMachine.fullUpgradeDeadlineMs(ready.plan, ready.plan)) {
                        // A truly dry recipe has no hero tier. Keep the existing different-plan upgrade.
                        reprepareReadyPair(execution, ready, current, live,
                            analysisFor(request.outTrack.id), analysisFor(request.inTrack.id))
                    }
                }.onFailure { Log.w("BitChordMix", "Cached stem upgrade unavailable; retaining prepared pair", it) }
            }
        }
    }

    private fun refineSafely(gen: Long, request: PrepRequest) {
        runCatching {
            requestLookaheadIfReady(gen, request)
            if (_state.value?.state !in ACTIVE_EXECUTION_STATES) refineOnAnalysisUpdate(gen, request)
        }.onFailure {
            abandonPreparation(gen, request, RefusalReason.WAITING_ON_ANALYSIS, "prep_refinement_threw", FailureKind.ANALYSIS_ERROR)
        }
    }

    fun snapshotFor(outId: String, inId: String, djLevel: DjLevel? = null, mixEnergy: Int? = null): PreparedPair? =
        _state.value?.takeIf {
            it.generation == generation.get() && it.outId == outId && it.inId == inId &&
                (it.state in COMMITTED_EXECUTION_STATES ||
                    ((djLevel == null || it.djLevel == djLevel) && (mixEnergy == null || it.mixEnergy == mixEnergy)))
        }

    /**
     * Exact execution lookup replacing `snapshotForBuild` and structural `plan ==` comparisons.
     * Validates pair identity, exact frozen generation, active DJ level, script/prep readiness,
     * and PCM coverage.
     */
    fun frozen(
        outId: String,
        inId: String,
        generation: Long,
        djLevel: DjLevel? = null,
        mixEnergy: Int? = null,
    ): PreparedPair? {
        val expectedLevel = djLevel ?: activeRequest?.djLevel
        return snapshotFor(outId, inId, expectedLevel, mixEnergy ?: activeRequest?.mixEnergy)?.takeIf { pair ->
            pair.generation == generation &&
                pair.state in setOf(PrepState.PREPARED, PrepState.BUILDING, PrepState.ARMED, PrepState.RUNNING) &&
                pair.plan != null &&
                pair.v2Prep != null &&
                ChoreoSessionGlue.isSamePlan(pair.v2Prep.plan, pair.plan) &&
                pair.script != null &&
                LoopMixSession.preparedCoverageRefusal(
                    pair.plan, pair.sampleRate, pair.outRegion, pair.inRegion,
                    pair.outAnalysis, pair.inAnalysis, pair.straightRateMode, pair.djLevel,
                ) == null
        }
    }

    fun isCurrentGeneration(outId: String, inId: String, expected: Long): Boolean =
        snapshotFor(outId, inId)?.generation == expected

    fun markBuilding(outId: String, inId: String) {
        updateIfPair(outId, inId) { cur ->
            val nextState = if (cur.state.ordinal < PrepState.BUILDING.ordinal || cur.state == PrepState.BUILDING) {
                PrepState.BUILDING
            } else cur.state
            cur.copy(state = nextState)
        }
    }

    fun markArmed(outId: String, inId: String, armLeadMs: Long = 0L) {
        updateIfPair(outId, inId) { cur ->
            val lead = if (armLeadMs > 0L) armLeadMs else cur.timings.armLeadMs
            cur.copy(
                state = PrepState.ARMED,
                timings = cur.timings.copy(armLeadMs = lead),
            )
        }
    }

    fun markRunning(outId: String, inId: String) {
        updateIfPair(outId, inId) { cur ->
            cur.copy(state = PrepState.RUNNING)
        }
    }

    fun markDone(outId: String, inId: String) {
        clearVerifiedPortfolio()
        val updated = updateIfPair(outId, inId) { cur ->
            // vc103: immediately release Java-heap PCM/stem FloatArrays (~100-150 MB) once the
            // transition finishes so Dalvik heap never accumulates across consecutive mixes.
            cur.copy(
                state = PrepState.DONE,
                outStems = null,
                inStems = null,
                outRegion = null,
                inRegion = null,
            )
        } ?: return
        recordCompletedPlan(updated.generation, updated.transitionPlanV1, updated.script?.recipeId)
    }

    internal fun recordCompletedPlan(generation: Long, plan: TransitionPlanV1?, fallbackRecipeId: String? = null) {
        synchronized(historyLock) {
            if (generation == lastRecordedDoneGen) return
            lastRecordedDoneGen = generation
            if (pendingCraftMove?.first == generation) pendingCraftMove = null
            recordCompletedRecipe(craftLoopMoveName(plan) ?: plan?.recipeId ?: fallbackRecipeId)
        }
    }

    fun recordTiming(
        outId: String,
        inId: String,
        buildMs: Long? = null,
        armLeadMs: Long? = null,
        path: String? = null,
        level: String? = null,
        move: String? = null,
        fxCount: Int? = null,
        stems: Int? = null,
        fallbackReason: String? = null,
        watchdog: Boolean? = null,
    ): PairTimings {
        val updated = updateIfPair(outId, inId) { cur ->
            cur.copy(
                timings = cur.timings.copy(
                    buildMs = buildMs ?: cur.timings.buildMs,
                    armLeadMs = armLeadMs ?: cur.timings.armLeadMs,
                    path = path ?: cur.timings.path,
                    level = level ?: cur.timings.level,
                    move = move ?: cur.timings.move,
                    fxCount = fxCount ?: cur.timings.fxCount,
                    stems = stems ?: cur.timings.stems,
                    fallbackReason = fallbackReason ?: cur.timings.fallbackReason,
                    watchdog = watchdog ?: cur.timings.watchdog,
                ),
            )
        }
        return updated?.timings ?: PairTimings(
            outId = outId,
            inId = inId,
            buildMs = buildMs ?: 0L,
            armLeadMs = armLeadMs ?: 0L,
            path = path.orEmpty(),
            level = level.orEmpty(),
            move = move.orEmpty(),
            fxCount = fxCount ?: 0,
            stems = stems ?: 0,
            fallbackReason = fallbackReason.orEmpty(),
            watchdog = watchdog ?: false,
        )
    }

    /**
     * The takeover's splice diagnostics (R8 strips the Log.d that used to be their only
     * record): the limiter latency the sink compensated, and how far the deck's pre-roll
     * really sits from the song it replaced. Either half may arrive alone; the measured
     * lag follows the takeover by the cost of one cross-correlation.
     */
    fun recordSplice(
        outId: String,
        inId: String,
        limiterLatencyFrames: Long? = null,
        spliceLagFrames: Int? = null,
        spliceCorrelation: Double? = null,
    ) {
        updateIfPair(outId, inId) { cur ->
            cur.copy(
                timings = cur.timings.copy(
                    limiterLatencyFrames = limiterLatencyFrames ?: cur.timings.limiterLatencyFrames,
                    spliceLagFrames = spliceLagFrames ?: cur.timings.spliceLagFrames,
                    spliceCorrelation = spliceCorrelation ?: cur.timings.spliceCorrelation,
                ),
            )
        }
    }

    fun recordWatchdog(
        outId: String,
        inId: String,
        reason: String,
        path: String? = null,
        fallbackReason: String = reason,
    ) {
        updateIfPair(outId, inId) { cur ->
            cur.copy(
                timings = cur.timings.copy(
                    watchdog = true,
                    path = path ?: cur.timings.path.ifBlank { "classic" },
                    fallbackReason = fallbackReason,
                ),
            )
        }
    }

    fun emitTiming(timings: PairTimings) {
        telemetryEvent("mix.timing", timings.toTelemetryMap())
    }

    /** Cancels machine work while retaining only an eligible planless refusal's upgrade subscription. */
    fun cancelPreparation(gen: Long) {
        clearPendingCraftMove(gen)
        if (_state.value?.generation != gen) return
        val failed = (mixExecutor?.currentState() as? MixState.Failed)?.takeIf { it.generation == gen }
        val retainUpgrade = failed?.plan == null && failed?.reason in setOf(
            RefusalReason.WAITING_ON_ANALYSIS, RefusalReason.CHOREOGRAPHY_UNAVAILABLE,
        )
        val request = activeRequest?.takeIf { retainUpgrade && it.machineGeneration == gen }
        invalidate("cancelled:$gen", keepAnalysis = retainUpgrade || failed?.reason == RefusalReason.WAITING_ON_ANALYSIS)
        refusedRequest = request
    }

    fun invalidate(reason: String = "", keepAnalysis: Boolean = false) {
        synchronized(historyLock) { pendingCraftMove = null }
        refusedRequest = null
        generation.set(-1L)
        stemWindowPlanner.cancel()
        sessionManager.cancelObsoleteBuilds()
        cancelAnalysisWait(-1L)
        activeIsMachine.set(false)
        activeRequest?.let { request ->
            // A pair that failed only because analysis was slow keeps that analysis running: it is the
            // very thing the retry is waiting for.
            if (!keepAnalysis) setOf(request.outTrack.id, request.inTrack.id).forEach(cancelAnalysis)
        }
        activeRequest = null
        val cur = _state.value
        sessionManager.closeSupersededSession(cur, -1L)
        if (cur != null && cur.state != PrepState.IDLE) {
            PrepPriority.releaseFloor(this, cur.generation)
            _state.value = cur.copy(
                state = PrepState.IDLE,
                outStems = null,
                inStems = null,
                outRegion = null,
                inRegion = null,
                preparedSession = null,
                safeSession = null,
                timings = if (reason.isNotEmpty()) cur.timings.copy(fallbackReason = reason) else cur.timings,
            )
            PrepPriority.releaseFloor(this, cur.generation)
        }
    }

    fun release() {
        clearVerifiedPortfolio()
        released = true
        synchronized(lookaheadLock) {
            cancelLookaheadRetryLocked()
            lookaheadAttempts = LOOKAHEAD_MAX_ATTEMPTS
        }
        synchronized(historyLock) { pendingCraftMove = null }
        retainedMixOwner = null
        generation.set(-1L)
        stemWindowPlanner.cancel()
        sessionManager.cancelObsoleteBuilds()
        canonicalResources.clearUnleased()
        cancelAnalysisWait(-1L)
        activeIsMachine.set(false)
        activeRequest = null
        refusedRequest = null
        val cur = _state.value
        mixExecutor?.onArmedMixExited = null
        collectorJob?.cancel()
        collectorJob = null
        sessionManager.closeSupersededSession(cur, -1L)
        PrepPriority.releaseFloor(this)
        _state.value = null
        publishInspectorSnapshot(null)
        inspectorCollectorJob?.cancel()
        inspectorCollectorJob = null
        floorCollectorJob?.cancel()
        floorCollectorJob = null
        PrepPriority.releaseFloor(this)
        if (ownsExecutor) {
            runCatching { executor.shutdownNow() }
            runCatching { stemExecutor.shutdownNow() }
        }
    }

    fun consumePreparedSession(
        outId: String,
        inId: String,
        expectedGeneration: Long,
        useNoStemVariant: Boolean = false,
        expectedPlanId: String? = null,
    ): LoopMixSession? = sessionManager.consumePreparedSession(outId, inId, expectedGeneration, useNoStemVariant, expectedPlanId)

    /** Builds `LoopMixSession` + `nativePrepare()` off the main/audio thread during `PREPARING -> READY`. */
    fun prepareRenderer(
        frozen: PreparedPair,
        useNoStemVariant: Boolean = frozen.useNoStemVariant,
        onRefusal: ((String) -> Unit)? = null,
    ): LoopMixSession? = sessionManager.prepareRenderer(frozen, useNoStemVariant, onRefusal)

    /** Executes `MixEffect.PrepareRenderer` on Lane 0 (`djmix-render-build`). */
    fun prepareRendererOffThread(
        planId: String,
        targetGeneration: Long,
        useNoStemVariant: Boolean,
        tier: RendererTier? = null,
    ) = sessionManager.prepareRendererOffThread(planId, targetGeneration, useNoStemVariant, tier)

    /** Controller rescue: the reducer owns admission, generation and all remaining-lead checks. */
    fun requestFloorRecovery(positionMs: Long, reason: String): Boolean {
        val execution = mixExecutor ?: return false
        val state = execution.currentState()
        if (state !is MixState.Preparing && state !is MixState.Moved) return false
        val pending = state as? MixState.Preparing
        if (pending?.floorFrom != null || (state as? MixState.Moved)?.floorFrom != null) return true
        if (state.plan?.isFloor == true) return state is MixState.Ready || state is MixState.Armed || state is MixState.Preparing || state is MixState.Moved
        val plan = state.plan ?: return false
        val prepared = _state.value ?: return false
        if (prepared.outId != plan.outTrackId || prepared.inId != plan.inTrackId ||
            prepared.generation != state.generation || prepared.outRegion == null || prepared.inRegion == null ||
            prepared.outAnalysis?.isUsable != true || prepared.inAnalysis?.isUsable != true) return false
        val (next, effects) = execution.dispatch(MixEvent.RendererBuildRefused(
            generation = state.generation, reason = "retained_pcm_floor:$reason", planId = plan.planId,
            positionMs = positionMs,
        ))
        return (next as? MixState.Preparing)?.floorFrom != null || (next as? MixState.Moved)?.floorFrom != null ||
            effects.any { it is MixEffect.StartPrepare && it.floorFrom != null }
    }

    /** Lane 2 cooperative cancel. The Tier-0 session, if already built, stays armed. */
    fun cancelStemCompute() {
        stemWindowPlanner.cancel()
    }

    private fun shouldDeduplicate(
        current: PreparedPair?,
        prevRequest: PrepRequest?,
        nextRequest: PrepRequest,
    ): Boolean {
        if (current == null || prevRequest == null) return false
        if (prevRequest.occurrenceToken != nextRequest.occurrenceToken) return false
        if (current.outId != nextRequest.outTrack.id || current.inId != nextRequest.inTrack.id) return false
        if (current.state in ACTIVE_EXECUTION_STATES) return true
        if (current.energyMode != nextRequest.energyMode || current.mixEnergy != nextRequest.mixEnergy) return false
        if (prevRequest.sampleRate != nextRequest.sampleRate || prevRequest.albumOrder != nextRequest.albumOrder ||
            prevRequest.preferStraight != nextRequest.preferStraight ||
            prevRequest.outTrack.durationSec != nextRequest.outTrack.durationSec ||
            prevRequest.inTrack.durationSec != nextRequest.inTrack.durationSec ||
            prevRequest.outTrack.uri != nextRequest.outTrack.uri || prevRequest.inTrack.uri != nextRequest.inTrack.uri) return false
        // Seek past the planned exit window must re-plan.
        if (current.plannedWindowStartSec > 0.0 && nextRequest.positionSec > current.plannedWindowStartSec + 0.5) {
            return false
        }
        return when (current.state) {
            PrepState.ANALYZING, PrepState.PLANNED, PrepState.STEMMING -> true
            PrepState.PREPARED -> {
                val sig = analysisSignature(
                    analysisFor(nextRequest.outTrack.id),
                    analysisFor(nextRequest.inTrack.id),
                )
                sig == current.analysisSignature
            }
            PrepState.IDLE, PrepState.DONE -> false
            else -> true
        }
    }

    private fun lookupExactStems(id: String, dry: LoopRegion, rate: Int, kinds: Collection<StemKind>): StemSet? {
        if (!stemsEnabled()) return null
        // Try every qualifying RAM entry; a stale/missing-kind hit does not hide the analyzer cache.
        return canonicalResources.stems(id, rate, dry, kinds)
            ?: (lookupAnalyzerStems?.invoke(id, dry, rate, kinds)
                ?: cachedStemProvider(id)?.separate(dry.left, dry.right, rate, dry.start))?.takeIf {
                StemWindowPlanner.hasRequiredKinds(it, kinds) && it.sampleRate == rate &&
                    it.frames == dry.left.size && kotlin.math.abs(it.regionStartSec - dry.start) <= 0.5 / rate
            }
    }

    /** Mirrors EngineStemTarget.from: no stem target will be issued for this plan, so generic prefetch is wasted. */
    private fun selectedWantsNoStemWork(selected: SelectedPlan): Boolean {
        val v1 = selected.transitionPlanV1 ?: return false
        if (v1.requiredStems.isNotEmpty() || v1.isFloor) return false
        if (v1.choreography?.technique?.isStemDependentMove == true) return false
        val hint = v1.candidateEvidence?.assumed?.firstOrNull() ?: return true
        return !(hint.needsStems && hint.stemsReady == false)
    }

    private fun liveStemsExpected(request: PrepRequest): Boolean {
        if (!stemsEnabled() || request.preferNoStemVariant || !AutomixV2Choreo.useStems ||
            !ChoreoCaps.has(capabilities(), ChoreoCaps.STEMS)) return false
        val out = analysisFor(request.outTrack.id)
        val incoming = analysisFor(request.inTrack.id)
        return stemWindowHost.mayHaveStems(request.outTrack, out, outgoing = true, rate = request.sampleRate, kinds = emptyList()) ||
            stemWindowHost.mayHaveStems(request.inTrack, incoming, outgoing = false, rate = request.sampleRate, kinds = emptyList())
    }

    /**
     * Craft 7 fresh windowed-stem budget: measured model peak within the stem memory
     * budget, NOMINAL thermal, battery > 20%, and >= 45 s lead before the transition
     * starts. Cached stems bypass this; only fresh SCNet/UMX is deferred. CPU SCNet's
     * measured ~1.34 GB peak exceeds the budget, so fresh work defers with
     * `stem_memory_budget` before any session opens and the planner plays the dry variant.
     */
    private fun freshStemDeferReason(plan: TransitionPlanV1?, positionSec: Double): String? {
        val leadMs = StemBudgetGate.leadTimeMs(plan, positionSec) ?: return "plan"
        return StemBudgetGate.deferReason(
            thermalStatus(), batteryPercent(), leadMs,
            peakIncrementBytes = freshStemPeakBytes(),
            acceleratorCertified = freshStemAcceleratorCertified(),
        )
    }

    /** Non-executing feasibility/inspector probes may use retained versioned PCM, but never decode on the UI thread. */
    private fun stemReadinessFor(request: PrepRequest, pair: PreparedPair): StemReadiness = StemReadiness { candidate ->
        val input = planInput(request, pair)
        val concrete = DefaultTransitionPlanSelector().buildConcreteFromPlanV1(candidate, input,
            request.outTrack.durationSec, request.inTrack.durationSec, preview = false)
        concrete != null && input.exactStemInputs?.invoke(concrete) == true
    }

    @Volatile private var lastCompletedHandoff: Pair<String, com.music.bitchord.djmix.core.contracts.TerminalHandoffState>? = null

    fun recordCompletedHandoff(
        inTrackId: String,
        state: com.music.bitchord.djmix.core.contracts.TerminalHandoffState,
    ) {
        lastCompletedHandoff = inTrackId to state
    }

    private fun previousHandoffFor(outTrackId: String): com.music.bitchord.djmix.core.contracts.TerminalHandoffState? =
        lastCompletedHandoff?.takeIf { it.first == outTrackId }?.second

    private fun planInput(request: PrepRequest, current: PreparedPair): PlanInput {
        val outA = current.outAnalysis ?: analysisFor(request.outTrack.id)
        val inA = current.inAnalysis ?: analysisFor(request.inTrack.id)
        val stemsExpected = liveStemsExpected(request)
        return PlanInput(
            outTrack = request.outTrack,
            inTrack = request.inTrack,
            outAnalysis = outA,
            inAnalysis = inA,
            outSongMap = current.outSongMap,
            inSongMap = current.inSongMap,
            sungOut = current.sungOut ?: sungFor(request.outTrack.id),
            sungIn = current.sungIn ?: sungFor(request.inTrack.id),
            djLevel = request.djLevel,
            mixEnergy = request.mixEnergy,
            sampleRate = request.sampleRate,
            positionSec = request.positionSec,
            albumOrder = current.albumOrder,
            stemsExpected = stemsExpected,
            preferStraight = request.preferStraight,
            excludedRecipes = request.excludedRecipes,
            excludedRecipeIds = request.excludedRecipeIds,
            fallbackSeconds = request.fallbackSeconds,
            lyricsOut = request.lyricsOut,
            lyricsIn = request.lyricsIn,
            upcomingTracks = request.upcomingTracks,
            caps = capabilities(),
            recentRecipeIds = recentRecipeIdsSnapshot(current.generation),
            transitionsSinceLastAbrupt = currentTransitionsSinceLastAbrupt(),
            minExitMs = request.minExitMs,
            preferNoStemVariant = request.preferNoStemVariant || !stemsExpected,
            tasteWeights = plannerWeightsFor(request.outTrack.id, outA, request.inTrack.id, inA),
            tasteShape = plannerTasteShape(),
            machineGeneration = current.generation,
            floorFrom = request.floorFrom,
            previousHandoff = previousHandoffFor(request.outTrack.id),
            exactStemInputs = exact@{ selected ->
                fun refuse(reason: String): Boolean {
                    val v1 = selected.transitionPlanV1
                    if (v1 != null && v1.requiredStems.isNotEmpty()) {
                        val key = "${current.generation}|${v1.planId}|$reason"
                        if (readinessRefusalsLogged.size > 1024) readinessRefusalsLogged.clear()
                        if (readinessRefusalsLogged.add(key)) {
                            telemetryEvent("mix.stems.readiness", mapOf(
                                "generation" to current.generation, "outId" to request.outTrack.id,
                                "inId" to request.inTrack.id, "planId" to v1.planId,
                                "recipeId" to v1.recipeId, "reason" to reason))
                        }
                    }
                    return false
                }
                val plan = selected.v2Prep?.plan ?: selected.plan ?: return@exact refuse("no_concrete_plan")
                if (current.outRegion == null) return@exact refuse("out_region_null")
                if (current.inRegion == null) return@exact refuse("in_region_null")
                if (current.outPcmVersion != pcmAssetVersion(request.outTrack)) return@exact refuse("out_pcm_version_mismatch")
                if (current.inPcmVersion != pcmAssetVersion(request.inTrack)) return@exact refuse("in_pcm_version_mismatch")
                LoopMixSession.preparedCoverageRefusal(plan, current.sampleRate, current.outRegion, current.inRegion,
                    outA, inA, selected.straightRateMode, request.djLevel)?.let { return@exact refuse("coverage:$it") }
                val staged = current.copy(
                    plan = plan, transitionPlanV1 = selected.transitionPlanV1,
                    frozenRecipe = selected.frozenRecipe, straightRateMode = selected.straightRateMode,
                )
                StemWindowPlanner.attachFrozenCacheRefusal(staged, ::lookupExactStems)?.let {
                    return@exact refuse("attach:$it")
                }
                if (StemWindowPlanner.attachFrozenCache(staged, ::lookupExactStems) != null) true
                else refuse("attach_null_after_refusal_null")
            },
        )
    }

    private fun updateIfPair(
        outId: String,
        inId: String,
        transform: (PreparedPair) -> PreparedPair,
    ): PreparedPair? {
        while (true) {
            val cur = _state.value ?: return null
            if (cur.outId != outId || cur.inId != inId) return null
            val next = transform(cur)
            releaseFloorBeforePublish(next)
            if (_state.compareAndSet(cur, next)) {
                if (next.state !in FLOOR_PENDING_STATES) PrepPriority.releaseFloor(this, next.generation)
                retainAcceptedPair(next)
                return next
            }
            if (next.state !in FLOOR_PENDING_STATES) restoreFloorAfterFailedPublish(cur.generation)
        }
    }

    private fun executePipeline(
        gen: Long,
        request: PrepRequest,
        initialTimings: PairTimings,
        reuseFrom: PreparedPair? = null,
    ) {
        runCatching {
            val recovery = request.stemRecoveryFrom
            val reuseOnly = request.floorFrom != null || recovery != null
            val canRecover = recovery != null && mayRecoverAtSevere(gen) &&
                reuseFrom?.outRegion != null && reuseFrom.inRegion != null
            if (!canRecover && !awaitThermalBudget(gen)) {
                abandonPreparation(gen, request, RefusalReason.THERMAL_THROTTLED, "prep_thermal_throttled")
                return
            }

            if (!reuseOnly) requestAnalysis(request.outTrack)
            if (!canRecover && !awaitThermalBudget(gen)) {
                abandonPreparation(gen, request, RefusalReason.THERMAL_THROTTLED, "prep_thermal_throttled")
                return
            }
            if (!reuseOnly) requestAnalysis(request.inTrack)

            val retained = reuseFrom?.takeIf { reuseOnly &&
                it.outId == request.outTrack.id && it.inId == request.inTrack.id }
            val rawOut = retained?.outAnalysis ?: analysisFor(request.outTrack.id)
            val rawIn = retained?.inAnalysis ?: analysisFor(request.inTrack.id)
            mixExecutor?.dispatch(MixEvent.AnalysisReady(request.outTrack.id, analysisLevelOf(rawOut), gen, rawOut.isUsable))
            mixExecutor?.dispatch(MixEvent.AnalysisReady(request.inTrack.id, analysisLevelOf(rawIn), gen, rawIn.isUsable))
            if (reuseOnly && (!rawOut.isUsable || !rawIn.isUsable)) {
                abandonPreparation(gen, request, RefusalReason.WAITING_ON_ANALYSIS, "floor_analysis_unavailable", FailureKind.ANALYSIS_ERROR)
                return
            }

            val outTermFail = rawOut.status == TrackAnalysis.STATUS_READY && !rawOut.isUsable && !analysisRunningFor(request.outTrack.id)
            val inTermFail = rawIn.status == TrackAnalysis.STATUS_READY && !rawIn.isUsable && !analysisRunningFor(request.inTrack.id)

            if ((!rawOut.isUsable || !rawIn.isUsable) && !request.preferStraight) {
                val sig = analysisSignature(rawOut, rawIn)
                val analysisMs = (nowMs() - initialTimings.prepStartMs).coerceAtLeast(0L)
                if (outTermFail || inTermFail) {
                    publishIfCurrent(gen) { cur ->
                        cur.copy(
                            state = PrepState.IDLE,
                            outAnalysis = rawOut,
                            inAnalysis = rawIn,
                            analysisSignature = sig,
                            lastRefusalReason = RefusalReason.WAITING_ON_ANALYSIS,
                            timings = cur.timings.copy(
                                analysisMs = analysisMs,
                                fallbackReason = "analysis-unavailable",
                            ),
                        )
                    }
                    abandonPreparation(gen, request, RefusalReason.WAITING_ON_ANALYSIS, "analysis-unavailable", FailureKind.ANALYSIS_ERROR)
                } else {
                    publishIfCurrent(gen) { cur ->
                        cur.copy(
                            outAnalysis = rawOut,
                            inAnalysis = rawIn,
                            analysisSignature = sig,
                            timings = cur.timings.copy(analysisMs = analysisMs),
                        )
                    }
                    scheduleAnalysisWait(gen, request, AnalysisWaitStage.USABLE)
                }
                return
            }

            if (!reuseOnly) requestLookaheadIfReady(gen, request)
            if (!reuseOnly && shouldWaitForFullStructure(rawOut, rawIn, request, gen)) {
                scheduleAnalysisWait(gen, request, AnalysisWaitStage.FULL_STRUCTURE)
                return
            }
            cancelAnalysisWait(gen)
            val recoveryAnchor = request.floorFrom ?: recovery
            val resolvedRequest = if (recoveryAnchor != null) request.copy(
                mixEnergy = recoveryAnchor.mixEnergy,
                preferNoStemVariant = request.preferNoStemVariant || (canRecover && !awaitThermalBudget(gen)),
                autoEnergyDecision = request.autoEnergyDecision ?: retained?.autoEnergyDecision,
            ) else freezeAutoEnergy(gen, request, rawOut, rawIn) ?: return
            stemWindowPlanner.planDecodeAndLaunchStems(
                gen = gen,
                request = resolvedRequest,
                initialTimings = initialTimings.copy(level = resolvedRequest.djLevel.name),
                rawOut = rawOut,
                rawIn = rawIn,
                reuseFrom = reuseFrom,
            )
        }.onFailure { error ->
            // The prep task itself failed (decode, planner, stems, or an unexpected throw). The
            // generation was already admitted by the machine, so it must be terminated truthfully
            // instead of being left in PREPARING with a stale progress chip.
            if (released || generation.get() != gen) return@onFailure
            Log.w("BitChordMix", "PairPreparer gen=$gen pipeline failed; reporting typed refusal", error)
            publishIfCurrent(gen) { cur ->
                cur.copy(
                    state = PrepState.IDLE,
                    lastRefusalReason = RefusalReason.WAITING_ON_ANALYSIS,
                    timings = cur.timings.copy(fallbackReason = "prep_pipeline_threw"),
                )
            }
            abandonPreparation(
                gen, request, RefusalReason.WAITING_ON_ANALYSIS,
                "prep_pipeline_threw:${error.message ?: error::class.java.simpleName}", FailureKind.ANALYSIS_ERROR,
            )
        }
    }

    /** Resolve once after analysis waits, before any plan/decode/stem work is published. */
    private fun freezeAutoEnergy(gen: Long, request: PrepRequest, out: TrackAnalysis, into: TrackAnalysis): PrepRequest? {
        if (released || generation.get() != gen) return null
        if (request.energyMode != MixEnergyMode.AUTO || request.autoEnergyDecision != null) return request
        activeRequest?.takeIf { activeGeneration == gen && it.autoEnergyDecision != null }?.let { return it }
        val (resolved, exitSec, entrySec) = autoEnergyInputs(gen, request, out, into)
        val decision = checkNotNull(resolved.autoEnergyDecision)
        if (released || generation.get() != gen) return null
        activeRequest = resolved
        publishIfCurrent(gen) { it.copy(mixEnergy = resolved.mixEnergy, djLevel = resolved.djLevel,
            autoEnergyDecision = decision, transitionPlanV1 = null, portfolioCandidates = emptyList(),
            timings = it.timings.copy(level = resolved.djLevel.name)) }
        telemetryEvent("mix.energy.resolved", mapOf("generation" to gen, "mode" to "AUTO",
            "mixEnergy" to decision.energy, "signals" to decision.signals,
            "exitSec" to exitSec, "entrySec" to entrySec,
            "outGenre" to request.outTrack.genre, "inGenre" to request.inTrack.genre))
        return resolved
    }

    private fun autoEnergyInputs(gen: Long, request: PrepRequest, out: TrackAnalysis, into: TrackAnalysis): Triple<PrepRequest, Double, Double> {
        val outMap = songMapFor(request.outTrack.id, out)
        val inMap = songMapFor(request.inTrack.id, into)
        val outV3 = toV3ForPlanner(request.outTrack.id, out, PhraseMaps.get(request.outTrack.id), outMap, request.outTrack.durationSec)
        val inV3 = toV3ForPlanner(request.inTrack.id, into, PhraseMaps.get(request.inTrack.id), inMap, request.inTrack.durationSec)
        // Pure placement probe: use the existing planner's legal exit/entry, with no renderer,
        // publication or generation change. Auto's value is then frozen for the real portfolio.
        val probe = when (val verdict = PairPlanner.plan(PlannerRequest(
            generation = gen, outTrack = outV3, inTrack = inV3,
            djLevel = com.music.bitchord.djmix.core.contracts.DjLevel.CLUB, mixEnergy = 50,
            positionMs = (request.positionSec * 1000.0).roundToLong(), minExitMs = request.minExitMs,
            preferNoStemVariant = true,
            excludedRecipeIds = request.excludedRecipeIds + request.excludedRecipes.map { it.code },
        ))) {
            is MixVerdict.Planned -> verdict.plan
            is MixVerdict.Floor -> verdict.plan
            is MixVerdict.AbstainGapless -> null
            is MixVerdict.ThermalDeferred -> null
        }
        val exitSec = probe?.frozenExitMs?.div(1000.0)
            ?: out.mixOutTime.takeIf { it.isFinite() && it > 0.0 }
            ?: out.outroStartTime.takeIf { it.isFinite() && it > 0.0 }
            ?: (out.duration - 16.0).coerceAtLeast(request.positionSec)
        val entrySec = probe?.frozenEntryMs?.div(1000.0)
            ?: into.recommendedCueInMs.takeIf { it > 0L }?.div(1000.0)
            ?: into.mixInTime.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val decision = deriveAutoMixEnergy(
            autoEnergyEvidence(out, outMap, exitSec, request.outTrack.genre),
            autoEnergyEvidence(into, inMap, entrySec, request.inTrack.genre),
        )
        val resolved = request.copy(mixEnergy = decision.energy,
            djLevel = DjLevel.valueOf(legacyLevelForEnergy(decision.energy).name), autoEnergyDecision = decision)
        return Triple(resolved, exitSec, entrySec)
    }

    /**
     * Read-only selection of the next pair (B -> C) for speculative stem windows.
     * Uses the real planner, song maps, history plus the armed A->B recipe, AUTO energy
     * resolved exactly as the engine resolves it, stemsExpected=false and both tapes'
     * full decode ranges. Never publishes, arms, records history or stops generic prefetch.
     */
    internal fun lookaheadStemPlan(
        request: PrepRequest,
        armed: TransitionPlanV1,
        outFrames: Long,
        inFrames: Long,
    ): TransitionPlanV1? {
        if (released) return null
        val out = analysisFor(request.outTrack.id)
        val into = analysisFor(request.inTrack.id)
        if (!out.isUsable || !into.isUsable || !out.isComplete || !into.isComplete) return null
        val gen = armed.generation
        val resolved = if (request.energyMode == MixEnergyMode.AUTO && request.autoEnergyDecision == null) {
            autoEnergyInputs(gen, request, out, into).first
        } else request
        val outMap = songMapFor(request.outTrack.id, out)
        val inMap = songMapFor(request.inTrack.id, into)
        val armedId = craftLoopMoveName(armed) ?: armed.recipeId
        val history = recentRecipeIdsSnapshot(gen) + armedId
        val sinceAbrupt = if (armedId in ABRUPT_RECIPE_IDS) 0
        else (currentTransitionsSinceLastAbrupt() + 1).coerceAtMost(999)
        val input = PlanInput(
            outTrack = request.outTrack,
            inTrack = request.inTrack,
            outAnalysis = out,
            inAnalysis = into,
            outSongMap = outMap,
            inSongMap = inMap,
            sungOut = sungFor(request.outTrack.id),
            sungIn = sungFor(request.inTrack.id),
            djLevel = resolved.djLevel,
            mixEnergy = resolved.mixEnergy,
            sampleRate = request.sampleRate,
            positionSec = request.positionSec,
            albumOrder = request.albumOrder,
            stemsExpected = false,
            preferStraight = request.preferStraight,
            excludedRecipes = request.excludedRecipes,
            fallbackSeconds = request.fallbackSeconds,
            lyricsOut = request.lyricsOut,
            lyricsIn = request.lyricsIn,
            upcomingTracks = request.upcomingTracks,
            caps = capabilities(),
            recentRecipeIds = history,
            transitionsSinceLastAbrupt = sinceAbrupt,
            minExitMs = request.minExitMs,
            preferNoStemVariant = false,
            tasteWeights = plannerWeightsFor(request.outTrack.id, out, request.inTrack.id, into),
            tasteShape = plannerTasteShape(),
            machineGeneration = gen,
            outDecodeRangeMs = TimeRangeMs(0, outFrames / 48),
            inDecodeRangeMs = TimeRangeMs(0, inFrames / 48),
            excludedRecipeIds = request.excludedRecipeIds,
            // Stems are not in hand yet: keep stem moves non-executable so the dry plan wins
            // while its assumed stem evidence names the windows to prepare.
            stemReadiness = StemReadiness { false },
            lookahead = true,
        )
        return PrepPriority.planning {
            planSelector.select(input)?.transitionPlanV1
        }
    }

    /** Rebuild only the previously admitted musical placement. All native checks still run. */
    internal fun seekSession(
        request: PrepRequest, a: Tape, b: Tape, assets: EngineSeekAssets,
        sourceMs: () -> Long, aborted: () -> Boolean, ready: (PreparedPair) -> Unit,
    ): LoopMixSession? {
        if (released || aborted() || PrepThermalGate.shouldPause(thermalStatus())) return null
        val out = analysisFor(a.id)
        val into = analysisFor(b.id)
        val outMap = if (out.isUsable) songMapFor(a.id, out) else null
        val inMap = if (into.isUsable) songMapFor(b.id, into) else null
        val prepared = assets.rebuild(request, a, b, sourceMs(), out, into, outMap, inMap,
            sungFor(a.id), sungFor(b.id), capabilities(), stemsEnabled() && canUseStems()) ?: return null
        val exit = prepared.transitionPlanV1?.frozenExitMs ?: return null
        return buildEngineSession(prepared, {
            released || aborted() || sourceMs() >= exit ||
                analysisFor(a.id) !== out || analysisFor(b.id) !== into
        }, ready)
    }

    /** Isolated publication target, like a shadow upgrade. All selection, stem windows,
     * canonical compilation, acoustic verification and installation remain shared. */
    internal suspend fun engineSession(
        request: PrepRequest,
        a: Tape,
        b: Tape,
        previous: com.music.bitchord.djmix.core.contracts.TerminalHandoffState?,
        step: MixMachine.EngineStep,
        anchor: TransitionPlanV1?,
        selected: (TransitionPlanV1) -> Unit,
        aborted: () -> Boolean,
        ready: (PreparedPair) -> Unit = {},
        /** Why no session came back, for the engine's ENGINE_ATTEMPT_MISSED line and the flag report. */
        refused: (String) -> Unit = {},
    ): LoopMixSession? {
        if (PrepThermalGate.shouldPause(thermalStatus())) {
            refused(THERMAL_DEFERRED_REASON)
            return null
        }
        val gen = checkNotNull(request.machineGeneration)
        val out = analysisFor(a.id)
        val into = analysisFor(b.id)
        val resolved = if (request.energyMode == MixEnergyMode.AUTO && request.autoEnergyDecision == null)
            autoEnergyInputs(gen, request, out, into).first else request
        val shadow = AtomicReference(PreparedPair(a.id, b.id, djLevel = resolved.djLevel,
            state = PrepState.ANALYZING, generation = gen, sampleRate = 48000))
        kotlinx.coroutines.coroutineScope {
            val workers = this
            val engineHost = object : StemWindowHost by stemWindowHost {
                override val scope = workers
                override fun mixExecutor(): MixExecutor? = null
                override fun isAborted(gen: Long) = released || aborted()
                override fun awaitPrepThermalBudget(gen: Long) = !isAborted(gen) && !PrepThermalGate.shouldPause(thermalStatus())
                override fun forceReanalysis(track: PrepTrack) = false
                override fun scheduleSafeTierBuild(gen: Long, planId: String) = Unit
                override fun schedulePcmRetry(gen: Long, request: PrepRequest, reason: String, nextAttempt: Int, delayMs: Long) = false
                override fun prepareRendererIfCurrent(gen: Long, useNoStemVariant: Boolean) = Unit
                override fun publishIfCurrent(gen: Long, transform: (PreparedPair) -> PreparedPair) {
                    if (!isAborted(gen)) shadow.updateAndGet(transform)
                }
                private fun tape(track: PrepTrack) = if (track === resolved.outTrack) a else b
                override fun pcmVersion(track: PrepTrack) = tape(track).asset
                // Delegated mayHaveStems resolves the legacy URI version, not the playing tape.
                override fun mayHaveStems(track: PrepTrack, analysis: TrackAnalysis, outgoing: Boolean,
                    rate: Int, kinds: Collection<StemKind>): Boolean =
                    mayHaveAnalyzerStems?.invoke(track.id, tape(track).asset, rate, kinds) == true ||
                        stemWindowHost.mayHaveStems(track, analysis, outgoing, rate, kinds)
                override fun decodeRegion(track: PrepTrack, fromSec: Double, toSec: Double, sampleRate: Int) =
                    tape(track).region(fromSec to toSec)
                override fun selectPlan(input: PlanInput): SelectedPlan? = PrepPriority.planning {
                    val covered = input.copy(previousHandoff = previous, machineGeneration = gen,
                        outDecodeRangeMs = TimeRangeMs(0, a.frames / 48), inDecodeRangeMs = TimeRangeMs(0, b.frames / 48))
                    val target = when (step) {
                        MixMachine.EngineStep.FLOOR -> anchor ?: return@planning null
                        MixMachine.EngineStep.LATER_FLOOR -> {
                            // planFloor is anchored. Ask the unchanged ranker for a later
                            // legal placement, then ask for its floor, never slide a script.
                            val earliest = maxOf((anchor?.frozenExitMs ?: 0) + 1, (positionSec() * 1000).toLong())
                            planSelector.select(covered.copy(minExitMs = earliest))?.transitionPlanV1
                                ?.takeIf { it.frozenExitMs >= earliest } ?: return@planning null
                        }
                        else -> input.floorFrom
                    }
                    planSelector.select(covered.copy(floorFrom = target))?.also { pick ->
                        pick.transitionPlanV1?.let(selected)
                    }
                }
            }
            StemWindowPlanner(engineHost).planDecodeAndLaunchStems(gen, resolved,
                PairTimings(a.id, b.id, nowMs()), out, into, reuseFrom = null)
        }
        val prepared = shadow.get().takeIf { it.state == PrepState.PREPARED && it.transitionPlanV1 != null } ?: run {
            val last = shadow.get()
            refused(when {
                released || aborted() -> "aborted"
                PrepThermalGate.shouldPause(thermalStatus()) -> THERMAL_DEFERRED_REASON
                else -> "prep_${last.state.name.lowercase()}" +
                    (last.lastRefusalReason?.let { ":${it.name.lowercase()}" } ?: "") +
                    (last.timings.fallbackReason.takeIf { it.isNotBlank() }?.let { ":" + it.take(80) } ?: "") +
                    (if (last.transitionPlanV1 == null) ":no_plan" else "")
            })
            return null
        }
        return buildEngineSession(prepared, aborted, ready, refused)
    }

    /** Recompile the armed recipe from its own versioned PCM, never from a new selection. */
    internal fun engineStemSession(dry: PreparedPair, aborted: () -> Boolean, ready: (PreparedPair) -> Unit): LoopMixSession? {
        val plan = dry.transitionPlanV1 ?: return null
        if (released || aborted() || !stemsEnabled() || !AutomixV2Choreo.useStems ||
            !ChoreoCaps.has(capabilities(), ChoreoCaps.STEMS) || PrepThermalGate.shouldPause(thermalStatus()) ||
            !memorySufficientForShadowUpgrade() || !dry.preparedSessionNoStem || plan.requiredStems.isEmpty()) return null
        val staged = StemWindowPlanner.attachFrozenCache(dry, ::lookupExactStems) ?: return null
        return buildEngineSession(staged.copy(useNoStemVariant = false, preparedSessionNoStem = false,
            canonicalScript = null, variantRevision = dry.variantRevision + 1,
            transitionPlanV1 = plan.copy(attachedStems = null, acousticVerification = null)), aborted, ready)
    }

    private fun buildEngineSession(prepared: PreparedPair, aborted: () -> Boolean, ready: (PreparedPair) -> Unit,
        refused: (String) -> Unit = {}): LoopMixSession? {
        var why: String? = null
        val session = sessionManager.buildShadowSession(prepared, prepared.useNoStemVariant, shouldAbort = aborted,
            onRefusal = { why = it }) ?: run {
            refused(why ?: if (released || aborted()) "aborted" else "session_unbuilt")
            return null
        }
        // The engine never publishes to [_state] (that is the legacy executor's), so hand the frozen
        // pair, with this renderer's script, back for retention once the caller has actually armed it.
        ready(prepared.withPreparedSession(session, prepared.useNoStemVariant).copy(preparedSession = null, safeSession = null))
        return session
    }

    /**
     * The engine's armed mix goes through the same process retention the legacy path uses, so devctl
     * (`plan`, `capture`, `seek-before`), flag reports and the inspector read the engine's mixes
     * exactly as they read a legacy one. [pair] is the value [engineSession] handed to `ready`.
     */
    internal fun retainEngineMix(pair: PreparedPair) {
        if (released) return
        noteArmedCraftMove(pair.transitionPlanV1)
        retainedMixOwner?.retainPreparedPairAsync(pair.copy(state = PrepState.ARMED), retainedPlayerEpoch)
        // The engine never drives [_state], so the Inspector would keep showing the pair the legacy
        // path was preparing when the engine took over, and its flag/thumbs would match no retained
        // mix. Show the mix the engine will actually play: the same pair, identity and generation.
        publishInspectorSnapshot(pair.copy(state = PrepState.ARMED))
    }

    private val heardReceipts = LinkedHashMap<Pair<String, Long>, EngineMixReceipt>()

    internal fun heardReceiptFor(planId: String, generation: Long): EngineMixReceipt? =
        synchronized(heardReceipts) { heardReceipts[planId to generation] }

    /** The engine reached the handover (or fell back after arming): the retained mix becomes the last completed one. */
    internal fun completeEngineMix(plan: TransitionPlanV1, outcome: String = "DONE", receipt: EngineMixReceipt? = null) {
        if (released) return
        if (outcome == "DONE" && receipt?.safetyNet != true) {
            recordCompletedPlan(plan.generation, plan)
        } else {
            // Fallback (or safety-net) played instead of the armed plan: its move never sounded.
            clearPendingCraftMove(plan.generation)
        }
        if (receipt != null) {
            synchronized(heardReceipts) {
                heardReceipts[plan.planId to plan.generation] = receipt
                while (heardReceipts.size > 64) heardReceipts.remove(heardReceipts.keys.first())
            }
            LastMixFeed.publish(lastMixHeardFrom(plan, receipt))
        }
        retainedMixOwner?.completeRetainedMix(plan.planId, plan.generation, playerEpoch = retainedPlayerEpoch)
        mixExecutor?.recordEngineMix(plan, outcome = outcome, receipt = receipt)
    }

    internal fun recordEngineFeedback(
        plan: TransitionPlanV1,
        signal: TasteSignal,
        fromMs: Long? = null,
        toMs: Long? = null,
    ) {
        if (!released) mixExecutor?.recordEngineFeedback(plan, signal, fromMs, toMs)
    }

    internal fun abandonPreparation(
        gen: Long,
        request: PrepRequest,
        reason: RefusalReason,
        detail: String,
        kind: FailureKind = FailureKind.ANALYSIS_ERROR,
        onlyWhileAnalyzing: Boolean = false,
        allowPrepared: Boolean = false,
        /**
         * True when the abandon is about waiting on analysis: the analysis stays in flight so it can land
         * and the pair can be retried at once. Cancelling it threw the progress away, so every retry
         * restarted the same analysis from zero and timed out the same way.
         */
        keepAnalysis: Boolean = false,
    ) {
        var abandoned = false
        publishIfCurrent(gen) { cur ->
            abandoned = cur.preparedSession == null && cur.state !in ACTIVE_EXECUTION_STATES && cur.state != PrepState.DONE &&
                (allowPrepared || cur.state != PrepState.PREPARED) && (!onlyWhileAnalyzing || cur.state == PrepState.ANALYZING)
            if (!abandoned) cur else cur.copy(
                state = PrepState.IDLE,
                lastRefusalReason = reason,
                timings = cur.timings.copy(fallbackReason = detail),
            )
        }
        if (abandoned) clearPendingCraftMove(gen)
        val idleForGeneration = _state.value?.let { it.generation == gen && it.state == PrepState.IDLE } == true
        if ((abandoned || idleForGeneration) && generation.get() == gen) {
            cancelAnalysisWait(gen)
            // Machine-owned cancellation runs through CancelPrepare: it decides whether the
            // planless refusal can still use an in-flight upgrade. Do not cancel it first here.
            if (!keepAnalysis && (request.machineGeneration == null || mixExecutor == null)) {
                setOf(request.outTrack.id, request.inTrack.id).forEach(cancelAnalysis)
            }
            activeIsMachine.set(false)
        }
        if (abandoned && request.machineGeneration != null) {
            mixExecutor?.dispatch(MixEvent.PrepAbandoned(request.machineGeneration, reason, detail, kind))
        }
    }

    private fun requestLookaheadIfReady(gen: Long, request: PrepRequest) {
        if (released || generation.get() != gen) return
        val track = request.lookaheadTrack ?: return
        if (track.id.isBlank() || track.id == request.outTrack.id || track.id == request.inTrack.id) return
        synchronized(lookaheadLock) {
            if (lookaheadGen != gen || lookaheadTrackId != track.id) {
                cancelLookaheadRetryLocked()
                lookaheadGen = gen
                lookaheadTrackId = track.id
                lookaheadAttempts = 0
                lookaheadNextAtMs = 0L
            }
            if (lookaheadAttempts >= LOOKAHEAD_MAX_ATTEMPTS) return
        }
        val cached = analysisFor(track.id)
        if (cached.isUsable && cached.isComplete) {
            synchronized(lookaheadLock) { cancelLookaheadRetryLocked() }
            return
        }
        // Never run beside the foreground pair or a lookahead pass already in flight.
        if (analysisRunningFor(track.id)) return
        val status = thermalStatus() ?: return
        if (status >= PowerManager.THERMAL_STATUS_MODERATE || PrepThermalGate.shouldPause(status)) return
        if (!analysisFor(request.outTrack.id).isUsable || !analysisFor(request.inTrack.id).isUsable ||
            analysisRunningFor(request.outTrack.id) || analysisRunningFor(request.inTrack.id)) return
        val now = nowMs()
        val proceed = synchronized(lookaheadLock) {
            if (now < lookaheadNextAtMs) {
                if (lookaheadRetryJob?.isActive != true) {
                    scheduleLookaheadRetryLocked(gen, request, lookaheadNextAtMs - now)
                }
                false
            } else {
                lookaheadAttempts++
                val nextDelay = if (lookaheadAttempts < LOOKAHEAD_MAX_ATTEMPTS) {
                    LOOKAHEAD_RETRY_BASE_MS shl (lookaheadAttempts - 1).coerceAtMost(3)
                } else 0L
                lookaheadNextAtMs = now + nextDelay
                if (nextDelay > 0L) scheduleLookaheadRetryLocked(gen, request, nextDelay)
                else cancelLookaheadRetryLocked()
                true
            }
        }
        if (proceed) requestLookaheadAnalysis(track)
    }

    private fun scheduleLookaheadRetryLocked(gen: Long, request: PrepRequest, delayMs: Long) {
        if (released || delayMs <= 0L) return
        lookaheadRetryJob?.cancel()
        lookaheadRetryJob = scope.launch {
            delay(delayMs)
            if (released || generation.get() != gen) return@launch
            runCatching {
                executor.execute {
                    if (released || generation.get() != gen) return@execute
                    requestLookaheadIfReady(gen, request)
                }
            }
        }
    }

    private fun cancelLookaheadRetryLocked() {
        lookaheadRetryJob?.cancel()
        lookaheadRetryJob = null
    }

    private enum class AnalysisWaitStage { USABLE, FULL_STRUCTURE }

    internal fun clampedFullStructureWaitMs(): Long {
        val elapsedMs = (nowMs() - generationStartedElapsedMs).coerceAtLeast(0L)
        val remainingPlanlessMs = (planlessPrepDeadlineMs - elapsedMs).coerceAtLeast(0L)
        val maxWaitMs = (remainingPlanlessMs - 8_000L).coerceAtLeast(0L)
        return minOf(fullStructureWaitMs, maxWaitMs)
    }

    private fun shouldWaitForFullStructure(rawOut: TrackAnalysis, rawIn: TrackAnalysis, request: PrepRequest, gen: Long): Boolean {
        val outDur = request.outTrack.durationSec.takeIf { it.isFinite() && it > 1.0 } ?: rawOut.duration
        val livePosSec = positionSecProvider().coerceAtLeast(request.positionSec)
        return !request.preferStraight && fullStructureWaitTimedOutGen.get() != gen && clampedFullStructureWaitMs() > 0L &&
            outDur - livePosSec > 35.0 &&
            ((analysisLevelOf(rawOut) != AnalysisLevel.FULL && analysisRunningFor(request.outTrack.id)) ||
                (analysisLevelOf(rawIn) != AnalysisLevel.FULL && analysisRunningFor(request.inTrack.id)))
    }

    private fun cancelAnalysisWait(gen: Long) = synchronized(analysisWaitLock) {
        if (generation.get() != gen) return@synchronized
        analysisWaitJob?.cancel()
        analysisWaitJob = null
        analysisWaitStage = null
        cancelPcmRetry(gen)
    }

    private fun cancelPcmRetry(gen: Long) = synchronized(pcmRetryLock) {
        if (generation.get() != gen) return@synchronized
        pcmRetryJob?.cancel()
        pcmRetryJob = null
    }

    /**
     * Re-enters decode for the same generation after a transient PCM miss.
     * Does not bump [generation], so [MixEvent.PlanFrozen] is not issued again.
     * Retries resume from the stored plan inside [StemWindowPlanner].
     */
    private fun schedulePcmRetry(
        gen: Long,
        request: PrepRequest,
        reason: String,
        nextAttempt: Int,
        delayMs: Long,
    ): Boolean {
        if (released || delayMs <= 0L || generation.get() != gen) return false
        synchronized(pcmRetryLock) {
            if (released || generation.get() != gen) return false
            pcmRetryJob?.cancel()
            val job = scope.launch {
                delay(delayMs)
                val timer = coroutineContext[Job]
                val resume = synchronized(pcmRetryLock) {
                    val cur = _state.value
                    val accept = !released && generation.get() == gen && pcmRetryJob === timer &&
                        cur != null && cur.generation == gen && cur.state !in ACTIVE_EXECUTION_STATES
                    if (pcmRetryJob === timer) pcmRetryJob = null
                    if (accept) cur else null
                } ?: return@launch
                runCatching {
                    executor.execute {
                        if (released || generation.get() != gen) return@execute
                        val live = _state.value
                        if (live == null || live.generation != gen || live.state in ACTIVE_EXECUTION_STATES) return@execute
                        stemWindowPlanner.planDecodeAndLaunchStems(
                            gen = gen,
                            request = request,
                            initialTimings = live.timings,
                            rawOut = live.outAnalysis ?: resume.outAnalysis ?: analysisFor(request.outTrack.id),
                            rawIn = live.inAnalysis ?: resume.inAnalysis ?: analysisFor(request.inTrack.id),
                            reuseFrom = resume,
                            pcmRetryAttempt = nextAttempt,
                        )
                    }
                }.onFailure { error ->
                    if (released || generation.get() != gen) return@onFailure
                    Log.w("BitChordMix", "PCM coverage retry could not run gen=$gen attempt=$nextAttempt", error)
                    abandonPreparation(
                        gen,
                        request,
                        RefusalReason.PCM_COVERAGE_INCOMPLETE,
                        reason,
                        FailureKind.DECODE_ERROR,
                    )
                }
            }
            pcmRetryJob = job
            return true
        }
    }

    /** True while either track's analysis is still in flight (queued or running). */
    fun analysisInFlight(outId: String, inId: String): Boolean = analysisRunningFor(outId) || analysisRunningFor(inId)

    private fun analysisWaitShouldExtend(gen: Long, request: PrepRequest): Boolean {
        if (released || generation.get() != gen) return false
        val outUsable = analysisFor(request.outTrack.id).isUsable
        val inUsable = analysisFor(request.inTrack.id).isUsable
        val outDurSec = request.outTrack.durationSec.takeIf { it.isFinite() && it > 1.0 }
            ?: analysisFor(request.outTrack.id).duration
        val livePosSec = positionSecProvider().coerceAtLeast(request.positionSec)
        val runwayMs = ((outDurSec - livePosSec) * 1000.0).roundToLong()
        val extend = analysisWaitShouldContinue(
            outUsable = outUsable,
            inUsable = inUsable,
            outRunning = analysisRunningFor(request.outTrack.id),
            inRunning = analysisRunningFor(request.inTrack.id),
            runwayMs = runwayMs,
        )
        telemetryEvent(
            "mix.prep.analysis_wait",
            mapOf(
                "generation" to gen, "extended" to extend, "outUsable" to outUsable, "inUsable" to inUsable,
                "runwayMs" to runwayMs, "waitedMs" to (nowMs() - generationStartedElapsedMs).coerceAtLeast(0L),
            ),
        )
        return extend
    }

    private fun scheduleAnalysisWait(gen: Long, request: PrepRequest, stage: AnalysisWaitStage) {
        synchronized(analysisWaitLock) {
            if (released || generation.get() != gen || analysisWaitStage == stage) return
            analysisWaitJob?.cancel()
            analysisWaitStage = stage
            val waitForFull = stage == AnalysisWaitStage.FULL_STRUCTURE
            val waitMs = if (waitForFull) clampedFullStructureWaitMs() else analysisWaitTimeoutMs.coerceAtLeast(1L)
            analysisWaitJob = scope.launch(if (waitForFull) mainDispatcher else Dispatchers.Default) {
                delay(waitMs)
                val timer = coroutineContext[Job]
                runCatching {
                    executor.execute {
                        synchronized(analysisWaitLock) {
                            val cur = _state.value
                            if (released || generation.get() != gen || analysisWaitJob !== timer ||
                                cur?.generation != gen || cur.state != PrepState.ANALYZING || cur.plan != null
                            ) return@execute
                            analysisWaitJob = null
                            analysisWaitStage = null
                            if (waitForFull) fullStructureWaitTimedOutGen.set(gen)
                        }
                        if (waitForFull) {
                            refineSafely(gen, request)
                        } else if (analysisFor(request.outTrack.id).isUsable && analysisFor(request.inTrack.id).isUsable) {
                            // The analysis landed as the timer fired: plan with it, never abandon on it.
                            refineSafely(gen, request)
                        } else if (analysisWaitShouldExtend(gen, request)) {
                            // Still progressing with runway left: keep waiting instead of abandoning a pair
                            // whose analysis is about to land. The reducer's planless deadline and the
                            // near-end yield remain the only deadlines; this timer is not a second one.
                            scheduleAnalysisWait(gen, request, stage)
                        } else {
                            abandonPreparation(
                                gen, request, RefusalReason.WAITING_ON_ANALYSIS,
                                "analysis_wait_timeout", FailureKind.ANALYSIS_ERROR,
                                onlyWhileAnalyzing = true,
                                keepAnalysis = true,
                            )
                        }
                    }
                }.onFailure {
                    abandonPreparation(gen, request, RefusalReason.WAITING_ON_ANALYSIS, "prep_executor_unavailable", FailureKind.ANALYSIS_ERROR)
                }
            }
        }
    }

    private fun refineOnAnalysisUpdate(targetGen: Long, request: PrepRequest) {
        val cur = _state.value ?: return
        if (cur.generation != targetGen || cur.state in ACTIVE_EXECUTION_STATES) return
        if (cur.outId != request.outTrack.id || cur.inId != request.inTrack.id) return

        if (cur.state == PrepState.IDLE) {
            requestReplanOnAnalysisUpgrade(targetGen, request)
            return
        }
        if (!awaitThermalBudget(targetGen)) {
            abandonPreparation(targetGen, request, RefusalReason.THERMAL_THROTTLED, "prep_thermal_throttled")
            return
        }

        val rawOut = analysisFor(request.outTrack.id)
        val rawIn = analysisFor(request.inTrack.id)
        mixExecutor?.dispatch(MixEvent.AnalysisReady(request.outTrack.id, analysisLevelOf(rawOut), targetGen, rawOut.isUsable))
        mixExecutor?.dispatch(MixEvent.AnalysisReady(request.inTrack.id, analysisLevelOf(rawIn), targetGen, rawIn.isUsable))

        if (cur.state == PrepState.ANALYZING && cur.plan == null) {
            if ((rawOut.isUsable && rawIn.isUsable) || request.preferStraight) {
                if (shouldWaitForFullStructure(rawOut, rawIn, request, targetGen)) {
                    scheduleAnalysisWait(targetGen, request, AnalysisWaitStage.FULL_STRUCTURE)
                    return
                }
                cancelAnalysisWait(targetGen)
                val liveRequest = request.copy(positionSec = positionSecProvider().coerceAtLeast(request.positionSec))
                val frozenRequest = freezeAutoEnergy(targetGen, liveRequest, rawOut, rawIn) ?: return
                stemWindowPlanner.planDecodeAndLaunchStems(
                    gen = targetGen,
                    request = frozenRequest,
                    initialTimings = cur.timings.copy(level = frozenRequest.djLevel.name),
                    rawOut = rawOut,
                    rawIn = rawIn,
                    reuseFrom = cur,
                )
            } else {
                val outTermFail = rawOut.status == TrackAnalysis.STATUS_READY && !rawOut.isUsable && !analysisRunningFor(request.outTrack.id)
                val inTermFail = rawIn.status == TrackAnalysis.STATUS_READY && !rawIn.isUsable && !analysisRunningFor(request.inTrack.id)
                if (outTermFail || inTermFail) {
                    publishIfCurrent(targetGen) { s ->
                        s.copy(
                            state = PrepState.IDLE,
                            outAnalysis = rawOut,
                            inAnalysis = rawIn,
                            analysisSignature = analysisSignature(rawOut, rawIn),
                            lastRefusalReason = RefusalReason.WAITING_ON_ANALYSIS,
                            timings = s.timings.copy(fallbackReason = "analysis-unavailable"),
                        )
                    }
                    abandonPreparation(targetGen, request, RefusalReason.WAITING_ON_ANALYSIS, "analysis-unavailable", FailureKind.ANALYSIS_ERROR)
                } else {
                    scheduleAnalysisWait(targetGen, request, AnalysisWaitStage.USABLE)
                }
            }
            return
        }

        val sig = analysisSignature(rawOut, rawIn)
        val outMap = if (rawOut.isUsable) songMapFor(request.outTrack.id, rawOut) else cur.outSongMap
        val inMap = if (rawIn.isUsable) songMapFor(request.inTrack.id, rawIn) else cur.inSongMap
        if (sig == cur.analysisSignature &&
            songMapsEquivalent(outMap, cur.outSongMap) &&
            songMapsEquivalent(inMap, cur.inSongMap)
        ) return
        if (!rawOut.isUsable || !rawIn.isUsable) return

        val upgradedToFull =
            (cur.outAnalysis?.isComplete != true && rawOut.isComplete) ||
                (cur.inAnalysis?.isComplete != true && rawIn.isComplete)
        val outA = rawOut.copy(duration = request.outTrack.durationSec.takeIf { it.isFinite() && it > 1.0 } ?: rawOut.duration)
        val inA = rawIn.copy(duration = request.inTrack.durationSec.takeIf { it.isFinite() && it > 1.0 } ?: rawIn.duration)
        val outDur = request.outTrack.durationSec.takeIf { it.isFinite() && it > 1.0 } ?: outA.duration
        val inDur = request.inTrack.durationSec.takeIf { it.isFinite() && it > 1.0 } ?: inA.duration
        val baseLiveReq = request.copy(positionSec = positionSecProvider().coerceAtLeast(request.positionSec))
        val liveReq = if (upgradedToFull && baseLiveReq.energyMode == MixEnergyMode.AUTO) {
            reResolveAutoEnergy(targetGen, baseLiveReq, outA, inA, outMap, inMap) ?: baseLiveReq
        } else baseLiveReq
        val livePosMs = (liveReq.positionSec * 1000.0).roundToLong().coerceAtLeast(0L)

        val outV3 = toV3ForPlanner(liveReq.outTrack.id, outA, PhraseMaps.get(liveReq.outTrack.id), outMap, outDur)
        val inV3 = toV3ForPlanner(liveReq.inTrack.id, inA, PhraseMaps.get(liveReq.inTrack.id), inMap, inDur)
        val refinedOutcome = PairPlanner.plan(
            PlannerRequest(
                generation = targetGen,
                outTrack = outV3,
                inTrack = inV3,
                outTitle = liveReq.outTrack.title,
                inTitle = liveReq.inTrack.title,
                djLevel = toCoreDjLevel(liveReq.djLevel),
                mixEnergy = liveReq.mixEnergy,
                positionMs = livePosMs,
                minExitMs = liveReq.minExitMs,
                recentRecipeIds = recentRecipeIdsSnapshot(targetGen),
                transitionsSinceLastAbrupt = currentTransitionsSinceLastAbrupt(),
                excludedRecipeIds = liveReq.excludedRecipeIds + liveReq.excludedRecipes.map { it.code },
                preferNoStemVariant = !liveStemsExpected(liveReq),
                stemsExpected = liveStemsExpected(liveReq),
                stemReadiness = stemReadinessFor(liveReq, cur),
                tasteWeights = plannerWeightsFor(liveReq.outTrack.id, outA, liveReq.inTrack.id, inA),
                tasteShape = plannerTasteShape(),
                lyricsOut = liveReq.lyricsOut.toCoreLyricSpans(),
                lyricsIn = liveReq.lyricsIn.toCoreLyricSpans(),
                upcomingTracks = liveReq.upcomingTracks,
            ),
        )
        val oldV1 = cur.transitionPlanV1
        val refinedV1 = when (val verdict = refinedOutcome) {
            is MixVerdict.Planned -> verdict.plan
            is MixVerdict.Floor -> verdict.plan
            is MixVerdict.AbstainGapless -> null
            is MixVerdict.ThermalDeferred -> null
        }
        val barMs = (oldV1?.barDurationMs ?: refinedV1?.barDurationMs ?: (barSeconds(outA.bpm, 0.5) * 1000.0).roundToLong())
            .coerceAtLeast(500L)
        val oldExitMs = oldV1?.frozenExitMs ?: (cur.plannedWindowStartSec * 1000.0).roundToLong()
        val oldEntryMs = oldV1?.frozenEntryMs ?: (cur.entryCueSec * 1000.0).roundToLong()
        val shiftedGeBar = refinedV1 != null &&
            (abs(refinedV1.frozenExitMs - oldExitMs) >= barMs || abs(refinedV1.frozenEntryMs - oldEntryMs) >= barMs)
        val reqInvalidated = refinedV1 != null && oldV1 != null &&
            (oldV1.requiredStems != refinedV1.requiredStems && cur.state == PrepState.PREPARED &&
                ((cur.script?.outUsesStems == true && cur.outStems == null) ||
                    (cur.script?.inUsesStems == true && cur.inStems == null)))

        fun refreshAnalysis() {
            publishIfCurrent(targetGen) { s ->
                if (s.transitionPlanV1?.planId != oldV1?.planId || s.state in ACTIVE_EXECUTION_STATES) s else s.copy(
                    outAnalysis = outA,
                    inAnalysis = inA,
                    outSongMap = outMap,
                    inSongMap = inMap,
                    analysisSignature = sig,
                )
            }
        }

        val recipeUpgraded = upgradedToFull && refinedV1 != null && oldV1 != null && refinedV1.recipeId != oldV1.recipeId
        if (!shiftedGeBar && !reqInvalidated && !recipeUpgraded) {
            refreshAnalysis()
            return
        }

        val execution = mixExecutor
        when (val machineState = execution?.currentState()) {
            is MixState.Ready -> {
                if (upgradedToFull && machineState.plan.planId == oldV1?.planId &&
                    livePosMs < MixMachine.fullUpgradeDeadlineMs(machineState.plan, refinedV1)
                ) {
                    reprepareReadyPair(execution, machineState, cur, liveReq, rawOut, rawIn)
                } else {
                    refreshAnalysis()
                }
            }
            null, is MixState.Preparing, is MixState.Moved -> {
                cancelPcmRetry(targetGen)
                stemWindowPlanner.planDecodeAndLaunchStems(
                    gen = targetGen,
                    request = liveReq,
                    initialTimings = cur.timings,
                    rawOut = rawOut,
                    rawIn = rawIn,
                    reuseFrom = cur,
                )
            }
            else -> refreshAnalysis()
        }
    }

    private fun requestReplanOnAnalysisUpgrade(targetGen: Long, request: PrepRequest) {
        val execution = mixExecutor ?: return
        // StartPrepare touches the live player. Serialize admission with skip/seek/Classic start.
        scope.launch(mainDispatcher) {
            val current = _state.value ?: return@launch
            if (released || current.generation != targetGen || current.state != PrepState.IDLE ||
                current.transitionPlanV1 != null || request.machineGeneration != targetGen ||
                (activeRequest !== request && refusedRequest !== request)
            ) return@launch
            val out = analysisFor(request.outTrack.id)
            val into = analysisFor(request.inTrack.id)
            if (!out.isUsable || !into.isUsable) return@launch
            val durationSec = request.outTrack.durationSec.takeIf { it.isFinite() && it > 1.0 } ?: out.duration
            if (!durationSec.isFinite() || durationSec <= 0.0) return@launch
            val exitSec = (out.mixOutTime.takeIf { it.isFinite() && it > 0.0 }
                ?: out.outroStartTime.takeIf { it.isFinite() && it > 0.0 } ?: durationSec).coerceAtMost(durationSec)
            execution.dispatch(MixEvent.AnalysisUpgradeAvailable(
                pair = com.music.bitchord.djmix.core.machine.PairKey(request.outTrack.id, request.inTrack.id, request.occurrenceToken),
                generation = targetGen,
                outLevel = analysisLevelOf(out), inLevel = analysisLevelOf(into),
                positionMs = (positionSecProvider().coerceAtLeast(request.positionSec) * 1000.0).roundToLong(),
                exitMs = (exitSec * 1000.0).roundToLong(),
                barDurationMs = (barSeconds(out.bpm, 0.5) * 1000.0).roundToLong().coerceAtLeast(500L),
            ))
        }
    }

    /** Re-evaluates AUTO energy once FULL analysis lands so HEAD_TAIL uncertain_club_cap can upgrade cleanly. */
    private fun reResolveAutoEnergy(
        gen: Long,
        request: PrepRequest,
        out: TrackAnalysis,
        into: TrackAnalysis,
        outMap: SongMap?,
        inMap: SongMap?,
    ): PrepRequest? {
        if (released || generation.get() != gen || request.energyMode != MixEnergyMode.AUTO) return null
        val outV3 = toV3ForPlanner(request.outTrack.id, out, PhraseMaps.get(request.outTrack.id), outMap, request.outTrack.durationSec)
        val inV3 = toV3ForPlanner(request.inTrack.id, into, PhraseMaps.get(request.inTrack.id), inMap, request.inTrack.durationSec)
        val probe = when (val verdict = PairPlanner.plan(PlannerRequest(
            generation = gen, outTrack = outV3, inTrack = inV3,
            djLevel = com.music.bitchord.djmix.core.contracts.DjLevel.CLUB, mixEnergy = 50,
            positionMs = (request.positionSec * 1000.0).roundToLong(), minExitMs = request.minExitMs,
            preferNoStemVariant = true,
            excludedRecipeIds = request.excludedRecipeIds + request.excludedRecipes.map { it.code },
        ))) {
            is MixVerdict.Planned -> verdict.plan
            is MixVerdict.Floor -> verdict.plan
            is MixVerdict.AbstainGapless -> null
            is MixVerdict.ThermalDeferred -> null
        }
        val exitSec = probe?.frozenExitMs?.div(1000.0)
            ?: out.mixOutTime.takeIf { it.isFinite() && it > 0.0 }
            ?: out.outroStartTime.takeIf { it.isFinite() && it > 0.0 }
            ?: (out.duration - 16.0).coerceAtLeast(request.positionSec)
        val entrySec = probe?.frozenEntryMs?.div(1000.0)
            ?: into.recommendedCueInMs.takeIf { it > 0L }?.div(1000.0)
            ?: into.mixInTime.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val decision = deriveAutoMixEnergy(
            autoEnergyEvidence(out, outMap, exitSec, request.outTrack.genre),
            autoEnergyEvidence(into, inMap, entrySec, request.inTrack.genre),
        )
        val resolved = request.copy(
            mixEnergy = decision.energy,
            djLevel = DjLevel.valueOf(legacyLevelForEnergy(decision.energy).name),
            autoEnergyDecision = decision,
        )
        if (resolved.mixEnergy != request.mixEnergy || resolved.djLevel != request.djLevel) {
            if (activeGeneration == gen) activeRequest = resolved
            telemetryEvent("mix.energy.resolved", mapOf(
                "generation" to gen, "mode" to "AUTO_UPGRADE",
                "mixEnergy" to decision.energy, "signals" to decision.signals,
                "exitSec" to exitSec, "entrySec" to entrySec,
                "outGenre" to request.outTrack.genre, "inGenre" to request.inTrack.genre,
            ))
        }
        return resolved
    }

    private fun reprepareReadyPair(
        execution: MixExecutor,
        ready: MixState.Ready,
        current: PreparedPair,
        request: PrepRequest,
        rawOut: TrackAnalysis,
        rawIn: TrackAnalysis,
    ) {
        val gen = current.generation
        if (!memorySufficientForShadowUpgrade()) {
            telemetryEvent("mix.upgrade.result", mapOf(
                "generation" to gen, "fromPlanId" to ready.plan.planId,
                "accepted" to false, "reason" to "low_memory",
            ))
            return
        }
        val shadow = AtomicReference(current)
        val shadowJob = Job(scope.coroutineContext[Job])
        val shadowScope = CoroutineScope(scope.coroutineContext + shadowJob)
        val finished = CountDownLatch(1)
        shadowJob.invokeOnCompletion { finished.countDown() }
        val timeoutNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SHADOW_PREP_TIMEOUT_MS)
        var upgradeDeadlineMs = Long.MAX_VALUE
        var selectRefusal: String? = null
        fun livePositionMs(): Long = (positionSecProvider().coerceAtLeast(request.positionSec) * 1000.0).roundToLong()
        val currentHoldsStems =
            current.outStems != null || current.inStems != null ||
                (current.preparedSession != null && !current.preparedSessionNoStem &&
                    (current.transitionPlanV1?.requiredStems?.isNotEmpty() == true || current.timings.stems > 0))
        val currentStemBytes =
            (current.outStems?.byteSize ?: 0L) + (current.inStems?.byteSize ?: 0L)
        fun shouldSkipStems(): Boolean =
            (thermalStatus() ?: 0) >= PowerManager.THERMAL_STATUS_MODERATE ||
                currentStemBytes >= MAX_CONCURRENT_SHADOW_STEM_BYTES / 2L ||
                !memorySufficientForShadowUpgrade()

        val replacementHost = object : StemWindowHost by stemWindowHost {
            override val scope: CoroutineScope = shadowScope
            override fun mixExecutor(): MixExecutor? = null
            override fun canUseStems(): Boolean = (currentHoldsStems || !shouldSkipStems()) && stemWindowHost.canUseStems()
            override fun separateStems(
                trackId: String,
                left: FloatArray,
                right: FloatArray,
                sampleRate: Int,
                regionStartSec: Double,
                shouldAbort: () -> Boolean,
            ): StemSet? = if (shouldSkipStems()) null else stemWindowHost.separateStems(
                trackId, left, right, sampleRate, regionStartSec, shouldAbort,
            )
            override fun onArtworkPrefetch(item: MediaItem) = Unit
            override fun prepareRendererIfCurrent(gen: Long, useNoStemVariant: Boolean) = Unit

            override fun schedulePcmRetry(
                gen: Long,
                request: PrepRequest,
                reason: String,
                nextAttempt: Int,
                delayMs: Long,
            ): Boolean = false

            override fun publishIfCurrent(gen: Long, transform: (PreparedPair) -> PreparedPair) {
                if (isAborted(gen)) return
                val pair = shadow.updateAndGet(transform)
                if (pair.state == PrepState.IDLE || pair.state == PrepState.PREPARED) finished.countDown()
            }

            override fun selectPlan(input: PlanInput): SelectedPlan? {
                val selected = stemWindowHost.selectPlan(input)
                val candidate = selected?.transitionPlanV1 ?: run { selectRefusal = "no_candidate"; return null }
                val recipe = selected.frozenRecipe
                val flags = retainedMixOwner?.flagsSnapshot() ?: DjmixServices.processFlagsSnapshot()
                selectRefusal = when {
                    selected.plan == null || recipe?.id != candidate.recipeId -> "plan_unresolved"
                    candidate.generation != gen || candidate.outTrackId != current.outId ||
                        candidate.inTrackId != current.inId -> "pair_mismatch"
                    candidate.planId == ready.plan.planId -> "same_plan"
                    candidate.recipeId in ready.excludedRecipeIds -> "recipe_excluded"
                    flags.executionRefusal(candidate, recipe) != null -> "execution_refused"
                    else -> null
                }
                if (selectRefusal != null) return null
                upgradeDeadlineMs = MixMachine.fullUpgradeDeadlineMs(ready.plan, candidate)
                return selected
            }

            override fun resolveTransitionPlanV1(
                selected: SelectedPlan,
                request: PrepRequest,
                gen: Long,
                outA: TrackAnalysis,
                inA: TrackAnalysis,
                script: ChoreoScript?,
            ): TransitionPlanV1? = selected.transitionPlanV1

            override fun isAborted(gen: Long): Boolean {
                val live = _state.value
                val sameReadyPlan = live != null && live.generation == gen &&
                    live.transitionPlanV1?.planId == ready.plan.planId
                if (stemWindowHost.isAborted(gen) || shadowJob.isCancelled || !sameReadyPlan ||
                    System.nanoTime() >= timeoutNanos || livePositionMs() >= upgradeDeadlineMs
                ) return true
                val state = execution.currentState()
                return state !is MixState.Ready || state.generation != gen || state.plan.planId != ready.plan.planId
            }
        }

        var shadowSession: LoopMixSession? = null
        var staged: PreparedPair? = null
        var replacedState: PreparedPair = current
        var accepted = false
        var dropReason = "unknown"
        var shadowPlanId: String? = null
        try {
            StemWindowPlanner(replacementHost).planDecodeAndLaunchStems(
                gen = gen,
                request = request.copy(preferNoStemVariant = request.preferNoStemVariant || (!currentHoldsStems && shouldSkipStems())),
                initialTimings = current.timings,
                rawOut = rawOut,
                rawIn = rawIn,
                reuseFrom = current,
            )
            // A child finishing without a terminal publication also releases the wait.
            shadowJob.complete()
            val remainingMs = minOf(
                upgradeDeadlineMs - livePositionMs(),
                TimeUnit.NANOSECONDS.toMillis(timeoutNanos - System.nanoTime()),
            ).coerceAtLeast(0L)
            if (!finished.await(remainingMs, TimeUnit.MILLISECONDS)) { dropReason = "timeout"; return }
            if (replacementHost.isAborted(gen)) { dropReason = "aborted_after_wait"; return }
            val built = shadow.get().takeIf { it.state == PrepState.PREPARED && it !== current }
                ?: run {
                    dropReason = "not_prepared:${shadow.get().state}" + (selectRefusal?.let { ":$it" } ?: "")
                    return
                }
            var shadowPlan = built.transitionPlanV1 ?: run { dropReason = "no_plan"; return }
            shadowPlanId = shadowPlan.planId
            val builder = customShadowSessionBuilder
            val buildStartedMs = nowMs()
            val session = when {
                builder != null -> builder(built, built.useNoStemVariant) ?: run { dropReason = "custom_builder_null"; return }
                LoopMixRenderer.available || current.preparedSession != null ->
                    sessionManager.buildShadowSession(built, built.useNoStemVariant,
                        shouldAbort = { replacementHost.isAborted(gen) }) ?: run { dropReason = "shadow_session_null"; return }
                else -> null
            }
            shadowSession = session
            shadowPlan = session?.acousticVerifiedPlan ?: shadowPlan
            shadowPlanId = shadowPlan.planId
            if (session != null && (session === current.preparedSession || session.planId != shadowPlan.planId ||
                    session.preparationGeneration != gen || session.outId != built.outId || session.inId != built.inId ||
                    session.sampleRate != built.sampleRate)
            ) { dropReason = "session_mismatch"; return }
            val usedNoStem = built.useNoStemVariant || session?.canonicalNoStemVariant == true
            if (usedNoStem && !shadowPlan.hasNoStemVariant) { dropReason = "no_stem_variant_unsupported"; return }
            if (currentHoldsStems && (usedNoStem || shadowPlan.requiredStems.isEmpty())) { dropReason = "stem_downgrade_blocked"; return }
            val upgraded = if (session == null) built else {
                val prepared = built.withPreparedSession(session, usedNoStem)
                prepared.copy(
                    useNoStemVariant = usedNoStem,
                    timings = prepared.timings.copy(buildMs = (nowMs() - buildStartedMs).coerceAtLeast(0L)),
                )
            }
            if (replacementHost.isAborted(gen)) { dropReason = "aborted_before_publication"; return }
            val event = MixEvent.PlanUpgradeReady(ready.plan.planId, shadowPlan, gen, usedNoStem,
                variantRevision = upgraded.variantRevision)
            accepted = execution.publishPlanIfAccepted(event) {
                // The reducer has accepted this replacement and ticks remain serialized until
                // its prepared inputs are visible. Never stage an unaccepted second plan.
                publishIfCurrent(gen) { latest ->
                    replacedState = latest
                    staged = upgraded
                    upgraded
                }
            }
            if (accepted) {
                dropReason = "accepted"
                recordAcceptedStemWindows(upgraded)
                retainAcceptedPair(upgraded)
            } else {
                dropReason = "machine_rejected"
            }
        } catch (error: InterruptedException) {
            dropReason = "interrupted"
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            dropReason = "exception:${error::class.java.simpleName}"
            Log.w("BitChordMix", "Ready upgrade preparation failed", error)
        } finally {
            shadowJob.cancel()
            telemetryEvent("mix.upgrade.result", mapOf(
                "generation" to gen,
                "fromPlanId" to ready.plan.planId,
                "toPlanId" to (shadowPlanId ?: ""),
                "accepted" to accepted,
                "reason" to dropReason,
            ))
            if (accepted) {
                sessionManager.closeSessionAsync(replacedState.preparedSession)
            } else {
                staged?.let { _state.compareAndSet(it, replacedState) }
                if (shadowSession !== replacedState.preparedSession) sessionManager.closeSessionAsync(shadowSession)
            }
        }
    }

    private fun stageLateStems(execution: MixExecutor, ready: MixState.Ready, current: PreparedPair, request: PrepRequest): String {
        fun positionMs() = (positionSecProvider().coerceAtLeast(request.positionSec) * 1000.0).roundToLong()
        if (!execution.canStageCachedHero(ready, positionMs())) return "hero_unavailable"
        if (current.outPcmVersion != pcmAssetVersion(request.outTrack) ||
            current.inPcmVersion != pcmAssetVersion(request.inTrack)) return "asset_changed"
        val staged = StemWindowPlanner.attachFrozenCache(current, ::lookupExactStems) ?: return "same_plan_stems_incomplete"
        val required = ready.plan.requiredStems.size
        val accepted = execution.publishCachedHeroIfAccepted(MixEvent.StemsReady(
            planId = ready.plan.planId, generation = ready.generation,
            stemsCompleted = required, stemsRequired = required, variantRevision = ready.variantRevision,
            cacheArrivalPositionMs = positionMs(),
        )) { acceptedRevision ->
            // Tick/arm and renderer requests share the executor monitor. The dry session and
            // all its geometry stay put; only validated inputs for the optional hero are attached.
            !released && generation.get() == ready.generation && activeRequest === request &&
                _state.compareAndSet(current, staged.copy(variantRevision = acceptedRevision))
        }
        return if (accepted) "hero_stems_staged" else "hero_unavailable"
    }

    /** At SEVERE allow only the already-admitted dry recovery to finish on retained PCM. */
    private fun mayRecoverAtSevere(gen: Long): Boolean =
        !released && generation.get() == gen && activeRequest?.stemRecoveryFrom != null &&
            thermalStatus() == android.os.PowerManager.THERMAL_STATUS_SEVERE

    /** Refuse new work promptly; waiting for cooling has no finite prep deadline. */
    private fun awaitThermalBudget(gen: Long): Boolean =
        !released && generation.get() == gen && !Thread.currentThread().isInterrupted &&
            !PrepThermalGate.shouldPause(thermalStatus())

    private fun resolveTransitionPlanV1(
        selected: SelectedPlan,
        request: PrepRequest,
        gen: Long,
        outA: TrackAnalysis,
        inA: TrackAnalysis,
        script: ChoreoScript?,
    ): TransitionPlanV1? {
        selected.transitionPlanV1?.let { return it }
        val plan = selected.plan
        val outBpm = outA.bpm.takeIf { it.isFinite() && it > 1.0 } ?: plan?.out?.bpm?.takeIf { it > 1.0 } ?: 120.0
        val barMs = (barSeconds(outBpm, plan?.out?.beatSec ?: 0.5) * 1000.0).roundToLong().coerceAtLeast(500L)
        val exitMs = ((plan?.out?.loopStart ?: selected.exitWindowSec?.start ?: 0.0) * 1000.0).roundToLong().coerceAtLeast(0L)
        val entryMs = ((plan?.inn?.loopStart ?: selected.entryCueSec ?: 0.0) * 1000.0).roundToLong().coerceAtLeast(0L)
        val overlapMs = if (plan != null) {
            (LoopMix.Clock(plan).releaseAt * 1000.0).roundToLong().coerceAtLeast(1L)
        } else {
            val w = selected.exitWindowSec ?: return null
            ((w.endInclusive - w.start) * 1000.0).roundToLong().coerceAtLeast(1L)
        }
        val geom = when {
            plan == null -> TransitionGeometry.STRAIGHT
            plan.outLoops || plan.inLoops -> TransitionGeometry.LOOP
            selected.straightRateMode == null -> TransitionGeometry.BRIDGE
            else -> TransitionGeometry.STRAIGHT
        }
        val recipeCode = script?.recipeId?.takeIf { it.isNotBlank() }
            ?: selected.previewScript?.recipeId?.takeIf { it.isNotBlank() }
            ?: selected.v2Prep?.forcedRecipe?.code
            ?: "S1"
        val recipeName = script?.recipeName?.takeIf { it.isNotBlank() }
            ?: selected.previewScript?.recipeName?.takeIf { it.isNotBlank() }
            ?: selected.v2Prep?.forcedRecipe?.displayName
            ?: "Smooth blend"
        val catalogEntry = BuiltInRecipeCatalog.byId(recipeCode)
        return TransitionPlanV1(
            planId = "plan-$gen-$recipeCode-$exitMs",
            generation = gen,
            outTrackId = request.outTrack.id,
            inTrackId = request.inTrack.id,
            outTitle = request.outTrack.title,
            inTitle = request.inTrack.title,
            djLevel = toCoreDjLevel(request.djLevel),
            mixEnergy = request.mixEnergy,
            geometry = geom,
            frozenExitMs = exitMs,
            frozenEntryMs = entryMs,
            swapDownbeatMs = exitMs + overlapMs / 2L,
            overlapDurationMs = overlapMs,
            barDurationMs = barMs,
            recipeId = recipeCode,
            recipeName = recipeName,
            requiredStems = catalogEntry?.requiredStems ?: emptySet(),
            hasNoStemVariant = catalogEntry?.hasNoStemVariant ?: true,
        )
    }

    private fun withRetainedPortfolio(pair: PreparedPair): PreparedPair {
        if (pair.state == PrepState.IDLE || pair.state == PrepState.DONE) return pair
        if (pair.energyMode == MixEnergyMode.AUTO && pair.autoEnergyDecision == null) return pair
        val retained = retainedPortfolio.get().filter { it.outTrackId == pair.outId && it.inTrackId == pair.inId && it.mixEnergy == pair.mixEnergy }
        if (retained.isEmpty() || pair.portfolioCandidates.size >= retained.size) return pair
        val cursor = retainedCursor.get().let { if (retained.isEmpty()) 0 else it.coerceIn(0, retained.lastIndex) }
        val pinned = retained.firstOrNull { it.recipeId == pinnedRecipeId.get() }
        return pair.copy(
            portfolioCandidates = retained,
            portfolioCursor = cursor,
            transitionPlanV1 = pair.transitionPlanV1 ?: pinned,
        )
    }

    /**
     * The floor follows publication, never trails it: a reader who can see a non-pending state
     * (IDLE after abandon, PREPARED) must never also see that generation's floor still reserved.
     * StateFlow publishes the value before waking its collectors, so releasing in the collector
     * alone leaves that window open to any concurrent reader. Release (generation-guarded)
     * before the CAS instead; the collector remains as a backstop.
     */
    private fun releaseFloorBeforePublish(next: PreparedPair) {
        if (next.state !in FLOOR_PENDING_STATES) PrepPriority.releaseFloor(this, next.generation)
    }

    /**
     * Undoes [releaseFloorBeforePublish] when a concurrent publish won the CAS and the state is
     * still pending. Reserve first, then re-read the state, and never overwrite a newer
     * generation's hold: between a check and an unconditional reserve, a newer trigger or a
     * same-generation terminal publish can interleave, resurrecting this stale generation — the
     * newer generation's guarded release would then miss the held entry and leak the floor
     * until expiry. Reserve-then-re-read closes that window together with the post-publish
     * release at each funnel: a reserve landing before the terminal publish is removed by that
     * publisher's post-publish release, and one landing after fails this re-read and is removed
     * here (guarded, so a newer hold is untouched).
     */
    private fun restoreFloorAfterFailedPublish(gen: Long) {
        PrepPriority.reserveFloorIfNotStale(this, gen)
        val winner = _state.value
        if (winner != null && winner.state in FLOOR_PENDING_STATES) {
            PrepPriority.reserveFloorIfNotStale(this, winner.generation)
        } else {
            PrepPriority.releaseFloor(this, gen)
        }
    }

    private fun publishIfCurrent(gen: Long, transform: (PreparedPair) -> PreparedPair) {
        while (true) {
            if (released || generation.get() != gen) return
            val cur = _state.value ?: return
            if (cur.generation != gen) return
            val next = withRetainedPortfolio(transform(cur))
            releaseFloorBeforePublish(next)
            if (_state.compareAndSet(cur, next)) {
                if (next.state !in FLOOR_PENDING_STATES) PrepPriority.releaseFloor(this, next.generation)
                if (cur.performanceStamp() != next.performanceStamp()) {
                    sessionManager.cancelObsoleteBuilds(next.performanceStamp())
                    if (cur.preparedSession !== next.preparedSession) sessionManager.closeSessionAsync(cur.preparedSession)
                    if (cur.safeSession !== next.safeSession && cur.safeSession !== cur.preparedSession) sessionManager.closeSessionAsync(cur.safeSession)
                }
                retainAcceptedPair(next)
                warmVerifiedPortfolio(next)
                return
            }
            if (next.state !in FLOOR_PENDING_STATES) restoreFloorAfterFailedPublish(gen)
        }
    }

    private fun publishInspectorSnapshot(pair: PreparedPair?, effectiveLearningEnabled: Boolean = inspectorLearningEnabled.value) {
        AppSettings.automixEffectiveEnergy.value = pair?.takeIf { !released &&
            (it.energyMode == MixEnergyMode.MANUAL || it.autoEnergyDecision != null) }?.mixEnergy
        if (AppSettings.automixEnergyMode.value == MixEnergyMode.AUTO) {
            AppSettings.automixEffectiveEnergy.value?.let { energy ->
                val level = DjLevel.valueOf(legacyLevelForEnergy(energy).name)
                AppSettings.automixDjLevel.value = level
                AutomixV2Choreo.level = level
            }
        }
        MixInspectorFeed.publish(if (released || pair == null) null else InspectorProjection.inspectorSnapshotFor(pair, effectiveLearningEnabled))
    }

    /** Pure Inspector projection, shared with the focused canonical-only regression tests. */
    internal object InspectorProjection {
    internal fun inspectorSnapshotFor(pair: PreparedPair, effectiveLearningEnabled: Boolean): MixInspectorState {
        val planV1 = pair.transitionPlanV1?.takeIf {
            it.generation == pair.generation && it.outTrackId == pair.outId && it.inTrackId == pair.inId
        }
        val hasCanonical = pair.frozenRecipe != null || pair.canonicalScript != null || pair.canonicalNoStemScript != null
        val recipe = pair.frozenRecipe?.takeIf { it.id == planV1?.recipeId }
        val selectedCanonical = if (pair.preparedSessionNoStem || pair.useNoStemVariant) pair.canonicalNoStemScript else pair.canonicalScript
        val canonical = selectedCanonical?.takeIf {
            recipe != null && it.planId == planV1?.planId && it.generation == pair.generation &&
                it.outRegion.trackId == pair.outId && it.inRegion.trackId == pair.inId && it.renderGeometry != null
        }
        // A frozen recipe can be remixed before its renderer script finishes compiling. A supplied
        // script must match the exact frozen identity; stale canonical data never falls back to preview FX.
        val canonicalIdentityValid = planV1 != null && recipe != null && (selectedCanonical == null || canonical != null)
        val script = pair.script?.takeUnless { hasCanonical }?.takeIf {
            it.recipeId.isNotBlank() && (pair.transitionPlanV1 == null || it.recipeId == planV1?.recipeId)
        }
        val timings = pair.timings
        val plannedPath = timings.path.takeIf { it.isNotBlank() }
        val actualPath = if (pair.state.ordinal >= PrepState.PREPARED.ordinal) plannedPath else null
        val candidates = pair.topCandidates.ifEmpty { script?.topCandidates.orEmpty() }
            .take(3)
            .map { candidate ->
                MixInspectorRecipeScore(
                    recipeId = candidate.recipeId.code,
                    recipeName = candidate.recipeName,
                    score = candidate.total,
                    reason = candidate.reason,
                )
            }
            .ifEmpty {
                planV1?.topScores.orEmpty().take(3).map { s ->
                    MixInspectorRecipeScore(
                        recipeId = s.recipeId,
                        recipeName = s.recipeName,
                        score = s.score,
                        reason = s.reason,
                    )
                }
            }
        val effects = when {
            hasCanonical -> canonical?.let(ChoreoScriptBuilder::canonicalFxNames).orEmpty()
            script != null -> (script.outFx.activeFxNames + script.inFx.activeFxNames).distinct()
            else -> emptyList()
        }
        val stemsReady = when {
            pair.state.ordinal >= PrepState.PREPARED.ordinal -> true
            pair.state == PrepState.STEMMING -> false
            else -> null
        }
        val hasPreparedRecipe = if (hasCanonical) canonicalIdentityValid else script != null
        val described = executionDescriptor(pair, planV1)
        val remixReady = pair.state == PrepState.PREPARED && hasPreparedRecipe
        val remixUnavailableReason = when {
            remixReady -> null
            pair.state.ordinal >= PrepState.BUILDING.ordinal -> "This transition is already building or playing."
            !hasPreparedRecipe && pair.state == PrepState.PREPARED -> "No matching prepared recipe is available to remix."
            pair.state == PrepState.IDLE -> "There is no prepared transition to remix."
            else -> "Preparation is not ready yet."
        }
        return MixInspectorState(
                generation = pair.generation,
                current = MixInspectorTrack(
                    mediaId = pair.outId,
                    title = pair.outTitle,
                    artist = pair.outArtist,
                ),
                next = MixInspectorTrack(
                    mediaId = pair.inId,
                    title = pair.inTitle,
                    artist = pair.inArtist,
                ),
                level = pair.djLevel,
                mixEnergy = planV1?.mixEnergy ?: pair.mixEnergy,
                phase = when (pair.state) {
                    PrepState.IDLE -> MixInspectorPhase.IDLE
                    PrepState.ANALYZING -> MixInspectorPhase.ANALYZING
                    PrepState.PLANNED -> MixInspectorPhase.PLANNED
                    PrepState.STEMMING -> MixInspectorPhase.STEMMING
                    PrepState.PREPARED -> MixInspectorPhase.PREPARED
                    PrepState.BUILDING -> MixInspectorPhase.BUILDING
                    PrepState.ARMED -> MixInspectorPhase.ARMED
                    PrepState.RUNNING -> MixInspectorPhase.RUNNING
                    PrepState.DONE -> MixInspectorPhase.DONE
                },
                plannedPath = plannedPath,
                path = actualPath,
                recipeId = recipe?.id ?: planV1?.recipeId?.takeIf { it.isNotBlank() }
                    ?: script?.recipeId?.takeIf { it.isNotBlank() }
                    ?: pair.v2Prep?.forcedRecipe?.code
                    ?: candidates.firstOrNull()?.recipeId,
                recipeName = recipe?.name ?: planV1?.recipeName?.takeIf { it.isNotBlank() }
                    ?: script?.recipeName?.takeIf { it.isNotBlank() }
                    ?: pair.v2Prep?.forcedRecipe?.displayName
                    ?: candidates.firstOrNull()?.recipeName,
                reason = script?.reason?.takeIf { it.isNotBlank() }
                    ?: planV1?.placementReasons?.firstOrNull(),
                stemsReady = stemsReady,
                stemCount = if (pair.state.ordinal >= PrepState.PREPARED.ordinal) timings.stems else null,
                prepStartMs = timings.prepStartMs.takeIf { it > 0L },
                analysisMs = if (pair.state != PrepState.ANALYZING) timings.analysisMs else null,
                planMs = if (pair.state.ordinal >= PrepState.PLANNED.ordinal && pair.state != PrepState.ANALYZING) timings.planMs else null,
                stemMsOut = if (pair.state.ordinal >= PrepState.STEMMING.ordinal) timings.stemMsOut else null,
                stemMsIn = if (pair.state.ordinal >= PrepState.STEMMING.ordinal) timings.stemMsIn else null,
                preparedLeadSec = if (pair.state.ordinal >= PrepState.PREPARED.ordinal) timings.preparedLeadSec else null,
                buildMs = timings.buildMs.takeIf { it > 0L },
                armLeadMs = timings.armLeadMs.takeIf { it > 0L },
                watchdog = timings.watchdog,
                fxCount = if (hasCanonical) canonical?.let { effects.size } else script?.fxCount,
                effects = effects,
                topCandidates = candidates,
                fallbackReason = timings.fallbackReason.takeIf { it.isNotBlank() },
                remixAvailable = remixReady,
                remixUnavailableReason = remixUnavailableReason,
                tasteAdjustment = inspectorTasteAdjustment(planV1?.tasteAdjustment),
                learningEnabled = effectiveLearningEnabled,
                honestMoveName = described.honestMoveName,
                archetypeFamily = described.archetypeFamily,
                tempoKeyStrategy = described.tempoKeyStrategy,
                engineTierLabel = described.engineTierLabel,
                acousticPassed = described.passedStamps,
                acousticUnavailable = described.unavailableLabels,
                technicalDiagnostics = described.technicalDiagnostics,
                actualDeckOverlapMs = described.facts.overlapMs,
                cleanHandover = described.overlapCopy == "Clean Handover",
                portfolioRecipeIds = pair.portfolioCandidates.map { it.recipeId },
                nativeSessionReady = pair.preparedSession != null && pair.state !in ACTIVE_EXECUTION_STATES &&
                     NativeSessionAdmission.shipSafe(planV1?.acousticVerification),
            )
    }

    }

    /** Never consults SQLite from selection; disabled or unavailable learning is a deterministic baseline. */
    private fun plannerWeightsFor(
        outTrackId: String,
        outAnalysis: TrackAnalysis,
        inTrackId: String,
        inAnalysis: TrackAnalysis,
    ): Map<String, Double> {
        if (released) return emptyMap()
        val outMap = songMapFor(outTrackId, outAnalysis)
        val inMap = songMapFor(inTrackId, inAnalysis)
        val outMode = outMap?.structure?.mode
        val inMode = inMap?.structure?.mode
        val genreClass = outMode?.takeIf { it == inMode }?.name.orEmpty()
        return learningGatedPlannerWeights(inspectorLearningEnabled.value, genreClass, plannerWeightsProvider)
    }

    private fun plannerTasteShape(): List<Double>? {
        if (released || !inspectorLearningEnabled.value) return null
        return plannerTasteShapeProvider()
    }

    companion object {
        /** Refusal reason emitted when thermal throttling defers preparation instead of failing a step. */
        const val THERMAL_DEFERRED_REASON = "thermal_deferred"

        /**
         * Analysis-stage budget for one admitted generation. The reducer's planless deadline
         * (`MixMachineConfig.planlessPrepDeadlineMs`) is what actually terminalizes the generation
         * on the real call path; this constant documents the same 35s bound for callers that build
         * a preparer with an explicit wait.
         */
        /** Background stems start once Song A has played this fraction and the next track is stable. */
        const val EARLY_STEM_PROGRESS = 0.20
        private const val DEFAULT_ANALYSIS_WAIT_MS = 35_000L

        /**
         * Below this much song left (the reducer yields planless prep at 25 s) no native blend can still be
         * prepared and executed, so a wait for analysis stops being worth it.
         */
        internal const val ANALYSIS_WAIT_MIN_RUNWAY_MS = 30_000L

        /**
         * Whether the analysis wait should be extended instead of abandoned: at least one track is still
         * unusable, every unusable track's analysis is demonstrably still in flight, and the song still has
         * runway for a blend. Nothing in flight, or no runway, means the wait is over and the ladder applies.
         */
        internal fun analysisWaitShouldContinue(
            outUsable: Boolean,
            inUsable: Boolean,
            outRunning: Boolean,
            inRunning: Boolean,
            runwayMs: Long,
            minRunwayMs: Long = ANALYSIS_WAIT_MIN_RUNWAY_MS,
        ): Boolean = (!outUsable || !inUsable) &&
            (outUsable || outRunning) && (inUsable || inRunning) &&
            runwayMs > minRunwayMs
        private const val DEFAULT_FULL_PREFERRED_WAIT_MS = 0L
        internal const val PCM_RETRY_DECODE_MARGIN_MS = 250L

        /**
         * Lead still available before the machine's commit point, minus vc107's 250 ms decode margin.
         * Uses [MixMachineConfig.commitLeadMs] for [barDurationMs] rather than a fixed 16 s guess.
         */
        internal fun retryLeadBudgetMs(exitMs: Long, livePosMs: Long, barDurationMs: Long): Long {
            val commitLead = MixMachineConfig.DEFAULT.commitLeadMs(barDurationMs)
            return exitMs - livePosMs - commitLead - PCM_RETRY_DECODE_MARGIN_MS
        }
        private const val SHADOW_PREP_TIMEOUT_MS = 12_000L
        private const val MAX_CONCURRENT_SHADOW_STEM_BYTES = 80L * 1024L * 1024L
        private const val MIN_SHADOW_JAVA_HEAP_HEADROOM_BYTES = 64L * 1024L * 1024L
        private const val RECIPE_HISTORY_CAP = 12
        private const val LOOKAHEAD_MAX_ATTEMPTS = 3
        private const val LOOKAHEAD_RETRY_BASE_MS = 10_000L
        private val ABRUPT_RECIPE_IDS = setOf("F2", "F7", "F9")
        private val COMMITTED_EXECUTION_STATES = setOf(PrepState.ARMED, PrepState.RUNNING)

        /** States before the floor is PREPARED: the span in which stem work must not take the cores. */
        private val FLOOR_PENDING_STATES = setOf(PrepState.ANALYZING, PrepState.PLANNED, PrepState.STEMMING)
        private val ACTIVE_EXECUTION_STATES = setOf(
            PrepState.BUILDING,
            PrepState.ARMED,
            PrepState.RUNNING,
        )

        internal fun defaultShadowMemorySufficient(): Boolean {
            val runtime = Runtime.getRuntime()
            val used = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
            val headroom = runtime.maxMemory() - used
            return headroom >= MIN_SHADOW_JAVA_HEAP_HEADROOM_BYTES
        }

        internal fun newPrepExecutor(): ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread({
                runCatching {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                }
                // The engine must never kill playback. A Throwable escaping a
                // prep task used to reach the process's uncaught-exception
                // handler, which takes the whole app down — that is how a
                // main-thread-only player getter on this thread crashed the app
                // in the field. Nothing here is worth the song.
                runCatching { runnable.run() }.onFailure { error ->
                    android.util.Log.w("BitChordMix", "djmix-prep task failed; playback continues", error)
                }
            }, "djmix-prep").apply { isDaemon = true }
        }

        internal fun newStemExecutor(): ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread({
                runCatching {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                }
                // Stems are optional; a stem failure falls back to the plain
                // crossfade path. It must not take the process with it either.
                runCatching { runnable.run() }.onFailure { error ->
                    android.util.Log.w("BitChordMix", "djmix-stems task failed; playback continues", error)
                }
            }, "djmix-stems").apply { isDaemon = true }
        }

        internal fun toCoreDjLevel(level: DjLevel): CoreDjLevel =
            com.music.bitchord.playback.djmix.toCoreDjLevel(level)

        internal fun analysisLevelOf(analysis: TrackAnalysis): AnalysisLevel =
            com.music.bitchord.playback.djmix.analysisLevelOf(analysis)

        internal fun toV3ForPlanner(
            trackId: String,
            analysis: TrackAnalysis,
            phraseMap: SongMap?,
            songMap: SongMap?,
            fallbackDurationSec: Double,
        ): TrackAnalysisV3 =
            com.music.bitchord.playback.djmix.toV3ForPlanner(trackId, analysis, phraseMap, songMap, fallbackDurationSec)

        internal fun sliceLoopRegion(
            region: LoopRegion?,
            sampleRate: Int,
            fromSec: Double,
            toSec: Double,
        ): LoopRegion? = StemWindowPlanner.sliceLoopRegion(region, sampleRate, fromSec, toSec)

        internal fun sliceStemSet(
            stems: StemSet?,
            fromSec: Double,
            toSec: Double,
        ): StemSet? = StemWindowPlanner.sliceStemSet(stems, fromSec, toSec)

        internal fun barSeconds(bpm: Double, fallbackBeatSec: Double): Double =
            StemWindowPlanner.barSeconds(bpm, fallbackBeatSec)

        internal fun analysisSignature(out: TrackAnalysis, inn: TrackAnalysis): String =
            listOf(out, inn).joinToString("|") {
                // A finished long song keeps quality HEAD; by quality alone it would pass for its own opening.
                "${it.status}:${if (it.isComplete) TrackAnalysis.QUALITY_FULL else it.quality}:${(it.bpm * 10).toInt()}"
            }

        private fun songMapsEquivalent(a: SongMap?, b: SongMap?): Boolean {
            if (a === b) return true
            if (a == null || b == null) return false
            return a.schema == b.schema &&
                a.trackKey == b.trackKey &&
                a.bpm == b.bpm &&
                a.beatsPerBar == b.beatsPerBar &&
                a.downbeats.contentEquals(b.downbeats) &&
                a.gridConfidence == b.gridConfidence &&
                a.tempoStable == b.tempoStable &&
                a.phraseAnchor == b.phraseAnchor &&
                a.phraseLen == b.phraseLen &&
                a.anchors.contentEquals(b.anchors) &&
                a.sections == b.sections &&
                a.sungBars.contentEquals(b.sungBars) &&
                a.vocalEnergy.contentEquals(b.vocalEnergy) &&
                a.firstVocalBar == b.firstVocalBar &&
                a.lastVocalBar == b.lastVocalBar &&
                a.startKind == b.startKind &&
                a.endingKind == b.endingKind &&
                a.contentEndSec == b.contentEndSec &&
                a.drops == b.drops &&
                a.builds == b.builds &&
                a.breakdowns == b.breakdowns &&
                a.chorusRepeats == b.chorusRepeats &&
                a.structureVersion == b.structureVersion
        }

        internal fun paddedWindow(
            coreFrom: Double,
            coreTo: Double,
            padSec: Double,
            trackDurationSec: Double,
            maxRegionSec: Double = AutomixV2Choreo.MAX_STEM_REGION_SEC,
        ): Pair<Double, Double> =
            StemWindowPlanner.paddedWindow(coreFrom, coreTo, padSec, trackDurationSec, maxRegionSec)
    }
}
