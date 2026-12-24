package com.music.bitchord.playback

import android.net.Uri
import androidx.media3.common.MediaItem
import com.music.bitchord.playback.engine.EngineEntryState
import com.music.bitchord.playback.engine.engineEntryVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * Pins the two entry refusals behind "Plain playback / Continuous AutoMix inactive on this track"
 * that never clear without a prev/next press, even after the condition that caused them is gone.
 * Written against base-only symbols so it compiles and fails at runtime on the base commit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class EngineEntryBaseRegressionTest {

    @Test
    fun sourceUpgradeRefusalIsTransientSoItClearsWithoutManualNavigation() {
        val verdict = engineEntryVerdict(ready().copy(needsExoSource = true))
        assertEquals("source_upgrade", verdict.reason)
        assertTrue("a pending source upgrade clears; entry must not give up until prev/next", verdict.transient)
    }

    @Test
    fun pendingNextItemUpgradeAloneDoesNotPinCurrentSongToExo() {
        val mediaId = "engineEntryBasePendingB"
        val pendingField = QualityUpgrade::class.java.getDeclaredField("pending").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val pending = pendingField.get(QualityUpgrade) as java.util.Map<Any?, Any?>
        pending.put(mediaId, Any())
        try {
            assertTrue(QualityUpgrade.isPending(mediaId))
            assertFalse(QualityUpgrade.couldStillUpgrade(mediaId, Uri.parse("bitchord://watch?v=$mediaId")))
            assertFalse("a mere pending quality lookup must not keep the track out of the engine",
                invokeNeedsExoSource(item(mediaId, upgraded = false)))
            assertTrue("an already selected upgraded rendition still belongs on Exo",
                invokeNeedsExoSource(item(mediaId, upgraded = true)))
        } finally {
            pending.remove(mediaId)
        }
    }

    private fun item(mediaId: String, upgraded: Boolean): MediaItem {
        val suffix = if (upgraded) "&q=lossless" else ""
        return MediaItem.Builder().setMediaId(mediaId)
            .setUri(Uri.parse("bitchord://watch?v=$mediaId$suffix")).build()
    }

    private fun invokeNeedsExoSource(item: MediaItem): Boolean {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val service = allocate.invoke(unsafe, PlaybackService::class.java) as PlaybackService
        val method = PlaybackService::class.java.getDeclaredMethod("needsExoSource", MediaItem::class.java)
            .apply { isAccessible = true }
        return method.invoke(service, item) as Boolean
    }

    private fun ready() = EngineEntryState(
        flagOn = true, killSwitch = false, automixOn = true, speedUnity = true, skipSilenceOff = true,
        breakerOpen = false, bitPerfectOff = true, engineActive = false,
        targetMediaId = "a", currentMediaId = "a", controllerReady = true, legacyPhase = null,
        versionSwapActive = false, speakersActive = false,
    )
}
