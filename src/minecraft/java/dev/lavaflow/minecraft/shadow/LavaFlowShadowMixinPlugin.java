package dev.lavaflow.minecraft.shadow;

import dev.lavaflow.minecraft.ToggleMixinPlugin;

import java.util.List;
import java.util.Set;

/**
 * 门控实体阴影优化的 mixin：默认关闭，{@code -Dlavaflow.fastShadow=true} 开启；
 * 开发开关 {@code -Dlavaflow.disable=true} 与其他模组注入 {@code ShadowFeatureRenderer}
 * 时放弃注入，理由见 {@link dev.lavaflow.minecraft.ToggleMixinPlugin}。
 */
public final class LavaFlowShadowMixinPlugin extends ToggleMixinPlugin {
    private static final List<String> MIXINS = List.of("ShadowFeatureRendererMixin");

    @Override protected boolean requested() { return LavaFlowShadow.propertyEnabled(); }
    @Override protected String defaultOffStatus() { return "关（默认；-Dlavaflow.fastShadow=true 开启）"; }
    @Override protected String enabledStatus() { return "开"; }
    @Override protected void setStatus(String status) { LavaFlowShadow.setStatus(status); }
    @Override protected String findConflict(Set<String> otherTargets) { return LavaFlowShadow.conflictWith(otherTargets); }
    @Override protected List<String> mixins() { return MIXINS; }
}
