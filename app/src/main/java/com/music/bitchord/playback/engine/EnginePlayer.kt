package com.music.bitchord.playback.engine

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.music.bitchord.playback.AudioOutputStatus
import com.music.bitchord.playback.AutomixTelemetry
import com.music.bitchord.djmix.core.contracts.DjLevel as CoreDjLevel
import com.music.bitchord.djmix.core.contracts.MixVerdict
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TelemetryEventType
import com.music.bitchord.djmix.core.contracts.TerminalHandoffState
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.learning.TransitionTasteAttribution
import com.music.bitchord.djmix.core.machine.MixMachine
import com.music.bitchord.djmix.core.machine.MixMachine.EngineStep
import com.music.bitchord.djmix.core.machine.MixMachineConfig
import com.music.bitchord.playback.CrossfadeController
import com.music.bitchord.playback.DirectSourceGate
import com.music.bitchord.playback.audio.DspChain
import com.music.bitchord.playback.djmix.DevOverrides
import com.music.bitchord.playback.djmix.EngineMixReceipt
import com.music.bitchord.playback.djmix.EngineSeekAssets
import com.music.bitchord.playback.djmix.PairPreparer
import com.music.bitchord.playback.djmix.PreparedPair
import com.music.bitchord.playback.djmix.PrepRequest
import com.music.bitchord.playback.djmix.PrepState
import com.music.bitchord.playback.djmix.StemWindowPlanner
import com.music.bitchord.playback.djmix.automixExecutionProvider
import com.music.bitchord.playback.djmix.changesFor
import com.music.bitchord.playback.djmix.diagnostics.TelemetryV3Writer
import com.music.bitchord.playback.smart.automixDspAssistFor
import com.music.bitchord.playback.smart.StemPrepOutcome
import com.music.bitchord.playback.smart.StemToken
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TrackAnalyzer
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlin.math.roundToLong

/** A gapless join trims measured silence only. A beat marker is not a silence measurement. */
internal fun gaplessStartFrame(audibleStart: Double?, frames: Long): Long {
    if (audibleStart == null || !audibleStart.isFinite() || audibleStart <= 0.0) return 0L
    return (audibleStart * 48000).roundToLong().takeIf { it in 0L until frames } ?: 0L
}

/** A provider/probe failure is a tape miss. Don't convert transport cancellation to fallback. */
internal suspend inline fun <T> tapeOrMiss(block: () -> T?): T? = try {
    block()
} catch (e: Exception) {
    // A cancelled loading/staging job must not hand back to Exo. Provider calls can
    // also throw CancellationException independently while our own job is active.
    currentCoroutineContext().ensureActive()
    android.util.Log.w("BitChordEngine", "Tape source unavailable", e)
    null
}

/** A stale analysis alone is not a reason to download the same provisional tape again. */
internal fun Tape.needsCanonicalRestage(hasMatch: (String) -> Boolean): Boolean = !canonical && hasMatch(id)

/** Suspends without holding a worker until DirectSourceGate admits or an analysis update wakes revalidation. */
internal suspend fun awaitTapeGateOrUpdate(
    timeoutMs: Long?,
    awaitGate: suspend () -> Unit,
    awaitUpdate: suspend () -> Unit,
): Boolean {
    val wait: suspend () -> Unit = {
        coroutineScope {
            val gate = launch { awaitGate() }
            val update = launch { awaitUpdate() }
            try {
                select<Unit> {
                    gate.onJoin {}
                    update.onJoin {}
                }
            } finally {
                gate.cancel()
                update.cancel()
            }
        }
    }
    return if (timeoutMs != null) withTimeoutOrNull(timeoutMs) { wait(); true } == true
    else { wait(); true }
}

/**
 * Only genuinely live, gated inputs wait at DirectSourceGate, outside the decode worker.
 * After any wakeup (gate open or source match landing), revalidates staleness and whether
 * the input still needs the gate before entering [runDecode].
 */
internal suspend fun <T> decodeWithGate(
    activeTimeoutMs: Long?,
    aborted: () -> Boolean,
    resolveGateId: suspend () -> String?,
    isAdmitted: (String) -> Boolean,
    awaitOpen: suspend (String) -> Unit,
    awaitUpdate: suspend () -> Unit,
    nowMs: () -> Long,
    runDecode: suspend () -> T?,
): T? {
    val deadline = activeTimeoutMs?.let { nowMs() + it }
    while (true) {
        if (aborted()) return null
        val gateId = resolveGateId()
        if (gateId == null || isAdmitted(gateId)) {
            if (aborted()) return null
            return runDecode()
        }
        val remaining = deadline?.let { it - nowMs() }
        if (remaining != null && remaining <= 0L) return null
        val woke = awaitTapeGateOrUpdate(
            timeoutMs = remaining,
            awaitGate = { awaitOpen(gateId) },
            awaitUpdate = awaitUpdate,
        )
        if (!woke || aborted()) return null
    }
}

/** Main owns the queue. One serial control worker owns native publications, moves and
 * reclamation. Long-running decode and preparation never block that worker. */
@OptIn(UnstableApi::class)
internal class EnginePlayer(
    private val context: Context,
    private val analyzer: TrackAnalyzer,
    private val controller: CrossfadeController,
    private val dsp: DspChain,
    private val telemetry: TelemetryV3Writer?,
    /** Linear loudness-normalization gain for a track: the figure the ExoPlayer path's LoudnessProcessor reads. */
    private val loudness: (String) -> Float,
    private val enabled: () -> Boolean,
    private val needsExoSource: (MediaItem) -> Boolean,
    /** Hand playback back to ExoPlayer at (index, positionMs). The id, if any, is an item whose tape
     * could not be produced, so the service stops offering it to the engine. [failure] is true when the
     * engine itself broke (no active tape, output error), false for an ordinary boundary hand-back
     * (the next track has no tape, the queue ended, a setting the engine cannot honour was turned on);
     * the service counts failures and stops offering the engine after a cluster of them. */
    private val fallback: (Int, Long, String?, Boolean) -> Unit,
    /** The process-wide mix generation counter. The engine draws its generations from it so a retained
     * engine mix is always newer than anything the legacy executor retained before the engine took over. */
    private val nextGeneration: (() -> Long)? = null,
    /** True when the sleep timer asks playback to pause at the end of the current track rather than mix into the next. */
    private val stopAfterTrack: () -> Boolean = { false },
    /** Optional notification that the track finished before a fallback (for REPEAT_MODE_ONE end-of-track hooks). */
    private val onBoundaryFallback: ((Int, Long, String?, Boolean, Boolean) -> Unit)? = null,
) : SimpleBasePlayer(Looper.getMainLooper()) {
    private class Entry(val item: MediaItem, var frames: Long = 0)
    private val items = mutableListOf<Entry>()
    /** Lengths ExoPlayer had already learned from the stream before the engine took over (main thread). */
    private val handedLengthMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Remember a length ExoPlayer knew at entry: an online item carries none in its metadata. */
    fun rememberLength(mediaId: String, ms: Long) {
        if (ms > 0) handedLengthMs[mediaId] = ms
    }
    private var index = 0
    private var state = Player.STATE_IDLE
    private var repeat = Player.REPEAT_MODE_OFF
    private var shuffle = false
    private var gain = 1f
    private var play = false
    private var playlistMeta: MediaMetadata = MediaMetadata.EMPTY
    private var intentReason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
    private var targetMs = 0L
    private var positionEvent: Int? = null
    /** The ducking factor a "may duck" focus request asked for (1 = none); multiplies the listener's volume. */
    private var ducking = 1f
    internal val ducked: Boolean get() = ducking < 1f
    private val focus = EngineFocus(
        context,
        duck = { factor -> ducking = factor; output?.volume = gain * ducking },
        onNoisy = { output?.tripNoisy() },
    ) { ready, reason ->
        intentReason = reason
        play = ready
        syncPlay()
        invalidateState()
    }
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val serial = Executors.newSingleThreadExecutor { Thread(it, "AutoMix-control") }.asCoroutineDispatcher()
    private val store = TapeStore(context.cacheDir, analyzer)
    /** One process-wide decode lane: a cancelled attempt's decoder can never overlap its replacement's on the tape file. */
    private val decode = sharedDecodeLane
    @Volatile private var epoch = 0L
    @Volatile private var generation = 0L
    private var afterDryArm: (() -> Unit)? = null
    private var pendingStemMix: PreparedPair? = null
    /** A re-plan on whole-track analysis awaiting its SCRIPT_ARMED receipt, with the analysis it was built on. */
    private var pendingReplan: PendingReplan? = null

    /** A replacement for the armed script, waiting for the engine's receipt. [upgradeStems] starts its own stem target. */
    internal class PendingReplan(val pair: PreparedPair, val quality: Pair<String, String>,
        val upgradeStems: (TransitionPlanV1) -> Unit)
    /** The analysis quality (out, in) [anchor] was planned on. */
    private var plannedQuality: Pair<String, String>? = null
    private var replanGeneration = -1L
    private var dryVariant = false
    private fun newGeneration(): Long {
        cancelLookaheadStems("new_generation")
        aStemTargetOpen = false
        replanBuilding = false
        afterDryArm = null
        pendingStemMix = null
        pendingReplan = null
        plannedQuality = null
        dryVariant = false
        fading = false
        timeline = null
        boundaryTimeline = null
        boundaryWasFallbackFade = false
        presented = null
        presentedHeardFrame = null
        shownScriptMs = -1L
        val next = maxOf(nextGeneration?.invoke() ?: 0L, generation + 1)
        generation = next
        // Wave 6: every generation move (seek/stop/replan/new pair) expires any
        // commit→handover hold from an older generation in the schedule gate.
        analyzer.onStemGeneration(next)
        return next
    }
    @Volatile private var output: EngineOutput? = null
    @Volatile private var active: Tape? = null
    @Volatile private var incoming: Tape? = null
    /** Monotonic id of every deck load handed to the native engine. The tape path alone cannot tell
     * two occurrences of one song ([A, A]) apart; the token can. [activeToken] and [incomingToken] are
     * the loads [active] and [incoming] came from (0 = none). Main thread. */
    private var deckSeq = 0L
    private var activeToken = 0L
    private var incomingToken = 0L
    private var successor: Entry? = null
    private var loading: Job? = null
    private var seeking: Job? = null
    private var inPlaceSeeking = false
    @Volatile private var seekEpoch = 0L
    private var staging: Job? = null
    private class WarmDecode {
        @Volatile var cancelled = false
        var job: Job? = null
        fun cancel() { cancelled = true; job?.cancel() }
    }
    private var warming: WarmDecode? = null
    /** C's decoded tape (local or fully cached only), kept while it is still the track after B. */
    @Volatile private var followingTape: Tape? = null
    @Volatile private var followingEntry: Entry? = null
    /** Speculative B->C stem separation beside [warming]. Never arms, replans or issues a target. */
    private var lookaheadStems: Job? = null
    private var lookaheadStop: AtomicReference<String?>? = null
    private var lookaheadAnchorKey: Pair<Long, String>? = null
    private var aStemTargetOpen = false
    private var replanBuilding = false
    private data class LookaheadPrediction(
        val bId: String, val cId: String, val bAsset: String, val cAsset: String,
        val recipe: String, val outWindow: Pair<Double, Double>?, val inWindow: Pair<Double, Double>?,
    )
    private var lookaheadPrediction: LookaheadPrediction? = null
    private var terminal: TerminalHandoffState? = null
    private var base = 0L
    private var since = 0L
    @Volatile private var closed = false
    /** A play was refused audio focus and nothing has since changed the listener's intent. The app
     * is retried when it next comes to the foreground; ExoPlayer would simply stay paused. */
    private var focusRefused = false
    private val foreground = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            if (!focusRefused || closed) return
            focusRefused = false
            play = true
            syncPlay()
            invalidateState()
        }
    }
    @Volatile private var committed = false
    /** The safety-net fade into B has begun. It is as audible as a committed mix and is protected like one. */
    @Volatile private var fading = false
    /** The song the native engine says it moved to at [boundary] (its tape path); null when it names none. */
    private var boundaryIn: String? = null
    /** The last few songs given to the engine as next. An edit can arrive after the mix into an earlier one
     * is already committed; that mix still plays, and [cross] must then land on the song that is heard. */
    private val staged = ArrayDeque<Triple<Entry, Tape, Long>>()
    private var entryFrame = 0L
    @Volatile private var analysisChanged = false
    private var preparing = false
    private var armed = false
        set(value) {
            field = value
            // Single place where the engine lets go of an armed mix (seek, move, track change,
            // stop, stage, return to Exo, handover): an uncompleted armed loop never played.
            if (!value) controller.enginePreparer()?.clearEngineArmedCraftMove()
        }
    /** Set when [stage] last returned because the sleep timer was on; cleared on the next stage. */
    @Volatile internal var stageBlockedBySleepTimer = false
        private set

    /**
     * The mix the engine has prepared for the coming boundary, for the Automix line and its flag: the
     * frozen plan the engine will play. Null between a handover and the next plan. Main thread.
     */
    internal val upcomingMix: TransitionPlanV1? get() = anchor?.takeIf { armed || committed }

    /**
     * The one timeline of the transition the native engine is about to play or is playing, in engine
     * frames ([heardFrame]'s axis). It is copied from the engine's live state ([NativeEngine.live]) on
     * every poll, never from a one-off event, so a seek, a re-plan, a withdrawal or the safety-net fade
     * moves it the moment the engine moves. [firstIn] is B's first sound, [takeover] the moment B is at
     * least as present as A, [outSilent] A gone, [handover] where the engine moves to B's deck. The
     * player shows B as playing from [takeover]; every AutoMix visual reads [automixScreen], which is
     * derived from this and nothing else.
     */
    internal data class MixTimeline(val id: String, val generation: Long, val outId: String, val inId: String,
        val firstIn: Long, val takeover: Long, val outSilent: Long, val handover: Long,
        val takeoverInSource: Long, val barMs: Long, val safetyNet: Boolean, val running: Boolean,
        val origin: Long = -1L)
    /** The timeline of the mix for the playing pair, or null. Main thread. */
    internal val mixTimeline: MixTimeline? get() = timeline?.takeIf { it.generation == generation }
    /** The engine frame the listener hears now, on [MixTimeline]'s axis; null without output. */
    internal val heardFrame: Long? get() = output?.head?.minus(LATENCY)
    /** What the screen shows of AutoMix right now; see [AutomixScreen]. Main thread. */
    internal val automixScreen: AutomixScreenState? get() = AutomixScreen.derive(mixTimeline, heardFrame)
    private var timeline: MixTimeline? = null
    /** Snapshot of [timeline] captured when a boundary event arrives, before native liveMix resets to NONE. */
    private var boundaryTimeline: MixTimeline? = null
    private var boundaryWasFallbackFade = false
    /** B, shown as the current item from the mix's takeover until the engine's handover; see [present]. */
    private var presented: Entry? = null
    /** Actual heard engine frame recorded when [present] ran; null if handover preceded presentation. */
    private var presentedHeardFrame: Long? = null
    /** A left the queue while B, already shown by [present], was still taking over: the player then has no
     * item for the active deck, and [index] already names B. [cross] must land on B, not on the song after it. */
    private var pruned = false
    /** The highest A position shown while a script runs: A's loops and freezes never run the bar back. */
    private var shownScriptMs = -1L

    private var seekAssets: EngineSeekAssets? = null
    private var attempt = EngineStep.UPGRADE
    /** Last known reason a ladder fell to gapless; carried in the abstention verdict. */
    @Volatile private var gaplessCauseDetail: String = "gapless"
    private var fallbackSkipReason: String? = null
    private var heatDeferredGeneration = -1L
    /** Generation whose native safety-net fade (the real fallback crossfade) was armed; -1 when none. */
    private var crossfadeArmedGeneration = -1L
    @Volatile private var anchor: TransitionPlanV1? = null
    /** The last mix that handed over (plan, generation, output frame) while its audio can still be in the capture ring. */
    private var handedOver: Triple<String, Long, Long>? = null
    /** Exact completed identity for the short post-handover skip-attribution window. */
    private var completedFeedback: Pair<TransitionPlanV1, EngineMixReceipt>? = null
    private var boundary: LongArray? = null
    private var lastDrops = 0
    private var lastLead = -1
    private var lastRoutes = 0
    private val events = ArrayDeque<String>()
    @Volatile private var lastEventWallMs = 0L
    @Volatile private var lastEventName = ""
    @Volatile private var volatileStatusLine = "engine=true state=IDLE"
    private val commands = Player.Commands.Builder().addAll(
        Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP, Player.COMMAND_RELEASE,
        Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_METADATA,
        Player.COMMAND_SET_PLAYLIST_METADATA,
        Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_MEDIA_ITEM, Player.COMMAND_SEEK_TO_DEFAULT_POSITION, Player.COMMAND_SEEK_TO_NEXT,
        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD, Player.COMMAND_SET_REPEAT_MODE,
        Player.COMMAND_SET_SHUFFLE_MODE, Player.COMMAND_GET_VOLUME, Player.COMMAND_SET_VOLUME,
    ).build()

    private var armedBassSwapHz: Float = AudioOutputStatus.DEFAULT_BASS_SWAP_HZ

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(foreground)
        scope.launch {
            // Route-dependent output trims: limiter ceiling, phone-speaker high-pass, and
            // refreshing an uncommitted armed script when the bass-swap crossover changes (150 <-> 240 Hz).
            AudioOutputStatus.current.collect { snapshot ->
                output?.let { applyOutputTrims(it, snapshot) }
                if (armed && !committed && !fading && !closed && !preparing && pendingReplan == null &&
                    pendingStemMix == null && AudioOutputStatus.mixTransducerTrim(snapshot).bassSwapHz != armedBassSwapHz
                ) {
                    replanForRouteTrim()
                }
            }
        }
        scope.launch {
            analyzer.analysisUpdates.collect { id ->
                // A landed analysis can supply the length the bar shows; see [durationUs].
                if (items.any { it.item.mediaId == id }) invalidateState()
                if (!committed && !armed && (id == active?.id || id == incoming?.id)) {
                    if (preparing) { analysisChanged = true; return@collect }
                    attempt = EngineStep.UPGRADE
                    plan()
                } else if (armed && (id == active?.id || id == incoming?.id)) replanOnFullAnalysis()
                if (armed && !committed && lookaheadTarget()?.second?.item?.mediaId == id) {
                    maybeStartLookaheadStems()
                }
            }
        }
        scope.launch {
            while (isActive) {
                delay(20)
                if (lookaheadStems?.isActive == true && (!enabled() || !analyzer.stemsEnabled())) {
                    cancelLookaheadStems(if (!enabled()) "automix_off" else "stems_off")
                }
                val out = output ?: continue
                if (state != Player.STATE_READY) continue
                val token = epoch
                val sToken = seekEpoch
                val records = withContext(serial) {
                    val batch = mutableListOf<Pair<LongArray, String>>()
                    while (true) {
                        val data = LongArray(17)
                        val info = NativeEngine.poll(out.handle, data) ?: break
                        batch.add(data to info)
                    }
                    val late = NativeEngine.collect(out.handle)
                    out.releaseIdleTapes()
                    // Always read, so the minimum never spans an uneventful stretch into the next late block.
                    lastLead = NativeEngine.lead(out.handle)
                    // After the events: the state they led to, as the render thread left it.
                    val live = LongArray(9).also { NativeEngine.live(out.handle, it) }
                    // QA/G4 diagnostics snapshot (throttled inside): callback histogram, lostEvents, ERB timers.
                    out.refreshQaMetrics()
                    Triple(batch, late, live)
                }
                if (epoch != token) continue
                val seekStale = seekEpoch != sToken
                for ((data, info) in records.first) {
                    if (outdatedBySeek(NAMES[data[0].toInt()], inPlaceSeeking, seekStale)) continue
                    onEvent(data, info)
                }
                if (!seekStale && !inPlaceSeeking) adopt(records.third)
                // A slow call is only a risk when it eats the render-ahead: lead_ms is the headroom left.
                if (records.second > 0) log("RENDER_LATE", "ms=${records.second} lead_ms=$lastLead")
                if (out.underruns != lastDrops) {
                    lastDrops = out.underruns
                    log("UNDERRUN", "count=$lastDrops writerGapMs=${out.underrunGapMs} deviceFillMs=${out.underrunFillMs} leadMs=$lastLead")
                }
                if (out.routes != lastRoutes) {
                    lastRoutes = out.routes
                    log("ROUTE_REWRITE", "count=$lastRoutes")
                    applyOutputTrims(out)
                }
                // Native HANDOVER is produced at render time. The output queue may still
                // contain the takeover. Sample once so a tick cannot present and cross twice.
                val heard = out.head - LATENCY
                val pending = boundary
                if (pending != null && crossDue(pending, heard, inPlaceSeeking, seekStale)) {
                    cross(pending)
                } else if (presented == null && !seekStale && !inPlaceSeeking) {
                    mixTimeline?.takeIf { it.shouldPresent(heard, pending) }?.let { present(it, heard) }
                }
            }
        }
    }

    private fun position() = when {
        state != Player.STATE_READY -> targetMs
        inPlaceSeeking -> targetMs
        else -> output?.let { ownSource(it) / 48 } ?: targetMs
    }

    /**
     * The heard frame of [index]'s own song. The output's source follows the engine's decks, and the moment a
     * boundary is heard that is already the next song, while [index] moves only when [cross] runs, up to a
     * poll later (and not at all when the sleep timer stops there). Until then this song is at its end.
     */
    private fun ownSource(out: EngineOutput): Long {
        val source = out.source  // before the head, which the writer publishes after it
        val pending = boundary ?: return source
        return if (out.head - LATENCY >= pending[1]) ownEnd(pending) ?: source else source
    }

    /** [ownSource] on one atomic [AudioPresentation] reading, for what controllers are shown. */
    private fun ownSource(sourceFrames: Long, headFrames: Long): Long {
        val pending = boundary ?: return sourceFrames
        return if (headFrames - LATENCY >= pending[1]) ownEnd(pending) ?: sourceFrames else sourceFrames
    }

    /**
     * What controllers are shown: [position] on the engine's own deck, except across a mix. From the
     * takeover it is B's heard position (B is the item shown); while a script runs before that, A's
     * position never runs back when the script loops or freezes A. Internal bookkeeping keeps reading
     * [position], which is the active deck's true source frame.
     */
    private fun shownPosition(): Long {
        if (state != Player.STATE_READY || inPlaceSeeking) return targetMs
        val out = output ?: return targetMs
        // One atomic audio-clock reading, advanced to this build instant: the session stamps
        // the position it is sent with its own elapsed-realtime now, so the published pair
        // must describe that same instant (see ShownPositionClock). Internal bookkeeping
        // keeps reading [position] on the writer's raw frames.
        val shown = ShownPositionClock.extrapolate(
            out.presentation, SystemClock.elapsedRealtimeNanos(), playing = play,
        )
        presented?.let {
            // B is the current item from the takeover: its own heard position, never A's.
            val heard = shown.incomingFrames.takeIf { it >= 0 } ?: timeline?.let { t ->
                t.takeoverInSource + (shown.headFrames - LATENCY - t.takeover).coerceAtLeast(0L)
            } ?: return targetMs
            return heard / 48
        }
        val sourceMs = ownSource(shown.sourceFrames, shown.headFrames) / 48
        val running = timeline?.takeIf { it.generation == generation && !it.safetyNet && it.running }
        if (running == null || shown.headFrames - LATENCY < running.firstIn) {
            shownScriptMs = -1L
            return sourceMs
        }
        // A script can loop or freeze A: show the song's time standing still, not running back.
        shownScriptMs = maxOf(shownScriptMs, sourceMs)
        return shownScriptMs
    }
    private fun shownIndex(): Int = presented?.let { items.indexOf(it).takeIf { i -> i >= 0 } } ?: index
    private fun nextIndex() = indexAfter(index)
    /**
     * Whether B is already promised to the listener: a mix past its commit horizon, or a fade or mix that
     * has begun. Events reach the main thread up to a poll late, so this asks the engine itself; a queue
     * edit or the sleep timer in that gap used to take B away from under a mix that was already playing.
     */
    private fun sounding(): Boolean {
        if (committed || fading) return true
        val out = output ?: return false
        if (closed || state != Player.STATE_READY || incoming == null) return false
        val v = LongArray(9).also { NativeEngine.live(out.handle, it) }
        if (v[1] != generation) return false
        when (v[0].toInt()) {
            LIVE_COMMITTED, LIVE_RUNNING -> committed = true
            LIVE_FALLBACK_RUNNING -> fading = true
            else -> return false
        }
        return true
    }
    private fun indexAfter(at: Int) = when {
        items.isEmpty() -> -1
        repeat == Player.REPEAT_MODE_ONE -> at
        at < items.lastIndex -> at + 1
        repeat == Player.REPEAT_MODE_ALL -> 0
        else -> -1
    }
    // A skip or seek keeps the old audio sounding while the new tape is looked up, so the
    // output's own 30/60 ms crossfade has something to fade out. Bounded: if the tape is not
    // ready by [holdUntil] the output pauses rather than run its ring dry.
    private var holding = false
    private var holdUntil = 0L
    /** The service takes the engine's focus before it lets go of ExoPlayer, while ExoPlayer still
     * holds the session's foreground state, so a refusal leaves playback where it was. */
    fun acquireFocus(): Boolean = focus.acquire()

    /**
     * Hand this player's registered focus request to the caller after a transient loss aborted
     * a takeover: the request stays on the stack, [gain] resumes the caller on a real gain.
     * Returns the handed-off focus (for later abandonment), or null when nothing was handed off.
     */
    internal fun handOffFocusForResume(gain: () -> Unit, lost: () -> Unit): EngineFocus? =
        if (focus.handOffForResume(gain, lost)) focus else null

    /** True when a paused pre-warmed deck is ready at its target and no in-place seek is still running. */
    internal val prewarmSettled: Boolean get() = state == Player.STATE_READY && active != null && !inPlaceSeeking

    /** Paused by a call or another app that will give the sound back: that gain resumes this player, and only it. */
    internal val awaitingFocusGain: Boolean get() = !play && focus.awaitingGain

    /** Changes with every seek, so a hand-back in progress knows the listener moved. */
    internal val seekCount: Long get() = seekEpoch.toLong()

    /** Song time left before an armed mix or the end of the song; [Long.MAX_VALUE] when neither is known. */
    internal val msUntilNextSong: Long
        get() {
            val end = minOf(duration.takeIf { it > 0L } ?: Long.MAX_VALUE,
                anchor?.takeIf { armed }?.frozenExitMs ?: Long.MAX_VALUE)
            return if (end == Long.MAX_VALUE) end else end - position()
        }

    /** The engine's side of the hand-back fade. The listener's own volume, which the session shows, stays put. */
    internal fun fadeForHandBack(factor: Float) { output?.volume = gain * ducking * factor }

    /** Heard source position without the controller-facing wall-clock extrapolation, for switch alignment. */
    internal val rawPositionMs: Long get() = position()

    /** What the listener hears at one instant; see [heardReading]. */
    internal class HeardReading(
        val positionMs: Double,
        /** Frames that have sounded since the last flush or start. */
        val soundedFrames: Long,
        /** False: worked out from the playback head, which some phones move in 2,048-frame steps. */
        val fromTimestamp: Boolean,
        /** The instant ([System.nanoTime]) [positionAtNanosMs] describes: the writer pass that read the device. */
        val atNanos: Long,
        /** Heard position at [atNanos], before any carry-forward to the read instant. */
        val positionAtNanosMs: Double,
    )

    /**
     * What the listener hears right now, in ms of the current song. Built on the AudioTrack timestamp and carried
     * to this instant, so it moves smoothly. [rawPositionMs] follows the playback head, which some phones move in
     * 2,048-frame steps: one reading of it can be 43 ms old. Null while nothing is sounding yet, and when the
     * writer has not looked at the device lately: carrying an old reading forward would be a guess.
     */
    internal fun heardReading(): HeardReading? {
        val out = output ?: return null
        if (state != Player.STATE_READY || inPlaceSeeking) return null
        val reading = out.presentation
        if (reading.queuedFrames <= 0L || reading.heardAtNanos <= 0L) return null
        val sinceNanos = (System.nanoTime() - reading.heardAtNanos).coerceAtLeast(0L)
        if (sinceNanos > HEARD_READING_MAX_AGE_NS) return null
        val sounded = reading.heardFrames - out.trackStartFrames
        if (sounded <= 0L) return null
        val source = ownSource(reading.sourceFrames, reading.headFrames) - (reading.headFrames - reading.heardFrames)
        return HeardReading(
            (source + sinceNanos * 48L / 1_000_000L) / 48.0, sounded, reading.heardFromTimestamp,
            reading.heardAtNanos, source / 48.0,
        )
    }

    /**
     * Output latency in ms (raw head minus heard head over a continuous stretch, else the
     * HAL estimate). Mid-song alignment aims the raw head this far ahead of ExoPlayer's
     * heard position, so the engine sounds the same source frame ExoPlayer was sounding.
     */
    internal val outputLatencyMs: Long get() = (output?.latencyEstimateFrames ?: 0L) / 48

    /** Whether [outputLatencyMs] currently comes from a real AudioTrack timestamp. */
    internal val outputLatencyFromTimestamp: Boolean get() = output?.latencyFromTimestamp ?: false

    /** Device frames played continuously since the output's last flush/start (latency convergence stretch). */
    internal val outputStretchFrames: Long
        get() {
            val out = output ?: return 0L
            return (out.presentation.headFrames - out.trackStartFrames).coerceAtLeast(0L)
        }

    /** Frames written by the current item's live decode so far ([Long.MAX_VALUE] once it ends either way). */
    internal val tapeDecodeWrittenFrames: Long get() = live?.written?.value ?: 0L

    /** The platform audio session of every AudioTrack the engine opens: what a system equalizer or an
     * OEM sound-effect app attaches to. Reported as [Player.getAudioSessionId], which the service
     * advertises while the engine plays. */
    private val sessionId: Int = context.getSystemService(AudioManager::class.java)
        .generateAudioSessionId().takeIf { it > 0 } ?: 0

    /** The output the listener picked (or the preferred USB DAC); null follows the system. Main thread. */
    fun setPreferredDevice(device: AudioDeviceInfo?) { preferredDevice = device; output?.preferred = device }
    private var preferredDevice: AudioDeviceInfo? = null

    private fun syncPlay() {
        // Asked for at play time, as ExoPlayer does, not once the tape is ready: by then the app
        // may no longer be allowed to ask. A refusal is reported as the pause it is.
        if (play && (state == Player.STATE_READY || state == Player.STATE_BUFFERING) && !focus.acquire()) {
            play = false
            intentReason = Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
            if (!focusRefused) log("FOCUS_DENIED")
            focusRefused = true
        }
        output?.playing = play && (state == Player.STATE_READY || holding)
    }
    private fun hold(token: Long) {
        if (output?.playing != true) { holding = false; return }
        if (!holding) { holding = true; holdUntil = SystemClock.uptimeMillis() + HOLD_MS }
        val wait = holdUntil - SystemClock.uptimeMillis()
        scope.launch {
            delay(wait.coerceAtLeast(0))
            if (holding && SystemClock.uptimeMillis() >= holdUntil) { holding = false; syncPlay() }
        }
    }
    private fun log(name: String, detail: String = "", frame: Long = output?.head ?: 0, gen: Long = generation,
        takeoverLagFrames: Long? = null) {
        val a = items.getOrNull(index)?.item?.mediaId
        val b = successor?.item?.mediaId
        val line = "$name frame=$frame generation=$gen out=$a in=$b $detail"
        lastEventWallMs = System.currentTimeMillis()
        lastEventName = name
        synchronized(events) {
            if (events.size == 64) events.removeFirst()
            events.addLast(line)
        }
        refreshVolatileStatus()
        if (name in LOGCAT_EVENTS) android.util.Log.i("BitChordEngine", line)
        val step = attempt.name
        // Captured synchronously: the telemetry write below is async and the output may be gone by then.
        val routeSnapshot = AudioOutputStatus.current.value
        val routeType = AudioOutputStatus.routeType(routeSnapshot)
        val routeCeilingDbtp = AudioOutputStatus.mixLimiterCeilingDb(routeSnapshot)
        val preSinkTruePeakDbtp: Float? = output?.preSinkTruePeakDbtp
        scope.launch(Dispatchers.IO) {
            telemetry?.emit(TelemetryEventType.MIX_TIMING, state = name,
                generation = gen, outId = a.orEmpty(), inId = b.orEmpty(), detail = line)
            // The pullable automix-telemetry.jsonl is where route health is counted; logcat rotates
            // within minutes on the phone and the V3 file is internal-only.
            if (name in ROUTE_EVENTS) {
                val telemetryName = if (name == "ENGINE_THERMAL_DEFERRED") "engine.thermal_deferred"
                    else "engine.${name.lowercase()}"
                val fields = mutableMapOf<String, Any?>(
                    "generation" to gen, "outId" to a, "inId" to b, "step" to step, "frame" to frame,
                    "takeoverLagFrames" to takeoverLagFrames, "detail" to detail,
                )
                if (name == "HANDOVER") {
                    fields["routeType"] = routeType
                    fields["routeCeilingDbtp"] = routeCeilingDbtp
                    fields["preSinkTruePeakDbtp"] = preSinkTruePeakDbtp
                }
                AutomixTelemetry.event(telemetryName, fields)
            }
        }
    }
    private fun refreshVolatileStatus() {
        volatileStatusLine = status()
    }
    fun status(): String {
        val out = output
        return "engine=true state=$state index=$index head=${out?.head} source=${out?.source} " +
            "generation=$generation armed=$armed committed=$committed step=$attempt underruns=$lastDrops " +
            "prep=${prepState().name} plan=${planId()} lastEvent=$lastEventName@$lastEventWallMs " +
            "lastBlockMs=${out?.lastBlockWallMs ?: 0L} writerParked=${out?.writerParked ?: true}"
    }
    /** Safe to call from any thread (including the main-thread stall monitor while main is wedged). */
    fun volatileDiagnosticsSnapshot(): String {
        val now = System.currentTimeMillis()
        val out = output
        val lastBlock = out?.lastBlockWallMs ?: 0L
        val blockAge = if (lastBlock > 0L) "${now - lastBlock}ms" else "none"
        val eventAge = if (lastEventWallMs > 0L) "${now - lastEventWallMs}ms" else "none"
        return buildString {
            appendLine(volatileStatusLine)
            appendLine("live_volatile head=${out?.head} source=${out?.source} playing=${out?.playing} " +
                "writerParked=${out?.writerParked} lastBlockAge=$blockAge lastEvent=$lastEventName($eventAge) " +
                "generation=$generation epoch=$epoch committed=$committed")
            val recentLines = recentSnapshot()
            if (recentLines.isNotEmpty()) {
                appendLine("recent_events (${recentLines.size}):")
                recentLines.takeLast(24).forEach { appendLine("  $it") }
            }
        }
    }
    /** Main-thread notification when SleepTimer.afterTrack toggles: withdraw any uncommitted mix so the
     * current track stops cleanly at its end instead of crossing into the next song. */
    fun onStopAfterTrackChanged(active: Boolean) {
        if (closed) return
        if (active) {
            if (!sounding()) {
                val out = output
                val old = generation
                staging?.cancel()
                newGeneration()
                incoming = null
                armed = false
                preparing = false
                anchor = null
                seekAssets = null
                if (out != null) scope.launch(serial) { NativeEngine.withdraw(out.handle, old, clearNext = true) }
                invalidateState()
            }
        } else if (state == Player.STATE_READY && this.active != null && !committed && !fading && !armed && !preparing) {
            stage()
        }
    }
    /** The plan the native engine actually holds armed (or is mixing); null until one is. Main thread. */
    /** QA STATUS diagnostics: fresh callback histogram, lostEvents, ERB timing, pre-sink peak, route. */
    internal fun qaDiagnostics(): Map<String, Any?> = EngineQaMetrics.fields(output, throttleMs = 0L)

    fun planId(): String? = anchor?.takeIf { armed || committed }?.planId
    fun generationNow(): Long = generation
    /** True from the native commit horizon (350 ms before a mix starts) until its handover, and while the
     * safety-net fade runs: a mix that must not be cut ([sounding], asked of the engine itself, since events
     * reach this thread a poll late). An armed script that has not reached the horizon is still withdrawable.
     * Main thread. */
    fun transitionCommitted(): Boolean = sounding()
    fun stepName(): String = attempt.name
    /** This pair falls back to the plain crossfade because the phone is too hot to prepare a mix. Main thread. */
    fun deferredByHeat(): Boolean = heatDeferredGeneration == generation && attempt == EngineStep.CROSSFADE
    /**
     * The pair's closed verdict right now, or null while the ladder is still preparing.
     * The bottom rung [EngineStep.CROSSFADE] is a real [MixVerdict.Floor] (the native
     * equal-power safety fade), never an [MixVerdict.AbstainGapless]; only a genuine
     * source fault or a truly gapless join is an abstention. Main thread.
     */
    fun verdict(): MixVerdict? = engineMixVerdict(
        attempt = attempt,
        plan = anchor?.takeIf { armed || committed },
        heatDeferred = deferredByHeat(),
        gaplessDetail = gaplessCauseDetail,
    )
    /** The engine's preparation state in the vocabulary devctl and the inspector already read. Main thread. */
    fun prepState(): PrepState = when {
        successor == null || state == Player.STATE_IDLE || state == Player.STATE_ENDED -> PrepState.IDLE
        committed || fading -> PrepState.RUNNING
        armed -> PrepState.ARMED
        preparing -> PrepState.BUILDING
        incoming == null -> PrepState.ANALYZING
        attempt == EngineStep.CROSSFADE ->
            if (crossfadeArmedGeneration == generation) PrepState.ARMED else PrepState.IDLE
        attempt == EngineStep.GAPLESS -> PrepState.IDLE
        else -> PrepState.PLANNED
    }
    fun recent(): List<String> = recentSnapshot()
    fun recentSnapshot(): List<String> = synchronized(events) { events.toList() }
    fun capture(): String {
        val out = output ?: return "not ready"
        val file = File(context.filesDir, "engine-before-dsp.f32")
        val start = since
        scope.launch(serial) { runCatching { out.capture(file, start) }.onSuccess { frames ->
            withContext(Dispatchers.Main) { log("CAPTURE", "frames=$frames path=${file.path}") }
        } }
        return "queued ${file.path} f32le 48000 stereo"
    }

    /** Writes the engine's last ~29 s of pre-DSP output (f32le, 48 kHz, stereo) and returns its frame count,
     * or -1 when no output exists yet. The one capture path devctl uses while the engine owns playback. */
    suspend fun captureTo(file: File): Long = withContext(Dispatchers.Main.immediate) {
        val start = since
        withContext(serial) { output?.capture(file, start) ?: -1L }
    }

    /** [captureTo] as a playable IEEE-float WAV, for the flag bundle's `mix_capture.wav` (the last ~29 s
     * before the user DSP chain, ending at what the speaker has played when the flag was raised).
     * The ring only ever holds the latest audio, so this answers -1 unless that audio is the mix
     * ([planId], [generation]): it is crossing now, or it handed over and its handover frame is still in the window. */
    suspend fun captureWavTo(file: File, planId: String, generation: Long): Long = withContext(Dispatchers.Main.immediate) {
        val start = since
        val live = committed && anchor?.let { it.planId == planId && it.generation == generation } == true
        val ended = handedOver?.takeIf { it.first == planId && it.second == generation }?.third
        if (!live && ended == null) return@withContext -1L
        withContext(serial) { output?.capture(file, start, wav = true, includes = ended.takeUnless { live }) ?: -1L }
    }

    /** QA-only pending pre-sink capture target when armed before [output] is lazily created. */
    @Volatile private var pendingQaCaptureFile: File? = null

    /** QA-only pass-through: arms the continuous pre-sink WAV tap on the engine output (default OFF). */
    fun startQaPreSinkCapture(file: File) {
        pendingQaCaptureFile = file
        output?.startQaPreSinkCapture(file)
    }

    /** QA-only pass-through: stops the pre-sink tap, patches the WAV header, and returns frames written. */
    fun stopQaPreSinkCapture(): Long {
        pendingQaCaptureFile = null
        return output?.stopQaPreSinkCapture() ?: 0L
    }

    /** QA-only: engine-frame timebase of the current or last pre-sink capture; null when none was armed. */
    internal fun qaCaptureTimebase(): QaCaptureTimebase? = output?.qaCaptureTimebase?.invoke()

    /** Read on Main. Staging the next pair can already have replaced the active plan. */
    internal fun qaCompletedMix(): Pair<TransitionPlanV1, EngineMixReceipt>? = completedFeedback

    private fun matchesAnalysis(tape: Tape): Boolean =
        analyzer.analysisMatchesSource(tape.id, tape.sourceKey, tape.sourceHash, tape.canonical)

    private suspend fun decode(
        entry: Entry, token: Long, gen: Long? = null, startFrame: Long = 0, ready: ((Tape) -> Unit)? = null,
        progress: ((Long) -> Unit)? = null, abortOverride: (() -> Boolean)? = null,
    ): Tape? = tapeOrMiss {
        val item = entry.item
        val uri = item.localConfiguration?.uri ?: return@tapeOrMiss null
        val duration = tapeDurationSeconds(item)
        val aborted = abortOverride ?: { epoch != token || (gen != null && gen != generation) }
        val deferAnalysisRequest = withContext(Dispatchers.IO) {
            !aborted() && analyzer.shouldDeferAnalysisForLiveTape(item.mediaId, uri, duration)
        }
        if (aborted()) return@tapeOrMiss null
        if (!deferAnalysisRequest) {
            withContext(Dispatchers.Main) { analyzer.request(item.mediaId, uri, duration) }
        }
        val tape = decodeWithGate(
            activeTimeoutMs = if (gen == null) DIRECT_GATE_ACTIVE_TIMEOUT_MS else DIRECT_GATE_STANDBY_TIMEOUT_MS,
            aborted = aborted,
            resolveGateId = {
                if (uri.scheme != "bitchord") null
                else withContext(Dispatchers.IO) { analyzer.tapeGateMediaId(item.mediaId, uri, duration) }
            },
            isAdmitted = DirectSourceGate::isAdmitted,
            awaitOpen = DirectSourceGate::awaitOpen,
            awaitUpdate = { analyzer.analysisUpdates.first { it == item.mediaId } },
            nowMs = SystemClock::uptimeMillis,
            runDecode = {
                withContext(decode) {
                    if (aborted()) return@withContext null
                    // The container's length, the moment the decoder reads it. Without it a streamed item
                    // with no metadata length showed only the decoded part as its length, growing as the
                    // tape filled, so the bar's total and handle kept jumping.
                    store.get(item.mediaId, uri, duration, startFrame, ready, aborted, progress) { seconds ->
                        val ms = (seconds * 1000).toLong()
                        if (ms > 0 && handedLengthMs.put(item.mediaId, ms) != ms) scope.launch { invalidateState() }
                    }
                }
            },
        )
        if (tape != null && !aborted() && (deferAnalysisRequest || uri.authority == "source")) {
            withContext(Dispatchers.Main) { analyzer.request(item.mediaId, uri, duration) }
        }
        tape
    }

    private fun clearTransitionState() {
        cancelLookaheadStems("stopped")
        dropFollowingTape()
        aStemTargetOpen = false
        terminal = null
        boundary = null
        boundaryIn = null
        boundaryTimeline = null
        boundaryWasFallbackFade = false
        presented = null
        presentedHeardFrame = null
        staged.clear()
        committed = false
        pruned = false
        activeToken = 0L
        incomingToken = 0L
        // The old plan no longer belongs to this generation, even during progressive decode.
        armed = false
        preparing = false
        anchor = null
        handedOver = null
        completedFeedback = null
        entryFrame = 0L
        active = null
        successor = null
        incoming = null
    }

    private fun move(to: Int, ms: Long, skip: Boolean, exactFrame: Long? = null,
        reuse: EngineSeekAssets? = null) {
        cancelLookaheadStems(if (skip) "skip" else "seek")
        seekAssets = null
        loading?.cancel()
        seeking?.cancel()
        inPlaceSeeking = false
        seekEpoch++
        staging?.cancel()
        warming?.cancel()
        warming = null
        val token = ++epoch
        val deckToken = ++deckSeq
        newGeneration()
        index = to.coerceIn(0, items.lastIndex.coerceAtLeast(0))
        targetMs = ms.coerceAtLeast(0)
        clearTransitionState()
        state = if (items.isEmpty()) Player.STATE_IDLE else Player.STATE_BUFFERING
        if (items.isEmpty()) holding = false else hold(token)
        syncPlay()
        if (items.isEmpty()) { focus.release(); live?.cancel(); live = null; return }
        val entry = items[index]
        // Another item's decode is no longer wanted; one for this item is kept for the seek below.
        if (live?.entry !== entry) { live?.cancel(); live = null }
        loading = scope.launch {
            // A burst of scrubs leaves only its newest target eligible for delivery.
            yield()
            if (epoch != token) return@launch
            // A skip or queue replacement can bypass the service's initial entry checks.
            if (needsExoSource(entry.item)) {
                holding = false
                fallback(index, targetMs, null, false)
                return@launch
            }
            val requested = (exactFrame ?: (targetMs * 48)).coerceAtLeast(0)
            // A seek inside the item still being decoded reads that decode as it passes the target.
            // Each seek used to abort it and decode again from 0:00, so on a long or streamed item a
            // seek waited in silence, and every further tap or drag started over.
            val decoding = live?.takeIf { it.entry === entry && !it.cancelled && it.job?.isActive == true }
                ?: startLiveDecode(entry, token)
            // Stall-based, not total: a slow stream decodes from 0:00 and may need far longer
            // than the window in total; only a full window without written progress gives up.
            var lastWritten = -1L
            var publishedBox: List<Tape?>? = null
            var windowDone = false
            while (!windowDone) {
                val box = withTimeoutOrNull(LIVE_START_TIMEOUT_MS) {
                    val p = decoding.playable.await()
                    if (p != null) decoding.written.first { it >= requested + LIVE_PREBUFFER_FRAMES }
                    listOf(p)
                }
                if (box != null) {
                    publishedBox = box
                    windowDone = true
                } else {
                    val w = decoding.written.value
                    if (w == lastWritten) windowDone = true else lastWritten = w
                }
            }
            if (epoch != token) return@launch
            if (publishedBox == null) {
                decoding.cancel()
                if (live === decoding) live = null
                holding = false
                log("TAPE_STARVED", "active_start_timeout")
                fallback(index, targetMs, entry.item.mediaId, true)
                return@launch
            }
            val published = publishedBox[0]
            if (published == null) {
                if (live === decoding) live = null
                holding = false
                log("TAPE_STARVED", "active")
                fallback(index, targetMs, entry.item.mediaId, true)
                return@launch
            }
            val completed = decoding.job!!
            val tape = if (completed.isCompleted) runCatching { completed.getCompleted() }.getOrNull()
                else published.copy(frames = maxOf(published.frames, decoding.written.value))
            if (tape == null) { holding = false; log("TAPE_STARVED", "active"); fallback(index, targetMs, entry.item.mediaId, true); return@launch }
            val frame = requested.coerceAtMost(tape.frames)
            val start = try {
                withContext(serial) {
                    if (epoch != token || closed) return@withContext -1L
                    val out = output ?: EngineOutput(
                        dsp,
                        preferredDevice,
                        sessionId,
                        failed = { error ->
                            // The writer thread is gone, so pausing would leave a zombie player.
                            scope.launch { log("ENGINE_ERROR", error.toString()); fallback(index, position(), null, true) }
                        },
                        context = context,
                    ).also { created ->
                        output = created
                        pendingQaCaptureFile?.let { created.startQaPreSinkCapture(it) }
                    }
                    applyOutputTrims(out)
                    val moved = out.move(tape, frame, skip, loudness(entry.item.mediaId), deckToken)
                    if (epoch != token || closed) {
                        out.halt()
                        return@withContext -1L
                    }
                    moved
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("ENGINE_ERROR", e.toString())
                -1L
            }
            if (epoch != token || closed) return@launch
            if (start < 0) { holding = false; fallback(index, targetMs, entry.item.mediaId, true); return@launch }
            entry.frames = tape.frames
            base = start - frame
            since = start
            activeToken = deckToken
            holding = false
            state = Player.STATE_READY
            output?.volume = gain * ducking
            syncPlay()
            invalidateState()
            log(if (skip) "USER_SKIP" else "USER_SEEK", "source=$frame")
            // The deck plays the shared mapping while its producer finishes. Keep the
            // planner away from partial spans; its planar reads require complete coverage.
            val finalTape = completed.await()
            if (epoch != token) return@launch
            if (finalTape == null) {
                log("TAPE_STARVED", "decode failed after start")
                fallback(index, position(), entry.item.mediaId, true)
                return@launch
            }
            active = finalTape
            entry.frames = finalTape.frames
            invalidateState()
            stage(reuse)
        }
    }

    /** The current item's decode while it writes its tape; it outlives seeks within that item. */
    private class LiveDecode(val entry: Entry) {
        @Volatile var cancelled = false
        val playable = CompletableDeferred<Tape?>()
        /** Frames written so far; [Long.MAX_VALUE] once the decode has ended either way. */
        val written = MutableStateFlow(0L)
        var job: Deferred<Tape?>? = null
        fun cancel() { cancelled = true; job?.cancel() }
    }
    private var live: LiveDecode? = null

    private fun startLiveDecode(entry: Entry, token: Long): LiveDecode {
        live?.cancel()
        val decoding = LiveDecode(entry)
        live = decoding
        decoding.job = scope.async {
            decode(entry, token, startFrame = 0, ready = { decoding.playable.complete(it) },
                progress = { decoding.written.value = it }, abortOverride = { decoding.cancelled || closed })
                .also { decoding.playable.complete(it) } // cache hit, short track, or failure
        }.also { job ->
            job.invokeOnCompletion { cause ->
                if (cause != null) decoding.playable.complete(null)
                decoding.written.value = Long.MAX_VALUE
            }
        }
        return decoding
    }

    private fun stage(reuse: EngineSeekAssets? = null) {
        if (active == null || closed || sounding()) return
        stageBlockedBySleepTimer = false
        seekAssets = null
        val token = epoch
        staging?.cancel()
        dropFollowingTape()
        val old = generation
        val gen = newGeneration()
        val prevSuccessor = successor
        val next = items.getOrNull(nextIndex())
        val keepStandby = next != null && next === prevSuccessor && incoming != null &&
            !stopAfterTrack() && !needsExoSource(next.item)
        entryFrame = 0L
        successor = next
        if (!keepStandby) { incoming = null; incomingToken = 0L }
        armed = false
        preparing = false
        anchor = null
        crossfadeArmedGeneration = -1L
        attempt = EngineStep.UPGRADE
        val out = output ?: return
        staging = scope.launch {
            withContext(serial) { NativeEngine.withdraw(out.handle, old, clearNext = !keepStandby) }
            if (gen != generation || next == null || stopAfterTrack()) {
                if (stopAfterTrack()) stageBlockedBySleepTimer = true
                return@launch
            }
            if (needsExoSource(next.item)) {
                attempt = EngineStep.EXO_BOUNDARY
                log("EXO_BOUNDARY", "source_upgrade")
                return@launch
            }
            val b = decode(next, token, gen)
            if (gen != generation) return@launch
            val nextToken = ++deckSeq
            // A source match can land while incoming is null, before any update can
            // be observed for this standby. Never publish the obsolete copy in that case.
            if (b != null && restageIfSuperseded(b)) return@launch
            val trim = b?.takeIf(::matchesAnalysis)
                ?.let { gaplessStartFrame(analyzer.analysisFor(it.id).audibleStartTime, it.frames) } ?: 0L
            if (b == null || !withContext(serial) {
                    gen == generation && NativeEngine.next(out.handle, b.path, trim, loudness(next.item.mediaId), nextToken)
                }) {
                if (gen == generation) {
                    attempt = EngineStep.EXO_BOUNDARY
                    log("TAPE_STARVED", "incoming")
                }
                return@launch
            }
            if (gen != generation) return@launch
            next.frames = b.frames
            incoming = b
            incomingToken = nextToken
            staged.addLast(Triple(next, b, nextToken))
            if (staged.size > 8) staged.removeFirst()
            invalidateState()
            plan(reuse)
            warmFollowing(token, items.indexOf(next))
        }
    }

    /**
     * Decodes the tape after [after] while [after] is still the incoming track. A short incoming track
     * (or a landing deep into it) can otherwise reach its end before its successor's tape is decoded:
     * staging only starts that decode at the handover, and with 14 s left on the M6 (vc142) the boundary
     * found no tape and handed playback back to ExoPlayer for the rest of the session. Local or fully
     * cached copies only (a stream is never fetched ahead), on the same serial [decode] lane, so the
     * staging decode that later asks for the same tape finds it complete instead of decoding it twice.
     */
    private fun warmFollowing(token: Long, after: Int) {
        val target = if (after >= 0) items.getOrNull(indexAfter(after))?.takeIf { it !== items[after] } else null
        if (followingEntry !== target) {
            followingTape = null
            followingEntry = target
        }
        if (target == null) return
        if (needsExoSource(target.item)) { followingTape = null; return }
        val uri = target.item.localConfiguration?.uri ?: run { followingTape = null; return }
        warming?.cancel()
        val warm = WarmDecode()
        warming = warm
        warm.job = scope.launch {
            val aborted = { warm.cancelled || !isActive || epoch != token || closed }
            val tape = withContext(decode) {
                if (aborted() || analyzer.tapeRefusal(target.item, streamAllowed = false) != null) return@withContext null
                runCatching { store.get(target.item.mediaId, uri, tapeDurationSeconds(target.item), 0L, null, aborted) }
                    .onFailure { android.util.Log.w("BitChordEngine", "Tape warm failed", it) }
                    .getOrNull()
            }
            if (aborted() || tape == null || followingEntry !== target) return@launch
            followingTape = tape
            maybeStartLookaheadStems()
        }
    }

    /** The track after B while A->B is armed: B and C queue entries in order. */
    private fun lookaheadTarget(): Pair<Entry, Entry>? {
        val bEntry = successor?.takeIf { items.contains(it) } ?: items.getOrNull(nextIndex()) ?: return null
        val bIndex = items.indexOf(bEntry)
        if (bIndex < 0) return null
        val cIndex = indexAfter(bIndex)
        if (cIndex !in items.indices) return null
        val cEntry = items[cIndex].takeIf { it !== bEntry } ?: return null
        return bEntry to cEntry
    }

    private fun dropFollowingTape() {
        followingTape = null
        followingEntry = null
    }

    /** The running lookahead goes on through this mix, up to [mixEndsAtMs] (elapsed realtime, known from the commit on). */
    private var lookaheadThroughMix = false
    @Volatile private var mixEndsAtMs: Long? = null

    private fun cancelLookaheadStems(reason: String) {
        val job = lookaheadStems ?: return
        if (job.isActive) {
            lookaheadStop?.set(reason)
            job.cancel()
        }
        lookaheadStems = null
        lookaheadAnchorKey = null
    }

    private fun emitLookaheadSkip(bId: String, cId: String, reason: String) {
        AutomixTelemetry.event("engine.stem_lookahead", mapOf(
            "stage" to "skipped", "pair" to "$bId->$cId", "outId" to bId, "inId" to cId,
            "reason" to reason,
        ))
    }

    private fun windowTelemetry(window: Pair<Double, Double>?): String? =
        window?.let { "${it.first}-${it.second}" }

    /**
     * Once A->B is settled and armed, speculate the exact stem windows the likely B->C
     * plan needs on the background stem lane, so B->C's normal exact-cache planning
     * finds them. Re-evaluated on arm, stem upgrade arm/miss, C's tape ready and C's
     * analysis update. All failures are silent skips with one telemetry reason; it never
     * arms, replans, issues a target, or touches [anchor].
     */
    private fun maybeStartLookaheadStems() {
        if (lookaheadStems?.isActive == true) return
        if (closed || committed || fading) return
        if (!armed || preparing || pendingReplan != null || pendingStemMix != null ||
            aStemTargetOpen || replanBuilding) return
        if (!enabled() || !analyzer.stemsEnabled()) return
        val a = active ?: return
        val b = incoming ?: return
        val out = output ?: return
        val plan = anchor?.takeIf { it.generation == generation } ?: return
        if (lookaheadAnchorKey == (generation to plan.planId)) return
        val entries = lookaheadTarget() ?: return
        val (bEntry, cEntry) = entries
        if (bEntry.item.mediaId != b.id) return
        val cTape = followingTape?.takeIf { followingEntry === cEntry && it.id == cEntry.item.mediaId } ?: return
        if (quality(b.id) != TrackAnalysis.QUALITY_FULL ||
            quality(cTape.id) != TrackAnalysis.QUALITY_FULL) return
        val commitAtMs = plan.frozenExitMs - MixMachineConfig.DEFAULT.commitLeadMs(plan.barDurationMs)
        if (out.source / 48 >= commitAtMs) return
        val bIndex = items.indexOf(bEntry)
        val cIndex = items.indexOf(cEntry)
        if (bIndex < 0 || cIndex < 0) return
        val prep = controller.enginePreparer() ?: return
        val request = controller.engineLookaheadRequest(
            this, bEntry.item, bIndex, cEntry.item, cIndex,
            positionSec = (plan.frozenEntryMs + plan.overlapDurationMs) / 1000.0,
            outDurationMs = b.frames / 48L,
            inDurationMs = cTape.frames / 48L,
        ) ?: run { emitLookaheadSkip(b.id, cTape.id, "no_request"); return }
        analyzer.stopStemPrefetchForPair(a.id, b.id)
        val gen = generation
        val epochToken = epoch
        val aRef = a
        val bRef = b
        val cRef = cTape
        val bId = b.id
        val cId = cTape.id
        val bAsset = b.asset
        val cAsset = cTape.asset
        val stop = AtomicReference<String?>(null)
        val throughMix = DevOverrides.qaStemsThroughMix()
        lookaheadThroughMix = throughMix
        mixEndsAtMs = null
        fun stillWanted(): Boolean {
            if (closed || generation != gen || epoch != epochToken || committed && !throughMix || fading) return false
            if (stop.get() != null) return false
            if (!enabled() || !analyzer.stemsEnabled()) return false
            if (active !== aRef || incoming !== bRef) return false
            if (followingEntry !== cEntry || followingTape !== cRef) return false
            if (anchor !== plan) return false
            if (!throughMix && (output?.source ?: Long.MAX_VALUE) / 48L >= commitAtMs) return false
            return true
        }
        fun unwanted(): String? = stop.get() ?: when {
            generation != gen || epoch != epochToken -> "superseded"
            committed && !throughMix -> "commit"
            fading -> "fallback"
            !enabled() -> "automix_off"
            !analyzer.stemsEnabled() -> "stems_off"
            anchor !== plan -> "anchor_changed"
            else -> if (stillWanted()) null else "pair_changed"
        }
        // Up to the commit; with [throughMix] up to the handover. The mix runs in wall time, so a pause makes this too small,
        // never too large.
        val remaining = {
            val ends = mixEndsAtMs
            val at = out.source / 48L
            (if (ends != null) ends - SystemClock.elapsedRealtime()
            else if (throughMix) plan.frozenExitMs + plan.overlapDurationMs - at else commitAtMs - at).coerceAtLeast(0L)
        }
        // B's own time between this mix's handover and the last moment its stems are of use.
        var afterHandover = 0L
        lookaheadAnchorKey = gen to plan.planId
        lookaheadStop = stop
        lookaheadStems = scope.launch {
            val windowReported = java.util.concurrent.atomic.AtomicBoolean(false)
            val onWindow: (TrackAnalyzer.PendingStemWindow, String, String?, Long) -> Unit = { window, result, reason, seconds ->
                windowReported.set(true)
                AutomixTelemetry.event("engine.stem_lookahead", mapOf(
                    "stage" to "window", "pair" to "$bId->$cId", "outId" to bId, "inId" to cId,
                    "trackId" to window.trackId, "windowStartSec" to window.start, "windowEndSec" to window.end,
                    "result" to result, "reason" to reason.orEmpty(), "seconds" to seconds / 1000.0,
                ))
            }
            try {
                val selected = withContext(Dispatchers.Default) {
                    prep.lookaheadStemPlan(request, plan, bRef.frames, cRef.frames)
                }
                if (!stillWanted()) {
                    emitLookaheadSkip(bId, cId, unwanted() ?: "cancelled")
                    return@launch
                }
                if (selected == null) {
                    emitLookaheadSkip(bId, cId, "no_plan")
                    return@launch
                }
                val hint = EngineStemTarget.from(selected, false)
                if (hint == null) {
                    emitLookaheadSkip(bId, cId, "no_stem_target")
                    return@launch
                }
                val windows = hint.estimatedWindows(bRef.seconds, cRef.seconds)
                if (windows.first == null && windows.second == null) {
                    emitLookaheadSkip(bId, cId, "no_windows")
                    return@launch
                }
                afterHandover = (hint.deadlineMs() - plan.frozenEntryMs - plan.overlapDurationMs - LOOKAHEAD_REPLAN_MS)
                    .coerceAtLeast(0L)
                lookaheadPrediction = LookaheadPrediction(
                    bId, cId, bAsset, cAsset, hint.recipeId, windows.first, windows.second,
                )
                val estimateMs = listOfNotNull(windows.first, windows.second).sumOf { window ->
                    analyzer.estimateStemWindowMs(window.second - window.first) ?: 0L
                }
                AutomixTelemetry.event("engine.stem_lookahead", mapOf(
                    "stage" to "start", "pair" to "$bId->$cId", "outId" to bId, "inId" to cId,
                    "recipe" to hint.recipeId,
                    "outWindow" to windowTelemetry(windows.first),
                    "inWindow" to windowTelemetry(windows.second),
                    "outStartSec" to windows.first?.first, "outEndSec" to windows.first?.second,
                    "inStartSec" to windows.second?.first, "inEndSec" to windows.second?.second,
                    "estimateMs" to estimateMs,
                    "secondsToCommit" to remaining() / 1000.0,
                    "secondsAfterHandover" to afterHandover / 1000.0, "throughMix" to throughMix,
                ))
                val outcome = withContext(Dispatchers.Default) {
                    analyzer.prepareLookaheadStems(
                        bRef, cRef, windows,
                        stillWanted = { stillWanted() },
                        remainingMs = { remaining() + afterHandover },
                        unwantedReason = { unwanted() },
                        onWindowOutcome = onWindow,
                    )
                }
                if (!windowReported.get() && outcome != StemPrepOutcome.READY) {
                    emitLookaheadSkip(bId, cId,
                        if (!stillWanted()) unwanted() ?: "cancelled" else outcome.name.lowercase())
                }
            } catch (cancelled: CancellationException) {
                if (!windowReported.get()) emitLookaheadSkip(bId, cId, stop.get() ?: unwanted() ?: "cancelled")
                throw cancelled
            } catch (error: Throwable) {
                if (!windowReported.get()) emitLookaheadSkip(bId, cId, error.javaClass.simpleName)
                android.util.Log.w("BitChordEngine", "Lookahead stems failed", error)
            } finally {
                if (lookaheadStop === stop) {
                    lookaheadStems = null
                    lookaheadStop = null
                }
            }
        }
    }

    /** One telemetry line at B->C's first real plan: predicted vs real windows and coverage. */
    private fun emitLookaheadUsed(a: Tape, b: Tape, plan: TransitionPlanV1) {
        val pred = lookaheadPrediction ?: return
        if (pred.bId != a.id || pred.cId != b.id || pred.bAsset != a.asset || pred.cAsset != b.asset) return
        lookaheadPrediction = null
        val target = EngineStemTarget.from(plan, plan.requiredStems.isNotEmpty())
        val real = target?.estimatedWindows(a.seconds, b.seconds)
        AutomixTelemetry.event("engine.stem_lookahead_used", mapOf(
            "pair" to "${a.id}->${b.id}", "outId" to a.id, "inId" to b.id,
            "recipe" to pred.recipe, "realRecipe" to plan.recipeId,
            "predictedOutWindow" to windowTelemetry(pred.outWindow),
            "predictedInWindow" to windowTelemetry(pred.inWindow),
            "realOutWindow" to windowTelemetry(real?.first),
            "realInWindow" to windowTelemetry(real?.second),
            "predictedOutCovered" to analyzer.lookaheadWindowCovered(a, pred.outWindow),
            "predictedInCovered" to analyzer.lookaheadWindowCovered(b, pred.inWindow),
            "realOutCovered" to analyzer.lookaheadWindowCovered(a, real?.first),
            "realInCovered" to analyzer.lookaheadWindowCovered(b, real?.second),
        ))
    }

    private fun restageIfSuperseded(tape: Tape): Boolean {
        if (committed || fading || armed || !tape.needsCanonicalRestage(analyzer::hasCanonicalTapeSource)) return false
        log("STANDBY_SOURCE_CHANGED")
        stage()
        return true
    }

    private fun plan(reuse: EngineSeekAssets? = null) {
        if (committed || fading || closed) return
        val a = active ?: return
        val b = incoming ?: return
        val out = output ?: return
        // The real bottom-rung transition: an equal-power fade at A's content end, armed in the
        // native engine now and replaced if any planned mix arms. False means this pair is a
        // genuinely gapless one (album in order, one song repeating, or no room for a fade).
        val crossfadeArmed = armFallback(a, out)
        // Recheck after the asynchronous native publication and on every later update.
        if (restageIfSuperseded(b)) return
        val activeMatches = matchesAnalysis(a)
        if (!activeMatches || !matchesAnalysis(b)) {
            // Never replace the track already being heard with another rendition.
            log("ANALYSIS_MISMATCH", if (activeMatches) "incoming" else "active")
            return
        }
        val prep = controller.enginePreparer() ?: return
        val gen = generation
        val request = controller.engineRequest(this)?.copy(machineGeneration = gen, sampleRate = 48000) ?: return
        if (request.outTrack.id != a.id || request.inTrack.id != b.id) return
        preparing = true
        analysisChanged = false
        var lastFailureWhy: String? = null
        val planned = quality(a.id) to quality(b.id)
        val prior = terminal
        val origin = base
        val outToken = activeToken
        val inToken = incomingToken
        val initial = attempt
        val seed = anchor
        scope.launch {
            var nextAssets: EngineSeekAssets? = null
            var dryPair: PreparedPair? = null
            var reused = false
            var tooLate = false
            val (step, selected) = withContext(Dispatchers.Default) {
                var current = initial
                var target = seed
                var retry = reuse
                var liveRequest = request
                while (gen == generation && current != EngineStep.GAPLESS && current != EngineStep.CROSSFADE) {
                    val started = SystemClock.elapsedRealtime()
                    var frozen: PreparedPair? = null
                    var why: String? = null
                    val cached = retry
                    retry = null
                    val session = runCatching {
                        if (cached != null) prep.seekSession(request, a, b, cached, { out.source / 48 },
                            aborted = { gen != generation }, ready = { frozen = it; target = it.transitionPlanV1 })
                        else prep.engineSession(liveRequest, a, b, prior, current, target, { target = it },
                            aborted = { gen != generation }, ready = { frozen = it }, refused = { why = it })
                    }.onFailure {
                        why = it.javaClass.simpleName + ":" + it.message?.take(80)
                        android.util.Log.w("Engine", "Prepare $current", it)
                    }.getOrNull()
                    val elapsed = SystemClock.elapsedRealtime() - started
                    val lead = target?.let { it.frozenExitMs - out.source / 48 }
                    if (session != null) {
                        try {
                            val sent = withContext(serial) {
                                if (gen != generation || b.needsCanonicalRestage(analyzer::hasCanonicalTapeSource) ||
                                    !matchesAnalysis(a) || !matchesAnalysis(b)) return@withContext false
                                if (cached != null) {
                                    val rebuilt = target ?: return@withContext false
                                    if (analysisChanged || rebuilt.generation != gen || rebuilt.frozenExitMs <= out.source / 48)
                                        return@withContext false
                                } else if (target?.let { it.frozenExitMs - out.source / 48 < REPLAN_ARM_MARGIN_MS } == true) {
                                    // Preparation ran into the exit: a fresh mix this close is abandoned whole, never squeezed in.
                                    tooLate = true
                                    return@withContext false
                                }
                                val renderer = session.renderer.takeForEngine()
                                renderer != 0L && NativeEngine.arm(out.handle, renderer, target?.planId.orEmpty(),
                                    gen, origin, session.handoverMixSec, session.handoverTrack, a.path, b.path, loudness(a.id), loudness(b.id),
                                    outToken, inToken)
                            }
                            if (sent && gen == generation) {
                                armedBassSwapHz = AudioOutputStatus.mixTransducerTrim().bassSwapHz
                                reused = cached != null
                                if (reused && target?.isFloor == true) current = EngineStep.FLOOR
                                // A user seek resets terminal continuity. Never carry a placement
                                // that depended on a different incoming handoff into that context.
                                if (prior == null) nextAssets = frozen?.let { EngineSeekAssets.capture(request, a, b, it) }
                                // Armed: publish it where devctl, flag reports and the inspector read mixes.
                                frozen?.let {
                                    target = it.transitionPlanV1 ?: target
                                    if (it.preparedSessionNoStem) dryPair = it
                                    prep.retainEngineMix(it)
                                }
                                break
                            }
                        } finally { session.close() }
                    }
                    if (cached != null) {
                        // A stale placement is not a failed upgrade. Start the normal search at the live position.
                        target = seed
                        liveRequest = request.copy(positionSec = out.source / 48000.0)
                        continue
                    }
                    val failedStep = current
                    val thermalDeferred = why == PairPreparer.THERMAL_DEFERRED_REASON
                    if (!thermalDeferred && !tooLate && why != null) lastFailureWhy = why
                    val reason = if (session == null) "prepare" else if (tooLate) "late" else "arm"
                    scope.launch {
                        if (gen == generation) {
                            if (thermalDeferred) {
                                heatDeferredGeneration = gen
                                log("ENGINE_THERMAL_DEFERRED",
                                    "step=$failedStep prepMs=$elapsed exitLeadMs=$lead", gen = gen)
                            } else {
                                log("ENGINE_ATTEMPT_MISSED",
                                    "step=$failedStep phase=$reason why=${why ?: "unknown"} prepMs=$elapsed exitLeadMs=$lead", gen = gen)
                            }
                        }
                    }
                    // Every lower step would be prepared against the same exit or thermal ceiling: the blend is given up whole.
                    if (tooLate || thermalDeferred) target = null
                    current = nextEngineStepAfterMiss(current, tooLate, thermalDeferred, trueGapless = !crossfadeArmed)
                }
                current to target
            }
            if (gen != generation) return@launch
            // A fallback fade or planned script took over while the ladder was still running:
            // its result can no longer arm anything and must not overwrite the live step.
            if (fading || committed) { preparing = false; return@launch }
            // While either track is still WAITING, ANALYSING or REFINING, a refused ladder is
            // not final: keep the pair pending and re-run it when the analysis update lands.
            // Never commit or announce GAPLESS (or a fallback crossfade) in that window.
            val pendingAnalysis = analysisPending(a, b)
            val settled = when {
                selected != null -> step
                step != EngineStep.EXO_BOUNDARY && pendingAnalysis -> EngineStep.UPGRADE
                // A real crossfade is armed, so a stale GAPLESS starting step is not a true gapless pair.
                step == EngineStep.GAPLESS && crossfadeArmed -> EngineStep.CROSSFADE
                else -> step
            }
            seekAssets = nextAssets.takeUnless { committed }
            if (reused) log("SEEK_REBUILT", "plan=${selected?.planId}")
            if (selected != null && anchor !== selected) cancelLookaheadStems("anchor_changed")
            anchor = selected
            if (selected != null) emitLookaheadUsed(a, b, selected)
            plannedQuality = planned.takeIf { selected != null }
            attempt = settled
            if (settled == EngineStep.GAPLESS) {
                gaplessCauseDetail = when {
                    request.albumOrder -> "album_order"
                    fallbackSkipReason != null -> fallbackSkipReason!!
                    lastFailureWhy?.contains("tempo", ignoreCase = true) == true -> "free_tempo"
                    lastFailureWhy?.contains("vocal", ignoreCase = true) == true -> "vocal_ending"
                    lastFailureWhy?.contains("mismatch", ignoreCase = true) == true ||
                        lastFailureWhy?.contains("source", ignoreCase = true) == true ||
                        lastFailureWhy?.contains("short", ignoreCase = true) == true -> "track_mismatch"
                    else -> lastFailureWhy?.takeIf { it.isNotBlank() } ?: "gapless"
                }
            }
            preparing = false
            if (armed) replanOnFullAnalysis()
            dryVariant = dryPair != null
            if (!committed && selected != null && (dryVariant || step == EngineStep.UPGRADE)) {
                val hint = EngineStemTarget.from(selected, dryVariant)
                if (hint != null) {
                    // arm() only queues the command. With a hot cache the dry receipt can arrive
                    // after preparation, so consume it before queuing a same-ID replacement.
                    val frozen = dryPair.takeIf { hint.samePlan }
                    val start = { tryStemUpgrade(request, selected, hint, frozen, a, b, out, origin, prior) }
                    if (armed) start() else afterDryArm = start
                }
            }
            maybeStartLookaheadStems()
            if (settled != step && selected == null) {
                log("ANALYSIS_PENDING", "step=$step out=${quality(a.id)} in=${quality(b.id)}")
            }
            if (settled == EngineStep.GAPLESS && restageIfSuperseded(b)) return@launch
            // An analysis update landed while the ladder was running: re-run immediately
            // instead of waiting for the next update. Otherwise a pending pair re-runs from
            // the analysisUpdates collector when the update arrives.
            if (selected == null && analysisChanged && !committed && !armed) {
                attempt = EngineStep.UPGRADE
                plan()
                return@launch
            }
            if (settled == EngineStep.CROSSFADE) {
                log("CROSSFADE_READY", "fallback=${crossfadeArmed} gen=$gen")
            } else if (settled == EngineStep.GAPLESS) {
                log("GAPLESS_READY")
            }
        }
    }

    /** True while either track has no settled analysis yet: WAITING, ANALYSING or REFINING. */
    private fun analysisPending(a: Tape, b: Tape): Boolean = analysisPending(a.id) || analysisPending(b.id)

    private fun analysisPending(id: String): Boolean {
        if (analyzer.isAnalysing(id)) return true
        val analysis = analyzer.analysisFor(id)
        return !analysis.isUsable && analysis.status != TrackAnalysis.STATUS_READY
    }

    /** Applies route-dependent output trims: mix limiter ceiling and phone-speaker bus high-pass. */
    private fun applyOutputTrims(out: EngineOutput, snapshot: AudioOutputStatus.Snapshot = AudioOutputStatus.current.value) {
        out.setLimiterCeiling(AudioOutputStatus.mixLimiterCeilingDb(snapshot))
        val trim = AudioOutputStatus.mixTransducerTrim(snapshot)
        out.setTransducerHighPassHz(trim.highPassHz)
        out.setTransducerBusTrim(trim.monoBass, trim.vocalPresenceDb, trim.midOverlapDipDb, trim.highShelfDb)
    }

    private fun quality(id: String): String = analyzer.analysisFor(id).takeIf { it.isUsable }
        ?.let { if (it.isComplete) TrackAnalysis.QUALITY_FULL else it.quality }.orEmpty()

    /**
     * Gives the native engine this pair's safety-net fade (see [fallbackFadeFor]) the moment B is loaded,
     * and again whenever the pair is re-planned or sought in. It only sounds when no planned mix is armed
     * at A's end, so a planned mix always replaces it, and its receipt (FALLBACK_ARMED) is what the
     * player then shows as the mix. Without it the floor was the gapless join: A to its end, then B.
     * That join is still right for an album played in order: those two songs belong together as recorded.
     */
    private fun armFallback(a: Tape, out: EngineOutput): Boolean {
        applyOutputTrims(out)
        if (committed || fading || closed || stopAfterTrack() || incoming == null) {
            crossfadeArmedGeneration = -1L
            return false
        }
        // One song on repeat would fade into itself; with no request the planner has no pair to mix; an
        // album played in order is two songs that belong together as recorded.
        val request = controller.engineRequest(this)
        val skipped = when {
            repeat == Player.REPEAT_MODE_ONE -> "repeat_one"
            request == null -> "no_request"
            request.albumOrder -> "album_order"
            else -> null
        }
        if (skipped != null) {
            crossfadeArmedGeneration = -1L
            fallbackSkipReason = skipped
            log("FALLBACK_SKIPPED", skipped)
            return false
        }
        fallbackSkipReason = null
        val gen = generation
        val analysis = analyzer.analysisFor(a.id).takeIf { it.isUsable }
        val fade = fallbackFadeFor(analysis, a.frames, out.source, NativeEngine.ringFrames() + 24_000L)
        if (fade == null) { crossfadeArmedGeneration = -1L; log("FALLBACK_SKIPPED", "no_room"); return false }
        crossfadeArmedGeneration = gen
        scope.launch {
            withContext(serial) {
                if (gen == generation && !committed && !closed) NativeEngine.fallbackFade(out.handle, gen, fade.startFrame, fade.lengthFrames)
            }
        }
        return true
    }

    /**
     * Re-plans an armed mix once when it was planned before the whole-track analysis of either deck and
     * that analysis has since landed, while the script is still withdrawable with room to prepare. A
     * stream's analysis is only requested after its tape decodes, and staging plans straight after that
     * decode, so B was planned on its head and tail alone: CRAZY -> Kerosene (vc145 flag) armed 120 s
     * early on 34 beats, struck on the last downbeat it knew and never saw the breakdown and drop.
     * The armed script keeps playing until the native engine accepts the replacement (its SCRIPT_ARMED
     * receipt); a failed, late or refused re-plan leaves it exactly as it was. A stem plan is kept.
     */
    private fun replanOnFullAnalysis() {
        val gen = generation
        val old = anchor ?: return
        val planned = plannedQuality ?: return
        if (!armed || committed || preparing || closed || replanGeneration == gen || pendingStemMix != null ||
            pendingReplan != null || old.generation != gen || !old.attachedStems.isNullOrEmpty()) return
        val a = active ?: return
        val b = incoming ?: return
        val out = output ?: return
        val now = quality(a.id) to quality(b.id)
        val full = TrackAnalysis.QUALITY_FULL
        if ((planned.first == full || now.first != full) && (planned.second == full || now.second != full)) return
        if (!matchesAnalysis(a) || !matchesAnalysis(b)) return
        val lead = old.frozenExitMs - out.source / 48
        if (lead < REPLAN_MIN_LEAD_MS) return
        val prep = controller.enginePreparer() ?: return
        val request = controller.engineRequest(this)
            ?.copy(machineGeneration = gen, sampleRate = 48000, positionSec = out.source / 48000.0) ?: return
        if (request.outTrack.id != a.id || request.inTrack.id != b.id) return
        replanGeneration = gen
        replanBuilding = true
        val prior = terminal
        val origin = base
        val outToken = activeToken
        val inToken = incomingToken
        fun expired() = generation != gen || committed || closed || anchor !== old
        log("ANALYSIS_REPLAN", "plan=${old.planId} planned=${planned.first}/${planned.second} " +
            "now=${now.first}/${now.second} exitLeadMs=$lead")
        scope.launch {
            val missed = try {
                withContext(Dispatchers.Default) {
                    var built: PreparedPair? = null
                    val session = prep.engineSession(request, a, b, prior, EngineStep.UPGRADE, null, {},
                        aborted = ::expired, ready = { built = it }) ?: return@withContext "prepare"
                    try {
                        val pair = built ?: return@withContext "prepare"
                        val plan = pair.transitionPlanV1 ?: return@withContext "prepare"
                        withContext(Dispatchers.Main.immediate) publish@{
                            if (expired() || pendingStemMix != null) return@publish "superseded"
                            if (plan.frozenExitMs - out.source / 48 < REPLAN_ARM_MARGIN_MS) return@publish "late"
                            // Install the receipt before submitting: the render thread may acknowledge first.
                            val pending = PendingReplan(pair, now) { startStemUpgrade(request, it, pair, a, b, out, origin, prior) }
                            pendingReplan = pending
                            val sent = withContext(serial) submit@{
                                if (expired() || !matchesAnalysis(a) || !matchesAnalysis(b) ||
                                    b.needsCanonicalRestage(analyzer::hasCanonicalTapeSource)) return@submit false
                                val renderer = session.renderer.takeForEngine()
                                renderer != 0L && NativeEngine.arm(out.handle, renderer, plan.planId, gen, origin,
                                    session.handoverMixSec, session.handoverTrack, a.path, b.path, loudness(a.id), loudness(b.id),
                                    outToken, inToken)
                            }
                            if (!sent && pendingReplan === pending) pendingReplan = null
                            if (sent) {
                                armedBassSwapHz = AudioOutputStatus.mixTransducerTrim().bassSwapHz
                                null
                            } else "arm"
                        }
                    } finally { session.close() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.javaClass.simpleName
            }
            if (generation == gen) {
                replanBuilding = false
                if (missed != null) log("ANALYSIS_REPLAN_MISSED", "reason=$missed")
                if (lookaheadStems?.isActive != true) maybeStartLookaheadStems()
            }
        }
    }

    /** Re-prepares an uncommitted armed script when switching between phone speaker (240 Hz) and other routes (150 Hz). */
    private fun replanForRouteTrim() {
        val gen = generation
        val old = anchor ?: return
        val planned = plannedQuality ?: return
        if (!armed || committed || fading || preparing || closed || pendingStemMix != null ||
            pendingReplan != null || old.generation != gen) return
        val a = active ?: return
        val b = incoming ?: return
        val out = output ?: return
        val lead = old.frozenExitMs - out.source / 48
        if (lead < REPLAN_MIN_LEAD_MS) return
        val prep = controller.enginePreparer() ?: return
        val request = controller.engineRequest(this)
            ?.copy(machineGeneration = gen, sampleRate = 48000, positionSec = out.source / 48000.0) ?: return
        if (request.outTrack.id != a.id || request.inTrack.id != b.id) return
        replanBuilding = true
        val targetBassSwapHz = AudioOutputStatus.mixTransducerTrim().bassSwapHz
        val prior = terminal
        val origin = base
        val outToken = activeToken
        val inToken = incomingToken
        fun expired() = generation != gen || committed || fading || closed || anchor !== old
        log("ROUTE_TRIM_REPLAN", "plan=${old.planId} fromHz=$armedBassSwapHz toHz=$targetBassSwapHz exitLeadMs=$lead")
        scope.launch {
            try {
                withContext(Dispatchers.Default) {
                    var built: PreparedPair? = null
                    val session = prep.engineSession(request, a, b, prior, EngineStep.UPGRADE, null, {},
                        aborted = ::expired, ready = { built = it }) ?: return@withContext
                    try {
                        val pair = built ?: return@withContext
                        val plan = pair.transitionPlanV1 ?: return@withContext
                        withContext(Dispatchers.Main.immediate) publish@{
                            if (expired() || pendingStemMix != null) return@publish
                            if (plan.frozenExitMs - out.source / 48 < REPLAN_ARM_MARGIN_MS) return@publish
                            val pending = PendingReplan(pair, planned) { startStemUpgrade(request, it, pair, a, b, out, origin, prior) }
                            pendingReplan = pending
                            val sent = withContext(serial) submit@{
                                if (expired() || !matchesAnalysis(a) || !matchesAnalysis(b)) return@submit false
                                val renderer = session.renderer.takeForEngine()
                                renderer != 0L && NativeEngine.arm(out.handle, renderer, plan.planId, gen, origin,
                                    session.handoverMixSec, session.handoverTrack, a.path, b.path, loudness(a.id), loudness(b.id),
                                    outToken, inToken)
                            }
                            if (sent) armedBassSwapHz = targetBassSwapHz
                            else if (pendingReplan === pending) pendingReplan = null
                        }
                    } finally { session.close() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Leave the existing armed script untouched if route-trim re-preparation fails.
            } finally {
                if (generation == gen) {
                    replanBuilding = false
                    if (lookaheadStems?.isActive != true) maybeStartLookaheadStems()
                }
            }
        }
    }

    /** The stem target of a re-planned mix the engine has just taken, if that plan names one. */
    private fun startStemUpgrade(request: PrepRequest, plan: TransitionPlanV1, pair: PreparedPair, a: Tape, b: Tape,
        out: EngineOutput, origin: Long, prior: TerminalHandoffState?) {
        val dry = pair.preparedSessionNoStem
        val hint = EngineStemTarget.from(plan, dry) ?: return
        tryStemUpgrade(request, plan, hint, pair.takeIf { dry && hint.samePlan }, a, b, out, origin, prior)
    }

    /** The ranker's assumed winner is a prefetch hint, never permission to play it. Keep the
     * working dry renderer installed while the ordinary exact-cache planner and verifier run. */
    private fun tryStemUpgrade(request: PrepRequest, dry: TransitionPlanV1, hint: EngineStemTarget,
        frozen: PreparedPair?, a: Tape, b: Tape, out: EngineOutput, origin: Long, prior: TerminalHandoffState?) {
        val gen = dry.generation
        var issued: StemToken? = null
        // Closes THIS attempt in the schedule gate. A re-planned mix issues a newer target in the same
        // generation, so once a token exists only the token may close it: a late miss leaves the newer one alone.
        fun close() = issued?.let { analyzer.onStemAttemptClosed(it) } ?: analyzer.onStemAttemptClosed(a.id, b.id, gen)
        fun missed(reason: String, detail: String = "") {
            aStemTargetOpen = false
            close()
            if (generation == gen) {
                log("STEM_UPGRADE_MISSED",
                    "reason=$reason $detail recipe=${hint.recipeId} exit=${hint.exitMs} cue=${hint.entryMs}")
                scope.launch { maybeStartLookaheadStems() }
            }
        }
        if (request.preferNoStemVariant || !analyzer.stemsEnabled()) {
            missed("stems_disabled", "preferNoStem=${request.preferNoStemVariant}")
            return
        }
        val prep = controller.enginePreparer() ?: run { missed("no_preparer"); return }
        val outToken = activeToken
        val inToken = incomingToken
        val cutoff = hint.deadlineMs()
        fun expired() = generation != gen || committed || out.source / 48 >= cutoff
        fun expiryReason() = when {
            generation != gen -> "superseded"
            committed -> "committed"
            out.source / 48 >= cutoff -> "deadline"
            else -> null
        }
        if (expired()) {
            missed(expiryReason() ?: "expired", "posMs=${out.source / 48} cutoffMs=$cutoff")
            return
        }
        // Wave 6: issuing the target supersedes generic prefetch for this pair in
        // the schedule gate (its tiles no longer serve any purpose the exact
        // windows do not), and arms the pair's cutoff for measured estimates.
        // The token keys every later gate decision to THIS attempt.
        val stemToken = analyzer.onStemTargetIssued(a.id, b.id, gen)
        issued = stemToken
        aStemTargetOpen = true
        log("STEM_TARGET", "recipe=${hint.recipeId} exit=${hint.exitMs} cue=${hint.entryMs} samePlan=${hint.samePlan} " +
            "decks=${hint.requiredStemDecks.joinToString(",")} purpose=target cutoffMs=$cutoff transitionStartMs=${hint.exitMs}")
        scope.launch {
            try {
                var refusedBy: String? = null
                val targeted = withContext(Dispatchers.Default) {
                    val (outgoing, incoming) = if (frozen != null) {
                        if (frozen.outPcmVersion != a.asset || frozen.inPcmVersion != b.asset ||
                            frozen.outRegion?.assetVersion != a.asset || frozen.inRegion?.assetVersion != b.asset) return@withContext false
                        StemWindowPlanner.frozenStemWindows(frozen) ?: return@withContext false
                    } else hint.estimatedWindows(a.seconds, b.seconds)
                    val prepOutcome = analyzer.prepareEngineStems(
                        a, b, outgoing, incoming, { !expired() },
                        // Deadline (commit cutoff) governs expiry and measured estimates;
                        // the exit is the transition start the 45 s cold lead rule judges.
                        cutoffMs = cutoff, transitionStartMs = hint.exitMs,
                        token = stemToken, frozenPlan = frozen != null,
                    )
                    refusedBy = when (prepOutcome) {
                        StemPrepOutcome.SCHEDULE_REFUSED -> "schedule_refused"
                        StemPrepOutcome.BUDGET_DEFERRED -> "stem_budget"
                        else -> null
                    }
                    true
                }
                refusedBy?.let { reason ->
                    // The gate refused/stopped the windows (purpose gone, measured
                    // estimate cannot beat the cutoff, or no memory, heat or battery for
                    // a separation; soak 5: 18 of 19 targets): the replan below could only
                    // miss without its stems, so skip it and report the true reason
                    // (expiry first: committed/deadline stops are not refusals).
                    missed(expiryReason() ?: reason, "posMs=${out.source / 48} cutoffMs=$cutoff")
                    return@launch
                }
                if (!targeted) {
                    missed("targeted_windows_unavailable", "samePlan=${hint.samePlan}")
                    return@launch
                }
                if (expired() || !armed || anchor !== dry || !analyzer.stemsEnabled()) {
                    missed(expiryReason() ?: when {
                        !armed -> "not_armed"
                        anchor !== dry -> "anchor_changed"
                        else -> "stems_disabled"
                    }, "posMs=${out.source / 48} cutoffMs=$cutoff")
                    return@launch
                }
                val live = controller.engineRequest(this@EnginePlayer)?.copy(machineGeneration = gen, sampleRate = 48000)
                    ?: run { missed("no_live_request"); return@launch }
                val changes = request.changesFor(live)
                if (changes.isNotEmpty()) {
                    missed("request_changed", "changed=$changes livePos=${live.positionSec} reqPos=${request.positionSec}")
                    return@launch
                }
                // Wave 6: measure stems-ready → pair-built (the replan/build the
                // schedule gate counts against the cutoff on later attempts).
                val replanBeganMs = android.os.SystemClock.elapsedRealtime()
                withContext(Dispatchers.Default) {
                    var built: PreparedPair? = null
                    val session = if (frozen != null) prep.engineStemSession(frozen, ::expired) { built = it }
                        else prep.engineSession(live, a, b, prior, EngineStep.UPGRADE, null, {},
                            aborted = ::expired, ready = { built = it })
                    if (session == null) {
                        missed(expiryReason() ?: "no_upgrade_session", "posMs=${out.source / 48} cutoffMs=$cutoff")
                        return@withContext
                    }
                    try {
                        val pair = built ?: run {
                            missed(expiryReason() ?: "no_built_pair", "posMs=${out.source / 48} cutoffMs=$cutoff")
                            return@withContext
                        }
                        analyzer.recordStemReplanMs(
                            android.os.SystemClock.elapsedRealtime() - replanBeganMs,
                            frozenPlan = frozen != null,
                        )
                        val plan = pair.transitionPlanV1 ?: run {
                            missed(expiryReason() ?: "no_transition_plan", "posMs=${out.source / 48} cutoffMs=$cutoff")
                            return@withContext
                        }
                        if (pair.preparedSessionNoStem) {
                            missed("prepared_session_no_stem", "plan=${plan.planId} recipe=${plan.recipeId}")
                            return@withContext
                        }
                        hint.refusalReason(plan)?.let { refusal ->
                            missed("accepts_refused", "refusal=$refusal plan=${plan.planId} " +
                                "planRecipe=${plan.recipeId} planExit=${plan.frozenExitMs} " +
                                "planEntry=${plan.frozenEntryMs} planOverlap=${plan.overlapDurationMs}")
                            return@withContext
                        }
                        if (!session.attachedRenderStems.containsAll(plan.requiredStems)) {
                            missed("render_stems_not_attached",
                                "plan=${plan.planId} missing=${plan.requiredStems - session.attachedRenderStems}")
                            return@withContext
                        }
                        val deadline = hint.deadlineMs(plan)
                        withContext(Dispatchers.Main.immediate) publish@{
                            val changed = controller.engineRequest(this@EnginePlayer)
                                ?.copy(machineGeneration = gen, sampleRate = 48000)
                                ?.let { request.changesFor(it) } ?: "no_request"
                            if (expired() || !armed || anchor !== dry || !analyzer.stemsEnabled() || changed.isNotEmpty()) {
                                missed(expiryReason() ?: when {
                                    !armed -> "not_armed"
                                    anchor !== dry -> "anchor_changed"
                                    !analyzer.stemsEnabled() -> "stems_disabled"
                                    else -> "request_changed:$changed"
                                }, "posMs=${out.source / 48} cutoffMs=$cutoff deadlineMs=$deadline")
                                return@publish
                            }
                            // Install the receipt before submitting: the render thread may acknowledge
                            // the swap before the control coroutine resumes. Never withdraw the dry slot.
                            pendingStemMix = pair
                            var submitRefusal = ""
                            val sent = withContext(serial) submit@{
                                if (expired() || out.source / 48 >= deadline || !matchesAnalysis(a) || !matchesAnalysis(b) ||
                                    b.needsCanonicalRestage(analyzer::hasCanonicalTapeSource)) {
                                    submitRefusal = when {
                                        expiryReason() != null -> expiryReason()!!
                                        out.source / 48 >= deadline -> "deadline"
                                        !matchesAnalysis(a) -> "analysis_a_changed"
                                        !matchesAnalysis(b) -> "analysis_b_changed"
                                        else -> "canonical_restage_needed"
                                    } + " posMs=${out.source / 48} deadlineMs=$deadline"
                                    return@submit false
                                }
                                val renderer = session.renderer.takeForEngine()
                                renderer != 0L && NativeEngine.arm(out.handle, renderer, plan.planId, gen, origin,
                                    session.handoverMixSec, session.handoverTrack, a.path, b.path, loudness(a.id), loudness(b.id),
                                    outToken, inToken)
                            }
                            if (!sent) {
                                if (pendingStemMix === pair) pendingStemMix = null
                                missed("submit_refused", submitRefusal.ifEmpty { "arm_refused" } + " plan=${plan.planId}")
                            }
                        }
                    } finally { session.close() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Close this attempt in the schedule gate even on the exception path,
                // or same-pair prefetch stays superseded until commit/new generation.
                aStemTargetOpen = false
                close()
                if (generation == gen) {
                    log("STEM_UPGRADE_MISSED", e.javaClass.simpleName)
                    scope.launch { maybeStartLookaheadStems() }
                }
            }
        }
    }

    private fun onEvent(v: LongArray, text: String) {
        val name = NAMES[v[0].toInt()]
        // A boundary names the tape it moved to after a third bar; the rest is the script id and detail.
        val info = text.split('|').take(2).joinToString("|")
        val heardIn = text.split('|').getOrNull(2)?.takeIf { it.isNotEmpty() }
        if (v[2] == generation && (name == "SCRIPT_ARMED" || name == "SWAP_REFUSED")) {
            pendingReplan?.takeIf { it.pair.transitionPlanV1?.planId == info.substringBefore('|') }?.let { replan ->
                val pair = replan.pair
                pendingReplan = null
                if (name == "SCRIPT_ARMED") {
                    cancelLookaheadStems("anchor_changed")
                    anchor = pair.transitionPlanV1
                    plannedQuality = replan.quality
                    dryVariant = pair.preparedSessionNoStem
                    seekAssets = null
                    controller.enginePreparer()?.retainEngineMix(pair)
                    log("ANALYSIS_REPLAN_ARMED", "plan=${anchor?.planId} technique=${anchor?.choreography?.technique}")
                    // H3: the anchor this stem target was computed for is replaced;
                    // close the attempt so separation stops instead of running to
                    // a pointless anchor_changed miss. On SWAP_REFUSED the engine
                    // keeps the old armed anchor, so the target stays valid and
                    // must NOT be closed here (review 2, N3).
                    active?.let { a -> incoming?.let { b -> analyzer.onStemAttemptClosed(a.id, b.id, v[2]) } }
                    aStemTargetOpen = false
                    // The plan that replaced it may want stems of its own. Nothing else asks for them.
                    if (!committed) anchor?.let(replan.upgradeStems)
                }
            }
            pendingStemMix?.takeIf { it.transitionPlanV1?.planId == info.substringBefore('|') }?.let { pair ->
                pendingStemMix = null
                aStemTargetOpen = false
                if (name == "SWAP_REFUSED") {
                    active?.let { a -> incoming?.let { b -> analyzer.onStemAttemptClosed(a.id, b.id, v[2]) } }
                }
                if (name == "SCRIPT_ARMED") {
                    cancelLookaheadStems("anchor_changed")
                    anchor = pair.transitionPlanV1
                    dryVariant = false
                    seekAssets = null
                    controller.enginePreparer()?.retainEngineMix(pair)
                    log("STEM_UPGRADE_ARMED", "plan=${anchor?.planId} attached=${anchor?.attachedStems?.size}")
                }
            }
        }
        val attached = anchor?.takeIf { it.generation == v[2] && it.planId == info.substringBefore('|') }?.attachedStems
        val variant = when {
            attached == null -> "unknown"
            dryVariant -> "dry"
            attached.isNotEmpty() -> "stems"
            else -> "stemless"
        }
        log(name, "fingerprint=$info kind=$attempt variant=$variant attached=${attached?.size ?: "unknown"} origin=${v[3]} horizon=${v[4]} FAC=${v[5]} " +
            "source=${v[6]} terminal=${v.drop(7)}", v[1], v[2].takeIf { it != 0L } ?: generation)
        when (name) {
            "SCRIPT_ARMED" -> if (v[2] == generation) {
                armed = true
                entryFrame = v[6]
                val start = afterDryArm
                afterDryArm = null
                if (anchor?.planId == info.substringBefore('|')) start?.invoke()
                replanOnFullAnalysis()
                maybeStartLookaheadStems()
            }
            "SWAP_REFUSED" -> if (v[2] == generation) {
                if (!committed && !armed) {
                    afterDryArm = null
                    attempt = MixMachine.engineStep(true, null, attempt)
                    plan()
                } else if (armed && !committed) {
                    maybeStartLookaheadStems()
                }
            }
            "SCRIPT_COMMITTED" -> if (v[2] == generation) {
                // The engine commits a fraction of a second before the exit, not a commit lead before it.
                if (lookaheadThroughMix) anchor?.let {
                    val toExit = (it.frozenExitMs - (output?.source ?: 0L) / 48L)
                        .coerceIn(0L, MixMachineConfig.DEFAULT.commitLeadMs(it.barDurationMs))
                    mixEndsAtMs = SystemClock.elapsedRealtime() + toExit + it.overlapDurationMs
                } else cancelLookaheadStems("commit")
                aStemTargetOpen = false
                committed = true; seekAssets = null; pendingStemMix = null; pendingReplan = null
                // Wave 6 schedule gate: this attempt's stem purpose ends at commit,
                // and later-pair prefetch stays off the cores until handover —
                // tied to this generation, so any newer generation expires it.
                active?.let { a -> incoming?.let { b -> analyzer.onStemCommit(a.id, b.id, v[2]) } }
            }
            "SCRIPT_STARTED" -> if (v[2] == generation) {
                if (!lookaheadThroughMix) cancelLookaheadStems("started")
                aStemTargetOpen = false
                active?.let { a -> incoming?.let { b -> analyzer.onStemAttemptClosed(a.id, b.id, v[2]) } }
            }
            "FALLBACK_ARMED" -> if (v[2] == generation) crossfadeArmedGeneration = v[2]
            "FALLBACK_STARTED" -> if (v[2] == generation) {
                cancelLookaheadStems("fallback")
                fading = true; attempt = EngineStep.CROSSFADE
            }
            "FALLBACK_REFUSED" -> if (v[2] == generation) {
                crossfadeArmedGeneration = -1L
                if (info.endsWith("no_standby") && incoming != null && !armed) {
                    // The engine moved on to B's deck under a seek that still named the old one (the same song
                    // twice in a row): what stood by is gone. Load it again rather than reach the end with nothing.
                    incoming = null
                    stage()
                } else if (info.endsWith("past_start") && !armed && !committed && attempt == EngineStep.CROSSFADE) {
                    // The fade start was already behind the playhead: only now is the join a true gapless cut.
                    attempt = EngineStep.GAPLESS
                    log("CROSSFADE_REFUSED", info)
                }
            }

            "HANDOVER", "GAPLESS_BOUNDARY", "QUEUE_ENDED" -> {
                boundary = v
                boundaryIn = heardIn
                boundaryTimeline = timeline
                boundaryWasFallbackFade = name == "GAPLESS_BOUNDARY" && info.endsWith("|fallback_fade")
                // Wave 6 schedule gate: the commit→handover interval ends here;
                // prefetch for the next pair may resume. The handed-over attempt
                // closes (roles swap in cross(), after this event is recorded).
                // Generation-guarded like the commit/start calls: a stale boundary
                // must never close or revive the current attempt.
                if (v[2] == generation) {
                    cancelLookaheadStems("handover")
                    aStemTargetOpen = false
                    active?.let { a -> incoming?.let { b -> analyzer.onStemHandover(a.id, b.id, v[2]) } }
                }
            }
        }
    }

    /**
     * Copies the engine's live mix ([NativeEngine.live]) into [timeline]: the only writer. Once B is
     * shown ([presented]) the timeline stays as it was until [cross] moves the engine's own bookkeeping.
     */
    private fun adopt(v: LongArray) {
        if (presented != null) return
        val state = v[0].toInt()
        val a = active
        val b = incoming
        // The renderer already released the script. Retain only the matching
        // running timeline until cross() consumes the buffered tail.
        if (state == LIVE_NONE && mixTimeline?.ownsHandover(boundary) == true) return
        if (state == LIVE_NONE || v[1] != generation || a == null || b == null || v[5] < 0 || v[6] < 0) {
            timeline = null
            return
        }
        val safetyNet = state == LIVE_FALLBACK_ARMED || state == LIVE_FALLBACK_RUNNING
        val id = if (safetyNet) "fallback-${v[1]}" else
            listOfNotNull(anchor?.planId, pendingStemMix?.transitionPlanV1?.planId, pendingReplan?.pair?.transitionPlanV1?.planId)
                .firstOrNull { scriptIdHash(it) == v[2] } ?: "script-${v[2]}"
        val bpm = analyzer.analysisFor(a.id).takeIf { it.isUsable }?.bpm?.takeIf { it in 60.0..200.0 }
        val next = MixTimeline(id, generation, a.id, b.id, firstIn = v[5], takeover = v[6], outSilent = maxOf(v[7], v[6]),
            handover = v[4], takeoverInSource = v[8], barMs = bpm?.let { (240_000 / it).toLong() } ?: 0L,
            safetyNet = safetyNet, running = state == LIVE_RUNNING || state == LIVE_FALLBACK_RUNNING,
            origin = v[3])
        if (next != timeline) timeline = next
    }

    /**
     * B has taken the room: from here the player names B, shows B's cover and B's own position, while
     * the native engine goes on rendering A's tail to its handover. [cross] then only moves the engine's
     * own bookkeeping; the listener saw the change where they heard it.
     */
    private fun present(t: MixTimeline, heard: Long) {
        if (stopAfterTrack()) return
        val next = successor?.takeIf { items.contains(it) } ?: items.getOrNull(nextIndex()) ?: return
        if (next.item.mediaId != t.inId) return
        presented = next
        presentedHeardFrame = heard
        positionEvent = Player.DISCONTINUITY_REASON_AUTO_TRANSITION
        log("TAKEOVER_SHOWN", "plan=${t.id} safetyNet=${t.safetyNet} in=${t.inId} source=${t.takeoverInSource} " +
            "targetFrame=${t.takeover} heardFrame=$heard", heard + LATENCY, t.generation, takeoverLagFrames = heard - t.takeover)
        invalidateState()
    }

    private fun cross(v: LongArray) {
        val heardIn = boundaryIn
        val activeTimeline = timeline ?: boundaryTimeline
        val wasFallbackFade = boundaryWasFallbackFade
        val wasFading = fading
        val heardTakeover = presentedHeardFrame
        boundary = null
        boundaryIn = null
        boundaryTimeline = null
        boundaryWasFallbackFade = false
        fading = false
        seeking?.cancel()
        inPlaceSeeking = false
        seekEpoch++
        live?.cancel()
        live = null
        if (stopAfterTrack()) {
            // The sleep timer's pause at the end of the song: nothing of the mix it stopped is left to show.
            anchor = null
            armed = false
            committed = false
            timeline = null
            presented = null
            presentedHeardFrame = null
            shownScriptMs = -1L
            pruned = false
            play = false
            intentReason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
            targetMs = ownEnd(v)?.div(48) ?: position()
            state = Player.STATE_ENDED
            focus.release()
            syncPlay()
            invalidateState()
            return
        }
        if (heardIn != null && heardIn != incoming?.path) {
            // The queue changed too late to change the mix. The song that is sounding is the current one, and
            // the edited queue follows it, as [edit] does for a mix it knows is committed.
            val late = staged.lastOrNull { it.second.path == heardIn }
            log("LATE_EDIT_LANDED", "heard=${late?.first?.item?.mediaId} expected=${incoming?.id}")
            if (late != null) {
                val playing = items.getOrNull(index)
                if (late.first !== playing) {
                    items.remove(late.first)
                    index = items.indexOf(playing).coerceAtLeast(0)
                    items.add(minOf(index + 1, items.size), late.first)
                }
                successor = late.first
                incoming = late.second
                incomingToken = late.third
            }
        }
        staged.clear()
        // A pruned outgoing song leaves [index] on B already: B is the next, never the song after it.
        val next = successor?.let { items.indexOf(it) }?.takeIf { it >= 0 && (heardIn != null || pruned) } ?: nextIndex()
        if (next < 0) {
            targetMs = ownEnd(v)?.div(48) ?: position()
            state = Player.STATE_ENDED
            focus.release()
            syncPlay()
            invalidateState()
            return
        }
        val b = incoming
        val handover = v[0] == 5L
        val activePlan = anchor?.takeIf { armed || committed }
        if (handover && presented == null) log("HANDOVER_WITHOUT_PRESENT", frame = v[1], gen = v[2])
        if (handover) {
            activePlan?.let {
                val matched = activeTimeline?.takeIf { t -> t.generation == it.generation }
                val planVerdict = if (it.isFloor) MixVerdict.Floor(it) else MixVerdict.Planned(it)
                val dspAssist = automixDspAssistFor(it, planVerdict)
                val receipt = EngineMixReceipt(
                    planId = it.planId,
                    generation = it.generation,
                    outcome = "DONE",
                    safetyNet = matched?.safetyNet ?: false,
                    originFrame = matched?.origin ?: -1L,
                    firstInFrame = matched?.firstIn ?: -1L,
                    takeoverFrame = matched?.takeover ?: -1L,
                    handoverFrame = v[1],
                    heardTakeoverFrame = heardTakeover,
                    plannedOverlapMs = it.overlapDurationMs,
                    activeDspAssist = dspAssist.label,
                    executionProvider = automixExecutionProvider(dspAssist).label,
                )
                handedOver = Triple(it.planId, it.generation, v[1])
                completedFeedback = if (receipt.safetyNet) null else it to receipt
                controller.enginePreparer()?.completeEngineMix(it, outcome = "DONE", receipt = receipt)
            }
        } else if (activePlan != null || (activeTimeline?.safetyNet == true && (wasFading || wasFallbackFade || activeTimeline.running))) {
            val plan = activePlan ?: activeTimeline!!.let { t ->
                TransitionPlanV1(
                    planId = t.id,
                    generation = t.generation,
                    outTrackId = t.outId,
                    inTrackId = t.inId,
                    djLevel = CoreDjLevel.SUBTLE,
                    geometry = TransitionGeometry.STRAIGHT,
                    frozenExitMs = (t.firstIn / 48L).coerceAtLeast(0L),
                    frozenEntryMs = 0L,
                    swapDownbeatMs = (t.takeover / 48L).coerceAtLeast(0L),
                    overlapDurationMs = EngineMixReceipt.computeActualHeardOverlapMs(t.firstIn, t.handover),
                    barDurationMs = t.barMs.coerceAtLeast(500L),
                    recipeId = "FALLBACK_FADE",
                    recipeName = "Safety-net crossfade",
                    isLastResort = true,
                )
            }
            val matched = activeTimeline?.takeIf { t -> activePlan == null || t.generation == activePlan.generation }
            val fallbackVerdict = MixVerdict.Floor(plan = plan, detail = "fallback_crossfade")
            val fallbackAssist = automixDspAssistFor(plan, fallbackVerdict)
            val receipt = EngineMixReceipt(
                planId = plan.planId,
                generation = plan.generation,
                outcome = "FALLBACK",
                safetyNet = matched?.safetyNet ?: (wasFallbackFade || wasFading),
                originFrame = matched?.origin ?: -1L,
                firstInFrame = matched?.firstIn ?: -1L,
                takeoverFrame = matched?.takeover ?: -1L,
                handoverFrame = v[1],
                heardTakeoverFrame = heardTakeover,
                plannedOverlapMs = plan.overlapDurationMs,
                activeDspAssist = fallbackAssist.label,
                executionProvider = automixExecutionProvider(fallbackAssist).label,
            )
            completedFeedback = null
            controller.enginePreparer()?.completeEngineMix(plan, outcome = "FALLBACK", receipt = receipt)
        }
        val needsResolver = needsExoSource(items[next].item)
        if (b == null || v[0] == 8L || !enabled() || needsResolver) {
            output?.playing = false
            val pos = if (handover) v[7] / 48 else 0L
            val refused = items[next].item.mediaId.takeIf { enabled() && !needsResolver }
            if (onBoundaryFallback != null) {
                onBoundaryFallback.invoke(next, pos, refused, false, true)
            } else {
                fallback(next, pos, refused, false)
            }
            return
        }
        committed = false
        armed = false
        pruned = false
        active = b
        activeToken = incomingToken
        incomingToken = 0L
        terminal = if (handover) TerminalHandoffState(v[7], v[8], v[9], v[10], v[11], v[12]) else null
        base = v[1] - if (handover) v[7] else v[6]
        index = items.indexOf(successor).takeIf { it >= 0 } ?: next
        successor = null
        incoming = null
        // Shown at the takeover already: the item and its position carry on without a second transition.
        val shown = presented != null && shownIndex() == index
        presented = null
        presentedHeardFrame = null
        timeline = null
        shownScriptMs = -1L
        if (!shown) positionEvent = Player.DISCONTINUITY_REASON_AUTO_TRANSITION
        invalidateState()
        stage()
    }

    private fun bufferedPositionMs(): Long {
        val pos = shownPosition()
        val frames = items.getOrNull(shownIndex())?.frames ?: 0L
        return if (frames > 0L) maxOf(pos, frames / 48L) else pos
    }

    override fun getState(): State {
        // Shown position travels only through the content-position supplier below: readers
        // (the UI poll, the session at its own publish instants) pull the atomic clock pair
        // on demand. Building state must not evaluate it eagerly or emit anything for
        // position alone — transport-state emissions stay event-driven, exactly as before.
        val builder = State.Builder().setAvailableCommands(commands)
            .setPlaylist(items.map { e -> MediaItemData.Builder(e).setMediaItem(e.item).setIsSeekable(true)
                .setDurationUs(durationUs(e))
                .build() })
            .setPlaylistMetadata(playlistMeta)
            .setCurrentMediaItemIndex(shownIndex()).setContentPositionMs { shownPosition() }
            .setContentBufferedPositionMs { bufferedPositionMs() }
            .setPlayWhenReady(play, intentReason).setPlaybackState(state).setRepeatMode(repeat)
            .setShuffleModeEnabled(shuffle).setVolume(gain).setAudioSessionId(sessionId)
        positionEvent?.let { builder.setPositionDiscontinuity(it, shownPosition()); positionEvent = null }
        return builder.build()
    }
    /** A tape still decoding reports only what it has written so far (about 0.5 s when the source
     * gave no length up front), and an online item usually carries no length in its metadata. Either
     * alone left the bar at 0:00 until the whole tape was decoded, and for good when that decode never
     * finished. The longest of what is known is right in every case: a partial tape never exceeds the
     * song, and a complete one is the song. */
    private fun durationUs(e: Entry): Long {
        val tapeMs = if (e.frames > 0) e.frames / 48 else 0L
        val knownMs = e.item.mediaMetadata.durationMs?.takeIf { it > 0 }
            ?: handedLengthMs[e.item.mediaId]
            ?: (analyzer.analysisFor(e.item.mediaId).duration * 1000).toLong().takeIf { it > 0 }
            ?: runCatching { e.item.localConfiguration?.uri?.getQueryParameter("d")?.toDoubleOrNull() }
                .getOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let { (it * 1000.0).toLong() }
            ?: 0L
        val ms = maxOf(tapeMs, knownMs)
        return if (ms > 0) ms * 1000 else C.TIME_UNSET
    }
    private fun done(): ListenableFuture<*> = Futures.immediateVoidFuture()
    override fun handleSetPlaylistMetadata(playlistMetadata: MediaMetadata): ListenableFuture<*> {
        playlistMeta = playlistMetadata
        return done()
    }
    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        focusRefused = false
        play = playWhenReady
        intentReason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
        if (!play) focus.release()
        syncPlay()
        return done()
    }
    override fun handlePrepare(): ListenableFuture<*> {
        if (state == Player.STATE_IDLE) move(index, targetMs, false)
        return done()
    }
    override fun handleSetVolume(volume: Float): ListenableFuture<*> {
        gain = volume
        output?.volume = volume * ducking
        return done()
    }
    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        repeat = repeatMode
        if (successor !== items.getOrNull(nextIndex())) stage() else cancelLookaheadStems("queue_edit")
        return done()
    }
    override fun handleSetShuffleModeEnabled(enabled: Boolean): ListenableFuture<*> {
        shuffle = enabled // SessionPlayer owns physical queue order.
        return done()
    }
    private fun seekInPlace(ms: Long) {
        val tape = active ?: run { move(index, ms, false); return }
        val out = output ?: run { move(index, ms, false); return }
        val entry = items.getOrNull(index) ?: return
        seeking?.cancel()
        cancelLookaheadStems("seek")
        // A handover or boundary noted before this seek no longer describes where the engine is going.
        boundary = null
        boundaryIn = null
        boundaryTimeline = null
        boundaryWasFallbackFade = false
        val deckToken = activeToken
        val token = epoch
        val sToken = ++seekEpoch
        val clampedMs = ms.coerceAtLeast(0L)
        val frame = (clampedMs * 48L).coerceIn(0L, tape.frames)
        targetMs = frame / 48L
        // Report the landed target synchronously to SimpleBasePlayer/StableSessionPlayer so
        // MediaController, PlayerScrub and LyricClock anchor on the real seek target immediately.
        inPlaceSeeking = true
        positionEvent = Player.DISCONTINUITY_REASON_SEEK
        seeking = scope.launch {
            yield()
            if (epoch != token || seekEpoch != sToken || closed) return@launch
            val (start, keptArmed) = try {
                withContext(serial) {
                    if (epoch != token || seekEpoch != sToken || closed) return@withContext -1L to false
                    val result = out.seekActive(tape, frame, loudness(entry.item.mediaId), deckToken)
                    if (epoch != token || closed) {
                        out.halt()
                        return@withContext -1L to false
                    }
                    result
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("ENGINE_ERROR", e.toString())
                -1L to false
            }
            if (epoch != token || seekEpoch != sToken || closed) return@launch
            inPlaceSeeking = false
            if (start < 0L) {
                move(index, targetMs, false)
                return@launch
            }
            base = start - frame
            since = start
            targetMs = frame / 48L
            committed = false
            fading = false
            // Back on A's own deck: a B that was already shown (one song on repeat) is no longer current.
            presented = null
            presentedHeardFrame = null
            timeline = null
            shownScriptMs = -1L
            output?.volume = gain * ducking
            syncPlay()
            if (!keptArmed && (armed || anchor != null)) {
                // User sought past the armed mix's exit point (or out of an already-running mix):
                // drop only the expired script, keep the standby deck loaded, and re-plan.
                newGeneration()
                armed = false
                preparing = false
                anchor = null
                seekAssets = null
                attempt = EngineStep.UPGRADE
                log("USER_SEEK", "source=$frame keptArmed=false replan=true")
                invalidateState()
                if (incoming != null && !stopAfterTrack()) plan()
            } else {
                log("USER_SEEK", "source=$frame keptArmed=$keptArmed plan=${anchor?.planId}")
                // In-place seek with the script kept armed: generation is unchanged,
                // so revive this attempt in the schedule gate (a prior closure must
                // not keep the pair closed for prefetch forever). Note (review 2,
                // N5): this only reopens the gate — no new target is issued here,
                // so a stopped upgrade is not retried by the revive itself.
                active?.let { a -> incoming?.let { b -> analyzer.onStemAttemptRevived(a.id, b.id, generation) } }
                invalidateState()
                // The seek cleared the native safety-net fade; give it back from the new position.
                active?.let { armFallback(it, out) }
            }
        }
    }

    /** Capture the audible frozen identity before a skip/seek invalidates its native timeline. */
    private fun recordUserFeedback(mediaItemIndex: Int, positionMs: Long, skip: Boolean) {
        val prep = controller.enginePreparer() ?: return
        val atFrame = heardFrame ?: return
        val live = timeline
        val plan = anchor?.takeIf { it.generation == live?.generation && it.planId == live.id }
        if (skip) {
            val signal = if (plan != null && live != null) {
                TransitionTasteAttribution.skip(
                    firstInFrame = live.firstIn,
                    takeoverFrame = live.takeover,
                    eventFrame = atFrame,
                    outgoingPositionMs = position(),
                    outgoingDurationMs = active?.frames?.div(48) ?: 0L,
                )
            } else completedFeedback?.let { (_, receipt) ->
                TransitionTasteAttribution.completedSkip(receipt.firstInFrame, receipt.takeoverFrame, atFrame)
            }
            if (signal != null) {
                val target = plan ?: completedFeedback?.first ?: return
                prep.recordEngineFeedback(target, signal)
            }
            return
        }
        if (plan == null || live == null) return
        val targetFrame = when {
            presented != null && mediaItemIndex == shownIndex() ->
                live.takeover + positionMs * 48L - live.takeoverInSource
            mediaItemIndex == index -> base + positionMs * 48L
            else -> return
        }
        val signal = TransitionTasteAttribution.seek(live.firstIn, live.takeover, atFrame, targetFrame) ?: return
        prep.recordEngineFeedback(plan, signal, fromMs = shownPosition(), toMs = positionMs)
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val skip = mediaItemIndex == nextIndex() && mediaItemIndex != index &&
            seekCommand in listOf(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        recordUserFeedback(mediaItemIndex, positionMs, skip)
        if (!skip && mediaItemIndex == index && state == Player.STATE_READY &&
            active != null && output != null && boundary == null && !pruned
        ) {
            seekInPlace(positionMs)
            return done()
        }
        positionEvent = Player.DISCONTINUITY_REASON_SEEK
        val source = if (!skip) null else if (sounding()) output?.incoming?.takeIf { it >= 0 } ?: entryFrame else entryFrame
        val reuse = seekAssets?.takeIf {
            mediaItemIndex == index && armed && !committed && boundary == null && terminal == null &&
                successor != null && successor === items.getOrNull(nextIndex())
        }
        move(mediaItemIndex, positionMs, skip && (committed || fading), source, reuse)
        return done()
    }
    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        items.clear()
        items.addAll(mediaItems.map { Entry(it) })
        move(startIndex, startPositionMs, committed)
        return done()
    }
    private fun edit(change: () -> Unit): ListenableFuture<*> {
        val current = items.getOrNull(index)
        val promised = sounding()
        cancelLookaheadStems("queue_edit")
        change()
        val now = items.indexOf(current)
        val shown = presented?.let { items.indexOf(it) }?.takeIf { it >= 0 }
        if (now < 0 && shown != null) {
            // The outgoing song left the queue (the played user queue is pruned at the takeover) while B, which
            // [present] already shows, still takes over. Nothing restarts: [index] follows B, which [cross]
            // then lands on, and the mix plays out.
            index = shown
            pruned = true
        } else if (now < 0) move(index, 0, committed) else {
            index = now
            if (successor !== items.getOrNull(nextIndex())) {
                if (promised) {
                    // Keep an already audible occurrence even if a queue replacement
                    // removed it. New items follow it rather than cutting the mix.
                    successor?.let { item ->
                        if (item !== current) {
                            items.remove(item)
                            index = items.indexOf(current)
                            items.add(index + 1, item)
                        }
                    }
                } else stage()
            }
            val target = lookaheadTarget()?.second
            if (followingEntry !== target) {
                dropFollowingTape()
                if (incoming != null) {
                    val bEntry = successor ?: items.getOrNull(nextIndex())
                    val bIndex = if (bEntry != null) items.indexOf(bEntry) else -1
                    if (bIndex >= 0) warmFollowing(epoch, bIndex)
                }
            }
        }
        return done()
    }
    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>) = edit {
        items.addAll(index, mediaItems.map { Entry(it) })
    }
    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) = edit {
        val moved = items.subList(fromIndex, toIndex).toList()
        items.subList(fromIndex, toIndex).clear()
        items.addAll(newIndex, moved)
    }
    override fun handleReplaceMediaItems(fromIndex: Int, toIndex: Int, mediaItems: List<MediaItem>) = edit {
        items.subList(fromIndex, toIndex).clear()
        items.addAll(fromIndex, mediaItems.map { Entry(it) })
    }
    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int) = edit { items.subList(fromIndex, toIndex).clear() }
    override fun handleStop(): ListenableFuture<*> {
        seekAssets = null
        focusRefused = false
        live?.cancel()
        live = null
        loading?.cancel()
        seeking?.cancel()
        inPlaceSeeking = false
        seekEpoch++
        staging?.cancel()
        warming?.cancel()
        warming = null
        epoch++
        newGeneration()
        targetMs = position()
        clearTransitionState()
        state = Player.STATE_IDLE
        holding = false
        syncPlay()
        focus.release()
        refreshVolatileStatus()
        scope.launch(serial) { output?.halt() }
        return done()
    }
    override fun handleRelease(): ListenableFuture<*> {
        closed = true
        seekAssets = null
        seeking?.cancel()
        inPlaceSeeking = false
        seekEpoch++
        live?.cancel()
        live = null
        warming?.cancel()
        warming = null
        ProcessLifecycleOwner.get().lifecycle.removeObserver(foreground)
        epoch++
        newGeneration()
        clearTransitionState()
        holding = false
        output?.playing = false
        focus.release()
        refreshVolatileStatus()
        scope.cancel()
        serial.executor.execute { output?.close(); serial.close() }
        return done()
    }
    private companion object {
        val sharedDecodeLane = Dispatchers.IO.limitedParallelism(1)
        const val LATENCY = 144L // 3 ms at the fixed engine rate
        const val HOLD_MS = 120L
        /** Planning after a handover, before the exact stem target may use the cores (5-9 s on the M6). */
        const val LOOKAHEAD_REPLAN_MS = 10_000L
        /** The writer looks at the device every block or so; an older reading means it stalled. */
        const val HEARD_READING_MAX_AGE_NS = 60_000_000L
        /** Frames written past a seek target before it plays: TapeStore's publish threshold (kPrebufferFrames). */
        const val LIVE_PREBUFFER_FRAMES = 24_000L
        const val DIRECT_GATE_ACTIVE_TIMEOUT_MS = 3000L
        const val DIRECT_GATE_STANDBY_TIMEOUT_MS = 15_000L
        const val LIVE_START_TIMEOUT_MS = 25_000L
        /** Lead before the armed exit needed to start a re-plan on whole-track analysis, and to arm its result. */
        const val REPLAN_MIN_LEAD_MS = 20_000L
        const val REPLAN_ARM_MARGIN_MS = 5_000L
        // [NativeEngine.live] states.
        const val LIVE_NONE = 0
        const val LIVE_COMMITTED = 2
        const val LIVE_RUNNING = 3
        const val LIVE_FALLBACK_ARMED = 4
        const val LIVE_FALLBACK_RUNNING = 5

        val NAMES = listOf("SCRIPT_ARMED", "SWAP_REFUSED", "SCRIPT_COMMITTED", "SCRIPT_STARTED",
            "FIRST_IN_AUDIBLE", "HANDOVER", "SCRIPT_ENDED", "DECK_ROLES_SWAPPED", "QUEUE_ENDED", "GAPLESS_BOUNDARY", "TAPE_STARVED",
            "FALLBACK_ARMED", "FALLBACK_STARTED", "FALLBACK_REFUSED", "SCRIPT_TIMELINE")
        val LOGCAT_EVENTS = setOf(
            "STEM_TARGET", "STEM_UPGRADE_ARMED", "STEM_UPGRADE_MISSED",
            "ANALYSIS_REPLAN", "ANALYSIS_REPLAN_ARMED", "ANALYSIS_REPLAN_MISSED",
            "SCRIPT_ARMED", "SCRIPT_COMMITTED", "SCRIPT_STARTED", "HANDOVER", "SWAP_REFUSED",
            "ENGINE_ATTEMPT_MISSED", "FALLBACK_ARMED", "FALLBACK_STARTED", "FALLBACK_REFUSED", "FALLBACK_SKIPPED",
            "CROSSFADE_READY", "CROSSFADE_REFUSED",
        )
        /** What a transition did (armed/refused/started/handed over/fell to gapless or Exo), for route health. */
        val ROUTE_EVENTS = LOGCAT_EVENTS + setOf(
            "TAKEOVER_SHOWN", "HANDOVER_WITHOUT_PRESENT", "FIRST_IN_AUDIBLE", "UNDERRUN",
            "GAPLESS_BOUNDARY", "QUEUE_ENDED", "TAPE_STARVED", "EXO_BOUNDARY", "GAPLESS_READY", "LATE_EDIT_LANDED",
            "ENGINE_ATTEMPT_MISSED", "ENGINE_THERMAL_DEFERRED", "ENGINE_ERROR", "SEEK_REBUILT",
            "ANALYSIS_PENDING",
        )
    }
}

/** Closed engine verdict for one ladder state: null while preparing; the bottom rung is a
 * real crossfade [MixVerdict.Floor], heat is [MixVerdict.ThermalDeferred], and only a
 * genuine source fault or truly gapless join is [MixVerdict.AbstainGapless]. */
internal fun engineMixVerdict(
    attempt: EngineStep,
    plan: TransitionPlanV1?,
    heatDeferred: Boolean,
    gaplessDetail: String = "gapless",
): MixVerdict? {
    if (plan != null) return if (plan.isFloor) MixVerdict.Floor(plan) else MixVerdict.Planned(plan)
    if (heatDeferred) return MixVerdict.ThermalDeferred(detail = "thermal_deferred")
    return when (attempt) {
        EngineStep.UPGRADE, EngineStep.FLOOR, EngineStep.LATER_FLOOR -> null
        EngineStep.CROSSFADE -> MixVerdict.Floor(plan = null, detail = "fallback_crossfade")
        EngineStep.GAPLESS -> MixVerdict.AbstainGapless(RefusalReason.GAPLESS_HANDOFF, gaplessDetail)
        EngineStep.EXO_BOUNDARY -> MixVerdict.AbstainGapless(RefusalReason.SOURCE_UNAVAILABLE, "source_unavailable")
    }
}

/** Next engine step after a missed attempt. A late exit or thermal deferral drops to the
 * real fallback crossfade, never a routine hard cut; only a genuinely gapless pair
 * (album in order, one song repeating, or no fade room) falls to GAPLESS. */
internal fun nextEngineStepAfterMiss(
    current: EngineStep,
    tooLate: Boolean,
    thermalDeferred: Boolean,
    trueGapless: Boolean = false,
): EngineStep = when {
    trueGapless -> EngineStep.GAPLESS
    tooLate || thermalDeferred -> EngineStep.CROSSFADE
    else -> MixMachine.engineStep(true, null, current)
}

/** What a seek makes stale: a native event about the old position. */
private val SEEK_INVALIDATED_EVENTS = setOf(
    "SCRIPT_COMMITTED", "SCRIPT_STARTED", "FIRST_IN_AUDIBLE", "HANDOVER",
    "SCRIPT_ENDED", "DECK_ROLES_SWAPPED", "GAPLESS_BOUNDARY", "QUEUE_ENDED", "TAPE_STARVED",
    "FALLBACK_STARTED",
)

/** A native event [name] is dropped while an in-place seek is in flight or has just landed: it describes
 * the position the seek is leaving (a HANDOVER that lands as the listener seeks A back to 0:00 would
 * otherwise cross to B under the seek). */
internal fun outdatedBySeek(name: String, inPlaceSeeking: Boolean, seekStale: Boolean): Boolean =
    (inPlaceSeeking || seekStale) && name in SEEK_INVALIDATED_EVENTS

/** The heard position has reached the noted boundary [pending] and no seek is moving the engine away from it. */
internal fun crossDue(pending: LongArray?, heard: Long, inPlaceSeeking: Boolean, seekStale: Boolean): Boolean =
    pending != null && !seekStale && !inPlaceSeeking && heard >= pending[1]

/** The outgoing song's last frame at the boundary [event] (its terminal state), when the engine went on to
 * another deck there; null for the end of the queue, where the song that ended is still the engine's own. */
internal fun ownEnd(event: LongArray): Long? =
    event[9].takeIf { event[0] == 5L || event[0] == 9L }

// Native HANDOVER (event 5) carries the script end frame and generation. A cancelled
// script, a gapless boundary or a safety fade must never revive an earlier mix.
internal fun EnginePlayer.MixTimeline.ownsHandover(event: LongArray?): Boolean =
    running && !safetyNet && event != null && event[0] == 5L &&
        event[1] == handover && event[2] == generation

internal fun EnginePlayer.MixTimeline.shouldPresent(heard: Long, pending: LongArray?): Boolean =
    running && heard >= takeover && (pending == null || (ownsHandover(pending) && heard < handover))
