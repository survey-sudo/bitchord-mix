package com.music.bitchord.playback.smart

/** A codec that accepts EOS but never returns output must not own the analysis lane forever. */
internal class DecodeProgressDeadline(startedNs: Long, private val budgetNs: Long = 10_000_000_000L) {
    private var progressedNs = startedNs
    fun progressed(nowNs: Long) { progressedNs = nowNs }
    fun expired(nowNs: Long): Boolean = nowNs - progressedNs >= budgetNs
}

internal class DecodeStalledException : java.io.IOException("MediaCodec made no progress for 10000ms")
