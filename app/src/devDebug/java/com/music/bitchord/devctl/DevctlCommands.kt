package com.music.bitchord.devctl

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.music.bitchord.BitChordApplication
import com.music.bitchord.data.LocalMediaRepository
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.ACTION_CLEAR_BOUNDED_CONTEXT
import com.music.bitchord.playback.AutomixTelemetry
import com.music.bitchord.playback.DevelopmentHooks
import com.music.bitchord.playback.PlaybackService
import com.music.bitchord.playback.QueueCoordinator
import com.music.bitchord.playback.QueueCoordinator.asQueueEntry
import com.music.bitchord.playback.QueueShuffle
import com.music.bitchord.playback.removeQueueItemWithUndo
import com.music.bitchord.playback.toggleShuffle
import com.music.bitchord.playback.djmix.DjmixHeavyJobLock
import com.music.bitchord.playback.djmix.PairPreparer
import com.music.bitchord.playback.djmix.PreparedPair
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.djmix.PrepState
import com.music.bitchord.playback.djmix.RetainedMixContext
import com.music.bitchord.playback.toMediaItem
import com.music.bitchord.playback.toSong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import com.music.bitchord.playback.djmix.DevOverrides
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile
import kotlin.math.roundToLong

private const val STREAM_DEFAULT_MODE = "next"
private const val ENGINE_NO_PORTFOLIO = "The engine owns playback; it plans one mix per pair and keeps no ranked portfolio to list or override"

internal class DevctlCommands(private val context: Context) {
    private val services get() = (context.applicationContext as BitChordApplication).djmixServices
    private val json = DevctlRequest.json

    private companion object {
        /**
         * The one controller devctl reads through, process-wide: a fresh controller per call
         * resolves its session state at connect time — before the engine snapshot taken beside
         * it — and extrapolates from that older pair, which is the skew the sync traces showed.
         * A persistent controller extrapolates the session's pushes exactly as the app UI's
         * does. Main thread only: [playback] runs there, and instances are per-request.
         */
        private var sharedController: MediaController? = null
        private var sharedFuture: ListenableFuture<MediaController>? = null

        suspend fun controller(context: Context): MediaController {
            sharedController?.let { return it }
            val app = context.applicationContext
            val future = MediaController.Builder(
                app, SessionToken(app, ComponentName(app, PlaybackService::class.java)),
            ).buildAsync()
            sharedFuture = future
            val controller = future.await()
            sharedController = controller
            return controller
        }

        fun dropController() {
            sharedController = null
            sharedFuture?.let { MediaController.releaseFuture(it) }
            sharedFuture = null
        }
    }

    suspend fun execute(request: DevctlRequest): JsonObject {
        request.validate()
        val result: JsonElement = when (request.action) {
            "engine" -> withContext(Dispatchers.Main) {
                val engine = DevOverrides.engine?.get()
                buildJsonObject {
                    if (request.query == "fail-writer") {
                        check(engine != null && engine.isPlaying && !engine.transitionCommitted()) {
                            "Requires a playing engine outside a committed mix"
                        }
                        DevelopmentHooks.requestWriterFailure(engine.audioSessionId)
                        put("requestedSession", engine.audioSessionId)
                    }
                    put("enabled", DevOverrides.engineAutomix)
                    put("status", engine?.status() ?: "ExoPlayer")
                    put("lastEntry", DevOverrides.engineEntry)
                    if (engine != null) {
                        put("prepState", engine.prepState().name); put("planId", engine.planId())
                        put("generation", engine.generationNow()); put("engineStep", engine.stepName())
                    }
                    if (request.query == "events") put("events", JsonArray(engine?.recent().orEmpty().map(::JsonPrimitive)))
                    if (request.query == "capture") put("capture", engine?.capture() ?: "inactive")
                    if (request.query == "qa-capture-start") {
                        checkNotNull(engine) { "Engine player is not active; start engine playback first" }
                        val qaDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "qa").apply { mkdirs() }
                        val outWav = File(qaDir, "mix_capture.wav")
                        engine.startQaPreSinkCapture(outWav)
                        put("qaCapturePath", outWav.absolutePath)
                        put("qaCaptureArmed", true)
                    }
                    if (request.query == "qa-capture-stop") {
                        checkNotNull(engine) { "Engine player is not active" }
                        val frames = engine.stopQaPreSinkCapture()
                        val qaDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "qa").apply { mkdirs() }
                        val outWav = File(qaDir, "mix_capture.wav")
                        val retained = services.currentOrLastMix()
                        if (retained != null) {
                            File(qaDir, "plan.json").writeText(
                                json.encodeToString(TransitionPlanV1.serializer(), retained.transitionPlanV1)
                            )
                        }
                        put("qaCapturePath", outWav.absolutePath)
                        put("qaCaptureFrames", frames)
                        put("qaCaptureBytes", if (outWav.isFile) outWav.length() else 0L)
                        put("planWritten", retained != null)
                    }
                }
            }
            "configure" -> withContext(Dispatchers.Main) {
                request.engineAutomix?.let(DevOverrides::setEngine)
                request.automix?.let(AppSettings::setSmartFadeEnabled)
                request.energy?.let(AppSettings::setAutomixEnergy)
                if (request.energyAuto) AppSettings.setAutomixEnergyAuto()
                // The app's own settings: PlaybackService collects both flows and applies them to the players.
                request.speed?.let { AppSettings.setPlaybackSpeed(it.toFloat()) }
                request.skipSilence?.let(AppSettings::setSkipSilence)
                settingsJson()
            }
            "search" -> {
                val library = library()
                val words = request.query.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
                val hits = library.filter { song -> words.all { w ->
                    song.title.contains(w, true) || song.artist.contains(w, true) || song.videoId.contains(w, true)
                } }
                buildJsonObject {
                    put("total", hits.size); put("librarySize", library.size)
                    put("mediaPermission", LocalMediaRepository.hasStoragePermission(context))
                    put("songs", JsonArray(hits.take(request.limit).map(::songJson)))
                }
            }
            "pair", "next", "play", "pause", "seek", "seek-before", "status",
            "shuffle", "queue-remove", "queue-stream" -> playback(request)
            "plan" -> selected().let { selected -> buildJsonObject {
                put("plan", json.encodeToJsonElement(selected.transitionPlanV1))
                put("captureStatus", selected.audioCaptureStatus)
                put("script", selected.transitionScript?.let { json.encodeToJsonElement(it) } ?: JsonNull)
            } }
            "scores" -> selected().transitionPlanV1.let { plan -> buildJsonObject {
                put("planId", plan.planId); put("recipeId", plan.recipeId)
                put("tasteAdjustment", plan.tasteAdjustment)
                put("topScores", json.encodeToJsonElement(plan.topScores))
                put("candidateEvidence", plan.candidateEvidence?.let { json.encodeToJsonElement(it) } ?: JsonNull)
                put("acousticVerification", plan.acousticVerification?.let { json.encodeToJsonElement(it) } ?: JsonNull)
                put("placementReasons", json.encodeToJsonElement(plan.placementReasons))
            } }
            "log" -> log(request.limit)
            "candidates" -> withContext(Dispatchers.Default) {
                check(DevOverrides.engine?.get() == null) { ENGINE_NO_PORTFOLIO }
                val preparer = requireNotNull(DevelopmentHooks.preparer()) { "No playback preparation; queue a pair first" }
                val pair = requireNotNull(preparer.state.value) { "No prepared pair yet" }
                buildJsonObject {
                    put("currentPlanId", pair.transitionPlanV1?.planId)
                    put("generation", pair.generation); put("state", pair.state.name)
                    put("candidates", json.encodeToJsonElement(preparer.ensurePortfolio(pair).take(3)))
                }
            }
            "override" -> overrideCandidate(request)
            "capture", "export" -> export(request.action == "capture")
            "reset-taste" -> {
                check(services.resetLearnedPreferences().await()) { "Taste reset failed; see persistenceFailure" }
                buildJsonObject { put("reset", true); put("tasteEpoch", services.currentTasteEpoch()) }
            }
            else -> error("Unknown action")
        }
        return buildJsonObject { put("ok", true); put("action", request.action); put("result", result) }
    }

    private fun settingsJson(): JsonObject = buildJsonObject {
        put("automix", AppSettings.smartFadeEnabled.value)
        put("energyMode", AppSettings.automixEnergyMode.value.name)
        put("manualEnergy", AppSettings.automixEnergy.value)
        put("effectiveEnergy", AppSettings.effectiveMixEnergy())
        put("playbackSpeed", AppSettings.playbackSpeed.value)
        put("skipSilence", AppSettings.skipSilence.value)
    }

    private suspend fun library(): List<Song> =
        (LocalMediaRepository.getDownloadedSongs(context) + LocalMediaRepository.getLocalMusic(context))
            .distinctBy { it.videoId }.sortedWith(compareBy<Song> { it.title.lowercase() }.thenBy { it.videoId })

    private fun songJson(song: Song): JsonObject = buildJsonObject {
        put("mediaId", song.videoId); put("title", song.title); put("artist", song.artist)
        put("durationText", song.durationText)
        val parts = song.durationText?.split(':')?.map { it.trim().toLongOrNull() }
        val seconds = parts?.takeIf { it.isNotEmpty() && it.all { n -> n != null && n >= 0 } }
            ?.fold(0L) { total, part -> total * 60L + requireNotNull(part) }
        put("durationMs", seconds?.times(1000L)?.let(::JsonPrimitive) ?: JsonNull)
    }

    private suspend fun selected(): RetainedMixContext = withContext(Dispatchers.Default) {
        requireNotNull(services.currentOrLastMix()) { "No retained transition yet; queue a pair and wait for preparation" }
    }

    /** All Media3 access stays on its application looper. Uses the same service/queue APIs as UI. */
    private suspend fun playback(request: DevctlRequest): JsonObject {
        val songs = if (request.action in setOf("pair", "next")) library().associateBy { it.videoId } else emptyMap()
        val pairItems = if (request.action == "pair") listOf(request.outId, request.inId).mapIndexed { index, id ->
            QueueShuffle.withQueueMetadata(requireNotNull(songs[id]) { "Unknown library mediaId: $id (use search)" }
                .copy(queueEntryId = UUID.randomUUID().toString(), queueTier = QueueTier.CONTEXT).toMediaItem(), newCanonicalIndex = index)
        } else emptyList()
        val nextItem = if (request.action == "next") requireNotNull(songs[request.mediaId]) {
            "Unknown library mediaId: ${request.mediaId} (use search)"
        }.copy(queueEntryId = UUID.randomUUID().toString(), queueTier = QueueTier.USER_QUEUE).toMediaItem() else null
        // A streamed track as a search result queues it: a bare Song keyed by its YouTube video id; toMediaItem()
        // turns that into the bitchord://watch?v=<id> item the resolver streams.
        val streamSong = if (request.action == "queue-stream") Song(
            videoId = requireNotNull(request.mediaId), title = request.title ?: request.mediaId, artist = request.artist.orEmpty(), thumbnailUrl = null,
        ) else null
        val anchor = if (request.action == "seek-before") selected().transitionPlanV1 else null
        return withContext(Dispatchers.Main) {
            val controller = try {
                controller(context)
            } catch (error: Throwable) {
                dropController()
                throw error
            }
            run {
                when (request.action) {
                    "pair" -> {
                        check(controller.sendCustomCommand(SessionCommand(ACTION_CLEAR_BOUNDED_CONTEXT, Bundle.EMPTY), Bundle.EMPTY).await().resultCode == 0) {
                            "Could not clear bounded queue context"
                        }
                        // Fixed A→B order, independent of the listener's previous shuffle setting.
                        controller.pause()
                        controller.repeatMode = Player.REPEAT_MODE_OFF
                        controller.shuffleModeEnabled = false
                        QueueShuffle.setCanonicalContext(pairItems)
                        controller.setMediaItems(pairItems, 0, 0L)
                        controller.prepare()
                    }
                    "next" -> {
                        check(controller.currentMediaItem != null) { "No current track" }
                        controller.addMediaItem(controller.currentMediaItemIndex + 1, requireNotNull(nextItem))
                    }
                    "shuffle" -> {
                        val wanted = requireNotNull(request.shuffle)
                        // The same command the player's shuffle button sends; the service reorders the queue with it.
                        if (controller.shuffleModeEnabled != wanted) controller.toggleShuffle()
                        repeat(30) { if (controller.shuffleModeEnabled != wanted) delay(100) }
                        check(controller.shuffleModeEnabled == wanted) { "Shuffle did not change to $wanted (party lock or bounded-queue edit pending?)" }
                    }
                    "queue-remove" -> {
                        val index = requireNotNull(request.index)
                        check(index < controller.mediaItemCount) { "No queue item at index $index (queue has ${controller.mediaItemCount})" }
                        // The queue screen's remove action: service-side removal with Undo history.
                        check(controller.removeQueueItemWithUndo(index, controller.getMediaItemAt(index).toSong())) {
                            "Service refused removing queue item $index (stale queue or party lock)"
                        }
                    }
                    "queue-stream" -> {
                        val song = requireNotNull(streamSong)
                        val mode = request.mode ?: STREAM_DEFAULT_MODE
                        if (mode == "replace") {
                            check(controller.sendCustomCommand(SessionCommand(ACTION_CLEAR_BOUNDED_CONTEXT, Bundle.EMPTY), Bundle.EMPTY).await().resultCode == 0) {
                                "Could not clear bounded queue context"
                            }
                            val item = QueueShuffle.withQueueMetadata(
                                song.copy(queueEntryId = UUID.randomUUID().toString(), queueTier = QueueTier.CONTEXT).toMediaItem(), newCanonicalIndex = 0)
                            QueueShuffle.setCanonicalContext(listOf(item))
                            controller.setMediaItems(listOf(item), 0, 0L)
                            controller.prepare()
                        } else {
                            // The queue screen's "play next" / "add to queue": user-queue tier at the coordinator's index.
                            val timeline = (0 until controller.mediaItemCount).map { controller.getMediaItemAt(it).toSong() }
                            val at = QueueCoordinator.findUserQueueInsertionIndex(timeline, controller.currentMediaItemIndex, isNext = mode == "next")
                            controller.addMediaItem(at, song.asQueueEntry(QueueTier.USER_QUEUE).toMediaItem())
                        }
                    }
                    "play" -> { controller.prepare(); controller.play() }
                    "pause" -> controller.pause()
                    "seek", "seek-before" -> {
                        val position = if (anchor != null) {
                            val nextIndex = controller.nextMediaItemIndex
                            check(controller.currentMediaItem?.mediaId == anchor.outTrackId && nextIndex != C.INDEX_UNSET &&
                                controller.getMediaItemAt(nextIndex).mediaId == anchor.inTrackId) { "Retained plan is not for the current queued pair" }
                            request.planId?.let { check(it == anchor.planId) { "Stale planId" } }
                            (anchor.frozenExitMs - (request.seconds * 1000.0).roundToLong()).coerceAtLeast(0L)
                        } else (request.seconds * 1000.0).roundToLong()
                        AutomixTelemetry.noteSeekOrigin("devctl:${request.action}")
                        controller.seekTo(position)
                    }
                }
                // One bracket, one Main stack: the engine snapshot and the controller's shown
                // position are read back-to-back, so the pair's sampling skew is the bracket
                // width reported below — never a connect-time state fetch before the snapshot.
                val bracketBeforeNs = SystemClock.elapsedRealtimeNanos()
                val engine = DevOverrides.engine?.get()
                val engineStatus = engine?.status()
                val prepStateName = engine?.prepState()?.name
                val enginePlanId = engine?.planId()
                val engineGeneration = engine?.generationNow()
                val engineStep = engine?.stepName()
                val shownPositionMs = controller.currentPosition
                val bracketAfterNs = SystemClock.elapsedRealtimeNanos()
                buildJsonObject {
                    put("settings", settingsJson())
                    if (engine != null) {
                        // The engine owns playback and keeps no PairPreparer state of its own: report what it
                        // actually holds. The same plan is retained process-wide, which is what plan/capture read.
                        put("engine", true)
                        put("status", engineStatus)
                        put("prepState", prepStateName); put("planId", enginePlanId)
                        put("generation", engineGeneration); put("engineStep", engineStep)
                    } else DevelopmentHooks.preparer()?.state?.value?.let { pair ->
                        put("prepState", pair.state.name); put("planId", pair.transitionPlanV1?.planId); put("generation", pair.generation)
                    }
                    put("syncBracketNs", bracketAfterNs - bracketBeforeNs)
                    put("currentIndex", controller.currentMediaItemIndex); put("positionMs", shownPositionMs)
                    put("shuffle", controller.shuffleModeEnabled)
                    put("isPlaying", controller.isPlaying); put("playWhenReady", controller.playWhenReady)
                    put("playbackState", controller.playbackState)
                    put("durationMs", controller.duration.takeIf { it >= 0 }?.let(::JsonPrimitive) ?: JsonNull)
                    put("queue", JsonArray((0 until controller.mediaItemCount).map { songJson(controller.getMediaItemAt(it).toSong()) }))
                    if (anchor != null) { put("planId", anchor.planId); put("transitionPointMs", anchor.frozenExitMs) }
                    put("note", "Media3 command accepted; playback/preparation may still be asynchronous")
                }
            }
        }
    }

    private suspend fun overrideCandidate(request: DevctlRequest): JsonObject {
        check(DevOverrides.engine?.get() == null) { ENGINE_NO_PORTFOLIO }
        val preparer = requireNotNull(DevelopmentHooks.preparer()) { "No playback preparation" }
        val current = requireNotNull(preparer.state.value) { "No prepared pair" }
        check(current.transitionPlanV1?.planId == request.planId) { "Stale planId; read candidates again" }
        check(current.state == PrepState.PREPARED) { "Override requires PREPARED, not ${current.state}" }
        val done = CompletableDeferred<JsonObject>()
        val work = DjmixHeavyJobLock.submitRender {
            try {
                check(done.isActive) { "Request cancelled" }
                val plans = preparer.ensurePortfolio(current).take(3)
                val candidate = selectDevctlCandidate(plans, request)
                check(candidate.planId != current.transitionPlanV1?.planId) { "Candidate is already current; no override applied" }
                val marked = promoteDevctlCandidate(preparer, current, candidate, plans.indexOf(candidate), request) { done.isActive }
                AutomixTelemetry.event("mix.devctl.override", mapOf("planId" to marked.planId, "generation" to marked.generation,
                    "outId" to marked.outTrackId, "inId" to marked.inTrackId, "marker" to marked.placementReasons.last()))
                done.complete(buildJsonObject { put("plan", json.encodeToJsonElement(marked)); put("rankingChanged", false) })
            } catch (error: Exception) { done.completeExceptionally(error) }
        }
        return try { done.await() } finally { if (!done.isCompleted) { done.cancel(); work.cancel(false) } }
    }

    private suspend fun log(limit: Int): JsonObject = withContext(Dispatchers.IO) {
        services.hydrateAsync().await()
        val selected = services.currentOrLastMix()
        fun lines(raw: List<String>) = JsonArray(raw.takeLast(limit).map { line ->
            runCatching { json.parseToJsonElement(line) }.getOrElse { JsonPrimitive(line) }
        })
        buildJsonObject {
            put("events_5min", lines(selected?.recentEvents.orEmpty()))
            put("telemetry_5min", lines((services.telemetryWriter?.recentLines().orEmpty() + selected?.telemetryLines.orEmpty()).distinct()))
            put("history", JsonArray(services.store?.recentTransitions(limit).orEmpty().map { row -> buildJsonObject {
                put("id", row.id); put("outId", row.outId); put("inId", row.inId); put("planId", row.planId)
                put("recipe", row.recipe); put("level", row.level); put("path", row.path); put("outcome", row.outcome)
                put("rating", row.rating); put("createdAt", row.createdAt)
                put("timings", runCatching { json.parseToJsonElement(row.timingsJson) }.getOrElse { JsonPrimitive(row.timingsJson) })
            } }))
        }
    }

    /** Existing process capture owner pins this exact selection and waits for its real tail. */
    private suspend fun export(audioOnly: Boolean): JsonObject {
        val selected = selected()
        val bundle = requireNotNull(services.flagSelectedMixAsync(selected).await()) { "Flag export unavailable" }
        return withContext(Dispatchers.IO) {
            val exports = File(context.filesDir, "devctl-exports").apply { check(isDirectory || mkdirs()) }
            // Keep bounded copies; the original flag archive remains owned by DiagnosticsBundler.
            exports.listFiles()?.sortedByDescending { it.lastModified() }?.drop(7)?.forEach { it.delete() }
            val engine = withContext(Dispatchers.Main) { DevOverrides.engine?.get() }
            var format = "wav"
            val file = if (audioOnly) ZipFile(bundle).use { zip ->
                val entry = zip.entries().asSequence().firstOrNull { it.name in setOf("mix_capture.wav", "mix_capture.flac") }
                if (entry != null) File(exports, "${UUID.randomUUID()}-${entry.name}").also { out -> zip.getInputStream(entry).use { input -> out.outputStream().use(input::copyTo) } }
                else {
                    // The engine renders the mix itself, so there is no LoopMix renderer capture. Its own
                    // output ring is the capture: the last ~29 s before the DSP chain, i.e. the mix as planned.
                    checkNotNull(engine) { "No captured audio in flag bundle: ${selected.audioCaptureStatus}; only a played native transition has capture" }
                    format = "f32le 48000 Hz stereo (engine output before DSP, last ~29 s)"
                    File(exports, "${UUID.randomUUID()}-engine-before-dsp.f32").also { out ->
                        check(engine.captureTo(out) >= 0) { "Engine has no output yet; play first" }
                    }
                }
            } else File(exports, "${UUID.randomUUID()}.zip").also { bundle.copyTo(it) }
            buildJsonObject {
                put("planId", selected.planId); put("generation", selected.generation)
                put("path", file.absolutePath); put("bytes", file.length())
                put("sha256", sha256(file)); put("bundlePath", bundle.absolutePath)
                if (audioOnly) put("format", format)
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buffer = ByteArray(65536); while (true) {
            val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n)
        } }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/** Borrow prewarmed sessions; only an uncached build is owned by this request until promotion. */
internal fun promoteDevctlCandidate(
    preparer: PairPreparer,
    current: PreparedPair,
    candidate: TransitionPlanV1,
    cursor: Int,
    request: DevctlRequest,
    isActive: () -> Boolean,
): TransitionPlanV1 {
    val cached = preparer.verifiedPortfolioCandidate(current, candidate)
    val prepared = cached ?: requireNotNull(preparer.buildPortfolioCandidate(current, candidate)) {
        "Candidate is not executable with this pair's prepared audio/stems"
    }
    val session = requireNotNull(prepared.preparedSession)
    val previousVerified = session.acousticVerifiedPlan
    var promoted = false
    try {
        val marked = markDevctlOverride(requireNotNull(prepared.transitionPlanV1), request, System.currentTimeMillis())
        session.acousticVerifiedPlan = marked
        check(isActive()) { "Request cancelled" }
        promoted = preparer.promotePortfolioCandidate(current, prepared.copy(transitionPlanV1 = marked), cursor)
        check(promoted) { "Override refused: stale pair, transition starting, insufficient lead, or no native verification (need at least 20s)" }
        return marked
    } finally {
        if (!promoted) {
            session.acousticVerifiedPlan = previousVerified
            if (cached == null) session.closeIfStillPrepared()
        }
    }
}
