package com.music.bitchord.djmix.core.contracts

import com.music.bitchord.djmix.core.recipes.CanonicalFixture
import com.music.bitchord.djmix.core.recipes.RecipeInterpreter
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import kotlinx.serialization.json.Json
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TerminalHandoffStateTest {
    private val json = Json { encodeDefaults = true }

    @Test
    fun rankedPlansAndBareScriptsLeaveTheHandoffUnsetAndUnencoded() {
        val plan = TransitionPlanV1(
            planId = "ranked", generation = 1, outTrackId = "a", inTrackId = "b", djLevel = DjLevel.SUBTLE,
            geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 1_000, frozenEntryMs = 0,
            swapDownbeatMs = 5_000, overlapDurationMs = 8_000, barDurationMs = 2_000,
            recipeId = "S1", recipeName = "Smooth blend",
        )
        val script = TransitionScriptV1(
            planId = plan.planId, generation = 1,
            outRegion = AudioRegionRef(DeckTarget.OUT, "a", 0, 1_000),
            inRegion = AudioRegionRef(DeckTarget.IN, "b", 0, 1_000),
        )
        assertNull(plan.terminalHandoff)
        assertNull(script.terminalHandoff)
        assertFalse(json.encodeToString(TransitionPlanV1.serializer(), plan).contains("terminalHandoff"))
        assertFalse(json.encodeToString(TransitionScriptV1.serializer(), script).contains("terminalHandoff"))
        val restored = json.decodeFromString(TransitionPlanV1.serializer(), json.encodeToString(TransitionPlanV1.serializer(), plan))
        assertNull(restored.terminalHandoff)
    }

    @Test
    fun chainedTransitionsAbutOnTheIncomingSourceFrame() {
        val sr = 48_000
        val handoverSec = 8.0
        val ab = geometry(
            out = deck(regionStartSec = 10.0, seconds = 10.0, stopSec = 9.0, runOn = false, fade = null),
            inbound = deck(regionStartSec = 24.0, seconds = handoverSec, stopSec = handoverSec + 1.0, runOn = true, fade = 32.0),
            handoverSec = handoverSec, handoverTrackSec = 32.0, incomingStartSec = 0.0, incomingStartTrackSec = 24.0,
        )
        val abState = TerminalHandoffState.fromGeometry(ab, sr)
        assertEquals((32.0 * sr).roundToLong(), abState.firstStillPlayableInFrame)
        assertEquals(abState.inConsumedEndFrame, abState.firstStillPlayableInFrame)
        assertEquals((handoverSec * sr).roundToLong(), abState.handoverRenderFrame)
        assertTrue(abState.outConsumedEndFrame > abState.outConsumedStartFrame)
        assertEquals(TerminalHandoffState.fromGeometry(ab, sr), abState)

        val bc = geometry(
            out = deck(regionStartSec = 32.0, seconds = 4.0, stopSec = 4.0, runOn = false, fade = null),
            inbound = deck(regionStartSec = 0.0, seconds = 4.0, stopSec = 5.0, runOn = true, fade = 4.0),
            handoverSec = 4.0, handoverTrackSec = 4.0, incomingStartSec = 0.0, incomingStartTrackSec = 0.0,
        )
        val bcState = TerminalHandoffState.fromGeometry(bc, sr)
        assertEquals(abState.firstStillPlayableInFrame, bcState.outConsumedStartFrame)
        assertEquals(abState.inConsumedEndFrame, bcState.outConsumedStartFrame)
        assertTrue(bcState.outConsumedEndFrame > bcState.outConsumedStartFrame)
        assertTrue(bcState.inConsumedEndFrame > bcState.inConsumedStartFrame)
    }

    @Test
    fun canonicalCompilationStampsTheScriptWithoutChangingGeometry() {
        val fixture = CanonicalFixture()
        val move = DjTechnique.STEM_MASHUP_VOCAL_OVER
        val recipe = requireNotNull(RecipeRegistry.builtIn(move.trueDjRecipeId))
        val plan = fixture.plan(recipe, DjLevel.FESTIVAL).copy(
            recipeParams = mapOf("clubEngine" to 1.0),
            choreography = Vc108Choreography(move),
        )
        assertNull(plan.terminalHandoff)
        val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, fixture.geometry, fixture.sr)
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(RecipeInterpreter.compileFrozen(
            recipe, plan, geometry, fixture.region(DeckTarget.OUT, geometry), fixture.region(DeckTarget.IN, geometry),
            useNoStemVariant = true,
        )).value
        assertEquals(geometry, script.renderGeometry)
        assertEquals(TerminalHandoffState.fromGeometry(geometry, fixture.sr), script.terminalHandoff)
        val encoded = json.encodeToString(TransitionScriptV1.serializer(), script)
        assertTrue(encoded.contains("terminalHandoff"))
        assertEquals(script.terminalHandoff, json.decodeFromString(TransitionScriptV1.serializer(), encoded).terminalHandoff)
    }

    private fun deck(
        regionStartSec: Double, seconds: Double, stopSec: Double, runOn: Boolean, fade: Double?,
    ): DeckRenderSetupV1 {
        val sr = 48_000.0
        return DeckRenderSetupV1(
            regionStartSec = regionStartSec, frameCount = (seconds * sr).roundToLong().toInt() + 48_000,
            loopStartFrame = 0, loopEndFrame = 0, releaseAtFrame = null,
            knotFrames = listOf(0.0, seconds * sr), knotPositions = listOf(0.0, seconds * sr),
            runOn = runOn, stopAtMixSec = stopSec, prerollSec = 0.4, levelGain = 1f, fadeOutTrackSec = fade,
        )
    }

    private fun geometry(
        out: DeckRenderSetupV1, inbound: DeckRenderSetupV1, handoverSec: Double, handoverTrackSec: Double,
        incomingStartSec: Double, incomingStartTrackSec: Double,
    ) = RenderGeometryV1(
        out = out, inbound = inbound, handoverMixSec = handoverSec, handoverTrackSec = handoverTrackSec,
        incomingStartMixSec = incomingStartSec, incomingStartTrackSec = incomingStartTrackSec, highQuality = true,
    )
}
