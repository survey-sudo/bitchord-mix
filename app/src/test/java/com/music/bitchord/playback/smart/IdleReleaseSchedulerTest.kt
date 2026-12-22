package com.music.bitchord.playback.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class IdleReleaseSchedulerTest {

    private fun scheduler(released: CountDownLatch, delayMs: Long = 40L) =
        IdleReleaseScheduler(
            delayMs = delayMs,
            executor = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "idle-release-test").apply { isDaemon = true }
            },
            release = { released.countDown() },
        )

    @Test
    fun releasesOnceWhenIdleAtFire() {
        val released = CountDownLatch(1)
        val idle = scheduler(released)
        try {
            idle.scheduleIfIdle { true }
            assertTrue(released.await(5L, TimeUnit.SECONDS))
        } finally {
            idle.cancel()
        }
    }

    @Test
    fun missWhileBusyReschedulesInsteadOfDroppingTheRelease() {
        val released = CountDownLatch(1)
        val busy = AtomicBoolean(false)
        val idle = scheduler(released, delayMs = 400L)
        try {
            idle.scheduleIfIdle { !busy.get() }
            // Work arrives after scheduling but before the first check fires
            // (the claim-vs-schedule race the reschedule exists for).
            busy.set(true)
            Thread.sleep(700L)
            assertEquals(1L, released.count)
            busy.set(false)
            assertTrue(
                "release must still happen after a busy miss once idle",
                released.await(10L, TimeUnit.SECONDS),
            )
        } finally {
            idle.cancel()
        }
    }

    @Test
    fun scheduleWhileBusySchedulesNothing() {
        val releases = AtomicInteger(0)
        val idle = IdleReleaseScheduler(
            delayMs = 40L,
            executor = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "idle-release-test").apply { isDaemon = true }
            },
            release = { releases.incrementAndGet() },
        )
        try {
            idle.scheduleIfIdle { false }
            Thread.sleep(250L)
            assertEquals(0, releases.get())
        } finally {
            idle.cancel()
        }
    }

    @Test
    fun cancelDropsThePendingRelease() {
        val releases = AtomicInteger(0)
        val idle = IdleReleaseScheduler(
            delayMs = 40L,
            executor = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "idle-release-test").apply { isDaemon = true }
            },
            release = { releases.incrementAndGet() },
        )
        idle.scheduleIfIdle { true }
        idle.cancel()
        Thread.sleep(250L)
        assertEquals(0, releases.get())
        // A later schedule still works (new work completed, idle again).
        val released = CountDownLatch(1)
        val idle2 = IdleReleaseScheduler(
            delayMs = 40L,
            executor = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "idle-release-test").apply { isDaemon = true }
            },
            release = { releases.incrementAndGet(); released.countDown() },
        )
        try {
            idle2.scheduleIfIdle { true }
            assertTrue(released.await(5L, TimeUnit.SECONDS))
            assertEquals(1, releases.get())
        } finally {
            idle2.cancel()
        }
    }
}
