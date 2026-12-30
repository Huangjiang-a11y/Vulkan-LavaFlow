package dev.lavaflow.minecraft.shadow;

import dev.lavaflow.minecraft.MixinPluginUtil;

import java.util.Collection;

/**
 * 实体阴影渲染（{@code ShadowFeatureRenderer}）的优化开关与状态。
 *
 * <p>默认关闭，{@code -Dlavaflow.fastShadow=true} 手动开启；其他模组的 mixin 配置也声明了
 * {@code ShadowFeatureRenderer} 时放弃注入，避免两边抢同一个方法。
 *
 * <p>开启后只优化阴影顶点构建：去掉每顶点的 {@code Vector3f} 分配和重复矩阵读取，顶点位置、
 * UV、颜色、光照与法线保持原版一致，不改变阴影外观。
 */
public final class LavaFlowShadow {
    /** 手动开启开关：{@code -Dlavaflow.fastShadow=true}（缺省关闭）。 */
    public static final String ENABLE_PROPERTY = "lavaflow.fastShadow";

    /** 本模组注入的类；其他 mixin 配置也盯着它时由插件放弃注入，交给对方。 */
    private static final String[] MIXIN_TARGETS = {
            "net.minecraft.client.renderer.feature.ShadowFeatureRenderer",
    };

    private static volatile String status = "未加载";

    private LavaFlowShadow() {}

    /** 解析开关值：缺省关闭，只有 true/1/on/yes 才开启。 */
    public static boolean parseEnabled(String raw) {
        return MixinPluginUtil.parseEnabled(raw);
    }

    public static boolean propertyEnabled() {
        return parseEnabled(System.getProperty(ENABLE_PROPERTY));
    }

    /**
     * 其他 mixin 配置声明的目标类里，有没有我们即将注入的 {@code ShadowFeatureRenderer}。
     * 有就返回命中的类名，让插件放弃注入；只按类判断，宁可少优化也不和别人的注入抢同一个方法。
     */
    public static String conflictWith(Collection<String> otherTargets) {
        return MixinPluginUtil.conflictsWith(otherTargets, MIXIN_TARGETS);
    }

    public static void setStatus(String value) {
        status = value;
    }

    public static String status() {
        return status;
    }
}
