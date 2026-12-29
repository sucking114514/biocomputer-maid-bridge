package com.lingsan1225.maiddispatch.phone;

import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.server.level.ServerLevel;

/**
 * 休息站 AI 自然语言调度上下文快照构建器（零 Create / Create: Biotech 依赖，
 * 未安装能工智人或机械动力时依然可完整驱动 Progravity AI 休息站派单）。
 */
public final class AiStationContextBuilder {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private AiStationContextBuilder() {}

    public static String buildStationContextJson(ServerLevel level, MaidRestStationBlockEntity station, String stationKey) {
        JsonObject root = new JsonObject();
        root.addProperty("type", "station");
        root.addProperty("contactKey", stationKey);
        root.addProperty("stationName", station.getStationName());
        root.addProperty("dimension", level.dimension().location().toString());
        root.addProperty("idleMaids", station.getIdleWorkingMaidCount(level));
        root.addProperty("totalMaids", station.getBoundMaids().size());
        root.addProperty("queueSize", station.getQueueSize());
        root.addProperty("hasWarpUpgrade", station.hasWarpDispatchUpgrade());
        root.addProperty("workspaceBoxCount", station.getWorkspaceBoxCount());
        root.addProperty("craftingPolicy", station.getCraftingPolicy().getSerializedName());
        root.addProperty("combatSupportActive", station.getActiveCombatSupportCount(level));

        boolean hasCreate = ModCompat.isCreateLoaded();
        JsonArray cmds = new JsonArray();
        for (PhoneSyncPayloads.StationCommand cmd : PhoneSyncPayloads.StationCommand.values()) {
            if (cmd == PhoneSyncPayloads.StationCommand.BLOCK_INTERACT
                || cmd == PhoneSyncPayloads.StationCommand.BLOCK_SNEAK_INTERACT
                || cmd == PhoneSyncPayloads.StationCommand.WITHDRAW
                || cmd == PhoneSyncPayloads.StationCommand.COURIER_SORT
                || cmd == PhoneSyncPayloads.StationCommand.TORCH) {
                continue;
            }
            if (!hasCreate && cmd == PhoneSyncPayloads.StationCommand.BUILD_SCHEMATIC) {
                continue;
            }
            JsonObject c = new JsonObject();
            c.addProperty("id", cmd.name());
            c.addProperty("name", cmd.displayName());
            c.addProperty("destructive", cmd.isDestructive());
            cmds.add(c);
        }
        root.add("commands", cmds);
        return GSON.toJson(root);
    }
}
