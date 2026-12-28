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

    /** A fresh model whose measured peak fits the stem memory budget, for the non-memory checks. */
    private val withinBudget = 0L

    private fun deferReason(thermalStatus: Int?, batteryPercent: Int?, leadTimeMs: Long?) =
        StemBudgetGate.deferReason(thermalStatus, batteryPercent, leadTimeMs, peakIncrementBytes = withinBudget)

    private fun eligible(thermalStatus: Int?, batteryPercent: Int?, leadTimeMs: Long?) =
        StemBudgetGate.eligible(thermalStatus, batteryPercent, leadTimeMs, peakIncrementBytes = withinBudget)

    @Test
    fun thermalStatusMustBeExactlyNominalAndUnknownFailsClosed() {
        assertEquals(0, nominal)
        assertNull(deferReason(nominal, 100, 45_000L))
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
            assertEquals("thermal status $status", "thermal", deferReason(status, 100, 45_000L))
            assertFalse(eligible(status, 100, 45_000L))
        }
    }

    @Test
    fun batteryBoundaryIsStrictlyGreaterThanTwentyPercent() {
        assertNull(deferReason(nominal, 100, 45_000L))
        assertNull(deferReason(nominal, 21, 45_000L))
        for (percent in listOf(20, 19, 1, 0, -1, null)) {
            assertEquals("battery $percent", "battery", deferReason(nominal, percent, 45_000L))
            assertFalse(eligible(nominal, percent, 45_000L))
        }
    }

    @Test
    fun leadBoundaryIsInclusiveAtFortyFiveSecondsAndUnknownFailsClosed() {
        assertNull(deferReason(nominal, 21, 45_000L))
        assertNull(deferReason(nominal, 21, 45_001L))
        for (lead in listOf(44_999L, 30_000L, 0L, -1L, null)) {
            assertEquals("lead $lead", "lead", deferReason(nominal, 21, lead))
            assertFalse(eligible(nominal, 21, lead))
        }
    }

    @Test
    fun allThreeResourcesMustPassWithThermalThenBatteryThenLeadOrder() {
        assertTrue(eligible(nominal, 100, 90_000L))
        assertEquals("thermal", deferReason(PowerManager.THERMAL_STATUS_MODERATE, 20, 44_999L))
        assertEquals("battery", deferReason(nominal, 20, 44_999L))
        assertEquals("lead", deferReason(nominal, 21, 44_999L))
        assertTrue(deferReason(null, null, null) == "thermal")
    }

    @Test
    fun measuredCpuScnetPeakExceedsStemMemoryBudgetByDesign() {
        // One CPU SCNet chunk measured a 1,343,808 KB VmHWM increment (ORT 1.31, Komodo);
        // the stem budget is 150 MB, so the default fresh-model peak must refuse even when
        // thermal, battery and lead all pass.
        assertTrue(
            StemBudgetGate.SCNET_CPU_PEAK_INCREMENT_BYTES >
                StemBudgetGate.MAX_FRESH_STEM_PEAK_INCREMENT_BYTES,
        )
        assertEquals(
            StemBudgetGate.STEM_MEMORY_BUDGET_REASON,
            StemBudgetGate.deferReason(nominal, 100, 90_000L),
        )
        assertFalse(StemBudgetGate.eligible(nominal, 100, 90_000L))
        // Memory is checked first: the refusal reason stays stem_memory_budget (not the
        // downstream resource), so telemetry never looks like a thermal/battery deferral.
        assertEquals(
            StemBudgetGate.STEM_MEMORY_BUDGET_REASON,
            StemBudgetGate.deferReason(PowerManager.THERMAL_STATUS_SEVERE, 0, 0L),
        )
    }

    @Test
    fun stemMemoryBudgetBoundaryIsInclusiveAndUnknownPeakFailsClosed() {
        val budget = StemBudgetGate.MAX_FRESH_STEM_PEAK_INCREMENT_BYTES
        assertNull(
            StemBudgetGate.deferReason(nominal, 100, 90_000L, peakIncrementBytes = budget),
        )
        assertEquals(
            StemBudgetGate.STEM_MEMORY_BUDGET_REASON,
            StemBudgetGate.deferReason(nominal, 100, 90_000L, peakIncrementBytes = budget + 1L),
        )
        assertEquals(
            StemBudgetGate.STEM_MEMORY_BUDGET_REASON,
            StemBudgetGate.deferReason(nominal, 100, 90_000L, peakIncrementBytes = Long.MAX_VALUE),
        )
    }

    @Test
    fun stagedScnetFitsTheBudgetAndThenWaitsForRoomInTheApp() {
        assertNull(StemBudgetGate.deferReason(nominal, 100, 90_000L,
            peakIncrementBytes = StemBudgetGate.STAGED_SCNET_PEAK_INCREMENT_BYTES))
        val mb = 1024L * 1024L
        // 24 s of tracks are 40 MB: 323 MB of app leave room, 324 do not. A longer window needs more.
        assertNull(StemBudgetGate.appMemoryWait(323 * mb, 24.0))
        assertEquals(StemBudgetGate.APP_MEMORY_REASON, StemBudgetGate.appMemoryWait(324 * mb, 24.0))
        assertEquals(StemBudgetGate.APP_MEMORY_REASON, StemBudgetGate.appMemoryWait(323 * mb, 48.0))
        assertEquals(StemBudgetGate.APP_MEMORY_REASON, StemBudgetGate.appMemoryWait(null, 24.0))
        assertEquals(StemBudgetGate.APP_MEMORY_REASON, StemBudgetGate.appMemoryWait(0L, 24.0))
    }

    @Test
    fun certifiedAcceleratorSkipsMemoryCheckButNotOtherResources() {
        // A certified accelerator path (none exists today: QNN is disabled and every
        // NpuSession session runs on CPU) may run the graph without the CPU peak
        // counting against PSS, but thermal/battery/lead still apply.
        assertNull(
            StemBudgetGate.deferReason(
                nominal, 100, 90_000L,
                peakIncrementBytes = StemBudgetGate.SCNET_CPU_PEAK_INCREMENT_BYTES,
                acceleratorCertified = true,
            ),
        )
        assertEquals(
            "thermal",
            StemBudgetGate.deferReason(
                PowerManager.THERMAL_STATUS_MODERATE, 100, 90_000L,
                peakIncrementBytes = StemBudgetGate.SCNET_CPU_PEAK_INCREMENT_BYTES,
                acceleratorCertified = true,
            ),
        )
        assertTrue(
            StemBudgetGate.eligible(
                nominal, 100, 90_000L,
                peakIncrementBytes = StemBudgetGate.SCNET_CPU_PEAK_INCREMENT_BYTES,
                acceleratorCertified = true,
            ),
        )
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
        assertTrue(deferReason(nominal, 100, StemBudgetGate.leadTimeMs(plan, 60_001L)) == "lead")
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
