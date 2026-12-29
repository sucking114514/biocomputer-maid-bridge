package com.lingsan1225.maiddispatch.data;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.api.MaidBridgeTaskRegistry;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimpleJsonResourceReloadListener;
import net.minecraft.util.GsonHelper;
import net.minecraft.util.profiling.ProfilerFiller;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 加载 data/<namespace>/biocomputer_maid_bridge/tasks/*.json
 * 允许整合包作者或其他车万女仆附属模组零代码注册新的可调度任务模式。
 *
 * JSON 格式示例：
 * {
 *   "alias": "lumberjack",
 *   "task_uid": "maid_lumberjack:chop_tree",
 *   "completion": "work_until_idle",   // 或 "continuous"
 *   "idle_timeout_ticks": 100,         // 默认 100 (5秒)
 *   "requires_main_hand_tool": true
 * }
 */
public class MaidBridgeTaskLoader extends SimpleJsonResourceReloadListener {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public MaidBridgeTaskLoader() {
        super(GSON, "biocomputer_maid_bridge/tasks");
    }

    @Override
    protected void apply(Map<ResourceLocation, JsonElement> objects, ResourceManager resourceManager, ProfilerFiller profiler) {
        List<MaidBridgeTaskRegistry.TaskSpec> loaded = new ArrayList<>();
        for (Map.Entry<ResourceLocation, JsonElement> entry : objects.entrySet()) {
            try {
                if (!entry.getValue().isJsonObject()) continue;
                JsonObject obj = entry.getValue().getAsJsonObject();
                String taskUidStr = GsonHelper.getAsString(obj, "task_uid");
                ResourceLocation taskUid = ResourceLocation.tryParse(taskUidStr);
                if (taskUid == null) {
                    BiocomputerMaidBridge.LOGGER.warn("Invalid task_uid '{}' in {}", taskUidStr, entry.getKey());
                    continue;
                }
                String alias = GsonHelper.getAsString(obj, "alias", entry.getKey().getPath());
                String compStr = GsonHelper.getAsString(obj, "completion", "work_until_idle");
                MaidBridgeTaskRegistry.CompletionKind kind = "continuous".equalsIgnoreCase(compStr)
                    ? MaidBridgeTaskRegistry.CompletionKind.CONTINUOUS
                    : MaidBridgeTaskRegistry.CompletionKind.WORK_UNTIL_IDLE;
                int idleTicks = Math.max(20, GsonHelper.getAsInt(obj, "idle_timeout_ticks", 100));
                boolean reqTool = GsonHelper.getAsBoolean(obj, "requires_main_hand_tool", false);
                loaded.add(new MaidBridgeTaskRegistry.TaskSpec(alias, taskUid, kind, idleTicks, reqTool, null));
            } catch (Exception ex) {
                BiocomputerMaidBridge.LOGGER.error("Failed to parse external maid task definition {}", entry.getKey(), ex);
            }
        }
        MaidBridgeTaskRegistry.replaceDatapackTasks(loaded);
        if (!loaded.isEmpty()) {
            BiocomputerMaidBridge.LOGGER.info("Loaded {} external maid bridge task definitions from datapacks", loaded.size());
        }
    }
}
