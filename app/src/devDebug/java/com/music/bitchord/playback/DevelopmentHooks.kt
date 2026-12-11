package com.music.bitchord.playback

import com.music.bitchord.playback.djmix.PairPreparer
import java.lang.ref.WeakReference

/** No work, jobs, callbacks or settings changes while DEVCTL is idle. */
internal object DevelopmentHooks {
    @Volatile private var target = WeakReference<PairPreparer>(null)
    @Volatile var wasBound = false
        private set
    fun bind(preparer: PairPreparer) { wasBound = true; target = WeakReference(preparer) }
    fun preparer(): PairPreparer? = target.get()
}
