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
import com.music.bitchord.data.model.Song
import com.music.bitchord.djmix.core.contracts.RenderGeometryV1
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.ACTION_CLEAR_BOUNDED_CONTEXT
import com.music.bitchord.playback.AudioOutputStatus
import com.music.bitchord.playback.PlaybackService
import com.music.bitchord.playback.QueueShuffle
import com.music.bitchord.playback.StableSessionPlayer
import com.music.bitchord.playback.djmix.DevOverrides
import com.music.bitchord.playback.engine.EnginePlayer
import com.music.bitchord.playback.engine.QaCaptureTimebase
import com.music.bitchord.ui.screens.LoveCardMoodSlot
import com.music.bitchord.ui.screens.LoveHeartBeatSlot
import com.music.bitchord.playback.playSongs
import com.music.bitchord.playback.queueEntryId
import com.music.bitchord.playback.toMediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID

/**
 * Capture-QA receiver for the signed qaRelease build (flavor `qa`, vc170).
 *
 * Deliberately NOT devctl: this class exposes only the narrow QA actions below
 * (no generic devctl/command surface). Delivery is gated by
 * android.permission.DUMP in the merged manifest (shell holds it; third-party
 * apps cannot), mirroring DownloadTestReceiver. ARM and PAIR additionally
 * require an explicit `confirm` extra so a stray broadcast cannot start a
 * capture or a queue.
 *
 * Call path (identical tap to devDebug's qa-capture, reached without devctl):
 *   ARM_CAPTURE -> DevOverrides.engine -> EnginePlayer.startQaPreSinkCapture
 *     -> EngineOutput/QaPreSinkWavTap (post-DSP samples handed to AudioTrack)
 *   STOP_CAPTURE -> EnginePlayer.stopQaPreSinkCapture (header patched).
 *                   capture.properties preserves the timebase across STATUS
 *                   polls. Only a completed handover inside the WAV owns plan.json
 *                   and geometry.json.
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
 *   PAIR         -> generic outId/inId (or outTitle/inTitle fallback) library
 *                   lookup with the same queue sequence; unknown mediaIds
 *                   refuse with `Unknown library mediaId` and queue nothing
 *   LIST_LIBRARY -> read-only `qa/library_index.json` dump (mediaId, title,
 *                   artist, durationMs) for host manifest mapping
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
                suspend fun respond() {
                    val details = handle(context.applicationContext, action, intent)
                    writeStatus(context, action, ok = true, details)
                }
                if (action == ACTION_ARM || action == ACTION_STOP) {
                    captureMutex.withLock { respond() }
                } else respond()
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
            ACTION_PAIR_GENERIC -> pairGeneric(context, intent)
            ACTION_QUEUE36 -> queue36(context, intent)
            ACTION_LIST_LIBRARY -> listLibrary(context)
            ACTION_HEART_FREEZE -> heartFreeze(context, intent, freeze = true)
            ACTION_HEART_RESTORE -> heartFreeze(context, intent, freeze = false)
            ACTION_LOVE_CARD -> loveCard(intent, force = true)
            ACTION_LOVE_CARD_RESTORE -> loveCard(intent, force = false)
            ACTION_RT_PROBE_START -> RtProbeQa.start(context, intent)
            ACTION_RT_PROBE_STOP -> RtProbeQa.stop(context, intent)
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
        val dir = qaDir(context)
        val wav = File(dir, CAPTURE_FILE)
        // If the process dies before STOP, the last capture's plan must not sit beside this WAV.
        for (name in listOf(PLAN_FILE, GEOMETRY_FILE)) File(dir, name).writeText("null")
        withContext(Dispatchers.Main) { engine.startQaPreSinkCapture(wav) }
        val deadlineWallMs = System.currentTimeMillis() + durationSec * 1_000L
        synchronized(stateLock) {
            armedEngine = WeakReference(engine)
            deadlineMs = deadlineWallMs
        }
        autoStopJob?.cancel()
        autoStopJob = scope.launch {
            delay(durationSec * 1_000L)
            try {
                captureMutex.withLock {
                    val details = stopCapture(context) + ("autoStop" to "true")
                    writeStatus(context, ACTION_STOP, ok = true, details)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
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

    /** Read the receipt together with the tap on Main, before the next pair can take over. */
    private fun capturedMix(
        engine: EnginePlayer,
        tap: QaCaptureTimebase?,
        writtenFrames: Long? = null,
    ): Pair<TransitionPlanV1, Map<String, Any>>? {
        val (plan, receipt) = engine.qaCompletedMix() ?: return null
        if (plan.generation != receipt.generation || plan.planId != receipt.planId) return null
        val tail = QaCapturePolicy.capturedTailFrames(tap, receipt, writtenFrames) ?: return null
        return plan to mapOf(
            "capturePlanId" to plan.planId,
            "captureGeneration" to plan.generation,
            "captureOriginFrame" to receipt.originFrame,
            "captureTakeoverFrame" to receipt.takeoverFrame,
            "captureHandoverFrame" to receipt.handoverFrame,
            "captureTailFrames" to tail,
        )
    }

    private suspend fun stopCapture(context: Context): Map<String, String> {
        // Callers cancel the auto-stop job (STOP action, or re-arm). The
        // auto-stop job itself calls this after its delay without cancelling,
        // so this function must not cancel the job it runs in.
        val engine = synchronized(stateLock) {
            check(armed) { "not-armed: no active capture" }
            val owner = armedEngine?.get()
            armedEngine = null
            deadlineMs = 0L
            owner
        }
        val (frames, timebase, captured) = withContext(Dispatchers.Main) {
            val count = engine?.stopQaPreSinkCapture() ?: 0L
            val tap = engine?.qaCaptureTimebase()
            Triple(count, tap, engine?.let { capturedMix(it, tap, count) })
        }
        val dir = qaDir(context)
        val wav = File(dir, CAPTURE_FILE)
        // Never leave an older plan beside a truncated or solo-only WAV.
        File(dir, PLAN_FILE).writeText(captured?.let {
            json.encodeToString(TransitionPlanV1.serializer(), it.first)
        } ?: "null")
        // The exact time map of both songs. Without it a mix that changes tempo cannot be checked sample by sample.
        val geometry = captured?.first?.let { renderGeometry(context, it) }
        File(dir, GEOMETRY_FILE).writeText(
            geometry?.let { json.encodeToString(RenderGeometryV1.serializer(), it) } ?: "null",
        )
        return mapOf(
            "armed" to "false",
            "path" to wav.absolutePath,
            "frames" to frames.toString(),
            "captureStartFrame" to (timebase?.startFrame ?: -1L).toString(),
            "captureEndFrame" to (timebase?.endFrame ?: -1L).toString(),
            "captureDiscontinuities" to (timebase?.discontinuities ?: -1L).toString(),
            "captureDroppedFrames" to (timebase?.droppedFrames ?: -1L).toString(),
            "captureFailed" to (timebase?.failed ?: true).toString(),
            "bytes" to if (wav.isFile) wav.length().toString() else "0",
            "planWritten" to (captured != null).toString(),
            "geometryWritten" to (geometry != null).toString(),
        ) + captured?.second.orEmpty().mapValues { it.value.toString() }
    }

    /** The next pair may already be the active one, so look for this very plan. */
    private fun renderGeometry(context: Context, plan: TransitionPlanV1): RenderGeometryV1? {
        val mixes = (context.applicationContext as? BitChordApplication)?.djmixServicesOrNull()
            ?.retainedMixContexts?.value ?: return null
        return listOfNotNull(mixes.active, mixes.lastCompleted)
            .firstOrNull { it.planId == plan.planId && it.generation == plan.generation }?.renderGeometry
    }

    private data class EngineSnap(
        val statusLine: String?,
        val heardFrame: Long?,
        val step: String?,
        val planId: String?,
        val generation: Long?,
        val diagnostics: Map<String, Any?> = emptyMap(),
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
     *   next sample) avoids a fresh connection per sample. The UI has its
     *   own controller and can prefer the live snapshot.
     *   controllerConnectionAgeMs is only the age of that connection (warm-up
     *   exclusion); it is NOT the age of the last session publish. The publish
     *   age's effect at this instant is displayedMinusLiveMs (below), and the
     *   bracket does NOT bound it: the bracket bounds only the skew between
     *   this sample's own engine/live/controller reads (<1 ms when Main is
     *   healthy), never the gap between the session's last publish and now.
     * - livePositionMs (+ liveMediaId/liveQueueEntryId/liveDurationMs/
     *   liveIsPlaying): StableSessionPlayer.liveSnapshot(), the clock preferred
     *   during foreground playback of the shown track. ShownPositionClock
     *   extrapolates up to 10 ms during playback. Raw writer clocks do not.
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
                        diagnostics = it.qaDiagnostics() + if (armedEngine?.get() === it) {
                            capturedMix(it, it.qaCaptureTimebase())?.second.orEmpty()
                        } else emptyMap(),
                    )
                }
                // QA adds a guard around the live snapshot. Use one facade,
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
        // Audio callback histogram / lostEvents / ERB timing / pre-sink true peak / active route:
        // engine-provided when the engine is live, with a fresh route snapshot that is always
        // present even while the engine is idle or not yet entered.
        val diagnostics = (snap?.diagnostics ?: emptyMap<String, Any?>()).toMutableMap()
        val routeSnapshot = AudioOutputStatus.current.value
        if (diagnostics["routeType"] == null) {
            diagnostics["routeType"] = AudioOutputStatus.routeType(routeSnapshot)
            diagnostics["routeCeilingDbtp"] = AudioOutputStatus.mixLimiterCeilingDb(routeSnapshot)
        }
        if (diagnostics["preSinkTruePeakDbtp"] == null && snap == null) {
            diagnostics["preSinkTruePeakDbtp"] = null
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
            put("heartFreezeRequested", JsonPrimitive(LoveHeartBeatSlot.isRequested()))
            put("heartFrozenBeat", LoveHeartBeatSlot.capturedBeat()?.let(::JsonPrimitive) ?: JsonNull)
            put("loveCardForced", JsonPrimitive(LoveCardMoodSlot.forcedMood() != null))
            put("loveCardMood", LoveCardMoodSlot.forcedMood()?.name?.let(::JsonPrimitive) ?: JsonNull)
            for ((key, value) in diagnostics) putAny(key, value)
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
            put("heartFreezeRequested", LoveHeartBeatSlot.isRequested().toString())
            put("heartFrozenBeat", LoveHeartBeatSlot.capturedBeat()?.toString() ?: "null")
            put("loveCardForced", (LoveCardMoodSlot.forcedMood() != null).toString())
            put("loveCardMood", LoveCardMoodSlot.forcedMood()?.toString() ?: "null")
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
            for ((key, value) in diagnostics) put(key, value?.toString() ?: "null")
            controllerError?.let { put("controllerError", it) }
            snap?.statusLine?.let { put("engineStatus", it) }
        }
    }

    private suspend fun library(context: Context): List<Song> =
        (LocalMediaRepository.getDownloadedSongs(context) + LocalMediaRepository.getLocalMusic(context))
            .distinctBy { it.videoId }
            .sortedWith(compareBy<Song> { it.title.lowercase() }.thenBy { it.videoId })

    /** Shared bounded-context pair queue sequence (devctl `pair` branch semantics). */
    private suspend fun queuePair(
        context: Context,
        library: List<Song>,
        found: QaCapturePolicy.PairMatch.Found,
        note: String,
    ): Map<String, String> {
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
            "note" to note,
        )
    }

    private suspend fun pairOneKiss(context: Context, intent: Intent): Map<String, String> {
        require(intent.getStringExtra(EXTRA_CONFIRM) == CONFIRM_PAIR) {
            "refused: PAIR_ONKISS needs confirm=$CONFIRM_PAIR extra"
        }
        val library = library(context)
        val match = QaCapturePolicy.matchOneKissPair(library.map { Triple(it.title, it.artist, it.videoId) })
        val found = when (match) {
            is QaCapturePolicy.PairMatch.Found -> match
            is QaCapturePolicy.PairMatch.Refused -> throw IllegalStateException("pair refused: ${match.reason}")
        }
        return queuePair(
            context, library, found,
            "prepared paused like devctl pair; play to enter engine, then ARM_CAPTURE",
        )
    }

    /**
     * Generic PAIR: `outId` + `inId` library mediaIds (validated against the downloaded
     * library with devctl `pair` semantics), with an exact-title fallback (`outTitle`/
     * `inTitle`, or `title` for the outgoing side) when an id extra is absent.
     */
    private suspend fun pairGeneric(context: Context, intent: Intent): Map<String, String> {
        require(intent.getStringExtra(EXTRA_CONFIRM) == CONFIRM_PAIR_GENERIC) {
            "refused: PAIR needs confirm=$CONFIRM_PAIR_GENERIC extra"
        }
        val library = library(context)
        val match = QaCapturePolicy.resolvePair(
            tracks = library.map {
                QaCapturePolicy.LibraryTrack(
                    mediaId = it.videoId,
                    title = it.title,
                    artist = it.artist,
                    durationMs = QaCapturePolicy.parseDurationMs(it.durationText),
                )
            },
            outId = intent.getStringExtra(EXTRA_OUT_ID),
            inId = intent.getStringExtra(EXTRA_IN_ID),
            outTitle = intent.getStringExtra(EXTRA_OUT_TITLE) ?: intent.getStringExtra(EXTRA_TITLE),
            inTitle = intent.getStringExtra(EXTRA_IN_TITLE),
        )
        val found = when (match) {
            is QaCapturePolicy.PairMatch.Found -> match
            is QaCapturePolicy.PairMatch.Refused -> throw IllegalStateException("pair refused: ${match.reason}")
        }
        return queuePair(
            context, library, found,
            "prepared paused like devctl pair; play to enter engine, then ARM_CAPTURE",
        )
    }

    /**
     * QA-only LOVE-heart freeze/restore for the M6 heart A/B/A gate (HEART-ABA-GATE.md).
     * Requires an explicit confirm extra like ARM/PAIR. Freeze installs the qaRelease-only
     * provider and captures on the next LOVE draw at its current scale; restore returns to
     * the live beat. Nothing else changes: no navigation, no global motion switch, no pause,
     * no cache flush, same process/PID. LOVE only: this fixture cannot freeze Heartbreak or
     * any other emblem, and the gate accepts only a visible LOVE card.
     */
    private suspend fun heartFreeze(context: Context, intent: Intent, freeze: Boolean): Map<String, String> {
        val actionName = if (freeze) ACTION_HEART_FREEZE else ACTION_HEART_RESTORE
        val confirm = if (freeze) CONFIRM_HEART_FREEZE else CONFIRM_HEART_RESTORE
        require(intent.getStringExtra(EXTRA_CONFIRM) == confirm) {
            "refused: $actionName needs confirm=$confirm extra"
        }
        if (freeze) {
            LoveHeartBeatSlot.provider = LoveHeartFreezeQa
            LoveHeartFreezeQa.freeze()
        } else {
            LoveHeartFreezeQa.restore()
        }
        return mapOf(
            "heartFreezeRequested" to LoveHeartFreezeQa.isRequested().toString(),
            "heartFrozenBeat" to (LoveHeartFreezeQa.capturedBeat()?.toString() ?: "null"),
            "elapsedRealtimeNs" to SystemClock.elapsedRealtimeNanos().toString(),
            "pid" to Process.myPid().toString(),
        )
    }

    /**
     * QA-only forced Love card for the M6 heart A/B/A gate (LOVE-CARD-QA.md).
     * Requires an explicit confirm extra like ARM/PAIR/HEART_FREEZE. Force
     * installs the qaRelease-only provider so Home's MOOD card shows the
     * ordinary Love card (ordinary title, line, style and emblem code) from
     * this moment; restore returns it to the mood rolled for the hour. The
     * override is display-only and in-memory: the hourly mood roll, the
     * stored Top Picks row, learned affinity, recent-picks memory and
     * listening history are never read differently or written — TopPicks.build
     * does not consult the slot, and no broadcast persists anything. Same
     * process/PID; no navigation, pause or cache flush.
     */
    private fun loveCard(intent: Intent, force: Boolean): Map<String, String> {
        val actionName = if (force) ACTION_LOVE_CARD else ACTION_LOVE_CARD_RESTORE
        val confirm = if (force) CONFIRM_LOVE_CARD else CONFIRM_LOVE_CARD_RESTORE
        require(intent.getStringExtra(EXTRA_CONFIRM) == confirm) {
            "refused: $actionName needs confirm=$confirm extra"
        }
        if (force) {
            LoveCardMoodSlot.provider = LoveCardQa
            LoveCardQa.forceLove()
        } else {
            LoveCardQa.restore()
        }
        return mapOf(
            "loveCardForced" to LoveCardQa.isForced().toString(),
            "loveCardMood" to (LoveCardQa.forcedMood()?.toString() ?: "null"),
            "elapsedRealtimeNs" to SystemClock.elapsedRealtimeNanos().toString(),
            "pid" to Process.myPid().toString(),
        )
    }

    /**
     * QUEUE36 (QA-only): queue an exact ordered list of 36 library mediaIds
     * through the normal user queue path ([playSongs], the same entry a
     * user Play tap uses), with shuffle and repeat off. All-or-nothing:
     * every id is validated against the downloaded/local library BEFORE
     * any controller/playback contact, and any refusal leaves the current
     * queue untouched. Duplicate ids are legal (queue occurrences, not
     * distinct tracks). Musical selection/AutoMix are not influenced:
     * this only replaces the queue contents, like a user building a queue.
     * The reply lands in the STATUS file (fresh wallMs via writeStatus)
     * with queue36AcceptedCount, queue36RequestedCount, orderSha256
     * (SHA-256 of the comma-joined requested id list) and, on refusal,
     * queue36Refused=true plus the refusal reason (accepted count 0).
     */
    private suspend fun queue36(context: Context, intent: Intent): Map<String, String> {
        require(intent.getStringExtra(EXTRA_CONFIRM) == CONFIRM_QUEUE36) {
            "refused: QUEUE36 needs confirm=$CONFIRM_QUEUE36 extra"
        }
        val requested = QaQueue36Policy.parseIds(
            intent.getStringArrayExtra(EXTRA_MEDIA_IDS),
            intent.getStringExtra(EXTRA_MEDIA_IDS),
        )
        val library = library(context)
        val byId = library.associateBy { it.videoId }
        val validation = QaQueue36Policy.validate(requested, byId.keys)
        val base = mapOf(
            "queue36RequestedCount" to (requested?.size?.toString() ?: "0"),
            "orderSha256" to (requested?.let { QaQueue36Policy.orderSha256(it) } ?: ""),
        )
        if (!validation.ok) {
            return base + mapOf(
                "queue36Refused" to "true",
                "queue36AcceptedCount" to "0",
                "refusal" to (validation.refusal ?: "unknown validation failure"),
            )
        }
        // Fresh entry id per occurrence: the plan repeats tracks, and queue
        // entry ids must be unique per occurrence (see QueueShuffle maps).
        val orderedSongs = validation.ids.map { id ->
            byId.getValue(id).copy(queueEntryId = UUID.randomUUID().toString())
        }
        withContext(Dispatchers.Main) {
            val future = MediaController.Builder(
                context, SessionToken(context, ComponentName(context, PlaybackService::class.java)),
            ).buildAsync()
            try {
                val controller = future.await()
                QueueShuffle.disableForNextQueue()
                controller.repeatMode = Player.REPEAT_MODE_OFF
                controller.shuffleModeEnabled = false
                controller.playSongs(orderedSongs, 0)
            } finally {
                MediaController.releaseFuture(future)
            }
        }
        return base + mapOf(
            "queue36Refused" to "false",
            "queue36AcceptedCount" to validation.ids.size.toString(),
            "firstMediaId" to validation.ids.first(),
            "lastMediaId" to validation.ids.last(),
            "note" to "queued via normal player queue path (playSongs), shuffle+repeat off, playing",
        )
    }

    /** Read-only library index for host-side manifest -> device mediaId mapping. */
    private suspend fun listLibrary(context: Context): Map<String, String> {
        val library = library(context)
        val file = File(qaDir(context), LIBRARY_FILE)
        val array = buildJsonArray {
            for (song in library) {
                add(buildJsonObject {
                    put("mediaId", song.videoId)
                    put("title", song.title)
                    put("artist", song.artist)
                    val durationMs = QaCapturePolicy.parseDurationMs(song.durationText)
                    put("durationMs", durationMs?.let(::JsonPrimitive) ?: JsonNull)
                })
            }
        }
        file.writeText(array.toString())
        return mapOf(
            "libraryCount" to library.size.toString(),
            "path" to file.absolutePath,
        )
    }

    private fun JsonObjectBuilder.putAny(key: String, value: Any?) {
        when (value) {
            null -> put(key, JsonNull)
            is Boolean -> put(key, JsonPrimitive(value))
            is Int -> put(key, JsonPrimitive(value))
            is Long -> put(key, JsonPrimitive(value))
            is Float -> if (value.isFinite()) put(key, JsonPrimitive(value)) else put(key, JsonNull)
            is Double -> if (value.isFinite()) put(key, JsonPrimitive(value)) else put(key, JsonNull)
            else -> put(key, JsonPrimitive(value.toString()))
        }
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
        if (ok && (action == ACTION_ARM || action == ACTION_STOP)) {
            File(dir, CAPTURE_STATUS_FILE).outputStream().use { props.store(it, "qa-capture receipt") }
        }
        File(dir, STATUS_FILE).outputStream().use { props.store(it, "qa-capture receiver status") }
    }

    companion object {
        const val ACTION_ARM = "com.music.bitchord.qa.ARM_CAPTURE"
        const val ACTION_STOP = "com.music.bitchord.qa.STOP_CAPTURE"
        const val ACTION_STATUS = "com.music.bitchord.qa.STATUS"
        const val ACTION_PAIR = "com.music.bitchord.qa.PAIR_ONKISS"
        const val ACTION_PAIR_GENERIC = "com.music.bitchord.qa.PAIR"
        const val ACTION_QUEUE36 = "com.music.bitchord.qa.QUEUE36"
        const val ACTION_LIST_LIBRARY = "com.music.bitchord.qa.LIST_LIBRARY"
        const val ACTION_HEART_FREEZE = "com.music.bitchord.qa.HEART_FREEZE"
        const val ACTION_HEART_RESTORE = "com.music.bitchord.qa.HEART_RESTORE"
        const val ACTION_LOVE_CARD = "com.music.bitchord.qa.LOVE_CARD"
        const val ACTION_LOVE_CARD_RESTORE = "com.music.bitchord.qa.LOVE_CARD_RESTORE"
        const val ACTION_RT_PROBE_START = "com.music.bitchord.qa.RT_PROBE_START"
        const val ACTION_RT_PROBE_STOP = "com.music.bitchord.qa.RT_PROBE_STOP"

        const val EXTRA_CONFIRM = "confirm"
        const val CONFIRM_ARM = "ARM"
        const val CONFIRM_PAIR = "PAIR_ONKISS"
        const val CONFIRM_PAIR_GENERIC = "PAIR"
        const val CONFIRM_HEART_FREEZE = "HEART_FREEZE"
        const val CONFIRM_HEART_RESTORE = "HEART_RESTORE"
        const val CONFIRM_LOVE_CARD = "LOVE_CARD"
        const val CONFIRM_LOVE_CARD_RESTORE = "LOVE_CARD_RESTORE"
        const val CONFIRM_RT_PROBE_START = "RT_PROBE_START"
        const val CONFIRM_RT_PROBE_STOP = "RT_PROBE_STOP"
        const val EXTRA_LEG = "leg"
        const val CONFIRM_QUEUE36 = "QUEUE36"
        const val EXTRA_DURATION_SEC = "duration_sec"
        const val EXTRA_OUT_ID = "outId"
        const val EXTRA_IN_ID = "inId"
        const val EXTRA_OUT_TITLE = "outTitle"
        const val EXTRA_IN_TITLE = "inTitle"
        const val EXTRA_TITLE = "title"
        const val EXTRA_MEDIA_IDS = "mediaIds"

        private const val TAG = "QaCapture"
        private const val QA_DIR = "qa"
        private const val CAPTURE_FILE = "mix_capture.wav"
        private const val CAPTURE_STATUS_FILE = "capture.properties"
        private const val PLAN_FILE = "plan.json"
        private const val GEOMETRY_FILE = "geometry.json"
        private const val STATUS_FILE = "qa_status.properties"
        private const val TRACE_FILE = "sync_trace.jsonl"
        private const val LIBRARY_FILE = "library_index.json"

        private val json = Json { encodeDefaults = true; ignoreUnknownKeys = false }
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val stateLock = Any()
        private val traceLock = Any()
        private val headRegex = Regex("""\bhead=(-?\d+)""")
        private val sourceRegex = Regex("""\bsource=(-?\d+)""")

        private val captureMutex = Mutex()
        @Volatile private var armedEngine: WeakReference<EnginePlayer>? = null
        private val armed get() = armedEngine != null
        @Volatile private var deadlineMs = 0L
        private var autoStopJob: Job? = null

        // ---- Persistent STATUS controller (process-wide, Main-thread only) ----
        //
        // ONE controller serves every STATUS sample for the life of the process,
        // so currentPosition tracks a persistent controller independently of
        // the UI and avoids a fresh connect-time state fetch per sample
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

/**
 * Pure QUEUE36 validation (host-testable without a device or Android
 * framework). All-or-nothing: [validate] collects every problem with the
 * request before the receiver touches playback; any problem refuses the
 * whole queue. Order hash is SHA-256 hex of the canonical requested list:
 * ids joined by a single comma, no spaces, UTF-8 (the host runner computes
 * the same value from the queue plan to verify order).
 */
internal object QaQueue36Policy {
    const val EXPECTED_COUNT = 36

    data class Result(
        val ok: Boolean,
        val ids: List<String>,
        val refusal: String?,
    )

    fun parseIds(arrayExtra: Array<String>?, csvExtra: String?): List<String>? = when {
        arrayExtra != null -> arrayExtra.toList()
        csvExtra != null -> csvExtra.split(",")
        else -> null
    }

    fun orderSha256(ids: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(ids.joinToString(",").toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun validate(requested: List<String>?, libraryIds: Set<String>): Result {
        if (requested == null) {
            return Result(false, emptyList(),
                "missing mediaIds extra (send --esa mediaIds id1,id2,... or --es mediaIds id1,id2,...)")
        }
        val ids = requested.map { it.trim() }
        val problems = mutableListOf<String>()
        val blanks = ids.withIndex().filter { it.value.isEmpty() }.map { it.index + 1 }
        if (blanks.isNotEmpty()) problems += "blank mediaId at position(s) $blanks"
        if (ids.size != EXPECTED_COUNT) {
            problems += "expected exactly $EXPECTED_COUNT mediaIds, got ${ids.size}"
        }
        val unknown = ids.filter { it.isNotEmpty() && it !in libraryIds }.distinct()
        if (unknown.isNotEmpty()) {
            problems += "mediaId(s) not in downloaded/local library: ${unknown.joinToString(",")}"
        }
        return if (problems.isEmpty()) {
            Result(true, ids, null)
        } else {
            Result(false, emptyList(), problems.joinToString("; "))
        }
    }
}
