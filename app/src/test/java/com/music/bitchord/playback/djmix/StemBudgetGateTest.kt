package com.music.bitchord.playback.djmix

import android.os.PowerManager
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Craft 7 windowed-stem eligibility: NOMINAL thermal, battery > 20%, and >= 45 s lead. */
class StemBudgetGateTest {
    private val nominal = PowerManager.THERMAL_STATUS_NONE

    @Test
    fun thermalStatusMustBeExactlyNominalAndUnknownFailsClosed() {
        assertEquals(0, nominal)
        assertNull(StemBudgetGate.deferReason(nominal, 100, 45_000L))
        for (status in listOf(
            PowerManager.THERMAL_STATUS_LIGHT,
            PowerManager.THERMAL_STATUS_MODERATE,
            PowerManager.THERMAL_STATUS_SEVERE,
            PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN,
            -1,
            null,
        )) {
            assertEquals("thermal status $status", "thermal", StemBudgetGate.deferReason(status, 100, 45_000L))
            assertFalse(StemBudgetGate.eligible(status, 100, 45_000L))
        }
    }

    @Test
    fun batteryBoundaryIsStrictlyGreaterThanTwentyPercent() {
        assertNull(StemBudgetGate.deferReason(nominal, 100, 45_000L))
        assertNull(StemBudgetGate.deferReason(nominal, 21, 45_000L))
        for (percent in listOf(20, 19, 1, 0, -1, null)) {
            assertEquals("battery $percent", "battery", StemBudgetGate.deferReason(nominal, percent, 45_000L))
            assertFalse(StemBudgetGate.eligible(nominal, percent, 45_000L))
        }
    }

    @Test
    fun leadBoundaryIsInclusiveAtFortyFiveSecondsAndUnknownFailsClosed() {
        assertNull(StemBudgetGate.deferReason(nominal, 21, 45_000L))
        assertNull(StemBudgetGate.deferReason(nominal, 21, 45_001L))
        for (lead in listOf(44_999L, 30_000L, 0L, -1L, null)) {
            assertEquals("lead $lead", "lead", StemBudgetGate.deferReason(nominal, 21, lead))
            assertFalse(StemBudgetGate.eligible(nominal, 21, lead))
        }
    }

    @Test
    fun allThreeResourcesMustPassWithThermalThenBatteryThenLeadOrder() {
        assertTrue(StemBudgetGate.eligible(nominal, 100, 90_000L))
        assertEquals("thermal", StemBudgetGate.deferReason(PowerManager.THERMAL_STATUS_MODERATE, 20, 44_999L))
        assertEquals("battery", StemBudgetGate.deferReason(nominal, 20, 44_999L))
        assertEquals("lead", StemBudgetGate.deferReason(nominal, 21, 44_999L))
        assertTrue(StemBudgetGate.deferReason(null, null, null) == "thermal")
    }

    @Test
    fun planLeadUsesPairPreparersFrozenExitAndRejectsMissingEvidence() {
        val plan = TransitionPlanV1(
            planId = "p", generation = 1L, outTrackId = "a", inTrackId = "b",
            djLevel = DjLevel.CLUB, geometry = TransitionGeometry.BRIDGE,
            frozenExitMs = 60_000L, frozenEntryMs = 0L, swapDownbeatMs = 68_000L,
            overlapDurationMs = 16_000L, barDurationMs = 2_000L,
            recipeId = "S2", recipeName = "Bass swap",
        )
        assertEquals(45_000L, StemBudgetGate.leadTimeMs(plan, 15_000L))
        assertEquals(44_999L, StemBudgetGate.leadTimeMs(plan, 15_001L))
        assertEquals(45_000L, StemBudgetGate.leadTimeMs(plan, 15.0))
        assertEquals(44_999L, StemBudgetGate.leadTimeMs(plan, 15.001))
        assertNull(StemBudgetGate.leadTimeMs(null, 15_000L))
        assertNull(StemBudgetGate.leadTimeMs(plan, -1L))
        assertNull(StemBudgetGate.leadTimeMs(plan, Double.NaN))
        assertNull(StemBudgetGate.leadTimeMs(plan, -0.1))
        // A transition already at/behind the playhead has negative lead and fails.
        assertTrue(StemBudgetGate.deferReason(nominal, 100, StemBudgetGate.leadTimeMs(plan, 60_001L)) == "lead")
    }

    @Test
    fun snapshotLeadHandlesPlayingPairAndUpcomingPair() {
        // The outgoing track is playing: 45 s to its exit passes, one ms later fails.
        assertEquals(45_000L, StemBudgetGate.leadTimeMs("A", "A", 15_000L, 60_000L))
        assertEquals(44_999L, StemBudgetGate.leadTimeMs("A", "A", 15_001L, 60_000L))
        // A queued pair that is not the playing track has no immediate deadline.
        assertEquals(Long.MAX_VALUE, StemBudgetGate.leadTimeMs("X", "A", 15_000L, 60_000L))
        // Unknown snapshot, position or exit evidence fails closed.
        assertNull(StemBudgetGate.leadTimeMs(null, "A", 15_000L, 60_000L))
        assertNull(StemBudgetGate.leadTimeMs("A", "A", null, 60_000L))
        assertNull(StemBudgetGate.leadTimeMs("A", "A", -1L, 60_000L))
        assertNull(StemBudgetGate.leadTimeMs("A", "A", 15_000L, null))
    }
}
