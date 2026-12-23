package com.music.bitchord.qa

import com.music.bitchord.ui.screens.LoveHeartBeatProvider

/**
 * QA-only selective freeze for the LOVE heart (M6 A/B/A attribution,
 * HEART-ABA-GATE.md). Lives exclusively in the app's qaRelease source set:
 * neither this class nor the HEART_FREEZE/HEART_RESTORE actions ship in
 * prodRelease (verified by dex scan, HEART-QA-BUILD.md). The only reach into
 * production code is the null-default [com.music.bitchord.ui.screens.LoveHeartBeatSlot]
 * in sharedUi, which is the identity until this provider installs itself.
 *
 * Thread safety: the QA receiver thread calls [freeze]/[restore] while the
 * Compose draw thread calls [beat]. Every read and write of [requested] and
 * [frozenBeat] happens under [lock], so capture, hold and release are atomic
 * with respect to each other: a beat racing a restore either captures before
 * the release (and is then cleared by it) or observes the released state and
 * passes through live. No stale capture can survive a restore.
 */
object LoveHeartFreezeQa : LoveHeartBeatProvider {
    private val lock = Any()
    private var requested: Boolean = false
    private var frozenBeat: Float? = null

    /** Arm the freeze. The next [beat] captures its then-current value; calling
     *  freeze again while already frozen keeps the existing capture. */
    fun freeze() {
        synchronized(lock) { requested = true }
    }

    /** Release the freeze and clear the capture, atomically. */
    fun restore() {
        synchronized(lock) {
            requested = false
            frozenBeat = null
        }
    }

    override fun isRequested(): Boolean = synchronized(lock) { requested }

    override fun capturedBeat(): Float? = synchronized(lock) { frozenBeat }

    override fun beat(current: Float): Float {
        synchronized(lock) {
            if (!requested) return current
            frozenBeat?.let { return it }
            frozenBeat = current
            return current
        }
    }
}
