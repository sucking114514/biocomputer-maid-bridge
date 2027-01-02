package com.lingsan1225.maiddispatch.phone;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.saveddata.SavedData;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 玩家自定义「补给套组（Supply Kit）」持久化数据（挂在主世界 SavedData，按玩家 UUID 隔离）。
 * 每个套组保存名称与若干带完整组件（如 TACZ 子弹口径、附魔、药水）的物品条目及数量。
 * 新玩家首次打开时自动赠送 2 套可自由修改/删除的官方示例套组。
 */
public class SupplyKitData extends SavedData {
    private static final String DATA_NAME = "biocomputer_maid_bridge_supply_kits";
    public static final int MAX_KITS_PER_PLAYER = 24;
    public static final int MAX_ITEMS_PER_KIT = 16;
    public static final int MAX_KIT_NAME_LENGTH = 32;
    public static final String DEFAULT_KIT_ID_EXPLORE = "default_explore";
    public static final String DEFAULT_KIT_ID_CREATE = "default_create";
    /** 默认补给套组名称 ASCII 规范 token（展示层按客户端语言翻译） */
    public static final String DEFAULT_KIT_TOKEN_EXPLORE = "@default_explore";
    public static final String DEFAULT_KIT_TOKEN_CREATE = "@default_create";

    @Nullable
    public static String defaultTokenForId(@Nullable String id) {
        if (DEFAULT_KIT_ID_EXPLORE.equals(id)) return DEFAULT_KIT_TOKEN_EXPLORE;
        if (DEFAULT_KIT_ID_CREATE.equals(id)) return DEFAULT_KIT_TOKEN_CREATE;
        return null;
    }

    public static boolean usesDefaultToken(@Nullable SupplyKit kit) {
        if (kit == null) return false;
        String raw = kit.name() == null ? "" : kit.name().trim();
        if (DEFAULT_KIT_TOKEN_EXPLORE.equals(raw) || DEFAULT_KIT_TOKEN_CREATE.equals(raw)) {
            return true;
        }
        return raw.isEmpty() && defaultTokenForId(kit.id()) != null;
    }

    public static Component displayNameComponent(@Nullable SupplyKit kit) {
        if (kit == null) return Component.empty();
        String raw = kit.name() == null ? "" : kit.name().trim();
        if (DEFAULT_KIT_TOKEN_EXPLORE.equals(raw) || (raw.isEmpty() && DEFAULT_KIT_ID_EXPLORE.equals(kit.id()))) {
            return Component.translatable("gui.biocomputer_maid_bridge.phone.default_kit.explore");
        }
        if (DEFAULT_KIT_TOKEN_CREATE.equals(raw) || (raw.isEmpty() && DEFAULT_KIT_ID_CREATE.equals(kit.id()))) {
            return Component.translatable("gui.biocomputer_maid_bridge.phone.default_kit.create");
        }
        return Component.literal(raw);
    }

    public static String displayNameString(@Nullable SupplyKit kit) {
        return displayNameComponent(kit).getString();
    }

    public record KitItemEntry(CompoundTag stackTag, int count) {
        public CompoundTag toTag() {
            CompoundTag t = new CompoundTag();
            if (stackTag != null && !stackTag.isEmpty()) {
                t.put("Stack", stackTag.copy());
            }
            t.putInt("Count", Math.max(1, Math.min(999, count)));
            return t;
        }

        public static KitItemEntry fromTag(CompoundTag t) {
            CompoundTag st = t.contains("Stack", Tag.TAG_COMPOUND) ? t.getCompound("Stack").copy() : new CompoundTag();
            int cnt = Math.max(1, Math.min(999, t.getInt("Count")));
            return new KitItemEntry(st, cnt);
        }
    }

    public record SupplyKit(String id, String name, List<KitItemEntry> items) {
        public CompoundTag toTag() {
            CompoundTag t = new CompoundTag();
            t.putString("Id", id == null ? "" : id);
            t.putString("Name", name == null ? "" : name);
            ListTag list = new ListTag();
            if (items != null) {
                for (KitItemEntry e : items) {
                    if (e.stackTag() != null && !e.stackTag().isEmpty()) {
                        list.add(e.toTag());
                    }
                }
            }
            t.put("Items", list);
            return t;
        }

        public static SupplyKit fromTag(CompoundTag t) {
            String id = t.getString("Id");
            if (id.isBlank()) id = UUID.randomUUID().toString();
            String name = t.getString("Name");
            ListTag list = t.getList("Items", Tag.TAG_COMPOUND);
            List<KitItemEntry> entries = new ArrayList<>();
            for (int i = 0; i < list.size() && entries.size() < MAX_ITEMS_PER_KIT; i++) {
                KitItemEntry e = KitItemEntry.fromTag(list.getCompound(i));
                if (!e.stackTag().isEmpty()) {
                    entries.add(e);
                }
            }
            return new SupplyKit(id, name, entries);
        }
    }

    private final Map<UUID, LinkedHashMap<String, SupplyKit>> kitsByPlayer = new HashMap<>();

    public static SupplyKitData get(ServerLevel anyLevel) {
        ServerLevel overworld = anyLevel.getServer().overworld();
        return overworld.getDataStorage().computeIfAbsent(
            new SavedData.Factory<>(SupplyKitData::new, SupplyKitData::load, null),
            DATA_NAME
        );
    }

    public SupplyKitData() {}

    public static SupplyKitData load(CompoundTag root, HolderLookup.Provider registries) {
        SupplyKitData data = new SupplyKitData();
        CompoundTag players = root.getCompound("Players");
        for (String uuidStr : players.getAllKeys()) {
            UUID pid;
            try {
                pid = UUID.fromString(uuidStr);
            } catch (IllegalArgumentException ignored) {
                continue;
            }
            ListTag kitList = players.getList(uuidStr, Tag.TAG_COMPOUND);
            LinkedHashMap<String, SupplyKit> map = new LinkedHashMap<>();
            for (int i = 0; i < kitList.size(); i++) {
                SupplyKit kit = SupplyKit.fromTag(kitList.getCompound(i));
                map.put(kit.id(), kit);
            }
            data.kitsByPlayer.put(pid, map);
        }
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag root, HolderLookup.Provider registries) {
        CompoundTag players = new CompoundTag();
        for (Map.Entry<UUID, LinkedHashMap<String, SupplyKit>> entry : kitsByPlayer.entrySet()) {
            ListTag list = new ListTag();
            for (SupplyKit kit : entry.getValue().values()) {
                list.add(kit.toTag());
            }
            players.put(entry.getKey().toString(), list);
        }
        root.put("Players", players);
        return root;
    }

    public List<SupplyKit> getOrInitKits(ServerLevel level, UUID playerUuid) {
        LinkedHashMap<String, SupplyKit> map = kitsByPlayer.get(playerUuid);
        if (map == null) {
            map = createDefaultKits(level.registryAccess());
            kitsByPlayer.put(playerUuid, map);
            setDirty();
        }
        return new ArrayList<>(map.values());
    }

    public void saveKit(ServerLevel level, UUID playerUuid, SupplyKit kit) {
        if (kit == null || kit.name() == null || kit.name().isBlank()) return;
        String cleanName = kit.name().trim();
        if (cleanName.length() > MAX_KIT_NAME_LENGTH) {
            cleanName = cleanName.substring(0, MAX_KIT_NAME_LENGTH);
        }
        LinkedHashMap<String, SupplyKit> map = kitsByPlayer.computeIfAbsent(
            playerUuid, k -> createDefaultKits(level.registryAccess())
        );
        String id = (kit.id() == null || kit.id().isBlank()) ? UUID.randomUUID().toString() : kit.id().trim();
        if (id.length() > 64) {
            id = id.substring(0, 64);
        }
        if (!map.containsKey(id) && map.size() >= MAX_KITS_PER_PLAYER) {
            return;
        }
        List<KitItemEntry> sanitized = new ArrayList<>();
        for (KitItemEntry e : kit.items()) {
            if (sanitized.size() >= MAX_ITEMS_PER_KIT) break;
            if (e.stackTag() != null && !e.stackTag().isEmpty()) {
                sanitized.add(new KitItemEntry(e.stackTag().copy(), Math.max(1, Math.min(999, e.count()))));
            }
        }
        map.put(id, new SupplyKit(id, cleanName, sanitized));
        setDirty();
    }

    public void deleteKit(ServerLevel level, UUID playerUuid, String kitId) {
        LinkedHashMap<String, SupplyKit> map = kitsByPlayer.get(playerUuid);
        if (map != null && map.remove(kitId) != null) {
            setDirty();
        }
    }

    public CompoundTag buildSyncTag(ServerLevel level, UUID playerUuid) {
        CompoundTag out = new CompoundTag();
        ListTag list = new ListTag();
        for (SupplyKit kit : getOrInitKits(level, playerUuid)) {
            list.add(kit.toTag());
        }
        out.put("Kits", list);
        return out;
    }

    private static LinkedHashMap<String, SupplyKit> createDefaultKits(HolderLookup.Provider registries) {
        LinkedHashMap<String, SupplyKit> defaults = new LinkedHashMap<>();

        List<KitItemEntry> explore = new ArrayList<>();
        addIfPresent(registries, explore, "minecraft:cooked_beef", 16);
        addIfPresent(registries, explore, "minecraft:torch", 32);
        addIfPresent(registries, explore, "minecraft:cobblestone", 64);
        addIfPresent(registries, explore, "minecraft:oak_log", 16);
        defaults.put(DEFAULT_KIT_ID_EXPLORE, new SupplyKit(DEFAULT_KIT_ID_EXPLORE, DEFAULT_KIT_TOKEN_EXPLORE, explore));

        List<KitItemEntry> createKit = new ArrayList<>();
        addIfPresent(registries, createKit, "create:shaft", 32);
        addIfPresent(registries, createKit, "create:cogwheel", 16);
        addIfPresent(registries, createKit, "create:large_cogwheel", 8);
        addIfPresent(registries, createKit, "create:andesite_casing", 16);
        addIfPresent(registries, createKit, "create:wrench", 1);
        if (!createKit.isEmpty()) {
            defaults.put(DEFAULT_KIT_ID_CREATE, new SupplyKit(DEFAULT_KIT_ID_CREATE, DEFAULT_KIT_TOKEN_CREATE, createKit));
        }
        return defaults;
    }

    private static void addIfPresent(HolderLookup.Provider registries, List<KitItemEntry> out, String itemId, int count) {
        ResourceLocation rl = ResourceLocation.tryParse(itemId);
        if (rl == null || !BuiltInRegistries.ITEM.containsKey(rl)) return;
        Item item = BuiltInRegistries.ITEM.get(rl);
        var saved = new ItemStack(item, 1).saveOptional(registries);
        if (saved instanceof CompoundTag ct && !ct.isEmpty()) {
            out.add(new KitItemEntry(ct, count));
        }
    }
}
