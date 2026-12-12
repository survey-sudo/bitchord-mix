package com.music.bitchord.playback.engine

internal object NativeEngine {
    init { System.loadLibrary("bitchord_loopmix") }
    external fun create(): Long
    external fun destroy(handle: Long)
    external fun evict(path: String): Boolean
    external fun move(handle: Long, path: String, source: Long, skip: Boolean, gain: Float): Long
    external fun next(handle: Long, path: String, source: Long, gain: Float): Boolean
    external fun withdraw(handle: Long, generation: Long): Boolean
    external fun arm(handle: Long, renderer: Long, id: String, generation: Long, base: Long,
                     handover: Double, incoming: Double, a: String, b: String, outGain: Float, inGain: Float): Boolean
    external fun stop(handle: Long)
    external fun run(handle: Long)
    external fun incoming(handle: Long): Long
    external fun advance(handle: Long, head: Long): Long
    external fun read(handle: Long, cursor: Long, dest: FloatArray): Int
    external fun collect(handle: Long): Int
    external fun poll(handle: Long, data: LongArray): String?
}
