package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.CraftMove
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

    /** The first drop is given here: whether the detector accepts it is a separate question. */
    private fun request(): PlannerRequest {
        val incoming = load("analysis_in.json.gz")
        val craft = assertNotNull(incoming.craft)
        val drop = PayoffBar(24, 46_485, PayoffKind.DROP, .45f, 12f, .06f)
        return PlannerRequest(
            generation = 1, outTrack = load("analysis_out.json.gz"),
            inTrack = incoming.copy(craft = craft.copy(payoffs = listOf(drop) + craft.payoffs.filter { it.bar != 24 })),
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
}
