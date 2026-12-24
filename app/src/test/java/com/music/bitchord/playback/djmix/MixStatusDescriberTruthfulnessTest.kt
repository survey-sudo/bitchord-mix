package com.music.bitchord.playback.djmix

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.TrackAnalysisState
import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.FailureKind
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.machine.MixMachine
import com.music.bitchord.djmix.core.machine.MixMachineConfig
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.PairKey
import com.music.bitchord.djmix.core.machine.RendererTier
import com.music.bitchord.playback.MixDebug
import com.music.bitchord.playback.TransitionFilters
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.AutomixStatus
import com.music.bitchord.playback.smart.CommittedExecutionFacts
import com.music.bitchord.playback.smart.CommittedPhase
import com.music.bitchord.playback.smart.MixInspectorPhase
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TransitionPlan
import com.music.bitchord.playback.smart.TransitionStyle
import com.music.bitchord.playback.smart.automixStatusLine
import com.music.bitchord.playback.smart.describeCommitted
import com.music.bitchord.ui.player.mixNowPermitted
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class MixStatusDescriberTruthfulnessTest {
    @Test
    fun tier0BannerStaysOnTheDryMove() {
        val described = describeCommitted(
            CommittedExecutionFacts(
                phase = CommittedPhase.READY,
                usingNoStemVariant = true,
                rendererTier = RendererTier.SAFE_TIER0,
                heroUpgradeOpen = true,
                stemCount = 0,
                overlapMs = 8_000L,
                overlapBars = 4,
                recipeId = "C3",
                recipeName = "Acapella Ride",
                secondsLeft = 14,
                rawDiagnostics = "renderer_prepare_deadline_ms=45000 | remaining_lead_ms=2703",
            ),
        )
        MixDebug.reset()
        val status = truthfulAutomixStatus(
            headline = described.headline,
            detail = described.tempoKeyStrategy,
            style = "mix",
            progress = 0.4f,
            rung = described.honestMoveName,
            reason = "renderer_prepare_deadline_ms=45000 | remaining_lead_ms=2703 u0 g0 10",
            overlapBars = 4,
            actualDeckOverlapMs = 8_000L,
            technicalDetail = described.technicalDiagnostics,
            honestMove = described.honestMoveName,
            engineTierLabel = described.engineTierLabel,
        )
        assertFalse(status.headline.contains("Acapella Ride"))
        assertFalse(status.headline.contains("Stem Shuffle"))
        assertFalse(status.headline.contains("Vocal Release"))
        assertFalse(status.headline.contains("renderer_prepare_deadline_ms"))
        assertFalse(status.headline.contains("u0 g0"))
        assertFalse(status.headline.contains("fallback"))
        assertTrue(status.headline.contains("Phrase Ride"))
        assertEquals("LR4 EQ", status.engineTierLabel)
        assertTrue(status.technicalDetail.contains("renderer_prepare_deadline_ms=45000"))
        assertTrue(status.technicalDetail.contains("u0 g0 10"))
        val why = automixStatusLine(status)
        assertFalse(why.contains("no overlap"))
        assertFalse(why.contains("renderer_prepare_deadline_ms"))
    }

    @Test
    fun noOverlapIsAbsentWhileDecksStillShareTime() {
        val why = automixStatusLine(
            AutomixStatus(
                headline = "Mixing",
                detail = "",
                style = "mix",
                progress = 0.5f,
                rung = "Classic fallback",
                reason = "renderer still late",
                overlapBars = 0,
                actualDeckOverlapMs = 4_200L,
            ),
        )
        assertFalse(why.contains("no overlap"))
        assertFalse(why.contains("Classic fallback — no overlap"))
        val clean = automixStatusLine(
            AutomixStatus(
                headline = "Handover",
                detail = "",
                style = "mix",
                progress = 1f,
                rung = "Clean Handover",
                actualDeckOverlapMs = 180L,
                cleanHandover = true,
            ),
        )
        assertTrue(clean.contains("Clean Handover"))
    }

    @Test
    fun countdownAndMixNowKeepTheTier0Session() {
        val countdown = describeCommitted(
            CommittedExecutionFacts(phase = CommittedPhase.READY, overlapMs = 16_000L, overlapBars = 8, secondsLeft = 14, audibleOverlapSec = 16.0, audibleOverlapBars = 8.0),
        )
        assertEquals("Mix in 0:14 · 8 bars", countdown.headline)
        assertTrue(mixNowPermitted(canMixNow = true, phase = MixInspectorPhase.PREPARED, nativeSessionReady = true))
        assertTrue(mixNowPermitted(canMixNow = false, phase = MixInspectorPhase.STEMMING, nativeSessionReady = true))
        assertFalse(mixNowPermitted(canMixNow = true, phase = MixInspectorPhase.ARMED, nativeSessionReady = true))
        val stamps = describeCommitted(
            CommittedExecutionFacts(
                phase = CommittedPhase.READY,
                gates = mapOf(AcousticGate.G5_KICK_LOCK to false, AcousticGate.G1_PHRASE to true),
                unavailableGates = setOf(AcousticGate.G3_SUB_BASS),
            ),
        )
        assertTrue(stamps.passedStamps.isEmpty())
        assertFalse(stamps.passedStamps.contains("Beat Locked"))
        assertFalse(stamps.passedStamps.contains("Phrase Safe"))
        assertTrue(stamps.unavailableLabels.contains("Single bass"))
    }

    @Test
    fun classicFallbackKeepsActiveMixingHeadlineWhenSmartWindowIsCleared() {
        val outItem = MediaItem.Builder().setMediaId("out-1").build()
        val inItem = MediaItem.Builder().setMediaId("in-2").build()
        val status = runDescriber(
            positionMs = 152_000L,
            outItem = outItem,
            inItem = inItem,
            fading = true,
            classicFallbackReason = "Classic blend active",
            lastSmartPlan = TransitionPlan(
                fadeSeconds = 8.0,
                beatSeconds = 0.5,
                transitionStyle = TransitionStyle.DJ_BLEND,
            ),
            lastSmartPlanStartMs = 150_000L,
            smartWindowCleared = true,
            mixState = MixState.Failed(
                FailureKind.RENDERER_PREPARE_ERROR,
                RefusalReason.RENDERER_UNAVAILABLE,
                "Renderer unavailable",
                PairKey("out-1", "in-2"),
                generation = 1L,
            ),
        )
        assertTrue("Expected Mixing headline, got ${status.headline}", status.headline.startsWith("Mixing"))
        assertFalse("Must not fall through to waiting 'Next' copy: ${status.headline}", status.headline.startsWith("Next "))
        assertEquals("mixing", status.state)
    }

    @Test
    fun describeAutomixShowsFrozenEnergyInsteadOfObsoleteLevelDegradation() {
        val outItem = MediaItem.Builder().setMediaId("out-1").build()
        val inItem = MediaItem.Builder().setMediaId("in-2").build()
        val degradedPlan = TransitionPlanV1(
            planId = "deg-1",
            generation = 2L,
            outTrackId = "out-1",
            inTrackId = "in-2",
            djLevel = DjLevel.CLUB,
            mixEnergy = 72,
            geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = 160_000L,
            frozenEntryMs = 4_000L,
            swapDownbeatMs = 168_000L,
            overlapDurationMs = 16_000L,
            barDurationMs = 2_000L,
            recipeId = "C1",
            recipeName = "Phrase Blend",
            placementReasons = listOf("chorus_end", "Degraded from Festival to Club"),
        )
        val status = runDescriber(
            positionMs = 148_000L,
            outItem = outItem,
            inItem = inItem,
            fading = false,
            mixState = MixState.Ready(
                pair = PairKey("out-1", "in-2"),
                generation = 2L,
                djLevel = DjLevel.CLUB,
                plan = degradedPlan,
                usingNoStemVariant = true,
                lastPositionMs = 148_000L,
                isPlaying = true,
            ),
        )
        assertFalse(status.detail.contains("Degraded", ignoreCase = true))
        assertTrue("Expected frozen energy in '${status.detail}'", status.detail.contains("Energetic · 72"))
    }

    private fun runDescriber(
        positionMs: Long,
        outItem: MediaItem,
        inItem: MediaItem?,
        fading: Boolean,
        mixState: MixState,
        classicFallbackReason: String = "",
        lastSmartPlan: TransitionPlan? = null,
        lastSmartPlanStartMs: Long = 0L,
        smartWindowCleared: Boolean = false,
    ): AutomixStatus {
        val prevWindow = AppSettings.smartTransitionWindow.value
        MixDebug.reset()
        try {
            if (smartWindowCleared) AppSettings.smartTransitionWindow.value = null
            val player = Proxy.newProxyInstance(
                ExoPlayer::class.java.classLoader,
                arrayOf(ExoPlayer::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getCurrentPosition" -> positionMs
                    "getNextMediaItemIndex" -> if (inItem != null) 1 else C.INDEX_UNSET
                    "getMediaItemAt" -> if ((args?.firstOrNull() as? Int) == 1) inItem else outItem
                    "getCurrentMediaItem" -> outItem
                    else -> defaultValue(method.returnType)
                }
            } as ExoPlayer
            val adapter = Proxy.newProxyInstance(
                MixDeckAdapter::class.java.classLoader,
                arrayOf(MixDeckAdapter::class.java),
            ) { _, method, _ -> defaultValue(method.returnType) } as MixDeckAdapter
            val executor = MixExecutor(adapter)
            executor.javaClass.getDeclaredField("state").apply { isAccessible = true }.set(executor, mixState)
            @Suppress("UNCHECKED_CAST")
            val uiFlow = executor.javaClass.getDeclaredField("_uiState")
                .apply { isAccessible = true }
                .get(executor) as MutableStateFlow<com.music.bitchord.djmix.core.contracts.MixUiState>
            uiFlow.value = MixMachine.uiStateFor(mixState, MixMachineConfig.DEFAULT)
            val filters = Proxy.newProxyInstance(
                TransitionFilters::class.java.classLoader,
                arrayOf(TransitionFilters::class.java),
            ) { _, method, _ -> defaultValue(method.returnType) } as TransitionFilters
            val host = object : MixStatusHost {
                override fun active(): ExoPlayer = player
                override val outgoing: ExoPlayer? = player
                override val incoming: ExoPlayer? = null
                override val tailTarget: ExoPlayer? = null
                override val handedOff: Boolean = false
                override fun isFading(): Boolean = fading
                override val blendArmLeadMs: Long = 30_000L
                override val mixExecutor: MixExecutor = executor
                override val loopSession: LoopMixSession? = null
                override val classicFallbackReason: String = classicFallbackReason
                override val lastSmartPlan: TransitionPlan? = lastSmartPlan
                override val lastSmartPlanStartMs: Long = lastSmartPlanStartMs
                override fun isNativeRendererAvailable(player: ExoPlayer): Boolean = false
                override fun analysisFor(item: MediaItem): TrackAnalysis =
                    TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = item.mediaId, bpm = 120.0)
                override fun stateOf(item: MediaItem, analysis: TrackAnalysis): TrackAnalysisState =
                    TrackAnalysisState.ANALYSED
                override val filters: TransitionFilters = filters
                override val tracks: TransitionFilters = filters
            }
            return MixStatusDescriber(host).describeAutomix(player, outItem)
        } finally {
            AppSettings.smartTransitionWindow.value = prevWindow
        }
    }

    private fun defaultValue(type: Class<*>): Any? = when (type) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Float::class.javaPrimitiveType -> 0f
        Double::class.javaPrimitiveType -> 0.0
        else -> null
    }
}
