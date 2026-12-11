package com.music.bitchord.devctl

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.work.WorkManager
import com.music.bitchord.BitChordApplication
import com.music.bitchord.data.LocalMediaRepository
import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.ACTION_CLEAR_BOUNDED_CONTEXT
import com.music.bitchord.playback.AutomixTelemetry
import com.music.bitchord.playback.DevelopmentHooks
import com.music.bitchord.playback.PlaybackService
import com.music.bitchord.playback.QueueShuffle
import com.music.bitchord.playback.djmix.DjmixHeavyJobLock
import com.music.bitchord.playback.djmix.PrepState
import com.music.bitchord.playback.djmix.RetainedMixContext
import com.music.bitchord.playback.djmix.store.DjmixDatabase
import com.music.bitchord.playback.djmix.work.LibraryAnalysisWorker
import com.music.bitchord.playback.djmix.work.QueueAnalysisWorker
import com.music.bitchord.playback.djmix.work.QueuePrepRegistry
import com.music.bitchord.playback.toMediaItem
import com.music.bitchord.playback.toSong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile
import kotlin.math.roundToLong

internal class DevctlCommands(private val context: Context) {
    private val services get() = (context.applicationContext as BitChordApplication).djmixServices
    private val json = DevctlRequest.json

    suspend fun execute(request: DevctlRequest): JsonObject {
        request.validate()
        val result: JsonElement = when (request.action) {
            "configure" -> withContext(Dispatchers.Main) {
                request.automix?.let(AppSettings::setSmartFadeEnabled)
                request.energy?.let(AppSettings::setAutomixEnergy)
                if (request.energyAuto) AppSettings.setAutomixEnergyAuto()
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
            "pair", "next", "play", "pause", "seek", "seek-before", "status" -> playback(request)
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
            "reset-analysis" -> resetAnalysis()
            else -> error("Unknown action")
        }
        return buildJsonObject { put("ok", true); put("action", request.action); put("result", result) }
    }

    private fun settingsJson(): JsonObject = buildJsonObject {
        put("automix", AppSettings.smartFadeEnabled.value)
        put("energyMode", AppSettings.automixEnergyMode.value.name)
        put("manualEnergy", AppSettings.automixEnergy.value)
        put("effectiveEnergy", AppSettings.effectiveMixEnergy())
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
        val anchor = if (request.action == "seek-before") selected().transitionPlanV1 else null
        return withContext(Dispatchers.Main) {
            val future = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
            try {
                val controller = future.await()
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
                buildJsonObject {
                    put("settings", settingsJson())
                    DevelopmentHooks.preparer()?.state?.value?.let { pair ->
                        put("prepState", pair.state.name); put("planId", pair.transitionPlanV1?.planId); put("generation", pair.generation)
                    }
                    put("currentIndex", controller.currentMediaItemIndex); put("positionMs", controller.currentPosition)
                    put("isPlaying", controller.isPlaying); put("playWhenReady", controller.playWhenReady)
                    put("playbackState", controller.playbackState)
                    put("durationMs", controller.duration.takeIf { it >= 0 }?.let(::JsonPrimitive) ?: JsonNull)
                    put("queue", JsonArray((0 until controller.mediaItemCount).map { songJson(controller.getMediaItemAt(it).toSong()) }))
                    if (anchor != null) { put("planId", anchor.planId); put("transitionPointMs", anchor.frozenExitMs) }
                    put("note", "Media3 command accepted; playback/preparation may still be asynchronous")
                }
            } finally { MediaController.releaseFuture(future) }
        }
    }

    private suspend fun overrideCandidate(request: DevctlRequest): JsonObject {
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
                val built = requireNotNull(preparer.buildPortfolioCandidate(current, candidate)) { "Candidate is not executable with this pair's prepared audio/stems" }
                var promoted = false
                try {
                    val verified = requireNotNull(built.transitionPlanV1)
                    val marked = markDevctlOverride(verified, request, System.currentTimeMillis())
                    built.preparedSession?.acousticVerifiedPlan = marked
                    check(done.isActive) { "Request cancelled" }
                    promoted = preparer.promotePortfolioCandidate(current, built.copy(transitionPlanV1 = marked), plans.indexOf(candidate))
                    check(promoted) { "Override refused: stale pair, transition starting, insufficient lead, or no native verification (need at least 20s)" }
                    AutomixTelemetry.event("mix.devctl.override", mapOf("planId" to marked.planId, "generation" to marked.generation,
                        "outId" to marked.outTrackId, "inId" to marked.inTrackId, "marker" to marked.placementReasons.last()))
                    done.complete(buildJsonObject { put("plan", json.encodeToJsonElement(marked)); put("rankingChanged", false) })
                } finally {
                    if (!promoted) built.preparedSession?.close()
                }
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
            val file = if (audioOnly) ZipFile(bundle).use { zip ->
                val entry = zip.entries().asSequence().firstOrNull { it.name in setOf("mix_capture.wav", "mix_capture.flac") }
                    ?: error("No captured audio in flag bundle: ${selected.audioCaptureStatus}; only a played native transition has capture")
                File(exports, "${UUID.randomUUID()}-${entry.name}").also { out -> zip.getInputStream(entry).use { input -> out.outputStream().use(input::copyTo) } }
            } else File(exports, "${UUID.randomUUID()}.zip").also { bundle.copyTo(it) }
            buildJsonObject {
                put("planId", selected.planId); put("generation", selected.generation)
                put("path", file.absolutePath); put("bytes", file.length())
                put("sha256", sha256(file)); put("bundlePath", bundle.absolutePath)
            }
        }
    }

    /** Only a fresh process with no analyzer/preparer ever bound can clear these caches. */
    private suspend fun resetAnalysis(): JsonObject = withContext(Dispatchers.IO) {
        check(!DevelopmentHooks.wasBound && QueuePrepRegistry.delegate == null) {
            "Force-stop the app first (host reset-analysis does this); a live analyzer could repopulate caches"
        }
        services.hydrateAsync().await()
        val work = WorkManager.getInstance(context)
        for (name in listOf(QueueAnalysisWorker.UNIQUE_WORK_NAME, LibraryAnalysisWorker.UNIQUE_ONCE_WORK_NAME,
            LibraryAnalysisWorker.UNIQUE_PERIODIC_WORK_NAME)) work.cancelUniqueWork(name).result.await()
        check(!DevelopmentHooks.wasBound && QueuePrepRegistry.delegate == null) { "Playback started during reset; retry after force-stop" }
        val database = requireNotNull(services.database) { "Analysis database unavailable" }.writableDatabase
        database.beginTransaction()
        val analysisRows: Int
        val stemRows: Int
        try {
            analysisRows = database.delete(DjmixDatabase.TABLE_TRACK_ANALYSIS, null, null)
            stemRows = database.delete(DjmixDatabase.TABLE_STEM_INDEX, null, null)
            database.setTransactionSuccessful()
        } finally { database.endTransaction() }
        // filesDir/stems contains model assets (not analysis cache); never remove it.
        val dirs = listOf(File(context.filesDir, "smart_analysis"),
            File(context.cacheDir, "stems"), File(context.noBackupFilesDir, "stems"))
        dirs.forEach { check(!it.exists() || it.deleteRecursively()) { "Could not clear ${it.name}" } }
        buildJsonObject {
            put("analysisRows", analysisRows); put("stemRows", stemRows)
            put("clearedDirectories", JsonArray(dirs.map { JsonPrimitive(it.absolutePath) }))
            put("tasteAndHistoryPreserved", true); put("modelsAndMusicPreserved", true)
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
