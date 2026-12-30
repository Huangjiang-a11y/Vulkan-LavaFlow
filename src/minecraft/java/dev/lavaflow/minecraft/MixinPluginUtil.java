package dev.lavaflow.minecraft;

import java.util.Collection;

/**
 * Shared utilities for LavaFlow's conditional mixin configuration plugins.
 */
public final class MixinPluginUtil {
    private MixinPluginUtil() {}

    /**
     * Returns whether a class with the given binary name is available on the classpath without
     * initialising it. Uses a resource lookup rather than {@code Class.forName} so that no static
     * initialisers run and the method is safe to call from mixin {@code onLoad}.
     */
    public static boolean isClassPresent(String binaryName) {
        String resource = binaryName.replace('.', '/') + ".class";
        ClassLoader loader = MixinPluginUtil.class.getClassLoader();
        if (loader != null && loader.getResource(resource) != null) return true;
        return ClassLoader.getSystemClassLoader().getResource(resource) != null;
    }

    /** Parses an opt-in feature switch: off unless the value is true/1/on/yes. */
    public static boolean parseEnabled(String raw) {
        if (raw == null) return false;
        String value = raw.trim();
        return value.equalsIgnoreCase("true") || value.equals("1")
                || value.equalsIgnoreCase("on") || value.equalsIgnoreCase("yes");
    }

    /**
     * Returns the first class in {@code otherTargets} matching one of {@code ownTargets}, or
     * {@code null}. Nested classes count as their outer class.
     */
    public static String conflictsWith(Collection<String> otherTargets, String... ownTargets) {
        if (otherTargets == null) return null;
        for (String target : otherTargets) {
            if (target == null) continue;
            String normalized = target.replace('/', '.');
            for (String mine : ownTargets) {
                if (mine.equals(normalized) || normalized.startsWith(mine + "$")) return mine;
            }
        }
        return null;
    }
}
