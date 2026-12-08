package com.music.bitchord.playback.smart

import java.util.concurrent.atomic.AtomicBoolean

/** Cooperative gate for background inference. Owners expire independently on a monotonic clock. */
object AudioCriticalWindow {
    private const val MAX_HOLD_MS = 45_000L
    private const val CANCEL_POLL_MS = 20L
    private val active = AtomicBoolean(false)
    private val monitor = java.lang.Object()
    private data class Owner(val expiresAtNs: Long, val holdNs: Long)
    private val owners = mutableMapOf<Any, Owner>()
    @Volatile private var nextExpiryNs = Long.MAX_VALUE

    fun isActive(): Boolean {
        if (!active.get()) return false
        if (System.nanoTime() >= nextExpiryNs) synchronized(monitor) { expireLocked() }
        return active.get()
    }

    /** Each entry has its own token, so one playback owner cannot release another's window. */
    fun enter(reason: String, maxHoldMs: Long = MAX_HOLD_MS): Any = synchronized(monitor) {
        require(maxHoldMs > 0 && maxHoldMs <= MAX_HOLD_MS)
        expireLocked()
        val token = Any()
        val holdNs = maxHoldMs * 1_000_000L
        owners[token] = Owner(System.nanoTime() + holdNs, holdNs)
        nextExpiryNs = owners.values.minOfOrNull { it.expiresAtNs } ?: Long.MAX_VALUE
        active.set(true)
        token
    }

    /** Refresh a live owner's watchdog deadline without allowing it to outlive its hold interval. */
    fun renew(token: Any): Boolean = synchronized(monitor) {
        expireLocked()
        val owner = owners[token] ?: return@synchronized false
        owners[token] = owner.copy(expiresAtNs = System.nanoTime() + owner.holdNs)
        updateLocked()
        true
    }

    fun exit(token: Any) = synchronized(monitor) {
        owners.remove(token)
        updateLocked()
        monitor.notifyAll()
    }

    fun clear() = synchronized(monitor) {
        owners.clear()
        updateLocked()
        monitor.notifyAll()
    }

    /** Call when a cancellation flag changes to wake waiters without waiting for the poll interval. */
    fun wakeWaiters() = synchronized(monitor) { monitor.notifyAll() }

    fun awaitIfCritical(isCancelled: () -> Boolean = { false }) {
        if (!isActive()) return
        synchronized(monitor) {
            while (true) {
                expireLocked()
                if (!active.get() || isCancelled() || Thread.currentThread().isInterrupted) return
                val remainingMs = ((nextExpiryNs - System.nanoTime()).coerceAtLeast(1L) + 999_999L) / 1_000_000L
                try {
                    monitor.wait(remainingMs.coerceAtMost(CANCEL_POLL_MS))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    private fun expireLocked() {
        val now = System.nanoTime()
        owners.entries.removeAll { now - it.value.expiresAtNs >= 0L }
        updateLocked()
    }

    private fun updateLocked() {
        nextExpiryNs = owners.values.minOfOrNull { it.expiresAtNs } ?: Long.MAX_VALUE
        active.set(owners.isNotEmpty())
    }
}
