package dev.chunkover.topology.loader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class WorkloadRegistryTest {
    private fun descriptor(
        id: String = "topology.chunk-summary",
        required: Set<ChunkRevisionComponent> = setOf(ChunkRevisionComponent.BLOCK_STATES),
    ) = WorkloadDescriptor(
        id = id,
        requiredRevisionComponents = required,
        determinism = WorkloadDeterminism.BITWISE,
    )

    @Test
    fun registersAndEvaluatesAWorkloadAgainstTrustedCoverage() {
        val registry = WorkloadRegistry()
        registry.register(descriptor()).use {
            assertEquals("topology.chunk-summary", registry.find("topology.chunk-summary")?.id)
            assertSame(WorkloadEligibility.ELIGIBLE, registry.evaluate(
                "topology.chunk-summary",
                ChunkRevisionCoverage.BLOCK_STATES_ONLY,
            ))
        }
        assertNull(registry.find("topology.chunk-summary"))
        registry.close()
    }

    @Test
    fun separatesClientLocalAndServerAuthoritativeWorkloadDiscovery() {
        fun definition(id: String, domain: WorkloadExecutionDomain) = WorkloadDefinition(
            descriptor = WorkloadDescriptor(
                id = id,
                requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
                determinism = WorkloadDeterminism.BITWISE,
                executionDomain = domain,
            ),
            snapshotProvider = WorkloadSnapshotProvider<Unit, String> {
                WorkloadCapture(
                    "detached-$id",
                    CompositeChunkRevision.of(ChunkSnapshotRevision(1, intArrayOf(0))),
                )
            },
            computer = WorkloadComputer<String, String> { it },
        )

        val registry = WorkloadRegistry()
        val client = definition("example.client-hud", WorkloadExecutionDomain.CLIENT_LOCAL)
        val server = definition("example.world-index", WorkloadExecutionDomain.SERVER_AUTHORITATIVE)

        registry.register(client).use {
            registry.register(server).use {
                assertEquals(
                    listOf("example.client-hud"),
                    registry.snapshot(WorkloadExecutionDomain.CLIENT_LOCAL).map { it.id },
                )
                assertEquals(
                    listOf("example.world-index"),
                    registry.snapshot(WorkloadExecutionDomain.SERVER_AUTHORITATIVE).map { it.id },
                )
                assertEquals(
                    listOf("example.client-hud"),
                    registry.definitionsSnapshot(WorkloadExecutionDomain.CLIENT_LOCAL).map { it.descriptor.id },
                )
                assertEquals(
                    listOf("example.world-index"),
                    registry.definitionsSnapshot(WorkloadExecutionDomain.SERVER_AUTHORITATIVE).map { it.descriptor.id },
                )
            }
        }
        registry.close()
    }

    @Test
    fun registersTypedDefinitionWithoutExecutingItsCallbacks() {
        var providerCalls = 0
        var computerCalls = 0
        val definition = WorkloadDefinition(
            descriptor = descriptor(id = "example.detached-sum"),
            snapshotProvider = WorkloadSnapshotProvider<Int, List<Int>> {
                providerCalls++
                WorkloadCapture(
                    listOf(it),
                    CompositeChunkRevision.of(ChunkSnapshotRevision(1, intArrayOf(it))),
                )
            },
            computer = WorkloadComputer<List<Int>, Int> {
                computerCalls++
                it.sum()
            },
        )
        val registry = WorkloadRegistry()
        val registration = registry.register(definition)

        assertSame(definition, registration.definition)
        assertSame(definition.descriptor, registration.descriptor)
        assertSame(definition.descriptor, registry.find("example.detached-sum"))
        assertSame(definition, registry.findDefinition("example.detached-sum"))
        assertEquals(listOf(definition), registry.definitionsSnapshot())
        assertEquals(0, providerCalls)
        assertEquals(0, computerCalls)

        registration.close()
        assertNull(registry.find("example.detached-sum"))
        assertNull(registry.findDefinition("example.detached-sum"))
        assertEquals(emptyList(), registry.definitionsSnapshot())
        registry.close()
    }

    @Test
    fun typedRegistrationRejectsDuplicateIdentifiers() {
        val registry = WorkloadRegistry()
        val definition = WorkloadDefinition(
            descriptor = descriptor(id = "example.unique"),
            snapshotProvider = WorkloadSnapshotProvider<Unit, String> {
                WorkloadCapture(
                    "snapshot",
                    CompositeChunkRevision.of(ChunkSnapshotRevision(1, intArrayOf(0))),
                )
            },
            computer = WorkloadComputer<String, String> { it },
        )
        registry.register(definition).use {
            assertFailsWith<IllegalArgumentException> { registry.register(definition) }
        }
        assertNull(registry.find("example.unique"))
        registry.close()
    }

    @Test
    fun reportsUnsupportedRevisionRequirementsAsIneligible() {
        val registry = WorkloadRegistry()
        registry.register(descriptor(required = setOf(
            ChunkRevisionComponent.BLOCK_STATES,
            ChunkRevisionComponent.BLOCK_ENTITIES,
        ))).use {
            assertEquals(
                WorkloadEligibility.INSUFFICIENT_REVISION(setOf(ChunkRevisionComponent.BLOCK_ENTITIES)),
                registry.evaluate("topology.chunk-summary", ChunkRevisionCoverage.BLOCK_STATES_ONLY),
            )
        }
        assertEquals(emptyList(), registry.snapshot())
        registry.close()
    }

    @Test
    fun rejectsNonDeterministicAndDuplicateWorkloads() {
        val registry = WorkloadRegistry()
        assertFailsWith<IllegalArgumentException> {
            registry.register(descriptor()).close()
            registry.register(WorkloadDescriptor(
                id = "topology.random",
                requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
                determinism = WorkloadDeterminism.NON_DETERMINISTIC,
            ))
        }
        registry.register(descriptor()).use {
            assertFailsWith<IllegalArgumentException> { registry.register(descriptor()) }
        }
        registry.close()
    }

    @Test
    fun registrationAndRegistryCloseAreIdempotentAndTerminal() {
        val registry = WorkloadRegistry()
        val registration = registry.register(descriptor())
        registration.close()
        registration.close()
        registry.close()
        registry.close()
        assertFailsWith<IllegalStateException> { registry.register(descriptor("topology.other")) }
    }

    @Test
    fun descriptorCopiesAndProtectsRequiredRevisionComponents() {
        val mutableRequirements = mutableSetOf(ChunkRevisionComponent.BLOCK_STATES)
        val descriptor = descriptor(required = mutableRequirements)
        mutableRequirements += ChunkRevisionComponent.BLOCK_ENTITIES

        assertEquals(setOf(ChunkRevisionComponent.BLOCK_STATES), descriptor.requiredRevisionComponents)
        assertFailsWith<UnsupportedOperationException> {
            (descriptor.requiredRevisionComponents as MutableSet).add(ChunkRevisionComponent.FLUIDS)
        }
    }

    @Test
    fun descriptorCannotRequestMutationExecutionMode() {
        assertFailsWith<IllegalArgumentException> {
            WorkloadDescriptor(
                id = "topology.mutator",
                requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
                determinism = WorkloadDeterminism.BITWISE,
                executionMode = WorkloadExecutionMode.values().first { it != WorkloadExecutionMode.DETACHED_READ_ONLY },
            )
        }
    }
    private fun dependentDescriptor(id: String, dependencies: Set<String>) = WorkloadDescriptor(
        id = id,
        requiredRevisionComponents = setOf(ChunkRevisionComponent.BLOCK_STATES),
        determinism = WorkloadDeterminism.BITWISE,
        dependencies = dependencies,
    )

    @Test
    fun producesStablePrerequisiteFirstOrderRegardlessOfRegistrationOrder() {
        val registry = WorkloadRegistry()
        registry.register(dependentDescriptor("example.final", setOf("example.middle"))).use {
            registry.register(dependentDescriptor("example.middle", setOf("example.base"))).use {
                registry.register(dependentDescriptor("example.base", emptySet())).use {
                    registry.register(dependentDescriptor("example.parallel-z", emptySet())).use {
                        registry.register(dependentDescriptor("example.parallel-a", emptySet())).use {
                            assertEquals(
                                listOf(
                                    "example.base",
                                    "example.middle",
                                    "example.final",
                                    "example.parallel-a",
                                    "example.parallel-z",
                                ),
                                registry.executionOrder().map { it.id },
                            )
                        }
                    }
                }
            }
        }
        registry.close()
    }

    @Test
    fun rejectsMissingDependenciesAndCyclesWithoutReturningPartialOrder() {
        val missing = WorkloadRegistry()
        missing.register(dependentDescriptor("example.consumer", setOf("example.provider"))).use {
            assertFailsWith<IllegalArgumentException> { missing.executionOrder() }
        }
        missing.close()

        val cyclic = WorkloadRegistry()
        cyclic.register(dependentDescriptor("example.a", setOf("example.b"))).use {
            cyclic.register(dependentDescriptor("example.b", setOf("example.a"))).use {
                assertFailsWith<IllegalArgumentException> { cyclic.executionOrder() }
            }
        }
        cyclic.close()
    }

    @Test
    fun dependencyDeclarationsAreDefensivelyCopiedAndValidated() {
        val dependencies = mutableSetOf("example.provider")
        val descriptor = dependentDescriptor("example.consumer", dependencies)
        dependencies.clear()
        assertEquals(setOf("example.provider"), descriptor.dependencies)
        assertFailsWith<UnsupportedOperationException> {
            (descriptor.dependencies as MutableSet).add("example.other")
        }
        assertFailsWith<IllegalArgumentException> {
            dependentDescriptor("example.self", setOf("example.self"))
        }
        assertFailsWith<IllegalArgumentException> {
            dependentDescriptor("example.bad", setOf("Invalid ID"))
        }
    }

    @Test
    fun groupsIndependentWorkloadsIntoDeterministicParallelLayers() {
        val descriptors = listOf(
            dependentDescriptor("example.final", setOf("example.middle")),
            dependentDescriptor("example.middle", setOf("example.base")),
            dependentDescriptor("example.base", emptySet()),
            dependentDescriptor("example.parallel-z", emptySet()),
            dependentDescriptor("example.parallel-a", emptySet()),
        )

        fun layersInOrder(registrationOrder: List<WorkloadDescriptor>): List<List<String>> {
            val registry = WorkloadRegistry()
            val registrations = registrationOrder.map { descriptor -> registry.register(descriptor) }
            return try {
                registry.executionLayers().map { layer -> layer.map { it.id } }
            } finally {
                registrations.forEach { registration -> registration.close() }
                registry.close()
            }
        }

        val expected = listOf(
            listOf("example.base", "example.parallel-a", "example.parallel-z"),
            listOf("example.middle"),
            listOf("example.final"),
        )
        assertEquals(expected, layersInOrder(descriptors))
        assertEquals(expected, layersInOrder(descriptors.reversed()))
    }

    @Test
    fun executionLayersAreImmutableAndRejectInvalidGraphs() {
        val registry = WorkloadRegistry()
        registry.register(dependentDescriptor("example.root", emptySet())).use {
            val layers = registry.executionLayers()
            assertFailsWith<UnsupportedOperationException> {
                (layers as MutableList).add(emptyList())
            }
            assertFailsWith<UnsupportedOperationException> {
                (layers.first() as MutableList).clear()
            }
        }
        registry.close()

        val cyclic = WorkloadRegistry()
        cyclic.register(dependentDescriptor("example.left", setOf("example.right"))).use {
            cyclic.register(dependentDescriptor("example.right", setOf("example.left"))).use {
                assertFailsWith<IllegalArgumentException> { cyclic.executionLayers() }
            }
        }
        cyclic.close()
    }

}
