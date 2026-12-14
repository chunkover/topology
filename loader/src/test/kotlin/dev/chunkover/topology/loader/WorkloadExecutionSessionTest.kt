package dev.chunkover.topology.loader

import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WorkloadExecutionSessionTest {
    private fun binding(
        id: String,
        dependencies: Set<String> = emptySet(),
        computer: WorkloadComputer<Int, Int> = WorkloadComputer { it + 1 },
        published: MutableList<String>,
    ): WorkloadExecutionBinding {
        val definition = WorkloadDefinition(
            descriptor = WorkloadDescriptor(
                id = id,
                requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
                determinism = WorkloadDeterminism.BITWISE,
                dependencies = dependencies,
            ),
            snapshotProvider = WorkloadSnapshotProvider<Int, Int> { context ->
                WorkloadCapture(
                    context,
                    CompositeChunkRevision.of(ChunkSnapshotRevision(1, intArrayOf(context))),
                )
            },
            computer = computer,
        )
        return WorkloadExecutionBinding.create(
            definition = definition,
            context = 10,
            isCurrent = { true },
            publish = { published += id },
        )
    }

    @Test
    fun submitsDependentsOnlyAfterOwnerThreadPublicationSucceeds() {
        val owner = Thread.currentThread()
        val published = mutableListOf<String>()
        val coordinator = WorkloadExecutionCoordinator(owner, workerCount = 2, queueCapacity = 4)
        val session = WorkloadExecutionSession(
            coordinator,
            listOf(
                binding("topology.child", setOf("topology.root"), published = published),
                binding("topology.root", published = published),
            ),
        )
        try {
            session.pump()
            assertEquals(WorkloadExecutionGraph.State.RUNNING, session.snapshot()["topology.root"])
            assertEquals(WorkloadExecutionGraph.State.BLOCKED, session.snapshot()["topology.child"])

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!session.isComplete() && System.nanoTime() < deadline) {
                session.pump()
                Thread.yield()
            }
            assertTrue(session.isComplete())
            assertEquals(listOf("topology.root", "topology.child"), published)
            assertEquals(
                setOf(WorkloadExecutionGraph.State.SUCCEEDED),
                session.snapshot().values.toSet(),
            )
            assertEquals(setOf("topology.root", "topology.child"), session.metrics().keys)
            assertTrue(session.metrics().values.all { it.state == WorkloadTaskState.PUBLISHED })
            assertTrue(session.metrics().values.all { it.computeDurationNanos != null })
        } finally {
            session.close()
            coordinator.close()
        }
    }

    @Test
    fun failedPrerequisitePreventsDependentSubmission() {
        val owner = Thread.currentThread()
        val published = mutableListOf<String>()
        val coordinator = WorkloadExecutionCoordinator(owner, workerCount = 1, queueCapacity = 4)
        val session = WorkloadExecutionSession(
            coordinator,
            listOf(
                binding(
                    "topology.root",
                    computer = WorkloadComputer<Int, Int> { error("expected failure") },
                    published = published,
                ),
                binding("topology.child", setOf("topology.root"), published = published),
            ),
        )
        try {
            session.pump()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!session.isComplete() && System.nanoTime() < deadline) {
                session.pump()
                Thread.yield()
            }
            assertTrue(session.isComplete())
            assertEquals(WorkloadExecutionGraph.State.FAILED, session.snapshot()["topology.root"])
            assertEquals(WorkloadExecutionGraph.State.CANCELLED, session.snapshot()["topology.child"])
            assertTrue(session.diagnostics()["topology.root"]?.contains("EXECUTION_FAILED") == true)
            assertTrue(session.diagnostics()["topology.root"]?.contains("expected failure") == true)
            assertEquals(emptyList(), published)
        } finally {
            session.close()
            coordinator.close()
        }
    }
}
