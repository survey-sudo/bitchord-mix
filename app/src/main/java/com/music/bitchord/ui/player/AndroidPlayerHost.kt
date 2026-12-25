package com.music.bitchord.ui.player

import com.music.bitchord.wear.WearBridge
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import com.music.bitchord.connect.LanConnect
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.music.bitchord.BitChordApplication
import com.music.bitchord.data.canvas.CanvasArtwork
import com.music.bitchord.data.canvas.CanvasRepository
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.LyricsTranslation
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.LastPlayerScreen
import com.music.bitchord.data.settings.MixTransitionView
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.planner.CamelotKey
import com.music.bitchord.playback.MusicOnlyPlayback
import com.music.bitchord.playback.AudioOutputStatus
import com.music.bitchord.playback.AudioRouting
import com.music.bitchord.playback.AutoMixVisualFeed
import com.music.bitchord.playback.PlaybackService
import com.music.bitchord.playback.djmix.DjmixServices
import com.music.bitchord.playback.djmix.ExplicitRatingIdentity
import com.music.bitchord.playback.djmix.RetainedMixContext
import com.music.bitchord.playback.djmix.diagnostics.DiagnosticsBundler
import com.music.bitchord.playback.djmix.diagnostics.DjmixFlags
import com.music.bitchord.playback.djmix.store.AnalysisLookupResult
import com.music.bitchord.playback.djmix.store.DjmixAnalysisStore
import com.music.bitchord.playback.djmix.store.TransitionRecord
import com.music.bitchord.playback.smart.MixInspectorFeed
import com.music.bitchord.playback.smart.MixInspectorKey
import com.music.bitchord.playback.smart.MixInspectorPhase
import com.music.bitchord.playback.smart.MixInspectorState
import java.io.File
import com.music.bitchord.playback.audio.bitperfect.BitPerfectOutput
import com.music.bitchord.playback.audio.bitperfect.DacVolume
import com.music.bitchord.playback.cast.CastController
import com.music.bitchord.ui.components.backdrop.backdrops.SnapshotBackdrop
import com.music.bitchord.ui.components.backdrop.backdrops.rememberSnapshotBackdrop
import com.music.bitchord.ui.components.backdrop.backdrops.snapshotBackdropSource
import com.music.bitchord.ui.components.isGlassSupported
import com.music.bitchord.ui.components.menuBackdropFrost
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Tier-0 Safe Native already ready must not wait out an open hero stem upgrade.
 * An armed or running transition still refuses the jump.
 */
internal fun mixNowPermitted(
    canMixNow: Boolean,
    phase: MixInspectorPhase?,
    nativeSessionReady: Boolean,
): Boolean {
    if (phase == MixInspectorPhase.ARMED || phase == MixInspectorPhase.RUNNING || phase == MixInspectorPhase.DONE) {
        return false
    }
    if (canMixNow) return true
    return nativeSessionReady && (phase == MixInspectorPhase.PREPARED ||
        phase == MixInspectorPhase.STEMMING || phase == MixInspectorPhase.BUILDING)
}

/**
 * The phone's answers to [PlayerHost]: AppSettings, the Media3 Canvas decoder,
 * AudioRouting and the music stream's volume, the party, and the lyric
 * translation endpoint — each exactly what the player read directly before it
 * moved into the shared module.
 */
class AndroidPlayerHost(context: Context) : PlayerHost {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val main = Handler(Looper.getMainLooper())

    override val autoMixVisualState get() = AutoMixVisualFeed.state

    // FORK-HOOK(mix-inspector): only the playback engine can accept a re-pick for this preparation.
    override fun remixCurrentTransition(key: MixInspectorKey): Boolean = MixInspectorFeed.remixCurrentTransition(key)

    override fun onAutoMixScrubIntent() = AutoMixVisualFeed.cancel()

    @Composable
    override fun autoMixIncomingReveal(
        eased: () -> Float,
        reducedMotion: () -> Boolean,
        generation: Long,
        blur: Boolean,
    ): Modifier = androidAutoMixIncomingReveal(eased, reducedMotion, generation, blur)

    override val supportsAutoMixCanvas: Boolean get() = true

    // Inspector, History and playback all use the application's process owner.
    private val djmixServices: DjmixServices get() = (app as BitChordApplication).djmixServices
    val djmixFlags: DjmixFlags get() = requireNotNull(djmixServices.flags)

    /** Null only when djmix.db could not be opened; history reads then return empty. */
    val djmixStore: DjmixAnalysisStore? get() = djmixServices.store

    @Volatile
    private var controllerRef: MediaController? = null

    init {
        // :sharedUi cannot import app/ and PlayerHost has no rating/flag/mixNow/flowSort
        // hooks, so the Mix Inspector & Queue read these handlers from
        // [MixInspectorActions] / [QueueFlowSortActions] (simple same-package bridges, KMP-safe).
        MixInspectorActions.thumbs = { state, rating -> rateTransition(state, rating) }
        MixInspectorActions.flag = { state -> flagTransition(state) }
        MixInspectorActions.flagPill = { state, label -> flagFromPill(state, label) }
        MixInspectorActions.mixNow = { view -> triggerMixNow(view) }
        MixInspectorActions.nudge = { nudge -> djmixServices.recordRankingNudge(nudge) }
        QueueFlowSortActions.sortUserQueue = { anchor, userSongs -> sortUserQueueByHarmonicFlow(anchor, userSongs) }
    }

    private fun warmControllerOnMain() {
        if (controllerRef?.isConnected == true) return
        main.post {
            if (controllerRef?.isConnected == true) return@post
            scope.launch(Dispatchers.Main) {
                runCatching {
                    val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
                    controllerRef = MediaController.Builder(app, token).buildAsync().await()
                }
            }
        }
    }

    /**
     * Jumps cleanly to ~4 bars before the prepared frozen transition exit so
     * `MixMachine` preserves the prepared `LoopMixSession`/stems and fires cleanly
     * at the next 4-bar commit boundary.
     */
    fun triggerMixNow(view: MixTransitionView?): Boolean {
        val inspector = MixInspectorFeed.state.value
        if (view == null || !mixNowPermitted(
                canMixNow = view.canMixNow,
                phase = inspector?.phase,
                nativeSessionReady = inspector?.nativeSessionReady == true,
            )
        ) return false
        val targetMs = view.mixNowTargetMs ?: return false
        if (ListenTogether.state.value.inParty) {
            showMessage("Mix Now unavailable during Listen Together")
            return false
        }
        val phase = MixInspectorFeed.state.value?.phase
        if (phase != null && phase >= MixInspectorPhase.ARMED) {
            showMessage("Transition is already starting")
            return false
        }
        scope.launch(Dispatchers.Main) {
            val controller = controllerRef?.takeIf { it.isConnected } ?: runCatching {
                val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
                MediaController.Builder(app, token).buildAsync().await().also { controllerRef = it }
            }.getOrNull()
            if (controller == null) {
                showMessage("Could not connect to playback service")
                return@launch
            }
            val latestPhase = MixInspectorFeed.state.value?.phase
            if (latestPhase != null && latestPhase >= MixInspectorPhase.ARMED) {
                showMessage("Transition is already starting")
                return@launch
            }
            if (controller.currentPosition >= targetMs) {
                showMessage("Transition is already within 4 bars")
                return@launch
            }
            val key = inspector?.key
            if (key == null || !MixInspectorFeed.requestMixNow(key)) {
                showMessage("The four-bar mix is still preparing")
                return@launch
            }
            controller.seekTo(targetMs)
            showMessage("Mixing in next 4 bars")
        }
        return true
    }

    /**
     * Deterministic greedy + 2-opt Smart Harmonic & Energy Flow Sort over analyzed
     * USER-queue items, anchored to [anchorSong] (currently playing) when analyzed.
     * Unanalyzed items remain in their original relative order after the sorted flow.
     */
    suspend fun sortUserQueueByHarmonicFlow(
        anchorSong: Song?,
        userSongs: List<Song>,
    ): FlowSortResult? = withContext(Dispatchers.IO) {
        val store = djmixStore ?: return@withContext null
        if (userSongs.size < 2) return@withContext null

        val cache = HashMap<String, TrackAnalysisV3?>()
        fun lookup(song: Song?): TrackAnalysisV3? {
            val id = song?.videoId?.takeIf { it.isNotBlank() } ?: return null
            return cache.getOrPut(id) {
                (store.getAnalysis(id, null, emptyMap()) as? AnalysisLookupResult.Fresh)
                    ?.analysis
                    ?.takeIf { it.isUsable }
            }
        }

        val anchorFeat = toFlowFeature(lookup(anchorSong))
        val features = userSongs.map { toFlowFeature(lookup(it)) }
        val analyzedIndices = userSongs.indices.filter { features[it] != null }
        val unanalyzedIndices = userSongs.indices.filter { features[it] == null }
        if (analyzedIndices.size < 2) return@withContext null

        fun cost(from: FlowTrackFeature, to: FlowTrackFeature): Double {
            val harmony = CamelotKey.compatibilityScore(
                outKey = from.keyCamelot,
                inKey = to.keyCamelot,
                outConfidence = from.keyConfidence,
                inConfidence = to.keyConfidence,
            )
            val harmonicCost = (1.0 - harmony) * 3.0
            val tempoCost = minTempoFoldDelta(from.bpm, to.bpm) * 12.0
            val energyDiff = to.energy - from.energy
            val energyCost = abs(energyDiff) * 1.2 + if (energyDiff < -0.15) 0.25 else 0.0
            return harmonicCost + tempoCost + energyCost
        }

        val remaining = analyzedIndices.toMutableList()
        val startIdx = if (anchorFeat != null) {
            remaining.minWithOrNull(
                compareBy<Int> { cost(anchorFeat, features[it]!!) }.thenBy { it },
            )!!
        } else {
            remaining.minWithOrNull(
                compareBy<Int> { candidate ->
                    val feat = features[candidate]!!
                    remaining.filter { it != candidate }.sumOf { other -> cost(feat, features[other]!!) }
                }.thenBy { it },
            )!!
        }
        remaining.remove(startIdx)
        val route = ArrayList<Int>(analyzedIndices.size).apply { add(startIdx) }
        while (remaining.isNotEmpty()) {
            val currentFeat = features[route.last()]!!
            val nextIdx = remaining.minWithOrNull(
                compareBy<Int> { cost(currentFeat, features[it]!!) }.thenBy { it },
            )!!
            remaining.remove(nextIdx)
            route.add(nextIdx)
        }

        fun routeCost(seq: List<Int>): Double {
            var total = if (anchorFeat != null) cost(anchorFeat, features[seq.first()]!!) else 0.0
            for (k in 0 until seq.lastIndex) {
                total += cost(features[seq[k]]!!, features[seq[k + 1]]!!)
            }
            return total
        }

        // Bounded deterministic 2-opt refinement over the open flow path.
        var bestCost = routeCost(route)
        val n = route.size
        if (n >= 3) {
            for (pass in 0 until 64) {
                var improved = false
                for (i in 0 until n - 1) {
                    for (j in i + 1 until n) {
                        reverseSublist(route, i, j)
                        val candidateCost = routeCost(route)
                        if (candidateCost + 1e-9 < bestCost) {
                            bestCost = candidateCost
                            improved = true
                        } else {
                            reverseSublist(route, i, j)
                        }
                    }
                }
                if (!improved) break
            }
        }

        val sortedIndices = route + unanalyzedIndices
        FlowSortResult(
            sortedIndices = sortedIndices,
            analyzedCount = analyzedIndices.size,
            totalCount = userSongs.size,
        )
    }

    private data class FlowTrackFeature(
        val bpm: Double,
        val keyCamelot: String?,
        val keyConfidence: Float,
        val energy: Double,
    )

    private fun toFlowFeature(analysis: TrackAnalysisV3?): FlowTrackFeature? {
        if (analysis == null || !analysis.isUsable || analysis.bpm <= 0.0) return null
        val energy = if (analysis.energyCurve.isNotEmpty()) {
            analysis.energyCurve.average().coerceIn(0.0, 1.0)
        } else {
            ((analysis.integratedLufs + 28.0) / 20.0).coerceIn(0.0, 1.0)
        }
        return FlowTrackFeature(
            bpm = analysis.bpm,
            keyCamelot = analysis.keyCamelot,
            keyConfidence = analysis.keyConfidence,
            energy = energy,
        )
    }

    private fun minTempoFoldDelta(fromBpm: Double, toBpm: Double): Double {
        if (fromBpm <= 0.0 || toBpm <= 0.0) return 0.5
        val raw = fromBpm / toBpm
        val foldedHalf = abs(1.0 - (raw * 0.5))
        val foldedOne = abs(1.0 - raw)
        val foldedDouble = abs(1.0 - (raw * 2.0))
        return min(foldedOne, min(foldedHalf, foldedDouble))
    }

    private fun reverseSublist(list: MutableList<Int>, from: Int, to: Int) {
        var lo = from
        var hi = to
        while (lo < hi) {
            val tmp = list[lo]
            list[lo] = list[hi]
            list[hi] = tmp
            lo++
            hi--
        }
    }

    /** Rate only the archived frozen generation currently shown by the inspector. */
    fun rateTransition(state: MixInspectorState, rating: Int) {
        val identity = djmixServices.retainedMixContextFor(state)?.ratingIdentity()
        if (identity == null) {
            showMessage("No recorded transition for this generation yet")
            return
        }
        scope.launch {
            val saved = djmixServices.recordExplicitRating(identity, rating).await()
            showMessage(
                when {
                    !saved -> "Rating not saved"
                    rating > 0 -> "Rated up"
                    rating < 0 -> "Rated down"
                    else -> "Rating cleared"
                },
            )
        }
    }

    /** Flag the inspected transition: write a diagnostics bundle and share it. */
    fun flagTransition(state: MixInspectorState) {
        bundleAndShare(djmixServices.retainedMixContextFor(state))
    }

    /** Flag a history row (Settings → History long-press / menu). */
    fun flagRecord(record: TransitionRecord) {
        bundleAndShare(djmixServices.retainedMixContextFor(record))
    }

    /** Newest-first transition history for Settings → History (last 100). */
    suspend fun historyRecords(limit: Int = 100): List<TransitionRecord> =
        withContext(Dispatchers.IO) { djmixStore?.recentTransitions(limit).orEmpty() }

    /** Re-rate a history row; `1` up, `-1` down, `0` clear. */
    suspend fun updateHistoryRating(id: Long, rating: Int): Boolean {
        val record = historyRecords().firstOrNull { it.id == id } ?: return false
        val identity = djmixServices.ratingIdentityFor(record) ?: return false
        return djmixServices.recordExplicitRating(identity, rating).await()
    }

    /** Clear all learned taste weights (Settings → "Reset learned preferences"). */
    suspend fun resetLearnedPreferences(): Boolean = djmixServices.resetLearnedPreferences().await()

    /** Share the newest diagnostics bundle, if one exists. */
    suspend fun shareLatestDiagnostics(): Boolean {
        val latest = withContext(Dispatchers.IO) {
            djmixServices.diagnosticsBundler?.listBundles()?.firstOrNull()
        } ?: run {
            showMessage("No diagnostics bundle yet")
            return false
        }
        return withContext(Dispatchers.Main) { shareFile(latest) }
    }

    /**
     * One-tap flag from the player's Automix pill. [state] is the pair the pill showed; null means the
     * mix in flight. A pair that cannot be matched to a retained mix is refused rather than swapped for
     * whichever mix happens to be current, since the pill may be showing a blend that just ended.
     */
    fun flagFromPill(state: MixInspectorState?, pillLabel: String?) {
        val context = if (state != null) djmixServices.retainedMixContextFor(state) else djmixServices.currentOrLastMix()
        bundleAndShare(context, pillLabel)
    }

    private fun bundleAndShare(context: RetainedMixContext?, pillLabel: String? = null) {
        if (context == null) {
            showMessage("No diagnostics context for this transition")
            return
        }
        val pendingBundle = djmixServices.flagSelectedMixAsync(context, pillLabel)
        scope.launch(Dispatchers.IO) {
            val bundle = pendingBundle.await()
            val summary = bundle?.let { djmixServices.diagnosticsBundler?.readSummary(it) }
            withContext(Dispatchers.Main) {
                val copied = summary != null && copyToClipboard("BitChord mix flag", summary)
                showMessage(
                    when {
                        bundle == null -> "Diagnostics bundle not written"
                        !shareFile(bundle) -> "Diagnostics saved${if (copied) ", summary copied" else ""}; could not open sharing"
                        copied -> "Flagged · summary copied"
                        else -> "Flagged for diagnostics"
                    },
                )
            }
        }
    }

    private fun copyToClipboard(label: String, text: String): Boolean = runCatching {
        val clipboard = app.getSystemService(ClipboardManager::class.java) ?: return@runCatching false
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        true
    }.getOrDefault(false)

    private fun shareFile(file: File): Boolean {
        val intent = DiagnosticsBundler.buildShareChooser(app, file)
        if (intent == null) return false
        return runCatching {
            app.startActivity(intent.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            true
        }.getOrDefault(false)
    }


    override val settings: PlayerSettingsSource = object : PlayerSettingsSource {
        override val animatedCanvas get() = AppSettings.animatedCanvas
        override val disableArtistVideo get() = AppSettings.disableArtistVideo
        override val audioQualityCellular get() = AppSettings.audioQualityCellular
        override val audioQualityWifi get() = AppSettings.audioQualityWifi
        override val canvasOverCellular get() = AppSettings.canvasOverCellular
        override val fullBleedArtwork get() = AppSettings.fullBleedArtwork
        override val portraitCoverArt get() = AppSettings.portraitCoverArt
        override val showTotalDuration get() = AppSettings.showTotalDuration
        override val hideSongStatus get() = AppSettings.hideSongStatus
        override val hideLyricsPreview get() = AppSettings.hideLyricsPreview
        override val showQueueHistory get() = AppSettings.showQueueHistory
        override val hideVolumeBar get() = AppSettings.hideVolumeBar
        override val hidePlayerHandle get() = AppSettings.hidePlayerHandle
        override val hideStatusBar get() = AppSettings.hideStatusBarInPlayer
        override val lastPlayerScreen get() = AppSettings.lastPlayerScreen
        override val playerTheme get() = AppSettings.playerTheme
        override val lyricsBlur get() = AppSettings.lyricsBlur
        override val lyricsOffsetMs get() = AppSettings.lyricsOffsetMs
        override val lyricsSourceOrder get() = AppSettings.lyricsSourceOrder
        override val meteredConnection get() = AppSettings.meteredConnection
        override val streamCeilingOverride get() = AppSettings.streamCeilingOverride
        override val preferUsbDac get() = AppSettings.preferUsbDac
        override val disableSpotifyCanvas get() = AppSettings.disableSpotifyCanvas
        override val prioritizeSpotifyCanvas get() = AppSettings.effectivePrioritizeSpotifyCanvas
        override val reduceAnimation get() = AppSettings.reduceAnimation
        override val reduceDynamicBlur get() = AppSettings.reduceDynamicBlur
        override val disableBlendEffects get() = AppSettings.disableBlendEffects
        override val showNerdStats get() = AppSettings.showNerdStats
        override val showBestPart get() = AppSettings.showBestPart
        override val showListenTogetherButton get() = AppSettings.showListenTogetherButton
        override val smartAnalysis get() = AppSettings.smartAnalysis
        override val automixDetail get() = AppSettings.automixDetail
        // FORK-HOOK(player-status): expose AppSettings.automixStatus to sharedUi
        override val automixStatus get() = AppSettings.automixStatus
        // FORK-HOOK(mix-inspector): AppSettings exposes the shared feed read-only.
        override val mixInspector get() = AppSettings.mixInspector
        override val automixEnergy get() = AppSettings.automixEnergy
        override val automixEnergyMode get() = AppSettings.automixEnergyMode
        override val automixEffectiveEnergy get() = AppSettings.automixEffectiveEnergy
        override val canSetMixEnergy get() = true
        override val automixTechnicalDetails get() = AppSettings.automixInspectorEnabled
        override fun setAutomixEnergy(value: Int) = AppSettings.setAutomixEnergy(value)
        override fun setAutomixEnergyAuto() = AppSettings.setAutomixEnergyAuto()
        override val automixCooling get() = AppSettings.automixCooling
        override val smartFadeEnabled get() = AppSettings.smartFadeEnabled
        override val autoMixArtwork get() = AppSettings.autoMixArtwork
        override val smartMixInProgress get() = AppSettings.smartMixInProgress
        override val smartMixBlend get() = AppSettings.smartMixBlend
        override val smartMixView get() = AppSettings.smartMixView
        override val smartMixProgress get() = AppSettings.smartMixProgress
        override val smartMixPreview get() = AppSettings.smartMixPreview
        override val smartTransitionWindow get() = AppSettings.smartTransitionWindow
        override val spotifyCanvasAutoHide get() = AppSettings.effectiveSpotifyCanvasAutoHide
        override val syncedLyrics get() = AppSettings.syncedLyrics
        override val translationLanguage get() = AppSettings.translationLanguage
        override val versionAlignmentInProgress get() = AppSettings.versionAlignmentInProgress

        override fun setLastPlayerScreen(value: LastPlayerScreen) = AppSettings.setLastPlayerScreen(value)
        override fun setLyricsOffsetMs(value: Int) = AppSettings.setLyricsOffsetMs(value)
        override val karaokeFeature get() = AppSettings.karaokeFeature
        override val karaokeEnabled get() = AppSettings.karaokeEnabled
        override val karaokeMix get() = AppSettings.karaokeMix
        override val karaokeStatus get() = AppSettings.karaokeStatus
        override val karaokeUnsupported get() = com.music.bitchord.playback.karaoke.KaraokeDevice.unsupported
        override val karaokeVocalsOnly get() = com.music.bitchord.playback.karaoke.KaraokeDevice.vocalsOnly
        override fun setKaraokeEnabled(on: Boolean) {
            // A phone that can't run it never switches it on; the button says why instead.
            AppSettings.karaokeEnabled.value = on && AppSettings.karaokeFeature.value &&
                !com.music.bitchord.playback.karaoke.KaraokeDevice.unsupported.value
        }
        override fun setKaraokeLevel(stem: com.music.bitchord.ui.player.KaraokeStem, value: Float) =
            AppSettings.setKaraokeLevel(stem, value)
        override fun setMixViewOpen(open: Boolean) {
            AppSettings.mixViewOpen.value = open
            if (open) warmControllerOnMain()
        }
    }

    override fun cachedCanvas(song: Song): CanvasArtwork? = CanvasRepository.cached(song)

    override suspend fun canvasFor(song: Song): CanvasArtwork? = CanvasRepository.canvasFor(song)

    override suspend fun bestPartMs(song: Song): Long? =
        com.music.bitchord.ui.replay.year.BestParts.startFor(app, song)
            .takeIf { it.source != com.music.bitchord.ui.replay.year.BestPartStart.Source.FALLBACK }
            ?.startMs

    @Composable
    override fun CanvasVideo(spec: CanvasVideoSpec, modifier: Modifier) = AndroidCanvasVideo(spec, modifier)

    override val musicVideoSupported: Boolean get() = true

    @Composable
    override fun MusicVideo(videoId: String, fit: Boolean, onRenderedChanged: (Boolean) -> Unit, modifier: Modifier) =
        AndroidMusicVideo(videoId, fit, onRenderedChanged, modifier)

    override fun showsMusicVideoPicture(videoId: String): Boolean = MusicOnlyPlayback.showsPicture(videoId)

    override val musicVideoAspect: StateFlow<Float> get() = MusicVideoEngine.aspect

    override val musicVideoQuality: StateFlow<MusicVideoQualityUi> get() = MusicVideoEngine.quality

    override fun setMusicVideoQuality(height: Int?) = MusicVideoEngine.setQuality(height)

    @Composable
    override fun rememberRemoteArtworkUrl(song: Song?): String? =
        com.music.bitchord.ui.components.rememberRemoteArtworkUrl(song)

    // Lazy, all three: the player is not the first thing the process does, and
    // none of these objects should be woken for a launch that never opens it.
    override val volume: SystemVolume by lazy { CastAwareVolume(MusicStreamVolume(app), scope) }

    @Composable
    override fun rememberAudioOutputs(): List<AudioOutputDevice> {
        val outputs = rememberAndroidAudioOutputs()
        val cast by CastController.state.collectAsStateWithLifecycle()
        val watch by WearBridge.watchOutput.collectAsStateWithLifecycle()
        val pc by LanConnect.speakerPeer.collectAsStateWithLifecycle()
        // While a receiver is the speaker no output of this phone is the one
        // playing, so none of them is lit; the Cast, watch or PC row is.
        return if (cast.casting || watch.active || pc != null) outputs.map { it.copy(isActive = false) } else outputs
    }

    @Composable
    override fun rememberOutputPicker(onOpen: () -> Unit): () -> Unit = rememberAndroidOutputPicker(onOpen)

    override fun selectAudioOutput(id: Int?) {
        // Picking an output of this phone is picking this phone: the receiver
        // is let go of, and the music carries on here if it was playing.
        if (CastController.state.value.casting) CastController.disconnect(resumeHere = true)
        AudioRouting.select(id)
        WearBridge.leaveWatchOutput()
        LanConnect.leavePeer(resumeHere = true)
    }

    override val connectOutputs: StateFlow<List<ConnectOutputUi>> by lazy {
        combine(LanConnect.peers, LanConnect.speakerPeer) { peers, speaker ->
            peers.map { peer ->
                ConnectOutputUi(
                    id = peer.id,
                    name = peer.name,
                    form = peer.form,
                    active = peer.id == speaker,
                    playing = peer.state?.takeIf { it.active && it.playing && peer.id != speaker }?.track?.title,
                )
            }
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    }

    override fun selectConnectOutput(id: String) = LanConnect.selectPeer(id)

    override val watchOutput: StateFlow<WatchOutputUi> by lazy {
        WearBridge.watchOutput
            .map { WatchOutputUi(available = it.available, name = it.name, active = it.active) }
            .stateIn(scope, SharingStarted.Eagerly, WatchOutputUi())
    }

    override fun refreshWatchOutput() = WearBridge.refreshWatchOutput(app)

    override fun selectWatchOutput() {
        // One speaker at a time: a receiver lets go first, quietly, and the
        // watch picks the queue up from where the phone's player is.
        if (CastController.state.value.casting) CastController.disconnect(resumeHere = false)
        LanConnect.leavePeer(resumeHere = false)
        WearBridge.selectWatchOutput()
    }

    override val outputFormat: StateFlow<OutputFormatUi> by lazy {
        combine(AudioOutputStatus.current, BitPerfectOutput.status) { status, bitPerfect ->
            status.toOutputFormat(bitPerfect)
        }.stateIn(
            scope,
            SharingStarted.Eagerly,
            AudioOutputStatus.current.value.toOutputFormat(BitPerfectOutput.status.value),
        )
    }

    override val party: StateFlow<PartyUi> by lazy {
        ListenTogether.state
            .map { it.toPartyUi() }
            .stateIn(scope, SharingStarted.Eagerly, ListenTogether.state.value.toPartyUi())
    }

    override suspend fun translateLyrics(
        trackId: String,
        lines: List<LyricLine>,
        targetLanguageTag: String,
    ): LyricsTranslationResult =
        when (val result = LyricsTranslation.translate(trackId, lines, targetLanguageTag)) {
            is LyricsTranslation.Result.Translated -> LyricsTranslationResult.Translated(result.lines)
            is LyricsTranslation.Result.SameLanguage -> LyricsTranslationResult.SameLanguage(result.language)
            LyricsTranslation.Result.Unavailable -> LyricsTranslationResult.Unavailable
        }

    override suspend fun romanizeLyrics(
        trackId: String,
        lines: List<LyricLine>,
        targetLanguageTag: String,
    ): LyricsRomanizationResult =
        when (val result = LyricsTranslation.romanize(trackId, lines, targetLanguageTag)) {
            is LyricsTranslation.RomanizationResult.Romanized -> LyricsRomanizationResult.Romanized(result.lines)
            LyricsTranslation.RomanizationResult.AlreadyRomanized -> LyricsRomanizationResult.AlreadyRomanized
            LyricsTranslation.RomanizationResult.Unavailable -> LyricsRomanizationResult.Unavailable
        }

    override fun showMessage(message: String) {
        main.post { Toast.makeText(app, message, Toast.LENGTH_SHORT).show() }
    }

    override val castState: StateFlow<CastUi> by lazy {
        CastController.ensureStarted(app)
        CastController.state
            .map { CastUi(supported = it.supported, connectedName = it.connectedName, connecting = it.connecting) }
            .stateIn(scope, SharingStarted.Eagerly, CastUi())
    }

    @Composable
    override fun CastDialog(hazeState: HazeState, onDismiss: () -> Unit) =
        com.music.bitchord.ui.components.CastDialog(hazeState = hazeState, onDismiss = onDismiss)

    @Composable
    override fun AudioPipelineDialog(hazeState: HazeState, isPlaying: Boolean, onDismiss: () -> Unit) =
        com.music.bitchord.ui.components.AudioPipelineDialog(
            hazeState = hazeState,
            onDismiss = onDismiss,
            isPlaying = isPlaying,
        )

    // The ⋯ menu's own material: a still of the player, blurred under each
    // panel exactly as [menuBackdropFrost] blurs it under the menu. Below
    // Android 12 there is no RenderEffect to blur it with.
    @Composable
    override fun rememberPlayerFrost(): PlayerFrost? {
        if (!isGlassSupported()) return null
        val backdrop = rememberSnapshotBackdrop()
        return remember(backdrop) { BackdropPlayerFrost(backdrop) }
    }

    // The phone is the platform that can turn picked lyrics into a picture: a
    // bitmap, a canvas, the gallery and the chooser are all Android's here. The
    // desktop has no answer to it, so it never sees the pick mode at all.
    override val lyricsShareAvailable: Boolean get() = true

    @Composable
    override fun LyricsShareSheet(
        hazeState: HazeState,
        request: LyricsShareRequest,
        onDismiss: () -> Unit,
    ) = AndroidLyricsShareSheet(hazeState = hazeState, request = request, onDismiss = onDismiss)
}

/** A held popup must never act on a newer generation of the same track pair. */
internal fun DjmixServices.retainedMixContextFor(state: MixInspectorState): RetainedMixContext? {
    val registry = retainedMixContexts.value
    return listOfNotNull(registry.active, registry.lastCompleted).firstOrNull {
        it.generation == state.generation && it.outTrackId == state.current.mediaId &&
            it.inTrackId == state.next.mediaId && it.transitionPlanV1.recipeId == state.recipeId
    }
}

internal fun DjmixServices.retainedMixContextFor(record: TransitionRecord): RetainedMixContext? {
    val registry = retainedMixContexts.value
    val generation = (archivedRatingFields(record)?.get("generation") as? JsonPrimitive)?.longOrNull
    return listOfNotNull(registry.active, registry.lastCompleted).firstOrNull {
        it.planId == record.planId && it.outTrackId == record.outId && it.inTrackId == record.inId &&
            it.transitionPlanV1.recipeId == record.recipe &&
            (it.recordId == record.id || (it.recordId == null && it.generation == generation)) &&
            (generation == null || it.generation == generation)
    }
}

/** Legacy rows without a frozen generation cannot safely create a learning signal. */
internal fun DjmixServices.ratingIdentityFor(record: TransitionRecord): ExplicitRatingIdentity? {
    val retained = retainedMixContextFor(record)
    val fields = archivedRatingFields(record)
    val generation = retained?.generation ?: (fields?.get("generation") as? JsonPrimitive)?.longOrNull ?: return null
    if (record.id <= 0L || generation < 0L || record.planId.isBlank() || record.recipe.isBlank()) return null
    return ExplicitRatingIdentity(
        recordId = record.id,
        planId = record.planId,
        generation = generation,
        recipeId = record.recipe,
        genreClass = retained?.genreClass ?: (fields?.get("genreClass") as? JsonPrimitive)?.contentOrNull,
    )
}

private fun archivedRatingFields(record: TransitionRecord) = runCatching {
    Json.parseToJsonElement(record.timingsJson).jsonObject
}.getOrNull()

/**
 * The output's format line, and whether the track is reaching the DAC
 * bit-perfect. On the exclusive output the format is the one written to
 * the DAC, not the ordinary AudioTrack's, which is idle meanwhile.
 */
private fun AudioOutputStatus.Snapshot.toOutputFormat(bitPerfect: BitPerfectOutput.Status): OutputFormatUi {
    val encoding = if (bitPerfect.active) "${bitPerfect.outputBits}-bit PCM" else AudioOutputStatus.encodingLabel(this)
    val rate = (if (bitPerfect.active) bitPerfect.sampleRateHz else actualSampleRateHz)?.takeIf { it > 0 }
    val format = if (rate == null) {
        encoding
    } else {
        "$encoding · ${"%.1f".format(Locale.ROOT, rate / 1000f).removeSuffix(".0")} kHz"
    }
    val dacLimited = bitPerfect.active && bitPerfect.dacLimited
    return OutputFormatUi(
        summary = if (dacLimited) "$format · DAC max" else format,
        bitPerfect = bitPerfect.active && bitPerfect.exact,
        dacLimited = dacLimited,
    )
}

private fun ListenTogether.State.toPartyUi() = PartyUi(
    inParty = inParty,
    controlsLocked = controlsLocked,
    members = members,
    you = you,
    code = code,
)

/**
 * The volume bar's level: the receiver's while the music is on one, the DAC's
 * own while direct USB output drives it, the music stream's otherwise. The two are different numbers on different devices, and
 * the bar must never show one while moving the other.
 */
private class CastAwareVolume(
    private val system: SystemVolume,
    scope: CoroutineScope,
) : SystemVolume {
    override val level: StateFlow<Float> = combine(
        system.level,
        CastController.volume,
        CastController.state.map { it.casting },
        WearBridge.watchOutput,
        DacVolume.level,
        LanConnect.speakerVolume,
    ) { values ->
        val phone = values[0] as Float
        val receiver = values[1] as Float
        val casting = values[2] as Boolean
        val watch = values[3] as com.music.bitchord.wear.WatchOutputState
        val dac = values[4] as Float?
        val pc = values[5] as Float?
        when {
            casting -> receiver
            pc != null -> pc
            watch.active -> watch.volume
            // Direct USB: the music stream no longer reaches the DAC, so its
            // own hardware volume is the only one that means anything.
            dac != null -> dac
            else -> phone
        }
    }
        .stateIn(scope, SharingStarted.Eagerly, system.level.value)

    override fun set(level: Float) {
        when {
            CastController.state.value.casting -> CastController.setVolume(level)
            LanConnect.speakerPeer.value != null -> LanConnect.setPeerVolume(level)
            WearBridge.watchOutput.value.active -> WearBridge.setWatchVolume(level)
            DacVolume.level.value != null -> DacVolume.set(level)
            else -> system.set(level)
        }
    }

    override fun refresh() = system.refresh()
}

/**
 * The music stream's volume. Hardware keys and the system panel change it
 * behind the app's back, so Settings is watched and the level follows.
 */
private class MusicStreamVolume(private val context: Context) : SystemVolume {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val _level = MutableStateFlow(read())
    override val level: StateFlow<Float> = _level.asStateFlow()

    init {
        context.contentResolver.registerContentObserver(
            Settings.System.CONTENT_URI,
            true,
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = refresh()
            },
        )
    }

    private fun max(): Int = manager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15

    private fun read(): Float =
        (manager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0).toFloat() / max()

    override fun set(level: Float) {
        manager?.setStreamVolume(AudioManager.STREAM_MUSIC, (level * max()).roundToInt(), 0)
    }

    override fun refresh() {
        _level.value = read()
    }
}

private class BackdropPlayerFrost(private val backdrop: SnapshotBackdrop) : PlayerFrost {
    @Composable
    override fun Modifier.frostSource(): Modifier = snapshotBackdropSource(backdrop)

    override fun capture() = backdrop.capture()

    override fun release() = backdrop.release()

    override fun Modifier.frostPanel(shape: Shape, fill: Color): Modifier = menuBackdropFrost(backdrop, shape, fill)
}
