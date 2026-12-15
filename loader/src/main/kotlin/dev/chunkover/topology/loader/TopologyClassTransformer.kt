package dev.chunkover.topology.loader

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.tree.ClassNode
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One deterministic transformation over a JVM class.
 *
 * Implementations must be stateless or thread-safe: class transformation may
 * be requested concurrently by the JVM class-loading machinery. A transform
 * must preserve the class internal name and produce verifier-valid bytecode.
 */
public interface TopologyClassTransformation {
    /** Stable namespaced identifier used for ordering and diagnostics. */
    public val id: String

    /** Higher-priority transformations run first; ties are ordered by [id]. */
    public val priority: Int
        get() = 0

    /** Cheap filter over the JVM internal class name (for example, a/b/Example). */
    public fun matches(internalName: String): Boolean

    /**
     * Mutates [classNode] and returns true if it changed the class.
     *
     * Transformations that change control flow must also maintain valid stack
     * map frames. The initial pipeline deliberately does not guess class
     * hierarchy information or silently recompute frames with an incomplete
     * class path.
     */
    public fun transform(classNode: ClassNode): Boolean
}

/** Result of transforming one class. */
public class TopologyTransformationResult internal constructor(
    public val className: String,
    public val bytecode: ByteArray,
    appliedTransformations: List<String>,
) {
    public val appliedTransformations: List<String> =
        java.util.Collections.unmodifiableList(appliedTransformations.toList())

    public val changed: Boolean
        get() = appliedTransformations.isNotEmpty()
}

/**
 * Thread-safe registry and deterministic ASM transformation pipeline.
 *
 * The registry is intentionally independent of Fabric/Minecraft classes so
 * it can be tested without starting a game. It does not transform classes
 * until a loader integration explicitly calls [transform].
 */
public class TopologyClassTransformer {
    private val transformations = CopyOnWriteArrayList<TopologyClassTransformation>()

    /** Registers a transformation; duplicate IDs are rejected. */
    public fun register(transformation: TopologyClassTransformation): AutoCloseable {
        require(transformation.id.matches(Regex("[a-z0-9][a-z0-9_.-]{1,127}"))) {
            "transformation ID must be a stable namespaced-style identifier"
        }
        synchronized(transformations) {
            require(transformations.none { it.id == transformation.id }) {
                "transformation is already registered: ${transformation.id}"
            }
            transformations += transformation
        }
        return Registration(this, transformation)
    }

    /** Returns registered transformation IDs in execution order. */
    public fun registeredTransformations(): List<String> =
        transformations.sortedWith(
            compareByDescending<TopologyClassTransformation> { it.priority }.thenBy { it.id },
        ).map { it.id }

    /**
     * Applies matching transformations in priority-descending, ID-ascending
     * order. If no transformation matches, the original byte array is returned
     * without parsing or allocating a replacement class.
     */
    public fun transform(bytecode: ByteArray): TopologyTransformationResult {
        val reader = ClassReader(bytecode)
        val originalName = reader.className
        val matching = transformations
            .filter { it.matches(originalName) }
            .sortedWith(compareByDescending<TopologyClassTransformation> { it.priority }.thenBy { it.id })
        if (matching.isEmpty()) {
            return TopologyTransformationResult(originalName, bytecode, emptyList())
        }

        val classNode = ClassNode()
        reader.accept(classNode, ClassReader.EXPAND_FRAMES)
        val applied = ArrayList<String>(matching.size)
        matching.forEach { transformation ->
            val changed = try {
                transformation.transform(classNode)
            } catch (failure: Throwable) {
                throw IllegalStateException(
                    "Topology transformation '${transformation.id}' failed for $originalName",
                    failure,
                )
            }
            check(classNode.name == originalName) {
                "Topology transformation '${transformation.id}' changed class identity from $originalName to ${classNode.name}"
            }
            if (changed) applied += transformation.id
        }
        if (applied.isEmpty()) {
            return TopologyTransformationResult(originalName, bytecode, emptyList())
        }

        val writer = ClassWriter(reader, ClassWriter.COMPUTE_MAXS)
        classNode.accept(writer)
        return TopologyTransformationResult(originalName, writer.toByteArray(), applied)
    }

    /**
     * Applies registered transformations directly to a Mixin-owned class node.
     *
     * The caller retains ownership of serialization and frame computation.
     * This is intended for loader hooks that already expose an ASM ClassNode.
     */
    public fun transform(classNode: ClassNode): List<String> {
        val originalName = requireNotNull(classNode.name) { "class node has no internal name" }
        val matching = transformations
            .filter { it.matches(originalName) }
            .sortedWith(compareByDescending<TopologyClassTransformation> { it.priority }.thenBy { it.id })
        val applied = ArrayList<String>(matching.size)
        matching.forEach { transformation ->
            val changed = try {
                transformation.transform(classNode)
            } catch (failure: Throwable) {
                throw IllegalStateException(
                    "Topology transformation '${transformation.id}' failed for $originalName",
                    failure,
                )
            }
            check(classNode.name == originalName) {
                "Topology transformation '${transformation.id}' changed class identity from $originalName to ${classNode.name}"
            }
            if (changed) applied += transformation.id
        }
        return java.util.Collections.unmodifiableList(applied)
    }

    private fun unregister(transformation: TopologyClassTransformation) {
        transformations.remove(transformation)
    }

    private class Registration(
        private val owner: TopologyClassTransformer,
        private val transformation: TopologyClassTransformation,
    ) : AutoCloseable {
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) owner.unregister(transformation)
        }
    }
}
