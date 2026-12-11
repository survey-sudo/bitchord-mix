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

    @Test
    fun loopedOutgoingDeckMapsToPhysicalSourceFramesWithinRegion() {
        val sr = 48_000
        val regionStartSec = 100.0
        val loopStart = 897_600L
        val loopEnd = 1_021_200L
        val releaseAt = 2_751_600.0
        val regionFrameCount = 2_200_000
        // Unwrapped position advances past releaseAt to 3_624_583; physical = loopEnd + (3_624_583 - releaseAt) = 1_894_183.
        val out = DeckRenderSetupV1(
            regionStartSec = regionStartSec,
            frameCount = regionFrameCount,
            loopStartFrame = loopStart,
            loopEndFrame = loopEnd,
            releaseAtFrame = releaseAt,
            knotFrames = listOf(0.0, 3_624_583.0),
            knotPositions = listOf(0.0, 3_624_583.0),
            runOn = false,
            stopAtMixSec = 3_624_583.0 / sr,
            prerollSec = 0.4,
            levelGain = 1f,
            fadeOutTrackSec = null,
        )
        val inbound = deck(regionStartSec = 5.0, seconds = 10.0, stopSec = 12.0, runOn = true, fade = 15.0)
        val state = TerminalHandoffState.fromGeometry(
            geometry(out, inbound, handoverSec = 10.0, handoverTrackSec = 15.0, incomingStartSec = 0.0, incomingStartTrackSec = 5.0),
            sr,
        )
        val expectedPhysicalLocal = loopEnd + (3_624_583L - releaseAt.roundToLong())
        assertEquals((regionStartSec * sr).roundToLong() + expectedPhysicalLocal, state.outConsumedEndFrame)
        assertTrue(state.outConsumedEndFrame <= (regionStartSec * sr).roundToLong() + regionFrameCount)
    }

    @Test
    fun loopedIncomingDeckUsesHandoverTrackSecWithoutLoopOvershoot() {
        val sr = 48_000
        val regionStartSec = 10.0
        val loopStart = 48_000L
        val loopEnd = 144_000L
        val releaseAt = 336_000.0 // 2 extra loop repeats = 192_000 unwrapped frames
        // At handover (8s = 384_000 mix frames), unwrapped knot is 384_000, physical local = 144_000 + (384_000 - 336_000) = 192_000 (= 4.0s local -> 14.0s track).
        val inbound = DeckRenderSetupV1(
            regionStartSec = regionStartSec,
            frameCount = 480_000,
            loopStartFrame = loopStart,
            loopEndFrame = loopEnd,
            releaseAtFrame = releaseAt,
            knotFrames = listOf(0.0, 384_000.0),
            knotPositions = listOf(0.0, 384_000.0),
            runOn = true,
            stopAtMixSec = 10.0,
            prerollSec = 0.4,
            levelGain = 1f,
            fadeOutTrackSec = 14.0,
        )
        val out = deck(regionStartSec = 60.0, seconds = 8.0, stopSec = 8.0, runOn = false, fade = null)
        val state = TerminalHandoffState.fromGeometry(
            geometry(out, inbound, handoverSec = 8.0, handoverTrackSec = 14.0, incomingStartSec = 0.0, incomingStartTrackSec = 10.0),
            sr,
        )
        assertEquals((14.0 * sr).roundToLong(), state.firstStillPlayableInFrame)
        assertEquals(state.firstStillPlayableInFrame, state.inConsumedEndFrame)
        assertTrue(state.firstStillPlayableInFrame < (regionStartSec * sr).roundToLong() + 384_000L)
    }

    @Test
    fun extrapolationPastLastKnotMatchesHostRateRules() {
        val outExtreme = DeckRenderSetupV1(
            regionStartSec = 0.0, frameCount = 480_000,
            loopStartFrame = 0, loopEndFrame = 0, releaseAtFrame = null,
            knotFrames = listOf(0.0, 48_000.0), knotPositions = listOf(0.0, 62_400.0), // 1.30x > 1.15x clamp
            runOn = false, stopAtMixSec = 2.0, prerollSec = 0.4, levelGain = 1f, fadeOutTrackSec = null,
        )
        val inRunOn = outExtreme.copy(runOn = true)
        // 1s past last knot: non-runOn clamps to 1.15x (+55_200), runOn uses 1.0x (+48_000).
        assertEquals(62_400.0 + 55_200.0, canonicalKnotPositionAt(outExtreme, 96_000.0))
        assertEquals(62_400.0 + 48_000.0, canonicalKnotPositionAt(inRunOn, 96_000.0))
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
