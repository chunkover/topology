package dev.chunkover.topology.fabric

import java.util.concurrent.atomic.AtomicBoolean

/** Coalesces rejected off-thread notifications into an owner-thread recovery pass. */
internal class OverflowRecoverySignal {
    private val pending = AtomicBoolean(false)
    fun recordOverflow() { pending.set(true) }
    fun consume(): Boolean = pending.getAndSet(false)
    fun clear() { pending.set(false) }
}
