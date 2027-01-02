package com.lingsan1225.maiddispatch.phone;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 能工智人「程序预设库」持久化存储（SavedData）：
 * 既保存玩家自定义保存并命名的拼图 JSON，也整合内置官方开箱即用预设，
 * 支持在同一世界/服务器内任意能工智人之间一键复用。
 */
public class ProgramPresetData extends SavedData {
    private static final String DATA_NAME = "biocomputer_maid_bridge_program_presets";
    public static final int MAX_CUSTOM_PRESETS = 64;
    /** AI 默认预设名 ASCII 规范前缀（展示层映射为本地化名称） */
    public static final String DEFAULT_AI_NAME_PREFIX = "AI Plan-";
    /** AI 默认预设描述 ASCII 规范 token（展示层映射为本地化描述） */
    public static final String DEFAULT_AI_DESC_TOKEN = "@ai_generated";
    private static final Pattern DEFAULT_AI_NAME_PATTERN = Pattern.compile("^AI Plan-(\\d+)$");

    /** 将存储的预设名转换为面向玩家的本地化组件（保留历史自定义名称原样显示）。 */
    public static Component displayNameComponent(@Nullable String rawName) {
        if (rawName == null || rawName.isEmpty()) {
            return Component.empty();
        }
        Matcher m = DEFAULT_AI_NAME_PATTERN.matcher(rawName);
        if (m.matches()) {
            return Component.translatable("gui.biocomputer_maid_bridge.preset.default_ai_name", m.group(1));
        }
        return Component.literal(rawName);
    }

    /** 将存储的预设描述转换为面向玩家的本地化组件（保留历史自定义描述原样显示）。 */
    public static Component displayDescComponent(@Nullable String rawDesc) {
        if (rawDesc == null || rawDesc.isBlank()) {
            return Component.empty();
        }
        if (DEFAULT_AI_DESC_TOKEN.equals(rawDesc.trim())) {
            return Component.translatable("gui.biocomputer_maid_bridge.preset.default_ai_desc");
        }
        return Component.literal(rawDesc);
    }

    public record PresetEntry(
        String name,
        String description,
        String author,
        String authorUuid,
        String programJson,
        boolean builtIn
    ) {
        public PresetEntry(String name, String description, String author, String programJson, boolean builtIn) {
            this(name, description, author, "", programJson, builtIn);
        }

        public boolean isOwnedBy(UUID playerUuid, String playerName) {
            if (builtIn) return false;
            if (authorUuid != null && !authorUuid.isBlank()) {
                return playerUuid != null && authorUuid.equals(playerUuid.toString());
            }
            // 兼容旧存档中尚未记录 AuthorUuid 的条目：按作者名校验
            return author != null && !author.isBlank() && playerName != null && author.equalsIgnoreCase(playerName);
        }

        public CompoundTag toTag() {
            CompoundTag tag = new CompoundTag();
            tag.putString("Name", name);
            tag.putString("Desc", description == null ? "" : description);
            tag.putString("Author", author == null ? "" : author);
            tag.putString("AuthorUuid", authorUuid == null ? "" : authorUuid);
            tag.putString("Json", programJson == null ? "" : programJson);
            tag.putBoolean("BuiltIn", builtIn);
            return tag;
        }

        public static PresetEntry fromTag(CompoundTag tag) {
            return new PresetEntry(
                tag.getString("Name"),
                tag.getString("Desc"),
                tag.getString("Author"),
                tag.getString("AuthorUuid"),
                tag.getString("Json"),
                tag.getBoolean("BuiltIn")
            );
        }
    }

    private final Map<String, PresetEntry> customPresets = new LinkedHashMap<>();

    /** 内置官方预设表（由数据包或默认内置初始化，不覆盖玩家同名自建预设以外的条目） */
    private static final Map<String, PresetEntry> BUILT_IN_PRESETS = new LinkedHashMap<>();

    public static void registerBuiltIn(PresetEntry entry) {
        if (entry != null && !entry.name().isBlank() && !entry.programJson().isBlank()) {
            BUILT_IN_PRESETS.put(entry.name(), entry);
        }
    }

    public static void clearBuiltIn() {
        BUILT_IN_PRESETS.clear();
    }

    public static ProgramPresetData get(ServerLevel anyLevel) {
        ServerLevel overworld = anyLevel.getServer().overworld();
        return overworld.getDataStorage().computeIfAbsent(
            new SavedData.Factory<>(ProgramPresetData::new, ProgramPresetData::load, null),
            DATA_NAME
        );
    }

    public ProgramPresetData() {}

    public static ProgramPresetData load(CompoundTag root, HolderLookup.Provider registries) {
        ProgramPresetData data = new ProgramPresetData();
        ListTag list = root.getList("Presets", Tag.TAG_COMPOUND);
        for (int i = 0; i < list.size(); i++) {
            PresetEntry entry = PresetEntry.fromTag(list.getCompound(i));
            if (!entry.name().isBlank()) {
                data.customPresets.put(entry.name(), entry);
            }
        }
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag root, HolderLookup.Provider registries) {
        ListTag list = new ListTag();
        for (PresetEntry entry : customPresets.values()) {
            list.add(entry.toTag());
        }
        root.put("Presets", list);
        return root;
    }

    public boolean isBuiltInName(String name) {
        return name != null && BUILT_IN_PRESETS.containsKey(name.trim());
    }

    public boolean hasCustomPreset(String name) {
        return name != null && customPresets.containsKey(name.trim());
    }

    public int customPresetCount() {
        return customPresets.size();
    }

    public boolean canModifyCustomPreset(String name, UUID playerUuid, String playerName, boolean isOp) {
        if (name == null) return false;
        PresetEntry existing = customPresets.get(name.trim());
        if (existing == null) return true;
        return isOp || existing.isOwnedBy(playerUuid, playerName);
    }

    public void saveCustomPreset(String name, String description, String author, String programJson) {
        saveCustomPreset(name, description, author, null, programJson);
    }

    public void saveCustomPreset(String name, String description, String author, UUID authorUuid, String programJson) {
        String cleanName = name == null ? "" : name.trim();
        if (cleanName.isBlank() || programJson == null || programJson.isBlank()) return;
        if (cleanName.length() > 36) cleanName = cleanName.substring(0, 36);
        String cleanDesc = description == null ? "" : description.trim();
        if (cleanDesc.length() > 96) cleanDesc = cleanDesc.substring(0, 96);
        if (!customPresets.containsKey(cleanName) && customPresets.size() >= MAX_CUSTOM_PRESETS) {
            return;
        }
        String uuidStr = authorUuid == null ? "" : authorUuid.toString();
        customPresets.put(cleanName, new PresetEntry(cleanName, cleanDesc, author, uuidStr, programJson, false));
        setDirty();
        BiocomputerMaidBridge.LOGGER.debug("Saved biocomputer program preset '{}' by {}", cleanName, author);
    }

    public boolean deleteCustomPreset(String name) {
        if (name == null) return false;
        boolean removed = customPresets.remove(name.trim()) != null;
        if (removed) setDirty();
        return removed;
    }

    public PresetEntry findPreset(String name) {
        if (name == null) return null;
        String clean = name.trim();
        if (customPresets.containsKey(clean)) return customPresets.get(clean);
        return BUILT_IN_PRESETS.get(clean);
    }

    public List<PresetEntry> listAllPresets() {
        List<PresetEntry> all = new ArrayList<>();
        // 先列官方内置模板，再列玩家自定义预设
        for (PresetEntry bi : BUILT_IN_PRESETS.values()) {
            if (!customPresets.containsKey(bi.name())) {
                all.add(bi);
            }
        }
        all.addAll(customPresets.values());
        return all;
    }

    public CompoundTag buildListTag() {
        CompoundTag root = new CompoundTag();
        ListTag list = new ListTag();
        for (PresetEntry entry : listAllPresets()) {
            CompoundTag t = new CompoundTag();
            t.putString("Name", entry.name());
            t.putString("Desc", entry.description());
            t.putString("Author", entry.author());
            t.putBoolean("BuiltIn", entry.builtIn());
            list.add(t);
        }
        root.put("List", list);
        return root;
    }
}
