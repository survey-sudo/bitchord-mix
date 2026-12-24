package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.CraftFeaturesV1
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.HookLoop
import com.music.bitchord.djmix.core.contracts.PayoffBar
import com.music.bitchord.djmix.core.contracts.PayoffKind
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.learning.TasteShape
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Learned taste and mix history choose between comparable mixes. They never undo the craft order that decides which
 * kind of mix a pair deserves: before this, one like or skip in 90 days turned every fourth mix of a session abrupt.
 */
class TasteKeepsMusicalOrderTest {
    private fun first(request: PlannerRequest): TransitionPlanV1 = PairPlanner.planPortfolio(request).candidates.first()
    private val TransitionPlanV1.move get() = choreography?.craft?.move

    @Test fun aTraceOfTasteNeverUndoesAPromotedBlend() {
        var promoted = 0
        for (inBpm in listOf(100.0, 110.0, 125.0)) for (energy in listOf(50, 60, 75)) {
            val request = request(track("a", 100.0), track("b", inBpm), energy)
            // Where two other mixes tie within a hair, taste may decide. A blend the craft order promoted is no tie.
            if (first(request).move != CraftMove.MARRIED) continue
            promoted++
            for (dimension in 0 until TasteShape.FEATURE_COUNT) for (weight in listOf(.001, -.001)) {
                val taste = List(TasteShape.FEATURE_COUNT) { if (it == dimension) weight else 0.0 }
                assertEquals(CraftMove.MARRIED, first(request.copy(tasteShape = taste)).move,
                    "100 > $inBpm at energy $energy, taste $dimension=$weight")
            }
        }
        assertTrue(promoted >= 2, "the fixtures must include pairs whose blend is promoted by the craft order: $promoted")
    }

    @Test fun likingTheBlendKeepsTheBlend() {
        val request = request(track("a", 100.0), track("b", 110.0), 60)
        val neutral = first(request)
        assertEquals(CraftMove.MARRIED, neutral.move)
        val liked = TasteShape.features(neutral).map { (.06 * it).coerceIn(-TasteShape.WEIGHT_CAP, TasteShape.WEIGHT_CAP) }
        assertTrue(liked.any { it != 0.0 })
        assertEquals(CraftMove.MARRIED, first(request.copy(tasteShape = liked)).move)
    }

    @Test fun anEarnedHookIsNoRepeatOfTheBlendBeforeIt() {
        val request = request(track("a", 100.0).copy(craft = hookCraft()), track("b", 100.0).copy(craft = hookCraft()), 80)
        assertEquals(CraftMove.HOOK_BUILD_DROP, first(request).move, "fixture: the hook leads when nothing played before")
        for (history in listOf(listOf("S2"), listOf("S2", "S2"), listOf("C1", "S2")))
            assertEquals(CraftMove.HOOK_BUILD_DROP, first(request.copy(recentRecipeIds = history)).move, "after $history")
        // Its own pacing still holds: never twice in a row.
        assertTrue(first(request.copy(recentRecipeIds = listOf("HOOK_BUILD_DROP"))).move != CraftMove.HOOK_BUILD_DROP)
    }

    private fun request(out: TrackAnalysisV3, incoming: TrackAnalysisV3, energy: Int) = PlannerRequest(1, out, incoming,
        djLevel = if (energy >= 67) DjLevel.FESTIVAL else DjLevel.CLUB, positionMs = 20_000, mixEnergy = energy)

    private fun hookCraft(): CraftFeaturesV1 {
        val bars = 90
        val barMs = 2_400L
        return CraftFeaturesV1(
            barStartMs = List(bars) { it * barMs }, endMs = bars * barMs, phraseOffset = 0, phraseOffset8 = 0,
            phraseConfidence = 1f, subDb = List(bars) { -20f }, lowMidDb = List(bars) { -22f }, midDb = List(bars) { -24f },
            highDb = List(bars) { -30f }, rmsDb = List(bars) { -14f }, onsetRate = List(bars) { 4f },
            vocal = List(bars) { 0f }, payoff = List(bars) { 0f }, coreRmsDb = -14f, percussive = .8f,
            loops = listOf(HookLoop(76, 2, 182_400, 187_200, .9f, .95f, .8f, .5f)),
            payoffs = listOf(PayoffBar(16, 38_400, PayoffKind.DROP, .85f, 8f, .8f)),
        )
    }

    private fun track(id: String, bpm: Double): TrackAnalysisV3 {
        val duration = 220_000L
        val beatMs = 60_000.0 / bpm
        val beats = (0 until (duration / beatMs).toInt()).map { (it * beatMs).roundToLong() }
        val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }
        return TrackAnalysisV3(
            trackId = id, durationMs = duration, analysisLevel = AnalysisLevel.FULL, bpm = bpm,
            gridConfidence = .95f, beatsMs = beats, downbeatsMs = downbeats,
            vocalPresence50fps = List((duration / 20).toInt()) { 0f }, energyCurve = List(128) { .7f },
            structure = SongStructureV3(
                sections = listOf(StructureSectionV3(0, duration, type = SectionType.INSTRUMENTAL, energy = .7f, loopable = true)),
                phrases = downbeats.filterIndexed { index, _ -> index % 8 == 0 }
                    .mapIndexed { index, ms -> PhraseBoundaryV3(ms, index * 8) },
            ),
            keyCamelot = "8A", keyConfidence = .9f,
        )
    }
}
