package com.music.bitchord.playback.smart

import android.app.ActivityManager
import android.content.Context
import com.music.bitchord.playback.AudioCache
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Batch 9B wiring: TrackAnalyzer binds certification by multi-driver certKey + revocation listener. */
class TrackAnalyzerAcceleratorCertKeyTest {
    private lateinit var directory: File
    private lateinit var analyzer: TrackAnalyzer

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("accel-certkey").toFile()
        AcceleratorCertifier.revocationListener = null
        AcceleratorCertifier.configure("", null)
        mockkObject(AutomixModels)
        every { AutomixModels.isReady() } returns true
        every { AutomixModels.path(any()) } returns File(directory, "syvenu.ort").path
        val context = mockk<Context>(relaxed = true)
        every { context.cacheDir } returns directory
        every { context.filesDir } returns directory
        every { context.noBackupFilesDir } returns directory
        every { context.applicationContext } returns context
        val activityManager = mockk<ActivityManager>(relaxed = true)
        every { activityManager.deviceConfigurationInfo } returns mockk(relaxed = true)
        every { context.getSystemService(ActivityManager::class.java) } returns activityManager
        analyzer = TrackAnalyzer(context, mockk<AudioCache>(relaxed = true))
    }

    @After
    fun tearDown() {
        AcceleratorCertifier.revocationListener = null
        AcceleratorCertifier.configure("", null)
        if (::analyzer.isInitialized) analyzer.release()
        unmockkObject(AutomixModels)
        directory.deleteRecursively()
    }

    @Test
    fun ensureAcceleratorCertificationConfiguredBindsCertKeyAndRevocationListener() {
        analyzer.ensureAcceleratorCertificationConfigured()

        val active = AcceleratorCertifier.activeFingerprint()
        assertEquals(64, active.length)
        assertTrue("active key must be certKey hex: $active", active.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(File(directory, "ort-accelerator-cert.txt"), AcceleratorCertifier.configuredStorageFile())
        assertNotNull(AcceleratorCertifier.revocationListener)

        // certKey is deterministic for unchanged device/driver/model/version inputs.
        assertEquals(active, analyzer.acceleratorCertKey())

        // The wired listener must be safe to invoke (telemetry uninitialized in tests).
        val record = CertificationRecord(
            fingerprint = active,
            modelKey = "syvenu.ort",
            provider = CertifiedProvider.CPU,
            cpuElapsedMs = 0L,
            xnnpackElapsedMs = 0L,
            rmsError = 0.0,
            reason = AcceleratorCertifier.REASON_REVOKED_RUNTIME,
        )
        AcceleratorCertifier.revocationListener?.invoke(record)
    }
}
