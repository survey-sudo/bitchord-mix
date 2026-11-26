package com.music.bitchord.playback.smart.choreo

import com.music.bitchord.playback.loopmix.LoopMixRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Legacy-path banned-family gate: [ChoreoRendererBridge] must refuse a
 * ChoreoScript carrying the brake/spinback family BEFORE any renderer write,
 * independent of the capability mask (a missing BRAKE cap must not turn the
 * banned script into a silent skip-and-play). Allowed-script behaviour is
 * untouched by construction, so these tests exercise only the refusal paths
 * (which never reach native). Full-apply allowed-script execution needs the
 * native renderer and is covered by the existing bridge/canonical tests.
 */
class ChoreoRendererBridgeTest {

    private val envelopeCalls = mutableListOf<String>()

    private fun renderer(): LoopMixRenderer = LoopMixRenderer(
        48_000,
        object : LoopMixRenderer.Readout {
            override fun firstFrame() = 0L
            override fun heard(index: Int) = 0.0
            override fun exitGateViolations() = 0
            override fun setEnvelope(
                index: Int,
                kind: Int,
                times: DoubleArray,
                values: FloatArray,
                exponential: Boolean,
            ) {
                envelopeCalls += "env:$index:$kind"
            }
        },
    )

    private fun script(
        outLanes: Map<EnvKind, Env> = emptyMap(),
        inLanes: Map<EnvKind, Env> = emptyMap(),
        outFx: DeckFx = DeckFx.NONE,
        inFx: DeckFx = DeckFx.NONE,
    ): ChoreoScript = ChoreoScript(
        move = Move.SIMPLE_FADE,
        level = DjLevel.FESTIVAL,
        swapAt = 1.0,
        swapBeat = 4,
        outLanes = outLanes + (EnvKind.GAIN to Env.constant(1f)),
        inLanes = inLanes + (EnvKind.GAIN to Env.constant(1f)),
        outFx = outFx,
        inFx = inFx,
        outUsesStems = false,
        inUsesStems = false,
        isolate = false,
        score = ScoreBreakdown(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
        reason = "bridge-guard-test",
    )

    private fun expectRefused(s: ChoreoScript, caps: Int = ChoreoCaps.ALL): String {
        val renderer = renderer()
        try {
            ChoreoRendererBridge.apply(renderer, s, caps, false, false)
            throw AssertionError("banned legacy script must be refused, not applied")
        } catch (e: IllegalStateException) {
            val message = e.message.orEmpty()
            assertTrue("truthful failure, got: $message", message.contains("forbidden_effect"))
            // Fail-closed means zero renderer mutations (the GAIN lanes that
            // accompany the banned content must not have been written either).
            assertEquals("no renderer write may happen before the refusal", emptyList<String>(), envelopeCalls)
            return message
        } finally {
            renderer.close()
        }
    }

    @Test
    fun brakeEnvelopeOnOutDeckIsRefusedBeforeAnyRendererWrite() {
        val message = expectRefused(
            script(outLanes = mapOf(EnvKind.BRAKE to Env.constant(0.5f))),
        )
        assertTrue(message.contains("brake"))
    }

    @Test
    fun brakeEnvelopeOnInDeckIsRefusedBeforeAnyRendererWrite() {
        val message = expectRefused(
            script(inLanes = mapOf(EnvKind.BRAKE to Env.constant(0.5f))),
        )
        assertTrue(message.contains("brake"))
    }

    @Test
    fun brakeDeckFxIsRefused() {
        val message = expectRefused(
            script(outFx = DeckFx.NONE.copy(brake = true, brakeStartSec = 0.5, brakeLengthSec = 1.0)),
        )
        assertTrue(message.contains("brake"))
    }

    @Test
    fun spinbackDeckFxIsRefused() {
        val message = expectRefused(
            script(inFx = DeckFx.NONE.copy(
                brake = true, brakeSpinback = true, brakeStartSec = 0.5, brakeLengthSec = 1.0,
            )),
        )
        assertTrue(message.contains("spinback"))
    }

    @Test
    fun spinbackMarkerWithoutBrakeIsRefused() {
        // No legitimate producer sets brakeSpinback without brake (MoveCatalog
        // sets them together from FxType.BRAKE); the marker alone must not
        // be able to arm the banned route in a forced script.
        expectRefused(script(outFx = DeckFx.NONE.copy(brakeSpinback = true)))
    }

    @Test
    fun bannedScriptIsRefusedEvenWhenBrakeCapabilityIsMissing() {
        expectRefused(
            script(outFx = DeckFx.NONE.copy(brake = true)),
            caps = 0,
        )
        expectRefused(
            script(outLanes = mapOf(EnvKind.BRAKE to Env.constant(1f))),
            caps = 0,
        )
    }
}
