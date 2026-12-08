package com.music.bitchord.playback.smart

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AudioCriticalWindowTest {
    @AfterTest fun clear() = AudioCriticalWindow.clear()

    @Test fun inactiveReturnsWithoutWaiting() {
        val returned = CountDownLatch(1)
        val worker = thread { AudioCriticalWindow.awaitIfCritical(); returned.countDown() }
        try { assertTrue(returned.await(1, TimeUnit.SECONDS)) } finally { worker.interrupt(); worker.join(1000) }
    }

    @Test fun workerWaitsForLastOwnerAndResumesOnExit() {
        val first = AudioCriticalWindow.enter("first")
        val second = AudioCriticalWindow.enter("second")
        val started = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val worker = thread {
            started.countDown()
            AudioCriticalWindow.awaitIfCritical()
            returned.countDown()
        }
        try {
            assertTrue(started.await(1, TimeUnit.SECONDS))
            assertFalse(returned.await(100, TimeUnit.MILLISECONDS))
            AudioCriticalWindow.exit(first)
            assertFalse(returned.await(100, TimeUnit.MILLISECONDS))
            AudioCriticalWindow.exit(second)
            assertTrue(returned.await(1, TimeUnit.SECONDS))
        } finally { AudioCriticalWindow.clear(); worker.interrupt(); worker.join(1000) }
    }

    @Test fun cancellationWakesWorkerWithoutReleasingOtherOwners() {
        AudioCriticalWindow.enter("transition")
        val cancelled = AtomicBoolean(false)
        val started = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val worker = thread {
            started.countDown()
            AudioCriticalWindow.awaitIfCritical { cancelled.get() }
            returned.countDown()
        }
        try {
            assertTrue(started.await(1, TimeUnit.SECONDS))
            assertFalse(returned.await(100, TimeUnit.MILLISECONDS))
            cancelled.set(true)
            AudioCriticalWindow.wakeWaiters()
            assertTrue(returned.await(1, TimeUnit.SECONDS))
            assertTrue(AudioCriticalWindow.isActive())
        } finally { AudioCriticalWindow.clear(); worker.interrupt(); worker.join(1000) }
    }

    @Test fun renewedOwnerOutlives45SecondsWhileAbandonedOwnerExpires() {
        val renewed = AudioCriticalWindow.enter("renewed")
        val abandoned = AudioCriticalWindow.enter("abandoned")
        try {
            Thread.sleep(30_000)
            assertTrue(AudioCriticalWindow.renew(renewed))
            Thread.sleep(16_000)
            assertTrue(AudioCriticalWindow.isActive(), "renewed owner should remain active beyond its original 45-second deadline")
            assertFalse(AudioCriticalWindow.renew(abandoned), "abandoned owner should expire without renewal")
        } finally {
            AudioCriticalWindow.exit(renewed)
            AudioCriticalWindow.exit(abandoned)
        }
    }

    @Test fun watchdogReleasesLeakedOwner() {
        AudioCriticalWindow.enter("leaked", maxHoldMs = 150)
        val returned = CountDownLatch(1)
        val worker = thread { AudioCriticalWindow.awaitIfCritical(); returned.countDown() }
        try {
            assertTrue(returned.await(2, TimeUnit.SECONDS))
            assertFalse(AudioCriticalWindow.isActive())
        } finally { AudioCriticalWindow.clear(); worker.interrupt(); worker.join(1000) }
    }

    @Test fun interruptionCancelsWaitAndPreservesInterruptFlag() {
        AudioCriticalWindow.enter("transition")
        val started = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val worker = thread {
            started.countDown()
            AudioCriticalWindow.awaitIfCritical()
            interrupted.set(Thread.currentThread().isInterrupted)
        }
        try {
            assertTrue(started.await(1, TimeUnit.SECONDS))
            worker.interrupt()
            worker.join(1000)
            assertFalse(worker.isAlive)
            assertTrue(interrupted.get())
        } finally { AudioCriticalWindow.clear(); worker.interrupt(); worker.join(1000) }
    }
}
