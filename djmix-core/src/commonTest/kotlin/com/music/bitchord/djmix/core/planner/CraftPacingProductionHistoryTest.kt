package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Craft bold-move pacing under the recording semantics PairPreparer actually uses:
 * completed craft loop moves are recorded by move name, plain blends by recipe id, and
 * transitionsSinceLastAbrupt resets only on abrupt F-recipes (F2/F7/F9) — never on a
 * craft loop move. Drives the real [CraftPlanner.spaced] gate over a 20-transition
 * queue where a bold move is always otherwise available.
 */
class CraftPacingProductionHistoryTest {

    private fun request(energy: Int, recent: List<String>, sinceAbrupt: Int) = PlannerRequest(
        generation = 1L,
        outTrack = TrackAnalysisV3(trackId = "out", durationMs = 200_000L),
        inTrack = TrackAnalysisV3(trackId = "in", durationMs = 200_000L),
        djLevel = legacyLevelForEnergy(energy), positionMs = 0L,
        mixEnergy = energy, recentRecipeIds = recent, transitionsSinceLastAbrupt = sinceAbrupt,
    )

    /** PairPreparer.recordCompletedRecipe semantics: abrupt ids reset the counter, others increment it. */
    private fun record(history: MutableList<String>, recordedId: String, sinceAbrupt: Int): Int {
        history += recordedId
        return if (recordedId in setOf("F2", "F7", "F9")) 0 else (sinceAbrupt + 1).coerceAtMost(999)
    }

    private fun simulate(energy: Int): Pair<List<Int>, Int> {
        val level = legacyLevelForEnergy(energy)
        val history = mutableListOf<String>()
        var sinceAbrupt = 999
        val boldAt = mutableListOf<Int>()
        var violations = 0
        repeat(20) { index ->
            val allowed = CraftPlanner.spaced(request(energy, history, sinceAbrupt))
            val bold = if (index % 2 == 0) CraftMove.HOOK_BUILD_DROP else CraftMove.PHRASE_LOOP_CARRY
            if (allowed) {
                val requiredGap = when (level) {
                    DjLevel.SUBTLE -> Int.MAX_VALUE
                    DjLevel.CLUB -> 3
                    DjLevel.FESTIVAL -> 1
                }
                // Bold moves between this one and the previous bold one, counted from history.
                val sinceBold = history.asReversed().indexOfFirst {
                    it == CraftMove.HOOK_BUILD_DROP.name || it == CraftMove.PHRASE_LOOP_CARRY.name
                }.let { if (it < 0) Int.MAX_VALUE else it }
                if (sinceBold < requiredGap) violations++
                boldAt += index
                sinceAbrupt = record(history, bold.name, sinceAbrupt)
            } else {
                sinceAbrupt = record(history, "S2", sinceAbrupt)
            }
        }
        return boldAt to violations
    }

    @Test
    fun productionHistoryPacesBoldMovesAtEveryLevel() {
        val (subtle, subtleViolations) = simulate(0)
        val (club, clubViolations) = simulate(50)
        val (festival, festivalViolations) = simulate(100)
        assertEquals(emptyList(), subtle, "SUBTLE never fires a craft bold move")
        assertEquals(listOf(0, 4, 8, 12, 16), club, "CLUB: three plain transitions between bold moves")
        assertEquals((0 until 20 step 2).toList(), festival, "FESTIVAL: one plain transition between bold moves")
        assertEquals(0, subtleViolations + clubViolations + festivalViolations)
    }

    @Test
    fun snapshotMissingTheArmedMoveWouldLetBoldMovesRunBackToBack() {
        // The pre-fix PairPreparer snapshot: the armed HOOK_BUILD_DROP is not recorded yet,
        // so history ends at the plain blend before it and spaced() sees no bold move.
        val stale = request(100, listOf("S2"), sinceAbrupt = 999)
        assertTrue(CraftPlanner.spaced(stale), "stale snapshot (hole) wrongly allows an immediate bold move")
        // The fixed snapshot carries the armed move last, and spaced() blocks the next one.
        val armed = request(100, listOf("S2", "HOOK_BUILD_DROP"), sinceAbrupt = 999)
        assertFalse(CraftPlanner.spaced(armed), "armed-move snapshot must block back-to-back bold moves")
        val armedClub = request(50, listOf("PHRASE_LOOP_CARRY"), sinceAbrupt = 999)
        assertFalse(CraftPlanner.spaced(armedClub), "CLUB window must block the transition after a loop carry")
    }
}
