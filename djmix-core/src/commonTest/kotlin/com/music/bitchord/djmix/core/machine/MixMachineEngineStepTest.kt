package com.music.bitchord.djmix.core.machine

import com.music.bitchord.djmix.core.machine.MixMachine.EngineStep
import kotlin.test.Test
import kotlin.test.assertEquals

/** The engine ladder's bottom rung is a real crossfade; GAPLESS is only a true-gapless/fault fallback. */
class MixMachineEngineStepTest {
    @Test fun ladderEndsAtCrossfadeNotGapless() {
        assertEquals(EngineStep.UPGRADE, MixMachine.engineStep(hasTape = true, armed = null, failed = null))
        assertEquals(EngineStep.FLOOR, MixMachine.engineStep(hasTape = true, armed = null, failed = EngineStep.UPGRADE))
        assertEquals(EngineStep.LATER_FLOOR, MixMachine.engineStep(hasTape = true, armed = null, failed = EngineStep.FLOOR))
        assertEquals(EngineStep.CROSSFADE, MixMachine.engineStep(hasTape = true, armed = null, failed = EngineStep.LATER_FLOOR))
        // CROSSFADE is the bottom rung: a miss there stays on it rather than silently falling to GAPLESS.
        assertEquals(EngineStep.CROSSFADE, MixMachine.engineStep(hasTape = true, armed = null, failed = EngineStep.CROSSFADE))
        assertEquals(EngineStep.GAPLESS, MixMachine.engineStep(hasTape = true, armed = null, failed = EngineStep.GAPLESS))
    }

    @Test fun armedSlotWinsAndMissingTapeIsExoBoundary() {
        assertEquals(EngineStep.FLOOR, MixMachine.engineStep(hasTape = true, armed = EngineStep.FLOOR, failed = EngineStep.UPGRADE))
        assertEquals(EngineStep.EXO_BOUNDARY, MixMachine.engineStep(hasTape = false, armed = null, failed = null))
    }
}
