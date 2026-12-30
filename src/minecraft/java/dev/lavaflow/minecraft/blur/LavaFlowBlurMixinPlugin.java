package dev.lavaflow.minecraft.blur;

import dev.lavaflow.minecraft.ToggleMixinPlugin;

import java.util.List;
import java.util.Set;

/**
 * 门控半分辨率界面模糊的 mixin：默认关闭，{@code -Dlavaflow.halfResBlur=true} 开启；
 * 开发开关 {@code -Dlavaflow.disable=true} 与其他模组注入 {@code PostChain}/{@code PostPass}
 * 时放弃注入，理由见 {@link dev.lavaflow.minecraft.ToggleMixinPlugin}。
 */
public final class LavaFlowBlurMixinPlugin extends ToggleMixinPlugin {
    private static final List<String> MIXINS = List.of(
            "PostChainBlurMixin",
            "PostPassBlurAccessor",
            "PostPassBlurMixin");

    @Override protected boolean requested() { return LavaFlowBlur.propertyEnabled(); }
    @Override protected String defaultOffStatus() { return "关（默认；-Dlavaflow.halfResBlur=true 开启）"; }
    @Override protected String enabledStatus() { return "开"; }
    @Override protected void setStatus(String status) { LavaFlowBlur.setStatus(status); }
    @Override protected String findConflict(Set<String> otherTargets) { return LavaFlowBlur.conflictWith(otherTargets); }
    @Override protected List<String> mixins() { return MIXINS; }
}
