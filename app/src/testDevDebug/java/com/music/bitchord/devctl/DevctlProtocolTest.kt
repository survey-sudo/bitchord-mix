package com.music.bitchord.devctl

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.playback.djmix.PairPreparer
import com.music.bitchord.playback.djmix.PreparedPair
import com.music.bitchord.playback.djmix.PrepState
import com.music.bitchord.playback.djmix.TransitionPlanSelector
import com.music.bitchord.playback.loopmix.GridSource
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.loopmix.NativeRendererRetirement
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.playback.smart.choreo.DjLevel as ChoreoLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

class DevctlProtocolTest {
    @Test fun allDocumentedActionsAreAccepted() {
        for (action in DevctlRequest.ACTIONS - setOf("pair", "next", "override", "seek-before", "configure", "engine", "shuffle", "queue-remove", "queue-stream")) DevctlRequest(action).validate()
        for (query in listOf("status", "events", "capture", "fail-writer")) DevctlRequest("engine", query = query).validate()
        DevctlRequest("pair", outId = "A", inId = "B").validate()
        DevctlRequest("next", mediaId = "B").validate()
        DevctlRequest("seek-before", seconds = 5.0, planId = "p").validate()
    }

    @Test fun playerControlActionsValidateTheirArguments() {
        DevctlRequest("configure", speed = 1.25).validate()
        DevctlRequest("configure", skipSilence = true).validate()
        DevctlRequest("shuffle", shuffle = false).validate()
        DevctlRequest("queue-remove", index = 1).validate()
        DevctlRequest("queue-stream", mediaId = "dQw4w9WgXcQ").validate()
        for (mode in DevctlRequest.STREAM_MODES) DevctlRequest("queue-stream", mediaId = "dQw4w9WgXcQ", mode = mode, title = "T").validate()
        for (request in listOf(DevctlRequest("configure", speed = 0.1), DevctlRequest("configure", speed = 3.5),
            DevctlRequest("configure", speed = Double.NaN), DevctlRequest("shuffle"), DevctlRequest("queue-remove"),
            DevctlRequest("queue-remove", index = -1), DevctlRequest("queue-stream"), DevctlRequest("queue-stream", mediaId = "a b"),
            DevctlRequest("queue-stream", mediaId = "abc", mode = "front"))) {
            try { request.validate(); fail(request.toString()) } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun explicitConfigurationUsesBoundedSettingsWithoutImplicitDefaultChanges() {
        DevctlRequest("configure", automix = true, energyAuto = true).validate()
        DevctlRequest("configure", automix = false, energy = 85).validate()
        assertNull(DevctlRequest("status").automix)
        assertNull(DevctlRequest("pair", outId = "A", inId = "B").energy)
        for (request in listOf(DevctlRequest("configure"), DevctlRequest("configure", energy = 101),
            DevctlRequest("configure", energy = 40, energyAuto = true))) {
            try { request.validate(); fail(request.toString()) } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun badRequestsFailBeforeEffects() {
        for (request in listOf(DevctlRequest("unknown"), DevctlRequest("search", limit = 501),
            DevctlRequest("pair"), DevctlRequest("next"), DevctlRequest("seek", seconds = Double.NaN),
            DevctlRequest("seek-before", seconds = -1.0, planId = "p"), DevctlRequest("reset-analysis"),
            DevctlRequest("override", rank = 2), DevctlRequest("override", rank = 0, planId = "a"),
            DevctlRequest("override", rank = 2, recipe = "S1", planId = "a"))) {
            try { request.validate(); fail(request.toString()) } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun selectionNeverReordersOrRescoresThePortfolio() {
        val plans = listOf(plan("a", "S1"), plan("b", "C2"), plan("c", "S5"))
        val before = plans.toList()
        assertSame(plans[1], selectDevctlCandidate(plans, DevctlRequest("override", rank = 2, planId = "a")))
        assertSame(plans[2], selectDevctlCandidate(plans, DevctlRequest("override", recipe = "S5", planId = "a")))
        assertEquals(before, plans)
        try { selectDevctlCandidate(plans, DevctlRequest("override", recipe = "absent", planId = "a")); fail() }
        catch (_: IllegalStateException) { }
    }

    @Test fun explicitOverrideMarkerSurvivesFlagPlanSerializationWithoutChangingMusicOrScores() {
        val plan = plan("b", "C2")
        val marked = markDevctlOverride(plan, DevctlRequest("override", rank = 2, planId = "a"), 123L)
        assertEquals(plan, marked.copy(placementReasons = plan.placementReasons))
        val encoded = DevctlRequest.json.encodeToString(TransitionPlanV1.serializer(), marked)
        val decoded = DevctlRequest.json.decodeFromString(TransitionPlanV1.serializer(), encoded)
        assertEquals(marked, decoded)
        assertTrue(decoded.placementReasons.last().contains("DEVCTL_OVERRIDE adb rank=2 at=123 originalPlan=a rankingUnchanged=true"))
    }

    @Test fun repeatedOverridesReusePrewarmedSessionsAndRetireEveryDisplacedHandle() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val preparer = PairPreparer(scope = scope, analysisFor = { error("A prewarmed override must not analyze") }, analysisUpdates = MutableSharedFlow(),
            planSelector = TransitionPlanSelector { error("A prewarmed override must not plan") },
            decodeRegion = { _, _, _, _ -> error("A prewarmed override must not decode") },
            separateStems = { _, _, _, _, _, _ -> error("A prewarmed override must not separate") },
            mainDispatcher = Dispatchers.Unconfined)
        val sessions = mutableListOf<LoopMixSession>()
        val lifetimes = mutableListOf<com.music.bitchord.playback.loopmix.NativeRendererLifetime>()
        val loop = LoopMix.Plan(
            out = LoopMix.Pick(100.0, 108.0, 4, .5, 120.0, 0.0, LoopMix.Check.MASK),
            inn = LoopMix.Pick(0.0, 8.0, 4, .5, 120.0, 0.0, LoopMix.Check.MASK),
            fold = 1.0, enterBars = 4, rampBars = 4, exitBars = 4, totalBars = 12,
        )
        fun warmed(id: String): PreparedPair {
            val lifetime = NativeRendererRetirement.create({ (lifetimes.size + 1).toLong() }, {})
            lifetimes += lifetime
            assertTrue("retirement registry capacity must remain available", lifetime.isOpen)
            val renderer = LoopMixRenderer(48_000, null, lifetime)
            val clock = LoopMix.Clock(loop)
            val ctor = LoopMixSession::class.java.declaredConstructors.single { it.parameterCount == 18 }.apply { isAccessible = true }
            val session = ctor.newInstance(loop, clock, "A", "B", renderer, 48_000, clock.elementTrackTime,
                null, null, GridSource.UNKNOWN, GridSource.UNKNOWN, "v2-native", 1L, id, null, null, false, 1f) as LoopMixSession
            sessions += session
            val plan = plan(id, "S1")
            session.acousticVerifiedPlan = plan
            return PreparedPair(outId = "A", inId = "B", djLevel = ChoreoLevel.CLUB, state = PrepState.PREPARED,
                plan = loop, generation = 1L, transitionPlanV1 = plan, preparedSession = session, mixEnergy = plan.mixEnergy)
        }
        fun field(name: String) = PairPreparer::class.java.getDeclaredField(name).apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val cache = field("verifiedPortfolio").get(preparer) as MutableMap<String, PreparedPair>
        @Suppress("UNCHECKED_CAST")
        val state = field("_state").get(preparer) as MutableStateFlow<PreparedPair?>
        (field("generation").get(preparer) as AtomicLong).set(1L)
        try {
            val a = warmed("a"); val b = warmed("b")
            state.value = a; cache["a"] = a; cache["b"] = b
            // Refusal must neither close nor claim the cache's borrowed renderer.
            try {
                promoteDevctlCandidate(preparer, a, b.transitionPlanV1!!, 1, DevctlRequest("override", rank = 2, planId = "a")) { false }
                fail("cancelled override accepted")
            } catch (_: IllegalStateException) { }
            assertTrue(b.preparedSession!!.isStillPrepared)
            assertSame(b.transitionPlanV1, b.preparedSession.acousticVerifiedPlan)
            repeat(16) {
                val current = requireNotNull(state.value)
                val currentPlan = requireNotNull(current.transitionPlanV1)
                val target = if (currentPlan.planId == "a") "b" else "a"
                val cached = requireNotNull(cache[target])
                promoteDevctlCandidate(preparer, current, cached.transitionPlanV1!!, 1,
                    DevctlRequest("override", rank = 2, planId = currentPlan.planId)) { true }
                assertSame("override must reuse the warmed renderer", cached.preparedSession, state.value!!.preparedSession)
                assertEquals("no extra renderer built on cache hit", 2, sessions.size)
            }
            // A forced rebuild for the same plan must retire the displaced cached handle.
            repeat(8) {
                val current = requireNotNull(state.value)
                val target = if (current.transitionPlanV1!!.planId == "a") "b" else "a"
                val displaced = requireNotNull(cache[target]).preparedSession!!
                assertTrue(preparer.promotePortfolioCandidate(current, warmed(target), 1))
                assertFalse("displaced renderer left open", displaced.renderer.isValid)
            }
            preparer.release()
            assertTrue("no unretired native handles after teardown", lifetimes.none { it.isOpen })
        } finally {
            preparer.release()
            sessions.forEach { it.close() }
            scope.cancel()
        }
    }

    private fun plan(id: String, recipe: String) = TransitionPlanV1(
        planId = id, generation = 1, outTrackId = "A", inTrackId = "B", djLevel = DjLevel.CLUB,
        geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 100000, frozenEntryMs = 0,
        swapDownbeatMs = 104000, overlapDurationMs = 8000, barDurationMs = 2000,
        recipeId = recipe, recipeName = recipe, topScores = listOf(CandidateScoreSummary(recipe, recipe, .7, parts = mapOf("fit" to .7))),
    )
}
