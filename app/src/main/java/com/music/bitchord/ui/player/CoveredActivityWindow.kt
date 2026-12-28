package com.music.bitchord.ui.player

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Single kill switch for the covered-window release. Set to false to leave the
 * activity window's surface attached behind the full-screen player.
 */
internal const val RELEASE_COVERED_ACTIVITY_WINDOW = true

/**
 * Lets go of the activity window's surface while the opaque full-screen player
 * window covers it completely, and brings the activity window back before any
 * pixel of the page can be seen.
 *
 * The player is a dialog window of its own (see `MainActivity`'s
 * `ModalBottomSheet`), so the activity window underneath keeps a SurfaceFlinger
 * buffer queue alive — seven 1080x2400 buffers on the M6, ~72 MB — for a page
 * nobody can see. `Activity.window.decorView.visibility = INVISIBLE` makes
 * ViewRootImpl drop its hardware resources and surface; `VISIBLE` recreates
 * them within a frame or two. The player window is a separate `TYPE_APPLICATION`
 * window with its own surface and focus, so hiding the activity's decor does
 * not hide or detach the player.
 *
 * [state] is the only state this class exposes. Its inputs:
 * - [setEligible] — the host's settled, opaque, overlay-free, phone-portrait
 *   condition. Going false always restores the activity window immediately.
 * - [show] — an explicit "the page may be seen now" signal (a pointer down,
 *   back start, lifecycle stop, config/theme change, page snapshot, ...).
 * - [runAfterPageDrawn] — for a close or navigation that must not reveal the
 *   page until the recreated activity surface has committed its first frame;
 *   waits on ViewTreeObserver's frame-commit callback (API 29+), with a small
 *   safety fallback if no frame ever arrives.
 *
 * The still-for-a-second timer lives here and is reset by every [show] and by
 * every false [setEligible].
 */
internal class CoveredActivityWindow(private val activity: Activity) {

    enum class State { VISIBLE, HIDDEN }

    /** The one state. Observable so the page knows not to skip its draw while exposed. */
    var state: State by mutableStateOf(State.VISIBLE)
        private set

    private val handler = Handler(Looper.getMainLooper())
    private val decorView: View = activity.window.decorView

    private var resumed = false
    private var eligible = false
    private var eligibleReason = ""
    private var playerOverlayOpen = false
    private var pointerHeld = false
    private var hideScheduled = false

    private var playerWindow: Window? = null
    private var focusView: View? = null
    private var focusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null

    /** Whether a frame of the activity window has committed since it was last shown. */
    private var pagePresented = true
    private val pendingFrameActions = ArrayDeque<() -> Unit>()
    private var frameCallbackRegistered = false
    private var frameFallback: Runnable? = null

    private val hideRunnable = Runnable { hideNow() }

    fun attachPlayerWindow(window: Window?) {
        if (playerWindow === window) return
        removeFocusListener()
        playerWindow = window
        val view = window?.decorView ?: return
        focusView = view
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (focused) {
                if (eligible && state == State.VISIBLE) scheduleHide(eligibleReason)
            } else {
                // Another window took focus — a dialog, a system panel, another
                // app. No longer the covered-only case.
                pointerHeld = false
                cancelHide()
                if (state == State.HIDDEN) showInternal("player_focus_lost")
            }
        }
        focusListener = listener
        view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
    }

    fun detachPlayerWindow(window: Window?) {
        if (playerWindow !== window) return
        removeFocusListener()
        playerWindow = null
        pointerHeld = false
        playerOverlayOpen = false
    }

    private fun removeFocusListener() {
        val view = focusView
        val listener = focusListener
        if (view != null && listener != null) {
            runCatching {
                if (view.viewTreeObserver.isAlive) {
                    view.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
                }
            }
        }
        focusView = null
        focusListener = null
    }

    /**
     * The host's settled/opaque/overlay-free condition. When false the activity
     * window is restored at once (and stays visible until [eligible] is true
     * again for a second).
     */
    fun setEligible(eligible: Boolean, reason: String) {
        if (!RELEASE_COVERED_ACTIVITY_WINDOW) return
        if (!eligible) {
            this.eligible = false
            eligibleReason = reason
            cancelHide()
            if (state == State.HIDDEN) showInternal("not_eligible:$reason")
            return
        }
        this.eligible = true
        eligibleReason = reason
        if (state == State.VISIBLE && !playerOverlayOpen) scheduleHide(reason)
    }

    /** A menu, drawer, dialog or picker is drawn over the player, or just closed. */
    fun setPlayerOverlayOpen(open: Boolean) {
        if (!RELEASE_COVERED_ACTIVITY_WINDOW || playerOverlayOpen == open) return
        playerOverlayOpen = open
        if (open) {
            cancelHide()
            if (state == State.HIDDEN) showInternal("player_overlay")
        } else if (eligible && state == State.VISIBLE && resumed) {
            scheduleHide(eligibleReason)
        }
    }

    /** A finger has landed on the player: the earliest sign a drag or tap may reveal the page. */
    fun onPointerDown() {
        if (!RELEASE_COVERED_ACTIVITY_WINDOW) return
        pointerHeld = true
        show("pointer_down")
    }

    fun onPointerUp() {
        if (!RELEASE_COVERED_ACTIVITY_WINDOW || !pointerHeld) return
        pointerHeld = false
        if (eligible && resumed && state == State.VISIBLE && !playerOverlayOpen) {
            scheduleHide("pointer_up")
        }
    }

    /** The page may be seen now, or a new window/input arrived. */
    fun show(reason: String) {
        if (!RELEASE_COVERED_ACTIVITY_WINDOW) return
        cancelHide()
        if (state == State.VISIBLE) {
            // Reset the one-second stillness window: the page was just needed.
            if (eligible && resumed) scheduleHide("after_show:$reason")
            return
        }
        showInternal(reason)
        if (eligible && resumed) scheduleHide("after_show:$reason")
    }

    /**
     * Runs [action] once the activity window's first frame after being shown
     * has committed, if it is currently hidden or its surface has not yet drawn
     * a frame. When the page is already presented this runs immediately, so
     * ordinary interaction (a tap that already showed the page) closes without
     * any delay.
     */
    fun runAfterPageDrawn(reason: String, action: () -> Unit) {
        if (!RELEASE_COVERED_ACTIVITY_WINDOW) {
            action()
            return
        }
        if (state == State.HIDDEN) {
            cancelHide()
            showInternal(reason)
        }
        if (state == State.VISIBLE && pagePresented) {
            action()
            return
        }
        pendingFrameActions.addLast(action)
        if (state == State.VISIBLE && !frameCallbackRegistered) registerFirstFrame()
    }

    fun onActivityStart() {
        show("activity_start")
    }

    fun onActivityStop() {
        resumed = false
        pointerHeld = false
        show("activity_stop")
    }

    fun onActivityPause() {
        resumed = false
        pointerHeld = false
        show("activity_pause")
    }

    fun onActivityResume() {
        resumed = true
        show("activity_resume")
    }

    fun release() {
        cancelHide()
        removeFocusListener()
        frameFallback?.let(handler::removeCallbacks)
        frameFallback = null
        pendingFrameActions.clear()
        pointerHeld = false
        playerOverlayOpen = false
        playerWindow = null
        if (state == State.HIDDEN) {
            decorView.visibility = View.VISIBLE
            state = State.VISIBLE
            Log.i(TAG, "show reason=owner_released")
        }
    }

    private fun scheduleHide(reason: String) {
        if (!RELEASE_COVERED_ACTIVITY_WINDOW || !eligible || playerOverlayOpen || pointerHeld ||
            state != State.VISIBLE || !resumed
        ) return
        if (hideScheduled) return
        hideScheduled = true
        eligibleReason = reason
        handler.postDelayed(hideRunnable, SETTLE_STILL_MS)
    }

    private fun cancelHide() {
        hideScheduled = false
        handler.removeCallbacks(hideRunnable)
    }

    private fun hideNow() {
        hideScheduled = false
        if (!RELEASE_COVERED_ACTIVITY_WINDOW || !eligible || playerOverlayOpen || pointerHeld ||
            state != State.VISIBLE || !resumed
        ) return
        if (activity.isFinishing || activity.isDestroyed) return
        if (activity.isInMultiWindowMode || activity.isInPictureInPictureMode) return
        val player = playerWindow ?: return
        // Focus proves no dialog, popup, menu window or system panel sits above
        // the player; when one does, the focus listener re-arms once it closes.
        if (!player.decorView.hasWindowFocus()) return
        if (decorView.visibility != View.VISIBLE) return
        if (decorView.width <= 0 || decorView.height <= 0) return

        decorView.visibility = View.INVISIBLE
        state = State.HIDDEN
        Log.i(TAG, "hide reason=$eligibleReason")
    }

    private fun showInternal(reason: String) {
        cancelHide()
        if (state != State.HIDDEN) return
        decorView.visibility = View.VISIBLE
        state = State.VISIBLE
        pagePresented = false
        registerFirstFrame()
        Log.i(TAG, "show reason=$reason")
    }

    private fun registerFirstFrame() {
        if (pagePresented || frameCallbackRegistered) return
        val fallback = Runnable {
            frameFallback = null
            if (!pagePresented) {
                frameCallbackRegistered = false
                Log.w(TAG, "page_frame_timeout")
                onPageFirstFrame()
            }
        }
        frameFallback = fallback
        handler.postDelayed(fallback, FRAME_TIMEOUT_MS)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            frameCallbackRegistered = true
            decorView.viewTreeObserver.registerFrameCommitCallback {
                frameCallbackRegistered = false
                onPageFirstFrame()
            }
        } else {
            // Below API 29 there is no frame-commit callback: the next draw of
            // the decor, then the frame after it, is the closest signal.
            frameCallbackRegistered = true
            val observer = decorView.viewTreeObserver
            val listener = object : ViewTreeObserver.OnDrawListener {
                override fun onDraw() {
                    if (observer.isAlive) observer.removeOnDrawListener(this)
                    frameCallbackRegistered = false
                    decorView.postOnAnimation { onPageFirstFrame() }
                }
            }
            observer.addOnDrawListener(listener)
        }
    }

    private fun onPageFirstFrame() {
        if (state != State.VISIBLE || pagePresented) return
        pagePresented = true
        frameFallback?.let(handler::removeCallbacks)
        frameFallback = null
        if (pendingFrameActions.isEmpty()) return
        val actions = pendingFrameActions.toList()
        pendingFrameActions.clear()
        actions.forEach { it() }
    }

    private companion object {
        const val TAG = "CoveredWindow"

        /** Fully expanded and untouched for this long before the surface is let go. */
        const val SETTLE_STILL_MS = 1_000L

        /** Safety net if a first-frame signal never arrives; not the normal path. */
        const val FRAME_TIMEOUT_MS = 400L
    }
}
