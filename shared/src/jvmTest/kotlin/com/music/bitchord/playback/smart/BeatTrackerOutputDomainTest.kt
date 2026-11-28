package com.music.bitchord.playback.smart

import kotlin.math.abs
import kotlin.math.ln
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BeatTrackerOutputDomainTest {
    @Test
    fun logitsDomainLeavesAllPositiveValuesUntouched() {
        // All-positive logits used to be misdetected as probabilities and distorted by
        // ln(p / (1 - p)). The explicit "logits" contract must pass them straight through.
        val values = floatArrayOf(0.1f, 0.8f, 0.2f)
        BeatTracker.applyOutputDomain(values, "logits")
        assertTrue(abs(0.1f - values[0]) < 1e-9f, "values[0]=${values[0]}")
        assertTrue(abs(0.8f - values[1]) < 1e-9f, "values[1]=${values[1]}")
        assertTrue(abs(0.2f - values[2]) < 1e-9f, "values[2]=${values[2]}")
    }

    @Test
    fun probabilitiesDomainClampsAndConvertsToLogits() {
        val values = floatArrayOf(0.01f, 1.0001f)
        BeatTracker.applyOutputDomain(values, "probabilities")

        val expectedLow = ln(0.01f / (1f - 0.01f))
        assertTrue(values[0].isFinite(), "values[0]=${values[0]}")
        assertTrue(abs(expectedLow - values[0]) < 1e-5f, "values[0]=${values[0]}, expected=$expectedLow")

        // 1.0001f is clamped to 1-1e-6 before the logit transform, so the result is finite.
        val p = 1f - 1e-6f
        val expectedHigh = ln(p / (1f - p))
        assertTrue(values[1].isFinite(), "values[1]=${values[1]}")
        assertTrue(abs(expectedHigh - values[1]) < 1e-3f, "values[1]=${values[1]}, expected=$expectedHigh")
    }

    @Test
    fun unsupportedOutputDomainThrows() {
        assertFailsWith<IllegalArgumentException> {
            BeatTracker.applyOutputDomain(floatArrayOf(0.5f), "sigmoid")
        }
    }
}
