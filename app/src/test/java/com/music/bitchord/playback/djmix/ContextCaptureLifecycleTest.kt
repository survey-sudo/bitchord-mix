package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.learning.*
import com.music.bitchord.playback.djmix.diagnostics.FlagsSnapshot
import com.music.bitchord.playback.djmix.store.TransitionRecord
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ContextCaptureLifecycleTest {
    private class Persistence : TastePersistence {
        var weights = mapOf("C2" to .30, "__legacy_migration_v1_done" to 1.0)
        var profile = ContextProfile("profile", 0, 0)
        val rows = linkedMapOf<String, ContextFeedback>()
        var failReset = false
        override fun readPreferences() = weights
        override fun replacePreferences(weights: Map<String, Double>): Boolean { this.weights = weights; return true }
        override fun resetPreferences(): Boolean {
            if (failReset) return false
            weights = weights.filterKeys { it == "__legacy_migration_v1_done" }; rows.clear()
            profile = profile.copy(resetEpoch = profile.resetEpoch + 1); return true
        }
        override fun readTransition(recordId: Long) = TransitionRecord(recordId, "a", "b", "plan", "C2", "CLUB", "native", "{\"generation\":1}", "DONE", 0, 100)
        override fun updateRating(recordId: Long, rating: Int) = true
        override fun contextProfile() = profile
        override fun contextRows(profile: ContextProfile, nowMs: Long) = rows.values.filter { it.compatible(profile, nowMs) }
        override fun putContext(row: ContextFeedback): Boolean { rows[row.transitionKey] = row; return true }
    }
    private class Journal : TasteResetJournal {
        var value = false
        override fun pending() = value
        override fun markPending(): Boolean { value = true; return true }
        override fun clear(): Boolean { value = false; return true }
    }
    private fun owner(p: Persistence, origin: FeedbackOrigin = FeedbackOrigin.PRODUCTION, journal: Journal? = null) = DjmixServices(
        p, feedbackOrigin = origin, feedbackClock = { 1000L }, resetJournal = journal, logger = { _, _ -> })
    private fun context() : RetainedMixContext {
        val plan = TransitionPlanV1(planId = "plan", generation = 1, outTrackId = "a", inTrackId = "b", djLevel = DjLevel.CLUB,
            geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 10000, frozenEntryMs = 2000, swapDownbeatMs = 12000,
            overlapDurationMs = 4000, barDurationMs = 2000, recipeId = "C2", recipeName = "Frozen")
        return RetainedMixContext("plan", 1, "a", "b", plan, playerEpoch = 0, recordId = 7, flagsSnapshot = FlagsSnapshot.defaults())
    }
    @Test fun staleC2ProfileHydratesForDiagnosticsButCannotReachRankingOrReceiveNewRecipeVotes() = runBlocking {
        val p = Persistence(); val o = owner(p)
        try {
            o.hydrateAsync().await(); assertTrue(o.plannerWeights().isEmpty())
            assertEquals(.30, o.tasteSnapshot().recipeWeights["C2"]!!, 0.0)
            repeat(6) { assertFalse(o.recordTasteSignal(TasteSignal.ExplicitThumbsUp, "C2")) }
            o.persistTasteStateAsync(mapOf("C2" to -.3)); o.flushAsync().await()
            assertEquals(.30, p.weights["C2"]!!, 0.0)
        } finally { o.close(); o.awaitClosed() }
    }
    @Test fun frozenContextAndRepeatedThumbsAreOneCaptureNotTechniqueLearning() = runBlocking {
        val p = Persistence(); val o = owner(p)
        try {
            o.hydrateAsync().await(); assertTrue(o.retainActiveMix(context(), 0)); o.flushAsync().await()
            repeat(6) { assertTrue(o.recordExplicitRating(ExplicitRatingIdentity(7, "plan", 1, "C2"), true).await()) }
            o.flushAsync().await(); assertEquals(1, p.rows.size)
            val row = p.rows.values.single()
            assertEquals(1, row.outcome.explicit); assertTrue(row.diagnosticOnly)
            assertFalse(row.context.complete()); assertEquals("plan", row.planId)
            assertTrue(row.frozenPlanJson.contains("10000")); assertEquals(.3, p.weights["C2"]!!, 0.0)
        } finally { o.close(); o.awaitClosed() }
    }
    @Test fun resetClearsBothStoresKeepsMarkerAndOldRetainedFeedbackCannotResurrect() = runBlocking {
        val p = Persistence(); val o = owner(p)
        try {
            o.hydrateAsync().await(); o.retainActiveMix(context(), 0); o.flushAsync().await(); assertEquals(1, p.rows.size)
            assertTrue(o.resetLearnedPreferences().await()); assertTrue(p.rows.isEmpty())
            assertEquals(setOf("__legacy_migration_v1_done"), p.weights.keys); assertEquals(1L, p.profile.resetEpoch)
            assertTrue(o.recordExplicitRating(ExplicitRatingIdentity(7, "plan", 1, "C2"), false).await())
            o.retainCompletedMix(context(), 0)
            o.flushAsync().await(); assertTrue(p.rows.isEmpty()); assertTrue(o.plannerWeights().isEmpty())
        } finally { o.close(); o.awaitClosed() }
    }
    @Test fun failedResetStaysNeutralAcrossRestartUntilAtomicRetrySucceeds() = runBlocking {
        val p = Persistence(); val j = Journal(); p.failReset = true
        val first = owner(p, journal = j)
        first.hydrateAsync().await(); assertFalse(first.resetLearnedPreferences().await()); assertTrue(j.value)
        first.close(); first.awaitClosed()
        val restarted = owner(p, journal = j)
        try {
            restarted.hydrateAsync().await(); assertTrue(restarted.plannerWeights().isEmpty())
            restarted.retainActiveMix(context(), 0); restarted.flushAsync().await(); assertTrue(p.rows.isEmpty())
            p.failReset = false; assertTrue(restarted.resetLearnedPreferences().await()); assertFalse(j.value)
        } finally { restarted.close(); restarted.awaitClosed() }
    }
    @Test fun actualMemoryFallbackClearsSessionButKeepsResetPendingUntilDurableReopen() = runBlocking {
        // Same production class and unavailable-DB/reopen sequence as ResetFallbackProbe.kt.
        val fallback = Class.forName("com.music.bitchord.playback.djmix.InMemoryTastePersistence")
            .getDeclaredConstructor().apply { isAccessible = true }.newInstance() as TastePersistence
        fallback.replacePreferences(mapOf("C2" to .30))
        val journal = Journal()
        val durable = Persistence()
        val first = DjmixServices(fallback, resetJournal = journal, logger = { _, _ -> })
        try {
            assertEquals(HydrationState.Ready, first.hydrateAsync().await())
            assertEquals(.30, first.tasteSnapshot().recipeWeights["C2"]!!, 0.0)
            assertFalse(first.resetLearnedPreferences().await())
            assertTrue(journal.value)
            assertTrue(fallback.readPreferences().isEmpty())
            assertTrue(first.tasteSnapshot().recipeWeights.isEmpty())
            assertTrue(first.plannerWeights().isEmpty())
            assertEquals(.30, durable.weights["C2"]!!, 0.0) // Unavailable disk was not changed.
        } finally { first.close(); first.awaitClosed() }

        val stillUnavailable = DjmixServices(fallback, resetJournal = journal, logger = { _, _ -> })
        try {
            assertEquals(HydrationState.Ready, stillUnavailable.hydrateAsync().await())
            assertTrue(journal.value) // Startup fallback recovery must not clear it either.
            assertTrue(stillUnavailable.tasteSnapshot().recipeWeights.isEmpty())
        } finally { stillUnavailable.close(); stillUnavailable.awaitClosed() }

        val reopened = owner(durable, journal = journal)
        try {
            assertEquals(HydrationState.Ready, reopened.hydrateAsync().await())
            assertFalse(journal.value)
            assertEquals(setOf("__legacy_migration_v1_done"), durable.weights.keys)
            assertEquals(1L, durable.profile.resetEpoch)
            assertTrue(durable.rows.isEmpty())
            assertTrue(reopened.tasteSnapshot().recipeWeights.isEmpty())
        } finally { reopened.close(); reopened.awaitClosed() }
    }
    @Test fun toggleEdgesInvalidateQueuedAndPreToggleContexts() = runBlocking {
        val p = Persistence(); val o = owner(p)
        try {
            o.hydrateAsync().await(); val before = o.currentTasteEpoch()
            o.retainActiveMix(context(), 0); o.flushAsync().await(); p.rows.clear()
            o.setUserLearningEnabled(false); o.setUserLearningEnabled(true)
            assertTrue(o.currentTasteEpoch() > before)
            o.retainCompletedMix(context(), 0); o.flushAsync().await(); assertTrue(p.rows.isEmpty())
        } finally { o.close(); o.awaitClosed() }
    }
    @Test fun testOriginDisabledCaptureAndStalePlayerNeverEnterProductionStore() = runBlocking {
        val p = Persistence()
        for (origin in listOf(FeedbackOrigin.TEST, FeedbackOrigin.AUDITION, FeedbackOrigin.UNKNOWN, FeedbackOrigin.PRODUCTION)) {
            val o = owner(p, origin)
            try {
                o.hydrateAsync().await()
                if (origin == FeedbackOrigin.PRODUCTION) o.setUserLearningEnabled(false)
                o.retainActiveMix(context(), 0); o.flushAsync().await(); assertTrue(p.rows.isEmpty())
                o.setUserLearningEnabled(true); o.beginPlayerEpoch()
                assertFalse(o.retainActiveMix(context(), 0)); o.flushAsync().await(); assertTrue(p.rows.isEmpty())
            } finally { o.close(); o.awaitClosed() }
        }
    }
}
