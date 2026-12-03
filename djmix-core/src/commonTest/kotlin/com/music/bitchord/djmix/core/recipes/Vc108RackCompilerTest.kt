package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.StemRegionRef
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Vc108RackCompilerTest {
    @Test
    fun gracefulVocalReleaseCompilesWithTwoStemAndSplitTimeline() {
        for (loop in listOf(false, true)) {
            val fixture = CanonicalFixture(outLoop = loop)
            val recipe = assertNotNull(RecipeRegistry.builtIn(if (loop) "F_LOOP_CARRY" else "C4"))
            val out = fixture.region(DeckTarget.OUT)
            val stems = listOf(StemKind.VOCALS, StemKind.OTHER).map { kind ->
                StemRegionRef(out.deck, kind, out.trackId, out.startMs, out.endMs, sampleRateHz = fixture.sr)
            }
            val finish = 7_100L
            val move = if (loop) DjTechnique.SPLIT_TIMELINE_LOOP_CARRY else DjTechnique.GRACEFUL_RELEASE_V2
            val plan = fixture.plan(recipe).copy(choreography = Vc108Choreography(move,
                vocalFinishOffsetMs = finish, requiresVocalStem = true))
            val result = RecipeInterpreter.compileFrozen(recipe, plan, fixture.geometry, out,
                fixture.region(DeckTarget.IN), stems)
            val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(result, "$move: $result").value
            val rack = assertNotNull(script.vc108Rack)
            assertNull(script.vc105Rack)
            assertEquals(finish * fixture.sr / 1000, rack.vocalReleaseEndFrame)
            assertEquals(move, script.archetypeTechnique)
            assertTrue(rack.outgoing.echoReturn > 0f)
            assertEquals(loop, script.renderGeometry!!.out.loopEndFrame > script.renderGeometry.out.loopStartFrame)
            assertTrue(script.envelopes.none { it.deck == DeckTarget.OUT && it.kind == EnvelopeKind.STEM_VOCALS })
        }
    }

    @Test
    fun tempoBridgeFreezesOutgoingRateAndNativeIncomingRateBeforeCompilation() {
        val fixture = CanonicalFixture(release = 32.0, hold = 12.0)
        val recipe = assertNotNull(RecipeRegistry.builtIn("S4"))
        val plan = fixture.plan(recipe).copy(choreography = Vc108Choreography(DjTechnique.POLYRHYTHMIC_ECHO_LOCK,
            approachSeconds = 12.0, outgoingRate = 84.0 / 86.0, echoBeats = .75f,
            beatMatched = true, harmonicWash = true))
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(recipe, plan, geometry,
            fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry))).value
        val rack = assertNotNull(script.vc108Rack)
        assertEquals(.75f, rack.outgoing.echoBeats)
        assertTrue(rack.truePeakLimiter)
        val ramp = assertNotNull(rack.outgoing.tempoRamp)
        assertEquals(0L, ramp.startFrame)
        assertEquals(12L * fixture.sr, ramp.endFrame)
        val incoming = geometry.inbound
        assertEquals(incoming.knotPositions.first(), incoming.knotPositions[1])
        assertEquals(incoming.knotFrames.last() - ramp.endFrame,
            incoming.knotPositions.last() - incoming.knotPositions.first(), .0001)
        val rampKnot = geometry.out.knotFrames.indexOf(ramp.endFrame.toDouble())
        val atRampEnd = geometry.out.knotPositions[rampKnot]
        assertEquals(geometry.out.knotPositions.first() + ramp.endFrame * (1 + 84.0 / 86.0) / 2,
            atRampEnd, .0001)
        assertEquals(84.0 / 86.0, (geometry.out.knotPositions.last() - atRampEnd) /
            (geometry.out.knotFrames.last() - ramp.endFrame), .0001)
    }
}
