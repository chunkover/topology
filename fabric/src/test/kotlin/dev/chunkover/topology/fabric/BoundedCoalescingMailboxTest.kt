package dev.chunkover.topology.fabric

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BoundedCoalescingMailboxTest {
    @Test
    fun duplicateOffersCoalesceAndDoNotConsumeCapacity() {
        val mailbox = BoundedCoalescingMailbox<Int>(2)

        assertTrue(mailbox.offer(1))
        assertTrue(mailbox.offer(1))
        assertTrue(mailbox.offer(2))
        assertFalse(mailbox.offer(3))
        assertEquals(2, mailbox.size())
        assertEquals(1, mailbox.poll())
        assertEquals(2, mailbox.poll())
        assertNull(mailbox.poll())
    }

    @Test
    fun removalAndDimensionStyleFilteringKeepQueueAndMembershipInSync() {
        val mailbox = BoundedCoalescingMailbox<String>(4)
        mailbox.offer("overworld:1")
        mailbox.offer("nether:1")
        mailbox.offer("overworld:2")

        assertTrue(mailbox.remove("nether:1"))
        assertEquals(2, mailbox.removeIf { it.startsWith("overworld:") })
        assertEquals(0, mailbox.size())
        assertTrue(mailbox.offer("overworld:1"))
        assertEquals("overworld:1", mailbox.poll())
    }

    @Test
    fun concurrentProducersNeverExceedCapacityOrDuplicateQueuedKeys() {
        val capacity = 32
        val producerCount = 12
        val keysPerProducer = 200
        val mailbox = BoundedCoalescingMailbox<Int>(capacity)
        val ready = CountDownLatch(producerCount)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(producerCount)

        try {
            repeat(producerCount) { producer ->
                executor.execute {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    repeat(keysPerProducer) { index ->
                        mailbox.offer(producer * keysPerProducer + index)
                        assertTrue(mailbox.size() <= capacity)
                    }
                }
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            executor.shutdown()
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))

            val drained = generateSequence { mailbox.poll() }.toList()
            assertTrue(drained.size <= capacity)
            assertEquals(drained.size, drained.toSet().size)
            assertEquals(0, mailbox.size())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun clearAllowsPreviouslyQueuedKeysToBeOfferedAgain() {
        val mailbox = BoundedCoalescingMailbox<Int>(1)
        assertTrue(mailbox.offer(7))
        mailbox.clear()
        assertEquals(0, mailbox.size())
        assertTrue(mailbox.offer(7))
        assertEquals(7, mailbox.poll())
    }
}
