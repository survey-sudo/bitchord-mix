package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.analysis.CraftFeatureExtractor
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.HookLoop
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.PayoffBar
import com.music.bitchord.djmix.core.contracts.PayoffKind
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import kotlinx.serialization.json.Json
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The phone's own analyses of the pair whose hook never played there (mix report of 25 Dec 2026).
 * Its first loop bar is 1935 ms against a 1935.48 ms grid bar, so a beat observed at the end of a
 * half-beat repeat fell a fraction of a millisecond before the restart and read half a beat late.
 */
class HookPhoneReplayTest {
    private fun load(name: String): TrackAnalysisV3 {
        val stream = assertNotNull(javaClass.getResourceAsStream("/hook-phone/$name"))
        return GZIPInputStream(stream).bufferedReader().use { reader ->
            Json { ignoreUnknownKeys = true }.decodeFromString(TrackAnalysisV3.serializer(), reader.readText())
        }
    }

    /**
     * The real detector over the phone's own numbers: its bar levels and onset rates laid out as frames (each bar
     * flat, its onsets evenly spread and equally strong; hit strength was not in the report), its grid, chroma and song-map drops. Nothing is marked by hand.
     */
    private fun landings(track: TrackAnalysisV3): List<PayoffBar> {
        val craft = assertNotNull(track.craft)
        val rate = 22_050
        val size = CraftFeatureExtractor.frameSizeForRate(rate)
        val bands = CraftFeatureExtractor.BAND_EDGES_HZ.size
        val count = (track.durationMs * rate / 1_000 / size).toInt()
        val ms = FloatArray(count * bands)
        val ssq = FloatArray(count)
        fun power(db: Float) = 10.0.pow(db / 10.0).toFloat()
        for (f in 0 until count) {
            val t = (f * size + size / 2) * 1_000.0 / rate
            val bar = craft.barStartMs.indexOfLast { it <= t }.coerceAtLeast(0)
            ms[f * bands] = power(craft.subDb[bar])
            ms[f * bands + 3] = power(craft.lowMidDb[bar])
            ms[f * bands + 6] = power(craft.midDb[bar])
            ms[f * bands + 11] = power(craft.highDb[bar])
            ssq[f] = power(craft.rmsDb[bar]) * size
        }
        val flux = FloatArray(count)
        for ((bar, start) in craft.barStartMs.withIndex()) {
            val length = (craft.barStartMs.getOrNull(bar + 1) ?: craft.endMs) - start
            val onsets = (craft.onsetRate[bar] * length / 1_000f).roundToInt()
            for (i in 0 until onsets) {
                val f = ((start + (i + .5) * length / onsets) * rate / 1_000 / size).toInt()
                if (f < count) flux[f] = 20f
            }
        }
        return assertNotNull(CraftFeatureExtractor.extractStored(
            track.durationMs, rate, track.beatsMs, track.downbeatsMs, track.beatsPerBar, track.perBeatChroma,
            track.vocalPresence50fps.toFloatArray(), CraftFeatureExtractor.marksOf(track.structure),
            CraftFeatureExtractor.BandFrames(size, ms, ssq, flux),
        )).payoffs
    }

    @Test fun theDetectorFindsTheFirstDropInThePhonesOwnNumbers() {
        val incoming = load("analysis_in.json.gz")
        assertTrue(assertNotNull(incoming.craft).payoffs.none { it.bar == 24 }, "the phone had missed it")
        val drop = landings(incoming).single { it.bar == 24 }
        assertEquals(PayoffKind.DROP, drop.kind)
        assertEquals(46_485L, drop.timeMs)
        assertTrue(drop.score < .45f && abs(drop.subRiseDb - 11.8f) < .3f && drop.buildTension in .03f..0.10f, drop.toString())
        // Without the song map's drops nobody heard one there.
        assertTrue(landings(incoming.copy(structure = incoming.structure.copy(drops = emptyList(), sections = emptyList())))
            .none { it.bar == 24 && it.kind == PayoffKind.DROP })
    }

    private fun request(): PlannerRequest {
        val incoming = load("analysis_in.json.gz")
        return PlannerRequest(
            generation = 1, outTrack = load("analysis_out.json.gz"),
            inTrack = incoming.copy(craft = assertNotNull(incoming.craft).copy(payoffs = landings(incoming))),
            djLevel = legacyLevelForEnergy(54), mixEnergy = 54, positionMs = 0,
            preferNoStemVariant = true, stemsExpected = false,
        )
    }

    private fun hook(request: PlannerRequest): TransitionPlanV1 = assertNotNull(
        ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            .firstOrNull { it.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP }, "no hook plan")

    @Test fun aRepeatThatRestartsOnTheBeatIsNotReadAsHalfABeatLate() {
        val request = request()
        val lags = AcousticMixVerifier.gridKickLags(request, hook(request))
        assertTrue(lags.size > 40 && lags.all { abs(it) <= 15.0 }, lags.toString())
    }

    @Test fun repeatsThatAreNotWholeBeatsAreStillRefused() {
        val request = request()
        val plan = hook(request)
        val move = assertNotNull(plan.choreography)
        val lens = assertNotNull(move.loopRepeatLensSec)
        // Every repeat a little short or long: the kicks walk off the grid, and the restart must not hide it.
        for (offMs in listOf(-60, -20, 20, 60)) {
            val drifting = plan.copy(choreography = move.copy(loopRepeatLensSec = lens.map { it + offMs / 1000.0 }))
            val lags = AcousticMixVerifier.gridKickLags(request, drifting)
            assertTrue(lags.any { abs(it) > 15.0 }, "$offMs ms: $lags")
        }
    }

    private fun first(request: PlannerRequest) = ClubEnginePlanner.candidatePool(request, BuiltInRecipeCatalog.entries)
        .let { MaestroJointRanker.scored(it.request, it.candidates) }.first().first.choreography?.craft?.move

    /** Both songs have timed lyrics on the phone, so no long blend of the pair is clean; the hook is. */
    @Test fun aCleanHookIsNotDroppedBecauseTheLongBlendsClash() {
        assertEquals(CraftMove.HOOK_BUILD_DROP, first(request()))
    }

    @Test fun aHookUnderTwoVoicesOrJustPlayedStaysOut() {
        val request = request()
        val sung = (0L until 225_000L step 1_000).map { LyricPhraseSpan(it, it + 1_000) }
        assertNotEquals(CraftMove.HOOK_BUILD_DROP, first(request.copy(
            outTrack = request.outTrack.copy(lyricSpans = sung), inTrack = request.inTrack.copy(lyricSpans = sung))))
        assertNotEquals(CraftMove.HOOK_BUILD_DROP, first(request.copy(recentRecipeIds = listOf("HOOK_BUILD_DROP"))))
    }

    /** A loop that is not whole bars long never becomes a hook, on the bar line or on a pickup beat. */
    @Test fun aLoopOfTheWrongLengthStaysOut() {
        val request = request()
        val craft = assertNotNull(request.outTrack.craft)
        val good = CraftPlanner.hooks(request.outTrack, CraftMove.HOOK_BUILD_DROP)
        assertTrue(good.isNotEmpty())
        val beat = (60_000 / request.outTrack.bpm).toLong()
        for (offMs in listOf(-beat, -beat / 2, -60L, -20L, 20L, 60L, beat / 2, beat)) {
            val loops = craft.loops.map { it.copy(endMs = it.endMs + offMs) }
            val wrong = request.copy(outTrack = request.outTrack.copy(craft = craft.copy(loops = loops)))
            assertEquals(emptyList(), CraftPlanner.hooks(wrong.outTrack, CraftMove.HOOK_BUILD_DROP), "$offMs ms")
            assertNotEquals(CraftMove.HOOK_BUILD_DROP, first(wrong), "$offMs ms")
        }
        val pickup = good.first().let { it.copy(startMs = it.startMs + beat, endMs = it.endMs + beat, startBeatInBar = 1) }
        fun accepted(loop: HookLoop) = CraftPlanner.hooks(
            request.outTrack.copy(craft = craft.copy(loops = listOf(loop))), CraftMove.HOOK_BUILD_DROP).isNotEmpty()
        for (offMs in listOf(-beat / 2, -20L, 20L, beat / 2))
            assertTrue(!accepted(pickup.copy(endMs = pickup.endMs + offMs)), "pickup $offMs ms")
    }

    /** The incoming song sings through the build only: its voice against the looped hook must keep the hook out. */
    @Test fun anIncomingVoiceUnderTheHookKeepsItOut() {
        val request = request()
        val sung = (0L until 46_000L step 1_000).map { LyricPhraseSpan(it, it + 1_000) }
        val rest = request.inTrack.lyricSpans.filter { it.startMs >= 46_000L }
        assertNotEquals(CraftMove.HOOK_BUILD_DROP, first(request.copy(
            inTrack = request.inTrack.copy(lyricSpans = sung + rest))))
    }

    /** The app also passes the lyrics by the line; the rests between timed words are not a second voice. */
    @Test fun theSameLyricsByTheLineDoNotMakeAClash() {
        fun lines(track: TrackAnalysisV3): List<LyricSpanMs> = track.lyricSpans.sortedBy { it.startMs }
            .fold(mutableListOf()) { found, word ->
                val open = found.lastOrNull()
                if (open != null && word.startMs - open.endMs <= 1_500) {
                    found[found.lastIndex] = open.copy(endMs = maxOf(open.endMs, word.endMs))
                } else found += LyricSpanMs(word.startMs, word.endMs)
                found
            }
        val request = request()
        val both = request.copy(lyricsOut = lines(request.outTrack), lyricsIn = lines(request.inTrack))
        assertEquals(CraftMove.HOOK_BUILD_DROP, first(both))
        // Lines without timed words are all there is to go by, and still count from end to end.
        assertNotEquals(CraftMove.HOOK_BUILD_DROP, first(both.copy(inTrack = both.inTrack.copy(lyricSpans = emptyList()))))
    }
}
