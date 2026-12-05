package com.music.bitchord.djmix.core.machine

import com.music.bitchord.djmix.core.contracts.AcousticHardDefect
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.NativeSessionAdmissionDecision
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * vc110 admission mismatch: a native session whose only measured defect is an
 * advisory energy hole/jump is admitted by preparation but was silently dropped
 * by every readiness/upgrade guard that still asked [AcousticVerificationReport.passed].
 *
 * The report keeps its honest FAILED verdict; the common measured-safety decision
 * admits it so the already-prepared session can reach READY, ARMED and RUNNING.
 */
class Vc110NativeSessionAdmissionTest {
    private val pair = PairKey("out-admission", "in-admission")
    private val config = MixMachineConfig.DEFAULT
    private val generation = 7L
    private val frozenExitMs = 180_000L
    private val barMs = 2_000L
    private val commitAtMs = frozenExitMs - config.commitLeadMs(barMs)

    private fun plan(
        id: String = "plan-admission",
        level: DjLevel = DjLevel.CLUB,
        exitMs: Long = frozenExitMs,
        overlapMs: Long = 16_000L,
        report: AcousticVerificationReport? = null,
    ) = TransitionPlanV1(
        planId = id,
        generation = generation,
        outTrackId = pair.outTrackId,
        inTrackId = pair.inTrackId,
        djLevel = level,
        geometry = TransitionGeometry.BRIDGE,
        frozenExitMs = exitMs,
        frozenEntryMs = exitMs - overlapMs,
        swapDownbeatMs = exitMs,
        overlapDurationMs = overlapMs,
        barDurationMs = barMs,
        recipeId = "C1",
        recipeName = "admission",
        acousticVerification = report,
    )

    private fun report(
        verdict: AcousticVerdict = AcousticVerdict.FAILED,
        defects: Set<AcousticHardDefect> = setOf(AcousticHardDefect.ENERGY_HOLE),
        source: AcousticProbeSource = AcousticProbeSource.NATIVE_PCM,
    ) = AcousticVerificationReport(
        gates = emptyMap(),
        metrics = mapOf("truePeakDbtp" to -1.4),
        source = source,
        verdict = verdict,
        hardDefects = defects,
    )

    private fun preparing(plan: TransitionPlanV1) = MixState.Preparing(
        pair = pair,
        generation = generation,
        djLevel = plan.djLevel,
        plan = plan,
        regionsReady = true,
        stemsReady = true,
        stemsRequired = 0,
        stemsCompleted = 0,
        rendererPrepared = false,
        usingNoStemVariant = true,
        preferNoStemVariant = true,
        lastPositionMs = 0L,
        isPlaying = true,
        rendererSinceMs = 1_000L,
        prepSinceMs = 1_000L,
        buildStartMs = 1_000L,
    )

    private fun ready(plan: TransitionPlanV1, tier: RendererTier? = null, heroOpen: Boolean = false) = MixState.Ready(
        pair = pair,
        generation = generation,
        djLevel = plan.djLevel,
        plan = plan,
        rendererPrepared = true,
        usingNoStemVariant = tier == RendererTier.SAFE_TIER0,
        lastPositionMs = 10_000L,
        isPlaying = true,
        rendererTier = tier,
        heroUpgradeOpen = heroOpen,
    )

    @Test
    fun decisionRefusesOnlyMeasuredUnsafeOutput() {
        val energy = report()
        assertFalse(energy.passed, "FAILED verdict must stay honest")
        assertTrue(NativeSessionAdmissionDecision.of(energy).admitted)

        // An absent or simulated measurement is evidence about the probe, not the audio.
        assertTrue(NativeSessionAdmissionDecision.of(null).admitted)
        assertTrue(NativeSessionAdmissionDecision.of(report(verdict = AcousticVerdict.NO_PROBE)).admitted)
        assertTrue(NativeSessionAdmissionDecision.of(report(source = AcousticProbeSource.ENVELOPE_SIMULATION,
            verdict = AcousticVerdict.PASSED)).admitted)
        assertEquals(NativeSessionAdmissionDecision.NonFinitePcm,
            NativeSessionAdmissionDecision.of(report(defects = setOf(AcousticHardDefect.NON_FINITE_PCM))))
        assertEquals(NativeSessionAdmissionDecision.PeakClipping(-1.4),
            NativeSessionAdmissionDecision.of(report(defects = setOf(AcousticHardDefect.CLIPPING))))
    }

    @Test
    fun energyDefectsPromoteAndFireInAllThreeDjModes() {
        for (level in DjLevel.entries) {
            for (defect in listOf(AcousticHardDefect.ENERGY_HOLE, AcousticHardDefect.ENERGY_JUMP)) {
                val measured = report(defects = setOf(defect))
                val verified = plan(level = level, report = measured)
                val (readyState, readyEffects) = MixMachine.reduce(
                    preparing(verified),
                    MixEvent.RendererPrepared(verified.planId, generation, usedNoStemVariant = true, verifiedPlan = verified),
                    config,
                )
                val ready = assertIs<MixState.Ready>(readyState, "$level $defect must promote")
                assertEquals(AcousticVerdict.FAILED, ready.plan.acousticVerification?.verdict)
                assertTrue(readyEffects.none { it is MixEffect.CancelPrepare })

                val beforeCommit = MixMachine.reduce(
                    ready,
                    MixEvent.Tick(positionMs = 10_000L, isPlaying = true, elapsedMs = 10_000L),
                    config,
                )
                assertIs<MixState.Ready>(beforeCommit.first)
                assertTrue(beforeCommit.second.none { it is MixEffect.CancelPrepare }, "10s tick must not cancel $level $defect")
                assertTrue(beforeCommit.second.none { it is MixEffect.Arm })

                val (armedState, armedEffects) = MixMachine.reduce(
                    ready,
                    MixEvent.Tick(positionMs = commitAtMs, isPlaying = true, elapsedMs = 20_000L),
                    config,
                )
                assertIs<MixState.Armed>(armedState)
                assertEquals(1, armedEffects.count { it is MixEffect.Arm })
                assertTrue(armedEffects.none { it is MixEffect.Start })

                val (runningState, fireEffects) = MixMachine.reduce(
                    armedState,
                    MixEvent.Tick(positionMs = frozenExitMs, isPlaying = true, elapsedMs = 30_000L),
                    config,
                )
                assertIs<MixState.Running>(runningState)
                assertEquals(1, fireEffects.count { it is MixEffect.Start })
                assertTrue(fireEffects.none { it is MixEffect.Arm })
            }
        }
    }

    @Test
    fun heroTierUpgradeUsesMeasuredSafetyAndKeepsTheSafeSessionOnRefusal() {
        val safePlan = plan(id = "plan-tier", report = report(verdict = AcousticVerdict.PASSED, defects = emptySet()))
        val safe = ready(safePlan, tier = RendererTier.SAFE_TIER0, heroOpen = true)
        val measured = report()
        val heroPlan = safePlan.copy(acousticVerification = measured)

        val (upgradedState, _) = MixMachine.reduce(
            safe,
            MixEvent.RendererPrepared(heroPlan.planId, generation, usedNoStemVariant = false,
                tier = RendererTier.HERO_TIER1, verifiedPlan = heroPlan),
            config,
        )
        val upgraded = assertIs<MixState.Ready>(upgradedState)
        assertEquals(RendererTier.HERO_TIER1, upgraded.rendererTier)
        assertEquals(AcousticVerdict.FAILED, upgraded.plan.acousticVerification?.verdict)

        val unsafe = safePlan.copy(acousticVerification = report(defects = setOf(AcousticHardDefect.CLIPPING)))
        val (keptState, keptEffects) = MixMachine.reduce(
            safe,
            MixEvent.RendererPrepared(unsafe.planId, generation, usedNoStemVariant = false,
                tier = RendererTier.HERO_TIER1, verifiedPlan = unsafe),
            config,
        )
        assertEquals(safe, keptState)
        assertTrue(keptEffects.isEmpty())
    }

    @Test
    fun userRequestedUpgradeAndMixNowUseTheSameAdmissionRule() {
        for (mixNow in listOf(false, true)) {
            val existing = plan(id = "plan-existing", report = report(verdict = AcousticVerdict.PASSED, defects = emptySet()))
            val state = ready(existing)
            val replacement = plan(
                id = "plan-replacement",
                overlapMs = if (mixNow) 8_000L else 16_000L,
                report = report(),
            )
            val (upgraded, _) = MixMachine.reduce(
                state,
                MixEvent.PlanUpgradeReady(existing.planId, replacement, generation,
                    usedNoStemVariant = false, userRequested = true, mixNow = mixNow),
                config,
            )
            assertEquals(replacement, assertIs<MixState.Ready>(upgraded).plan, "mixNow=$mixNow")

            val unsafe = replacement.copy(
                planId = "plan-unsafe",
                acousticVerification = report(defects = setOf(AcousticHardDefect.CLIPPING)),
            )
            val (kept, _) = MixMachine.reduce(
                state,
                MixEvent.PlanUpgradeReady(existing.planId, unsafe, generation,
                    usedNoStemVariant = false, userRequested = true, mixNow = mixNow),
                config,
            )
            assertEquals(state, kept, "unsafe user-requested upgrade mixNow=$mixNow")
        }
    }

    @Test
    fun measuredUnsafeOutputRemainsRefused() {
        val refused = listOf(
            report(defects = setOf(AcousticHardDefect.NON_FINITE_PCM)),
            report(defects = setOf(AcousticHardDefect.CLIPPING)),
        )
        for (candidateReport in refused) {
            val candidate = plan(id = "plan-refused", report = candidateReport)
            val (prepState, prepEffects) = MixMachine.reduce(
                preparing(candidate),
                MixEvent.RendererPrepared(candidate.planId, generation, usedNoStemVariant = true, verifiedPlan = candidate),
                config,
            )
            assertIs<MixState.Preparing>(prepState, "renderer admitted ${candidateReport?.verdict}/${candidateReport?.source}")
            assertTrue(prepEffects.isEmpty())

            val existing = plan(id = "plan-existing", report = report(verdict = AcousticVerdict.PASSED, defects = emptySet()))
            val (readyState, readyEffects) = MixMachine.reduce(
                ready(existing),
                MixEvent.PlanUpgradeReady(existing.planId, candidate, generation,
                    usedNoStemVariant = false, userRequested = true),
                config,
            )
            assertEquals(existing, assertIs<MixState.Ready>(readyState).plan)
            assertTrue(readyEffects.isEmpty())
        }
    }

    @Test
    fun nativeProbeWithNoMeasuredWindowsStillPromotesAndFires() {
        val noProbe = report(verdict = AcousticVerdict.NO_PROBE)
        assertEquals(AcousticProbeSource.NATIVE_PCM, noProbe.source)
        assertTrue(NativeSessionAdmissionDecision.of(noProbe).admitted)

        val verified = plan(id = "plan-no-probe", report = noProbe)
        val (readyState, readyEffects) = MixMachine.reduce(
            preparing(verified),
            MixEvent.RendererPrepared(verified.planId, generation, usedNoStemVariant = true, verifiedPlan = verified),
            config,
        )
        val ready = assertIs<MixState.Ready>(readyState, "an unmeasured native probe must not veto the session")
        assertEquals(AcousticVerdict.NO_PROBE, ready.plan.acousticVerification?.verdict)
        assertTrue(readyEffects.none { it is MixEffect.CancelPrepare })

        val (armedState, armedEffects) = MixMachine.reduce(
            ready,
            MixEvent.Tick(positionMs = commitAtMs, isPlaying = true, elapsedMs = 20_000L),
            config,
        )
        assertIs<MixState.Armed>(armedState)
        assertEquals(1, armedEffects.count { it is MixEffect.Arm })

        val (runningState, fireEffects) = MixMachine.reduce(
            armedState,
            MixEvent.Tick(positionMs = frozenExitMs, isPlaying = true, elapsedMs = 30_000L),
            config,
        )
        assertIs<MixState.Running>(runningState)
        assertEquals(1, fireEffects.count { it is MixEffect.Start })
    }

    @Test
    fun stalePlanGenerationAndTrackIdentityStayInert() {
        val measured = report()
        val base = plan(report = measured)
        val variants = listOf(
            base.copy(planId = "plan-other"),
            base.copy(generation = generation + 1L),
            base.copy(outTrackId = "out-other"),
            base.copy(inTrackId = "in-other"),
        )
        for (verified in variants) {
            val (state, effects) = MixMachine.reduce(
                preparing(base),
                MixEvent.RendererPrepared(base.planId, generation, usedNoStemVariant = true, verifiedPlan = verified),
                config,
            )
            assertIs<MixState.Preparing>(state, "stale identity ${verified.planId}/${verified.generation}")
            assertTrue(effects.isEmpty())
        }

        val existing = plan(id = "plan-existing", report = report(verdict = AcousticVerdict.PASSED, defects = emptySet()))
        for (staleUpgrade in listOf(
            base.copy(planId = "plan-stale-generation", generation = generation + 1L),
            base.copy(planId = "plan-stale-out", outTrackId = "out-other"),
            base.copy(planId = "plan-stale-in", inTrackId = "in-other"),
        )) {
            val (readyState, _) = MixMachine.reduce(
                ready(existing),
                MixEvent.PlanUpgradeReady(existing.planId, staleUpgrade, generation,
                    usedNoStemVariant = false, userRequested = true),
                config,
            )
            assertEquals(existing, assertIs<MixState.Ready>(readyState).plan)
        }
    }

    @Test
    fun reportlessLegacyAndNonUserRequestedUpgradesKeepTheirExistingPaths() {
        val legacyPlan = plan(id = "plan-legacy")
        val (legacyReady, _) = MixMachine.reduce(
            preparing(legacyPlan),
            MixEvent.RendererPrepared(legacyPlan.planId, generation, usedNoStemVariant = true, verifiedPlan = null),
            config,
        )
        assertIs<MixState.Ready>(legacyReady)

        val existing = plan(id = "plan-existing", report = report(verdict = AcousticVerdict.PASSED, defects = emptySet()))
        val replacement = plan(id = "plan-non-user", report = null)
        val (upgraded, _) = MixMachine.reduce(
            ready(existing),
            MixEvent.PlanUpgradeReady(existing.planId, replacement, generation, usedNoStemVariant = false, userRequested = false),
            config,
        )
        assertEquals(replacement, assertIs<MixState.Ready>(upgraded).plan)
    }
}
