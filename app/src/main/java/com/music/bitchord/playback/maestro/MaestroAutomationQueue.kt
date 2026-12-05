package com.music.bitchord.playback.maestro

import com.music.bitchord.djmix.core.console.ConsoleAutomationSource
import com.music.bitchord.djmix.core.console.ConsoleGainEvent
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class MaestroScheduleResult { QUEUED, LATE, OUT_OF_ORDER, FULL, CLOSED }

/** A single control producer and a single render consumer. */
internal class MaestroAutomationQueue(capacity: Int) : ConsoleAutomationSource {
    init {
        require(capacity in 2..32_768 && capacity and (capacity - 1) == 0)
    }

    private val mask = capacity - 1
    private val slots = arrayOfNulls<ConsoleGainEvent>(capacity)
    private val head = AtomicInteger()
    private val frontierAndTail = AtomicLong()
    private var lastScheduledFrame = 0L
    private var renderHead = 0
    private var renderTail = 0

    val firstUncommittedOutputFrame: Long get() = frontierAndTail.get() ushr TAIL_BITS

    fun schedule(event: ConsoleGainEvent): MaestroScheduleResult {
        while (true) {
            val state = frontierAndTail.get()
            if (event.outputFrame < state ushr TAIL_BITS) return MaestroScheduleResult.LATE
            if (event.outputFrame < lastScheduledFrame) return MaestroScheduleResult.OUT_OF_ORDER
            val tail = (state and TAIL_MASK).toInt()
            if (((tail - head.get()) and TAIL_MASK.toInt()) == slots.size) return MaestroScheduleResult.FULL
            slots[tail and mask] = event
            val nextTail = (tail + 1).toLong() and TAIL_MASK
            if (frontierAndTail.compareAndSet(state, (state and TAIL_MASK.inv()) or nextTail)) {
                lastScheduledFrame = event.outputFrame
                return MaestroScheduleResult.QUEUED
            }
            slots[tail and mask] = null
        }
    }

    /** Atomically seals a render block and snapshots the published events; render never spins here. */
    fun claimBlock(endFrameExclusive: Long): Boolean {
        val state = frontierAndTail.get()
        val tail = state and TAIL_MASK
        if (!frontierAndTail.compareAndSet(state, (endFrameExclusive shl TAIL_BITS) or tail)) return false
        renderTail = tail.toInt()
        return true
    }

    override fun peek(): ConsoleGainEvent? = if (renderHead == renderTail) null else slots[renderHead and mask]

    override fun removeFirst() {
        slots[renderHead and mask] = null
        renderHead = (renderHead + 1) and TAIL_MASK.toInt()
        head.set(renderHead)
    }

    private companion object {
        const val TAIL_BITS = 16
        const val TAIL_MASK = 0xffffL
    }
}
