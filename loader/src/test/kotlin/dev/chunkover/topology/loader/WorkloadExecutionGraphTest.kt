package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkloadExecutionGraphTest {
    private fun descriptor(id: String, vararg dependencies: String) = WorkloadDescriptor(
        id = id,
        requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
        determinism = WorkloadDeterminism.BITWISE,
        dependencies = dependencies.toSet(),
    )

    @Test
    fun releasesDependentOnlyAfterEveryPrerequisiteSucceeds() {
        val graph = WorkloadExecutionGraph(
            listOf(
                descriptor("topology.final", "topology.left", "topology.right"),
                descriptor("topology.left"),
                descriptor("topology.right"),
            ),
        )
        assertEquals(listOf("topology.left", "topology.right"), graph.readyWorkloads())
        graph.start("topology.left")
        graph.succeed("topology.left")
        assertEquals(listOf("topology.right"), graph.readyWorkloads())
        graph.start("topology.right")
        graph.succeed("topology.right")
        assertEquals(listOf("topology.final"), graph.readyWorkloads())
        graph.start("topology.final")
        graph.succeed("topology.final")
        assertTrue(graph.snapshot().values.all { it == WorkloadExecutionGraph.State.SUCCEEDED })
    }

    @Test
    fun failureCancelsOnlyDependentBranch() {
        val graph = WorkloadExecutionGraph(
            listOf(
                descriptor("topology.root"),
                descriptor("topology.child", "topology.root"),
                descriptor("topology.grandchild", "topology.child"),
                descriptor("topology.independent"),
            ),
        )
        graph.start("topology.root")
        graph.fail("topology.root")
        assertEquals(WorkloadExecutionGraph.State.CANCELLED, graph.snapshot()["topology.child"])
        assertEquals(WorkloadExecutionGraph.State.CANCELLED, graph.snapshot()["topology.grandchild"])
        assertEquals(listOf("topology.independent"), graph.readyWorkloads())
    }

    @Test
    fun staleAndCancellationDoNotSatisfyDependencies() {
        val staleGraph = WorkloadExecutionGraph(
            listOf(descriptor("topology.source"), descriptor("topology.next", "topology.source")),
        )
        staleGraph.start("topology.source")
        staleGraph.markStale("topology.source")
        assertEquals(WorkloadExecutionGraph.State.CANCELLED, staleGraph.snapshot()["topology.next"])

        val cancelledGraph = WorkloadExecutionGraph(
            listOf(descriptor("topology.source"), descriptor("topology.next", "topology.source")),
        )
        cancelledGraph.cancel("topology.source")
        assertEquals(WorkloadExecutionGraph.State.CANCELLED, cancelledGraph.snapshot()["topology.next"])
    }

    @Test
    fun rejectsDuplicateMissingAndCyclicPlans() {
        assertFailsWith<IllegalArgumentException> {
            WorkloadExecutionGraph(listOf(descriptor("topology.same"), descriptor("topology.same")))
        }
        assertFailsWith<IllegalArgumentException> {
            WorkloadExecutionGraph(listOf(descriptor("topology.child", "topology.missing")))
        }
        assertFailsWith<IllegalArgumentException> {
            WorkloadExecutionGraph(
                listOf(
                    descriptor("topology.a", "topology.b"),
                    descriptor("topology.b", "topology.a"),
                ),
            )
        }
    }

    @Test
    fun rejectsInvalidTransitionsAndUnknownIds() {
        val graph = WorkloadExecutionGraph(listOf(descriptor("topology.task")))
        assertFailsWith<IllegalStateException> { graph.succeed("topology.task") }
        assertFailsWith<IllegalArgumentException> { graph.start("topology.unknown") }
        graph.start("topology.task")
        graph.succeed("topology.task")
        assertFailsWith<IllegalStateException> { graph.start("topology.task") }
    }

    @Test
    fun cancelPendingStopsAdmissionButPreservesRunningTasks() {
        val graph = WorkloadExecutionGraph(
            listOf(
                descriptor("topology.running"),
                descriptor("topology.pending"),
                descriptor("topology.child", "topology.pending"),
            ),
        )
        graph.start("topology.running")

        assertEquals(
            listOf("topology.child", "topology.pending"),
            graph.cancelPending(),
        )
        assertEquals(WorkloadExecutionGraph.State.RUNNING, graph.snapshot()["topology.running"])
        assertEquals(WorkloadExecutionGraph.State.CANCELLED, graph.snapshot()["topology.pending"])
        assertEquals(WorkloadExecutionGraph.State.CANCELLED, graph.snapshot()["topology.child"])
        assertFalse(graph.isComplete())

        graph.succeed("topology.running")
        assertTrue(graph.isComplete())
        assertEquals(emptyList(), graph.cancelPending())
    }

    @Test
    fun emptyGraphIsComplete() {
        assertTrue(WorkloadExecutionGraph(emptyList()).isComplete())
    }

    @Test
    fun snapshotsAreImmutable() {
        val graph = WorkloadExecutionGraph(listOf(descriptor("topology.task")))
        val snapshot = graph.snapshot()
        assertFailsWith<UnsupportedOperationException> {
            (snapshot as MutableMap)["topology.task"] = WorkloadExecutionGraph.State.FAILED
        }
        assertFalse(snapshot.isEmpty())
        assertTrue(graph.readyWorkloads().contains("topology.task"))
    }
}
