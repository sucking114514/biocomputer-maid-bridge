package com.biofrontier.maidbridge.compat;

import com.biofrontier.maidbridge.BiocomputerMaidBridge;
import net.neoforged.fml.ModList;

import java.lang.reflect.Method;

/**
 * Carry On 零硬依赖软联动：
 * 禁止 Carry On 搬运 2x1x2 多方块「女仆休息站」，防止抱起单格导致多方块解体或丢失本体。
 */
public final class CarryOnCompat {
    private static final String STATION_ID = "biocomputer_maid_bridge:maid_rest_station";

    private CarryOnCompat() {}

    public static void registerBlacklist() {
        if (!ModList.get().isLoaded("carryon")) {
            return;
        }
        try {
            Class<?> listHandler = Class.forName("tschipp.carryon.common.config.ListHandler");
            Method addForbiddenTiles = listHandler.getMethod("addForbiddenTiles", String.class);
            addForbiddenTiles.invoke(null, STATION_ID);
            BiocomputerMaidBridge.LOGGER.info("Registered {} into Carry On blacklist.", STATION_ID);
        } catch (Throwable t) {
            BiocomputerMaidBridge.LOGGER.warn("Failed to register Carry On blacklist via reflection: {}", t.getMessage());
        }
    }
}
