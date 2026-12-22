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
import com.music.bitchord.BitChordApplication
import com.music.bitchord.data.LocalMediaRepository
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.ACTION_CLEAR_BOUNDED_CONTEXT
import com.music.bitchord.playback.PlaybackService
import com.music.bitchord.playback.QueueShuffle
import com.music.bitchord.playback.djmix.DevOverrides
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
 *   STATUS       -> EnginePlayer.status()/heardFrame + MediaController
 *                   currentPosition, sampled on Main and appended to
 *                   sync_trace.jsonl with wall + monotonic timestamps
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

    private suspend fun status(context: Context): Map<String, String> {
        var wallBeforeMs = 0L
        var elapsedBeforeNs = 0L
        var wallAfterMs = 0L
        var elapsedAfterNs = 0L
        var snap: EngineSnap? = null
        var displayedPositionMs: Long? = null
        var isPlaying: Boolean? = null
        var mediaId: String? = null
        var controllerError: String? = null
        // Media3 controllers are single-threaded on their application looper (Main):
        // build, read and release the controller there, and take the engine snapshot
        // back-to-back with the controller reads inside one timestamp bracket.
        withContext(Dispatchers.Main) {
            val future = MediaController.Builder(
                context, SessionToken(context, ComponentName(context, PlaybackService::class.java)),
            ).buildAsync()
            var controller: MediaController? = null
            try {
                controller = future.await()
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
                if (controller != null) {
                    displayedPositionMs = controller.currentPosition
                    isPlaying = controller.isPlaying
                    mediaId = controller.currentMediaItem?.mediaId
                }
            } catch (error: Throwable) {
                controllerError = "${error.javaClass.simpleName}: ${error.message}"
            } finally {
                wallAfterMs = System.currentTimeMillis()
                elapsedAfterNs = SystemClock.elapsedRealtimeNanos()
                MediaController.releaseFuture(future)
            }
        }

        val head = snap?.statusLine?.let { headRegex.find(it)?.groupValues?.get(1)?.toLongOrNull() }
        val source = snap?.statusLine?.let { sourceRegex.find(it)?.groupValues?.get(1)?.toLongOrNull() }

        // One synchronized sample: engine heard/shown state and the controller's
        // displayed position are read back-to-back on Main, bracketed by wall
        // and monotonic timestamps so the host can bound the sampling skew.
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
            put("captureArmed", JsonPrimitive(synchronized(stateLock) { armed }))
            put("captureDeadlineWallMs", JsonPrimitive(synchronized(stateLock) { deadlineMs }))
        }
        File(qaDir(context), TRACE_FILE).appendText(line.toString() + "\n")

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
        private val headRegex = Regex("""\bhead=(-?\d+)""")
        private val sourceRegex = Regex("""\bsource=(-?\d+)""")

        @Volatile private var armed = false
        @Volatile private var deadlineMs = 0L
        private var autoStopJob: Job? = null
    }
}
