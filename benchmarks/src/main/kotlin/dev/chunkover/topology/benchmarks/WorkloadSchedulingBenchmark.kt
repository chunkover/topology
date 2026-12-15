package dev.chunkover.topology.benchmarks

import dev.chunkover.topology.loader.AdaptiveWorkloadTickBudgetController
import dev.chunkover.topology.loader.WorkloadCostRiskPolicy
import dev.chunkover.topology.loader.WorkloadDurationTailEstimate
import dev.chunkover.topology.loader.WorkloadPredictionAccuracyEstimate
import java.util.PriorityQueue
import java.util.Random
import kotlin.math.ceil

private data class WorkloadClass(
    val id: String,
    val estimateNanos: Long,
    val p99Nanos: Long,
    val meanAbsoluteErrorNanos: Long,
)

private data class TraceTask(
    val sequence: Int,
    val workload: WorkloadClass,
    val estimateNanos: Long,
    val actualDurationNanos: Long,
)

private data class Worker(val availableAtNanos: Long, val id: Int)

private data class Result(
    val makespanNanos: Long,
    val completionP95Nanos: Long,
    val completionP99Nanos: Long,
    val queueWaitP95Nanos: Long,
    val throughputPerSecond: Double,
)

private fun percentile(values: List<Long>, percentile: Int): Long {
    val sorted = values.sorted()
    val index = (ceil(sorted.size * percentile / 100.0).toInt() - 1)
        .coerceIn(0, sorted.lastIndex)
    return sorted[index]
}

private fun buildTrace(): Pair<List<TraceTask>, Map<String, WorkloadPredictionAccuracyEstimate>> {
    val classes = listOf(
        WorkloadClass("terrain", 2_000_000, 18_000_000, 3_000_000),
        WorkloadClass("lighting", 3_000_000, 11_000_000, 1_000_000),
        WorkloadClass("mesh", 1_500_000, 24_000_000, 5_000_000),
        WorkloadClass("entities", 900_000, 4_000_000, 300_000),
        WorkloadClass("pathing", 2_500_000, 16_000_000, 2_500_000),
        WorkloadClass("fluid", 1_200_000, 5_000_000, 400_000),
        WorkloadClass("structure", 4_000_000, 14_000_000, 1_500_000),
        WorkloadClass("collision", 800_000, 20_000_000, 4_000_000),
    )
    val random = Random(0x544F504F4C4F4759L)
    val trace = List(1_024) { sequence ->
        val workload = classes[random.nextInt(classes.size)]
        val estimateJitter = 7_500L + random.nextLong(5_001L)
        val estimate = workload.estimateNanos * estimateJitter / 10_000L
        // A deterministic right-skewed duration trace: most tasks are short,
        // while a small tail approaches the workload class's p99 bound.
        val percentileBucket = random.nextInt(100)
        val durationFraction = when {
            percentileBucket < 70 -> 1_000L + random.nextLong(2_001L)
            percentileBucket < 95 -> 3_000L + random.nextLong(3_001L)
            else -> 6_000L + random.nextLong(4_001L)
        }
        val actual = (workload.estimateNanos * durationFraction / 1_000L)
            .coerceAtMost(workload.p99Nanos)
        TraceTask(sequence, workload, estimate, actual)
    }
    val accuracy = classes.associate { workload ->
        workload.id to WorkloadPredictionAccuracyEstimate(
            sampleCount = 8,
            meanAbsoluteErrorNanos = workload.meanAbsoluteErrorNanos,
            maximumAbsoluteErrorNanos = workload.meanAbsoluteErrorNanos * 2,
            meanAbsolutePercentageErrorBasisPoints = null,
            meanSignedErrorNanos = 0,
        )
    }
    return trace to accuracy
}

private fun simulate(
    trace: List<TraceTask>,
    accuracy: Map<String, WorkloadPredictionAccuracyEstimate>,
    workerCount: Int,
    pressure: AdaptiveWorkloadTickBudgetController.Pressure,
    riskAware: Boolean,
): Result {
    val policy = WorkloadCostRiskPolicy()
    val workers = PriorityQueue(compareBy<Worker> { it.availableAtNanos }.thenBy { it.id })
    repeat(workerCount) { workers += Worker(0L, it) }
    val completionTimes = ArrayList<Long>(trace.size)
    val queueWaits = ArrayList<Long>(trace.size)

    val ordered = trace.sortedWith(
        compareBy<TraceTask> {
            if (!riskAware) {
                it.estimateNanos
            } else {
                val workload = it.workload
                val tail = WorkloadDurationTailEstimate(
                    sampleCount = 64,
                    retainedSampleCount = 64,
                    p95ComputeDurationNanos = workload.p99Nanos * 9 / 10,
                    p99ComputeDurationNanos = workload.p99Nanos,
                )
                policy.evaluate(
                    it.estimateNanos,
                    accuracy.getValue(workload.id),
                    tail,
                    pressure,
                ).riskAdjustedComputeCostNanos
            }
        }.thenBy { it.sequence },
    )

    for (task in ordered) {
        val worker = workers.remove()
        val start = worker.availableAtNanos
        val finish = start + task.actualDurationNanos
        queueWaits += start
        completionTimes += finish
        workers += Worker(finish, worker.id)
    }
    val makespan = completionTimes.maxOrNull() ?: 0L
    return Result(
        makespanNanos = makespan,
        completionP95Nanos = percentile(completionTimes, 95),
        completionP99Nanos = percentile(completionTimes, 99),
        queueWaitP95Nanos = percentile(queueWaits, 95),
        throughputPerSecond = if (makespan == 0L) 0.0 else trace.size * 1_000_000_000.0 / makespan,
    )
}

/**
 * Deterministic multi-worker trace-replay simulation using the production
 * risk-policy implementation. This is not a live JVM or Minecraft benchmark.
 */
fun main() {
    val (trace, accuracy) = buildTrace()
    println("Synthetic deterministic trace replay (1,024 tasks; identical trace per policy)")
    println("workers,pressure,policy,makespan_ns,completion_p95_ns,completion_p99_ns,queue_wait_p95_ns,throughput_per_second")
    for (workers in listOf(1, 2, 4, 8)) {
        for (pressure in listOf(
            AdaptiveWorkloadTickBudgetController.Pressure.LOW,
            AdaptiveWorkloadTickBudgetController.Pressure.NORMAL,
            AdaptiveWorkloadTickBudgetController.Pressure.HIGH,
        )) {
            for (riskAware in listOf(false, true)) {
                val result = simulate(trace, accuracy, workers, pressure, riskAware)
                println(
                    "$workers,${pressure.name},${if (riskAware) "risk-aware" else "base-cost"}," +
                        "${result.makespanNanos},${result.completionP95Nanos},${result.completionP99Nanos}," +
                        "${result.queueWaitP95Nanos},${"%.2f".format(java.util.Locale.ROOT, result.throughputPerSecond)}",
                )
            }
        }
    }
}
