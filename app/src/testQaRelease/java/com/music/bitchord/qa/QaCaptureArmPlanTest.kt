package com.music.bitchord.qa

import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import com.music.bitchord.playback.djmix.DevOverrides
import com.music.bitchord.playback.engine.EnginePlayer
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File
import java.lang.ref.WeakReference
import java.util.Properties

/**
 * The phone runner reads plan.json beside mix_capture.wav. If the app dies between ARM and
 * STOP, the last capture's plan must already be gone, or it describes the wrong audio.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class QaCaptureArmPlanTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val receiver = QaCaptureReceiver()
    private val engine = mockk<EnginePlayer>(relaxed = true)
    private lateinit var plan: File
    private lateinit var geometry: File
    private lateinit var status: File
    private var planWhenTheTapOpened: String? = null

    @Before fun setUp() {
        val dir = File(app.getExternalFilesDir(null), "qa").apply { mkdirs() }
        plan = File(dir, "plan.json").apply { writeText(OLD_PLAN) }
        geometry = File(dir, "geometry.json").apply { writeText(OLD_PLAN) }
        status = File(dir, "qa_status.properties")
        every { engine.startQaPreSinkCapture(any()) } answers { planWhenTheTapOpened = plan.readText() }
        every { engine.stopQaPreSinkCapture() } returns 0L
        every { engine.qaCaptureTimebase() } returns null
        every { engine.qaCompletedMix() } returns null
        DevOverrides.engine = WeakReference(engine)
        app.registerReceiver(receiver, IntentFilter().apply {
            addAction(QaCaptureReceiver.ACTION_ARM)
            addAction(QaCaptureReceiver.ACTION_STOP)
        })
    }

    @After fun tearDown() {
        send(QaCaptureReceiver.ACTION_STOP) // Also cancels the auto-stop job.
        app.unregisterReceiver(receiver)
        DevOverrides.engine = null
    }

    @Test fun armDropsTheLastPlanBeforeTheNewWavOpens() {
        assertEquals("true", arm().getProperty("ok"))
        // No STOP follows: this is what a process death leaves on disk.
        assertEquals("null", planWhenTheTapOpened)
        assertEquals("null", plan.readText())
        assertEquals("null", geometry.readText())
    }

    @Test fun aRefusedArmKeepsTheFinishedCapturesPlan() {
        assertEquals("false", send(QaCaptureReceiver.ACTION_ARM).getProperty("ok"))
        assertEquals(OLD_PLAN, plan.readText())

        DevOverrides.engine = null
        assertEquals("false", arm().getProperty("ok"))
        assertEquals(OLD_PLAN, plan.readText())
        verify(exactly = 0) { engine.startQaPreSinkCapture(any()) }
    }

    @Test fun aSecondArmCannotTouchTheRunningCapture() {
        assertEquals("true", arm().getProperty("ok"))
        plan.writeText(OLD_PLAN)
        assertEquals("false", arm().getProperty("ok"))
        assertEquals(OLD_PLAN, plan.readText())
        verify(exactly = 1) { engine.startQaPreSinkCapture(any()) }
    }

    private fun arm() = send(QaCaptureReceiver.ACTION_ARM) {
        putExtra(QaCaptureReceiver.EXTRA_CONFIRM, QaCaptureReceiver.CONFIRM_ARM)
    }

    /** The receiver answers on IO and hops to Main, so keep the main looper turning. */
    private fun send(action: String, extras: Intent.() -> Unit = {}): Properties {
        status.delete()
        app.sendBroadcast(Intent(action).setPackage(app.packageName).apply(extras))
        val deadline = System.nanoTime() + 20_000_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            val props = Properties()
            if (status.isFile) status.inputStream().use(props::load)
            if (props.getProperty("action") == action && props.getProperty("ok") != null) return props
            Thread.sleep(5)
        }
        assertTrue("no answer to $action", false)
        error("unreachable")
    }

    private companion object {
        const val OLD_PLAN = """{"planId":"plan-of-the-last-capture"}"""
    }
}
