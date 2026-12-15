package dev.chunkover.topology.loader

import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TopologyClassTransformerTest {
    @Test
    fun appliesMatchingTransformationsInDeterministicPriorityOrder() {
        val transformer = TopologyClassTransformer()
        val calls = mutableListOf<String>()
        transformer.register(fieldTransformation("topology.low", 1, calls))
        transformer.register(fieldTransformation("topology.zeta", 5, calls))
        transformer.register(fieldTransformation("topology.alpha", 5, calls))

        val result = transformer.transform(emptyClass("example/Target"))

        assertEquals(
            listOf("topology.alpha", "topology.zeta", "topology.low"),
            calls,
        )
        assertEquals(calls, result.appliedTransformations)
        assertTrue(result.changed)
        val transformed = ClassNode()
        org.objectweb.asm.ClassReader(result.bytecode).accept(transformed, 0)
        assertEquals(
            listOf("topology_alpha", "topology_zeta", "topology_low"),
            transformed.fields.map { it.name },
        )
    }

    @Test
    fun leavesUnmatchedClassBytecodeUntouched() {
        val transformer = TopologyClassTransformer()
        transformer.register(fieldTransformation("topology.target-only", 0, mutableListOf()))
        val original = emptyClass("example/Other")

        val result = transformer.transform(original)

        assertSame(original, result.bytecode)
        assertEquals("example/Other", result.className)
        assertTrue(result.appliedTransformations.isEmpty())
        assertTrue(!result.changed)
    }

    @Test
    fun rejectsDuplicateTransformationIdsAndSupportsUnregistration() {
        val transformer = TopologyClassTransformer()
        val first = fieldTransformation("topology.unique", 0, mutableListOf())
        val registration = transformer.register(first)

        assertFailsWith<IllegalArgumentException> {
            transformer.register(fieldTransformation("topology.unique", 1, mutableListOf()))
        }
        assertEquals(listOf("topology.unique"), transformer.registeredTransformations())

        registration.close()
        registration.close()
        assertTrue(transformer.registeredTransformations().isEmpty())
    }

    @Test
    fun wrapsTransformationFailureWithClassAndTransformationIdentity() {
        val transformer = TopologyClassTransformer()
        transformer.register(object : TopologyClassTransformation {
            override val id: String = "topology.broken"
            override fun matches(internalName: String): Boolean = internalName == "example/Target"
            override fun transform(classNode: ClassNode): Boolean {
                error("deliberate test failure")
            }
        })

        val failure = assertFailsWith<IllegalStateException> {
            transformer.transform(emptyClass("example/Target"))
        }
        assertTrue(failure.message.orEmpty().contains("topology.broken"))
        assertTrue(failure.message.orEmpty().contains("example/Target"))
        assertTrue(failure.cause?.message.orEmpty().contains("deliberate test failure"))
    }

    private fun fieldTransformation(
        id: String,
        priority: Int,
        calls: MutableList<String>,
    ): TopologyClassTransformation = object : TopologyClassTransformation {
        override val id: String = id
        override val priority: Int = priority

        override fun matches(internalName: String): Boolean = internalName == "example/Target"

        override fun transform(classNode: ClassNode): Boolean {
            calls += id
            classNode.fields.add(
                FieldNode(
                    Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
                    id.replace('.', '_'),
                    "I",
                    null,
                    null,
                ),
            )
            return true
        }
    }

    private fun emptyClass(internalName: String): ByteArray {
        val writer = ClassWriter(0)
        writer.visit(
            Opcodes.V25,
            Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER,
            internalName,
            null,
            "java/lang/Object",
            null,
        )
        writer.visitEnd()
        return writer.toByteArray()
    }
}
