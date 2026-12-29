package com.lingsan1225.maiddispatch.data;

import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 维度级休息站索引（SavedData）：
 * 追踪当前维度所有已放置的「女仆休息站」坐标与站名，实现按站名查找集群（同名站自动成组）
 * 并严格按各站点的管理员 + 黑白名单校验联机调度权限。
 */
public class StationRegistryData extends SavedData {
    private static final String DATA_NAME = "biocomputer_maid_bridge_stations";

    private final Map<BlockPos, String> stations = new HashMap<>();

    public static StationRegistryData get(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(
            new Factory<>(StationRegistryData::new, StationRegistryData::load, null),
            DATA_NAME
        );
    }

    public void registerOrUpdate(BlockPos masterPos, String stationName) {
        String normalized = stationName == null ? "" : stationName.trim();
        String prev = stations.put(masterPos.immutable(), normalized);
        if (!normalized.equals(prev)) {
            setDirty();
        }
    }

    public void remove(BlockPos masterPos) {
        if (stations.remove(masterPos) != null) {
            setDirty();
        }
    }

    public List<String> listStationNames() {
        return new ArrayList<>(stations.values());
    }

    /**
     * 按站名查找本维度中、调用者有权限访问的全部同名休息站集群（自动清理失效坐标）。
     */
    public List<MaidRestStationBlockEntity> findAccessibleCluster(ServerLevel level, String stationName, @Nullable UUID operatorId) {
        String target = stationName == null ? "" : stationName.trim();
        if (target.isEmpty()) return List.of();

        List<MaidRestStationBlockEntity> result = new ArrayList<>();
        List<BlockPos> stale = new ArrayList<>();

        for (Map.Entry<BlockPos, String> entry : stations.entrySet()) {
            if (!target.equalsIgnoreCase(entry.getValue())) continue;
            BlockPos pos = entry.getKey();
            if (!level.isLoaded(pos)) continue;
            if (level.getBlockEntity(pos) instanceof MaidRestStationBlockEntity be) {
                if (target.equalsIgnoreCase(be.getStationName().trim())) {
                    if (be.canOperatorAccess(operatorId)) {
                        result.add(be);
                    }
                } else {
                    // 名字已变更但尚未同步，顺手修正索引
                    entry.setValue(be.getStationName().trim());
                    setDirty();
                }
            } else {
                stale.add(pos);
            }
        }
        if (!stale.isEmpty()) {
            stale.forEach(stations::remove);
            setDirty();
        }
        return result;
    }

    /**
     * 从同名集群中选出最佳接单站：
     * 1) 优先有空闲上班女仆的站（且空位多、距目标/能工智人更近者优先）；
     * 2) 全部都在忙时，挑排队任务数最少的站入队。
     */
    @Nullable
    public MaidRestStationBlockEntity pickBestStationForDispatch(
        ServerLevel level,
        String stationName,
        @Nullable UUID operatorId,
        BlockPos referencePos
    ) {
        List<MaidRestStationBlockEntity> cluster = findAccessibleCluster(level, stationName, operatorId);
        if (cluster.isEmpty()) return null;

        return cluster.stream()
            .sorted(Comparator
                .<MaidRestStationBlockEntity>comparingInt(be -> be.getIdleWorkingMaidCount(level) > 0 ? 0 : 1)
                .thenComparingInt(MaidRestStationBlockEntity::getQueueSize)
                .thenComparingDouble(be -> be.getBlockPos().distSqr(referencePos)))
            .findFirst()
            .orElse(null);
    }

    /**
     * 供女仆切入「能工智人终端」模式时，自动搜索附近（指定半径内）有空坐垫的休息站。
     */
    @Nullable
    public MaidRestStationBlockEntity findNearestStationWithFreeSeat(ServerLevel level, BlockPos maidPos, double maxDist, @Nullable UUID maidOwnerId) {
        double maxDistSqr = maxDist * maxDist;
        MaidRestStationBlockEntity best = null;
        double bestDistSqr = Double.MAX_VALUE;
        List<BlockPos> stale = new ArrayList<>();

        for (BlockPos pos : stations.keySet()) {
            double d = pos.distSqr(maidPos);
            if (d > maxDistSqr) continue;
            if (!level.isLoaded(pos)) continue;
            if (level.getBlockEntity(pos) instanceof MaidRestStationBlockEntity be) {
                if (!be.canOperatorAccess(maidOwnerId)) continue;
                if (be.hasFreeSeat(level) && d < bestDistSqr) {
                    bestDistSqr = d;
                    best = be;
                }
            } else {
                stale.add(pos);
            }
        }
        if (!stale.isEmpty()) {
            stale.forEach(stations::remove);
            setDirty();
        }
        return best;
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        ListTag list = new ListTag();
        for (Map.Entry<BlockPos, String> entry : stations.entrySet()) {
            CompoundTag item = new CompoundTag();
            item.putLong("Pos", entry.getKey().asLong());
            item.putString("Name", entry.getValue());
            list.add(item);
        }
        tag.put("Stations", list);
        return tag;
    }

    public static StationRegistryData load(CompoundTag tag, HolderLookup.Provider registries) {
        StationRegistryData data = new StationRegistryData();
        ListTag list = tag.getList("Stations", Tag.TAG_COMPOUND);
        for (int i = 0; i < list.size(); i++) {
            CompoundTag item = list.getCompound(i);
            data.stations.put(BlockPos.of(item.getLong("Pos")), item.getString("Name"));
        }
        return data;
    }
}
