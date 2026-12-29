package com.music.bitchord.playback.djmix

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The QA SCNet-guard override must be impossible to reach in shippable
 * builds: prod/dev *release* (and benchmark) have DEBUG=false and a
 * non-qa flavor, so the predicate is false there regardless of the file.
 * Debug build types of any flavor (e.g. prodDebug, non-shippable) and the
 * qa flavor may enable it. Default state everywhere is guarded (off).
 * Note: this branch has no `qa` flavor of its own (it lives on the QA
 * capture branch); a phone QA run of this code needs a debug build.
 */
class QaScnetGuardOverrideTest {

    @Test
    fun prodReleaseCanNeverEnableTheOverride() {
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
        assertFalse(DevOverrides.qaStemsThroughMix())
        assertFalse(DevOverrides.snapshot().qaStemsThroughMix)
    }
}
