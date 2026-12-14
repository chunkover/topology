package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WorkloadCompletionDrainTelemetryTest {
    @Test
    fun recordsLastAndLifetimeDrainMeasurements() {
        val telemetry = WorkloadCompletionDrainTelemetry()
        assertEquals(
            WorkloadCompletionDrainTelemetrySnapshot(
                drainCount = 0L,
                totalCompletions = 0L,
                lastDurationNanos = null,
                lastCompletions = 0,
                totalDurationNanos = 0L,
                maximumDurationNanos = 0L,
                averageDurationNanos = 0L,
            ),
            telemetry.snapshot(),
        )

        telemetry.record(120L, 2)
        telemetry.record(80L, 1)
        val snapshot = telemetry.snapshot()
        assertEquals(2L, snapshot.drainCount)
        assertEquals(3L, snapshot.totalCompletions)
        assertEquals(80L, snapshot.lastDurationNanos)
        assertEquals(1, snapshot.lastCompletions)
        assertEquals(200L, snapshot.totalDurationNanos)
        assertEquals(120L, snapshot.maximumDurationNanos)
        assertEquals(100L, snapshot.averageDurationNanos)
    }

    @Test
    fun rejectsNegativeMeasurements() {
        val telemetry = WorkloadCompletionDrainTelemetry()
        assertFailsWith<IllegalArgumentException> { telemetry.record(-1L, 0) }
        assertFailsWith<IllegalArgumentException> { telemetry.record(0L, -1) }
    }
}
