package com.music.bitchord.playback.smart

import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.machine.RendererTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CommittedExecutionDescriptorTest {
    @Test
    fun tier0DrySessionNeverWearsStemBadges() {
        for (recipe in listOf("C3" to "Acapella Ride", "F3" to "Stem Shuffle")) {
            val described = describeCommitted(dryFacts(recipe.first, recipe.second))
            assertEquals(ActualStemMode.NONE, described.actualStemMode)
            assertEquals("LR4 EQ", described.engineTierLabel)
            assertFalse(described.headline.contains("Acapella Ride"))
            assertFalse(described.headline.contains("Stem Shuffle"))
            assertFalse(described.headline.contains("Vocal Release"))
            assertFalse(described.honestMoveName.contains("Acapella Ride"))
            assertFalse(described.honestMoveName.contains("Stem Shuffle"))
            assertFalse(described.honestMoveName.contains("Vocal Release"))
        }
        assertEquals("Bass Swap · LR4 EQ", describeCommitted(dryFacts("S2", "Bass Swap", bassSwap = true)).honestMoveName)
        assertEquals(
            "Dub-Echo Bridge · Native",
            describeCommitted(dryFacts("F10", "Echo Freeze", technique = DjTechnique.DUB_ECHO_FREEZE)).honestMoveName,
        )
        assertEquals("Velvet Blend · Organic", describeCommitted(dryFacts("S1", "Velvet Blend", technique = DjTechnique.VELVET_BLEND)).honestMoveName)
        val release = describeCommitted(dryFacts("C4", "Vocal Release", technique = DjTechnique.GRACEFUL_RELEASE_V2))
        assertEquals("Graceful Release · LR4 EQ", release.honestMoveName)
        assertFalse(release.honestMoveName.contains("Vocal Release"))
    }

    @Test
    fun dryS2NamesTheCommittedGestureRatherThanTheCatalogRow() {
        val expected = mapOf(
            DjTechnique.PHRASE_BLEND to "Phrase Blend · LR4 EQ",
            DjTechnique.MUFFLE_FILTER_OPEN to "Muffle-In & Drop Open · LR4 EQ",
            DjTechnique.LR4_BASS_SWAP to "Club Bass Swap · LR4 EQ",
            DjTechnique.BASS_TRADE to "Bass & Drum Trade · LR4 EQ",
        )
        for ((technique, name) in expected) {
            // The catalog name and even a planned bass swap must not rename a built gesture.
            val described = describeCommitted(dryFacts("S2", "Bass swap", technique, bassSwap = true))
            assertEquals(name, described.honestMoveName, technique.name)
        }
        assertEquals("Bass Swap · LR4 EQ", describeCommitted(dryFacts("S2", "Bass swap")).honestMoveName)
    }

    @Test
    fun heroStemSessionMayNameTheStemMove() {
        val described = describeCommitted(
            dryFacts("F3", "Stem Shuffle", technique = DjTechnique.STEM_SHUFFLE).copy(
                usingNoStemVariant = false,
                rendererTier = RendererTier.HERO_TIER1,
                stemCount = 4,
            ),
        )
        assertEquals(ActualStemMode.FOUR, described.actualStemMode)
        assertEquals("Staggered Stem Shuffle · 4-Stem", described.honestMoveName)
        assertEquals("4-Stem", described.engineTierLabel)
        val vocal = describeCommitted(
            dryFacts("C3", "Acapella Ride", technique = DjTechnique.ACAPELLA_RIDE).copy(
                usingNoStemVariant = false,
                rendererTier = RendererTier.HERO_TIER1,
                stemCount = 2,
            ),
        )
        assertEquals(ActualStemMode.VOCAL, vocal.actualStemMode)
        assertEquals("Vocal-Stem", vocal.engineTierLabel)
        assertEquals("Acapella Ride · Vocal-Stem", vocal.honestMoveName)
    }

    @Test
    fun handoverNeverClaimsStemsTheSessionDidNotAttach() {
        // The owner's frame: HANDING_OVER lost the dry flag and read "4-Stem" off the plan's required list.
        val planned = setOf("VOCALS", "DRUMS", "BASS", "OTHER")
        val base = dryFacts("C3", "Acapella Ride", technique = DjTechnique.ACAPELLA_RIDE).copy(
            phase = CommittedPhase.HANDING_OVER, usingNoStemVariant = false, rendererTier = null,
            stemCount = null, plannedStemKinds = planned,
        )
        assertEquals(ActualStemMode.NONE, describeCommitted(base.copy(attachedStemKinds = emptySet(), stemCount = 4)).actualStemMode)
        assertEquals(ActualStemMode.NONE, describeCommitted(base.copy(attachedStemKinds = null)).actualStemMode,
            "once committed, the plan's wish list is never consulted")
        assertEquals(ActualStemMode.FOUR, describeCommitted(base.copy(attachedStemKinds = planned)).actualStemMode)
        assertEquals(ActualStemMode.VOCAL, describeCommitted(base.copy(attachedStemKinds = setOf("VOCALS", "OTHER"))).actualStemMode)
        // Before any session exists nothing is committed; the plan's own list is the only description there is.
        assertEquals(ActualStemMode.FOUR, describeCommitted(base.copy(phase = CommittedPhase.OTHER, attachedStemKinds = null)).actualStemMode)
    }

    @Test
    fun overlapCopyFollowsTheArmedDeckOverlap() {
        val overlapping = describeCommitted(dryFacts("S2", "Bass Swap").copy(
            overlapMs = 8_000L, overlapBars = 8, audibleOverlapSec = 8.0, audibleOverlapBars = 8.0))
        val line = automixStatusLine(
            AutomixStatus(
                headline = overlapping.headline,
                detail = "",
                style = "mix",
                progress = 0.2f,
                rung = "Classic fallback",
                reason = "still blending",
                overlapBars = 0,
                actualDeckOverlapMs = 8_000L,
                audibleOverlapSec = 8.0,
                audibleOverlapBars = 8.0,
            ),
        )
        assertFalse(line.contains("no overlap"))
        assertFalse(overlapping.overlapCopy.contains("no overlap"))
        assertTrue(line.contains("8.0 s") || line.contains("8 bars") || overlapping.overlapCopy.contains("8"))
        val clean = describeCommitted(dryFacts("S5", "Fade").copy(overlapMs = 200L, overlapBars = 0))
        assertEquals("Clean Handover", clean.overlapCopy)
        assertEquals("Clean Handover", clean.engineTierLabel)
        assertTrue(clean.headline.contains("Clean Handover"))
        assertFalse(automixStatusLine(
            AutomixStatus("Handover", "", "mix", 1f, overlapBars = 0, actualDeckOverlapMs = 12_000L, rung = "Classic fallback"),
        ).contains("no overlap"))
    }

    @Test
    fun primaryCopyDropsRendererDiagnostics() {
        val raw = "Mix in 0:14 · Bass Swap · EQ | renderer_prepare_deadline_ms=45000 | remaining_lead_ms=2703 u0 g0 10"
        val (clean, technical) = splitUserFacingCopy(raw)
        assertFalse(clean.contains("renderer_prepare_deadline_ms"))
        assertFalse(clean.contains("remaining_lead_ms"))
        assertFalse(clean.contains("u0 g0"))
        assertTrue(clean.contains("Mix in 0:14"))
        assertTrue(clean.contains("Bass Swap · EQ"))
        assertTrue(technical.contains("renderer_prepare_deadline_ms=45000"))
        assertTrue(technical.contains("remaining_lead_ms=2703"))
        assertTrue(technical.contains("u0 g0 10"))
        val described = describeCommitted(
            dryFacts("S2", "Bass Swap", bassSwap = true).copy(rawDiagnostics = raw, secondsLeft = 14, overlapBars = 8),
        )
        assertFalse(described.headline.contains("renderer_prepare_deadline_ms"))
        assertFalse(described.headline.contains("u0 g0"))
        assertTrue(described.technicalDiagnostics.contains("renderer_prepare_deadline_ms=45000"))
    }

    @Test
    fun acousticStampsCheckOnlyGatesThatPassed() {
        val passed = mapOf(
            AcousticGate.G1_PHRASE to true,
            AcousticGate.G2_DUAL_VOCAL to true,
            AcousticGate.G3_SUB_BASS to true,
            AcousticGate.G5_KICK_LOCK to false,
            AcousticGate.G6_HARMONY to true,
        )
        val report = AcousticVerificationReport(passed, emptyMap(), AcousticProbeSource.NATIVE_PCM,
            unavailableEvidence = setOf(AcousticGate.G6_HARMONY), verdict = AcousticVerdict.PASSED)
        val stamps = passedAcousticStamps(report)
        assertEquals(listOf("Phrase Safe", "Single Bass"), stamps)
        assertFalse(stamps.any { it == "Beat Locked" || it == "Harmonic" })
        val described = describeCommitted(
            dryFacts("S1", "Velvet Blend").copy(acousticReport = report),
        )
        assertEquals(listOf("Phrase Safe", "Single Bass"), described.passedStamps)
        assertTrue(described.unavailableLabels.contains("Harmony"))
        assertFalse(described.passedStamps.contains("Harmonic"))
    }

    @Test
    fun liveCountdownAndPortfolioCycle() {
        val countdown = describeCommitted(
            CommittedExecutionFacts(
                phase = CommittedPhase.READY,
                overlapMs = 16_000L,
                overlapBars = 8,
                audibleOverlapSec = 16.0,
                audibleOverlapBars = 8.0,
                secondsLeft = 14,
            ),
        )
        assertEquals("Mix in 0:14 · 8 bars", countdown.headline)
        val armed = describeCommitted(dryFacts("S2", "Bass Swap", bassSwap = true).copy(phase = CommittedPhase.ARMED, secondsLeft = 4))
        assertEquals("Approaching", armed.headline)
        val running = describeCommitted(armed.facts.copy(phase = CommittedPhase.RUNNING))
        assertEquals("Mixing · Bass Swap", running.headline)
        assertEquals("Handover", describeCommitted(armed.facts.copy(phase = CommittedPhase.HANDING_OVER)).headline)
        val holding = describeCommitted(
            dryFacts("S2", "Bass Swap", bassSwap = true).copy(heroUpgradeOpen = true, secondsLeft = 14, overlapBars = 4),
        )
        assertTrue(holding.headline.startsWith("Mix in "))
        assertFalse(holding.headline.contains("fallback", ignoreCase = true))
        assertFalse(holding.headline.contains("error", ignoreCase = true))
        val bridge = describeCommitted(
            dryFacts("F10", "Echo", technique = DjTechnique.POLYRHYTHMIC_ECHO_LOCK).copy(outgoingBpm = 86, incomingBpm = 126),
        )
        assertEquals("86 → 126 BPM · 3:2 Riser Drop", bridge.tempoKeyStrategy)
        val ramp = describeCommitted(
            dryFacts("F8", "Double Drop", technique = DjTechnique.APPROACH_TEMPO_RAMP).copy(outgoingBpm = 124, incomingBpm = 126),
        )
        assertEquals("124 → 126 BPM · Approach Ramp + Double Drop", ramp.tempoKeyStrategy)

        val candidates = listOf(
            PortfolioCandidateRef("p1", "S2", "LR4_BASS_SWAP"),
            PortfolioCandidateRef("p2", "S1", "VELVET_BLEND"),
            PortfolioCandidateRef("p3", "F10", "DUB_ECHO_FREEZE"),
        )
        val first = decideTryAnotherMove(candidates, "p1", "S2", "LR4_BASS_SWAP", 25_000L, false)
        val cycled = assertIs<TryAnotherMoveDecision.Cycled>(first)
        assertEquals("p2", cycled.planId)
        val second = assertIs<TryAnotherMoveDecision.Cycled>(
            decideTryAnotherMove(candidates, "p2", "S1", "VELVET_BLEND", 25_000L, false),
        )
        assertEquals("p3", second.planId)
        val third = assertIs<TryAnotherMoveDecision.Cycled>(
            decideTryAnotherMove(candidates, "p3", "F10", "DUB_ECHO_FREEZE", 25_000L, false),
        )
        assertEquals("p1", third.planId)
        assertIs<TryAnotherMoveDecision.Refused>(
            decideTryAnotherMove(candidates, "p1", "S2", "LR4_BASS_SWAP", 19_999L, false),
        )
        assertIs<TryAnotherMoveDecision.Refused>(
            decideTryAnotherMove(candidates, "p1", "S2", "LR4_BASS_SWAP", 40_000L, true),
        )
        val plans = distinctPortfolio(
            plan("S2", DjTechnique.LR4_BASS_SWAP),
            listOf(
                plan("S2", DjTechnique.LR4_BASS_SWAP),
                plan("S1", DjTechnique.VELVET_BLEND),
                plan("F10", DjTechnique.DUB_ECHO_FREEZE),
                plan("C3", DjTechnique.ACAPELLA_RIDE),
            ),
        )
        assertEquals(listOf("S2", "S1", "F10"), plans.map { it.recipeId })
    }

    private fun dryFacts(
        recipeId: String,
        recipeName: String,
        technique: DjTechnique? = null,
        bassSwap: Boolean = false,
    ) = CommittedExecutionFacts(
        phase = CommittedPhase.READY,
        usingNoStemVariant = true,
        rendererTier = RendererTier.SAFE_TIER0,
        heroUpgradeOpen = true,
        stemCount = 0,
        overlapMs = 8_000L,
        overlapBars = 4,
        recipeId = recipeId,
        recipeName = recipeName,
        technique = technique,
        bassSwap = bassSwap,
        secondsLeft = 14,
    )

    private fun plan(recipeId: String, technique: DjTechnique) = TransitionPlanV1(
        planId = "plan-$recipeId",
        generation = 1L,
        outTrackId = "out",
        inTrackId = "in",
        djLevel = DjLevel.CLUB,
        geometry = TransitionGeometry.BRIDGE,
        frozenExitMs = 180_000L,
        frozenEntryMs = 164_000L,
        swapDownbeatMs = 172_000L,
        overlapDurationMs = 16_000L,
        barDurationMs = 2_000L,
        recipeId = recipeId,
        recipeName = technique.displayName,
        choreography = Vc108Choreography(technique = technique),
    )
}
