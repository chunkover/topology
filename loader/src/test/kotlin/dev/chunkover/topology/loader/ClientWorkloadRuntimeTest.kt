package dev.chunkover.topology.loader

import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class ClientWorkloadRuntimeTest {
    @Test
    fun computesOffThreadAndPublishesOnOwnerThread() {
        val owner = Thread.currentThread()
        val registry = WorkloadRegistry()
        val computeThread = AtomicReference<Thread?>()
        val publishThread = AtomicReference<Thread?>()
        val published = AtomicReference<String?>()
        val definition = WorkloadDefinition(
            descriptor = WorkloadDescriptor(
                id = "test.client.detached",
                requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
                determinism = WorkloadDeterminism.BITWISE,
                executionDomain = WorkloadExecutionDomain.CLIENT_LOCAL,
            ),
            snapshotProvider = WorkloadSnapshotProvider<Unit, String> {
                WorkloadCapture("captured", CompositeChunkRevision.of(ChunkSnapshotRevision(1, intArrayOf(0))))
            },
            computer = WorkloadComputer<String, String> {
                computeThread.set(Thread.currentThread())
                "computed:$it"
            },
        )
        registry.register(definition)
        val binding = WorkloadExecutionBinding.create(
            definition = definition,
            context = Unit,
            isCurrent = { true },
            publish = {
                published.set(it)
                publishThread.set(Thread.currentThread())
            },
        )
        val runtime = ClientWorkloadRuntime(owner, registry, workerCount = 1, queueCapacity = 2)

        try {
            assertEquals(WorkloadExecutionQueue.Submission.ACCEPTED, runtime.submit(listOf(binding)))
            val deadline = System.nanoTime() + 5_000_000_000L
            while (published.get() == null && System.nanoTime() < deadline) {
                runtime.pump(WorkloadTickBudget(5_000_000L, 8, 8))
                if (published.get() == null) Thread.sleep(1)
            }
            assertEquals("computed:captured", published.get())
            assertNotEquals(owner, computeThread.get())
            assertEquals(owner, publishThread.get())
        } finally {
            runtime.close()
            registry.close()
        }
    }

    @Test
    fun rejectsServerDomainAndUnregisteredBindings() {
        val owner = Thread.currentThread()
        val registry = WorkloadRegistry()
        val runtime = ClientWorkloadRuntime(owner, registry, workerCount = 1, queueCapacity = 2)
        val serverDefinition = WorkloadDefinition(
            descriptor = WorkloadDescriptor(
                id = "test.server.only",
                requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
                determinism = WorkloadDeterminism.BITWISE,
            ),
            snapshotProvider = WorkloadSnapshotProvider<Unit, String> {
                WorkloadCapture("snapshot", CompositeChunkRevision.of(ChunkSnapshotRevision(1, intArrayOf(0))))
            },
            computer = WorkloadComputer<String, String> { it },
        )
        val unregisteredClientDefinition = WorkloadDefinition(
            descriptor = WorkloadDescriptor(
                id = "test.client.unregistered",
                requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
                determinism = WorkloadDeterminism.BITWISE,
                executionDomain = WorkloadExecutionDomain.CLIENT_LOCAL,
            ),
            snapshotProvider = serverDefinition.snapshotProvider,
            computer = serverDefinition.computer,
        )
        try {
            val serverBinding = WorkloadExecutionBinding.create(serverDefinition, Unit, { true }, {})
            val unregisteredBinding = WorkloadExecutionBinding.create(unregisteredClientDefinition, Unit, { true }, {})
            assertEquals(WorkloadExecutionQueue.Submission.INVALID, runtime.submit(listOf(serverBinding)))
            assertEquals(WorkloadExecutionQueue.Submission.INVALID, runtime.submit(listOf(unregisteredBinding)))
        } finally {
            runtime.close()
            registry.close()
        }
    }
}
