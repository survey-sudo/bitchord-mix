package com.music.bitchord.ui.screens

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [LoveHeartBeatSlot] is the identity with no provider (every production build);
 *  an installed provider is consulted and can be removed again. The QA freeze
 *  provider itself is tested in :app:testQaReleaseUnitTest. */
class LoveHeartBeatSlotTest {

    @AfterTest fun reset() {
        LoveHeartBeatSlot.provider = null
    }

    @Test fun noProviderIsIdentity() {
        assertEquals(1.07f, LoveHeartBeatSlot.beat(1.07f))
        assertEquals(1.0f, LoveHeartBeatSlot.beat(1.0f))
        assertFalse(LoveHeartBeatSlot.isRequested())
        assertNull(LoveHeartBeatSlot.capturedBeat())
    }

    @Test fun installedProviderIsConsultedThenRemovable() {
        var requested = true
        LoveHeartBeatSlot.provider = object : LoveHeartBeatProvider {
            override fun beat(current: Float): Float = if (requested) 1.049f else current
            override fun isRequested(): Boolean = requested
            override fun capturedBeat(): Float? = if (requested) 1.049f else null
        }
        assertEquals(1.049f, LoveHeartBeatSlot.beat(1.07f))
        assertTrue(LoveHeartBeatSlot.isRequested())
        assertEquals(1.049f, LoveHeartBeatSlot.capturedBeat())
        requested = false
        LoveHeartBeatSlot.provider = null
        assertEquals(1.07f, LoveHeartBeatSlot.beat(1.07f))
        assertFalse(LoveHeartBeatSlot.isRequested())
    }
}
