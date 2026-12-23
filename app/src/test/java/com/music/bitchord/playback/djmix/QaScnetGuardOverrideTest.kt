package com.music.bitchord.playback.djmix

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The QA SCNet-guard override must be impossible to reach in prod builds:
 * the predicate is flavor-based (qa flavor or debug build type), so a prod
 * flavor request — even with the override file present — never enables it.
 * Default state everywhere is guarded (override off).
 */
class QaScnetGuardOverrideTest {

    @Test
    fun prodFlavorCanNeverEnableTheOverride() {
        assertFalse(DevOverrides.qaOverrideAllowed(debug = false, flavor = "prod"))
        assertFalse(DevOverrides.qaOverrideAllowed(debug = false, flavor = null))
        assertFalse(DevOverrides.qaOverrideAllowed(debug = false, flavor = "dev"))
    }

    @Test
    fun qaFlavorAndDebugBuildsMayEnableIt() {
        assertTrue(DevOverrides.qaOverrideAllowed(debug = false, flavor = "qa"))
        assertTrue(DevOverrides.qaOverrideAllowed(debug = true, flavor = "prod"))
        assertTrue(DevOverrides.qaOverrideAllowed(debug = true, flavor = "dev"))
    }

    @Test
    fun overrideIsOffByDefault() {
        // No dev_overrides.json is registered in unit tests: the guard stays on.
        assertFalse(DevOverrides.qaScnetGuardOff())
        assertFalse(DevOverrides.snapshot().qaScnetGuardOff)
    }
}
