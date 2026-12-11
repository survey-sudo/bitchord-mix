package com.music.bitchord.djmix.core.learning

import kotlin.test.*

class ContextPersonalizerTest {
    private val now = 1_000_000L
    private val profile = ContextProfile("production", 0, 2)
    private fun context(positive: Boolean = false) = TransitionContext(
        categories = TransitionContext.CATEGORIES.associateWith { if (positive) "clean" else "cut" },
        values = TransitionContext.CALIPERS.mapValues { ContextValue(0.0, .95, "measured", true) })
    private fun candidate(id: String, score: Double, positive: Boolean = false) = ContextPersonalizer.Candidate(
        id, score, context(positive), 10.0, 10.0, "measured")
    private fun rows(n: Int = 12, positive: Boolean = false) = (0 until n).map { i -> ContextFeedback(
        profileId = profile.profileId, resetEpoch = 2, transitionKey = "$positive-$i", sessionId = "session-${i % 3}",
        origin = FeedbackOrigin.PRODUCTION, createdAtMs = 100, pairKey = "pair-${i % 4}",
        planId = "past-$positive-$i", generation = i.toLong(), playerEpoch = 1, recipeId = "other-recipe",
        outFingerprint = "source-a", inFingerprint = "source-b", energy = 55, route = "native",
        context = context(positive), executedFrozenMove = true, diagnosticOnly = false,
        frozenPlanJson = "{}", frozenScriptJson = "{}", outcome = ContextOutcome(explicit = if (positive) 1 else -1)) }
    private val neutral get() = listOf(candidate("a", .5), candidate("b", .496, true), candidate("outside", .48, true))
    private fun run(candidates: List<ContextPersonalizer.Candidate> = neutral, evidence: List<ContextFeedback> = rows() + rows(positive = true), enabled: Boolean = true) =
        ContextPersonalizer.personalize(candidates, evidence, profile, now, enabled)

    @Test fun sixThumbsAndOneThousandDuplicateTapsAbstain() {
        for (data in listOf(rows(6, true), List(1000) { rows(1, true).single() })) {
            val result = run(evidence = data)
            assertEquals("sparse", result.reason); assertEquals(neutral, result.ranking)
            assertTrue(result.taste.values.all { it == 0.0 })
        }
    }
    @Test fun aliasKeysCannotMultiplyOneExecutedTransition() {
        val one = rows(1, true).single()
        val aliases = (0..999).map { one.copy(transitionKey = "alias-$it", recipeId = "recipe-$it") }
        assertEquals("sparse", run(evidence = aliases).reason)
    }
    @Test fun supportedContextOnlyReordersBandAndCapsBothSigns() {
        val result = run()
        assertEquals("applied", result.reason); assertEquals(listOf("b", "a", "outside"), result.ranking.map { it.id })
        assertEquals(-.005, result.taste["a"]); assertEquals(.005, result.taste["b"]); assertEquals(0.0, result.taste["outside"])
    }
    @Test fun bandBoundaryIsInclusiveAndNeverChains() {
        val result = run(listOf(candidate("a", 0.0), candidate("edge", -.010, true), candidate("past", -.010001, true), candidate("chain", -.019, true)))
        assertEquals(listOf("a", "edge"), result.bandIds)
        assertTrue(result.taste.values.all { it == 0.0 }) // at max opposing caps only a tie, so abstain
    }
    @Test fun zeroOrDisabledDataIsIdentityIncludingListObject() {
        val input = neutral
        for (result in listOf(run(input, emptyList()), run(input, enabled = false))) {
            assertSame(input, result.ranking); assertTrue(result.taste.values.all { it == 0.0 })
        }
    }
    @Test fun transfersAcrossPairAndRecipeButNotDifferentContext() {
        assertEquals("applied", run(evidence = (rows() + rows(positive = true)).map { it.copy(recipeId = "C2") }).reason)
        for (category in TransitionContext.CATEGORIES) {
            val changed = neutral[1].copy(context = context(true).copy(categories = context(true).categories + (category to "different")))
            assertEquals("sparse", run(listOf(neutral[0], changed)).reason)
        }
        for ((key, caliper) in TransitionContext.CALIPERS) {
            val changed = neutral[1].copy(context = context(true).copy(values = context(true).values + (key to ContextValue(caliper * 1.001, .95, "measured", true))))
            assertEquals("sparse", run(listOf(neutral[0], changed)).reason)
        }
    }
    @Test fun caliperEdgeAndMeanDistanceAreBounded() {
        val c = context()
        assertTrue(c.matches(c.copy(values = c.values + ("deltaLu" to ContextValue(1.0, .95, "measured", true)))))
        assertFalse(c.matches(c.copy(values = c.values.mapValues { (key, _) -> ContextValue(TransitionContext.CALIPERS.getValue(key), .95, "measured", true) })))
    }
    @Test fun confidenceCoverageMissingOrDifferentSourceAbstains() {
        for (v in listOf(ContextValue(0.0, .69, "measured", true), ContextValue(0.0, .95, "measured", false), ContextValue(Double.NaN, .95, "measured", true))) {
            val c = neutral[1].copy(context = context(true).copy(values = context(true).values + ("deltaLu" to v)))
            assertEquals("unknown_context", run(listOf(neutral[0], c)).reason)
        }
        assertEquals("sparse", run(evidence = (rows() + rows(positive = true)).map { it.copy(context = it.context.copy(values = it.context.values.mapValues { (_, v) -> v.copy(source = "simulation") })) }).reason)
    }
    @Test fun contradictoryAndOverlappingIntervalsAbstain() {
        val mixed = rows().mapIndexed { i, it -> if (i % 2 == 0) it.copy(outcome = ContextOutcome(explicit = 1)) else it }
        assertEquals("contradictory", run(evidence = mixed + rows(positive = true)).reason)
        val sameSign = rows().map { it.copy(outcome = ContextOutcome(explicit = 1)) }
        assertEquals("uncertain", run(evidence = sameSign + rows(positive = true)).reason)
    }
    @Test fun implicitOnlyAndPairOrSessionConcentrationAbstains() {
        val data = rows() + rows(positive = true)
        for (evidence in listOf(data.map { it.copy(outcome = ContextOutcome(earlySkipAtMs = 110)) },
            data.map { it.copy(pairKey = "one-pair") }, data.map { it.copy(sessionId = "one-session") }))
            assertEquals("sparse", run(evidence = evidence).reason)
    }
    @Test fun invalidProvenanceNeverTransfers() {
        val data = rows() + rows(positive = true)
        for (evidence in listOf(data.map { it.copy(profileId = "other") }, data.map { it.copy(resetEpoch = 1) },
            data.map { it.copy(origin = FeedbackOrigin.TEST) }, data.map { it.copy(schema = 99) },
            data.map { it.copy(createdAtMs = -1) }, data.map { it.copy(createdAtMs = now + 1) },
            data.map { it.copy(diagnosticOnly = true) }, data.map { it.copy(executedFrozenMove = false) }))
            assertEquals("sparse", run(evidence = evidence).reason)
        assertFalse(data[0].rankable(profile, ContextFeedback.RETENTION_MS + 101))
    }
    @Test fun differentLandmarkReadinessSourceOrFailedGateCannotEnterBand() {
        for (c in listOf(neutral[1].copy(outPhraseBeat = 11.001), neutral[1].copy(inLandmarkBeat = 8.999),
            neutral[1].copy(readinessKnown = false), neutral[1].copy(sourceClass = "simulated"),
            neutral[1].copy(failedAdvisories = setOf("new_failure")), neutral[1].copy(floor = true))) {
            val result = run(listOf(neutral[0], c)); assertEquals(listOf("a"), result.bandIds)
        }
    }
    @Test fun identicalContextsCannotBecomeRecipeOrIdPreference() {
        val input = neutral.take(2).map { it.copy(context = context()) }
        assertEquals("uncertain", run(input, rows()).reason)
    }
    @Test fun explicitRetractionSupersedesImplicitAndDuplicatesReplace() {
        assertEquals(0.0, ContextOutcome(explicit = 0, earlySkipAtMs = 1).weight)
        assertEquals(1.0, ContextOutcome(explicit = 1, seekBackAtMs = 1).value)
        assertEquals(.25, ContextOutcome(earlySkipAtMs = 1, seekBackAtMs = 2).weight)
    }
}
