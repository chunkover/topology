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
    fun rejectsInvalidObservationsAndConfiguration() {
        val controller = AdaptiveWorkloadTickBudgetController()
        assertFailsWith<IllegalArgumentException> { controller.observeTickDuration(-1L) }
        assertFailsWith<IllegalArgumentException> {
            AdaptiveWorkloadTickBudgetController.Config(
                minimumBudgetNanos = 600_000L,
                initialBudgetNanos = 500_000L,
            )
        }
    }
}
