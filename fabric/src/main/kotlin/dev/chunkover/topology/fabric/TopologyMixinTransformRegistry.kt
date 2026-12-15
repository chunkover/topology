package dev.chunkover.topology.fabric

import dev.chunkover.topology.loader.TopologyClassTransformation
import dev.chunkover.topology.loader.TopologyClassTransformer
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * Shared transformation registry used by the early Mixin bootstrap hook.
 *
 * Transformations are registered during object initialization, before Mixin
 * invokes the config plugin. Only explicit, allowlisted Minecraft classes are
 * eligible; third-party MOD classes are never matched by this built-in rule.
 */
public object TopologyMixinTransformRegistry {
    @JvmField
    public val TRANSFORMER: TopologyClassTransformer = TopologyClassTransformer()

    init {
        TRANSFORMER.register(BlockEntityDirtyMarkTransformation)
    }
}

/**
 * Adds a conservative invalidation notification to BlockEntity#setChanged.
 *
 * The callback only advances an observed-data epoch. It does not claim that
 * every BlockEntity mutation calls setChanged(), and it never reads or mutates
 * world state from a worker thread.
 */
private object BlockEntityDirtyMarkTransformation : TopologyClassTransformation {
    override val id: String = "topology.fabric.block-entity-dirty-mark"
    override val priority: Int = 100

    override fun matches(internalName: String): Boolean =
        internalName == "net/minecraft/world/level/block/entity/BlockEntity" ||
            internalName == "net/minecraft/class_2586"

    override fun transform(classNode: ClassNode): Boolean {
        val method = classNode.methods.firstOrNull {
            it.name in setOf("setChanged", "method_11012") && it.desc == "()V"
        } ?: return false

        // Loom remaps the Java bridge method descriptor along with Minecraft
        // references. The injected descriptor must use the same namespace as
        // the transformed target class or the JVM will fail method resolution.
        val blockEntityDescriptor = when (classNode.name) {
            "net/minecraft/class_2586" -> "Lnet/minecraft/class_2586;"
            else -> "Lnet/minecraft/world/level/block/entity/BlockEntity;"
        }
        val callbackDescriptor = "($blockEntityDescriptor)V"
        val alreadyInjected = method.instructions.toArray().any { instruction ->
            instruction is MethodInsnNode &&
                instruction.owner == "dev/chunkover/topology/fabric/TopologyBlockEntityHooks" &&
                instruction.name == "onSetChanged" &&
                instruction.desc == callbackDescriptor
        }
        if (alreadyInjected) return false

        val callback = InsnList().apply {
            add(VarInsnNode(Opcodes.ALOAD, 0))
            add(
                MethodInsnNode(
                    Opcodes.INVOKESTATIC,
                    "dev/chunkover/topology/fabric/TopologyBlockEntityHooks",
                    "onSetChanged",
                    callbackDescriptor,
                    false,
                ),
            )
        }
        method.instructions.insert(callback)
        return true
    }
}
