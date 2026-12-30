package dev.lavaflow.minecraft;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Shared gating for opt-in feature mixin configs: off by default, suppressed by
 * {@code -Dlavaflow.disable=true}, and cancelled when another mod targets the same classes.
 * Mixins are returned from {@link #getMixins()} rather than listed in the JSON so a disabled
 * feature never injects anything.
 */
public abstract class ToggleMixinPlugin implements IMixinConfigPlugin {
    private boolean enabled;
    private boolean conflictChecked;

    protected abstract boolean requested();

    protected abstract String defaultOffStatus();

    protected abstract String enabledStatus();

    protected abstract void setStatus(String status);

    protected abstract String findConflict(Set<String> otherTargets);

    protected abstract List<String> mixins();

    @Override
    public final void onLoad(String mixinPackage) {
        if (!requested()) {
            enabled = false;
            setStatus(defaultOffStatus());
        } else if (dev.lavaflow.minecraft.vulkan.LavaFlowLog.flag("lavaflow.disable")) {
            enabled = false;
            setStatus("关（-Dlavaflow.disable=true）");
        } else {
            enabled = true;
            setStatus(enabledStatus());
        }
    }

    @Override
    public final boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return enabled;
    }

    @Override
    public final void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
        if (!enabled || conflictChecked) return;
        conflictChecked = true;
        String conflict = findConflict(otherTargets);
        if (conflict != null) {
            enabled = false;
            setStatus("关（其他模组已注入 " + conflict + "）");
        }
    }

    @Override public final String getRefMapperConfig() { return null; }

    @Override
    public final List<String> getMixins() {
        return enabled ? mixins() : Collections.emptyList();
    }

    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
    @Override public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
