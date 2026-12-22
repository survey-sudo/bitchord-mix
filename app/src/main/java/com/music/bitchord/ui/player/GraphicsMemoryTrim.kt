package com.music.bitchord.ui.player

/**
 * Lets HWUI drop its retained texture/gralloc caches.
 *
 * Compose/HWUI keep freed layer buffers in caches keyed by exact size for
 * reuse. Under a long playback session those caches ratchet up (GL mtrack
 * PSS on device reached ~600 MB of mostly freed-but-retained buffers) and
 * nothing releases them while the app stays foreground-idle: the system
 * trim callbacks only clear Coil's cache here, and the kernel swaps what it
 * can instead of asking the GPU process to purge. In-use buffers are never
 * touched by a trim — only the freed caches — so this cannot change what is
 * drawn.
 *
 * `HardwareRenderer.trimMemory` is not public SDK API, so this goes through
 * reflection and quietly does nothing where hidden-API enforcement blocks
 * it. The framework's own trim propagation on `onTrimMemory` remains the
 * backstop in that case.
 *
 * Wave 5 PSS: also tries `WindowManagerGlobal.trimMemory` defensively
 * (guarded; absent/blocked on some builds) — on builds that expose it, it
 * propagates the trim to window/session GPU resources the renderer call
 * does not reach. Both calls are best-effort: this object never throws,
 * on any build, host JVM included.
 */
internal object GraphicsMemoryTrim {

    fun trim(level: Int) {
        runCatching {
            val cls = Class.forName("android.graphics.HardwareRenderer")
            cls.getMethod("trimMemory", Int::class.javaPrimitiveType).invoke(null, level)
        }
        runCatching {
            val cls = Class.forName("android.view.WindowManagerGlobal")
            val instance = cls.getMethod("getInstance").invoke(null) ?: return@runCatching
            cls.getMethod("trimMemory", Int::class.javaPrimitiveType).invoke(instance, level)
        }
    }
}
