package dev.chunkover.topology.loader

/**
 * Deterministic, bounded controller for cooperative owner-thread workload budgets.
 *
 * The controller combines the elapsed Minecraft tick duration measured before
 * the current completion drain with the previous drain's measured duration.
 * This estimates the combined owner-thread cost without feeding the current
 * drain into its own budget decision. Later END_SERVER_TICK listeners remain
 * outside this measurement window.
 */
public class AdaptiveWorkloadTickBudgetController(
    private val config: Config = Config(),
) {
    public enum class Pressure { UNKNOWN, LOW, NORMAL, HIGH }
    public enum class Adjustment { NONE, INCREASED, DECREASED }

    public data class Diagnostics(
        public val lastTickDurationNanos: Long?,
        public val lastTopologyDrainDurationNanos: Long?,
        public val lastEffectiveTickDurationNanos: Long?,
        public val smoothedTickDurationNanos: Long?,
        public val pressureRatio: Double?,
        public val pressure: Pressure,
        public val lastAdjustment: Adjustment,
        public val observations: Long,
        public val increases: Long,
        public val decreases: Long,
        public val budget: WorkloadTickBudget,
    )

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

    private var lastTickDurationNanos: Long? = null
    private var lastTopologyDrainDurationNanos: Long? = null
    private var lastEffectiveTickDurationNanos: Long? = null
    private var smoothedTickDurationNanos: Double? = null
    private var pressure = Pressure.UNKNOWN
    private var lastAdjustment = Adjustment.NONE
    private var observations = 0L
    private var increases = 0L
    private var decreases = 0L
    private var budgetNanos: Long = config.initialBudgetNanos

    public fun observeTickDuration(tickDurationNanos: Long): WorkloadTickBudget =
        observeTickDuration(tickDurationNanos, 0L)

    /**
     * Observes pre-drain Minecraft tick time plus the previous Topology drain.
     * The previous drain is used because the current drain has not happened yet
     * when the budget for that drain must be selected.
     */
    public fun observeTickDuration(
        tickDurationNanos: Long,
        topologyDrainDurationNanos: Long,
    ): WorkloadTickBudget {
        require(tickDurationNanos >= 0L) { "tickDurationNanos must not be negative" }
        require(topologyDrainDurationNanos >= 0L) { "topologyDrainDurationNanos must not be negative" }
        val effectiveDuration = addSaturated(tickDurationNanos, topologyDrainDurationNanos)
        lastTickDurationNanos = tickDurationNanos
        lastTopologyDrainDurationNanos = topologyDrainDurationNanos
        lastEffectiveTickDurationNanos = effectiveDuration
        observations = incrementSaturated(observations)
        val previous = smoothedTickDurationNanos
        smoothedTickDurationNanos = if (previous == null) {
            effectiveDuration.toDouble()
        } else {
            previous + config.smoothingFactor * (effectiveDuration.toDouble() - previous)
        }

        val ratio = smoothedTickDurationNanos!! / config.targetTickDurationNanos.toDouble()
        val previousBudget = budgetNanos
        pressure = when {
            ratio >= config.highPressureThreshold -> Pressure.HIGH
            ratio <= config.lowPressureThreshold -> Pressure.LOW
            else -> Pressure.NORMAL
        }
        budgetNanos = when (pressure) {
            Pressure.HIGH ->
                (budgetNanos * (1.0 - config.decreaseStep)).toLong()
                    .coerceAtLeast(config.minimumBudgetNanos)
            Pressure.LOW ->
                (budgetNanos * (1.0 + config.increaseStep)).toLong()
                    .coerceAtMost(config.maximumBudgetNanos)
            Pressure.NORMAL, Pressure.UNKNOWN -> budgetNanos
        }
        lastAdjustment = when {
            budgetNanos > previousBudget -> Adjustment.INCREASED.also {
                increases = incrementSaturated(increases)
            }
            budgetNanos < previousBudget -> Adjustment.DECREASED.also {
                decreases = incrementSaturated(decreases)
            }
            else -> Adjustment.NONE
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

    public fun smoothedTickDurationNanos(): Long? = smoothedTickDurationNanos?.toLong()

    public fun diagnostics(): Diagnostics {
        val smoothed = smoothedTickDurationNanos
        return Diagnostics(
            lastTickDurationNanos = lastTickDurationNanos,
            lastTopologyDrainDurationNanos = lastTopologyDrainDurationNanos,
            lastEffectiveTickDurationNanos = lastEffectiveTickDurationNanos,
            smoothedTickDurationNanos = smoothed?.toLong(),
            pressureRatio = smoothed?.div(config.targetTickDurationNanos.toDouble()),
            pressure = pressure,
            lastAdjustment = lastAdjustment,
            observations = observations,
            increases = increases,
            decreases = decreases,
            budget = currentBudget(),
        )
    }

    private fun incrementSaturated(value: Long): Long =
        if (value == Long.MAX_VALUE) Long.MAX_VALUE else value + 1L

    private fun addSaturated(left: Long, right: Long): Long =
        if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right
}
