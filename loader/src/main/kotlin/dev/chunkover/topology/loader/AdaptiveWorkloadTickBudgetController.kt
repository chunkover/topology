package dev.chunkover.topology.loader

/**
 * Deterministic, bounded controller for cooperative owner-thread workload budgets.
 *
 * Tick duration is sampled before Topology completion callbacks run, so the
 * observation represents Minecraft's tick work rather than Topology's own drain.
 * An EWMA and two thresholds provide hysteresis; each observation changes the
 * duration budget by at most one bounded step.
 */
public class AdaptiveWorkloadTickBudgetController(
    private val config: Config = Config(),
) {
    public data class Config(
        public val targetTickDurationNanos: Long = 50_000_000L,
        public val initialBudgetNanos: Long = 500_000L,
        public val minimumBudgetNanos: Long = 100_000L,
        public val maximumBudgetNanos: Long = 2_000_000L,
        public val maximumCompletions: Int = 8,
        public val maximumSubmissions: Int = 4,
        public val lowPressureThreshold: Double = 0.75,
        public val highPressureThreshold: Double = 0.95,
        public val smoothingFactor: Double = 0.2,
        public val increaseStep: Double = 0.10,
        public val decreaseStep: Double = 0.20,
    ) {
        init {
            require(targetTickDurationNanos > 0L)
            require(minimumBudgetNanos > 0L)
            require(minimumBudgetNanos <= initialBudgetNanos)
            require(initialBudgetNanos <= maximumBudgetNanos)
            require(maximumCompletions > 0)
            require(maximumSubmissions > 0)
            require(lowPressureThreshold in 0.0..<highPressureThreshold)
            require(highPressureThreshold <= 1.0)
            require(smoothingFactor in 0.0..1.0)
            require(increaseStep in 0.0..1.0)
            require(decreaseStep in 0.0..1.0)
        }
    }

    private var smoothedTickDurationNanos: Double? = null
    private var budgetNanos: Long = config.initialBudgetNanos

    public fun observeTickDuration(tickDurationNanos: Long): WorkloadTickBudget {
        require(tickDurationNanos >= 0L) { "tickDurationNanos must not be negative" }
        val previous = smoothedTickDurationNanos
        smoothedTickDurationNanos = if (previous == null) {
            tickDurationNanos.toDouble()
        } else {
            previous + config.smoothingFactor * (tickDurationNanos.toDouble() - previous)
        }

        val pressure = smoothedTickDurationNanos!! / config.targetTickDurationNanos.toDouble()
        budgetNanos = when {
            pressure >= config.highPressureThreshold ->
                (budgetNanos * (1.0 - config.decreaseStep)).toLong()
                    .coerceAtLeast(config.minimumBudgetNanos)
            pressure <= config.lowPressureThreshold ->
                (budgetNanos * (1.0 + config.increaseStep)).toLong()
                    .coerceAtMost(config.maximumBudgetNanos)
            else -> budgetNanos
        }
        return currentBudget()
    }

    public fun currentBudget(): WorkloadTickBudget {
        val scale = budgetNanos.toDouble() / config.initialBudgetNanos.toDouble()
        return WorkloadTickBudget(
            maxDurationNanos = budgetNanos,
            maximumCompletions = (2.0 * scale).toInt().coerceIn(1, config.maximumCompletions),
            maximumSubmissions = (2.0 * scale).toInt().coerceIn(1, config.maximumSubmissions),
        )
    }

    public fun smoothedTickDurationNanos(): Long? =
        smoothedTickDurationNanos?.toLong()
}
