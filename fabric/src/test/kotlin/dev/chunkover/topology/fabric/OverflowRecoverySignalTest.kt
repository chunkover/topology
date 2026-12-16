package dev.chunkover.topology.fabric

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OverflowRecoverySignalTest {
    @Test
    fun repeatedOverflowsCoalesceIntoOneRecoveryPass() {
        val signal = OverflowRecoverySignal()
        repeat(100) { signal.recordOverflow() }
        assertTrue(signal.consume())
        assertFalse(signal.consume())
    }

    @Test
    fun overflowRecordedAfterConsumptionRemainsPending() {
        val signal = OverflowRecoverySignal()
        signal.recordOverflow()
        assertTrue(signal.consume())
        signal.recordOverflow()
        assertTrue(signal.consume())
        assertFalse(signal.consume())
    }

    @Test
    fun concurrentOverflowProducersCannotLosePendingRecovery() {
        val signal = OverflowRecoverySignal()
        val producers = 8
        val ready = CountDownLatch(producers)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(producers)
        try {
            repeat(producers) {
                executor.execute {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    repeat(1_000) { signal.recordOverflow() }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            executor.shutdown()
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
            assertTrue(signal.consume())
            assertFalse(signal.consume())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun clearResetsPendingRecoveryDuringShutdown() {
        val signal = OverflowRecoverySignal()
        signal.recordOverflow()
        signal.clear()
        assertFalse(signal.consume())
    }
}
