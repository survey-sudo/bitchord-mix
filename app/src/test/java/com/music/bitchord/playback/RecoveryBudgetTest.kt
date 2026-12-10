package com.music.bitchord.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class RecoveryBudgetTest {

    /** PlaybackService gives up on attempt MAX_RECOVERIES + 1 = 3. */
    private val givingUpAttempt = 3

    @Test
    fun `a failure that repeats in place exhausts the budget`() {
        val budget = RecoveryBudget()
        assertEquals(1, budget.record("a", 53_898))
        assertEquals(2, budget.record("a", 53_898))
        assertEquals(givingUpAttempt, budget.record("a", 53_898))
    }

    @Test
    fun `a retry that stalls again a few seconds on is still the same failure`() {
        val budget = RecoveryBudget()
        assertEquals(1, budget.record("a", 10_000))
        assertEquals(2, budget.record("a", 10_000 + RecoveryBudget.PROGRESS_REFILLS_MS - 1))
        assertEquals(givingUpAttempt, budget.record("a", 10_000 + RecoveryBudget.PROGRESS_REFILLS_MS - 1))
    }

    /**
     * Phone session 2026-12-10, one track: stuck-player failures at 53.9 s, 114.7 s
     * and 176.6 s, each recovered and then played on for a minute or more. The
     * third used to hit the give-up and leave the player in STATE_IDLE.
     */
    @Test
    fun `a track that plays on for a minute after each recovery is never given up on`() {
        val budget = RecoveryBudget()
        assertEquals(1, budget.record("b", 53_898))
        assertEquals(1, budget.record("b", 114_738))
        assertEquals(1, budget.record("b", 176_576))
    }

    @Test
    fun `progress refills the budget only once it has been spent`() {
        val budget = RecoveryBudget()
        assertEquals(1, budget.record("a", 5_000))
        assertEquals(2, budget.record("a", 5_000))
        assertEquals(1, budget.record("a", 5_000 + RecoveryBudget.PROGRESS_REFILLS_MS))
        assertEquals(2, budget.record("a", 5_000 + RecoveryBudget.PROGRESS_REFILLS_MS))
    }

    @Test
    fun `tracks are counted separately`() {
        val budget = RecoveryBudget()
        assertEquals(1, budget.record("a", 1_000))
        assertEquals(2, budget.record("a", 1_000))
        assertEquals(1, budget.record("b", 1_000))
    }

    @Test
    fun `remove and clear forget the failure position as well as the count`() {
        val budget = RecoveryBudget()
        budget.record("a", 1_000)
        budget.record("b", 1_000)
        budget.remove("a")
        assertEquals(1, budget.record("a", 1_000))
        assertEquals(2, budget.record("b", 1_000))
        budget.clear()
        assertEquals(1, budget.record("a", 1_000))
        assertEquals(1, budget.record("b", 1_000))
    }
}
