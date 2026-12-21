package com.music.bitchord.qa

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.music.bitchord.BitChordApplication
import com.music.bitchord.data.LocalMediaRepository
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.ACTION_CLEAR_BOUNDED_CONTEXT
import com.music.bitchord.playback.PlaybackService
import com.music.bitchord.playback.QueueShuffle
import com.music.bitchord.playback.StableSessionPlayer
import com.music.bitchord.playback.djmix.DevOverrides
import com.music.bitchord.playback.queueEntryId
import com.music.bitchord.playback.toMediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.Properties
import java.util.UUID

/**
 * Capture-QA receiver for the signed qaRelease build (flavor `qa`, vc170).
 *
 * Deliberately NOT devctl: this class exposes exactly four pinned actions and
 * nothing arbitrary. Delivery is gated by android.permission.DUMP in the
 * merged manifest (shell holds it; third-party apps cannot), mirroring
 * DownloadTestReceiver. ARM and PAIR additionally require an explicit
 * `confirm` extra so a stray broadcast cannot start a capture or a queue.
 *
 * Call path (identical tap to devDebug's qa-capture, reached without devctl):
 *   ARM_CAPTURE -> DevOverrides.engine -> EnginePlayer.startQaPreSinkCapture
 *     -> EngineOutput/QaPreSinkWavTap (post-DSP samples handed to AudioTrack)
 *   STOP_CAPTURE -> EnginePlayer.stopQaPreSinkCapture (header patched)
 *   STATUS       -> EnginePlayer.status()/heardFrame + the persistent
 *                   MediaController's currentPosition + the UI's own
 *                   StableSessionPlayer.liveSnapshot(), sampled back-to-back
 *                   on Main in one wall+monotonic timestamp bracket and
 *                   appended to sync_trace.jsonl. See status() for the clock
 *                   definitions: the bracket bounds this sample's read skew,
 *                   not the controller's extrapolation age since its last
 *                   session publish; the *ClockMsRaw fields are ms on the
 *                   engine's raw frame axis, not song positions.
 *   PAIR_ONKISS  -> LocalMediaRepository library -> QaCapturePolicy match ->
 *                   MediaController pair queue (same sequence as
 *                   DevctlCommands' "pair" branch)
 *
 * Files land in app-specific external storage
 * (`Android/data/<pkg>/files/qa/`): private to this app for other apps, and
 * retrievable by adb shell pull without run-as (the build is non-debuggable).
 * Nothing is recorded unless ARM succeeds; every arm auto-stops at its bound.
 */
class QaCaptureReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val action = intent.action ?: ACTION_STATUS
        scope.launch {
            try {
                val details = handle(context.applicationContext, action, intent)
                writeStatus(context, action, ok = true, details)
            } catch (error: Throwable) {
                Log.w(TAG, "QA action $action failed: ${error.message}", error)
                runCatching {
                    writeStatus(
                        context, action, ok = false,
                        mapOf(
                            "error" to error.javaClass.simpleName,
                            "message" to (error.message ?: "failed"),
                        ),
                    )
                }
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun handle(context: Context, action: String, intent: Intent): Map<String, String> =
        when (action) {
            ACTION_ARM -> arm(context, intent)
            ACTION_STOP -> {
                autoStopJob?.cancel()
                stopCapture(context)
            }
            ACTION_STATUS -> status(context)
            ACTION_PAIR -> pairOneKiss(context, intent)
            else -> throw IllegalArgumentException("unknown QA action: $action")
        }

    private fun qaDir(context: Context): File {
        val base = context.getExternalFilesDir(null)
            ?: throw IllegalStateException(
                "external files dir unavailable; QA capture requires app-specific external storage",
            )
        return File(base, QA_DIR).apply { mkdirs() }
    }

    private suspend fun arm(context: Context, intent: Intent): Map<String, String> {
        require(intent.getStringExtra(EXTRA_CONFIRM) == CONFIRM_ARM) {
            "refused: ARM_CAPTURE needs confirm=$CONFIRM_ARM extra"
        }
        val durationSec = QaCapturePolicy.clampDurationSec(
            intent.getIntExtra(EXTRA_DURATION_SEC, QaCapturePolicy.DEFAULT_DURATION_SEC),
        )
        val engine = withContext(Dispatchers.Main) { DevOverrides.engine?.get() }
            ?: throw IllegalStateException("engine-not-active: start engine playback first")
        synchronized(stateLock) {
            check(!armed) { "already-armed: STOP_CAPTURE first (one-shot capture)" }
        }
        val wav = File(qaDir(context), CAPTURE_FILE)
        withContext(Dispatchers.Main) { engine.startQaPreSinkCapture(wav) }
        val deadlineWallMs = System.currentTimeMillis() + durationSec * 1_000L
        synchronized(stateLock) {
            armed = true
            deadlineMs = deadlineWallMs
        }
        autoStopJob?.cancel()
        autoStopJob = scope.launch {
            delay(durationSec * 1_000L)
            try {
                val details = stopCapture(context) + ("autoStop" to "true")
                writeStatus(context, ACTION_STOP, ok = true, details)
            } catch (error: Throwable) {
                Log.w(TAG, "QA auto-stop failed: ${error.message}", error)
                runCatching {
                    writeStatus(
                        context, ACTION_STOP, ok = false,
                        mapOf(
                            "error" to error.javaClass.simpleName,
                            "message" to (error.message ?: "auto-stop failed"),
                            "autoStop" to "true",
                        ),
                    )
                }
            }
        }
        return mapOf(
            "armed" to "true",
            "path" to wav.absolutePath,
            "durationSec" to durationSec.toString(),
            "deadlineWallMs" to deadlineWallMs.toString(),
            "pid" to Process.myPid().toString(),
        )
    }

    private suspend fun stopCapture(context: Context): Map<String, String> {
        // Callers cancel the auto-stop job (STOP action, or re-arm). The
        // auto-stop job itself calls this after its delay without cancelling,
        // so this function must not cancel the job it runs in.
        val engine = withContext(Dispatchers.Main) { DevOverrides.engine?.get() }
        val frames = if (engine != null) {
            withContext(Dispatchers.Main) { engine.stopQaPreSinkCapture() }
        } else {
            0L
        }
        synchronized(stateLock) {
            armed = false
            deadlineMs = 0L
        }
        val dir = qaDir(context)
        val wav = File(dir, CAPTURE_FILE)
        var planWritten = false
        val retained = (context.applicationContext as? BitChordApplication)
            ?.djmixServices?.currentOrLastMix()
        if (retained != null) {
            File(dir, PLAN_FILE).writeText(
                json.encodeToString(TransitionPlanV1.serializer(), retained.transitionPlanV1),
            )
            planWritten = true
        }
        return mapOf(
            "armed" to "false",
            "path" to wav.absolutePath,
            "frames" to frames.toString(),
            "bytes" to if (wav.isFile) wav.length().toString() else "0",
            "planWritten" to planWritten.toString(),
        )
    }

    private data class EngineSnap(
        val statusLine: String?,
        val heardFrame: Long?,
        val step: String?,
        val planId: String?,
        val generation: Long?,
    )

    /**
     * One STATUS sample, appended to sync_trace.jsonl and mirrored into qa_status.properties.
     *
     * Clocks in the trace line (all read back-to-back on Main inside ONE bracket:
     * wallBeforeMs/wallAfterMs + elapsedBeforeNs/elapsedAfterNs, whose width is
     * also reported as sampleBracketNs):
     * - displayedPositionMs: the persistent controller's extrapolated position.
     *   A MediaController does not read the player live; it extrapolates from the
     *   last state the session pushed to it. Keeping ONE controller for the
     *   process (built once, on Main, from the application context; dropped only
     *   on connect failure, disconnect or a failed read, then reconnected by the
     *   next sample) makes that extrapolation the same one the app UI lives
     *   with, instead of a fresh connect-time state fetch per sample.
     *   controllerConnectionAgeMs is only the age of that connection (warm-up
     *   exclusion); it is NOT the age of the last session publish. The publish
     *   age's effect at this instant is displayedMinusLiveMs (below), and the
     *   bracket does NOT bound it: the bracket bounds only the skew between
     *   this sample's own engine/live/controller reads (<1 ms when Main is
     *   healthy), never the gap between the session's last publish and now.
     * - livePositionMs (+ liveMediaId/liveQueueEntryId/liveDurationMs/
     *   liveIsPlaying): StableSessionPlayer.liveSnapshot(), the exact reading
     *   the phone UI poll prefers (PlayerConnection.resolvePolledClock).
     * - displayedMinusLiveMs: displayedPositionMs - livePositionMs, recorded
     *   ONLY when liveIdentityMatchesController (same mediaId, and same queue
     *   entry when both sides know one; null when either identity is missing).
     *   A non-null value across a handover is still not a sync verdict: segment
     *   by generation/step/identity and exclude takeover->handover rows.
     * - headFrame/sourceFrame/heardFrame (existing) and headClockMsRaw /
     *   sourceClockMsRaw / heardClockMsRaw (frame/48): raw engine-axis clocks.
     *   head/heard are cumulative writer frames (heard = head - 144, the
     *   engine's assumed 3 ms LATENCY, never device-measured); source follows
     *   the active deck and resets at a handover. They are comparable to each
     *   other and to MixTimeline frames on the same axis/generation, and (only
     *   in steady state on one deck) sourceClockMsRaw to that deck's song
     *   position. Never compare a raw frame clock to a song position across a
     *   takeover/handover: the axes belong to different songs there.
     */
    private suspend fun status(context: Context): Map<String, String> {
        val app = context.applicationContext
        var wallBeforeMs = 0L
        var elapsedBeforeNs = 0L
        var wallAfterMs = 0L
        var elapsedAfterNs = 0L
        var snap: EngineSnap? = null
        var live: StableSessionPlayer.LiveSnapshot? = null
        var displayedPositionMs: Long? = null
        var isPlaying: Boolean? = null
        var mediaId: String? = null
        var controllerQueueEntryId: String? = null
        var controllerDurationMs: Long? = null
        var controllerError: String? = null
        var controllerGeneration = 0
        var controllerConnectedElapsedNs = 0L
        var controllerReady = false
        // Media3 controllers are single-threaded on their application looper (the
        // application context's, i.e. Main): every build/read below stays on
        // Main, and the engine snapshot, live snapshot and controller reads are
        // taken back-to-back inside one timestamp bracket. Connecting (first
        // sample, or after a drop) happens BEFORE the bracket opens, so a slow
        // connect never inflates sampleBracketNs.
        withContext(Dispatchers.Main) {
            var controller: MediaController? = null
            try {
                controller = acquireSharedController(app)
                controllerReady = true
                synchronized(controllerLock) {
                    controllerGeneration = sharedControllerGeneration
                    controllerConnectedElapsedNs = sharedControllerConnectedElapsedNs
                }
            } catch (error: Throwable) {
                controllerError = "${error.javaClass.simpleName}: ${error.message}"
            }
            try {
                wallBeforeMs = System.currentTimeMillis()
                elapsedBeforeNs = SystemClock.elapsedRealtimeNanos()
                snap = DevOverrides.engine?.get()?.let {
                    EngineSnap(
                        statusLine = it.status(),
                        heardFrame = it.heardFrame,
                        step = it.stepName(),
                        planId = it.planId(),
                        generation = it.generationNow(),
                    )
                }
                // The UI's own atomic reading, identity-guarded the same way
                // PlayerConnection guards it: one running-facade reference,
                // confirmed still installed after the read, so a facade swap
                // at a handoff discards the reading instead of pairing a
                // demoted deck's position with the live identity fields.
                val sessionRef = StableSessionPlayer.running
                val liveRaw = sessionRef?.liveSnapshot()
                live = if (sessionRef != null && StableSessionPlayer.running === sessionRef) {
                    liveRaw
                } else {
                    null
                }
                if (controller != null) {
                    displayedPositionMs = controller.currentPosition
                    isPlaying = controller.isPlaying
                    val item = controller.currentMediaItem
                    mediaId = item?.mediaId
                    controllerQueueEntryId = item?.queueEntryId
                    controllerDurationMs = controller.duration.takeIf { it >= 0 }
                }
            } catch (error: Throwable) {
                controllerError = "${error.javaClass.simpleName}: ${error.message}"
                // A read that throws (e.g. the session went away under the
                // cached controller) poisons this sample's controller: drop
                // it so the NEXT sample reconnects instead of extrapolating
                // from a dead session forever.
                dropSharedController(controller)
            } finally {
                wallAfterMs = System.currentTimeMillis()
                elapsedAfterNs = SystemClock.elapsedRealtimeNanos()
            }
        }

        val head = snap?.statusLine?.let { headRegex.find(it)?.groupValues?.get(1)?.toLongOrNull() }
        val source = snap?.statusLine?.let { sourceRegex.find(it)?.groupValues?.get(1)?.toLongOrNull() }
        val liveIdentityMatchesController = QaCapturePolicy.liveMatchesController(
            liveMediaId = live?.mediaId,
            liveQueueEntryId = live?.queueEntryId,
            controllerMediaId = mediaId,
            controllerQueueEntryId = controllerQueueEntryId,
        )
        val displayedMinusLiveMs = QaCapturePolicy.displayedMinusLiveMs(
            displayedPositionMs = displayedPositionMs,
            livePositionMs = live?.positionMs,
            identityMatchesController = liveIdentityMatchesController,
        )
        val controllerConnectionAgeMs = if (controllerReady && controllerConnectedElapsedNs > 0L) {
            (elapsedBeforeNs - controllerConnectedElapsedNs) / 1_000_000L
        } else {
            null
        }

        // One synchronized sample: engine heard/shown state, the UI's live
        // reading and the (persistent) controller's displayed position are read
        // back-to-back on Main inside the bracket above, so the host can bound
        // this sample's read skew by elapsedAfterNs-elapsedBeforeNs. That bound
        // never covers the controller's extrapolation age (see KDoc).
        val line = buildJsonObject {
            put("wallBeforeMs", wallBeforeMs)
            put("wallAfterMs", wallAfterMs)
            put("elapsedBeforeNs", elapsedBeforeNs)
            put("elapsedAfterNs", elapsedAfterNs)
            put("displayedPositionMs", displayedPositionMs?.let(::JsonPrimitive) ?: JsonNull)
            put("isPlaying", isPlaying?.let(::JsonPrimitive) ?: JsonNull)
            put("mediaId", mediaId?.let(::JsonPrimitive) ?: JsonNull)
            put("controllerError", controllerError?.let(::JsonPrimitive) ?: JsonNull)
            put("engineStatus", snap?.statusLine?.let(::JsonPrimitive) ?: JsonNull)
            put("headFrame", head?.let(::JsonPrimitive) ?: JsonNull)
            put("sourceFrame", source?.let(::JsonPrimitive) ?: JsonNull)
            put("heardFrame", snap?.heardFrame?.let(::JsonPrimitive) ?: JsonNull)
            put("engineStep", snap?.step?.let(::JsonPrimitive) ?: JsonNull)
            put("planId", snap?.planId?.let(::JsonPrimitive) ?: JsonNull)
            put("generation", snap?.generation?.let(::JsonPrimitive) ?: JsonNull)
            // Persistent-controller bookkeeping: connection age/generation say
            // how warm this sample's controller is; they are not publish ages.
            put("controllerQueueEntryId", controllerQueueEntryId?.let(::JsonPrimitive) ?: JsonNull)
            put("controllerDurationMs", controllerDurationMs?.let(::JsonPrimitive) ?: JsonNull)
            put("controllerGeneration", controllerGeneration)
            put("controllerConnectedElapsedNs", controllerConnectedElapsedNs)
            put("controllerConnectionAgeMs", controllerConnectionAgeMs?.let(::JsonPrimitive) ?: JsonNull)
            put("sampleBracketNs", elapsedAfterNs - elapsedBeforeNs)
            // The UI's live reading (liveSnapshot), separately labeled: never
            // conflated with the controller's extrapolated displayedPositionMs.
            put("livePresent", JsonPrimitive(live != null))
            put("livePositionMs", live?.positionMs?.let(::JsonPrimitive) ?: JsonNull)
            put("liveMediaId", live?.mediaId?.let(::JsonPrimitive) ?: JsonNull)
            put("liveQueueEntryId", live?.queueEntryId?.let(::JsonPrimitive) ?: JsonNull)
            put("liveDurationMs", live?.durationMs?.takeIf { it >= 0 }?.let(::JsonPrimitive) ?: JsonNull)
            put("liveIsPlaying", live?.isPlaying?.let(::JsonPrimitive) ?: JsonNull)
            put("liveIdentityMatchesController", liveIdentityMatchesController?.let(::JsonPrimitive) ?: JsonNull)
            put("displayedMinusLiveMs", displayedMinusLiveMs?.let(::JsonPrimitive) ?: JsonNull)
            // Raw engine-axis clocks (frame/48): ms on the engine timeline, NOT
            // song positions; see the handover caveat in the KDoc above.
            put("headClockMsRaw", head?.let(QaCapturePolicy::framesToMsRaw)?.let(::JsonPrimitive) ?: JsonNull)
            put("sourceClockMsRaw", source?.let(QaCapturePolicy::framesToMsRaw)?.let(::JsonPrimitive) ?: JsonNull)
            put("heardClockMsRaw", snap?.heardFrame?.let(QaCapturePolicy::framesToMsRaw)?.let(::JsonPrimitive) ?: JsonNull)
            put("captureArmed", JsonPrimitive(synchronized(stateLock) { armed }))
            put("captureDeadlineWallMs", JsonPrimitive(synchronized(stateLock) { deadlineMs }))
        }
        synchronized(traceLock) {
            File(qaDir(context), TRACE_FILE).appendText(line.toString() + "\n")
        }

        return buildMap {
            put("wallBeforeMs", wallBeforeMs.toString())
            put("displayedPositionMs", displayedPositionMs?.toString() ?: "null")
            put("heardFrame", snap?.heardFrame?.toString() ?: "null")
            put("headFrame", head?.toString() ?: "null")
            put("sourceFrame", source?.toString() ?: "null")
            put("engineStep", snap?.step ?: "null")
            put("planId", snap?.planId ?: "null")
            put("mediaId", mediaId ?: "null")
            put("captureArmed", synchronized(stateLock) { armed }.toString())
            // Separately labeled live/controller clocks (see the trace line).
            put("livePresent", (live != null).toString())
            put("livePositionMs", live?.positionMs?.toString() ?: "null")
            put("liveMediaId", live?.mediaId ?: "null")
            put("liveQueueEntryId", live?.queueEntryId ?: "null")
            put("controllerQueueEntryId", controllerQueueEntryId ?: "null")
            put("liveIdentityMatchesController", liveIdentityMatchesController?.toString() ?: "null")
            put("displayedMinusLiveMs", displayedMinusLiveMs?.toString() ?: "null")
            put("controllerGeneration", controllerGeneration.toString())
            put("controllerConnectionAgeMs", controllerConnectionAgeMs?.toString() ?: "null")
            put("sampleBracketNs", (elapsedAfterNs - elapsedBeforeNs).toString())
            put("headClockMsRaw", head?.let(QaCapturePolicy::framesToMsRaw)?.toString() ?: "null")
            put("sourceClockMsRaw", source?.let(QaCapturePolicy::framesToMsRaw)?.toString() ?: "null")
            put("heardClockMsRaw", snap?.heardFrame?.let(QaCapturePolicy::framesToMsRaw)?.toString() ?: "null")
            controllerError?.let { put("controllerError", it) }
            snap?.statusLine?.let { put("engineStatus", it) }
        }
    }

    private suspend fun pairOneKiss(context: Context, intent: Intent): Map<String, String> {
        require(intent.getStringExtra(EXTRA_CONFIRM) == CONFIRM_PAIR) {
            "refused: PAIR_ONKISS needs confirm=$CONFIRM_PAIR extra"
        }
        val library = (LocalMediaRepository.getDownloadedSongs(context) +
            LocalMediaRepository.getLocalMusic(context)).distinctBy { it.videoId }
        val match = QaCapturePolicy.matchOneKissPair(library.map { Triple(it.title, it.artist, it.videoId) })
        val found = when (match) {
            is QaCapturePolicy.PairMatch.Found -> match
            is QaCapturePolicy.PairMatch.Refused -> throw IllegalStateException("pair refused: ${match.reason}")
        }
        val byId = library.associateBy { it.videoId }
        val pairItems = listOf(found.outId, found.inId).mapIndexed { index, id ->
            QueueShuffle.withQueueMetadata(
                requireNotNull(byId[id]) { "matched track vanished from library: $id" }
                    .copy(queueEntryId = UUID.randomUUID().toString(), queueTier = QueueTier.CONTEXT)
                    .toMediaItem(),
                newCanonicalIndex = index,
            )
        }
        withContext(Dispatchers.Main) {
            val future = MediaController.Builder(
                context, SessionToken(context, ComponentName(context, PlaybackService::class.java)),
            ).buildAsync()
            try {
                val controller = future.await()
                check(
                    controller.sendCustomCommand(
                        SessionCommand(ACTION_CLEAR_BOUNDED_CONTEXT, Bundle.EMPTY), Bundle.EMPTY,
                    ).await().resultCode == 0,
                ) { "could not clear bounded queue context" }
                controller.pause()
                controller.repeatMode = Player.REPEAT_MODE_OFF
                controller.shuffleModeEnabled = false
                QueueShuffle.setCanonicalContext(pairItems)
                controller.setMediaItems(pairItems, 0, 0L)
                controller.prepare()
            } finally {
                MediaController.releaseFuture(future)
            }
        }
        return mapOf(
            "pairQueued" to "true",
            "outId" to found.outId,
            "outTitle" to found.outTitle,
            "inId" to found.inId,
            "inTitle" to found.inTitle,
            "note" to "prepared paused like devctl pair; play to enter engine, then ARM_CAPTURE",
        )
    }

    private fun writeStatus(context: Context, action: String, ok: Boolean, details: Map<String, String>) {
        val dir = runCatching { qaDir(context) }.getOrElse {
            Log.w(TAG, "QA status unwritable: ${it.message}")
            return
        }
        val props = Properties().apply {
            setProperty("action", action)
            setProperty("ok", ok.toString())
            setProperty("wallMs", System.currentTimeMillis().toString())
            setProperty("elapsedRealtimeMs", SystemClock.elapsedRealtime().toString())
            setProperty("pid", Process.myPid().toString())
            details.forEach { (key, value) -> setProperty(key, value) }
        }
        File(dir, STATUS_FILE).outputStream().use { props.store(it, "qa-capture receiver status") }
    }

    companion object {
        const val ACTION_ARM = "com.music.bitchord.qa.ARM_CAPTURE"
        const val ACTION_STOP = "com.music.bitchord.qa.STOP_CAPTURE"
        const val ACTION_STATUS = "com.music.bitchord.qa.STATUS"
        const val ACTION_PAIR = "com.music.bitchord.qa.PAIR_ONKISS"

        const val EXTRA_CONFIRM = "confirm"
        const val CONFIRM_ARM = "ARM"
        const val CONFIRM_PAIR = "PAIR_ONKISS"
        const val EXTRA_DURATION_SEC = "duration_sec"

        private const val TAG = "QaCapture"
        private const val QA_DIR = "qa"
        private const val CAPTURE_FILE = "mix_capture.wav"
        private const val PLAN_FILE = "plan.json"
        private const val STATUS_FILE = "qa_status.properties"
        private const val TRACE_FILE = "sync_trace.jsonl"

        private val json = Json { encodeDefaults = true; ignoreUnknownKeys = false }
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val stateLock = Any()
        private val traceLock = Any()
        private val headRegex = Regex("""\bhead=(-?\d+)""")
        private val sourceRegex = Regex("""\bsource=(-?\d+)""")

        @Volatile private var armed = false
        @Volatile private var deadlineMs = 0L
        private var autoStopJob: Job? = null

        // ---- Persistent STATUS controller (process-wide, Main-thread only) ----
        //
        // ONE controller serves every STATUS sample for the life of the process,
        // so its extrapolated currentPosition is the same reading the app UI's
        // controller produces — not a fresh connect-time state fetch per sample
        // (that fetch resolves the session state *before* the engine snapshot
        // beside it and extrapolates from the older pair). Ref swaps are guarded
        // by controllerLock because the disconnect listener below and Main-thread
        // samples must never race; the lock is never held across await() or any
        // other suspension/blocking call.
        //
        // Concurrent-init rule (the mistake a naive cache-and-await makes): the
        // in-flight future is stored BEFORE awaiting it. Two STATUS samples that
        // both find no controller share that one future instead of building two
        // controllers and leaking whichever future lost the overwrite.
        //
        // Lifecycle: built lazily on the first STATUS sample, held until it is
        // dropped — on connect failure (here), on disconnect (listener), or on
        // a failed read (status) — and rebuilt by the next sample. Drops release
        // the future via dropSharedController (a second releaseFuture call on
        // an already-released future is a no-op in Media3 and is runCatching-
        // guarded here regardless); process exit is the final cleanup. The
        // controller is built from the application context only, so holding it
        // in a companion leaks no receiver/activity context.
        private val controllerLock = Any()
        private var sharedController: MediaController? = null
        private var sharedControllerFuture: ListenableFuture<MediaController>? = null
        private var sharedControllerGeneration = 0
        private var sharedControllerConnectedElapsedNs = 0L

        private val sharedControllerListener = object : MediaController.Listener {
            override fun onDisconnected(controller: MediaController) {
                dropSharedController(controller)
            }
        }

        /**
         * The persistent controller, connecting it first if needed. Main thread
         * only (Media3 controllers are confined to their application looper);
         * status() calls this inside withContext(Dispatchers.Main). Throws the
         * connect failure (or IllegalStateException if this controller was
         * dropped while its connect was in flight) so the sample can record it
         * and the next sample retries from a clean slate.
         */
        private suspend fun acquireSharedController(app: Context): MediaController {
            synchronized(controllerLock) { sharedController }?.let { return it }
            val future = synchronized(controllerLock) {
                sharedControllerFuture ?: MediaController.Builder(
                    app,
                    SessionToken(app, ComponentName(app, PlaybackService::class.java)),
                )
                    .setListener(sharedControllerListener)
                    .buildAsync()
                    .also { sharedControllerFuture = it }
            }
            val controller = try {
                future.await()
            } catch (error: Throwable) {
                // Connect failed (or this awaiter was cancelled): clear the
                // in-flight future only if it is still ours, release it, and
                // let the caller record the failure. The next sample rebuilds.
                synchronized(controllerLock) {
                    if (sharedControllerFuture === future) {
                        sharedControllerFuture = null
                        sharedController = null
                    }
                }
                runCatching { MediaController.releaseFuture(future) }
                throw error
            }
            val droppedDuringConnect = synchronized(controllerLock) {
                if (sharedControllerFuture !== future) {
                    true
                } else {
                    if (sharedController !== controller) {
                        sharedController = controller
                        sharedControllerConnectedElapsedNs = SystemClock.elapsedRealtimeNanos()
                        sharedControllerGeneration++
                    }
                    false
                }
            }
            if (droppedDuringConnect) {
                // Dropped (disconnect/read-failure in a concurrent sample) while
                // we were connecting: release the orphan instead of caching a
                // controller another sample already judged broken.
                runCatching { MediaController.releaseFuture(future) }
                throw IllegalStateException("QA MediaController dropped during connect")
            }
            return controller
        }

        /**
         * Forget [controller] (or whichever controller is cached when it is
         * null) and release its future. A stale controller that is no longer
         * the cached one leaves the current cache untouched, so a late
         * disconnect callback cannot evict a healthy reconnect.
         */
        private fun dropSharedController(controller: MediaController?) {
            val futureToRelease: ListenableFuture<MediaController>? = synchronized(controllerLock) {
                if (controller != null && sharedController !== controller) {
                    null
                } else {
                    val future = sharedControllerFuture
                    sharedController = null
                    sharedControllerFuture = null
                    future
                }
            }
            if (futureToRelease != null) {
                runCatching { MediaController.releaseFuture(futureToRelease) }
            }
        }
    }
}
