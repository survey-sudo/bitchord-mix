package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.MixVerdict
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.learning.TasteShape
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import com.music.bitchord.playback.djmix.store.TransitionRecord
import com.music.bitchord.playback.smart.AutomixDspAssist
import com.music.bitchord.playback.smart.AutomixExecutionProvider
import com.music.bitchord.playback.smart.AutomixRankingNudge
import com.music.bitchord.playback.smart.AutomixReceiptUi
import com.music.bitchord.playback.smart.AutomixStatus
import com.music.bitchord.playback.smart.automixDspAssistFor
import com.music.bitchord.playback.smart.automixStatusPill
import com.music.bitchord.ui.player.automixReceiptRows
import com.music.bitchord.ui.player.automixStatusPillLabel
import com.music.bitchord.ui.player.formatReceiptOverlapMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Batch 10D UX transparency: all four ladder pills map 1:1 to the engine verdict, the receipt
 * sheet shows the engine's real fields, and ranking nudges update only the post-firewall
 * TasteModel ranking surface (never ForbiddenFxGuard legality).
 */
class AutomixReceiptUiTest {
    private fun plan(attached: Set<DeckStemRequirement>? = null, floor: Boolean = false) = TransitionPlanV1(
        planId = "plan-10d",
        generation = 10L,
        outTrackId = "a",
        inTrackId = "b",
        djLevel = DjLevel.CLUB,
        geometry = TransitionGeometry.STRAIGHT,
        frozenExitMs = 120_000L,
        frozenEntryMs = 0L,
        swapDownbeatMs = 128_000L,
        overlapDurationMs = 16_000L,
        barDurationMs = 2_000L,
        recipeId = "S2",
        recipeName = "Bass Swap",
        isFloor = floor,
        attachedStems = attached,
    )

    @Test
    fun pillMapsAllFourEngineLadderStatesOneToOne() {
        val planned = plan()
        assertEquals(
            "DJ Mix",
            automixStatusPill(MixVerdict.Planned(planned))!!.label,
        )
        // A swap with both songs audible for under one bar is never called seamless.
        val quick = planned.copy(scoreParts = mapOf("bothAudibleBars" to 0.41, "audibleOverlapSec" to 0.6))
        assertEquals(
            "Quick Swap",
            automixStatusPill(MixVerdict.Planned(quick))!!.label,
        )
        assertEquals(
            "Simple Crossfade",
            automixStatusPill(MixVerdict.Floor(planned.copy(isFloor = true)))!!.label,
        )
        assertEquals(
            "Simple Crossfade",
            automixStatusPill(MixVerdict.Floor(plan = null, detail = "fallback_crossfade"))!!.label,
        )

        val cleanCuts = listOf(
            "Clean Cut · Album continuity" to
                MixVerdict.AbstainGapless(RefusalReason.ALBUM_ORDER_EXCLUDED),
            "Clean Cut · Album continuity" to
                MixVerdict.AbstainGapless(RefusalReason.GAPLESS_HANDOFF, "album_order"),
            "Clean Cut · Free tempo" to
                MixVerdict.AbstainGapless(RefusalReason.TEMPO_GAP_EXCEEDED),
            "Clean Cut · Free tempo" to
                MixVerdict.AbstainGapless(RefusalReason.GAPLESS_HANDOFF, "free_tempo"),
            "Clean Cut · Vocal ending" to
                MixVerdict.AbstainGapless(RefusalReason.EXIT_MID_VOCAL),
            "Clean Cut · Vocal ending" to
                MixVerdict.AbstainGapless(RefusalReason.GAPLESS_HANDOFF, "vocal_ending"),
            "Clean Cut · Track mismatch" to
                MixVerdict.AbstainGapless(RefusalReason.GAPLESS_HANDOFF, "track_mismatch"),
            "Clean Cut · Track mismatch" to
                MixVerdict.AbstainGapless(RefusalReason.SOURCE_UNAVAILABLE),
        )
        for ((expected, verdict) in cleanCuts) {
            assertEquals(expected, automixStatusPill(verdict)!!.label)
            assertEquals(expected, automixStatusPillLabel(AutomixStatus("", "", "wait", -1f, verdict = verdict)))
        }

        val cooling = MixVerdict.ThermalDeferred()
        assertEquals("Cooling Down · Straight Through", automixStatusPill(cooling)!!.label)
        assertEquals(
            "Cooling Down · Straight Through",
            automixStatusPillLabel(AutomixStatus("", "", "wait", -1f, verdict = cooling)),
        )
        assertNull("preparing engine is not a pill state yet", automixStatusPill(null))
        assertNull(automixStatusPillLabel(null))
    }

    @Test
    fun receiptSheetShowsPlannedVsHeardMoveDspAssistAndRuntimeProvider() {
        val receipt = AutomixReceiptUi(
            planId = "plan-10d",
            generation = 10L,
            plannedOverlapMs = 16_000L,
            actualHeardOverlapMs = 15_000L,
            audibleOverlapSec = 11.9,
            audibleOverlapBars = 8.0,
            move = "Bass Swap",
            archetype = "Bass Swap",
            dspAssist = AutomixDspAssist.SCNET_4_STEM,
            executionProvider = AutomixExecutionProvider.CPU_XNNPACK,
            heard = true,
            outcome = "DONE",
        )
        val rows = automixReceiptRows(receipt, inspector = null).associate { it.label to it.value }
        assertEquals("about 8 bars", rows["Both together"])
        assertEquals("Bass Swap", rows["Move"])
        assertEquals("Song parts separated out", rows["How it was blended"])
        assertFalse(rows.containsKey("Planned overlap window"))
        assertFalse(rows.containsKey("Heard overlap"))
        assertFalse(rows.containsKey("Archetype"))
        assertFalse(rows.containsKey("Runtime"))
        // A fallback receipt describes only the crossfade that played, with its
        // heard length; the planned mix's numbers and blend words stay out.
        val fallbackRows = automixReceiptRows(
            receipt.copy(safetyNet = true, outcome = "FALLBACK"), inspector = null,
        ).associate { it.label to it.value }
        assertEquals("Fallback crossfade", fallbackRows["Move"])
        assertEquals("15.0 s", fallbackRows["Crossfade that played"])
        assertFalse(fallbackRows.containsKey("Both together"))
        assertFalse(fallbackRows.containsKey("How it was blended"))
        // Straight through (cooling down or a clean cut): the planned move never sounded.
        val straightRows = automixReceiptRows(
            receipt.copy(dspAssist = AutomixDspAssist.GAPLESS), inspector = null,
        ).associate { it.label to it.value }
        assertEquals(mapOf("Move" to "No mix, straight into the next song"), straightRows)
        assertEquals("—", formatReceiptOverlapMs(null))
        assertEquals("0.0 s", formatReceiptOverlapMs(0L))

        assertEquals(
            listOf("24-Band ERB", "2-Stem Vocals", "4-Stem SCNet", "Filter", "Gapless"),
            AutomixDspAssist.entries.map { it.label },
        )
        assertEquals(
            listOf("CPU", "CPU+XNNPACK", "QNN GPU", "QNN HTP"),
            AutomixExecutionProvider.entries.map { it.label },
        )
        assertEquals(
            listOf("Shorter blends", "More subtle"),
            AutomixRankingNudge.entries.map { it.label },
        )
    }

    @Test
    fun activeDspAssistFollowsAttachedStemsAndAbstentionTruth() {
        val fourStems = setOf(
            DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS),
            DeckStemRequirement(DeckTarget.OUT, StemKind.DRUMS),
            DeckStemRequirement(DeckTarget.OUT, StemKind.BASS),
            DeckStemRequirement(DeckTarget.OUT, StemKind.OTHER),
        )
        val twoStems = setOf(
            DeckStemRequirement(DeckTarget.OUT, StemKind.VOCALS),
            DeckStemRequirement(DeckTarget.OUT, StemKind.OTHER),
        )
        val fourPlan = plan(attached = fourStems)
        assertEquals(
            AutomixDspAssist.SCNET_4_STEM,
            automixDspAssistFor(fourPlan, MixVerdict.Planned(fourPlan)),
        )
        val twoPlan = plan(attached = twoStems)
        assertEquals(
            AutomixDspAssist.VOCALS_2_STEM,
            automixDspAssistFor(twoPlan, MixVerdict.Planned(twoPlan)),
        )
        val dryPlan = plan(attached = emptySet())
        assertEquals(
            AutomixDspAssist.ERB_24_BAND,
            automixDspAssistFor(dryPlan, MixVerdict.Planned(dryPlan)),
        )
        val floorPlan = plan(attached = emptySet(), floor = true)
        assertEquals(
            AutomixDspAssist.FILTER,
            automixDspAssistFor(floorPlan, MixVerdict.Floor(floorPlan)),
        )
        assertEquals(
            AutomixDspAssist.GAPLESS,
            automixDspAssistFor(null, MixVerdict.AbstainGapless(RefusalReason.ALBUM_ORDER_EXCLUDED)),
        )
        assertEquals(
            AutomixDspAssist.GAPLESS,
            automixDspAssistFor(null, MixVerdict.ThermalDeferred()),
        )
    }

    @Test
    fun rankingNudgesUpdateTasteModelRankingOnlyAndNeverGuardLegality() = runBlocking {
        val services = DjmixServices(
            persistence = MemoryPersistence(),
            ioDispatcher = Dispatchers.IO,
            logger = { _, _ -> },
        )
        try {
            services.hydrateAsync().await()
            assertNull("no learned profile and no nudges yet", services.plannerTasteShape())

            assertTrue(services.recordRankingNudge(AutomixRankingNudge.SHORTER_BLENDS))
            assertEquals(
                -0.05,
                services.tasteModel.recipeWeights().getValue(AutomixRankingNudge.SHORTER_BLENDS.tasteKey()),
                1e-9,
            )
            val shorter = services.plannerTasteShape()
            assertNotNull(shorter)
            assertTrue("shorter blends must down-weight overlap", shorter!![0] < 0.0)
            assertTrue(shorter.all { abs(it) <= TasteShape.WEIGHT_CAP + 1e-9 })

            assertTrue(services.recordRankingNudge(AutomixRankingNudge.MORE_SUBTLE))
            val subtle = services.plannerTasteShape()
            assertNotNull(subtle)
            assertTrue("more subtle must down-weight wet FX", subtle!![2] < 0.0)
            assertTrue("more subtle must down-weight arrival lift", subtle[5] < 0.0)

            repeat(20) { services.recordRankingNudge(AutomixRankingNudge.SHORTER_BLENDS) }
            assertTrue(
                services.tasteModel.rankingNudgeStrength(AutomixRankingNudge.SHORTER_BLENDS) <=
                    -com.music.bitchord.djmix.core.learning.TasteModel.MIN_WEIGHT + 1e-9,
            )
            assertTrue(services.plannerTasteShape()!!.all { abs(it) <= TasteShape.WEIGHT_CAP + 1e-9 })

            // Legality stays exactly where ForbiddenFxGuard put it before the nudges.
            for (id in ForbiddenFxGuard.bannedRecipeIds) {
                assertNotNull("$id must stay forbidden", ForbiddenFxGuard.modeRefusal(DjLevel.FESTIVAL, id))
                assertTrue(ForbiddenFxGuard.recipeRefusal(id)!!.startsWith("forbidden_effect_family"))
            }
            assertNotNull("S4 stays blocked at SUBTLE", ForbiddenFxGuard.modeRefusal(DjLevel.SUBTLE, "S4"))
            assertNull("S4 stays legal at CLUB", ForbiddenFxGuard.modeRefusal(DjLevel.CLUB, "S4"))

            services.tasteModel.learningEnabled = false
            assertFalse(services.recordRankingNudge(AutomixRankingNudge.MORE_SUBTLE))
            services.tasteModel.learningEnabled = true

            assertTrue(services.resetLearnedPreferences().await())
            assertNull(services.plannerTasteShape())
        } finally {
            services.close()
            services.awaitClosed()
        }
    }

    private class MemoryPersistence : TastePersistence {
        @Volatile var preferences: Map<String, Double> = emptyMap()
        override fun readPreferences(): Map<String, Double> = preferences
        override fun replacePreferences(weights: Map<String, Double>): Boolean {
            preferences = weights.filterKeys { !it.startsWith("__") }
            return true
        }
        override fun resetPreferences(): Boolean {
            preferences = emptyMap()
            return true
        }
        override fun readTransition(recordId: Long): TransitionRecord? = null
        override fun updateRating(recordId: Long, rating: Int): Boolean = false
    }
}
