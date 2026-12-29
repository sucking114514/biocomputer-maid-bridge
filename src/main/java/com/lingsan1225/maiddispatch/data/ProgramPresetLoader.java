package com.lingsan1225.maiddispatch.data;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.phone.ProgramPresetData;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimpleJsonResourceReloadListener;
import net.minecraft.util.profiling.ProfilerFiller;

import java.util.Map;

/**
 * 数据包加载器：自动扫描 data/<ns>/biocomputer_maid_bridge/program_presets/*.json
 * 将官方或整合包预制的能工智人程序模板注册进程序预设库。
 */
public class ProgramPresetLoader extends SimpleJsonResourceReloadListener {
    private static final Gson GSON = new GsonBuilder().create();
    private static final String FOLDER = "biocomputer_maid_bridge/program_presets";

    public ProgramPresetLoader() {
        super(GSON, FOLDER);
    }

    @Override
    protected void apply(Map<ResourceLocation, JsonElement> objects, ResourceManager manager, ProfilerFiller profiler) {
        ProgramPresetData.clearBuiltIn();
        int loaded = 0;
        for (Map.Entry<ResourceLocation, JsonElement> entry : objects.entrySet()) {
            try {
                if (!entry.getValue().isJsonObject()) continue;
                JsonObject obj = entry.getValue().getAsJsonObject();
                String name = obj.has("name") ? obj.get("name").getAsString() : entry.getKey().getPath();
                String desc = obj.has("description") ? obj.get("description").getAsString() : "";
                String author = obj.has("author") ? obj.get("author").getAsString() : "Official";
                String programJson;
                if (obj.has("program") && obj.get("program").isJsonObject()) {
                    programJson = GSON.toJson(obj.get("program"));
                } else if (obj.has("program_json") && obj.get("program_json").isJsonPrimitive()) {
                    programJson = obj.get("program_json").getAsString();
                } else {
                    continue;
                }
                ProgramPresetData.registerBuiltIn(new ProgramPresetData.PresetEntry(name, desc, author, programJson, true));
                loaded++;
            } catch (Exception e) {
                BiocomputerMaidBridge.LOGGER.warn("Failed to load program preset {}: {}", entry.getKey(), e.getMessage());
            }
        }
        BiocomputerMaidBridge.LOGGER.info("Loaded {} built-in biocomputer program preset(s).", loaded);
    }
}
