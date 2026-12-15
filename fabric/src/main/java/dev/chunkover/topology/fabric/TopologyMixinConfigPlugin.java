package dev.chunkover.topology.fabric;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Connects the loader-independent ASM pipeline to Fabric's Mixin lifecycle.
 *
 * Mixin supplies the target ClassNode before applying each mixin. Topology
 * transforms are therefore restricted to classes already in an explicitly
 * configured Mixin target set; this is not a global transformer for arbitrary
 * MOD or JVM classes.
 */
public final class TopologyMixinConfigPlugin implements IMixinConfigPlugin {
    private static final Logger LOGGER =
        Logger.getLogger("Topology/MixinTransform");
    private final Set<String> transformedTargets =
        ConcurrentHashMap.newKeySet();

    @Override
    public void onLoad(String mixinPackage) {
        LOGGER.info("Topology ASM transformation hook initialized");
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
        // The Mixin configuration remains the authority for target selection.
    }

    @Override
    public java.util.List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(
        String targetClassName,
        ClassNode targetClass,
        String mixinClassName,
        IMixinInfo mixinInfo
    ) {
        if (!transformedTargets.add(targetClassName)) {
            return;
        }
        try {
            var applied = TopologyMixinTransformRegistry.TRANSFORMER.transform(targetClass);
            if (!applied.isEmpty()) {
                LOGGER.info(
                    "Applied Topology transformations " + applied + " to " + targetClassName
                );
            }
        } catch (RuntimeException failure) {
            transformedTargets.remove(targetClassName);
            throw failure;
        }
    }

    @Override
    public void postApply(
        String targetClassName,
        ClassNode targetClass,
        String mixinClassName,
        IMixinInfo mixinInfo
    ) {
        // Transformations run before the configured mixins are applied.
    }
}
