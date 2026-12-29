package com.lingsan1225.maiddispatch.compat;

import net.neoforged.fml.ModList;

/**
 * 可选联动模组运行期探测中心（零第三方类 import，任何环境下安全加载）。
 * 本模组仅硬依赖 {@code touhou_little_maid}；{@code create}、{@code create_biotech}、
 * {@code sophisticatedbackpacks} 等均为可选软依赖。
 */
public final class ModCompat {
    public static final String STATE_RUNNING = "running";
    public static final String STATE_STOPPED = "stopped";
    public static final String STATE_ERROR = "error";

    private ModCompat() {}

    public static boolean isCreateLoaded() {
        return ModList.get().isLoaded("create");
    }

    public static boolean isBiotechLoaded() {
        return ModList.get().isLoaded("create_biotech");
    }

    public static boolean isSophisticatedBackpacksLoaded() {
        return ModList.get().isLoaded("sophisticatedbackpacks");
    }

    public static boolean isPatchouliLoaded() {
        return ModList.get().isLoaded("patchouli");
    }
}
