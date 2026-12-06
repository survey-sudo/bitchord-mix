package com.music.bitchord.playback.djmix

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.CrossfadeController
import com.music.bitchord.playback.TransitionFilters
import com.music.bitchord.playback.smart.DjEffect
import com.music.bitchord.playback.smart.FilterTransitionVariant
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TransitionStyle
import com.music.bitchord.playback.smart.choreo.DjLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import kotlin.math.abs
import kotlin.math.sqrt

/** Production curves, role mapping and completion; no JNI or listening-quality claim. */
@OptIn(ExperimentalCoroutinesApi::class)
class FadeIncomingLandingTest {
    @Test fun coordinatorProxyForwardsIncomingEchoAcrossHandoff() {
        val sink = RecordingFilters()
        var handedOff = false
        val host = Proxy.newProxyInstance(CoordinatorBindingsHost::class.java.classLoader,
            arrayOf(CoordinatorBindingsHost::class.java)) { _, method, _ ->
            when (method.name) {
                "getHandedOff" -> handedOff
                "getFilters" -> sink
                else -> error("Unexpected call ${method.name}")
            }
        } as CoordinatorBindingsHost
        val tracks = CoordinatorBindings(host).tracks
        tracks.incomingEcho(0.35f, 0.12f, 0.9f)
        assertEquals(Echo(0.35f, 0.12f, 0.9f), sink.outEcho)
        assertNull(sink.inEcho)
        handedOff = true
        tracks.incomingEcho(0.45f, 0.08f, 1f)
        assertEquals(Echo(0.45f, 0.08f, 1f), sink.inEcho)
        assertEquals(Echo(0.35f, 0.12f, 0.9f), sink.outEcho)
    }

    @Test fun aimedProxyForwardsIncomingEchoArguments() {
        val sink = RecordingFilters()
        val curves = FadeRideCurves(sink, sink)
        val aimed = FadeRideCurves::class.java.getDeclaredField("aimedTracks")
            .apply { isAccessible = true }.get(curves) as TransitionFilters
        aimed.incomingEcho(0.375f, 0.15f, 1f)
        assertEquals(Echo(0.375f, 0.15f, 1f), sink.inEcho)
        assertNull(sink.outEcho)
        FadeRideCurves::class.java.getDeclaredField("aimIncoming").apply { isAccessible = true }.setBoolean(curves, false)
        aimed.incomingEcho(0.5f, 0.8f, 0f)
        assertEquals("outgoing-only pass must not touch B echo", Echo(0.375f, 0.15f, 1f), sink.inEcho)
    }

    @Test fun declineArrivalIsBoundedAndEndsNeutral() = verifyEnvelope(FilterTransitionVariant.DECLINE)
    @Test fun sweepArrivalIsBoundedAndEndsNeutral() = verifyEnvelope(FilterTransitionVariant.SWEEP)
    @Test fun echoRideArrivalIsBoundedAndEndsNeutral() = verifyEnvelope(FilterTransitionVariant.ECHO_RIDE)

    private fun verifyEnvelope(variant: FilterTransitionVariant) {
        val sink = RecordingFilters()
        val curves = FadeRideCurves(sink, sink)
        val spec = spec(variant)
        var peak = 0f
        var previousLp = 0f
        var previousWet = 0f
        for (i in 0..200) {
            val p = i / 200f
            curves.rideFilters(spec, p, p)
            if (i == 0) assertTrue("warm LP entry: ${sink.inLp}", sink.inLp in 1_400f..2_200f)
            assertTrue("LP must reveal monotonically", sink.inLp >= previousLp)
            assertTrue("bounded colour", sink.inWet in 0f..0.28f)
            assertTrue("smooth colour", abs(sink.inWet - previousWet) < 0.012f)
            if (p > 0.55f) assertTrue("release must not reopen send", sink.inWet <= previousWet)
            peak = maxOf(peak, sink.inWet)
            previousLp = sink.inLp
            previousWet = sink.inWet
            assertEquals("dry fader still reaches unity", 1f, curves.mixRise(spec, 1f), 1e-6f)
        }
        assertTrue("arrival room peak $peak", peak in 0.18f..0.28f)
        assertNeutral(sink)
        curves.rideFilters(spec, 1.2f, 1f)
        assertNeutral(sink)
    }

    @Test fun incomingReleaseIsNotOverwrittenByOutgoingSinkProgress() {
        val sink = RecordingFilters()
        FadeRideCurves(sink, sink).rideFilters(spec(FilterTransitionVariant.ECHO_RIDE), 1f, 0.45f)
        assertNeutral(sink)
    }

    @Test fun arrivalKeepsComplementaryFadersAndHeadroomContinuous() {
        val curves = FadeRideCurves(TransitionFilters.None, TransitionFilters.None)
        for (variant in listOf(FilterTransitionVariant.DECLINE, FilterTransitionVariant.SWEEP, FilterTransitionVariant.ECHO_RIDE)) {
            val spec = RideSpec(style = TransitionStyle.DJ_FILTER, filterVariant = variant, filterSweep = 1.0)
            for (i in 0..200) {
                val incoming = curves.mixRise(spec, i / 200f)
                val outgoing = curves.mixFall(spec, i / 200f)
                val trim = FadeRideCurves.headroomFor(incoming, outgoing)
                assertEquals("$variant dry power at $i", 1f,
                    trim * sqrt(incoming * incoming + outgoing * outgoing), 1e-6f)
            }
        }
    }

    @Test fun nonArrivalStylesKeepTheirOriginalCleanIncomingPath() {
        val specs = listOf(TransitionStyle.NATURAL, TransitionStyle.GAPLESS, TransitionStyle.DJ_BLEND, TransitionStyle.EQUAL_POWER)
            .map { RideSpec(style = it, filterSweep = 1.0) } +
            RideSpec(style = TransitionStyle.DJ_FILTER, filterVariant = FilterTransitionVariant.BASS_HANDOFF, filterSweep = 1.0)
        for (spec in specs) {
            val sink = RecordingFilters()
            FadeRideCurves(sink, sink).rideFilters(spec, 0.5f, 0.5f)
            assertEquals(20_000f, sink.inLp, 0f)
            assertEquals(0f, sink.inWet, 0f)
        }
    }

    @Test fun aEofCannotClipDeclineLanding() = verifyEarlyEof(FilterTransitionVariant.DECLINE, 0L)
    @Test fun aEofCannotClipSweepLanding() = verifyEarlyEof(FilterTransitionVariant.SWEEP, 0L)
    @Test fun aEofCannotClipEchoRideLanding() = verifyEarlyEof(FilterTransitionVariant.ECHO_RIDE, 0L)
    @Test fun landingCompletionUsesIncomingMediaLead() = verifyEarlyEof(FilterTransitionVariant.SWEEP, 800L)

    @Test fun pausedLandingStaysParkedAfterAEnds() = withRig { r ->
        r.arm(spec(FilterTransitionVariant.SWEEP))
        r.out.position = r.out.duration
        r.out.state = Player.STATE_ENDED
        r.inn.position = 1_000L
        r.drive()
        val wet = r.filters.inWet
        // Intentional user pause parks the blend; the watchdog must not trip.
        r.inn.playWhenReady = false
        r.now += 10_000L
        r.drive()
        assertEquals("FADING", r.phase)
        assertEquals(wet, r.filters.inWet, 0f)
        assertEquals(0, r.filters.releases)
    }

    @Test fun bufferingLandingStillHasABoundedBailAfterAEnds() = withRig { r ->
        r.arm(spec(FilterTransitionVariant.SWEEP))
        r.out.position = r.out.duration
        r.out.state = Player.STATE_ENDED
        r.inn.position = 1_000L
        r.inn.state = Player.STATE_BUFFERING
        r.drive()
        assertEquals("FADING", r.phase)
        r.now += FADING_STALL_BAIL_MS
        r.drive()
        assertEquals("BAILING", r.phase)
    }

    // P1 #1: terminal B after handoff bails immediately, not after a 30 s hang.
    @Test fun incomingEndedAfterHandoffBailsImmediately() = withRig { r ->
        r.arm(spec(FilterTransitionVariant.SWEEP))
        r.out.position = r.out.duration
        r.out.state = Player.STATE_ENDED
        r.inn.position = 1_000L
        r.drive() // handoff happens here
        assertEquals("FADING", r.phase)
        r.inn.state = Player.STATE_ENDED
        r.drive()
        assertEquals("BAILING", r.phase)
    }

    @Test fun incomingIdleAfterHandoffBailsImmediately() = withRig { r ->
        r.arm(spec(FilterTransitionVariant.SWEEP))
        r.out.position = r.out.duration
        r.out.state = Player.STATE_ENDED
        r.inn.position = 1_000L
        r.drive() // handoff happens here
        assertEquals("FADING", r.phase)
        r.inn.state = Player.STATE_IDLE
        r.drive()
        assertEquals("BAILING", r.phase)
    }

    // P1 #1: stalled non-advancing READY with play requested bails after the bound.
    @Test fun stalledReadyAfterHandoffBailsAfterStallBound() = withRig { r ->
        r.arm(spec(FilterTransitionVariant.SWEEP))
        r.out.position = r.out.duration
        r.out.state = Player.STATE_ENDED
        r.inn.position = 1_000L
        r.inn.state = Player.STATE_READY
        r.inn.playWhenReady = true
        r.drive() // handoff + first stall observation
        assertEquals("FADING", r.phase)
        r.now += FADING_STALL_BAIL_MS
        r.drive()
        assertEquals("BAILING", r.phase)
    }

    // P1 #1: real advancement resets the stall clock; a stall that recovers completes.
    @Test fun advancingPositionResetsStallClock() = withRig { r ->
        r.arm(spec(FilterTransitionVariant.SWEEP))
        r.out.position = r.out.duration
        r.out.state = Player.STATE_ENDED
        r.inn.position = 1_000L
        r.inn.state = Player.STATE_READY
        r.inn.playWhenReady = true
        r.drive()
        r.now += 2_000L
        r.inn.position = 2_000L // advancement
        r.drive()
        assertEquals("FADING", r.phase)
        r.now += 2_000L
        r.drive() // cumulative 4 s but only 2 s frozen: no bail
        assertEquals("FADING", r.phase)
    }

    // P1 #7: arrival completion must not arm a silent echo on the survivor.
    @Test fun arrivalCompletionDoesNotArmSilentEcho() {
        val sink = RecordingFilters()
        FadeRideCurves(sink, sink).rideFilters(spec(FilterTransitionVariant.SWEEP), 1f, 1f)
        assertNull("no silent echo arm at completion", sink.inEcho)
    }

    @Test fun switchingOffDuringLandingReleasesRatherThanClampingItsRoom() = withRig { r ->
        r.arm(spec(FilterTransitionVariant.SWEEP))
        r.out.position = r.out.duration
        r.out.state = Player.STATE_ENDED
        r.inn.position = 1_000L
        r.drive()
        AppSettings.smartFadeEnabled.value = false
        r.drive()
        assertEquals("IDLE", r.phase)
        assertTrue("abnormal release must start at the current room level", r.filters.wetAtRelease > 0f)
        assertEquals(2, r.filters.releases)
        val writes = r.filters.colourWrites
        r.drive()
        assertEquals("stale ticks must not restore sends", writes, r.filters.colourWrites)
    }

    private fun verifyEarlyEof(variant: FilterTransitionVariant, incomingLead: Long) = withRig { r ->
        r.filters.inLead = incomingLead
        r.arm(spec(variant))
        r.out.position = r.out.duration
        r.out.state = Player.STATE_ENDED
        r.inn.position = 1_000L
        r.drive()
        assertEquals("A EOF must leave B's landing in flight", "FADING", r.phase)
        assertTrue("B room remains active", r.filters.inWet > 0f)
        assertEquals(0, r.filters.releases)
        assertEquals(1f, r.inn.volume, 0f)
        val finishAt = 4_000L - incomingLead
        r.inn.position = finishAt - 1L
        r.drive()
        assertEquals("must not clamp the final release ahead", "FADING", r.phase)
        r.inn.position = finishAt
        r.drive()
        assertEquals("IDLE", r.phase)
        assertNeutral(r.filters)
        assertEquals(2, r.filters.releases)
        assertEquals(1f, r.inn.volume, 0f)
        assertEquals(1f, r.headroom, 0f)
        assertFalse("finish must release, never park tails", r.filters.parked)
    }

    @Test fun emergencyEchoSweepUsesArrivalAtEveryLevel() {
        for (level in DjLevel.entries) withRig { r ->
            AppSettings.automixDjLevel.value = level
            // The Club guard routes this last-chance emergency through echo sweep.
            val handler = r.helper("bailFallbackHandler") as BailFallbackHandler
            assertTrue(handler.emergencyClassicFadeWithFx(r.out.player, r.out.items[0], r.out.items[1], r.out.duration, "test-emergency"))
            assertEquals("FADING", r.phase)
            r.inn.position = 600L
            r.out.position = r.out.duration
            r.out.state = Player.STATE_ENDED
            r.drive()
            // A short EOF budget may advance the faders; the room follows B.
            assertEquals("FADING", r.phase)
            assertTrue("$level emergency needs B room", r.filters.inWet > 0f)
            r.inn.position = 12_000L
            r.drive()
            assertEquals("IDLE", r.phase)
            assertNeutral(r.filters)
            assertEquals("test-emergency", r.lastFallbackReason)
        }
    }

    @Test fun transientFocusSuppressionResetsStallWatchdogAndMirrorsOntoIncoming() = withRig { r ->
        r.arm(spec(FilterTransitionVariant.ECHO_RIDE))
        // Progress >= 1.0 with an unfinished landing on B (incomingAt < 1.0) starts stall watch.
        r.now += 4_100L
        r.inn.position = 500L
        r.drive()
        assertEquals("FADING", r.phase)

        val tick = r.helper("tickEngine") as TickEngine
        // Suppress Deck A (out) via transient focus loss; TickEngine mirrors false onto B without pausing A,
        // and FadeExecutionDriver resets the stall timer even beyond 2.5 s.
        r.out.suppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        tick.tick()
        assertTrue(r.out.playWhenReady)
        assertFalse(r.inn.playWhenReady)
        r.now += 3_000L
        tick.tick()
        assertEquals("FADING", r.phase)

        // Even after handoff if incoming itself is transiently suppressed, stall timer stays reset.
        r.out.suppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        r.inn.suppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        r.inn.playWhenReady = true
        r.now += 3_000L
        r.drive()
        assertEquals("FADING", r.phase)

        // Focus returns cleanly: TickEngine mirrors true back onto B.
        r.inn.suppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        tick.tick()
        assertTrue(r.inn.playWhenReady)
    }

    private fun assertNeutral(sink: RecordingFilters) {
        assertTrue("LP fully open: ${sink.inLp}", sink.inLp >= 19_500f)
        assertTrue("HP neutral: ${sink.inHp}", sink.inHp <= 25f)
        assertEquals(0f, sink.inWet, 0f)
        assertEquals(DjEffect.NONE, sink.inEffect)
        // P1 #7: completion is neutral via no echo arm (null), or via an explicit
        // neutral arm; either way no silent ring is armed.
        sink.inEcho?.let {
            assertEquals(0f, it.send, 0f)
            assertEquals(1f, it.dry, 0f)
        }
    }

    private fun spec(variant: FilterTransitionVariant) = RideSpec(
        style = TransitionStyle.DJ_FILTER, filterVariant = variant, filterSweep = 1.0,
        advanced = true, beats = 8.0, beatSecondsF = 0.5f,
    )

    private data class Echo(val delay: Float, val send: Float, val dry: Float)
    private class RecordingFilters : TransitionFilters {
        var inLp = 20_000f
        var inHp = 20f
        var inWet = 0f
        var inEffect = DjEffect.NONE
        var inEcho: Echo? = null
        var outEcho: Echo? = null
        var inLead = 0L
        var releases = 0
        var parked = false
        var wetAtRelease = 0f
        var colourWrites = 0
        override fun incoming(lowPassHz: Float, highPassHz: Float) { inLp = lowPassHz; inHp = highPassHz }
        override fun outgoing(lowPassHz: Float, highPassHz: Float) = Unit
        override fun incomingLeadMs() = inLead
        override fun incomingColour(effect: DjEffect, amount: Float, beatSeconds: Float, scoop: Float) {
            check(releases == 0 || amount == 0f) { "Colour re-enabled after release" }
            colourWrites++
            inEffect = effect; inWet = amount
        }
        override fun incomingEcho(delaySeconds: Float, send: Float, dry: Float) { inEcho = Echo(delaySeconds, send, dry) }
        override fun outgoingEcho(delaySeconds: Float, send: Float, dry: Float) { outEcho = Echo(delaySeconds, send, dry) }
        override fun releaseColour() { wetAtRelease = inWet; releases++ }
        override fun releaseEchoes() { releases++ }
        override fun parkEchoes() { parked = true }
    }

    private class Rig : AutoCloseable {
        val out = Deck(0, 109_000L).apply { position = 108_000L }
        val inn = Deck(1, 180_000L)
        val filters = RecordingFilters()
        private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        private var swapped = false
        var now = 10_000L
        var headroom = 1f
        var lastFallbackReason: String? = null
        private val physical = object : TransitionFilters {
            override fun incoming(lowPassHz: Float, highPassHz: Float) { if (swapped) filters.incoming(lowPassHz, highPassHz) }
            override fun outgoing(lowPassHz: Float, highPassHz: Float) { if (!swapped) filters.incoming(lowPassHz, highPassHz) }
            override fun incomingLeadMs() = if (swapped) filters.inLead else 0L
            override fun outgoingLeadMs() = if (swapped) 0L else filters.inLead
            override fun incomingColour(effect: DjEffect, amount: Float, beatSeconds: Float, scoop: Float) {
                if (swapped) filters.incomingColour(effect, amount, beatSeconds, scoop)
            }
            override fun outgoingColour(effect: DjEffect, amount: Float, beatSeconds: Float, scoop: Float) {
                if (!swapped) filters.incomingColour(effect, amount, beatSeconds, scoop)
            }
            override fun incomingEcho(delaySeconds: Float, send: Float, dry: Float) {
                if (swapped) filters.incomingEcho(delaySeconds, send, dry)
            }
            override fun outgoingEcho(delaySeconds: Float, send: Float, dry: Float) {
                if (!swapped) filters.incomingEcho(delaySeconds, send, dry)
            }
            override fun releaseColour() = filters.releaseColour()
            override fun releaseEchoes() = filters.releaseEchoes()
            override fun parkEchoes() = filters.parkEchoes()
        }
        val controller = CrossfadeController(scope, { if (swapped) inn.player else out.player },
            { if (swapped) out.player else inn.player }, { _, _ -> swapped = true },
            analysisFor = { TrackAnalysis(status = TrackAnalysis.STATUS_READY, quality = TrackAnalysis.QUALITY_FULL,
                trackId = it.mediaId, bpm = 120.0, beatInterval = 0.5, beatConfidence = 0.9, duration = 180.0,
                vocalProbability = 0.0, key = "C major", keyConfidence = 0.9) },
            filters = physical, onBlendHeadroom = { headroom = it }, nowMs = { now })
        val phase get() = get("phase").toString()
        fun get(name: String): Any? = CrossfadeController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(controller)
        fun helper(name: String): Any? = (get("${name}\$delegate") as Lazy<*>).value
        fun arm(spec: RideSpec) {
            val driver = helper("fadeExecutionDriver") as FadeExecutionDriver
            assertTrue(driver.begin(4_000L, 112_000L, true, renderStyle = spec))
            driver.driveArming()
            assertEquals("FADING", phase)
        }
        fun drive() {
            lastFallbackReason = get("lastFireFallbackReason") as String
            (helper("fadeExecutionDriver") as FadeExecutionDriver).driveFade()
        }
        override fun close() { scope.cancel() }
    }

    private class Deck(var index: Int, val duration: Long) {
        val items = mutableListOf(MediaItem.Builder().setMediaId("landing-A").build(), MediaItem.Builder().setMediaId("landing-B").build())
        var state = Player.STATE_READY
        var position = 0L
        var volume = 1f
        var playWhenReady = true
        var suppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        var parameters = PlaybackParameters.DEFAULT
        val player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "getCurrentMediaItem" -> items.getOrNull(index)
                "getCurrentMediaItemIndex", "getCurrentPeriodIndex" -> index
                "getNextMediaItemIndex" -> (index + 1).takeIf { it in items.indices } ?: C.INDEX_UNSET
                "hasNextMediaItem" -> index + 1 in items.indices
                "getMediaItemCount" -> items.size
                "getMediaItemAt" -> items[args!![0] as Int]
                "getCurrentTimeline" -> Timeline.EMPTY
                "getCurrentPosition", "getContentPosition" -> position
                "getDuration" -> duration
                "getPlaybackState" -> state
                "getPlayWhenReady" -> playWhenReady
                // Exact media reports keep these tests independent of CPU timing.
                "isPlaying" -> false
                "setPlayWhenReady" -> { playWhenReady = args!![0] as Boolean; null }
                "getPlaybackSuppressionReason" -> suppressionReason
                "getVolume" -> volume
                "setVolume" -> { volume = args!![0] as Float; null }
                "getPlaybackParameters" -> parameters
                "setPlaybackSpeed" -> { parameters = PlaybackParameters(args!![0] as Float); null }
                "setMediaItems" -> {
                    @Suppress("UNCHECKED_CAST") val queue = args!![0] as List<MediaItem>
                    items.clear(); items.addAll(queue); index = args[1] as Int; position = args[2] as Long; null
                }
                "prepare" -> { state = Player.STATE_READY; null }
                "stop" -> { state = Player.STATE_IDLE; null }
                "clearMediaItems" -> { items.clear(); index = C.INDEX_UNSET; null }
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    java.lang.Double.TYPE -> 0.0
                    else -> null
                }
            }
        } as ExoPlayer
    }

    private fun withRig(test: (Rig) -> Unit) {
        val restore = listOf(preserve(AppSettings.smartFadeEnabled), preserve(AppSettings.playbackSpeed),
            preserve(AppSettings.crossfadeSeconds), preserve(AppSettings.automixDjLevel),
            preserve(AppSettings.smartTransitionWindow), preserve(AppSettings.smartMixInProgress),
            preserve(AppSettings.smartMixBlend), preserve(AppSettings.smartMixView), preserve(AppSettings.smartMixProgress),
            preserve(AppSettings.smartMixPreview),
            preserve(AppSettings.automixStatus), preserve(AppSettings.automixDetail))
        Dispatchers.setMain(StandardTestDispatcher())
        try {
            AppSettings.smartFadeEnabled.value = true
            AppSettings.playbackSpeed.value = 1f
            AppSettings.crossfadeSeconds.value = 4
            Rig().use(test)
        } finally {
            restore.forEach { it() }
            Dispatchers.resetMain()
        }
    }

    private fun <T> preserve(flow: MutableStateFlow<T>): () -> Unit {
        val saved = flow.value
        return { flow.value = saved }
    }
}
