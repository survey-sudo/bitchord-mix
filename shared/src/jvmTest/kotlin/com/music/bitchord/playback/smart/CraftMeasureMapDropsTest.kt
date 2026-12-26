package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.analysis.CraftFeatureExtractor
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.HookLoop
import com.music.bitchord.djmix.core.contracts.PayoffKind
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The phone measures landings before its song map exists; a drop only the map hears must still count. */
class CraftMeasureMapDropsTest {
    private val rate = 22_050
    private val bars = 36
    private val dropBar = 16
    private val barMs = 2_000L
    private val pcm = FloatArray((bars * barMs * rate / 1000L).toInt())

    /** Steady mids throughout; the sub-bass returns on [dropBar] with no build in front of it. */
    private val grid = run {
        val size = CraftFeatureExtractor.frameSizeForRate(rate)
        val bands = CraftFeatureExtractor.BAND_EDGES_HZ.size
        val count = pcm.size / size
        val ms = FloatArray(count * bands); val ssq = FloatArray(count)
        for (f in 0 until count) {
            val after = f.toLong() * size * 1000L / rate >= dropBar * barMs
            for (b in 0 until bands) ms[f * bands + b] = if (b < 3) (if (after) .02f else .0005f) else .0008f
            var sum = 0f; for (b in 0 until bands) sum += ms[f * bands + b]
            ssq[f] = sum * size
        }
        val beats = (0 until bars * 4).map { it * 500L }
        NativeTrackDsp.Perception(beats, (0 until bars).map { it * barMs }, List(beats.size) { -20f },
            List(beats.size) { List(12) { .3f } }, List(beats.size) { List(12) { .3f } }, emptyList(), null,
            CraftFeatureExtractor.BandFrames(size, ms, ssq, FloatArray(count) { 1f }))
    }

    private fun map(drops: List<Double>) = SongMap(
        trackKey = "t", durationSec = bars * 2.0, bpm = 120.0, beatsPerBar = 4,
        downbeats = DoubleArray(bars) { it * 2.0 }, gridConfidence = .9f, tempoStable = true, phraseAnchor = 0,
        phraseLen = 8, sections = emptyList(), sungBars = BooleanArray(bars), firstVocalBar = null, lastVocalBar = null,
        pickupBeats = 0f, startKind = StartKind.entries.first(), endingKind = EndingKind.entries.first(),
        contentEndSec = bars * 2.0, labelConfidence = .5f, structMs = 0, drops = drops,
    )

    @Test
    fun aDropOnlyTheSongMapHearsBecomesALandingAndNothingElseChanges() {
        val live = assertNotNull(CraftMeasure.measure(pcm, rate, grid, 4, FloatArray(0), null, null))
        assertTrue(live.payoffs.none { it.bar == dropBar && it.kind == PayoffKind.DROP }, live.payoffs.toString())

        val scored = assertNotNull(CraftMeasure.withMapDrops(
            live, pcm.size, rate, grid, 4, FloatArray(0), null, null, map(listOf(dropBar * 2.0))))
        assertEquals(PayoffKind.DROP, scored.payoffs.single { it.bar == dropBar }.kind)
        assertEquals(live, scored.copy(payoff = live.payoff, payoffs = live.payoffs))
    }

    @Test
    fun aMapDropWithoutReturningBassIsNotALanding() {
        val live = assertNotNull(CraftMeasure.measure(pcm, rate, grid, 4, FloatArray(0), null, null))
        val scored = assertNotNull(CraftMeasure.withMapDrops(
            live, pcm.size, rate, grid, 4, FloatArray(0), null, null, map(listOf(24 * 2.0))))
        assertTrue(scored.payoffs.none { it.bar == 24 && it.kind == PayoffKind.DROP })
    }

    @Test
    fun withoutMapDropsTheMeasuredCraftIsKept() {
        val live = assertNotNull(CraftMeasure.measure(pcm, rate, grid, 4, FloatArray(0), null, null))
        assertSame(live, CraftMeasure.withMapDrops(live, pcm.size, rate, grid, 4, FloatArray(0), null, null, map(emptyList())))
        assertSame(live, CraftMeasure.withMapDrops(live, pcm.size, rate, grid, 4, FloatArray(0), null, null, null))
    }

    /** A song analysed before the detector learned a landing gets it from its stored row; its loops stay as they were. */
    @Test
    fun aStoredRowGetsTheLandingWithoutTouchingItsLoops() {
        val live = assertNotNull(CraftMeasure.measure(pcm, rate, grid, 4, FloatArray(0), null, null))
        val loops = listOf(HookLoop(20, 1, 40_000, 42_000, .9f, 1f, 1f, .2f))
        fun row(stamp: String, drops: List<DropEventV3>) = TrackAnalysisV3(
            trackId = "t", contentHash = "h", durationMs = pcm.size * 1000L / rate, analysisLevel = AnalysisLevel.FULL,
            bpm = 120.0, gridConfidence = .9f, beatsMs = grid.beatsMs, downbeatsMs = grid.downbeatsMs, perBeatChroma = grid.chroma,
            structure = SongStructureV3(drops = drops), craft = live.copy(loops = loops),
            craftBandFrames = assertNotNull(grid.craftFrames).toV3(), modelVersions = mapOf("craft" to stamp))
        val heard = listOf(DropEventV3(dropBar * barMs, dropBar))
        val refreshed = assertNotNull(CraftMeasure.refresh(row("vc173-craft3", heard)))
        val craft = assertNotNull(refreshed.craft)
        assertEquals(PayoffKind.DROP, craft.payoffs.single { it.bar == dropBar }.kind)
        assertEquals(loops, craft.loops)
        assertEquals(live, craft.copy(loops = live.loops, payoff = live.payoff, payoffs = live.payoffs))
        assertEquals(CraftMeasure.VERSION, refreshed.modelVersions["craft"])
        assertEquals(live.payoffs, CraftMeasure.refresh(row("vc173-craft3", emptyList()))?.craft?.payoffs)
        assertEquals(live.loops, CraftMeasure.refresh(row("vc168-craft1", heard))?.craft?.loops)
    }
}
