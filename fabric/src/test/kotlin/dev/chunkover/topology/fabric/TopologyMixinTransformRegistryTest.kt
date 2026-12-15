package dev.chunkover.topology.fabric

import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TopologyMixinTransformRegistryTest {
    @Test
    fun `named BlockEntity target uses named callback descriptor`() {
        val classNode = target("net/minecraft/world/level/block/entity/BlockEntity")

        val applied = TopologyMixinTransformRegistry.TRANSFORMER.transform(classNode)

        assertTrue("topology.fabric.block-entity-dirty-mark" in applied)
        assertEquals(
            "(Lnet/minecraft/world/level/block/entity/BlockEntity;)V",
            injectedCallback(classNode).desc,
        )
    }

    @Test
    fun `intermediary BlockEntity target uses intermediary callback descriptor`() {
        val classNode = target("net/minecraft/class_2586")

        val applied = TopologyMixinTransformRegistry.TRANSFORMER.transform(classNode)

        assertTrue("topology.fabric.block-entity-dirty-mark" in applied)
        assertEquals(
            "(Lnet/minecraft/class_2586;)V",
            injectedCallback(classNode).desc,
        )
    }

    @Test
    fun `named LevelChunk target instruments every block-state return path`() {
        val classNode = levelChunkTarget(
            "net/minecraft/world/level/chunk/LevelChunk",
            "setBlockState",
            "(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)Lnet/minecraft/world/level/block/state/BlockState;",
        )

        val applied = TopologyMixinTransformRegistry.TRANSFORMER.transform(classNode)

        assertTrue("topology.fabric.block-state-mutation-hint" in applied)
        assertEquals(2, mutationCallbacks(classNode).size)
        assertEquals(
            "(Lnet/minecraft/world/level/chunk/LevelChunk;)V",
            mutationCallbacks(classNode).first().desc,
        )
    }

    @Test
    fun `intermediary LevelChunk target uses intermediary method and callback descriptor`() {
        val classNode = levelChunkTarget(
            "net/minecraft/class_2818",
            "method_12010",
            "(Lnet/minecraft/class_2338;Lnet/minecraft/class_2680;I)Lnet/minecraft/class_2680;",
        )

        val applied = TopologyMixinTransformRegistry.TRANSFORMER.transform(classNode)

        assertTrue("topology.fabric.block-state-mutation-hint" in applied)
        assertEquals(2, mutationCallbacks(classNode).size)
        assertEquals(
            "(Lnet/minecraft/class_2818;)V",
            mutationCallbacks(classNode).first().desc,
        )
    }

    private fun levelChunkTarget(
        internalName: String,
        methodName: String,
        descriptor: String,
    ): ClassNode =
        ClassNode(Opcodes.ASM9).apply {
            version = Opcodes.V25
            access = Opcodes.ACC_PUBLIC
            name = internalName
            superName = "java/lang/Object"
            methods.add(
                MethodNode(Opcodes.ACC_PUBLIC, methodName, descriptor, null, null).apply {
                    instructions.add(InsnNode(Opcodes.ACONST_NULL))
                    instructions.add(InsnNode(Opcodes.ARETURN))
                    instructions.add(InsnNode(Opcodes.ACONST_NULL))
                    instructions.add(InsnNode(Opcodes.ARETURN))
                },
            )
        }

    private fun mutationCallbacks(classNode: ClassNode): List<MethodInsnNode> =
        classNode.methods.single().instructions.toArray()
            .filterIsInstance<MethodInsnNode>()
            .filter { it.name == "onSetBlockState" }

    private fun target(internalName: String): ClassNode =
        ClassNode(Opcodes.ASM9).apply {
            version = Opcodes.V25
            access = Opcodes.ACC_PUBLIC
            name = internalName
            superName = "java/lang/Object"
            methods.add(
                MethodNode(Opcodes.ACC_PUBLIC, "setChanged", "()V", null, null).apply {
                    instructions.add(InsnNode(Opcodes.RETURN))
                },
            )
        }

    private fun injectedCallback(classNode: ClassNode): MethodInsnNode =
        classNode.methods.single().instructions.toArray()
            .filterIsInstance<MethodInsnNode>()
            .single { it.name == "onSetChanged" }
}
