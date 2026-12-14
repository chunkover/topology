package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame

class WorkloadPredictionAccuracyTest {
    @Test
    fun tracksAbsoluteRelativeAndSignedPredictionErrorsWithBoundedEwma() {
        val accuracy = WorkloadPredictionAccuracy(windowSize = 2)
        accuracy.record("topology.pathing", predictedNanos = 100L, actualNanos = 150L)
        assertEquals(
            WorkloadPredictionAccuracyEstimate(1L, 50L, 50L, 5_000L, 50L),
            accuracy.estimate("topology.pathing"),
        )

        accuracy.record("topology.pathing", predictedNanos = 100L, actualNanos = 50L)
        val estimate = accuracy.estimate("topology.pathing")!!
        assertEquals(2L, estimate.sampleCount)
        assertEquals(50L, estimate.meanAbsoluteErrorNanos)
        assertEquals(50L, estimate.maximumAbsoluteErrorNanos)
        assertEquals(5_000L, estimate.meanAbsolutePercentageErrorBasisPoints)
        assertEquals(0L, estimate.meanSignedErrorNanos)
    }

    @Test
    fun zeroPredictionsStillContributeAbsoluteErrorButNotPercentageError() {
        val accuracy = WorkloadPredictionAccuracy()
        accuracy.record("topology.zero", predictedNanos = 0L, actualNanos = 25L)
        val estimate = accuracy.estimate("topology.zero")!!
        assertEquals(25L, estimate.meanAbsoluteErrorNanos)
        assertEquals(null, estimate.meanAbsolutePercentageErrorBasisPoints)
        assertEquals(25L, estimate.meanSignedErrorNanos)
    }

    @Test
    fun extremeOutliersAreRetainedWithoutArithmeticOverflow() {
        val accuracy = WorkloadPredictionAccuracy(windowSize = 2)
        accuracy.record("topology.extreme", Long.MAX_VALUE, 0L)
        val estimate = accuracy.estimate("topology.extreme")!!
        assertEquals(Long.MAX_VALUE, estimate.maximumAbsoluteErrorNanos)
        assertEquals(Long.MAX_VALUE, estimate.meanAbsoluteErrorNanos)
        assertEquals(-Long.MAX_VALUE, estimate.meanSignedErrorNanos)
    }

    @Test
    fun snapshotIsImmutableAndOrdered() {
        val accuracy = WorkloadPredictionAccuracy()
        accuracy.record("topology.zeta", 10L, 20L)
        accuracy.record("topology.alpha", 10L, 15L)
        val snapshot = accuracy.snapshot()
        assertEquals(listOf("topology.alpha", "topology.zeta"), snapshot.keys.toList())
        assertNotSame(snapshot, accuracy.snapshot())
        assertFailsWith<UnsupportedOperationException> {
            (snapshot as MutableMap<String, WorkloadPredictionAccuracyEstimate>).clear()
        }
    }


    @Test
    fun percentageErrorInitializesOnFirstNonZeroPrediction() {
        val accuracy = WorkloadPredictionAccuracy(windowSize = 4)
        accuracy.record("topology.mixed", predictedNanos = 0L, actualNanos = 50L)
        accuracy.record("topology.mixed", predictedNanos = 100L, actualNanos = 150L)
        assertEquals(5_000L, accuracy.estimate("topology.mixed")?.meanAbsolutePercentageErrorBasisPoints)
    }

    @Test
    fun rejectsInvalidWindowInputsAndWorkloadIds() {
        assertFailsWith<IllegalArgumentException> { WorkloadPredictionAccuracy(0) }
        val accuracy = WorkloadPredictionAccuracy()
        assertFailsWith<IllegalArgumentException> { accuracy.record("Invalid", 1L, 1L) }
        assertFailsWith<IllegalArgumentException> { accuracy.record("topology.valid", -1L, 1L) }
        assertFailsWith<IllegalArgumentException> { accuracy.record("topology.valid", 1L, -1L) }
    }
}
