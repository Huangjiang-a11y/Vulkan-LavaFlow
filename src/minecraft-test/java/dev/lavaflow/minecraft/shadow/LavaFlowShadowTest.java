package dev.lavaflow.minecraft.shadow;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 阴影优化开关与目标冲突判断的纯逻辑测试。 */
class LavaFlowShadowTest {
    @Test
    void switchDefaultsToOffAndAcceptsExplicitOnSpellings() {
        assertFalse(LavaFlowShadow.parseEnabled(null));
        assertFalse(LavaFlowShadow.parseEnabled(""));
        assertFalse(LavaFlowShadow.parseEnabled("false"));
        assertFalse(LavaFlowShadow.parseEnabled("0"));
        assertFalse(LavaFlowShadow.parseEnabled("off"));
        assertTrue(LavaFlowShadow.parseEnabled("true"));
        assertTrue(LavaFlowShadow.parseEnabled(" TRUE "));
        assertTrue(LavaFlowShadow.parseEnabled("1"));
        assertTrue(LavaFlowShadow.parseEnabled("on"));
        assertTrue(LavaFlowShadow.parseEnabled("Yes"));
    }

    @Test
    void conflictDetectsOtherModsTargetingShadowRenderer() {
        assertNull(LavaFlowShadow.conflictWith(null));
        assertNull(LavaFlowShadow.conflictWith(List.of()));
        assertNull(LavaFlowShadow.conflictWith(List.of("net.minecraft.client.renderer.GameRenderer",
                "com.example.UnrelatedMixin")));
        assertNull(LavaFlowShadow.conflictWith(List.of("net.minecraft.client.renderer.WeatherEffectRenderer")),
                "WeatherEffectRenderer 是另一个类，不会和 ShadowFeatureRenderer 的注入冲突");
        assertEquals("net.minecraft.client.renderer.feature.ShadowFeatureRenderer",
                LavaFlowShadow.conflictWith(List.of("net.minecraft.client.renderer.GameRenderer",
                        "net.minecraft.client.renderer.feature.ShadowFeatureRenderer")));
        assertEquals("net.minecraft.client.renderer.feature.ShadowFeatureRenderer",
                LavaFlowShadow.conflictWith(List.of(
                        "net/minecraft/client/renderer/feature/ShadowFeatureRenderer")));
        assertEquals("net.minecraft.client.renderer.feature.ShadowFeatureRenderer",
                LavaFlowShadow.conflictWith(List.of(
                        "net.minecraft.client.renderer.feature.ShadowFeatureRenderer$Submit")),
                "内部类也属于同一个阴影渲染器");
    }
}
