package com.lingsan1225.maiddispatch.workspace;

import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.GrindstoneBlock;
import net.minecraft.world.level.block.StonecutterBlock;
import net.minecraft.world.level.block.entity.BlastFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.entity.SmokerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 「女仆工作区」运行时轻量缓存索引（不持久化）：
 * 1. 动态 BlockEntity 类（纯存储容器、熔炉、高炉、烟熏炉、酿造台）：
 *    按需 / 每 100 tick 遍历覆盖区块的 {@link LevelChunk#getBlockEntities()} 刷新，零全盒扫描开销；
 * 2. 静态无 BE 功能方块（工作台、切石机、砂轮、铁砧、堆肥桶）：
 *    仅在增删/清空工作区盒子或初次加载时在 {@code ServerTickEvent.Post} 中异步分片扫描缓存，
 *    并在实际使用时实时复检 {@link BlockState} 是否依然有效。
 */
public final class WorkspaceIndex {
    public static final long DYNAMIC_REFRESH_INTERVAL_TICKS = 100L;
    private static final int STATIC_SCAN_BUDGET_PER_STATION_TICK = 512;
    private static final int STATIC_SCAN_BUDGET_GLOBAL_TICK = 1024;

    public enum FunctionalBlockKind {
        // 动态 BlockEntity 类
        FURNACE(true),
        BLAST_FURNACE(true),
        SMOKER(true),
        BREWING_STAND(true),
        // 静态无 BlockEntity 类
        CRAFTING_TABLE(false),
        STONECUTTER(false),
        GRINDSTONE(false),
        ANVIL(false),
        COMPOSTER(false);

        private final boolean hasBlockEntity;

        FunctionalBlockKind(boolean hasBlockEntity) {
            this.hasBlockEntity = hasBlockEntity;
        }

        public boolean hasBlockEntity() {
            return hasBlockEntity;
        }
    }

    private record ScanKey(ResourceKey<Level> dimension, BlockPos stationPos) {}

    private static final Map<ScanKey, StaticScanJob> PENDING_SCANS = new java.util.concurrent.ConcurrentHashMap<>();

    // 动态 BE 缓存
    private List<BlockPos> pureStorageContainers = List.of();
    private final EnumMap<FunctionalBlockKind, List<BlockPos>> dynamicFunctionalBlocks = new EnumMap<>(FunctionalBlockKind.class);
    private long lastDynamicRefreshTick = Long.MIN_VALUE;

    // 静态无 BE 功能方块缓存
    private final EnumMap<FunctionalBlockKind, List<BlockPos>> staticFunctionalBlocks = new EnumMap<>(FunctionalBlockKind.class);
    private boolean staticScanCompleted = false;
    private boolean staticScanInProgress = false;

    public WorkspaceIndex() {
        for (FunctionalBlockKind kind : FunctionalBlockKind.values()) {
            if (kind.hasBlockEntity()) {
                dynamicFunctionalBlocks.put(kind, List.of());
            } else {
                staticFunctionalBlocks.put(kind, new ArrayList<>());
            }
        }
    }

    // ==================== 缓存失效与异步分片扫描调度 ====================

    public void clearAllCaches() {
        pureStorageContainers = List.of();
        lastDynamicRefreshTick = Long.MIN_VALUE;
        for (FunctionalBlockKind kind : FunctionalBlockKind.values()) {
            if (kind.hasBlockEntity()) {
                dynamicFunctionalBlocks.put(kind, List.of());
            } else {
                staticFunctionalBlocks.put(kind, new ArrayList<>());
            }
        }
        staticScanCompleted = false;
        staticScanInProgress = false;
    }

    /**
     * 工作区盒子发生变更或首次加载时调用：失效动态缓存并启动（或取消）静态功能方块分片扫描。
     */
    public void invalidateAndScheduleScan(@Nullable ServerLevel level, BlockPos stationPos, List<WorkspaceBox> boxes) {
        lastDynamicRefreshTick = Long.MIN_VALUE;
        pureStorageContainers = List.of();
        for (FunctionalBlockKind kind : FunctionalBlockKind.values()) {
            if (kind.hasBlockEntity()) {
                dynamicFunctionalBlocks.put(kind, List.of());
            }
        }

        if (boxes == null || boxes.isEmpty()) {
            cancelPendingScan(level, stationPos);
            clearAllCaches();
            return;
        }

        if (level == null) {
            staticScanCompleted = false;
            staticScanInProgress = false;
            return;
        }

        ScanKey key = new ScanKey(level.dimension(), stationPos.immutable());
        PENDING_SCANS.put(key, new StaticScanJob(this, level.dimension(), stationPos.immutable(), List.copyOf(boxes)));
        staticScanInProgress = true;
    }

    public void cancelPendingScan(@Nullable Level level, BlockPos stationPos) {
        if (level != null && !(level instanceof ServerLevel)) {
            return;
        }
        if (level instanceof ServerLevel sl) {
            PENDING_SCANS.remove(new ScanKey(sl.dimension(), stationPos.immutable()));
        } else {
            BlockPos immutable = stationPos.immutable();
            PENDING_SCANS.entrySet().removeIf(e -> e.getValue().owner == this && e.getKey().stationPos().equals(immutable));
        }
        staticScanInProgress = false;
    }

    public boolean isStaticScanCompleted() {
        return staticScanCompleted;
    }

    public boolean isStaticScanInProgress() {
        return staticScanInProgress;
    }

    // ==================== 动态 BE 刷新与查询 ====================

    public void refreshDynamicIfNeeded(ServerLevel level, List<WorkspaceBox> boxes, BlockPos stationPos) {
        if (boxes == null || boxes.isEmpty()) {
            pureStorageContainers = List.of();
            for (FunctionalBlockKind kind : FunctionalBlockKind.values()) {
                if (kind.hasBlockEntity()) {
                    dynamicFunctionalBlocks.put(kind, List.of());
                }
            }
            lastDynamicRefreshTick = level.getGameTime();
            return;
        }
        long now = level.getGameTime();
        if (lastDynamicRefreshTick != Long.MIN_VALUE && (now - lastDynamicRefreshTick) < DYNAMIC_REFRESH_INTERVAL_TICKS) {
            return;
        }
        forceRefreshDynamic(level, boxes, stationPos);
    }

    public void forceRefreshDynamic(ServerLevel level, List<WorkspaceBox> boxes, BlockPos stationPos) {
        long now = level.getGameTime();
        lastDynamicRefreshTick = now;

        if (boxes == null || boxes.isEmpty()) {
            pureStorageContainers = List.of();
            for (FunctionalBlockKind kind : FunctionalBlockKind.values()) {
                if (kind.hasBlockEntity()) {
                    dynamicFunctionalBlocks.put(kind, List.of());
                }
            }
            return;
        }

        List<BlockPos> storages = new ArrayList<>();
        EnumMap<FunctionalBlockKind, List<BlockPos>> dynMap = new EnumMap<>(FunctionalBlockKind.class);
        for (FunctionalBlockKind kind : FunctionalBlockKind.values()) {
            if (kind.hasBlockEntity()) {
                dynMap.put(kind, new ArrayList<>());
            }
        }

        Set<ChunkPos> chunks = WorkspaceBox.collectCoveredChunks(boxes);
        for (ChunkPos cp : chunks) {
            if (!level.hasChunk(cp.x, cp.z)) continue;
            LevelChunk chunk = level.getChunk(cp.x, cp.z);
            for (Map.Entry<BlockPos, BlockEntity> entry : chunk.getBlockEntities().entrySet()) {
                BlockPos pos = entry.getKey();
                BlockEntity be = entry.getValue();
                if (be == null || be.isRemoved()) continue;
                if (!WorkspaceBox.containsAny(boxes, pos)) continue;

                FunctionalBlockKind dynKind = classifyDynamicBlockEntity(be);
                if (dynKind != null) {
                    dynMap.get(dynKind).add(pos.immutable());
                } else if (WirelessIORouter.isPureStorageContainer(level, pos, be)) {
                    storages.add(pos.immutable());
                }
            }
        }

        Comparator<BlockPos> byDist = Comparator.comparingDouble(p -> p.distSqr(stationPos));
        storages.sort(byDist);
        pureStorageContainers = List.copyOf(storages);

        for (Map.Entry<FunctionalBlockKind, List<BlockPos>> e : dynMap.entrySet()) {
            e.getValue().sort(byDist);
            dynamicFunctionalBlocks.put(e.getKey(), List.copyOf(e.getValue()));
        }
    }

    /**
     * 获取工作区内当前缓存的纯存储容器坐标列表（自动按需刷新，不排除带标签隙间容器；
     * 若需自由公用箱，请通过 {@link WirelessIORouter#resolveFreeWorkspaceStorageContainers} 获取）。
     */
    public List<BlockPos> getPureStorageContainers(ServerLevel level, List<WorkspaceBox> boxes, BlockPos stationPos) {
        refreshDynamicIfNeeded(level, boxes, stationPos);
        return pureStorageContainers;
    }

    /**
     * 获取工作区内指定类型的有效功能方块列表（动态 BE 自动按需刷新；静态方块使用时逐一复检并清理失效坐标）。
     */
    public List<BlockPos> getValidatedFunctionalBlocks(
        ServerLevel level,
        List<WorkspaceBox> boxes,
        BlockPos stationPos,
        FunctionalBlockKind kind
    ) {
        if (boxes == null || boxes.isEmpty()) return List.of();

        if (kind.hasBlockEntity()) {
            refreshDynamicIfNeeded(level, boxes, stationPos);
            List<BlockPos> cached = dynamicFunctionalBlocks.getOrDefault(kind, List.of());
            if (cached.isEmpty()) return List.of();
            List<BlockPos> valid = new ArrayList<>(cached.size());
            for (BlockPos pos : cached) {
                if (!level.isLoaded(pos)) continue;
                BlockEntity be = level.getBlockEntity(pos);
                if (be != null && !be.isRemoved() && classifyDynamicBlockEntity(be) == kind) {
                    valid.add(pos);
                }
            }
            return valid;
        }

        // 静态无 BE 方块：使用缓存并在使用时实时复检 BlockState
        List<BlockPos> cached = staticFunctionalBlocks.get(kind);
        if (cached == null || cached.isEmpty()) return List.of();
        List<BlockPos> valid = new ArrayList<>(cached.size());
        Iterator<BlockPos> it = cached.iterator();
        while (it.hasNext()) {
            BlockPos pos = it.next();
            if (!WorkspaceBox.containsAny(boxes, pos)) {
                it.remove();
                continue;
            }
            if (!level.isLoaded(pos)) continue;
            BlockState state = level.getBlockState(pos);
            if (classifyStaticBlockState(state) == kind) {
                valid.add(pos);
            } else {
                it.remove();
            }
        }
        return valid;
    }

    /**
     * 查找距参考坐标最近的一个有效功能方块。
     */
    @Nullable
    public BlockPos findNearestFunctionalBlock(
        ServerLevel level,
        List<WorkspaceBox> boxes,
        BlockPos stationPos,
        BlockPos originPos,
        FunctionalBlockKind kind
    ) {
        List<BlockPos> list = getValidatedFunctionalBlocks(level, boxes, stationPos, kind);
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos pos : list) {
            double d = pos.distSqr(originPos);
            if (d < bestDist) {
                bestDist = d;
                best = pos;
            }
        }
        return best;
    }

    // ==================== 静态分类辅助 ====================

    @Nullable
    public static FunctionalBlockKind classifyDynamicBlockEntity(@Nullable BlockEntity be) {
        if (be instanceof FurnaceBlockEntity) return FunctionalBlockKind.FURNACE;
        if (be instanceof BlastFurnaceBlockEntity) return FunctionalBlockKind.BLAST_FURNACE;
        if (be instanceof SmokerBlockEntity) return FunctionalBlockKind.SMOKER;
        if (be instanceof BrewingStandBlockEntity) return FunctionalBlockKind.BREWING_STAND;
        return null;
    }

    @Nullable
    public static FunctionalBlockKind classifyStaticBlockState(@Nullable BlockState state) {
        if (state == null || state.isAir()) return null;
        Block block = state.getBlock();
        if (block instanceof CraftingTableBlock) return FunctionalBlockKind.CRAFTING_TABLE;
        if (block instanceof StonecutterBlock) return FunctionalBlockKind.STONECUTTER;
        if (block instanceof GrindstoneBlock) return FunctionalBlockKind.GRINDSTONE;
        if (block instanceof AnvilBlock) return FunctionalBlockKind.ANVIL;
        if (block instanceof ComposterBlock) return FunctionalBlockKind.COMPOSTER;
        return null;
    }

    // ==================== 全局 ServerTickEvent.Post 分片扫描调度 ====================

    public static void tickPendingScans(MinecraftServer server) {
        if (PENDING_SCANS.isEmpty()) return;

        int globalRemaining = STATIC_SCAN_BUDGET_GLOBAL_TICK;
        Iterator<Map.Entry<ScanKey, StaticScanJob>> it = PENDING_SCANS.entrySet().iterator();
        while (it.hasNext() && globalRemaining > 0) {
            StaticScanJob job = it.next().getValue();
            ServerLevel level = server.getLevel(job.dimension);
            if (level == null) {
                job.owner.staticScanInProgress = false;
                it.remove();
                continue;
            }
            int budget = Math.min(STATIC_SCAN_BUDGET_PER_STATION_TICK, globalRemaining);
            int used = job.step(level, budget);
            globalRemaining -= used;
            if (job.isFinished()) {
                job.commitToOwner();
                it.remove();
            }
        }
    }

    public static void cancelScansForLevel(ResourceKey<Level> dimension) {
        PENDING_SCANS.entrySet().removeIf(e -> {
            if (e.getKey().dimension().equals(dimension)) {
                e.getValue().owner.staticScanInProgress = false;
                return true;
            }
            return false;
        });
    }

    public static void clearAllPendingScans() {
        for (StaticScanJob job : PENDING_SCANS.values()) {
            job.owner.staticScanInProgress = false;
        }
        PENDING_SCANS.clear();
    }

    private void applyStaticScanResults(EnumMap<FunctionalBlockKind, List<BlockPos>> results, BlockPos stationPos) {
        Comparator<BlockPos> byDist = Comparator.comparingDouble(p -> p.distSqr(stationPos));
        for (FunctionalBlockKind kind : FunctionalBlockKind.values()) {
            if (!kind.hasBlockEntity()) {
                List<BlockPos> list = results.getOrDefault(kind, Collections.emptyList());
                list.sort(byDist);
                staticFunctionalBlocks.put(kind, new ArrayList<>(list));
            }
        }
        staticScanCompleted = true;
        staticScanInProgress = false;
    }

    private static final class StaticScanJob {
        private final WorkspaceIndex owner;
        private final ResourceKey<Level> dimension;
        private final BlockPos stationPos;
        private final List<WorkspaceBox> boxes;
        private final Set<Long> visited = new HashSet<>();
        private final EnumMap<FunctionalBlockKind, List<BlockPos>> collected = new EnumMap<>(FunctionalBlockKind.class);
        private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        private int boxIndex = 0;
        private int curX;
        private int curY;
        private int curZ;
        private boolean initializedBox = false;
        private boolean finished = false;

        private StaticScanJob(WorkspaceIndex owner, ResourceKey<Level> dimension, BlockPos stationPos, List<WorkspaceBox> boxes) {
            this.owner = owner;
            this.dimension = dimension;
            this.stationPos = stationPos;
            this.boxes = boxes;
            for (FunctionalBlockKind kind : FunctionalBlockKind.values()) {
                if (!kind.hasBlockEntity()) {
                    collected.put(kind, new ArrayList<>());
                }
            }
            if (boxes.isEmpty()) {
                finished = true;
            }
        }

        private int step(ServerLevel level, int budget) {
            if (finished || budget <= 0) return 0;
            int scanned = 0;
            while (scanned < budget && boxIndex < boxes.size()) {
                WorkspaceBox box = boxes.get(boxIndex);
                if (!initializedBox) {
                    curX = box.min().getX();
                    curY = box.min().getY();
                    curZ = box.min().getZ();
                    initializedBox = true;
                }

                cursor.set(curX, curY, curZ);
                long packed = cursor.asLong();
                if (visited.add(packed) && level.isLoaded(cursor)) {
                    BlockState state = level.getBlockState(cursor);
                    FunctionalBlockKind kind = classifyStaticBlockState(state);
                    if (kind != null) {
                        collected.get(kind).add(cursor.immutable());
                    }
                }
                scanned++;

                // 推进三维游标
                curZ++;
                if (curZ > box.max().getZ()) {
                    curZ = box.min().getZ();
                    curX++;
                    if (curX > box.max().getX()) {
                        curX = box.min().getX();
                        curY++;
                        if (curY > box.max().getY()) {
                            boxIndex++;
                            initializedBox = false;
                        }
                    }
                }
            }
            if (boxIndex >= boxes.size()) {
                finished = true;
            }
            return scanned;
        }

        private boolean isFinished() {
            return finished;
        }

        private void commitToOwner() {
            owner.applyStaticScanResults(collected, stationPos);
        }
    }
}
