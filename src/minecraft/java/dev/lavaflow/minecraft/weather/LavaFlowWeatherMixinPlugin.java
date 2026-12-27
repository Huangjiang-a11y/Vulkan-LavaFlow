package dev.lavaflow.minecraft.weather;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * 门控天气渲染优化的 mixin：
 * <ul>
 *   <li>默认关闭，{@code -Dlavaflow.fastWeather=true} 手动开启；</li>
 *   <li>开发开关 {@code -Dlavaflow.disable=true}（保留原版后端对比）时也不动原版天气；</li>
 *   <li>其他模组的 mixin 配置也声明了 {@code WeatherEffectRenderer} 时放弃注入，
 *       让对方的修改原样生效。</li>
 * </ul>
 * mixin 不写在 {@code lavaflow-weather.mixins.json} 的 {@code client} 列表里，而是由
 * {@link #getMixins()} 返回，理由与模糊优化相同：默认关闭或冲突时在 {@code postInitialise}
 * 返回空列表，才是真正不注入。
 */
public final class LavaFlowWeatherMixinPlugin implements IMixinConfigPlugin {
    private static final List<String> MIXINS = List.of("WeatherEffectRendererMixin");

    private boolean enabled;
    private boolean conflictChecked;

    @Override
    public void onLoad(String mixinPackage) {
        if (!LavaFlowWeather.propertyEnabled()) {
            enabled = false;
            LavaFlowWeather.setStatus("关（默认；-Dlavaflow.fastWeather=true 开启）");
        } else if (Boolean.getBoolean("lavaflow.disable")) {
            enabled = false;
            LavaFlowWeather.setStatus("关（-Dlavaflow.disable=true）");
        } else {
            enabled = true;
            LavaFlowWeather.setStatus("开（保留雨柱 " + LavaFlowWeather.keepPercent() + "%）");
        }
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return enabled;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
        if (!enabled || conflictChecked) return;
        conflictChecked = true;
        String conflict = LavaFlowWeather.conflictWith(otherTargets);
        if (conflict != null) {
            enabled = false;
            LavaFlowWeather.setStatus("关（其他模组已注入 " + conflict + "）");
        }
    }

    @Override public String getRefMapperConfig() { return null; }
    @Override public List<String> getMixins() {
        return enabled ? MIXINS : Collections.emptyList();
    }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
    @Override public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
