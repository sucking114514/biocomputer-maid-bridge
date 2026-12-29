package com.lingsan1225.maiddispatch.data;

import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.saveddata.SavedData;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;

/**
 * 维度级区块采矿起始高度锚点（SavedData）：
 * 按当前维度 + {@link ChunkPos} 持久化首次开挖解析出的 {@code resolvedStartY}，
 * 后续同区块任意采矿任务无条件复用该锚点，彻底杜绝多次任务把既有旋转阶梯逐次下切 1 格。
 * 与 {@link MaidTerminalData} 中途续挖进度解耦，清理订单/中途进度时绝不清除此锚点。
 */
public class ChunkMiningAnchorData extends SavedData {
    private static final String DATA_NAME = "biocomputer_maid_bridge_chunk_mining_anchors";

    private final Map<Long, Integer> startYByChunk = new HashMap<>();

    public static ChunkMiningAnchorData get(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(
            new Factory<>(ChunkMiningAnchorData::new, ChunkMiningAnchorData::load, null),
            DATA_NAME
        );
    }

    @Nullable
    public Integer getAnchorStartY(ChunkPos chunk) {
        if (chunk == null) return null;
        return startYByChunk.get(chunk.toLong());
    }

    public void setAnchorStartY(ChunkPos chunk, int startY) {
        if (chunk == null) return;
        Integer prev = startYByChunk.put(chunk.toLong(), startY);
        if (prev == null || prev != startY) {
            setDirty();
        }
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        ListTag list = new ListTag();
        for (Map.Entry<Long, Integer> entry : startYByChunk.entrySet()) {
            CompoundTag item = new CompoundTag();
            item.putLong("Chunk", entry.getKey());
            item.putInt("StartY", entry.getValue());
            list.add(item);
        }
        tag.put("Anchors", list);
        return tag;
    }

    public static ChunkMiningAnchorData load(CompoundTag tag, HolderLookup.Provider registries) {
        ChunkMiningAnchorData data = new ChunkMiningAnchorData();
        ListTag list = tag.getList("Anchors", Tag.TAG_COMPOUND);
        for (int i = 0; i < list.size(); i++) {
            CompoundTag item = list.getCompound(i);
            if (item.contains("Chunk", Tag.TAG_LONG) && item.contains("StartY", Tag.TAG_INT)) {
                data.startYByChunk.put(item.getLong("Chunk"), item.getInt("StartY"));
            }
        }
        return data;
    }
}
