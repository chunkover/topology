package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AdaptiveWorkloadTickBudgetControllerTest {
    @Test
    fun startsWithConservativeBudget() {
        val controller = AdaptiveWorkloadTickBudgetController()
        assertEquals(WorkloadTickBudget.CONSERVATIVE, controller.currentBudget())
        assertEquals(null, controller.smoothedTickDurationNanos())
    }

    @Test
    fun sustainedLowPressureIncreasesBudgetWithinConfiguredMaximum() {
        val controller = AdaptiveWorkloadTickBudgetController()
        repeat(20) { controller.observeTickDuration(20_000_000L) }
        val budget = controller.currentBudget()
        assertTrue(budget.maxDurationNanos > 500_000L)
        assertTrue(budget.maxDurationNanos <= 2_000_000L)
        assertTrue(budget.maximumCompletions in 1..8)
        assertTrue(budget.maximumSubmissions in 1..4)
    }

    @Test
    fun sustainedHighPressureReducesBudgetToConfiguredMinimum() {
        val controller = AdaptiveWorkloadTickBudgetController()
        repeat(20) { controller.observeTickDuration(60_000_000L) }
        assertEquals(100_000L, controller.currentBudget().maxDurationNanos)
        assertEquals(1, controller.currentBudget().maximumCompletions)
        assertEquals(1, controller.currentBudget().maximumSubmissions)
    }

    @Test
    fun middlePressureBandDoesNotChangeBudget() {
        val controller = AdaptiveWorkloadTickBudgetController()
        controller.observeTickDuration(40_000_000L)
        assertEquals(WorkloadTickBudget.CONSERVATIVE, controller.currentBudget())
    }


    @Test
    fun diagnosticsExposeObservedPressureAndBudgetAdjustments() {
        val controller = AdaptiveWorkloadTickBudgetController()
        val initial = controller.diagnostics()
        assertEquals(AdaptiveWorkloadTickBudgetController.Pressure.UNKNOWN, initial.pressure)
        assertEquals(0L, initial.observations)
        assertEquals(null, initial.lastTickDurationNanos)
        assertEquals(null, initial.lastTopologyDrainDurationNanos)
        assertEquals(null, initial.lastEffectiveTickDurationNanos)

        repeat(5) { controller.observeTickDuration(20_000_000L) }
        val low = controller.diagnostics()
        assertEquals(20_000_000L, low.lastTickDurationNanos)
        assertEquals(AdaptiveWorkloadTickBudgetController.Pressure.LOW, low.pressure)
        assertEquals(AdaptiveWorkloadTickBudgetController.Adjustment.INCREASED, low.lastAdjustment)
        assertEquals(5L, low.observations)
        assertTrue(low.increases > 0L)
        assertEquals(0L, low.decreases)
        assertEquals(low.budget, controller.currentBudget())

        // The EWMA intentionally smooths abrupt changes. The first high
        // sample remains in the low band; the second crosses the high threshold.
        repeat(2) { controller.observeTickDuration(100_000_000L) }
        val high = controller.diagnostics()
        assertEquals(100_000_000L, high.lastTickDurationNanos)
        assertEquals(AdaptiveWorkloadTickBudgetController.Pressure.HIGH, high.pressure)
        assertEquals(AdaptiveWorkloadTickBudgetController.Adjustment.DECREASED, high.lastAdjustment)
        assertEquals(1L, high.decreases)
        assertTrue(high.pressureRatio!! > 0.95)
    }


    @Test
    fun combinesMinecraftTickAndPreviousTopologyDrainForPressure() {
        val controller = AdaptiveWorkloadTickBudgetController()
        controller.observeTickDuration(47_000_000L, 3_000_000L)

        val diagnostics = controller.diagnostics()
        assertEquals(47_000_000L, diagnostics.lastTickDurationNanos)
        assertEquals(3_000_000L, diagnostics.lastTopologyDrainDurationNanos)
        assertEquals(50_000_000L, diagnostics.lastEffectiveTickDurationNanos)
        assertEquals(50_000_000L, diagnostics.smoothedTickDurationNanos)
        assertEquals(1.0, diagnostics.pressureRatio)
        assertEquals(AdaptiveWorkloadTickBudgetController.Pressure.HIGH, diagnostics.pressure)
        assertEquals(400_000L, diagnostics.budget.maxDurationNanos)
    }

    @Test
    fun combinedTickPressureAdditionSaturatesInsteadOfOverflowing() {
        val controller = AdaptiveWorkloadTickBudgetController()
        controller.observeTickDuration(Long.MAX_VALUE, 1L)
        assertEquals(Long.MAX_VALUE, controller.diagnostics().lastEffectiveTickDurationNanos)
        assertEquals(AdaptiveWorkloadTickBudgetController.Pressure.HIGH, controller.diagnostics().pressure)
    }

    @Test
    fun rejectsInvalidObservationsAndConfiguration() {
        val controller = AdaptiveWorkloadTickBudgetController()
        assertFailsWith<IllegalArgumentException> { controller.observeTickDuration(-1L) }
        assertFailsWith<IllegalArgumentException> { controller.observeTickDuration(1L, -1L) }
        assertFailsWith<IllegalArgumentException> {
            AdaptiveWorkloadTickBudgetController.Config(
                minimumBudgetNanos = 600_000L,
                initialBudgetNanos = 500_000L,
            )
        }
    }
}
