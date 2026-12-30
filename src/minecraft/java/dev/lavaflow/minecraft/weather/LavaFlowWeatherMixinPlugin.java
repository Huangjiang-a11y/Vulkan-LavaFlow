package dev.lavaflow.minecraft.weather;

import dev.lavaflow.minecraft.ToggleMixinPlugin;

import java.util.List;
import java.util.Set;

/**
 * 门控天气渲染优化的 mixin：默认关闭，{@code -Dlavaflow.fastWeather=true} 开启；
 * 开发开关 {@code -Dlavaflow.disable=true} 与其他模组注入 {@code WeatherEffectRenderer}
 * 时放弃注入，理由见 {@link dev.lavaflow.minecraft.ToggleMixinPlugin}。
 */
public final class LavaFlowWeatherMixinPlugin extends ToggleMixinPlugin {
    private static final List<String> MIXINS = List.of("WeatherEffectRendererMixin");

    @Override protected boolean requested() { return LavaFlowWeather.propertyEnabled(); }
    @Override protected String defaultOffStatus() { return "关（默认；-Dlavaflow.fastWeather=true 开启）"; }
    @Override protected String enabledStatus() {
        return "开（保留雨柱 " + LavaFlowWeather.KEEP_PERCENT + "%）";
    }
    @Override protected void setStatus(String status) { LavaFlowWeather.setStatus(status); }
    @Override protected String findConflict(Set<String> otherTargets) { return LavaFlowWeather.conflictWith(otherTargets); }
    @Override protected List<String> mixins() { return MIXINS; }
}
