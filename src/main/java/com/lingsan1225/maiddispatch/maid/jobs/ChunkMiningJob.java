package com.lingsan1225.maiddispatch.maid.jobs;

import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.data.ChunkMiningAnchorData;
import com.lingsan1225.maiddispatch.data.MaidTerminalData;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.maid.MaidBridgeExtension;
import com.lingsan1225.maiddispatch.maid.StationWarpHelper;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.lingsan1225.maiddispatch.phone.PreciousBlockScanner;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.mojang.logging.LogUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.WallTorchBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.Tags;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 区块采矿任务（CHUNK_MINING，零 Mixin）：
 * <p>严格分为两个协同子任务 + 一次性后台预扫描：
 * <ul>
 *   <li><b>一次性全区块矿物预扫描</b>：开始挖掘某区块时先确保该区块加载，在 {@code ServerTickEvent.Post} 分片扫描内缩边界
 *       （{@code lx, lz ∈ [1, 14]}）自起始层至停止底层的全部矿石，构建 {@code Y -> 矿石列表} 索引表，掘进期间每层 O(1) 查表；</li>
 *   <li><b>子任务① 向下挖楼梯并随手补火把</b>：仅在从地表切入时破坏蓝色入口格 {@code (1, 15)}（2 格高），
 *       之后严格沿红色回字形 1 格宽环道（{@code lx, lz ∈ [1, 14]}，每圈 52 格）盘旋向下；每步挖 3 格净空
 *       （脚、头、顶），每 3 级台阶（步数 1, 4, 7, 10...）在头部高度 {@code y+1} 的侧壁补 1 根壁挂火把；</li>
 *   <li><b>子任务② 同高 1×2 横向支道 + FTB Ultimine 无定形一次性连锁采集</b>：当女仆头部高度 {@code headY}
 *       查表存在矿石时，向该矿挖掘 L 形 1 宽 2 高横向通道，触及矿石后一次连锁采集相连同种矿脉（26 邻域、上限 64 格、
 *       普通石/深板岩/下界变体互通），产物直入背包（放不下掉女仆脚边），随后原路退回楼梯分叉点继续①；</li>
 *   <li><b>路基与安全铁律</b>：永不挖女仆正脚下那一格；返程路基（楼梯踏板与支道地板）若是沙子/砂砾等重力方块，
 *       垫脚石足够时自动不伤镐替换为圆石/深板岩圆石，路基受损或坍塌立即补全；中途卸货固定保留最多 1 组圆石/深板岩圆石；
 *       任意敌对生物（含女仆妖精）索敌女仆或造成伤害时，不论血量多少立刻逃离撤回休息站并手机告警。</li>
 * </ul>
 */
public final class ChunkMiningJob {
    private static final Logger LOGGER = LogUtils.getLogger();
    public static final int MAX_CHUNKS_PER_AXIS = 2;
    private static final int SCAN_BUDGET_PER_TICK = 1024;
    private static final int GLOBAL_SCAN_BUDGET_PER_TICK = 2048;
    private static final int MAX_VEIN_BLOCKS = 64;
    private static final int TORCH_STEP_INTERVAL = 3;
    private static final int BRANCH_TORCH_INTERVAL = 6;
    private static final int RESERVED_STEPPING_STONE_COUNT = 64;
    private static final int MAX_SAND_REFILL_RETRIES = 24;
    private static final int MAX_STEP_ASIDE_FAILS = 15;
    private static final int MAX_BRANCH_STEP_RETRIES = 6;
    private static final int MAX_SAME_FLUID_SEALS = 4;
    private static final long STALE_SCAN_CLEANUP_TICKS = 1200L;

    public enum StepResult {
        CONTINUE,
        NEED_TEMP_DEPOSIT,
        EMERGENCY_RETREAT,
        DONE,
        FAILED
    }

    private enum Phase {
        INIT,
        APPROACH_CHUNK_START,
        SPIRAL_CARVE,
        WAIT_CHUNK_SCAN,
        BRANCH_TO_ORE,
        VEIN_MINE,
        RETURN_TO_SPIRAL,
        CLIMB_OUT_FOR_DEPOSIT,
        DESCEND_BACK_TO_WORK,
        CLIMB_OUT_CHUNK_DONE,
        CLIMB_OUT_AND_FAIL
    }

    private enum FloorCheck {
        READY,
        ACTED,
        NO_FILLER
    }

    private enum ClimbMode {
        FOR_DEPOSIT,
        CHUNK_DONE,
        AND_FAIL
    }

    private enum FluidSealResult {
        NONE,
        SEALED,
        FAILED
    }

    private enum TorchPlaceResult {
        PLACED,
        SKIPPED,
        OUT_OF_TORCHES
    }

    private enum OreSelectResult {
        SELECTED,
        NONE,
        TOOL_MISSING
    }

    /** 一次性全区块分片异步矿物预扫描器（挂在 ServerTickEvent.Post 驱动，单区块约 1~1.5 秒无感完成） */
    private static final class PendingChunkOreScan {
        final ResourceKey<Level> dimension;
        final int chunkX;
        final int chunkZ;
        final int minY;
        final int maxY;
        final boolean forcePrecious;
        final int totalCells;
        int cursor = 0;
        final Map<Integer, List<BlockPos>> oresByY = new HashMap<>();
        boolean done = false;
        long doneTick = -1L;

        PendingChunkOreScan(ResourceKey<Level> dimension, int chunkX, int chunkZ, int minY, int maxY, boolean forcePrecious) {
            this.dimension = dimension;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.minY = minY;
            this.maxY = Math.max(minY, maxY);
            this.forcePrecious = forcePrecious;
            // 扫描完整 16×16 区块（含最外圈 0/15 护墙上的矿石，供女仆站在内圈 [1,14] 顺手采集）
            this.totalCells = 16 * 16 * Math.max(1, (this.maxY - this.minY + 1));
        }
    }

    private static final Map<UUID, PendingChunkOreScan> PENDING_ORE_SCANS = new ConcurrentHashMap<>();

    public static void tickPendingOreScans(MinecraftServer server) {
        if (PENDING_ORE_SCANS.isEmpty()) return;
        long serverTicks = server.getTickCount();
        int globalRemaining = GLOBAL_SCAN_BUDGET_PER_TICK;
        Iterator<Map.Entry<UUID, PendingChunkOreScan>> it = PENDING_ORE_SCANS.entrySet().iterator();
        while (it.hasNext() && globalRemaining > 0) {
            PendingChunkOreScan scan = it.next().getValue();
            if (scan.done) {
                // 清理长期未被取走的陈旧已完成扫描，防止女仆实体卸载后残留内存
                if (scan.doneTick >= 0 && (serverTicks - scan.doneTick) > STALE_SCAN_CLEANUP_TICKS) {
                    it.remove();
                }
                continue;
            }
            ServerLevel level = server.getLevel(scan.dimension);
            if (level == null) {
                scan.done = true;
                scan.doneTick = serverTicks;
                continue;
            }
            // P1 #6：未加载区块暂停推进而不强行同步 getChunk 拉起区块，待区块加载后无缝续扫
            if (!level.hasChunk(scan.chunkX, scan.chunkZ)) {
                continue;
            }
            int baseX = scan.chunkX << 4;
            int baseZ = scan.chunkZ << 4;
            int ySpan = Math.max(1, scan.maxY - scan.minY + 1);
            int localBudget = Math.min(SCAN_BUDGET_PER_TICK, globalRemaining);
            int processed = 0;
            while (scan.cursor < scan.totalCells && processed < localBudget) {
                int idx = scan.cursor;
                int dy = idx % ySpan;
                int rem = idx / ySpan;
                int lx = rem & 15;
                int lz = rem >> 4;
                BlockPos pos = new BlockPos(baseX + lx, scan.minY + dy, baseZ + lz);
                if (!level.isLoaded(pos)) {
                    // 未加载时不推进 cursor，等下刻加载完成后继续，保证零漏矿
                    break;
                }
                scan.cursor++;
                processed++;
                BlockState st = level.getBlockState(pos);
                if (!isOreBlock(st)) continue;
                if (!scan.forcePrecious && PreciousBlockScanner.isPrecious(level, pos, st)) continue;
                scan.oresByY.computeIfAbsent(pos.getY(), k -> new ArrayList<>()).add(pos);
            }
            globalRemaining -= processed;
            if (scan.cursor >= scan.totalCells) {
                scan.done = true;
                scan.doneTick = serverTicks;
            }
        }
    }

    public static void cancelScansForLevel(ResourceKey<Level> dim) {
        PENDING_ORE_SCANS.values().removeIf(s -> s.dimension.equals(dim));
    }

    public static void clearAllPendingScans() {
        PENDING_ORE_SCANS.clear();
    }

    // ==================== 中途卸货保留 1 组垫脚石 & 补给辅助 ====================

    /**
     * 区块采矿中途卸货前：从女仆背包临时抽出最多 1 组（64 个）圆石或深板岩圆石作为垫脚石保留，
     * 避免自动卸货把垫脚石清空导致下矿遇溶洞/岩浆无法搭桥修路。
     */
    public static List<ItemStack> extractReservedSteppingStones(EntityMaid maid) {
        IItemHandler bp = maid.getAvailableBackpackInv();
        List<ItemStack> reserved = new ArrayList<>();
        int cobbleCount = countExactItem(bp, Items.COBBLESTONE);
        int deepslateCount = countExactItem(bp, Items.COBBLED_DEEPSLATE);
        Item primary = cobbleCount >= deepslateCount ? Items.COBBLESTONE : Items.COBBLED_DEEPSLATE;
        Item secondary = primary == Items.COBBLESTONE ? Items.COBBLED_DEEPSLATE : Items.COBBLESTONE;

        int remaining = RESERVED_STEPPING_STONE_COUNT;
        remaining = extractUpTo(bp, primary, remaining, reserved);
        if (remaining > 0) {
            extractUpTo(bp, secondary, remaining, reserved);
        }
        return reserved;
    }

    /** 中途卸货完成后，把暂留的垫脚石塞回女仆背包。 */
    public static void restoreReservedSteppingStones(ServerLevel level, EntityMaid maid, List<ItemStack> reserved) {
        if (reserved == null || reserved.isEmpty()) return;
        IItemHandler bp = maid.getAvailableBackpackInv();
        for (ItemStack st : reserved) {
            if (st.isEmpty()) continue;
            ItemStack rem = ItemHandlerHelper.insertItemStacked(bp, st.copy(), false);
            if (!rem.isEmpty()) {
                level.addFreshEntity(new ItemEntity(level, maid.getX(), maid.getY() + 0.35, maid.getZ(), rem));
            }
        }
    }

    /** 中途卸货完成后顺手补充矿工基础耗材（火把不足 16 根时补拉至最多 64 根，垫脚石不足 32 个时补拉至最多 64 个）。 */
    public static void replenishMiningSupplies(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag
    ) {
        UUID opId = HiddenJobSupport.resolveOperatorId(maid, null);
        int torches = HiddenJobSupport.countInMaid(maid, s -> s.is(Items.TORCH));
        if (torches < 16) {
            ItemStack pulled = HiddenJobSupport.pullFromStationWithdrawIO(
                stationLevel, station, ioTag, s -> s.is(Items.TORCH), Math.max(1, 64 - torches), opId
            );
            if (!pulled.isEmpty()) {
                ItemStack rem = ItemHandlerHelper.insertItemStacked(maid.getAvailableBackpackInv(), pulled, false);
                if (!rem.isEmpty()) {
                    HiddenJobSupport.putBackToStationWithdrawIO(stationLevel, station, ioTag, rem, opId);
                }
            }
        }
        int stones = countConsumableFillersInMaid(maid, true);
        if (stones < 32) {
            ItemStack pulled = HiddenJobSupport.pullFromStationWithdrawIO(
                stationLevel, station, ioTag, ChunkMiningJob::isPrimarySteppingStone, Math.max(1, 64 - stones), opId
            );
            if (!pulled.isEmpty()) {
                ItemStack rem = ItemHandlerHelper.insertItemStacked(maid.getAvailableBackpackInv(), pulled, false);
                if (!rem.isEmpty()) {
                    HiddenJobSupport.putBackToStationWithdrawIO(stationLevel, station, ioTag, rem, opId);
                }
            }
        }
    }

    private static int countExactItem(IItemHandler inv, Item item) {
        int total = 0;
        for (int i = 0; i < inv.getSlots(); i++) {
            ItemStack st = inv.getStackInSlot(i);
            if (!st.isEmpty() && st.is(item)) total += st.getCount();
        }
        return total;
    }

    private static int extractUpTo(IItemHandler inv, Item item, int limit, List<ItemStack> out) {
        int rem = limit;
        for (int i = 0; i < inv.getSlots() && rem > 0; i++) {
            ItemStack st = inv.getStackInSlot(i);
            if (st.isEmpty() || !st.is(item)) continue;
            ItemStack got = inv.extractItem(i, Math.min(rem, st.getCount()), false);
            if (!got.isEmpty()) {
                rem -= got.getCount();
                boolean merged = false;
                for (ItemStack exist : out) {
                    if (ItemStack.isSameItemSameComponents(exist, got) && exist.getCount() < exist.getMaxStackSize()) {
                        int canAdd = Math.min(got.getCount(), exist.getMaxStackSize() - exist.getCount());
                        exist.grow(canAdd);
                        got.shrink(canAdd);
                        if (got.isEmpty()) {
                            merged = true;
                            break;
                        }
                    }
                }
                if (!merged && !got.isEmpty()) {
                    out.add(got);
                }
            }
        }
        return rem;
    }

    public record ChunkRange(int minCx, int minCz, int maxCx, int maxCz, int startY) {
        public long spanXLong() { return (long) maxCx - (long) minCx + 1L; }
        public long spanZLong() { return (long) maxCz - (long) minCz + 1L; }
        public int spanX() { return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, spanXLong())); }
        public int spanZ() { return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, spanZLong())); }
        public int chunkCount() {
            long count = spanXLong() * spanZLong();
            return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, count));
        }
        public boolean withinLimit() {
            return minCx <= maxCx
                && minCz <= maxCz
                && spanXLong() <= MAX_CHUNKS_PER_AXIS
                && spanZLong() <= MAX_CHUNKS_PER_AXIS;
        }

        public String encode() {
            return minCx + "," + minCz + "," + maxCx + "," + maxCz + "," + startY;
        }
    }

    public static ChunkRange computeRange(@Nullable BlockPos boxMin, @Nullable BlockPos boxMax, BlockPos fallbackPos) {
        if (boxMin != null && boxMax != null) {
            int minX = Math.min(boxMin.getX(), boxMax.getX());
            int maxX = Math.max(boxMin.getX(), boxMax.getX());
            int minZ = Math.min(boxMin.getZ(), boxMax.getZ());
            int maxZ = Math.max(boxMin.getZ(), boxMax.getZ());
            int startY = Math.max(boxMin.getY(), boxMax.getY());
            return new ChunkRange(minX >> 4, minZ >> 4, maxX >> 4, maxZ >> 4, startY);
        }
        int cx = fallbackPos.getX() >> 4;
        int cz = fallbackPos.getZ() >> 4;
        return new ChunkRange(cx, cz, cx, cz, fallbackPos.getY());
    }

    @Nullable
    public static ChunkRange parseRange(String extraArg) {
        if (extraArg == null || extraArg.isBlank()) return null;
        String[] parts = extraArg.trim().split(",");
        if (parts.length < 5) return null;
        try {
            int minCx = Integer.parseInt(parts[0].trim());
            int minCz = Integer.parseInt(parts[1].trim());
            int maxCx = Integer.parseInt(parts[2].trim());
            int maxCz = Integer.parseInt(parts[3].trim());
            int startY = Integer.parseInt(parts[4].trim());
            ChunkRange parsed = new ChunkRange(minCx, minCz, maxCx, maxCz, startY);
            return parsed.withinLimit() ? parsed : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    // ==================== 实例状态 ====================

    private Phase phase = Phase.INIT;
    private final List<ChunkPos> chunkQueue = new ArrayList<>();
    private int currentChunkIdx = 0;
    private int rangeStartY = 64;
    private int startY = 64;
    private int spiralStep = 0;
    private int currentY = 64;
    private int consecutiveBedrockSteps = 0;
    private boolean chunkScanLoaded = false;

    /** 当前区块一次性预扫描得到的按 Y 层索引矿石表 */
    private final Map<Integer, List<BlockPos>> chunkOresByY = new HashMap<>();
    /** 本区块因不可达/岩浆海/挖掘等级不足等原因放弃的矿石坐标，防止死循环反复尝试 */
    private final Set<BlockPos> skippedOrePositions = new HashSet<>();
    /** 本次任务已提示过挖掘等级不足的矿种/方块键，避免刷屏 */
    private final Set<String> notifiedLowTierBlocks = new HashSet<>();

    private final Deque<BlockPos> carveQueue = new ArrayDeque<>();
    private final List<BlockPos> branchSteps = new ArrayList<>();
    private final List<BlockPos> branchTrail = new ArrayList<>();
    private int branchCursor = 0;
    private int branchReturnCursor = 0;
    private final List<BlockPos> pendingVein = new ArrayList<>();
    private final List<BlockPos> spiralTrail = new ArrayList<>();
    /** 整区块受保护的楼梯踏板地板（全程守护，供支道选路避让与爬出/下潜修补） */
    private final Set<BlockPos> protectedStairFloors = new HashSet<>();
    /** 仅当前一条横向支道的地板（退回环道后立刻清空，避免跨层污染后续支道） */
    private final Set<BlockPos> protectedBranchFloors = new HashSet<>();
    private int climbCursor = 0;
    private Phase phaseAfterDescend = Phase.SPIRAL_CARVE;
    private boolean depositAfterBranchReturn = false;
    private boolean failAfterBranchReturn = false;
    private boolean entryWarpLogged = false;
    private boolean descendWarpAttempted = false;
    private int sandRefillRetries = 0;
    private int stepAsideFailCount = 0;
    private int branchStepCarveCycles = 0;
    private boolean branchStepCarved = false;
    private int sameFluidSealCount = 0;
    @Nullable
    private BlockPos lastFluidSealPos = null;
    @Nullable
    private BlockPos exitSurfacePos = null;
    private boolean steppingOntoExitSurface = false;
    @Nullable
    private MaidTerminalData activeTerminalData = null;
    private String activeProgressKey = "";
    @Nullable
    private Component pendingFailureMessage = null;
    @Nullable
    private Component pendingShortageItem = null;
    private boolean noTorchNotified = false;
    @Nullable
    private BlockPos currentSpiralFeet = null;
    @Nullable
    private BlockPos activeOreSeed = null;

    private final HiddenJobSupport.BlockBreakTracker breakTracker = new HiddenJobSupport.BlockBreakTracker();
    private int cooldownTicks = 0;
    private int tunnelNudgeTicks = 0;
    private int tunnelNudgeWindowTicks = 0;
    private int tunnelNudgeStallWindows = 0;
    @Nullable
    private Vec3 lastTunnelPos = null;

    // 统计与遇险报告
    private int chunksFinished = 0;
    private int blocksMined = 0;
    private int oresMined = 0;
    private int torchesPlaced = 0;
    private int fluidsSealed = 0;
    @Nullable
    private BlockPos lastThreatPos = null;
    private String lastThreatName = "";
    @Nullable
    private UUID boundMaidId = null;
    @Nullable
    private BlockPos cachedEntryKey = null;
    @Nullable
    private BlockPos cachedEntryStandPos = null;

    /** 在任务重置/取消前主动向客户端清除残留方块裂纹进度。 */
    public void clearBreakProgress(ServerLevel level, EntityMaid maid) {
        breakTracker.clear(level, maid);
    }

    public void reset() {
        if (boundMaidId != null) {
            PENDING_ORE_SCANS.remove(boundMaidId);
            boundMaidId = null;
        }
        phase = Phase.INIT;
        chunkQueue.clear();
        currentChunkIdx = 0;
        spiralStep = 0;
        consecutiveBedrockSteps = 0;
        chunkScanLoaded = false;
        chunkOresByY.clear();
        skippedOrePositions.clear();
        notifiedLowTierBlocks.clear();
        carveQueue.clear();
        branchSteps.clear();
        branchTrail.clear();
        branchCursor = 0;
        branchReturnCursor = 0;
        pendingVein.clear();
        spiralTrail.clear();
        protectedStairFloors.clear();
        protectedBranchFloors.clear();
        climbCursor = 0;
        phaseAfterDescend = Phase.SPIRAL_CARVE;
        depositAfterBranchReturn = false;
        failAfterBranchReturn = false;
        entryWarpLogged = false;
        descendWarpAttempted = false;
        sandRefillRetries = 0;
        stepAsideFailCount = 0;
        branchStepCarveCycles = 0;
        branchStepCarved = false;
        sameFluidSealCount = 0;
        lastFluidSealPos = null;
        exitSurfacePos = null;
        steppingOntoExitSurface = false;
        activeTerminalData = null;
        activeProgressKey = "";
        pendingFailureMessage = null;
        pendingShortageItem = null;
        noTorchNotified = false;
        currentSpiralFeet = null;
        activeOreSeed = null;
        breakTracker.clear(null, null);
        cooldownTicks = 0;
        tunnelNudgeTicks = 0;
        tunnelNudgeWindowTicks = 0;
        tunnelNudgeStallWindows = 0;
        lastTunnelPos = null;
        chunksFinished = 0;
        blocksMined = 0;
        oresMined = 0;
        torchesPlaced = 0;
        fluidsSealed = 0;
        lastThreatPos = null;
        lastThreatName = "";
        cachedEntryKey = null;
        cachedEntryStandPos = null;
    }

    @Nullable
    public BlockPos getLastThreatPos() {
        return lastThreatPos;
    }

    public String getLastThreatName() {
        return lastThreatName;
    }

    /** 供 TerminalBehavior 在卸货空窗期复用的遇险逃离检测。 */
    public boolean checkThreatDuringDeposit(ServerLevel level, EntityMaid maid) {
        return checkThreatForRetreat(level, maid) == StepResult.EMERGENCY_RETREAT;
    }

    /** 供 TerminalBehavior 超时或异常时输出紧凑的采矿状态诊断信息。 */
    public String describeState() {
        ChunkPos c = (currentChunkIdx >= 0 && currentChunkIdx < chunkQueue.size()) ? chunkQueue.get(currentChunkIdx) : null;
        return "phase=" + phase
            + " chunk=" + (c != null ? (c.x + "," + c.z) : "none")
            + " step=" + spiralStep
            + " startY=" + startY
            + " curY=" + currentY
            + " spiralFeet=" + (currentSpiralFeet != null ? currentSpiralFeet.toShortString() : "null")
            + " branch=" + branchCursor + "/" + branchSteps.size()
            + " carveQ=" + carveQueue.size()
            + " oreSeed=" + (activeOreSeed != null ? activeOreSeed.toShortString() : "null")
            + " nudge=" + tunnelNudgeTicks;
    }

    public StepResult tick(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        return tick(level, maid, station, null, order, nav);
    }

    public StepResult tick(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        @Nullable MaidTerminalData data,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        boundMaidId = maid.getUUID();
        activeTerminalData = data;

        // 0. 最高优先级：不论血量多少，一旦被任意敌对生物（含女仆妖精）索敌或打伤，立刻逃离！
        StepResult retreat = checkThreatForRetreat(level, maid);
        if (retreat != null) {
            breakTracker.clear(level, maid);
            return retreat;
        }

        if (cooldownTicks > 0) {
            cooldownTicks--;
            return StepResult.CONTINUE;
        }

        // 1. 初始化区块串行队列（最多 2×2）；若存档中保存了本单采矿进度则直接无缝续挖，不再下沉入口
        if (phase == Phase.INIT) {
            ChunkRange range = parseRange(order.extraArg());
            if (range == null) {
                range = computeRange(order.boxMin(), order.boxMax(), order.targetPos());
            }
            if (!range.withinLimit()) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable("message.biocomputer_maid_bridge.job.mining.chunk_limit", range.spanX(), range.spanZ()),
                    true
                );
                return StepResult.FAILED;
            }
            chunkQueue.clear();
            for (int cz = range.minCz(); cz <= range.maxCz(); cz++) {
                for (int cx = range.minCx(); cx <= range.maxCx(); cx++) {
                    chunkQueue.add(new ChunkPos(cx, cz));
                }
            }
            if (chunkQueue.isEmpty()) return StepResult.DONE;
            rangeStartY = range.startY();
            activeProgressKey = level.dimension().location() + "|" + range.encode();

            if (data != null && data.hasMiningProgress()
                && activeProgressKey.equals(data.getMiningProgressKey())
                && data.getMiningChunkIdx() < chunkQueue.size()) {
                resumeSavedChunkProgress(level, maid, order, data);
            } else {
                currentChunkIdx = 0;
                startY = resolveOrInitChunkStartY(level, chunkQueue.getFirst(), rangeStartY);
                beginCurrentChunk(level, maid, order);
            }
        }

        if (currentChunkIdx >= chunkQueue.size()) {
            PENDING_ORE_SCANS.remove(maid.getUUID());
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable(
                    "message.biocomputer_maid_bridge.job.mining.done",
                    chunksFinished, blocksMined, oresMined, torchesPlaced, fluidsSealed
                ),
                false
            );
            return StepResult.DONE;
        }

        ChunkPos chunk = chunkQueue.get(currentChunkIdx);

        return switch (phase) {
            case APPROACH_CHUNK_START -> tickApproachChunkStart(level, maid, station, order, nav, chunk);
            case SPIRAL_CARVE -> tickSpiralCarve(level, maid, station, order, nav, chunk);
            case WAIT_CHUNK_SCAN -> tickWaitChunkScan(level, maid, station, order, chunk);
            case BRANCH_TO_ORE -> tickBranchToOre(level, maid, station, order, nav);
            case VEIN_MINE -> tickVeinMine(level, maid, station, order, nav);
            case RETURN_TO_SPIRAL -> tickReturnToSpiral(level, maid, station, order, nav, chunk);
            case CLIMB_OUT_FOR_DEPOSIT -> tickClimbOut(level, maid, station, order, nav, ClimbMode.FOR_DEPOSIT);
            case DESCEND_BACK_TO_WORK -> tickDescendBack(level, maid, station, order, nav);
            case CLIMB_OUT_CHUNK_DONE -> tickClimbOut(level, maid, station, order, nav, ClimbMode.CHUNK_DONE);
            case CLIMB_OUT_AND_FAIL -> tickClimbOut(level, maid, station, order, nav, ClimbMode.AND_FAIL);
            default -> StepResult.CONTINUE;
        };
    }

    // ==================== 遇险逃离检测（不看血量，被索敌/受击即逃） ====================

    @Nullable
    private StepResult checkThreatForRetreat(ServerLevel level, EntityMaid maid) {
        LivingEntity lastAttacker = maid.getLastHurtByMob();
        if (lastAttacker != null && lastAttacker.isAlive()
            && (maid.hurtTime > 0 || (maid.tickCount - maid.getLastHurtByMobTimestamp()) <= 60)
            && isHostileThreat(maid, lastAttacker)) {
            lastThreatPos = maid.blockPosition().immutable();
            lastThreatName = lastAttacker.getDisplayName().getString();
            PENDING_ORE_SCANS.remove(maid.getUUID());
            LOGGER.warn("[MaidBridge] ChunkMining retreat (hurt by {}): {}", lastThreatName, describeState());
            return StepResult.EMERGENCY_RETREAT;
        }

        if (maid.tickCount % 5 != 0) {
            return null;
        }
        AABB box = maid.getBoundingBox().inflate(18.0, 8.0, 18.0);
        List<Mob> targetingMobs = level.getEntitiesOfClass(Mob.class, box, m ->
            m.isAlive() && m.getTarget() == maid && isHostileThreat(maid, m)
        );
        if (!targetingMobs.isEmpty()) {
            Mob nearest = targetingMobs.getFirst();
            double best = nearest.distanceToSqr(maid);
            for (int i = 1; i < targetingMobs.size(); i++) {
                Mob m = targetingMobs.get(i);
                double d = m.distanceToSqr(maid);
                if (d < best) {
                    best = d;
                    nearest = m;
                }
            }
            lastThreatPos = maid.blockPosition().immutable();
            lastThreatName = nearest.getDisplayName().getString();
            PENDING_ORE_SCANS.remove(maid.getUUID());
            LOGGER.warn("[MaidBridge] ChunkMining retreat (targeted by {}): {}", lastThreatName, describeState());
            return StepResult.EMERGENCY_RETREAT;
        }
        return null;
    }

    private static boolean isHostileThreat(EntityMaid maid, LivingEntity entity) {
        if (entity == maid || entity instanceof EntityMaid || entity instanceof Player) return false;
        if (entity instanceof TamableAnimal tame && tame.getOwnerUUID() != null) return false;
        return true;
    }

    // ==================== 子任务①：蓝色切入口 + 红色环道向下挖楼梯 + 每 3 格侧壁火把 ====================

    private void beginCurrentChunk(ServerLevel level, EntityMaid maid, StationTaskOrder order) {
        ChunkPos chunk = chunkQueue.get(currentChunkIdx);
        // 先确保目标区块已加载，保证入口地表高度与预扫描绝不读到未加载空数据
        level.getChunk(chunk.x, chunk.z);
        startY = resolveOrInitChunkStartY(level, chunk, rangeStartY);

        spiralStep = 0;
        currentY = startY;
        consecutiveBedrockSteps = 0;
        chunkScanLoaded = false;
        chunkOresByY.clear();
        skippedOrePositions.clear();
        carveQueue.clear();
        branchSteps.clear();
        branchTrail.clear();
        branchCursor = 0;
        branchReturnCursor = 0;
        pendingVein.clear();
        spiralTrail.clear();
        protectedStairFloors.clear();
        protectedBranchFloors.clear();
        climbCursor = 0;
        phaseAfterDescend = Phase.SPIRAL_CARVE;
        depositAfterBranchReturn = false;
        failAfterBranchReturn = false;
        entryWarpLogged = false;
        descendWarpAttempted = false;
        sandRefillRetries = 0;
        stepAsideFailCount = 0;
        branchStepCarveCycles = 0;
        branchStepCarved = false;
        sameFluidSealCount = 0;
        lastFluidSealPos = null;
        steppingOntoExitSurface = false;
        pendingFailureMessage = null;
        pendingShortageItem = null;
        breakTracker.clear(level, maid);
        cooldownTicks = 0;
        tunnelNudgeTicks = 0;
        tunnelNudgeWindowTicks = 0;
        tunnelNudgeStallWindows = 0;
        lastTunnelPos = null;
        currentSpiralFeet = spiralFeetPos(chunk, 0, currentY);
        exitSurfacePos = resolveEntryStandPos(level, currentSpiralFeet);
        phase = Phase.APPROACH_CHUNK_START;

        persistProgress(maid);

        LOGGER.info(
            "[MaidBridge] ChunkMining start chunk=({},{}) idx={}/{} reqStartY={} resolvedStartY={} entry=({}) entryStand={} maid=({},{},{})",
            chunk.x, chunk.z, currentChunkIdx + 1, chunkQueue.size(), rangeStartY, startY,
            currentSpiralFeet.toShortString(), exitSurfacePos != null ? exitSurfacePos.toShortString() : "NONE",
            maid.getBlockX(), maid.getBlockY(), maid.getBlockZ()
        );

        // 严格对齐实际 headY 范围：[minStopY + 1 .. startY]（step>=1 时 headY 从 startY 逐层降至 minStopY + 1）
        int minStopY = level.getMinBuildHeight() + 6;
        int minScanY = minStopY + 1;
        int maxScanY = Math.max(minScanY, Math.min(level.getMaxBuildHeight() - 2, startY));
        PENDING_ORE_SCANS.put(maid.getUUID(), new PendingChunkOreScan(
            level.dimension(), chunk.x, chunk.z, minScanY, maxScanY, order.forcePrecious()
        ));
    }

    /**
     * 存档重进后无缝恢复采矿进度：沿用首次保存的 {@code resolvedStartY} 与 {@code spiralStep}，
     * 重建螺旋轨迹与楼梯保护地板，绝不再重复下探入口把通道挖深 1 格！
     */
    private void resumeSavedChunkProgress(ServerLevel level, EntityMaid maid, StationTaskOrder order, MaidTerminalData data) {
        currentChunkIdx = data.getMiningChunkIdx();
        chunksFinished = data.getMiningChunksFinished();
        ChunkPos chunk = chunkQueue.get(currentChunkIdx);
        level.getChunk(chunk.x, chunk.z);

        startY = data.getMiningResolvedStartY();
        ChunkMiningAnchorData anchorData = ChunkMiningAnchorData.get(level);
        if (anchorData.getAnchorStartY(chunk) == null) {
            anchorData.setAnchorStartY(chunk, startY);
        }
        spiralStep = Math.max(0, data.getMiningSpiralStep());
        currentY = data.getMiningCurrentY();
        consecutiveBedrockSteps = 0;
        chunkScanLoaded = false;
        chunkOresByY.clear();
        skippedOrePositions.clear();
        carveQueue.clear();
        branchSteps.clear();
        branchTrail.clear();
        branchCursor = 0;
        branchReturnCursor = 0;
        pendingVein.clear();
        spiralTrail.clear();
        protectedStairFloors.clear();
        protectedBranchFloors.clear();
        depositAfterBranchReturn = false;
        failAfterBranchReturn = false;
        entryWarpLogged = false;
        descendWarpAttempted = false;
        steppingOntoExitSurface = false;
        sandRefillRetries = 0;
        stepAsideFailCount = 0;
        branchStepCarveCycles = 0;
        branchStepCarved = false;
        sameFluidSealCount = 0;
        lastFluidSealPos = null;
        pendingFailureMessage = null;
        pendingShortageItem = null;
        breakTracker.clear(level, maid);
        cooldownTicks = 0;
        tunnelNudgeTicks = 0;
        tunnelNudgeWindowTicks = 0;
        tunnelNudgeStallWindows = 0;
        lastTunnelPos = null;

        BlockPos entry = spiralFeetPos(chunk, 0, startY);
        exitSurfacePos = resolveEntryStandPos(level, entry);

        // 重建 0..spiralStep 的已掘进楼梯轨迹与踏板保护集
        for (int s = 0; s <= spiralStep; s++) {
            BlockPos feet = spiralFeetPos(chunk, s, startY - s);
            spiralTrail.add(feet.immutable());
            protectedStairFloors.add(feet.below().immutable());
        }
        currentSpiralFeet = spiralFeetPos(chunk, spiralStep, currentY);

        int minStopY = level.getMinBuildHeight() + 6;
        int minScanY = minStopY + 1;
        int maxScanY = Math.max(minScanY, Math.min(level.getMaxBuildHeight() - 2, startY));
        PENDING_ORE_SCANS.put(maid.getUUID(), new PendingChunkOreScan(
            level.dimension(), chunk.x, chunk.z, minScanY, maxScanY, order.forcePrecious()
        ));

        if (spiralStep <= 0) {
            phase = Phase.APPROACH_CHUNK_START;
        } else {
            climbCursor = findNearestTrailIndex(maid.blockPosition());
            phaseAfterDescend = Phase.WAIT_CHUNK_SCAN;
            phase = Phase.DESCEND_BACK_TO_WORK;
        }
        LOGGER.info(
            "[MaidBridge] ChunkMining resume chunk=({},{}) idx={}/{} savedStartY={} step={} curY={} maid=({},{},{})",
            chunk.x, chunk.z, currentChunkIdx + 1, chunkQueue.size(), startY, spiralStep, currentY,
            maid.getBlockX(), maid.getBlockY(), maid.getBlockZ()
        );
    }

    private void persistProgress(EntityMaid maid) {
        if (activeTerminalData == null || activeProgressKey.isEmpty()) return;
        activeTerminalData.saveMiningProgress(
            activeProgressKey, currentChunkIdx, startY, spiralStep, currentY, chunksFinished
        );
        maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, activeTerminalData);
    }

    private StepResult tickApproachChunkStart(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav,
        ChunkPos chunk
    ) {
        BlockPos entry = spiralFeetPos(chunk, 0, currentY);
        if (!level.hasChunk(entry.getX() >> 4, entry.getZ() >> 4)) {
            // 区块暂未加载：若装有跃迁升级且远距可先靠近/跃迁，否则暂停等待加载而不每 tick 强行同步 getChunk
            if (station.hasWarpDispatchUpgrade() && !entryWarpLogged) {
                entryWarpLogged = true;
                BlockPos warpPos = StationWarpHelper.findSafeWarpPos(level, entry.above());
                if (warpPos != null) {
                    LOGGER.info("[MaidBridge] ChunkMining warp to unloaded entry=({})", warpPos.toShortString());
                    StationWarpHelper.warpMaid(maid, level, warpPos);
                }
            }
            return StepResult.CONTINUE;
        }
        BlockPos standPos;
        if (entry.equals(cachedEntryKey) && cachedEntryStandPos != null && isSafeStandPos(level, cachedEntryStandPos)) {
            standPos = cachedEntryStandPos;
        } else {
            standPos = resolveEntryStandPos(level, entry);
            cachedEntryKey = entry.immutable();
            cachedEntryStandPos = standPos != null ? standPos.immutable() : null;
        }
        if (standPos == null) {
            LOGGER.warn("[MaidBridge] ChunkMining entry has no safe dry stand pos: entry=({}) chunk=({},{})",
                entry.toShortString(), chunk.x, chunk.z);
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.mining.entry_unsafe", entry.toShortString()),
                true
            );
            return StepResult.FAILED;
        }

        // 同维超距、高度差较大（如上一个区块井底切至下一区块地表）或中间区块未加载且有跃迁升级时，直接跃迁至安全落脚格
        if (station.hasWarpDispatchUpgrade()
            && (Math.abs(maid.getBlockY() - standPos.getY()) >= 12
                || StationWarpHelper.shouldWarpToTarget(level, maid, level, standPos))) {
            if (!entryWarpLogged) {
                entryWarpLogged = true;
                LOGGER.info("[MaidBridge] ChunkMining warp to entryStand=({})", standPos.toShortString());
                StationWarpHelper.warpMaid(maid, level, standPos);
                return StepResult.CONTINUE;
            }
        }

        if (!moveToTunnelSpot(level, maid, nav, standPos, 3.2)) {
            return StepResult.CONTINUE;
        }
        sandRefillRetries = 0;
        stepAsideFailCount = 0;
        prepareSpiralStep(level, chunk);
        phase = Phase.SPIRAL_CARVE;
        return StepResult.CONTINUE;
    }

    /**
     * 按图 1 精确规划当前阶梯步的待挖断面：
     * - step = 0（蓝色地表切入口 (1,15)）：挖 2 格高（脚 y、头 y+1）；
     * - step ≥ 1（红色回字环道 x/z ∈ [1,14]）：挖 3 格高（脚 y、头 y+1、顶 y+2），
     *   仅预清理紧贴顶棚 1 格的重力方块（确保距离恒 ≤ 2.7 格）；若更高层落沙回填则由开挖后净空复检自动补清。
     */
    private void prepareSpiralStep(ServerLevel level, ChunkPos chunk) {
        carveQueue.clear();
        BlockPos feet = spiralFeetPos(chunk, spiralStep, currentY);
        currentSpiralFeet = feet;

        int topClear = spiralStep == 0 ? 1 : 2;
        BlockPos capAbove = feet.above(topClear + 1);
        if (level.isLoaded(capAbove) && level.getBlockState(capAbove).getBlock() instanceof FallingBlock) {
            carveQueue.addLast(capAbove);
        }
        for (int dy = topClear; dy >= 0; dy--) {
            carveQueue.addLast(feet.above(dy));
        }
    }

    private StepResult tickSpiralCarve(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav,
        ChunkPos chunk
    ) {
        BlockPos feet = currentSpiralFeet != null ? currentSpiralFeet : spiralFeetPos(chunk, spiralStep, currentY);

        // 先加固前一步与当前步的返程路基（空洞补垫脚石，沙子/砂砾不伤镐替换为圆石/深板岩圆石）
        if (!spiralTrail.isEmpty()) {
            BlockPos prevFloor = spiralTrail.getLast().below();
            FloorCheck prevCheck = ensureSolidFloor(level, maid, station, order, nav, prevFloor);
            if (prevCheck == FloorCheck.ACTED) {
                cooldownTicks = 2;
                return StepResult.CONTINUE;
            }
            if (prevCheck == FloorCheck.NO_FILLER) {
                pendingShortageItem = fillerShortageComponent();
                return beginClimbOutAndFail(maid, Component.translatable("message.biocomputer_maid_bridge.job.mining.stair_floor_no_filler"));
            }
        }
        FloorCheck curFloor = ensureSolidFloor(level, maid, station, order, nav, feet.below());
        if (curFloor == FloorCheck.ACTED) {
            cooldownTicks = 2;
            return StepResult.CONTINUE;
        }
        if (curFloor == FloorCheck.NO_FILLER) {
            pendingShortageItem = fillerShortageComponent();
            return beginClimbOutAndFail(maid, Component.translatable("message.biocomputer_maid_bridge.job.mining.cliff_no_filler"));
        }

        StepResult mineRes = drainCarveQueue(level, maid, station, order, nav, false);
        if (mineRes != StepResult.DONE) {
            return mineRes;
        }

        // 多层落沙/砂砾回填校验：确认整个断面净空真正无阻挡、非流体，才允许踩入并登记 trail！
        int topClear = spiralStep == 0 ? 1 : 2;
        if (requeueIfClearanceBlocked(level, feet, topClear)) {
            sandRefillRetries++;
            if (sandRefillRetries > MAX_SAND_REFILL_RETRIES) {
                return beginClimbOutAndFail(maid, Component.translatable("message.biocomputer_maid_bridge.job.mining.falling_sand_blocked"));
            }
            cooldownTicks = 3;
            return StepResult.CONTINUE;
        }
        sandRefillRetries = 0;

        if (!moveToTunnelSpot(level, maid, nav, feet, 2.4)) {
            return StepResult.CONTINUE;
        }
        if (spiralTrail.isEmpty() || !spiralTrail.getLast().equals(feet)) {
            spiralTrail.add(feet.immutable());
        }
        protectedStairFloors.add(feet.below().immutable());

        // 按图 2 精确补火把（#14 火把为可选项：无火把仅首次温和提示并继续正常挖矿，补到火把后恢复插火把并复位提示）
        if (spiralStep >= 1 && (spiralStep - 1) % TORCH_STEP_INTERVAL == 0) {
            TorchPlaceResult torchRes = tryPlaceStairTorch(level, maid, station, order, feet, spiralStep);
            if (torchRes == TorchPlaceResult.OUT_OF_TORCHES) {
                handleOutOfTorches(level, maid, station, order);
            } else if (torchRes == TorchPlaceResult.PLACED) {
                noTorchNotified = false;
            }
        }

        // 仅在红色环道阶段（step >= 1）检查当前头部高度 headY 是否有预扫描标定的矿石
        if (spiralStep >= 1) {
            if (!chunkScanLoaded) {
                phase = Phase.WAIT_CHUNK_SCAN;
                return StepResult.CONTINUE;
            }
            int headY = feet.getY() + 1;
            OreSelectResult selectRes = trySelectNextOreAtHeadY(level, maid, station, order, chunk, headY);
            if (selectRes == OreSelectResult.SELECTED) {
                phase = Phase.BRANCH_TO_ORE;
                return StepResult.CONTINUE;
            }
            if (selectRes == OreSelectResult.TOOL_MISSING) {
                return beginClimbOutAndFail(
                    maid,
                    pendingFailureMessage != null
                        ? pendingFailureMessage
                        : Component.translatable("message.biocomputer_maid_bridge.job.mining.missing_pickaxe_default")
                );
            }
        }
        return advanceSpiralOrNextChunk(level, maid, station, order, chunk);
    }

    /** 校验 {@code feet..feet.above(topClear)} 是否被上方落沙/流体重新填回；若有则重新入队清理。 */
    private boolean requeueIfClearanceBlocked(ServerLevel level, BlockPos feet, int topClear) {
        boolean blocked = false;
        for (int dy = topClear; dy >= 0; dy--) {
            BlockPos p = feet.above(dy);
            if (!level.isLoaded(p)) continue;
            BlockState st = level.getBlockState(p);
            boolean solidOrFluid = !st.getCollisionShape(level, p).isEmpty() || !st.getFluidState().isEmpty();
            if (solidOrFluid && (st.getDestroySpeed(level, p) >= 0.0F || !st.getFluidState().isEmpty())) {
                carveQueue.addLast(p);
                blocked = true;
            }
        }
        return blocked;
    }

    private StepResult tickWaitChunkScan(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        ChunkPos chunk
    ) {
        if (!chunkScanLoaded) {
            PendingChunkOreScan scan = PENDING_ORE_SCANS.get(maid.getUUID());
            if (scan != null && !scan.done) {
                return StepResult.CONTINUE;
            }
            PENDING_ORE_SCANS.remove(maid.getUUID());
            chunkOresByY.clear();
            if (scan != null) {
                for (Map.Entry<Integer, List<BlockPos>> e : scan.oresByY.entrySet()) {
                    chunkOresByY.put(e.getKey(), new ArrayList<>(e.getValue()));
                }
            }
            chunkScanLoaded = true;
        }

        BlockPos feet = currentSpiralFeet != null ? currentSpiralFeet : spiralFeetPos(chunk, spiralStep, currentY);
        OreSelectResult selectRes = trySelectNextOreAtHeadY(level, maid, station, order, chunk, feet.getY() + 1);
        if (selectRes == OreSelectResult.SELECTED) {
            phase = Phase.BRANCH_TO_ORE;
            return StepResult.CONTINUE;
        }
        if (selectRes == OreSelectResult.TOOL_MISSING) {
            return beginClimbOutAndFail(
                maid,
                pendingFailureMessage != null
                    ? pendingFailureMessage
                    : Component.translatable("message.biocomputer_maid_bridge.job.mining.missing_pickaxe_default")
            );
        }
        return advanceSpiralOrNextChunk(level, maid, station, order, chunk);
    }

    // ==================== 子任务②：同高 1×2 横向支道 + 无定形一次性连锁采集 ====================

    private OreSelectResult trySelectNextOreAtHeadY(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        ChunkPos chunk,
        int headY
    ) {
        List<BlockPos> ores = chunkOresByY.get(headY);
        if (ores == null || ores.isEmpty()) return OreSelectResult.NONE;

        BlockPos anchor = currentSpiralFeet != null ? currentSpiralFeet : spiralFeetPos(chunk, spiralStep, currentY);
        Set<Block> lowTierBlocksThisCall = new HashSet<>();
        while (!ores.isEmpty()) {
            BlockPos best = null;
            double bestDist = Double.MAX_VALUE;
            Iterator<BlockPos> it = ores.iterator();
            while (it.hasNext()) {
                BlockPos p = it.next();
                if (skippedOrePositions.contains(p)) {
                    it.remove();
                    continue;
                }
                if (!level.isLoaded(p) || !isOreBlock(level.getBlockState(p))) {
                    it.remove();
                    continue;
                }
                double d = p.distSqr(anchor);
                if (d < bestDist) {
                    bestDist = d;
                    best = p;
                }
            }
            if (best == null) break;

            // 预筛最近候选矿的可采等级：若挖掘等级不足（含自动合成失败），记录跳过并继续选下一颗；
            // 若完全无可用镐且合成失败，则按必需工具缺失安全中止并报警。
            BlockState bestState = level.getBlockState(best);
            if (lowTierBlocksThisCall.contains(bestState.getBlock())) {
                notifyLowTierBlockSkipped(level, station, order, best, bestState, HiddenJobSupport.ToolKind.PICKAXE);
                skippedOrePositions.add(best.immutable());
                ores.remove(best);
                continue;
            }
            HiddenJobSupport.ToolPrepResult prep = HiddenJobSupport.prepareToolForBlock(level, station, maid, order, bestState);
            if (!prep.ready()) {
                if (prep.insufficientTier()) {
                    lowTierBlocksThisCall.add(bestState.getBlock());
                    notifyLowTierBlockSkipped(level, station, order, best, bestState, prep.missingKind());
                    skippedOrePositions.add(best.immutable());
                    ores.remove(best);
                    continue;
                }
                pendingShortageItem = HiddenJobSupport.ToolKind.displayComponentOrDefault(
                    prep.missingKind(), HiddenJobSupport.ToolKind.PICKAXE
                );
                pendingFailureMessage = buildToolProblemMessage(prep, bestState);
                return OreSelectResult.TOOL_MISSING;
            }

            // 选路阶段避开已有楼梯踏板：若两条 L 形路线都会破坏楼梯地板，则跳过该矿石尝试下一颗
            if (!buildHorizontalBranchSteps(anchor, best, chunk)) {
                LOGGER.info("[MaidBridge] ChunkMining skip ore ({}) whose branch intersects stair floor | {}",
                    best.toShortString(), describeState());
                skippedOrePositions.add(best.immutable());
                ores.remove(best);
                continue;
            }

            activeOreSeed = best;
            protectedBranchFloors.clear();
            branchTrail.clear();
            branchTrail.add(anchor.immutable());
            branchCursor = 0;
            sandRefillRetries = 0;
            stepAsideFailCount = 0;
            branchStepCarveCycles = 0;
            branchStepCarved = false;
            sameFluidSealCount = 0;
            lastFluidSealPos = null;
            carveQueue.clear();
            return OreSelectResult.SELECTED;
        }
        if (ores.isEmpty()) {
            chunkOresByY.remove(headY);
        }
        return OreSelectResult.NONE;
    }

    /**
     * 构建严格与当前头部同高的 1×2 横向支道（脚部恒定在 {@code orePos.getY() - 1}，头部恒定在 {@code orePos.getY()}）：
     * <ul>
     *   <li>支道走廊始终保持在内缩安全区 {@code lx, lz ∈ [1, 14]} 内，绝不挖穿到邻区块；</li>
     *   <li>支持顺手采集最外圈 {@code lx/lz ∈ {0, 15}} 护墙上的矿石：走廊停在紧邻该外圈矿的内圈立足格（距矿 ≤ 1.41 格），
     *       女仆站定后直接伸手连锁采掉外圈矿脉；</li>
     *   <li>先评估两条经典 L 形路线，若均与 {@link #protectedStairFloors} 冲突，则自动在 14×14 网格内做有界 BFS 绕开楼梯踏板。</li>
     * </ul>
     */
    private boolean buildHorizontalBranchSteps(BlockPos anchor, BlockPos orePos, ChunkPos chunk) {
        branchSteps.clear();
        int minX = (chunk.x << 4) + 1;
        int maxX = (chunk.x << 4) + 14;
        int minZ = (chunk.z << 4) + 1;
        int maxZ = (chunk.z << 4) + 14;
        int branchY = anchor.getY();

        int ax = anchor.getX();
        int az = anchor.getZ();
        int ox = orePos.getX();
        int oz = orePos.getZ();

        // 计算可站在内圈 [1,14] 伸手直接采集该矿石的合法停靠格集合
        Set<BlockPos> goalCells = collectInnerStandGoals(ox, oz, branchY, minX, maxX, minZ, maxZ);
        if (goalCells.isEmpty()) {
            return false;
        }
        // 锚点本身已在停靠格内 -> 无需挖支道，直接触及矿石触发连锁
        if (goalCells.contains(new BlockPos(ax, branchY, az))) {
            return true;
        }

        // 选择离锚点最近的停靠格尝试两条经典 L 形路线
        BlockPos bestGoal = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos g : goalCells) {
            double d = g.distSqr(anchor);
            if (d < bestDist) {
                bestDist = d;
                bestGoal = g;
            }
        }
        if (bestGoal != null) {
            boolean preferXFirst = (ax == minX || ax == maxX);
            List<BlockPos> primary = traceLBranchToGoal(ax, az, bestGoal.getX(), bestGoal.getZ(), branchY, preferXFirst);
            if (!intersectsStairFloors(primary)) {
                branchSteps.addAll(primary);
                return true;
            }
            List<BlockPos> secondary = traceLBranchToGoal(ax, az, bestGoal.getX(), bestGoal.getZ(), branchY, !preferXFirst);
            if (!intersectsStairFloors(secondary)) {
                branchSteps.addAll(secondary);
                return true;
            }
        }

        // 两条 L 形均撞到楼梯地板 -> 在 14×14 内圈网格做极轻量有界 BFS 绕行楼梯踏板
        List<BlockPos> bfsPath = bfsInnerBranch(anchor, goalCells, minX, maxX, minZ, maxZ, branchY);
        if (bfsPath != null) {
            branchSteps.addAll(bfsPath);
            return true;
        }
        return false;
    }

    private Set<BlockPos> collectInnerStandGoals(int ox, int oz, int branchY, int minX, int maxX, int minZ, int maxZ) {
        Set<BlockPos> goals = new HashSet<>();
        boolean isOuterWallOre = (ox < minX || ox > maxX || oz < minZ || oz > maxZ);
        if (isOuterWallOre) {
            // 外圈矿（如 lx=0/15 或 lz=0/15）：取投影到内圈 [1,14] 紧邻该矿的立足格（边矿距 1 格，四角矿斜距 √2 格）
            int gx = Math.max(minX, Math.min(maxX, ox));
            int gz = Math.max(minZ, Math.min(maxZ, oz));
            BlockPos g = new BlockPos(gx, branchY, gz);
            if (!isStairFloorBlocked(g)) {
                goals.add(g);
            }
            return goals;
        }
        // 内圈矿：四邻位于 [1,14] 内且不踩楼梯踏板的相邻格均是合法停靠点
        int[][] dirs = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };
        for (int[] d : dirs) {
            int gx = ox + d[0];
            int gz = oz + d[1];
            if (gx < minX || gx > maxX || gz < minZ || gz > maxZ) continue;
            BlockPos g = new BlockPos(gx, branchY, gz);
            if (!isStairFloorBlocked(g)) {
                goals.add(g);
            }
        }
        return goals;
    }

    private static List<BlockPos> traceLBranchToGoal(int startX, int startZ, int gx, int gz, int branchY, boolean xFirst) {
        List<BlockPos> steps = new ArrayList<>();
        int x = startX;
        int z = startZ;
        if (xFirst) {
            while (x != gx) {
                x += Integer.compare(gx, x);
                steps.add(new BlockPos(x, branchY, z));
            }
            while (z != gz) {
                z += Integer.compare(gz, z);
                steps.add(new BlockPos(x, branchY, z));
            }
        } else {
            while (z != gz) {
                z += Integer.compare(gz, z);
                steps.add(new BlockPos(x, branchY, z));
            }
            while (x != gx) {
                x += Integer.compare(gx, x);
                steps.add(new BlockPos(x, branchY, z));
            }
        }
        return steps;
    }

    @Nullable
    private List<BlockPos> bfsInnerBranch(
        BlockPos anchor,
        Set<BlockPos> goalCells,
        int minX,
        int maxX,
        int minZ,
        int maxZ,
        int branchY
    ) {
        BlockPos start = new BlockPos(anchor.getX(), branchY, anchor.getZ());
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        Map<BlockPos, BlockPos> parent = new HashMap<>();
        queue.addLast(start);
        parent.put(start, null);

        int[][] dirs = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };
        BlockPos reached = null;
        while (!queue.isEmpty()) {
            BlockPos cur = queue.pollFirst();
            if (goalCells.contains(cur)) {
                reached = cur;
                break;
            }
            for (int[] d : dirs) {
                int nx = cur.getX() + d[0];
                int nz = cur.getZ() + d[1];
                if (nx < minX || nx > maxX || nz < minZ || nz > maxZ) continue;
                BlockPos nb = new BlockPos(nx, branchY, nz);
                if (parent.containsKey(nb)) continue;
                if (isStairFloorBlocked(nb)) continue;
                parent.put(nb, cur);
                queue.addLast(nb);
            }
        }
        if (reached == null) return null;

        List<BlockPos> rev = new ArrayList<>();
        BlockPos p = reached;
        while (p != null && !p.equals(start)) {
            rev.add(p);
            p = parent.get(p);
        }
        List<BlockPos> path = new ArrayList<>(rev.size());
        for (int i = rev.size() - 1; i >= 0; i--) {
            path.add(rev.get(i));
        }
        return path;
    }

    private boolean isStairFloorBlocked(BlockPos step) {
        return protectedStairFloors.contains(step) || protectedStairFloors.contains(step.above());
    }

    private boolean intersectsStairFloors(List<BlockPos> steps) {
        for (BlockPos step : steps) {
            if (isStairFloorBlocked(step)) {
                return true;
            }
        }
        return false;
    }

    private StepResult tickBranchToOre(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        if (activeOreSeed == null || !level.isLoaded(activeOreSeed) || !isOreBlock(level.getBlockState(activeOreSeed))) {
            return beginReturnToSpiral(false, false);
        }

        while (branchCursor < branchSteps.size()) {
            BlockPos step = branchSteps.get(branchCursor);

            // 1. 仅在当前步尚未完成开挖确认时执行路基加固、断面入队与挖掘（彻底消除女仆走过去期间 0.3 秒误杀！）
            if (!branchStepCarved) {
                FloorCheck floorCheck = ensureSolidFloor(level, maid, station, order, nav, step.below());
                if (floorCheck == FloorCheck.ACTED) {
                    cooldownTicks = 2;
                    return StepResult.CONTINUE;
                }
                if (floorCheck == FloorCheck.NO_FILLER) {
                    skippedOrePositions.add(activeOreSeed.immutable());
                    return beginReturnToSpiral(false, false);
                }

                if (carveQueue.isEmpty()) {
                    // 仅在真正需要重新入队开挖同一格时计数，防止落沙/极端异常自锁
                    branchStepCarveCycles++;
                    if (branchStepCarveCycles > MAX_BRANCH_STEP_RETRIES) {
                        LOGGER.warn("[MaidBridge] ChunkMining branch step stalled at ({}), skipping ore ({}) | {}",
                            step.toShortString(), activeOreSeed.toShortString(), describeState());
                        skippedOrePositions.add(activeOreSeed.immutable());
                        return beginReturnToSpiral(false, false);
                    }
                    BlockPos capAbove = step.above(2);
                    if (level.isLoaded(capAbove) && level.getBlockState(capAbove).getBlock() instanceof FallingBlock) {
                        carveQueue.addLast(capAbove);
                    }
                    carveQueue.addLast(step.above());
                    carveQueue.addLast(step);
                }

                StepResult res = drainCarveQueue(level, maid, station, order, nav, true);
                if (res == StepResult.CONTINUE) {
                    return StepResult.CONTINUE;
                }
                if (res == StepResult.FAILED) {
                    if (pendingFailureMessage != null) {
                        return beginReturnToSpiral(false, true);
                    }
                    skippedOrePositions.add(activeOreSeed.immutable());
                    removeOreFromIndex(activeOreSeed);
                    return beginReturnToSpiral(false, false);
                }
                if (res == StepResult.NEED_TEMP_DEPOSIT) {
                    if (station.hasWarpDispatchUpgrade()) {
                        // 有跃迁升级：原地保持支道进度，由 TerminalBehavior 记点瞬移回站卸货后再传回原位！
                        return StepResult.NEED_TEMP_DEPOSIT;
                    }
                    return beginReturnToSpiral(true, false);
                }

                // 支道落沙回填校验：确保 1×2 净空真正通畅才置位 branchStepCarved=true
                if (requeueIfClearanceBlocked(level, step, 1)) {
                    sandRefillRetries++;
                    if (sandRefillRetries > MAX_SAND_REFILL_RETRIES) {
                        skippedOrePositions.add(activeOreSeed.immutable());
                        return beginReturnToSpiral(false, false);
                    }
                    cooldownTicks = 3;
                    return StepResult.CONTINUE;
                }
                sandRefillRetries = 0;
                branchStepCarved = true;
            }

            // 2. 净空已挖通：平稳走入 step（走路期间绝不重复入队、绝不增加 branchStepCarveCycles）
            if (!moveToTunnelSpot(level, maid, nav, step, 2.5)) {
                return StepResult.CONTINUE;
            }
            // 万一走路期间上方又塌下沙子把 step 堵住，重新开挖一次
            if (requeueIfClearanceBlocked(level, step, 1)) {
                branchStepCarved = false;
                cooldownTicks = 2;
                return StepResult.CONTINUE;
            }
            protectedBranchFloors.add(step.below().immutable());
            if (branchTrail.isEmpty() || !branchTrail.getLast().equals(step)) {
                branchTrail.add(step.immutable());
            }

            int walked = branchCursor + 1;
            if (walked >= BRANCH_TORCH_INTERVAL && walked % BRANCH_TORCH_INTERVAL == 0) {
                TorchPlaceResult torchRes = tryPlaceBranchTorch(level, maid, station, order, step);
                if (torchRes == TorchPlaceResult.OUT_OF_TORCHES) {
                    handleOutOfTorches(level, maid, station, order);
                } else if (torchRes == TorchPlaceResult.PLACED) {
                    noTorchNotified = false;
                }
            }
            branchCursor++;
            branchStepCarved = false;
            branchStepCarveCycles = 0;
            sameFluidSealCount = 0;
            lastFluidSealPos = null;
        }

        // 抵达矿石面前：按 FTB Ultimine「无定形」规则一次性收集 26 邻域相连同种矿脉（上限 64 格，严格限定在选定区块集合内）
        pendingVein.clear();
        if (activeOreSeed != null && level.isLoaded(activeOreSeed) && isOreBlock(level.getBlockState(activeOreSeed))) {
            Set<ChunkPos> allowedChunks = new HashSet<>(chunkQueue);
            collectShapelessOreVein(level, activeOreSeed, order.forcePrecious(), allowedChunks, pendingVein);
        }
        if (pendingVein.isEmpty()) {
            return beginReturnToSpiral(false, false);
        }
        phase = Phase.VEIN_MINE;
        return StepResult.CONTINUE;
    }

    /**
     * FTB Ultimine「无定形」一次性连锁采集：
     * - 校验工具与挖掘等级，对着第一块矿石完成一次挖掘读条后，一口气把相连同种矿脉（石头/深板岩/下界互通）全部采走；
     * - 绝不破坏女仆正脚下那一格；若矿脉块正好处于返程路基上，采完立即原地补垫脚石；
     * - 产物直接收进女仆背包（放不下掉在女仆脚边），完整结算时运/精准/效率/自动熔炼与耐久；
     * - 任何因岩浆封堵失败跳过的种子矿必标记进 {@code skippedOrePositions}，绝不产生 VEIN↔RETURN 死循环。
     */
    private StepResult tickVeinMine(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        if (pendingVein.isEmpty()) {
            breakTracker.clear(level, maid);
            return beginReturnToSpiral(false, false);
        }

        // 优先选种子矿本身，其次仅选距离女仆 ≤ 4.8 格内的可达矿石作为触发点（不再用全局 trail 点误判可达）
        BlockPos triggerOre = null;
        BlockState triggerState = null;
        for (BlockPos p : pendingVein) {
            if (!level.isLoaded(p)) continue;
            BlockState st = level.getBlockState(p);
            if (st.isAir() || st.getDestroySpeed(level, p) < 0.0F || isStandingDirectlyOn(maid, p)) continue;
            double dSqr = maid.distanceToSqr(p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5);
            if (dSqr <= 4.8 * 4.8 || p.equals(activeOreSeed)) {
                triggerOre = p;
                triggerState = st;
                break;
            }
        }
        if (triggerOre == null || triggerState == null) {
            if (activeOreSeed != null) {
                LOGGER.warn("[MaidBridge] ChunkMining skipping unreachable vein seed=({}) {}", activeOreSeed.toShortString(), describeState());
                skippedOrePositions.add(activeOreSeed.immutable());
            }
            pendingVein.clear();
            breakTracker.clear(level, maid);
            return beginReturnToSpiral(false, false);
        }

        // 触发前先全六面封堵紧邻水/岩浆
        FluidSealResult preSeal = sealAllAdjacentFluids(level, maid, station, order, triggerOre);
        if (preSeal == FluidSealResult.SEALED) {
            cooldownTicks = 2;
            return StepResult.CONTINUE;
        }
        if (preSeal == FluidSealResult.FAILED && hasAdjacentLava(level, triggerOre)) {
            skippedOrePositions.add(triggerOre.immutable());
            if (activeOreSeed != null) skippedOrePositions.add(activeOreSeed.immutable());
            pendingVein.clear();
            breakTracker.clear(level, maid);
            return beginReturnToSpiral(false, false);
        }

        HiddenJobSupport.ToolPrepResult prep = HiddenJobSupport.prepareToolForBlock(level, station, maid, order, triggerState);
        if (!prep.ready()) {
            breakTracker.clear(level, maid);
            if (prep.insufficientTier()) {
                notifyLowTierBlockSkipped(level, station, order, triggerOre, triggerState, prep.missingKind());
                skippedOrePositions.add(triggerOre.immutable());
                removeOreFromIndex(triggerOre);
                if (activeOreSeed != null) {
                    skippedOrePositions.add(activeOreSeed.immutable());
                    removeOreFromIndex(activeOreSeed);
                }
                for (BlockPos vp : pendingVein) {
                    skippedOrePositions.add(vp.immutable());
                    removeOreFromIndex(vp);
                }
                pendingVein.clear();
                return beginReturnToSpiral(false, false);
            }
            pendingShortageItem = HiddenJobSupport.ToolKind.displayComponentOrDefault(
                prep.missingKind(), HiddenJobSupport.ToolKind.PICKAXE
            );
            pendingFailureMessage = buildToolProblemMessage(prep, triggerState);
            return beginReturnToSpiral(false, true);
        }

        if (!moveToWorkSpot(level, maid, nav, triggerOre, 4.8)) {
            breakTracker.clear(level, maid);
            return StepResult.CONTINUE;
        }

        int breakTicks = HiddenJobSupport.computeBreakIntervalTicks(level, triggerOre, triggerState, maid.getMainHandItem());
        if (!breakTracker.tickBreak(level, maid, triggerOre, triggerState, breakTicks)) {
            return StepResult.CONTINUE;
        }

        // 一次读条完成 -> 瞬间连锁采集整片同种矿脉！
        boolean needDeposit = false;
        boolean toolExhausted = false;
        BlockPos maidUnderFeet = maid.blockPosition().below();

        for (BlockPos orePos : pendingVein) {
            if (!level.isLoaded(orePos)) continue;
            // 绝对铁律：绝不挖女仆当前正脚下那格！
            if (orePos.equals(maidUnderFeet) || isStandingDirectlyOn(maid, orePos)) {
                skippedOrePositions.add(orePos.immutable());
                continue;
            }
            BlockState st = level.getBlockState(orePos);
            if (st.isAir() || st.getDestroySpeed(level, orePos) < 0.0F) continue;
            if (!order.forcePrecious() && PreciousBlockScanner.isPrecious(level, orePos, st)) continue;

            HiddenJobSupport.ToolPrepResult eachPrep = HiddenJobSupport.prepareToolForBlock(level, station, maid, order, st);
            if (!eachPrep.ready()) {
                if (eachPrep.insufficientTier()) {
                    notifyLowTierBlockSkipped(level, station, order, orePos, st, eachPrep.missingKind());
                    skippedOrePositions.add(orePos.immutable());
                    removeOreFromIndex(orePos);
                    continue;
                }
                pendingShortageItem = HiddenJobSupport.ToolKind.displayComponentOrDefault(
                    eachPrep.missingKind(), HiddenJobSupport.ToolKind.PICKAXE
                );
                pendingFailureMessage = buildToolProblemMessage(eachPrep, st);
                toolExhausted = true;
                break;
            }

            // 采前全六面流体封堵：若紧邻岩浆且无垫料封堵，跳过此块并登记 skippedOrePositions 防无限重入
            FluidSealResult seal = sealAllAdjacentFluids(level, maid, station, order, orePos);
            if (seal == FluidSealResult.FAILED && hasAdjacentLava(level, orePos)) {
                skippedOrePositions.add(orePos.immutable());
                continue;
            }

            boolean wasOre = isOreBlock(st);
            HiddenJobSupport.breakBlockAndCollect(level, maid, orePos, true);
            blocksMined++;
            if (wasOre) oresMined++;
            removeOreFromIndex(orePos);

            // 若该矿石正好是返程路基方块，立刻原地补放垫脚石，路基永不断档
            if (isProtectedFloor(orePos)) {
                placeFillerBlock(level, maid, station, order, orePos);
            }

            if (WirelessIORouter.isMaidBackpackFull(maid)) {
                needDeposit = true;
            }
        }

        // 防死循环兜底：本轮连锁结束后若种子矿石依然未被破坏（例如被岩浆或脚下铁律跳过），标记为已跳过
        if (!toolExhausted && activeOreSeed != null && level.isLoaded(activeOreSeed)
            && isOreBlock(level.getBlockState(activeOreSeed))) {
            skippedOrePositions.add(activeOreSeed.immutable());
        }

        pendingVein.clear();
        breakTracker.clear(level, maid);
        cooldownTicks = HiddenJobSupport.POST_BREAK_COOLDOWN_TICKS;

        if (needDeposit && !toolExhausted && station.hasWarpDispatchUpgrade()) {
            // 有跃迁升级：连锁采完直接原地瞬移卸货，传回原位后 pendingVein 为空自动顺滑退回环道
            return StepResult.NEED_TEMP_DEPOSIT;
        }
        return beginReturnToSpiral(needDeposit, toolExhausted);
    }

    private StepResult beginReturnToSpiral(boolean needDepositAfter, boolean failAfter) {
        depositAfterBranchReturn = needDepositAfter;
        failAfterBranchReturn = failAfter;
        branchReturnCursor = Math.max(0, branchTrail.size() - 1);
        branchStepCarved = false;
        carveQueue.clear();
        pendingVein.clear();
        phase = Phase.RETURN_TO_SPIRAL;
        return StepResult.CONTINUE;
    }

    private StepResult tickReturnToSpiral(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav,
        ChunkPos chunk
    ) {
        if (!branchTrail.isEmpty() && branchReturnCursor >= 0) {
            int idx = Math.min(branchReturnCursor, branchTrail.size() - 1);
            BlockPos wp = branchTrail.get(idx);
            FloorCheck fc = ensureSolidFloor(level, maid, station, order, nav, wp.below());
            if (fc == FloorCheck.ACTED) {
                cooldownTicks = 2;
                return StepResult.CONTINUE;
            }
            if (fc == FloorCheck.NO_FILLER) {
                pendingShortageItem = fillerShortageComponent();
                return beginClimbOutAndFail(maid, Component.translatable("message.biocomputer_maid_bridge.job.mining.branch_floor_no_filler"));
            }
            if (!moveToTunnelSpot(level, maid, nav, wp, 2.4)) {
                return StepResult.CONTINUE;
            }
            if (idx > 0) {
                branchReturnCursor = Math.max(0, idx - 2);
                return StepResult.CONTINUE;
            }
        }

        BlockPos back = currentSpiralFeet != null ? currentSpiralFeet : spiralFeetPos(chunk, spiralStep, currentY);
        if (!moveToTunnelSpot(level, maid, nav, back, 2.5)) {
            return StepResult.CONTINUE;
        }
        branchTrail.clear();
        branchSteps.clear();
        // 支道返程完毕后立即清空当前支道地板保护集，避免上一层支道污染下一层
        protectedBranchFloors.clear();
        branchStepCarveCycles = 0;
        sameFluidSealCount = 0;
        lastFluidSealPos = null;

        if (failAfterBranchReturn) {
            Component msg = pendingFailureMessage != null
                ? pendingFailureMessage
                : Component.translatable("message.biocomputer_maid_bridge.job.mining.obstacle_retreat");
            failAfterBranchReturn = false;
            pendingFailureMessage = null;
            return beginClimbOutAndFail(maid, msg);
        }

        if (depositAfterBranchReturn) {
            depositAfterBranchReturn = false;
            return beginTempDepositWithClimbOut(maid, Phase.WAIT_CHUNK_SCAN);
        }

        OreSelectResult selectRes = trySelectNextOreAtHeadY(level, maid, station, order, chunk, back.getY() + 1);
        if (selectRes == OreSelectResult.SELECTED) {
            phase = Phase.BRANCH_TO_ORE;
            return StepResult.CONTINUE;
        }
        if (selectRes == OreSelectResult.TOOL_MISSING) {
            return beginClimbOutAndFail(
                maid,
                pendingFailureMessage != null
                    ? pendingFailureMessage
                    : Component.translatable("message.biocomputer_maid_bridge.job.mining.missing_pickaxe_default")
            );
        }
        return advanceSpiralOrNextChunk(level, maid, station, order, chunk);
    }

    private StepResult advanceSpiralOrNextChunk(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        ChunkPos chunk
    ) {
        int nextStep = spiralStep + 1;
        int nextY = currentY - 1;
        BlockPos nextFeet = spiralFeetPos(chunk, nextStep, nextY);
        // 停止深度严格对齐：维度最低高度 + 6（主世界 Y = -58）
        int minStopY = level.getMinBuildHeight() + 6;

        boolean hitBottom = nextY < minStopY
            || (level.isLoaded(nextFeet) && level.getBlockState(nextFeet).is(Blocks.BEDROCK))
            || (level.isLoaded(nextFeet.below()) && level.getBlockState(nextFeet.below()).is(Blocks.BEDROCK));

        if (hitBottom) {
            consecutiveBedrockSteps++;
        } else {
            consecutiveBedrockSteps = 0;
        }

        if (nextY < minStopY || consecutiveBedrockSteps >= 2) {
            boolean hasMoreChunks = (currentChunkIdx + 1) < chunkQueue.size();
            if (hasMoreChunks && !station.hasWarpDispatchUpgrade() && spiralTrail.size() >= 3 && (startY - currentY) >= 2) {
                climbCursor = spiralTrail.size() - 1;
                phase = Phase.CLIMB_OUT_CHUNK_DONE;
                return StepResult.CONTINUE;
            }
            return finishCurrentChunkAndAdvance(level, maid, order);
        }

        spiralStep = nextStep;
        currentY = nextY;
        sandRefillRetries = 0;
        stepAsideFailCount = 0;
        persistProgress(maid);
        prepareSpiralStep(level, chunk);
        phase = Phase.SPIRAL_CARVE;
        return StepResult.CONTINUE;
    }

    // ==================== 公共挖掘 / 封堵流体 / 路基守护 / 补火把 ====================

    private StepResult drainCarveQueue(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav,
        boolean insideBranch
    ) {
        while (!carveQueue.isEmpty()) {
            BlockPos pos = carveQueue.peekFirst();
            if (!level.isLoaded(pos)) {
                carveQueue.pollFirst();
                continue;
            }
            BlockState st = level.getBlockState(pos);

            // 若目标格本身是水/岩浆，先用垫脚石封成实体再挖；带同格重复封堵上限防流体持续回流无限循环
            if (!st.getFluidState().isEmpty()) {
                if (pos.equals(lastFluidSealPos)) {
                    sameFluidSealCount++;
                } else {
                    lastFluidSealPos = pos.immutable();
                    sameFluidSealCount = 1;
                }
                if (sameFluidSealCount > MAX_SAME_FLUID_SEALS) {
                    LOGGER.warn("[MaidBridge] ChunkMining repeated fluid seal at ({}) count={} | {}",
                        pos.toShortString(), sameFluidSealCount, describeState());
                    sameFluidSealCount = 0;
                    lastFluidSealPos = null;
                    if (insideBranch) {
                        return StepResult.FAILED;
                    }
                    return beginClimbOutAndFail(maid, Component.translatable("message.biocomputer_maid_bridge.job.mining.fluid_reflow_unsealable"));
                }
                if (placeFillerBlock(level, maid, station, order, pos)) {
                    fluidsSealed++;
                    cooldownTicks = 2;
                    return StepResult.CONTINUE;
                }
                if (insideBranch) {
                    return StepResult.FAILED;
                }
                pendingShortageItem = fillerShortageComponent();
                return beginClimbOutAndFail(maid, Component.translatable("message.biocomputer_maid_bridge.job.mining.fluid_no_filler"));
            }

            if (st.isAir() || st.getDestroySpeed(level, pos) < 0.0F) {
                carveQueue.pollFirst();
                continue;
            }
            if (!order.forcePrecious() && PreciousBlockScanner.isPrecious(level, pos, st)) {
                carveQueue.pollFirst();
                continue;
            }

            // 铁律：绝对不挖女仆当前正脚下那一格！若正好站着，先挪开站稳；挪不开绝不 pollFirst 丢弃入口/楼梯块！
            if (isStandingDirectlyOn(maid, pos)) {
                if (stepAsideFromBlock(level, maid, nav, pos)) {
                    stepAsideFailCount = 0;
                    cooldownTicks = 2;
                    return StepResult.CONTINUE;
                }
                stepAsideFailCount++;
                if (stepAsideFailCount >= MAX_STEP_ASIDE_FAILS) {
                    stepAsideFailCount = 0;
                    if (insideBranch) {
                        return StepResult.FAILED;
                    }
                    return beginClimbOutAndFail(maid, Component.translatable("message.biocomputer_maid_bridge.job.mining.no_step_aside_spot"));
                }
                cooldownTicks = 3;
                return StepResult.CONTINUE;
            }
            stepAsideFailCount = 0;

            // 全六面流体探针：紧邻存在水或岩浆时先全部封堵；封堵失败时支道一律安全退回，环道遇岩浆立即爬出告警
            FluidSealResult sealRes = sealAllAdjacentFluids(level, maid, station, order, pos);
            if (sealRes == FluidSealResult.SEALED) {
                cooldownTicks = 2;
                return StepResult.CONTINUE;
            }
            if (sealRes == FluidSealResult.FAILED) {
                if (insideBranch) {
                    return StepResult.FAILED;
                }
                if (hasAdjacentLava(level, pos)) {
                    pendingShortageItem = fillerShortageComponent();
                    return beginClimbOutAndFail(maid, Component.translatable("message.biocomputer_maid_bridge.job.mining.lava_no_filler"));
                }
            }

            HiddenJobSupport.ToolPrepResult prep = HiddenJobSupport.prepareToolForBlock(level, station, maid, order, st);
            if (!prep.ready()) {
                breakTracker.clear(level, maid);
                if (prep.insufficientTier()) {
                    if (insideBranch) {
                        notifyLowTierBlockSkipped(level, station, order, pos, st, prep.missingKind());
                        if (isOreBlock(st)) {
                            skippedOrePositions.add(pos.immutable());
                            removeOreFromIndex(pos);
                        }
                        return StepResult.FAILED;
                    }
                    if (!isMandatorySpiralPassageBlock(pos)) {
                        notifyLowTierBlockSkipped(level, station, order, pos, st, prep.missingKind());
                        if (isOreBlock(st)) {
                            skippedOrePositions.add(pos.immutable());
                            removeOreFromIndex(pos);
                        }
                        carveQueue.pollFirst();
                        return StepResult.CONTINUE;
                    }
                }
                pendingShortageItem = HiddenJobSupport.ToolKind.displayComponentOrDefault(
                    prep.missingKind(), HiddenJobSupport.ToolKind.PICKAXE
                );
                pendingFailureMessage = buildToolProblemMessage(prep, st);
                if (insideBranch) {
                    return StepResult.FAILED;
                }
                return beginClimbOutAndFail(maid, pendingFailureMessage);
            }

            if (!moveToWorkSpot(level, maid, nav, pos, 4.6)) {
                breakTracker.clear(level, maid);
                return StepResult.CONTINUE;
            }

            int breakTicks = HiddenJobSupport.computeBreakIntervalTicks(level, pos, st, maid.getMainHandItem());
            if (!breakTracker.tickBreak(level, maid, pos, st, breakTicks)) {
                return StepResult.CONTINUE;
            }

            boolean wasOre = isOreBlock(st);
            HiddenJobSupport.breakBlockAndCollect(level, maid, pos, true);
            if (wasOre) {
                oresMined++;
                removeOreFromIndex(pos);
            }
            // 根治“挖掉 → 原地补垫脚石”自锁：凡已进入 carveQueue 正在开挖的通路格绝不原地补回，
            // 仅移除历史保护标记（楼梯地板已由支道选路阶段前置避让，原地补路基只保留给 tickVeinMine 连锁采矿）
            protectedStairFloors.remove(pos);
            protectedBranchFloors.remove(pos);
            blocksMined++;
            carveQueue.pollFirst();
            cooldownTicks = HiddenJobSupport.POST_BREAK_COOLDOWN_TICKS;

            if (WirelessIORouter.isMaidBackpackFull(maid)) {
                if (station.hasWarpDispatchUpgrade()) {
                    // 有跃迁升级：原地不爬梯，直接记点瞬移回休息站卸货，卸完再瞬移回原位无缝续挖
                    return StepResult.NEED_TEMP_DEPOSIT;
                }
                if (insideBranch) {
                    return StepResult.NEED_TEMP_DEPOSIT;
                }
                return beginTempDepositWithClimbOut(maid, this.phase);
            }
            return StepResult.CONTINUE;
        }
        breakTracker.clear(level, maid);
        return StepResult.DONE;
    }

    /**
     * 返程路基综合守护：
     * 1. 若路基为空/可替换/流体/无碰撞 -> 用垫脚石补全；
     * 2. 若路基为沙子、砂砾等重力方块（{@link FallingBlock}）且有可消耗垫脚石 -> 确保女仆离开该格后，
     *    不伤主手工具耐久地移除重力方块并原地补放圆石/深板岩圆石。
     */
    private FloorCheck ensureSolidFloor(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav,
        BlockPos floorPos
    ) {
        if (!level.isLoaded(floorPos)) return FloorCheck.READY;
        BlockState st = level.getBlockState(floorPos);

        boolean isHollowOrFluid = st.isAir() || st.canBeReplaced() || !st.getFluidState().isEmpty()
            || st.getCollisionShape(level, floorPos).isEmpty();
        if (isHollowOrFluid) {
            return placeFillerBlock(level, maid, station, order, floorPos) ? FloorCheck.ACTED : FloorCheck.NO_FILLER;
        }

        if (st.getBlock() instanceof FallingBlock && hasConsumableFillerAvailable(level, station, maid, order.ioTag())) {
            if (isStandingDirectlyOn(maid, floorPos)) {
                // 若无法安全挪离该格，不要无限返回 ACTED 造成死循环，直接放过（本格仍可踩）
                return stepAsideFromBlock(level, maid, nav, floorPos) ? FloorCheck.ACTED : FloorCheck.READY;
            }
            if (!moveToWorkSpot(level, maid, nav, floorPos, 4.5)) {
                return FloorCheck.ACTED;
            }
            if (!breakFallingBlockWithoutToolDamage(level, maid, floorPos)) {
                return FloorCheck.READY;
            }
            placeFillerBlock(level, maid, station, order, floorPos);
            return FloorCheck.ACTED;
        }
        return FloorCheck.READY;
    }

    /** 移除沙子/砂砾等重力路基块并收集掉落物，不消耗主手镐子耐久（走统一安全破块权限校验）。 */
    private static boolean breakFallingBlockWithoutToolDamage(ServerLevel level, EntityMaid maid, BlockPos pos) {
        if (!level.isLoaded(pos)) return false;
        BlockState st = level.getBlockState(pos);
        if (!HiddenJobSupport.canBreakBlockWithActor(level, maid, pos, st)) return false;
        List<ItemStack> drops = Block.getDrops(st, level, pos, level.getBlockEntity(pos), maid, ItemStack.EMPTY);
        level.levelEvent(2001, pos, Block.getId(st));
        if (!level.removeBlock(pos, false)) return false;
        maid.swing(InteractionHand.MAIN_HAND);
        IItemHandler bp = maid.getAvailableBackpackInv();
        for (ItemStack drop : drops) {
            if (drop.isEmpty()) continue;
            ItemStack rem = ItemHandlerHelper.insertItemStacked(bp, drop.copy(), false);
            if (!rem.isEmpty()) {
                level.addFreshEntity(new ItemEntity(level, maid.getX(), maid.getY() + 0.35, maid.getZ(), rem));
            }
        }
        return true;
    }

    private boolean isProtectedFloor(BlockPos pos) {
        return protectedStairFloors.contains(pos) || protectedBranchFloors.contains(pos);
    }

    private boolean isStandingDirectlyOn(EntityMaid maid, BlockPos pos) {
        BlockPos below = maid.blockPosition().below();
        if (below.equals(pos)) return true;
        double mx = maid.getX();
        double my = maid.getY();
        double mz = maid.getZ();
        boolean yOnTop = Math.abs(my - (pos.getY() + 1.0)) <= 0.65;
        boolean xzOverlap = mx >= pos.getX() - 0.25 && mx <= pos.getX() + 1.25
            && mz >= pos.getZ() - 0.25 && mz <= pos.getZ() + 1.25;
        return yOnTop && xzOverlap;
    }

    /**
     * 当待挖方块在女仆正脚下时，寻找距女仆最近的安全相邻立足点并确保女仆真正离开 {@code forbiddenFloor}。
     * 修复 P0-1：绝不因 1.0 格到达阈值提前返回而停在原位无限死循环。
     *
     * @return true 表示女仆已成功离开该方块正上方；false 表示周围无任何安全落脚点可退
     */
    private boolean stepAsideFromBlock(ServerLevel level, EntityMaid maid, LumberjackJob.Navigator nav, BlockPos forbiddenFloor) {
        BlockPos safeSpot = findNearestSafeAsideSpot(level, maid, forbiddenFloor);
        if (safeSpot == null) return false;

        // 优先走近（使用紧凑 0.45 格到达半径，绝不 1.0 格提前算到达）
        moveToTunnelSpot(level, maid, nav, safeSpot, 0.45);
        // 若仍在 forbiddenFloor 正上方且安全格近在咫尺（≤ 4.5 格），直接平滑迈步到安全格中心，彻底杜绝原地死锁
        if (isStandingDirectlyOn(maid, forbiddenFloor)
            && maid.distanceToSqr(safeSpot.getX() + 0.5, safeSpot.getY() + 0.5, safeSpot.getZ() + 0.5) <= 4.5 * 4.5) {
            maid.getNavigation().stop();
            maid.setDeltaMovement(Vec3.ZERO);
            maid.teleportTo(safeSpot.getX() + 0.5, safeSpot.getY() + 0.05, safeSpot.getZ() + 0.5);
            nav.walkTo(safeSpot, 1.5);
        }
        return !isStandingDirectlyOn(maid, forbiddenFloor);
    }

    @Nullable
    private BlockPos findNearestSafeAsideSpot(ServerLevel level, EntityMaid maid, BlockPos forbiddenFloor) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        Vec3 mp = maid.position();

        // 1. 优先从已有路径（支道 + 螺旋尾）挑最近的安全格
        for (int i = branchTrail.size() - 1; i >= 0; i--) {
            BlockPos cand = branchTrail.get(i);
            if (cand.below().equals(forbiddenFloor) || !isSafeStandPos(level, cand)) continue;
            double d = mp.distanceToSqr(cand.getX() + 0.5, cand.getY() + 0.5, cand.getZ() + 0.5);
            if (d < bestDist && d <= 20.25) {
                bestDist = d;
                best = cand;
            }
        }
        for (int i = spiralTrail.size() - 1; i >= Math.max(0, spiralTrail.size() - 12); i--) {
            BlockPos cand = spiralTrail.get(i);
            if (cand.below().equals(forbiddenFloor) || !isSafeStandPos(level, cand)) continue;
            double d = mp.distanceToSqr(cand.getX() + 0.5, cand.getY() + 0.5, cand.getZ() + 0.5);
            if (d < bestDist && d <= 20.25) {
                bestDist = d;
                best = cand;
            }
        }
        // 2. 检查当前脚部四邻（含 ±1 高度）
        BlockPos feet = maid.blockPosition();
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            for (int dy : new int[] { 0, 1, -1 }) {
                BlockPos cand = feet.relative(dir).above(dy);
                if (cand.below().equals(forbiddenFloor) || !isSafeStandPos(level, cand)) continue;
                double d = mp.distanceToSqr(cand.getX() + 0.5, cand.getY() + 0.5, cand.getZ() + 0.5);
                if (d < bestDist) {
                    bestDist = d;
                    best = cand;
                }
            }
        }
        return best;
    }

    private static boolean isSafeStandPos(ServerLevel level, BlockPos feet) {
        if (!level.isLoaded(feet) || !level.isLoaded(feet.below()) || !level.isLoaded(feet.above())) return false;
        BlockState below = level.getBlockState(feet.below());
        if (below.getCollisionShape(level, feet.below()).isEmpty() || !below.getFluidState().isEmpty()) return false;
        if (!level.getBlockState(feet).getCollisionShape(level, feet).isEmpty() || !level.getBlockState(feet).getFluidState().isEmpty()) {
            return false;
        }
        return level.getBlockState(feet.above()).getCollisionShape(level, feet.above()).isEmpty()
            && level.getBlockState(feet.above()).getFluidState().isEmpty();
    }

    // ==================== 爬出返回地面 / 卸货续挖 ====================

    private StepResult beginTempDepositWithClimbOut(EntityMaid maid, Phase resumePhase) {
        this.phaseAfterDescend = resumePhase;
        this.descendWarpAttempted = false;
        this.steppingOntoExitSurface = false;
        if (!spiralTrail.isEmpty()) {
            this.climbCursor = findNearestTrailIndex(maid.blockPosition());
            this.phase = Phase.CLIMB_OUT_FOR_DEPOSIT;
            return StepResult.CONTINUE;
        }
        return StepResult.NEED_TEMP_DEPOSIT;
    }

    private StepResult beginClimbOutAndFail(EntityMaid maid, Component message) {
        this.pendingFailureMessage = message;
        this.steppingOntoExitSurface = false;
        if (spiralTrail.size() >= 3 && (startY - maid.getBlockY()) >= 2) {
            this.climbCursor = findNearestTrailIndex(maid.blockPosition());
            this.phase = Phase.CLIMB_OUT_AND_FAIL;
            return StepResult.CONTINUE;
        }
        this.climbCursor = 0;
        this.phase = Phase.CLIMB_OUT_AND_FAIL;
        return StepResult.CONTINUE;
    }

    private StepResult tickClimbOut(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav,
        ClimbMode mode
    ) {
        // 异常中止直接结束并传送回休息站坐垫，不再耗费时间从地下逐级爬回地表
        if (mode == ClimbMode.AND_FAIL || spiralTrail.isEmpty()) {
            return finishClimbOut(level, maid, station, order, mode);
        }

        // 最后一步：到达井口 spiralTrail[0] 后，必须真正跨上入口外的天然地表 exitSurfacePos 再切卸货，
        // 彻底杜绝停在 2 格深井口里就开始往休息站寻路触发 UNREACHABLE！
        if (steppingOntoExitSurface) {
            BlockPos surfaceTarget = exitSurfacePos != null ? exitSurfacePos : resolveEntryStandPos(level, spiralTrail.getFirst());
            if (surfaceTarget == null || !isSafeStandPos(level, surfaceTarget)) {
                steppingOntoExitSurface = false;
                return finishClimbOut(level, maid, station, order, mode);
            }
            if (!moveToTunnelSpot(level, maid, nav, surfaceTarget, 1.8)) {
                // 若旧存档入口已被挖成 ≥2 格高竖井，女仆抵达井口后平滑跨上天然地表，不让原版寻路钻进旧矿道迷路
                if (surfaceTarget.getY() - maid.getBlockY() >= 2
                    && surfaceTarget.distSqr(maid.blockPosition()) <= 16.0) {
                    maid.getNavigation().stop();
                    maid.setDeltaMovement(Vec3.ZERO);
                    maid.teleportTo(surfaceTarget.getX() + 0.5, surfaceTarget.getY() + 0.05, surfaceTarget.getZ() + 0.5);
                    nav.walkTo(surfaceTarget, 1.5);
                } else {
                    return StepResult.CONTINUE;
                }
            }
            steppingOntoExitSurface = false;
            return finishClimbOut(level, maid, station, order, mode);
        }

        int clamped = Math.max(0, Math.min(climbCursor, spiralTrail.size() - 1));
        BlockPos waypoint = spiralTrail.get(clamped);
        FloorCheck fc = ensureSolidFloor(level, maid, station, order, nav, waypoint.below());
        if (fc == FloorCheck.ACTED) {
            cooldownTicks = 2;
            return StepResult.CONTINUE;
        }
        if (fc == FloorCheck.NO_FILLER && mode != ClimbMode.AND_FAIL) {
            return finishClimbOut(level, maid, station, order, ClimbMode.AND_FAIL);
        }
        if (!moveToTunnelSpot(level, maid, nav, waypoint, 2.6)) {
            return StepResult.CONTINUE;
        }
        if (clamped <= 0) {
            BlockPos surfaceTarget = exitSurfacePos != null ? exitSurfacePos : resolveEntryStandPos(level, spiralTrail.getFirst());
            if (surfaceTarget != null && maid.getBlockY() < surfaceTarget.getY()) {
                steppingOntoExitSurface = true;
                return StepResult.CONTINUE;
            }
            return finishClimbOut(level, maid, station, order, mode);
        }
        climbCursor = Math.max(0, clamped - 3);
        return StepResult.CONTINUE;
    }

    private StepResult finishClimbOut(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        ClimbMode mode
    ) {
        return switch (mode) {
            case FOR_DEPOSIT -> {
                climbCursor = 0;
                descendWarpAttempted = false;
                phase = Phase.DESCEND_BACK_TO_WORK;
                yield StepResult.NEED_TEMP_DEPOSIT;
            }
            case CHUNK_DONE -> finishCurrentChunkAndAdvance(level, maid, order);
            case AND_FAIL -> {
                PENDING_ORE_SCANS.remove(maid.getUUID());
                Component msg = pendingFailureMessage != null
                    ? pendingFailureMessage
                    : Component.translatable("message.biocomputer_maid_bridge.job.mining.paused_default");
                Component shortage = pendingShortageItem;
                pendingFailureMessage = null;
                pendingShortageItem = null;
                if (shortage != null) {
                    HiddenJobSupport.triggerShortageAbort(level, station, maid, order, shortage, msg);
                } else {
                    HiddenJobSupport.notifyPhone(level, station, order, msg, true);
                }
                yield StepResult.FAILED;
            }
        };
    }

    private StepResult tickDescendBack(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        if (spiralTrail.isEmpty()) {
            phase = phaseAfterDescend;
            return StepResult.CONTINUE;
        }
        // 中途卸货完成后，若女仆在较远休息站且装有跃迁升级，先跃迁回矿口入口再沿楼梯下潜续挖，避免长途步行超时丢进度
        if (!descendWarpAttempted && climbCursor == 0 && station.hasWarpDispatchUpgrade()) {
            descendWarpAttempted = true;
            BlockPos mouth = spiralTrail.getFirst();
            BlockPos safeMouth = isSafeStandPos(level, mouth) ? mouth : resolveEntryStandPos(level, mouth);
            if (safeMouth != null
                && (StationWarpHelper.shouldWarpToTarget(level, maid, level, safeMouth)
                    || maid.distanceToSqr(safeMouth.getX() + 0.5, safeMouth.getY() + 0.5, safeMouth.getZ() + 0.5) > 24.0 * 24.0)) {
                StationWarpHelper.warpMaid(maid, level, safeMouth);
                return StepResult.CONTINUE;
            }
        }

        int clamped = Math.max(0, Math.min(climbCursor, spiralTrail.size() - 1));
        BlockPos waypoint = spiralTrail.get(clamped);
        FloorCheck fc = ensureSolidFloor(level, maid, station, order, nav, waypoint.below());
        if (fc == FloorCheck.ACTED) {
            cooldownTicks = 2;
            return StepResult.CONTINUE;
        }
        if (fc == FloorCheck.NO_FILLER) {
            pendingShortageItem = fillerShortageComponent();
            return beginClimbOutAndFail(maid, Component.translatable("message.biocomputer_maid_bridge.job.mining.descend_floor_no_filler"));
        }
        if (!moveToTunnelSpot(level, maid, nav, waypoint, 2.6)) {
            return StepResult.CONTINUE;
        }
        if (clamped >= spiralTrail.size() - 1) {
            phase = phaseAfterDescend;
            return StepResult.CONTINUE;
        }
        climbCursor = Math.min(spiralTrail.size() - 1, clamped + 3);
        return StepResult.CONTINUE;
    }

    private StepResult finishCurrentChunkAndAdvance(ServerLevel level, EntityMaid maid, StationTaskOrder order) {
        chunksFinished++;
        currentChunkIdx++;
        if (currentChunkIdx >= chunkQueue.size()) {
            return StepResult.CONTINUE;
        }
        beginCurrentChunk(level, maid, order);
        return StepResult.CONTINUE;
    }

    private int findNearestTrailIndex(BlockPos pos) {
        int bestIdx = spiralTrail.size() - 1;
        double bestDist = Double.MAX_VALUE;
        for (int i = 0; i < spiralTrail.size(); i++) {
            double d = spiralTrail.get(i).distSqr(pos);
            if (d < bestDist) {
                bestDist = d;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    // ==================== 流体封堵 / 垫脚石 / 火把 ====================

    private boolean hasAdjacentLava(ServerLevel level, BlockPos pos) {
        for (Direction dir : Direction.values()) {
            BlockPos nb = pos.relative(dir);
            if (!level.isLoaded(nb)) continue;
            if (level.getBlockState(nb).getFluidState().is(FluidTags.LAVA)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 全六面流体封堵：一次性把 {@code pos} 周围所有相邻水/岩浆全部封成实体，避免只封一面就放其余面岩浆灌入。
     */
    private FluidSealResult sealAllAdjacentFluids(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        BlockPos pos
    ) {
        boolean sealedAny = false;
        for (Direction dir : Direction.values()) {
            BlockPos nb = pos.relative(dir);
            if (!level.isLoaded(nb)) continue;
            BlockState nbState = level.getBlockState(nb);
            if (!nbState.getFluidState().isEmpty()) {
                if (placeFillerBlock(level, maid, station, order, nb)) {
                    fluidsSealed++;
                    sealedAny = true;
                } else {
                    return FluidSealResult.FAILED;
                }
            }
        }
        return sealedAny ? FluidSealResult.SEALED : FluidSealResult.NONE;
    }

    private boolean placeFillerBlock(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        BlockPos target
    ) {
        if (!level.isLoaded(target)) return false;
        BlockState cur = level.getBlockState(target);
        if (!cur.canBeReplaced() && cur.getFluidState().isEmpty()) return false;

        Item filler = consumeOneFillerFromMaid(maid);
        if (filler == null) {
            UUID opId = HiddenJobSupport.resolveOperatorId(maid, order);
            ItemStack pulled = HiddenJobSupport.pullFromStationWithdrawIO(
                level, station, order.ioTag(), ChunkMiningJob::isFillerItem, 32, opId
            );
            if (pulled.isEmpty()) {
                CraftingBridgeService.CraftResult crafted = CraftingBridgeService.tryAutoSupplyMissing(
                    level, station, maid, new ItemStack(Items.COBBLESTONE), 32, order.ioTag(), opId
                );
                if (crafted.producedNow()) {
                    filler = consumeOneFillerFromMaid(maid);
                    if (filler == null) {
                        pulled = HiddenJobSupport.pullFromStationWithdrawIO(
                            level, station, order.ioTag(), ChunkMiningJob::isFillerItem, 32, opId
                        );
                    }
                }
            }
            if (filler == null && !pulled.isEmpty() && pulled.getItem() instanceof BlockItem) {
                filler = pulled.getItem();
                pulled.shrink(1);
                if (!pulled.isEmpty()) {
                    ItemStack rem = ItemHandlerHelper.insertItemStacked(maid.getAvailableBackpackInv(), pulled, false);
                    if (!rem.isEmpty()) {
                        HiddenJobSupport.putBackToStationWithdrawIO(level, station, order.ioTag(), rem, opId);
                    }
                }
            }
        }
        if (!(filler instanceof BlockItem bi)) {
            return false;
        }
        if (!HiddenJobSupport.placeBlockWithEffects(level, maid, target, bi.getBlock().defaultBlockState())) {
            // 放置失败时把刚扣除的 1 块垫脚石三层兜底安全退还，绝不吞料
            HiddenJobSupport.refundItemSafely(level, station, maid, order.ioTag(), new ItemStack(bi, 1));
            return false;
        }
        return true;
    }

    /** 统计女仆背包与副手中可实际消耗的垫脚石数量（与 consumeOneFillerFromMaid 严格一致，不含主手防误判）。 */
    private static int countConsumableFillersInMaid(EntityMaid maid, boolean primaryOnly) {
        int total = 0;
        IItemHandler bp = maid.getAvailableBackpackInv();
        for (int i = 0; i < bp.getSlots(); i++) {
            ItemStack st = bp.getStackInSlot(i);
            boolean match = primaryOnly ? isPrimarySteppingStone(st) : isFillerItem(st);
            if (match) total += st.getCount();
        }
        ItemStack off = maid.getOffhandItem();
        if (primaryOnly ? isPrimarySteppingStone(off) : isFillerItem(off)) {
            total += off.getCount();
        }
        return total;
    }

    private static boolean hasConsumableFillerAvailable(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag
    ) {
        if (countConsumableFillersInMaid(maid, false) > 0) return true;
        return HiddenJobSupport.countInStationWithdrawIO(
            level, station, ioTag, ChunkMiningJob::isFillerItem, HiddenJobSupport.resolveOperatorId(maid, null)
        ) > 0;
    }

    private static boolean isPrimarySteppingStone(ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof BlockItem bi)) return false;
        Block b = bi.getBlock();
        return b == Blocks.COBBLESTONE || b == Blocks.COBBLED_DEEPSLATE;
    }

    private static boolean isFillerItem(ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof BlockItem bi)) return false;
        Block b = bi.getBlock();
        return b == Blocks.COBBLESTONE
            || b == Blocks.COBBLED_DEEPSLATE
            || b == Blocks.STONE
            || b == Blocks.DEEPSLATE
            || b == Blocks.NETHERRACK
            || b == Blocks.ANDESITE
            || b == Blocks.DIORITE
            || b == Blocks.GRANITE
            || b == Blocks.TUFF
            || b == Blocks.DIRT;
    }

    @Nullable
    private static Item consumeOneFillerFromMaid(EntityMaid maid) {
        IItemHandler bp = maid.getAvailableBackpackInv();
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < bp.getSlots(); i++) {
                ItemStack st = bp.getStackInSlot(i);
                boolean match = pass == 0 ? isPrimarySteppingStone(st) : isFillerItem(st);
                if (match) {
                    Item item = st.getItem();
                    if (!bp.extractItem(i, 1, false).isEmpty()) return item;
                }
            }
        }
        ItemStack off = maid.getOffhandItem();
        if (isFillerItem(off)) {
            Item item = off.getItem();
            off.shrink(1);
            return item;
        }
        return null;
    }

    /**
     * 按图 2 精确放置楼梯火把：
     * 先确保有火把可用（避免无火把时白耗外墙垫脚石），再在 3 格净空的中间格（{@code feet.above()}）
     * 优先贴区块外侧护墙插壁挂火把，缺外墙时补一块垫脚石再贴壁挂火把。
     */
    private TorchPlaceResult tryPlaceStairTorch(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        BlockPos feet,
        int step
    ) {
        BlockPos headPos = feet.above();
        if (level.isLoaded(headPos)) {
            BlockState existing = level.getBlockState(headPos);
            if (existing.is(Blocks.TORCH) || existing.is(Blocks.WALL_TORCH)) {
                return TorchPlaceResult.SKIPPED;
            }
        }

        if (!ensureTorchReadyInMaid(level, station, maid, order)) {
            return TorchPlaceResult.OUT_OF_TORCHES;
        }

        Direction outerWallDir = outerWallDirectionForStep(step);
        Direction[] wallOrder = {
            outerWallDir,
            outerWallDir.getOpposite(),
            outerWallDir.getClockWise(),
            outerWallDir.getCounterClockWise()
        };

        BlockPos placePos = null;
        BlockState torchState = null;

        if (level.isLoaded(headPos) && level.getBlockState(headPos).canBeReplaced()
            && level.getBlockState(headPos).getFluidState().isEmpty()) {
            BlockPos outerWallPos = headPos.relative(outerWallDir);
            if (level.isLoaded(outerWallPos)
                && !level.getBlockState(outerWallPos).isFaceSturdy(level, outerWallPos, outerWallDir.getOpposite())) {
                placeFillerBlock(level, maid, station, order, outerWallPos);
            }

            for (Direction dir : wallOrder) {
                BlockPos wall = headPos.relative(dir);
                if (level.isLoaded(wall) && level.getBlockState(wall).isFaceSturdy(level, wall, dir.getOpposite())) {
                    BlockState cand = Blocks.WALL_TORCH.defaultBlockState().setValue(WallTorchBlock.FACING, dir.getOpposite());
                    if (cand.canSurvive(level, headPos)) {
                        torchState = cand;
                        placePos = headPos;
                        break;
                    }
                }
            }
        }

        if (torchState == null && level.isLoaded(feet)
            && level.getBlockState(feet).canBeReplaced()
            && level.getBlockState(feet).getFluidState().isEmpty()
            && Blocks.TORCH.defaultBlockState().canSurvive(level, feet)) {
            torchState = Blocks.TORCH.defaultBlockState();
            placePos = feet;
        }
        if (torchState == null || placePos == null) {
            return TorchPlaceResult.SKIPPED;
        }

        if (!HiddenJobSupport.consumeOneFromMaid(maid, s -> s.is(Items.TORCH))) {
            return TorchPlaceResult.OUT_OF_TORCHES;
        }
        if (!HiddenJobSupport.placeBlockWithEffects(level, maid, placePos, torchState)) {
            HiddenJobSupport.refundItemSafely(level, station, maid, order.ioTag(), new ItemStack(Items.TORCH, 1));
            return TorchPlaceResult.SKIPPED;
        }
        torchesPlaced++;
        return TorchPlaceResult.PLACED;
    }

    private TorchPlaceResult tryPlaceBranchTorch(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        BlockPos feet
    ) {
        if (!ensureTorchReadyInMaid(level, station, maid, order)) {
            return TorchPlaceResult.OUT_OF_TORCHES;
        }
        BlockPos headPos = feet.above();
        BlockPos placePos = null;
        BlockState torchState = null;

        if (level.isLoaded(headPos) && level.getBlockState(headPos).canBeReplaced()
            && level.getBlockState(headPos).getFluidState().isEmpty()) {
            for (Direction dir : Direction.Plane.HORIZONTAL) {
                BlockPos wall = headPos.relative(dir);
                if (level.isLoaded(wall) && level.getBlockState(wall).isFaceSturdy(level, wall, dir.getOpposite())) {
                    BlockState cand = Blocks.WALL_TORCH.defaultBlockState().setValue(WallTorchBlock.FACING, dir.getOpposite());
                    if (cand.canSurvive(level, headPos)) {
                        torchState = cand;
                        placePos = headPos;
                        break;
                    }
                }
            }
        }
        if (torchState == null && level.isLoaded(feet)
            && level.getBlockState(feet).canBeReplaced()
            && level.getBlockState(feet).getFluidState().isEmpty()
            && Blocks.TORCH.defaultBlockState().canSurvive(level, feet)) {
            torchState = Blocks.TORCH.defaultBlockState();
            placePos = feet;
        }
        if (torchState == null || placePos == null) return TorchPlaceResult.SKIPPED;

        if (!HiddenJobSupport.consumeOneFromMaid(maid, s -> s.is(Items.TORCH))) {
            return TorchPlaceResult.OUT_OF_TORCHES;
        }
        if (!HiddenJobSupport.placeBlockWithEffects(level, maid, placePos, torchState)) {
            HiddenJobSupport.refundItemSafely(level, station, maid, order.ioTag(), new ItemStack(Items.TORCH, 1));
            return TorchPlaceResult.SKIPPED;
        }
        torchesPlaced++;
        return TorchPlaceResult.PLACED;
    }

    /** #14 区块挖矿缺火把非致命提醒：首次缺火把时温和推送并冒泡，继续正常挖矿。 */
    private void handleOutOfTorches(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order
    ) {
        if (!noTorchNotified) {
            noTorchNotified = true;
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.mining.no_torch"),
                false
            );
            maid.getChatBubbleManager().addChatBubble(
                com.github.tartaricacid.touhoulittlemaid.entity.chatbubble.implement.TextChatBubbleData.type2(
                    net.minecraft.network.chat.Component.translatable("bubble.biocomputer_maid_bridge.mining_no_torch")
                )
            );
        }
    }

    /** 确保女仆身上至少有 1 根火把（背包 → 通用仓/工作区公用箱拉取且余量退回不乱丢 → 工作区自动合成）。 */
    private static boolean ensureTorchReadyInMaid(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        StationTaskOrder order
    ) {
        if (HiddenJobSupport.countInMaid(maid, s -> s.is(Items.TORCH)) > 0) return true;
        UUID opId = HiddenJobSupport.resolveOperatorId(maid, order);
        ItemStack pulled = HiddenJobSupport.pullFromStationWithdrawIO(level, station, order.ioTag(), s -> s.is(Items.TORCH), 16, opId);
        if (!pulled.isEmpty()) {
            HiddenJobSupport.refundItemSafely(level, station, maid, order.ioTag(), pulled);
            if (HiddenJobSupport.countInMaid(maid, s -> s.is(Items.TORCH)) > 0) return true;
        }
        CraftingBridgeService.CraftResult crafted = CraftingBridgeService.tryAutoSupplyMissing(
            level, station, maid, new ItemStack(Items.TORCH), 16, order.ioTag(), opId
        );
        return crafted.producedNow() && HiddenJobSupport.countInMaid(maid, s -> s.is(Items.TORCH)) > 0;
    }

    // ==================== 寻路接近：实心工作块先转空气立足点，内外判定一致 ====================

    /**
     * 面向实心工作方块（待挖岩石、矿石、待替换重力路基）的接近辅助：
     * - 若已在 {@code workReach} 内，直接清零卡顿计数并返回 true；
     * - 否则解析一个距离工作块 ≤ {@code workReach - 1.2} 的安全空气立足格，并导航逼近至 1.0 格内，
     *   确保内层到达时外层工作距离必然满足，彻底消除“内 true 外 false 原地死循环”（P0-3）。
     */
    private boolean moveToWorkSpot(
        ServerLevel level,
        EntityMaid maid,
        LumberjackJob.Navigator nav,
        BlockPos workPos,
        double workReach
    ) {
        double distSqr = maid.distanceToSqr(workPos.getX() + 0.5, workPos.getY() + 0.5, workPos.getZ() + 0.5);
        if (distSqr <= workReach * workReach) {
            nav.walkTo(maid.blockPosition(), 1.5);
            tunnelNudgeTicks = 0;
            lastTunnelPos = null;
            return true;
        }
        BlockPos standPos = resolveApproachStandPos(level, maid, workPos, workReach);
        if (standPos == null) {
            standPos = workPos.above();
        }
        if (moveToTunnelSpot(level, maid, nav, standPos, 1.0)) {
            if (maid.distanceToSqr(workPos.getX() + 0.5, workPos.getY() + 0.5, workPos.getZ() + 0.5) <= (workReach + 0.35) * (workReach + 0.35)) {
                return true;
            }
            // 万一仍差一点点距离，继续以更紧半径逼近候选格正中，不停止也不提前清零超时
            nav.walkTo(standPos, 0.45);
            return false;
        }
        return false;
    }

    @Nullable
    private BlockPos resolveApproachStandPos(ServerLevel level, EntityMaid maid, BlockPos workPos, double workReach) {
        // 收紧候选格到 workPos 的上限为 (workReach - 1.2)，保证站进 1.0 格内时必在 workReach 内
        double tightReach = Math.max(1.6, workReach - 1.2);
        double maxSqr = tightReach * tightReach;
        BlockPos best = null;
        double bestMaidDist = Double.MAX_VALUE;

        for (int i = branchTrail.size() - 1; i >= 0; i--) {
            BlockPos cand = branchTrail.get(i);
            if (cand.distSqr(workPos) <= maxSqr && isSafeStandPos(level, cand)) {
                double md = cand.distSqr(maid.blockPosition());
                if (md < bestMaidDist) {
                    bestMaidDist = md;
                    best = cand;
                }
            }
        }
        if (best != null) return best;

        for (int i = spiralTrail.size() - 1; i >= Math.max(0, spiralTrail.size() - 16); i--) {
            BlockPos cand = spiralTrail.get(i);
            if (cand.distSqr(workPos) <= maxSqr && isSafeStandPos(level, cand)) {
                double md = cand.distSqr(maid.blockPosition());
                if (md < bestMaidDist) {
                    bestMaidDist = md;
                    best = cand;
                }
            }
        }
        if (best != null) return best;

        if (currentSpiralFeet != null && currentSpiralFeet.distSqr(workPos) <= maxSqr && isSafeStandPos(level, currentSpiralFeet)) {
            return currentSpiralFeet;
        }
        return findStandableNear(level, workPos);
    }

    private boolean moveToTunnelSpot(
        ServerLevel level,
        EntityMaid maid,
        LumberjackJob.Navigator nav,
        BlockPos target,
        double reach
    ) {
        if (maid.distanceToSqr(target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5) <= reach * reach) {
            nav.walkTo(target, reach);
            resetTunnelNudgeState();
            return true;
        }
        if (nav.walkTo(target, reach)) {
            resetTunnelNudgeState();
            return true;
        }

        // 按 10 tick 窗口检测净位移（既能抓原地卡步，也能抓 A↔B 小幅来回振荡），连续 3 个窗口（30 tick）无净进展即平滑迈步
        Vec3 cur = maid.position();
        if (lastTunnelPos == null) {
            lastTunnelPos = cur;
            tunnelNudgeWindowTicks = 0;
        } else {
            tunnelNudgeWindowTicks++;
            if (tunnelNudgeWindowTicks >= 10) {
                if (cur.distanceToSqr(lastTunnelPos) < 0.16) {
                    tunnelNudgeStallWindows++;
                    tunnelNudgeTicks = tunnelNudgeStallWindows * 10;
                } else {
                    tunnelNudgeStallWindows = 0;
                    tunnelNudgeTicks = 0;
                }
                lastTunnelPos = cur;
                tunnelNudgeWindowTicks = 0;
            }
        }

        if (tunnelNudgeStallWindows >= 3 && target.distSqr(maid.blockPosition()) <= 36.0) {
            BlockPos stand = findStandableNear(level, target);
            if (stand != null && stand.distSqr(target) < maid.blockPosition().distSqr(target) + 0.5) {
                LOGGER.info("[MaidBridge] ChunkMining tunnel nudge target=({}) stand=({}) from=({},{},{}) | {}",
                    target.toShortString(), stand.toShortString(),
                    maid.getBlockX(), maid.getBlockY(), maid.getBlockZ(), describeState());
                maid.getNavigation().stop();
                maid.setDeltaMovement(Vec3.ZERO);
                maid.teleportTo(stand.getX() + 0.5, stand.getY() + 0.05, stand.getZ() + 0.5);
                nav.walkTo(stand, Math.max(1.5, reach));
                resetTunnelNudgeState();
                return maid.distanceToSqr(target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5) <= reach * reach;
            }
        }
        return false;
    }

    private void resetTunnelNudgeState() {
        tunnelNudgeTicks = 0;
        tunnelNudgeWindowTicks = 0;
        tunnelNudgeStallWindows = 0;
        lastTunnelPos = null;
    }

    @Nullable
    private static BlockPos findStandableNear(ServerLevel level, BlockPos center) {
        BlockPos below = center.below();
        BlockPos above = center.above();
        BlockPos[] cands = {
            center,
            below,
            center.north(), center.south(), center.east(), center.west(),
            below.north(), below.south(), below.east(), below.west(),
            above,
            above.north(), above.south(), above.east(), above.west()
        };
        for (BlockPos p : cands) {
            if (isSafeStandPos(level, p)) {
                return p;
            }
        }
        return null;
    }

    /**
     * 为蓝色地表切入口 {@code entry} 解析一个严格通过 {@link #isSafeStandPos} 校验的空气落脚格；
     * 若入口周边全为水域、树冠或实心山体找不到安全干地，返回 {@code null} 交由上层明确告警，绝不把不安全格交给寻路或跃迁。
     */
    @Nullable
    private static BlockPos resolveEntryStandPos(ServerLevel level, BlockPos entry) {
        if (!level.hasChunk(entry.getX() >> 4, entry.getZ() >> 4)) {
            return null;
        }
        BlockPos directAbove = entry.above();
        if (isSafeStandPos(level, directAbove)) {
            return directAbove;
        }
        BlockPos near = findStandableNear(level, directAbove);
        if (near != null) {
            return near;
        }
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                for (int dy = -2; dy <= 4; dy++) {
                    BlockPos cand = directAbove.offset(dx, dy, dz);
                    if (!isSafeStandPos(level, cand)) continue;
                    double d = cand.distSqr(directAbove);
                    if (d < bestDist) {
                        bestDist = d;
                        best = cand;
                    }
                }
            }
        }
        return best;
    }

    // ==================== 俯视图环道几何与无定形矿脉归类 ====================

    /**
     * 区块内缩 1 格四边环道 + 蓝色地表切入口几何：
     * - {@code step == 0}：蓝色地表入口格 {@code (lx=1, lz=15)}（仅开挖入口时使用一次）；
     * - {@code step >= 1}：严格在红色回字环道 {@code lx, lz ∈ [1, 14]} 内顺时针盘旋（每圈 52 步）。
     */
    public static BlockPos spiralFeetPos(ChunkPos chunk, int step, int y) {
        if (step <= 0) {
            return new BlockPos((chunk.x << 4) + 1, y, (chunk.z << 4) + 15);
        }
        int p = Math.floorMod(step - 1, 52);
        int lx;
        int lz;
        if (p < 13) {
            lx = 1;
            lz = 14 - p;
        } else if (p < 26) {
            lx = 1 + (p - 13);
            lz = 1;
        } else if (p < 39) {
            lx = 14;
            lz = 1 + (p - 26);
        } else {
            lx = 14 - (p - 39);
            lz = 14;
        }
        return new BlockPos((chunk.x << 4) + lx, y, (chunk.z << 4) + lz);
    }

    private static Direction outerWallDirectionForStep(int step) {
        if (step <= 0) return Direction.WEST;
        int p = Math.floorMod(step - 1, 52);
        if (p < 13) return Direction.WEST;
        if (p < 26) return Direction.NORTH;
        if (p < 39) return Direction.EAST;
        return Direction.SOUTH;
    }

    /**
     * 读取或首次初始化当前维度的区块采矿起始高度锚点：
     * 已有锚点时无条件复用（不受后续选区 {@code requestedY} 变化影响）；无锚点时通过 {@link #clampStartY}
     * 解析并持久化到维度级 {@link ChunkMiningAnchorData}。
     */
    private static int resolveOrInitChunkStartY(ServerLevel level, ChunkPos chunk, int requestedY) {
        int maxAllowed = level.getMaxBuildHeight() - 4;
        int minAllowed = level.getMinBuildHeight() + 6;
        ChunkMiningAnchorData anchors = ChunkMiningAnchorData.get(level);
        Integer saved = anchors.getAnchorStartY(chunk);
        if (saved != null) {
            return Math.max(minAllowed, Math.min(maxAllowed, saved));
        }
        int resolved = clampStartY(level, chunk, requestedY);
        anchors.setAnchorStartY(chunk, resolved);
        return resolved;
    }

    /**
     * 为蓝色切入口 {@code (lx=1, lz=15)} 校准待开挖的地表第一层实心方块 Y：
     * - 先确保区块已加载；
     * - 保证其上方（{@code y+1} 脚、{@code y+2} 头）是可站立干地空气层，避免入口埋进实心山体、树冠或悬在半空；
     * - 当 {@code reqPos} 为空气时，先按入口四邻（必要时扩展周边一圈）在请求高度附近有限向下探测天然地表基准 Y，
     *   若中心列在基准处已为空气且基准下方实心，则判定为旧入口直接返回基准 Y，不再将旧井底下一格误判为新地表。
     */
    private static int clampStartY(ServerLevel level, ChunkPos chunk, int requestedY) {
        level.getChunk(chunk.x, chunk.z);
        int maxAllowed = level.getMaxBuildHeight() - 4;
        int minAllowed = level.getMinBuildHeight() + 6;
        int y = Math.max(minAllowed, Math.min(maxAllowed, requestedY));
        int ex = (chunk.x << 4) + 1;
        int ez = (chunk.z << 4) + 15;

        BlockPos reqPos = new BlockPos(ex, y, ez);
        if (level.isLoaded(reqPos) && isSurfaceSolidBase(level, reqPos)) {
            return y;
        }

        if (level.isLoaded(reqPos) && !isSolidGroundBlock(level, reqPos)) {
            Integer neighborBaselineY = detectNeighborSurfaceBaselineY(level, ex, ez, y, minAllowed);
            if (neighborBaselineY != null) {
                return neighborBaselineY;
            }
            for (int probeY = y - 1; probeY >= minAllowed; probeY--) {
                BlockPos p = new BlockPos(ex, probeY, ez);
                if (!level.isLoaded(p)) break;
                if (isSurfaceSolidBase(level, p)) {
                    return probeY;
                }
            }
        }

        for (int probeY = y + 1; probeY <= Math.min(maxAllowed, y + 32); probeY++) {
            BlockPos p = new BlockPos(ex, probeY, ez);
            if (!level.isLoaded(p)) break;
            if (isSurfaceSolidBase(level, p)) {
                return probeY;
            }
        }
        int surfaceY = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, ex, ez) - 1;
        int clamped = Math.max(minAllowed, Math.min(maxAllowed, surfaceY));
        BlockPos sp = new BlockPos(ex, clamped, ez);
        if (level.isLoaded(sp) && isSurfaceSolidBase(level, sp)) {
            return clamped;
        }
        return y;
    }

    /**
     * 探测入口四邻（若共识不足则扩展至周边一圈 8 邻）在请求高度附近有限向下的天然地表基准 Y；
     * 按出现频次降序（同频取较高 Y）校验中心列：若中心列在基准处为天然地表或已开挖旧入口（基准处空气、下方实心），
     * 直接返回该基准 Y，避免旧入口重复下沉。
     */
    @Nullable
    private static Integer detectNeighborSurfaceBaselineY(ServerLevel level, int ex, int ez, int startY, int minAllowed) {
        Map<Integer, Integer> counts = new HashMap<>();
        int maxCount = 0;
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            Integer ny = findNeighborSurfaceBaseY(level, ex + dir.getStepX(), ez + dir.getStepZ(), startY, minAllowed);
            if (ny != null) {
                int c = counts.merge(ny, 1, Integer::sum);
                if (c > maxCount) maxCount = c;
            }
        }
        if (maxCount < 2) {
            int[][] diags = { { 1, 1 }, { 1, -1 }, { -1, 1 }, { -1, -1 } };
            for (int[] d : diags) {
                Integer ny = findNeighborSurfaceBaseY(level, ex + d[0], ez + d[1], startY, minAllowed);
                if (ny != null) {
                    int c = counts.merge(ny, 1, Integer::sum);
                    if (c > maxCount) maxCount = c;
                }
            }
        }
        if (maxCount < 2) {
            return null;
        }

        List<Map.Entry<Integer, Integer>> ranked = new ArrayList<>(counts.entrySet());
        ranked.sort((a, b) -> {
            int cmp = Integer.compare(b.getValue(), a.getValue());
            return cmp != 0 ? cmp : Integer.compare(b.getKey(), a.getKey());
        });

        for (Map.Entry<Integer, Integer> entry : ranked) {
            if (entry.getValue() < 2) break;
            int candY = entry.getKey();
            if (candY < minAllowed) continue;
            BlockPos centerPos = new BlockPos(ex, candY, ez);
            if (level.isLoaded(centerPos) && isSurfaceSolidBase(level, centerPos)) {
                return candY;
            }
            if (isOldEntranceAt(level, ex, candY, ez)) {
                return candY;
            }
        }
        return null;
    }

    @Nullable
    private static Integer findNeighborSurfaceBaseY(ServerLevel level, int nx, int nz, int startY, int minAllowed) {
        int lowerBound = Math.max(minAllowed, startY - 64);
        for (int probeY = startY; probeY >= lowerBound; probeY--) {
            BlockPos p = new BlockPos(nx, probeY, nz);
            if (!level.isLoaded(p)) break;
            if (isSurfaceSolidBase(level, p)) {
                return probeY;
            }
        }
        int hmY = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, nx, nz) - 1;
        if (hmY >= minAllowed && hmY < lowerBound) {
            BlockPos p = new BlockPos(nx, hmY, nz);
            if (level.isLoaded(p) && isSurfaceSolidBase(level, p)) {
                return hmY;
            }
        }
        return null;
    }

    private static boolean isOldEntranceAt(ServerLevel level, int ex, int y, int ez) {
        BlockPos pos = new BlockPos(ex, y, ez);
        if (!level.isLoaded(pos)) return false;
        BlockState st = level.getBlockState(pos);
        if (isSolidGroundBlock(level, pos) || !st.getFluidState().isEmpty()) {
            return false;
        }
        BlockPos above1 = pos.above();
        if (level.isLoaded(above1)
            && (isSolidGroundBlock(level, above1) || !level.getBlockState(above1).getFluidState().isEmpty())) {
            return false;
        }
        BlockPos below1 = pos.below();
        if (!level.isLoaded(below1)) return false;
        if (isSolidGroundBlock(level, below1)) {
            return true;
        }
        BlockPos below2 = pos.below(2);
        return level.getBlockState(below1).getFluidState().isEmpty()
            && level.isLoaded(below2)
            && isSolidGroundBlock(level, below2);
    }

    private static boolean isSolidGroundBlock(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        return !st.isAir()
            && st.getFluidState().isEmpty()
            && !st.is(BlockTags.LEAVES)
            && !st.getCollisionShape(level, pos).isEmpty();
    }

    private static boolean isSurfaceSolidBase(ServerLevel level, BlockPos solidPos) {
        return isSolidGroundBlock(level, solidPos) && isSafeStandPos(level, solidPos.above());
    }

    private void removeOreFromIndex(BlockPos pos) {
        List<BlockPos> list = chunkOresByY.get(pos.getY());
        if (list != null) {
            list.remove(pos);
            if (list.isEmpty()) {
                chunkOresByY.remove(pos.getY());
            }
        }
    }

    public static boolean isOreBlock(BlockState state) {
        if (state.isAir()) return false;
        if (state.is(Tags.Blocks.ORES)) return true;
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (id == null) return false;
        String path = id.getPath().toLowerCase(Locale.ROOT);
        return path.endsWith("_ore") || path.contains("_ore_") || path.equals("ancient_debris");
    }

    public static String canonicalOreGroup(BlockState state) {
        String subTag = state.getTags()
            .map(TagKey::location)
            .filter(rl -> "c".equals(rl.getNamespace())
                && rl.getPath().startsWith("ores/")
                && !rl.getPath().startsWith("ores_in_ground/"))
            .map(rl -> rl.getPath().substring("ores/".length()))
            .findFirst()
            .orElse(null);
        if (subTag != null && !subTag.isBlank()) {
            return subTag.toLowerCase(Locale.ROOT);
        }
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (id == null) return "unknown";
        String path = id.getPath().toLowerCase(Locale.ROOT);
        String[] prefixes = { "deepslate_", "nether_", "end_", "stone_", "blackstone_", "granite_", "diorite_", "andesite_", "tuff_", "raw_" };
        for (String pref : prefixes) {
            if (path.startsWith(pref)) {
                path = path.substring(pref.length());
                break;
            }
        }
        if (path.endsWith("_ore")) {
            path = path.substring(0, path.length() - 4);
        }
        return path;
    }

    /**
     * FTB Ultimine「无定形」3D 26 邻域同种矿脉 BFS 收集（石头/深板岩/下界同种矿互通，单次上限 64 块，
     * 且严格限制在本次作业选定的区块集合内，防止挖穿到邻区块他人基地）。
     */
    private static void collectShapelessOreVein(
        ServerLevel level,
        BlockPos seed,
        boolean forcePrecious,
        Set<ChunkPos> allowedChunks,
        List<BlockPos> out
    ) {
        BlockState seedState = level.getBlockState(seed);
        String group = canonicalOreGroup(seedState);
        Set<BlockPos> visited = new HashSet<>();
        ArrayDeque<BlockPos> bfs = new ArrayDeque<>();
        visited.add(seed.immutable());
        bfs.addLast(seed.immutable());

        while (!bfs.isEmpty() && out.size() < MAX_VEIN_BLOCKS) {
            BlockPos cur = bfs.pollFirst();
            out.add(cur);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) continue;
                        BlockPos nb = cur.offset(dx, dy, dz);
                        if (!allowedChunks.isEmpty() && !allowedChunks.contains(new ChunkPos(nb))) continue;
                        if (visited.contains(nb) || !level.isLoaded(nb)) continue;
                        BlockState st = level.getBlockState(nb);
                        if (!isOreBlock(st)) continue;
                        if (!forcePrecious && PreciousBlockScanner.isPrecious(level, nb, st)) continue;
                        if (!group.equals(canonicalOreGroup(st))) continue;
                        visited.add(nb.immutable());
                        bfs.addLast(nb.immutable());
                    }
                }
            }
        }
    }

    /**
     * 判断方块是否位于当前旋转阶梯/环道无法绕行的物理必经断面（入口 2 格净空或环道 3 格净空）。
     * 仅必经断面遇低等级矿不可挖时才中止并报警，其余非必经方块可跳过。
     */
    private boolean isMandatorySpiralPassageBlock(BlockPos pos) {
        if (currentSpiralFeet == null) return true;
        int topClear = spiralStep == 0 ? 1 : 2;
        if (pos.getX() != currentSpiralFeet.getX() || pos.getZ() != currentSpiralFeet.getZ()) {
            return false;
        }
        int dy = pos.getY() - currentSpiralFeet.getY();
        return dy >= 0 && dy <= topClear;
    }

    private static Component fillerShortageComponent() {
        return Component.translatable("message.biocomputer_maid_bridge.job.shortage.filler_block");
    }

    /** 挖掘等级不足跳过矿石/方块时的非致命温和提示（按矿种/方块键去重防刷屏）。 */
    private void notifyLowTierBlockSkipped(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        BlockPos pos,
        BlockState state,
        @Nullable HiddenJobSupport.ToolKind kind
    ) {
        String blockKey = isOreBlock(state)
            ? "ore:" + canonicalOreGroup(state)
            : "block:" + BuiltInRegistries.BLOCK.getKey(state.getBlock());
        Component toolComp = HiddenJobSupport.ToolKind.displayComponentOrDefault(kind, HiddenJobSupport.ToolKind.PICKAXE);
        String toolLog = kind != null ? kind.logName() : HiddenJobSupport.ToolKind.PICKAXE.logName();
        LOGGER.info("[MaidBridge] ChunkMining skip low-tier block={} at ({}) (need higher {}) | {}",
            BuiltInRegistries.BLOCK.getKey(state.getBlock()), pos.toShortString(), toolLog, describeState());
        if (notifiedLowTierBlocks.add(blockKey)) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.mining.low_tier_skipped", toolComp, state.getBlock().getName()),
                false
            );
        }
    }

    private static Component buildToolProblemMessage(HiddenJobSupport.ToolPrepResult prep, BlockState state) {
        Component toolComp = HiddenJobSupport.ToolKind.displayComponentOrDefault(
            prep.missingKind(), HiddenJobSupport.ToolKind.PICKAXE
        );
        Component blockComp = state.getBlock().getName();
        return prep.insufficientTier()
            ? Component.translatable("message.biocomputer_maid_bridge.job.mining.stair_low_tier_tool", blockComp, toolComp)
            : Component.translatable("message.biocomputer_maid_bridge.job.mining.missing_tool", blockComp, toolComp);
    }
}
