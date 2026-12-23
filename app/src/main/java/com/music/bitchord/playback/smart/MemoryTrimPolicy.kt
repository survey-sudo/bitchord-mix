package com.music.bitchord.playback.smart

import android.content.ComponentCallbacks2

/** What an `onTrimMemory` level asks for. The levels are not one scale of severity. */
internal object MemoryTrimPolicy {
    /**
     * The system is short of memory: RUNNING_LOW (10), RUNNING_CRITICAL (15), BACKGROUND (40), MODERATE (60),
     * COMPLETE (80). UI_HIDDEN (20) sits between them by number but only says that the UI left the screen,
     * which is how the app is normally listened to. Work prepared for the next mix must survive it.
     */
    fun isMemoryPressure(level: Int): Boolean =
        level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN

    /** Artwork and render caches serve the screen only, so a hidden UI is reason enough. */
    fun shouldTrimUiCaches(level: Int): Boolean =
        isMemoryPressure(level) || level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
}
