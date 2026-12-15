package dev.chunkover.topology.benchmarks

import dev.chunkover.topology.loader.AdaptiveWorkloadTickBudgetController
import dev.chunkover.topology.loader.WorkloadCostRiskPolicy
import dev.chunkover.topology.loader.WorkloadDurationTailEstimate
import dev.chunkover.topology.loader.WorkloadPredictionAccuracyEstimate
import kotlin.math.ceil

private data class Workload(
    val id: String,
    val baseNanos: Long,
    val p99Nanos: Long,
    val predictionErrorNanos: Long,
)

private data class Result(
    val makespanNanos: Long,
    val completionP95Nanos: Long,
    val completionP99Nanos: Long,
)

private fun percentile(values: List<Long>, percentile: Int): Long {
    val sorted = values.sorted()
    val index = (ceil(sorted.size * percentile / 100.0).toInt() - 1).coerceIn(0, sorted.lastIndex)
    return sorted[index]
}

/**
 * Deterministic synthetic single-worker ordering experiment.
 *
 * This measures ordering effects only. It is not a Minecraft tick benchmark
 * and does not model chunk capture, multiple workers, dependencies, or GC.
 */
fun main() {
    val workloads = listOf(
        Workload("terrain", 2_000_000, 9_000_000, 1_500_000),
        Workload("lighting", 3_000_000, 4_000_000, 250_000),
        Workload("mesh", 1_500_000, 12_000_000, 2_000_000),
        Workload("entities", 900_000, 1_200_000, 100_000),
        Workload("pathing", 2_500_000, 7_500_000, 1_000_000),
        Workload("fluid", 1_200_000, 1_500_000, 100_000),
        Workload("structure", 4_000_000, 5_000_000, 200_000),
        Workload("collision", 800_000, 8_000_000, 1_700_000),
    )
    val policy = WorkloadCostRiskPolicy()
    val accuracyById = workloads.associate { workload ->
        workload.id to WorkloadPredictionAccuracyEstimate(
            sampleCount = 8,
            meanAbsoluteErrorNanos = workload.predictionErrorNanos,
            maximumAbsoluteErrorNanos = workload.predictionErrorNanos * 2,
            meanAbsolutePercentageErrorBasisPoints = null,
            meanSignedErrorNanos = 0,
        )
    }
    val tailById = workloads.associate { workload ->
        workload.id to WorkloadDurationTailEstimate(
            sampleCount = 64,
            retainedSampleCount = 64,
            p95ComputeDurationNanos = workload.p99Nanos * 9 / 10,
            p99ComputeDurationNanos = workload.p99Nanos,
        )
    }

    fun simulate(pressure: AdaptiveWorkloadTickBudgetController.Pressure, riskAware: Boolean): Result {
        val ordered = workloads.map { workload ->
            val score = if (riskAware) {
                policy.evaluate(
                    workload.baseNanos,
                    accuracyById.getValue(workload.id),
                    tailById.getValue(workload.id),
                    pressure,
                ).riskAdjustedComputeCostNanos
            } else {
                workload.baseNanos
            }
            workload to score
        }.sortedWith(compareBy<Pair<Workload, Long>> { it.second }.thenBy { it.first.id })

        var elapsed = 0L
        val completions = ordered.map { (workload, _) ->
            // Use the observed p99 as a deterministic stress duration, not as
            // a claim about the distribution's expected or average duration.
            elapsed += workload.p99Nanos
            elapsed
        }
        return Result(elapsed, percentile(completions, 95), percentile(completions, 99))
    }

    println("Synthetic workload ordering experiment (single worker; p99 stress durations)")
    println("pressure,policy,makespan_ns,completion_p95_ns,completion_p99_ns")
    for (pressure in listOf(
        AdaptiveWorkloadTickBudgetController.Pressure.LOW,
        AdaptiveWorkloadTickBudgetController.Pressure.NORMAL,
        AdaptiveWorkloadTickBudgetController.Pressure.HIGH,
    )) {
        for (riskAware in listOf(false, true)) {
            val result = simulate(pressure, riskAware)
            println(
                "${pressure.name},${if (riskAware) "risk-aware" else "base-cost"},${result.makespanNanos}," +
                    "${result.completionP95Nanos},${result.completionP99Nanos}",
            )
        }
    }
}
