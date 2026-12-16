package dev.chunkover.topology.fabric

/**
 * A thread-safe FIFO mailbox that coalesces equal keys and enforces its
 * capacity atomically across producers and the consumer.
 *
 * A duplicate offer succeeds without consuming another slot. A new key is
 * rejected when the mailbox is full. All queue/set mutations share one lock,
 * so the configured bound is meaningful under concurrent MOD callbacks.
 */
internal class BoundedCoalescingMailbox<T : Any>(private val capacity: Int) {
    private val lock = Any()
    private val queue = ArrayDeque<T>()
    private val keys = HashSet<T>()

    init {
        require(capacity > 0) { "mailbox capacity must be positive" }
    }

    fun offer(key: T): Boolean = synchronized(lock) {
        if (key in keys) return@synchronized true
        if (keys.size >= capacity) return@synchronized false
        keys.add(key)
        queue.addLast(key)
        true
    }

    fun poll(): T? = synchronized(lock) {
        val key = queue.removeFirstOrNull() ?: return@synchronized null
        keys.remove(key)
        key
    }

    fun remove(key: T): Boolean = synchronized(lock) {
        if (!keys.remove(key)) return@synchronized false
        queue.remove(key)
        true
    }

    fun removeIf(predicate: (T) -> Boolean): Int = synchronized(lock) {
        var removed = 0
        val iterator = queue.iterator()
        while (iterator.hasNext()) {
            val key = iterator.next()
            if (predicate(key)) {
                iterator.remove()
                keys.remove(key)
                removed++
            }
        }
        removed
    }

    fun clear() = synchronized(lock) {
        queue.clear()
        keys.clear()
    }

    fun size(): Int = synchronized(lock) { keys.size }
}
