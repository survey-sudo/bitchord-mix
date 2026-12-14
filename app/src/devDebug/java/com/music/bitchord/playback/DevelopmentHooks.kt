package com.music.bitchord.playback

import com.music.bitchord.playback.djmix.PairPreparer
import java.lang.ref.WeakReference

/** No work, jobs, callbacks or settings changes while DEVCTL is idle. */
internal object DevelopmentHooks {
    // Scope a single writer failure to the playing session, not a global engine toggle.
    private val failSession = java.util.concurrent.atomic.AtomicInteger(0)
    fun requestWriterFailure(session: Int) {
        require(session > 0)
        failSession.set(session)
    }
    fun checkWriter(session: Int) {
        if (session > 0 && failSession.get() == session && failSession.compareAndSet(session, 0)) {
            error("DEVCTL injected writer failure")
        }
    }

    @Volatile private var target = WeakReference<PairPreparer>(null)
    fun bind(preparer: PairPreparer) { target = WeakReference(preparer) }
    fun preparer(): PairPreparer? = target.get()
}
