package com.music.bitchord.playback.engine

import android.media.AudioFocusRequest
import android.media.AudioManager
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * Android 14 focus behaviour for [EngineFocus]: a request is granted unless a call, ringing or a
 * locked owner holds focus; while locked, a request without the delayed-gain flag answers FAILED
 * and is never registered (its listener can never fire), with the flag it answers DELAYED.
 */
@Implements(value = AudioManager::class, callThroughByDefault = true)
class FakeAudioManager {

    companion object {
        var callActive = false
        var ringing = false
        var lockedOwner = false
        val stack = mutableListOf<AudioFocusRequest>()
        val abandoned = mutableListOf<AudioFocusRequest>()

        fun reset() {
            callActive = false
            ringing = false
            lockedOwner = false
            stack.clear()
            abandoned.clear()
        }

        fun locked() = callActive || ringing || lockedOwner

        /** The request's listener is not public API; reach it by field type (framework delivers via Handler). */
        fun listenerOf(request: AudioFocusRequest): AudioManager.OnAudioFocusChangeListener? {
            var cls: Class<*>? = request.javaClass
            while (cls != null) {
                val f = cls.declaredFields.firstOrNull {
                    AudioManager.OnAudioFocusChangeListener::class.java.isAssignableFrom(it.type)
                }
                if (f != null) {
                    f.isAccessible = true
                    @Suppress("UNCHECKED_CAST")
                    return f.get(request) as? AudioManager.OnAudioFocusChangeListener
                }
                cls = cls.superclass
            }
            return null
        }

        /** The other app released focus: delayed requests gain, in registration order. */
        fun deliverGain() {
            stack.toList().forEach { listenerOf(it)?.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN) }
        }

        fun deliverTransientLoss() {
            stack.lastOrNull()?.let { listenerOf(it)?.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) }
        }

        fun deliverPermanentLoss() {
            stack.lastOrNull()?.let { listenerOf(it)?.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS) }
        }
    }

    @Implementation
    fun requestAudioFocus(request: AudioFocusRequest): Int {
        if (locked()) {
            return if (request.acceptsDelayedFocusGain()) {
                stack.add(request)
                AudioManager.AUDIOFOCUS_REQUEST_DELAYED
            } else {
                AudioManager.AUDIOFOCUS_REQUEST_FAILED
            }
        }
        stack.add(request)
        return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    @Implementation
    fun abandonAudioFocusRequest(request: AudioFocusRequest) {
        abandoned.add(request)
        stack.remove(request)
    }
}
