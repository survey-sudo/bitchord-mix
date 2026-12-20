package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.playback.djmix.store.DjmixDatabase
import com.music.bitchord.playback.djmix.store.DjmixAnalysisStore
import com.music.bitchord.playback.djmix.store.AnalysisLookupResult
import android.app.Application
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.djmix.PairPreparer
import com.music.bitchord.playback.djmix.store.TrackAnalysisV3Mapper
import com.music.bitchord.playback.smart.structure.AutomixV2Structure
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.math.abs

/**
 * Tests bounded Android workload enforcement for long tracks (> [MAX_FEATURE_DECODE_SECONDS]).
 *
 * Uses Robolectric + plain fakes (no MockK/ByteBuddy).
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class Vc167BoundedWorkloadTest {

    private data class WindowCall(
        val from: Double,
        val to: Double,
        val deriveFeatures: Boolean,
        val includeVocals: Boolean,
    )

    @Test
    fun workloadBudgetSelectsCorrectTierAcrossBoundaries() {
        assertEquals(480.0, MAX_WHOLE_MODEL_SECONDS, 0.0)
        assertEquals(600.0, MAX_FEATURE_DECODE_SECONDS, 0.0)

        assertEquals(WorkloadBudget.WHOLE_MODEL, selectWorkloadBudget(0.1))
        assertEquals(WorkloadBudget.WHOLE_MODEL, selectWorkloadBudget(240.0))
        assertEquals(WorkloadBudget.WHOLE_MODEL, selectWorkloadBudget(480.0))

        assertEquals(WorkloadBudget.WINDOWED_MODEL_WHOLE_FEATURES, selectWorkloadBudget(480.1))
        assertEquals(WorkloadBudget.WINDOWED_MODEL_WHOLE_FEATURES, selectWorkloadBudget(600.0))

        assertEquals(WorkloadBudget.BOUNDED_HEAD_TAIL, selectWorkloadBudget(600.1))
        assertEquals(WorkloadBudget.BOUNDED_HEAD_TAIL, selectWorkloadBudget(1800.0))
        assertEquals(WorkloadBudget.BOUNDED_HEAD_TAIL, selectWorkloadBudget(3600.0))
        assertEquals(WorkloadBudget.BOUNDED_HEAD_TAIL, selectWorkloadBudget(Double.POSITIVE_INFINITY))
        assertEquals(WorkloadBudget.BOUNDED_HEAD_TAIL, selectWorkloadBudget(Double.NaN))
    }

    @Test
    fun boundedHeadTailWindowCoverageStaysStrictlyBoundedForLongTracks() {
        val span = BeatTracker.WINDOW_SECONDS
        val totals = listOf(1800.0, 3600.0, 10_800.0).map { duration ->
            val headEnd = minOf(duration, 2 * span - AudioMath.WINDOW_OVERLAP_SECONDS)
            val tailStart = maxOf(0.0, duration - (3 * span - 2 * AudioMath.WINDOW_OVERLAP_SECONDS))
            val windows = AudioMath.modelWindows(headEnd, tailStart, duration, span)
            val totalSeconds = windows.sumOf { (from, to) -> to - from }

            assertEquals("Expected 2 head + 3 tail windows for ${duration}s", 5, windows.size)
            assertTrue("tailStart ($tailStart) must exceed headEnd ($headEnd)", tailStart > headEnd)
            assertTrue(
                "Window coverage (${totalSeconds}s) for ${duration}s must be <= 180s",
                totalSeconds <= 180.0,
            )
            assertEquals(0.0, windows.first().first, 1e-6)
            assertEquals(duration, windows.last().second, 1e-6)
            totalSeconds
        }

        // Coverage must remain constant regardless of track length.
        assertTrue(abs(totals[0] - totals[1]) < 1e-6)
        assertTrue(abs(totals[1] - totals[2]) < 1e-6)
    }

    @Test
    fun stripStructureVersionsRemovesOnlyStructureDeclarations() {
        assertNull(stripStructureVersions(null))
        assertNull(
            stripStructureVersions(
                mapOf(
                    "structure_v2" to AutomixV2Structure.VERSION.toString(),
                    "structure_neural" to AutomixV2Structure.NEURAL_VERSION,
                    "craft" to CraftMeasure.VERSION,
                ),
            ),
        )
        val trimmed = stripStructureVersions(
            mapOf(
                "nirovi" to AutomixModels.NIROVI.sha256,
                "syvenu" to AutomixModels.SYVENU.sha256,
                "structure_v2" to AutomixV2Structure.VERSION.toString(),
                "structure_neural" to buildStructureNeuralVersion(AutomixModels.SECTIONS.sha256.take(8), null),
                "craft" to CraftMeasure.VERSION,
            ),
        )
        assertEquals(
            mapOf(
                "nirovi" to AutomixModels.NIROVI.sha256,
                "syvenu" to AutomixModels.SYVENU.sha256,
            ),
            trimmed,
        )
    }

    @Test
    fun boundedLongTrackAvoidsWholeDecodeDenseVocalsAndFalseStructureProvenance() {
        val duration = 1800.0
        val trackId = "long-30m"
        val uri = Uri.parse("file:///music/set30m.flac")
        val openCalls = AtomicInteger(0)
        val gridReadyCalls = AtomicInteger(0)
        val triedRenditions = ConcurrentHashMap.newKeySet<String>()
        val calls = mutableListOf<WindowCall>()
        val fullDeclared = mapOf(
            "nirovi" to AutomixModels.NIROVI.sha256,
            "syvenu" to AutomixModels.SYVENU.sha256,
            "structure_v2" to AutomixV2Structure.VERSION.toString(),
            "structure_neural" to buildStructureNeuralVersion(AutomixModels.SECTIONS.sha256.take(8), null),
            "craft" to CraftMeasure.VERSION,
        )
        val copy = AudioCopy(
            key = "local-long-30m",
            rendition = null,
            provenance = TrackAnalysisProvenance.producerCaptured(
                sourceFingerprintHash = "hash-long-30m",
                declaredModelVersions = fullDeclared,
                schemaVersion = 3,
            ),
            open = {
                openCalls.incrementAndGet()
                throw AssertionError("no header in this test")
            },
        )
        val pipeline = boundedPipeline(copy, triedRenditions) { from, to, deriveFeatures, includeVocals ->
            calls += WindowCall(from, to, deriveFeatures, includeVocals)
            fakeRegion(from, to, deriveFeatures, includeVocals)
        }

        val outcome = pipeline.analyze(
            trackId = trackId,
            uri = uri,
            durationSeconds = duration,
            onGridReady = { effective, grid, _, _, _ ->
                assertEquals(duration, effective, 0.0)
                assertNotNull(grid)
                gridReadyCalls.incrementAndGet()
            },
            shouldAbort = { false },
        )

        // The file is opened once, for the length in its header; nothing decodes it whole.
        assertEquals(1, openCalls.get())
        assertFalse(outcome.aborted)
        assertFalse(outcome.decodedShort)
        assertTrue(triedRenditions.contains("local-long-30m"))
        assertEquals(1, gridReadyCalls.get())

        assertEquals(5, calls.size)
        assertTrue(calls.all { it.includeVocals })
        assertEquals(listOf(true, false, false, false, true), calls.map { it.deriveFeatures })
        assertTrue(calls.sumOf { it.to - it.from } <= 180.0)

        val analysis = requireNotNull(outcome.analysis)
        assertEquals(TrackAnalysis.STATUS_READY, analysis.status)
        // TrackAnalysis.QUALITY_HEAD is the repo constant mapped to AnalysisLevel.HEAD_TAIL.
        assertEquals(TrackAnalysis.QUALITY_HEAD, analysis.quality)
        assertEquals(duration, analysis.duration, 0.0)
        assertTrue(analysis.isUsable)
        assertTrue(analysis.bpm.isFinite() && analysis.bpm in 119.0..121.0)
        assertTrue(analysis.beatConfidence.isFinite() && analysis.beatConfidence in 0.8..1.0)
        assertTrue("firstBeat should reflect head window, got ${analysis.firstBeat}", analysis.firstBeat < 2.0)

        // Loudness comes from the decoded windows, never the -14 LUFS the store assumes for an unmeasured song.
        assertEquals(-9f, analysis.loudSectionP90Lufs!!, 0.5f)

        // No 90,000-element dense full-duration vocalPresence50fps allocation in TrackAnalysis.
        assertTrue(analysis.vocalPresence50fps.isEmpty())
        assertEquals(5, analysis.vocalWindows.size)
        assertEquals(5, analysis.levelWindows.size)
        assertEquals(5, analysis.instrumentalWindows.size)
        assertTrue(analysis.wholeTrackBeats.isEmpty())
        assertNotNull(analysis.headBeats)
        assertNotNull(analysis.tailBeats)
        assertTrue(analysis.headBeats!!.beats.all { it <= 60.0 })
        assertTrue(analysis.tailBeats!!.beats.all { it >= 1700.0 })
        assertEquals(analysis.energyCurve.size, analysis.vocalActivityMask.size)

        // Edge-window features must be anchored onto the source clock.
        assertEquals("8A", analysis.keyHead)
        assertEquals("9A", analysis.keyTail)
        assertEquals(duration - 1.5, analysis.contentEndTime, 1e-6)
        assertTrue(analysis.outroStartTime > 1700.0)
        assertTrue(analysis.mixOutTime > 1700.0)
        assertTrue(analysis.mixOutCandidates.isNotEmpty() && analysis.mixOutCandidates.all { it.time > 1700.0 })
        assertTrue(analysis.mixInCandidates.isNotEmpty() && analysis.mixInCandidates.all { it.time < 60.0 })

        // Provenance must never claim full-track structure or craft analysis ran.
        val declared = requireNotNull(analysis.provenance?.declaredModelVersions)
        assertFalse(declared.containsKey("structure_neural"))
        assertFalse(declared.containsKey("structure_v2"))
        assertFalse(declared.containsKey("craft"))
        assertEquals(AutomixModels.NIROVI.sha256, declared["nirovi"])
        assertEquals(AutomixModels.SYVENU.sha256, declared["syvenu"])

        // TrackAnalysisV3Mapper must map cleanly to AnalysisLevel.HEAD_TAIL without invalid anchors.
        val v3 = TrackAnalysisV3Mapper.toV3(trackId, analysis, null)
        assertEquals(AnalysisLevel.HEAD_TAIL, v3.analysisLevel)
        assertEquals(1_800_000L, v3.durationMs)
        assertFalse(v3.beatsWholeTrack)
        assertTrue(v3.bpm.isFinite() && v3.bpm in 119.0..121.0)
        assertTrue(v3.gridConfidence.isFinite() && v3.gridConfidence in 0f..1f)
        assertTrue(v3.audibleEndMs in 1L..1_800_000L)
        assertTrue(v3.beatsMs.isNotEmpty() && v3.beatsMs.all { it in 0L..1_800_000L })
        assertTrue(v3.downbeatsMs.isNotEmpty() && v3.downbeatsMs.all { it in 0L..1_800_000L })
        assertTrue(v3.vocalCoverageMs.isNotEmpty() && v3.vocalCoverageMs.none { it.startMs < 1_700_000L && it.endMs > 61_000L })
        val v3Declared = TrackAnalysisProvenance.declaredModels(v3.modelVersions)
        assertFalse(v3Declared.containsKey("structure_neural"))
        assertFalse(v3Declared.containsKey("structure_v2"))
        assertFalse(v3Declared.containsKey("craft"))

        val roundTripped = TrackAnalysisV3Mapper.fromV3(v3)
        assertEquals(TrackAnalysis.QUALITY_HEAD, roundTripped.quality)
        assertTrue(roundTripped.provenance?.boundedHeadTail == true)
        assertTrue(roundTripped.wholeTrackBeats.isEmpty())
        assertTrue(roundTripped.bpm.isFinite() && roundTripped.bpm in 119.0..121.0)
    }

    private fun fakeRegion(
        from: Double,
        to: Double,
        deriveFeatures: Boolean,
        includeVocals: Boolean,
    ): AnalysisRegion {
        val length = to - from
        val beats = generateSequence(from + 0.5) { it + 0.5 }.takeWhile { it < to - 0.1 }.toList()
        val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }
        val grid = BeatTracker.Grid(
            beats = beats,
            downbeats = downbeats,
            bpm = 120.0,
            beatInterval = 0.5,
            firstBeat = beats.first(),
            beatConfidence = 0.92,
            beatsPerBar = 4,
        )
        val isHead = from == 0.0
        val features = if (deriveFeatures) {
            TrackFeatures.Features(
                duration = length,
                bpm = 120.0,
                beatInterval = 0.5,
                firstBeat = 0.5,
                beatConfidence = 0.9,
                key = if (isHead) "8A" else "9A",
                keyConfidence = 0.85,
                audibleStartTime = if (isHead) 0.2 else 0.0,
                pickupTime = if (isHead) 0.5 else null,
                introEndTime = if (isHead) 8.0 else 0.0,
                outroStartTime = if (isHead) 0.0 else 10.0,
                contentEndTime = if (isHead) length else length - 1.5,
                mixInTime = if (isHead) 4.0 else 0.0,
                mixOutTime = if (isHead) 0.0 else 18.0,
                vocalProbability = 0.35,
                downbeats = listOf(0.5, 2.5, 4.5),
                phraseBoundaries = listOf(8.5, 16.5),
                vocalActivityMask = listOf(0.3, 0.4),
                energyCurve = listOf(EnergySample(1.0, 0.5), EnergySample(5.0, 0.8)),
                lowEnergyCurve = listOf(EnergySample(1.0, 0.4), EnergySample(5.0, 0.6)),
                mixInCandidates = if (isHead) listOf(MixCandidate(4.0, 0.9, "intro")) else emptyList(),
                mixOutCandidates = if (isHead) emptyList() else listOf(MixCandidate(18.0, 0.88, "outro")),
            )
        } else {
            null
        }
        val vocalFrames = (length * MelSpectrogram.frameRate).toInt().coerceAtLeast(1)
        val levelFrames = (length * LEVEL_FRAME_RATE).toInt().coerceAtLeast(1)
        val vocalWindow = if (includeVocals) {
            CurveWindow(from, MelSpectrogram.frameRate, FloatArray(vocalFrames) { 0.35f })
        } else {
            null
        }
        val instrumentalWindow = if (includeVocals) {
            CurveWindow(from, MelSpectrogram.frameRate, FloatArray(vocalFrames) { 0.65f })
        } else {
            null
        }
        return AnalysisRegion(
            grid = grid,
            seconds = length,
            features = features,
            start = from,
            vocalWindow = vocalWindow,
            levelWindow = CurveWindow(from, LEVEL_FRAME_RATE, FloatArray(levelFrames) { 0.6f }),
            instrumentalWindow = instrumentalWindow,
            shortTermLufs = List((length - 2).toInt()) { if (it < 3) -20f else -9f },
            beatSubBassDb = beats.map { -18f },
            beatChroma = beats.map { beat -> List(12) { if (it == beat.toInt() % 12) 1f else 0f } },
        )
    }

    private fun boundedPipeline(
        copy: AudioCopy,
        tried: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        window: (Double, Double, Boolean, Boolean) -> AnalysisRegion?,
    ) = WholeTrackPipeline(
        context = RuntimeEnvironment.getApplication(),
        cache = AudioCache,
        tracker = BeatTracker(modelPath = { "" }),
        vocalPresence = VocalPresence(modelPath = { "" }),
        beatLock = Any(),
        presenceLock = Any(),
        badRenditions = mutableSetOf(),
        triedRenditions = tried,
        shortDecodes = ConcurrentHashMap(),
        discarded = ConcurrentHashMap(),
        isStopped = { false },
        isOverheated = { false },
        playbackFirst = {},
        yieldOrStopped = { false },
        canUseWindowedStems = { true },
        separateBoundaryStems = { _, _, _, _, _, _ -> null },
        elapsedNow = { 0L },
        copyToRead = { _, _, _ -> copy },
        modelsReady = { true },
        windowAnalyzer = { _, from, to, deriveFeatures, includeVocals, _, _ -> window(from, to, deriveFeatures, includeVocals) },
    )

    private fun boundedOutcome(duration: Double = 1800.0, window: (Double, Double, Boolean, Boolean) -> AnalysisRegion?) =
        boundedPipeline(
            AudioCopy("k", null, TrackAnalysisProvenance.producerCaptured("hash", emptyMap(), 3)) { null }, window = window,
        ).analyze("long", Uri.parse("file:///music/long.flac"), duration, { _, _, _, _, _ -> }, { false })

    @Test
    fun anEdgeThatDecodedShortIsRetriedNotStoredAsTheWholeSong() {
        for (edge in listOf(0.0, 1800.0)) {
            val outcome = boundedOutcome { from, to, features, vocals ->
                val short = if (edge == 0.0) from == 0.0 else to == edge
                fakeRegion(from, if (short) from + (to - from) / 2 else to, features, vocals)
            }
            assertTrue("edge=$edge", outcome.decodedShort)
            assertNull(outcome.analysis)
        }
        // A window in between may be short: it only adds beats and vocals.
        assertTrue(boundedOutcome { from, to, features, vocals ->
            fakeRegion(from, if (features) to else to - 10.0, features, vocals)
        }.analysis!!.isComplete)
    }

    /** A file's header may promise a few seconds its audio does not have; that is no failed decode. */
    @Test
    fun aLongFileThatEndsSecondsBeforeItsHeaderSaysIsStillAResult() {
        val outcome = boundedOutcome { from, to, features, vocals -> fakeRegion(from, if (to == 1800.0) to - 3.0 else to, features, vocals) }
        assertFalse(outcome.decodedShort)
        assertTrue(outcome.analysis!!.isComplete)
        assertTrue("claims audio past the file's end", outcome.analysis!!.contentEndTime <= 1797.0)
    }

    /** What was heard at the two ends reaches the planner in its place, fresh and after a restart; the middle is unknown. */
    @Test
    fun theVocalsLoudnessAndBassOfBothEndsReachThePlanner() {
        val fresh = requireNotNull(boundedOutcome(window = ::fakeRegion).analysis)
        val map = requireNotNull(SongMaps.fromAnalysis("long", fresh))
        val store = DjmixAnalysisStore(DjmixDatabase(RuntimeEnvironment.getApplication()))
        val first = TrackAnalysisV3Mapper.toV3("long", fresh, map)
        assertTrue(store.putAnalysis(first, createdAtMs = 1L))
        val stored = (store.getAnalysis("long", null, emptyMap()) as AnalysisLookupResult.Fresh).analysis
        val restored = TrackAnalysisV3Mapper.fromV3(stored)
        val again = TrackAnalysisV3Mapper.toV3("long", restored, TrackAnalysisV3Mapper.toPhraseMap(stored))
        fun TrackAnalysisV3.heard(ms: Long) = vocalCoverageMs.any { ms in it.startMs until it.endMs }
        for ((name, row) in listOf("fresh" to first, "stored" to stored, "restored" to again)) {
            assertEquals(name, -9f, row.loudSectionP90Lufs, .5f)
            assertEquals(name, -10f, row.integratedLufs, 1.5f)
            assertEquals(name, row.beatsMs.size, row.perBeatSubBassRmsDb.size)
            assertEquals(name, row.beatsMs.size, row.perBeatChroma.size)
            for (at in listOf(20_000L, 1_780_000L)) {
                assertEquals("$name at $at", .35f, row.vocalPresence50fps[(at / 20).toInt()].takeIf { row.heard(at) } ?: -1f, .01f)
                assertEquals("$name at $at", -9f, row.shortTermLufsCurve[(at / 1000).toInt() - 1], .01f)
                assertEquals("$name at $at", -18f, row.perBeatSubBassRmsDb[row.beatsMs.indexOfLast { it <= at }], .01f)
            }
            // Neither silence nor music: nobody listened there.
            assertFalse(name, row.heard(900_000L))
            assertTrue(name, row.shortTermLufsCurve[900].isNaN())
            assertTrue(name, row.energyCurve[row.energyCurve.size / 2].isNaN() && row.energyCurve.any { it == .8f })
        }
        assertFalse(requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(stored)).partial)
    }

    @Test
    fun theUnmeasuredMiddleOfALongSongStaysEmpty() {
        val analysis = requireNotNull(boundedOutcome(window = ::fakeRegion).analysis)
        // Optional vocal refinement must not build a whole-song curve out of two edges.
        assertTrue(BoundaryVocalCurve.refine(analysis, allowed = true) { from, to ->
            CurveWindow(from, 50.0, FloatArray(((to - from) * 50).toInt()) { 1f })
        } === analysis)

        val map = requireNotNull(SongMaps.fromAnalysis("long", analysis))
        // Bar numbers keep counting song time across the hole between the two measured ends.
        for (bar in 0 until 512) assertEquals("bar $bar", 0.5 + bar * 2.0, map.barTime(bar), 2.0)
        val measured = analysis.energyCurve.map { it.time }
        fun heard(map: SongMap) = map.sections.forEach { section ->
            // Nothing is claimed about the 1,650 seconds nobody decoded: not a build, not an instrumental body.
            assertTrue("invented $section", map.barTime(section.endBar) <= 70.0 || map.barTime(section.startBar) >= 1700.0)
            if (section.fn != SectionFn.INTRO && section.fn != SectionFn.OUTRO) {
                assertTrue("invented $section", (section.startBar until section.endBar).all { bar ->
                    measured.any { abs(it - bar * 2.0) <= 2.0 }
                })
            }
        }
        heard(map)
        // The store keeps the same two ends: an outro half an hour in survives a restart.
        val row = TrackAnalysisV3Mapper.toV3("long", analysis, map)
        val restored = TrackAnalysisV3Mapper.fromV3(row)
        assertTrue(restored.isComplete)
        assertEquals(analysis.outroStartTime, restored.outroStartTime, 8.0)
        assertEquals(analysis.introEndTime, restored.introEndTime, 4.0)
        heard(requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(row)))
    }

    @Test
    fun anEndThatDecodedButHasNoBeatsIsAResultNotAFailedDecode() {
        fun AnalysisRegion.beatless() = AnalysisRegion(null, seconds, features, start, vocalWindow, levelWindow,
            instrumentalWindow, shortTermLufs)
        val ambientEnd = boundedOutcome { from, to, features, vocals ->
            fakeRegion(from, to, features, vocals).let { if (from > 900.0) it.beatless() else it }
        }
        assertFalse(ambientEnd.decodedShort)
        val ending = requireNotNull(ambientEnd.analysis)
        assertTrue(ending.isComplete)
        assertNull(ending.tailBeats)
        assertTrue(ending.outroStartTime > 1700.0 && ending.mixOutTime > 1700.0)

        // The same at the start: the song still begins at its beginning, not at the first beat of its last minute.
        val opening = requireNotNull(boundedOutcome { from, to, features, vocals ->
            fakeRegion(from, to, features, vocals).let { if (from < 900.0) it.beatless() else it }
        }.analysis)
        assertTrue("firstBeat ${opening.firstBeat}", opening.firstBeat < 2.0)
        val map = requireNotNull(SongMaps.fromAnalysis("long", opening))
        for (bar in listOf(0, 4, 400, 850)) assertEquals(bar * 2.0, map.barTime(bar), 2.5)

        // And after a restart, where only the stored row is left to say where the song begins.
        val restored = TrackAnalysisV3Mapper.fromV3(TrackAnalysisV3Mapper.toV3("long", opening, map))
        assertTrue("restored firstBeat ${restored.firstBeat}", restored.firstBeat < 2.0)

        // An end that would not decode at all is still retried, and so is a song of which nothing decoded.
        assertTrue(boundedOutcome { _, _, _, _ -> null }.decodedShort)
        assertTrue(boundedOutcome { from, to, features, vocals ->
            if (to >= 1800.0) null else fakeRegion(from, to, features, vocals)
        }.decodedShort)
    }

    @Test
    fun aFinishedLongSongReplacesTheMapItsOpeningLeftBehind() {
        PhraseMaps.put("long", requireNotNull(TrackAnalysisV3Mapper.toPhraseMap(
            TrackAnalysisV3Mapper.toV3("long", TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = "long",
                duration = 1800.0, bpm = 120.0, quality = TrackAnalysis.QUALITY_HEAD), null))))
        assertNotNull(boundedOutcome(window = ::fakeRegion).analysis)
        val map = requireNotNull(PhraseMaps.get("long"))
        assertTrue(map.barTime(map.sections.last { it.fn == SectionFn.OUTRO }.startBar) > 1700.0)
    }

    @Test
    fun theOpeningPublishedEarlyIsNotMistakenForAFinishedLongSong() {
        var early: TrackAnalysisProvenance? = null
        val done = requireNotNull(boundedPipeline(
            AudioCopy("k", null, TrackAnalysisProvenance.producerCaptured("hash", emptyMap(), 3)) { null }, window = ::fakeRegion,
        ).analyze("long", Uri.parse("file:///music/long.flac"), 1800.0, { _, _, _, _, provenance -> early = provenance }, { false })
            .analysis)
        val opening = done.copy(provenance = early, tailBeats = null)
        assertFalse(opening.isComplete)
        assertTrue(done.isComplete)
        // Same tempo, same stored quality: only completeness tells a prepared pair that its plan is out of date.
        assertTrue(PairPreparer.analysisSignature(done, opening) != PairPreparer.analysisSignature(done, done))
    }
}
