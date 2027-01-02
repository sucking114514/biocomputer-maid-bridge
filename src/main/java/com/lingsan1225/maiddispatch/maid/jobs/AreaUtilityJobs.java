package com.lingsan1225.maiddispatch.maid.jobs;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.lingsan1225.maiddispatch.phone.StationMessages;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Phase 6 基地高频杂活工种执行器（每女仆独立实例）：
 * 1. LIGHT_AREA：区域插火把驱暗防刷怪（扫描方块光照为 0 的暗格，放置前实时复检光照防浪费，缺火把支持自动手搓）；
 * 2. LOOT_SWEEP：战利品 / 地面掉落物清扫归库（满包自动回仓卸货再续扫）；
 * 3. CHEST_RELOCATE：旧仓库一键搬家（排除目标存货箱防死循环，逐箱搬空归入存货隙间/工作区公用仓）；
 * 4. FARM_SETUP：一键开荒耕地 + 播种（切锄头锄地并按附件或仓库种子自动种满）。
 */
public final class AreaUtilityJobs {
    public enum StepResult {
        CONTINUE,
        NEED_TEMP_DEPOSIT,
        DONE,
        FAILED
    }

    private static final List<Item> DEFAULT_SEEDS = List.of(
        Items.WHEAT_SEEDS,
        Items.CARROT,
        Items.POTATO,
        Items.BEETROOT_SEEDS
    );

    private static final int TARGET_COMFORT_LIGHT = 7;
    private static final int TORCH_LIGHT_LEVEL = 14;
    private static final int MAX_LIGHT_RESCAN_PASSES = 3;

    private boolean initialized = false;
    private int cooldownTicks = 0;
    private final Deque<BlockPos> posQueue = new ArrayDeque<>();
    private final Deque<BlockPos> waterQueue = new ArrayDeque<>();
    private final Set<BlockPos> plannedWaterSet = new HashSet<>();
    private int doneCounter = 0;
    private int secondaryCounter = 0;
    private int waterPlacedCounter = 0;
    private int unplantableLightCounter = 0;
    private boolean waterShortageNotified = false;
    private int lightRescanPass = 0;
    private final Map<Item, Integer> lastSeedSnapshot = new LinkedHashMap<>();
    private final Map<Item, Integer> seedEatenCounts = new LinkedHashMap<>();
    private boolean seedSnapshotInitialized = false;

    public void reset() {
        initialized = false;
        cooldownTicks = 0;
        posQueue.clear();
        waterQueue.clear();
        plannedWaterSet.clear();
        doneCounter = 0;
        secondaryCounter = 0;
        waterPlacedCounter = 0;
        unplantableLightCounter = 0;
        waterShortageNotified = false;
        lightRescanPass = 0;
        lastSeedSnapshot.clear();
        seedEatenCounts.clear();
        seedSnapshotInitialized = false;
    }

    // ==================== 1. 区域插火把（LIGHT_AREA） ====================

    public StepResult tickLightArea(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        if (cooldownTicks > 0) {
            cooldownTicks--;
            return StepResult.CONTINUE;
        }
        if (!initialized) {
            initialized = true;
            lightRescanPass = 1;
            planOptimalTorchPositions(level, order);
            if (posQueue.isEmpty()) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable("message.biocomputer_maid_bridge.job.light.already_lit"),
                    false
                );
                return StepResult.DONE;
            }
        }

        while (!posQueue.isEmpty()) {
            BlockPos spot = posQueue.peekFirst();
            if (!level.isLoaded(spot)) {
                posQueue.pollFirst();
                continue;
            }
            // 实时复检：若此点已不能插火把，或它周围有效覆盖区内已不再存在光照 < 7 的暗格，直接跳过防浪费
            if (!canPlaceTorchAt(level, spot) || !hasUncoveredDarkAround(level, order, spot)) {
                posQueue.pollFirst();
                continue;
            }

            if (!nav.walkTo(spot, 4.2)) {
                return StepResult.CONTINUE;
            }

            // 消耗火把（女仆背包 → 工具箱/仓库 → 自动合成；合成失败立即放弃任务并触发统一报警）
            if (!consumeOrSupplyTorch(level, station, maid, order)) {
                HiddenJobSupport.triggerShortageAbort(
                    level, station, maid, order, Items.TORCH.getDescription(),
                    Component.translatable("message.biocomputer_maid_bridge.job.light.missing_torch", doneCounter)
                );
                return StepResult.FAILED;
            }

            if (HiddenJobSupport.placeBlockWithEffects(level, maid, spot, Blocks.TORCH.defaultBlockState())) {
                doneCounter++;
            } else {
                // 放置被领地保护或异常拒绝时退还火把，绝不吞物
                HiddenJobSupport.refundItemSafely(level, station, maid, order.ioTag(), new ItemStack(Items.TORCH, 1));
            }
            posQueue.pollFirst();
            cooldownTicks = 4;
            return StepResult.CONTINUE;
        }

        // 放完一轮后，针对墙体/高低差导致的实际光照死角最多补扫 2 轮（服务端真实 LightLayer.BLOCK 校验）
        if (lightRescanPass < MAX_LIGHT_RESCAN_PASSES) {
            lightRescanPass++;
            planOptimalTorchPositions(level, order);
            if (!posQueue.isEmpty()) {
                return StepResult.CONTINUE;
            }
        }

        HiddenJobSupport.notifyPhone(
            level, station, order,
            Component.translatable("message.biocomputer_maid_bridge.job.light.done", doneCounter),
            false
        );
        return StepResult.DONE;
    }

    /**
     * 舒适照明（目标方块光照 ≥ 7）均匀最大覆盖规划算法：
     * 1. 收集选区内所有当前方块光照 < 7 的可站立地面暗格 darkTiles，以及合法可插火把的候选格 candidates；
     * 2. 每轮挑选“能覆盖最多尚未达标暗格”的候选点，同时偏好与已有火把保持规整舒适间距（曼哈顿距离 ≥ 6），
     *    平地上自然呈现菱形交错均匀布点（16×16 空地约 4~6 根），不滥用火把；
     * 3. 规划完成后按就近贪心路径排序，减少女仆折返跑动。
     */
    private void planOptimalTorchPositions(ServerLevel level, StationTaskOrder order) {
        BlockPos min = order.effectiveMin();
        BlockPos max = order.effectiveMax();

        List<BlockPos> darkTiles = new ArrayList<>();
        List<BlockPos> candidates = new ArrayList<>();
        Set<BlockPos> existingTorches = new HashSet<>();

        // 玩家框选地面时，effectiveMax().getY() 通常是地面方块层本身，而火把需放在上方空气层，故向上多扫 1 格
        int scanMaxY = max.getY() + 1;
        for (int x = min.getX(); x <= max.getX(); x++) {
            for (int z = min.getZ(); z <= max.getZ(); z++) {
                for (int y = min.getY(); y <= scanMaxY; y++) {
                    BlockPos p = new BlockPos(x, y, z);
                    if (!level.isLoaded(p)) continue;
                    BlockState st = level.getBlockState(p);
                    if (st.is(Blocks.TORCH) || st.is(Blocks.WALL_TORCH)) {
                        existingTorches.add(p);
                        continue;
                    }
                    if (canPlaceTorchAt(level, p)) {
                        int light = level.getBrightness(LightLayer.BLOCK, p);
                        if (light < TARGET_COMFORT_LIGHT) {
                            darkTiles.add(p);
                        }
                        candidates.add(p);
                    }
                }
            }
        }

        if (darkTiles.isEmpty() || candidates.isEmpty()) return;

        // 限制极大规模选区的算法预算，防止单 tick 卡死主线程（候选点均匀降采样 ≤ 600 + 总操作数硬预算 200_000）
        if (darkTiles.size() > 2500) {
            List<BlockPos> sampledDark = new ArrayList<>(2500);
            double step = (double) darkTiles.size() / 2500.0;
            for (int i = 0; i < 2500; i++) {
                sampledDark.add(darkTiles.get((int) (i * step)));
            }
            darkTiles = sampledDark;
        }
        final int maxCandidates = 600;
        if (candidates.size() > maxCandidates) {
            List<BlockPos> sampledCand = new ArrayList<>(maxCandidates);
            double step = (double) candidates.size() / (double) maxCandidates;
            for (int i = 0; i < maxCandidates; i++) {
                sampledCand.add(candidates.get((int) (i * step)));
            }
            candidates = sampledCand;
        }

        int reach = TORCH_LIGHT_LEVEL - TARGET_COMFORT_LIGHT; // 14 - 7 = 7（曼哈顿距离 ≤ 7 时平地光照 ≥ 7）
        List<BlockPos> uncovered = new ArrayList<>(darkTiles);
        List<BlockPos> chosen = new ArrayList<>();
        Set<BlockPos> allLights = new HashSet<>(existingTorches);

        int maxTorches = Math.max(4, Math.min(96, (darkTiles.size() / 16) + 12));
        final int maxPlanOps = 200_000;
        int totalOps = 0;

        while (!uncovered.isEmpty() && chosen.size() < maxTorches && totalOps < maxPlanOps) {
            BlockPos bestPos = null;
            int bestScore = Integer.MIN_VALUE;

            for (BlockPos cand : candidates) {
                if (totalOps >= maxPlanOps) break;
                if (allLights.contains(cand)) continue;

                // 计算与最近已有火把的曼哈顿距离：鼓励均匀间隔（6~10 格），重罚挤在一起（≤ 4 格）
                int minLightDist = 999;
                for (BlockPos tl : allLights) {
                    int d = manhattan(cand, tl);
                    if (d < minLightDist) {
                        minLightDist = d;
                        if (minLightDist <= 3) break;
                    }
                }
                int spacingPenalty = 0;
                if (minLightDist <= 3) spacingPenalty = 240;
                else if (minLightDist <= 5) spacingPenalty = 90;

                int covered = 0;
                int cy = cand.getY();
                int cx = cand.getX();
                int cz = cand.getZ();
                for (int i = 0, n = uncovered.size(); i < n; i++) {
                    totalOps++;
                    BlockPos dark = uncovered.get(i);
                    int dy = Math.abs(cy - dark.getY());
                    if (dy <= 2 && (Math.abs(cx - dark.getX()) + dy + Math.abs(cz - dark.getZ())) <= reach) {
                        covered++;
                    }
                }
                if (covered <= 0) continue;

                // 略微偏好靠选区内部（而非紧贴最外沿 1 格），使边缘也能均匀照亮
                int edgeDist = Math.min(
                    Math.min(cx - min.getX(), max.getX() - cx),
                    Math.min(cz - min.getZ(), max.getZ() - cz)
                );
                int centerBonus = Math.min(edgeDist, 3) * 4;

                int score = covered * 16 + centerBonus - spacingPenalty;
                if (score > bestScore) {
                    bestScore = score;
                    bestPos = cand;
                }
            }

            if (bestPos == null) break;
            chosen.add(bestPos);
            allLights.add(bestPos);

            final BlockPos placed = bestPos;
            uncovered.removeIf(dark -> manhattan(placed, dark) <= reach && Math.abs(placed.getY() - dark.getY()) <= 2);
        }

        // 最近邻路径排序，减少女仆走回头路
        List<BlockPos> ordered = new ArrayList<>(chosen.size());
        BlockPos cur = order.targetPos();
        List<BlockPos> pool = new ArrayList<>(chosen);
        while (!pool.isEmpty()) {
            int bestI = 0;
            double bestD = Double.MAX_VALUE;
            for (int i = 0; i < pool.size(); i++) {
                double d = pool.get(i).distSqr(cur);
                if (d < bestD) {
                    bestD = d;
                    bestI = i;
                }
            }
            cur = pool.remove(bestI);
            ordered.add(cur);
        }
        posQueue.addAll(ordered);
    }

    private static boolean hasUncoveredDarkAround(ServerLevel level, StationTaskOrder order, BlockPos spot) {
        if (level.getBrightness(LightLayer.BLOCK, spot) < TARGET_COMFORT_LIGHT) return true;
        BlockPos min = order.effectiveMin();
        BlockPos max = order.effectiveMax();
        int r = TORCH_LIGHT_LEVEL - TARGET_COMFORT_LIGHT;
        int x0 = Math.max(min.getX(), spot.getX() - r);
        int x1 = Math.min(max.getX(), spot.getX() + r);
        int z0 = Math.max(min.getZ(), spot.getZ() - r);
        int z1 = Math.min(max.getZ(), spot.getZ() + r);
        int y0 = Math.max(min.getY(), spot.getY() - 2);
        int y1 = Math.min(max.getY() + 1, spot.getY() + 2);
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                for (int y = y0; y <= y1; y++) {
                    if (Math.abs(x - spot.getX()) + Math.abs(y - spot.getY()) + Math.abs(z - spot.getZ()) > r) continue;
                    BlockPos p = new BlockPos(x, y, z);
                    if (level.isLoaded(p) && canPlaceTorchAt(level, p) && level.getBrightness(LightLayer.BLOCK, p) < TARGET_COMFORT_LIGHT) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static int manhattan(BlockPos a, BlockPos b) {
        return Math.abs(a.getX() - b.getX()) + Math.abs(a.getY() - b.getY()) + Math.abs(a.getZ() - b.getZ());
    }

    private static boolean canPlaceTorchAt(ServerLevel level, BlockPos pos) {
        BlockState cur = level.getBlockState(pos);
        if (!cur.isAir() && !cur.canBeReplaced()) return false;
        if (!cur.getFluidState().isEmpty()) return false;
        BlockState below = level.getBlockState(pos.below());
        if (!below.isFaceSturdy(level, pos.below(), net.minecraft.core.Direction.UP)) return false;
        return Blocks.TORCH.defaultBlockState().canSurvive(level, pos);
    }

    private static boolean consumeOrSupplyTorch(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        StationTaskOrder order
    ) {
        java.util.UUID opId = HiddenJobSupport.resolveOperatorId(maid, order);
        if (HiddenJobSupport.consumeOneFromMaid(maid, s -> s.is(Items.TORCH))) return true;
        ItemStack pulled = HiddenJobSupport.pullFromStationWithdrawIO(level, station, order.ioTag(), s -> s.is(Items.TORCH), 16, opId);
        if (!pulled.isEmpty()) {
            pulled.shrink(1);
            if (!pulled.isEmpty()) {
                ItemStack rem = HiddenJobSupport.insertIntoMaidBackpackRespectingProtection(level, station, maid, pulled);
                if (!rem.isEmpty()) {
                    HiddenJobSupport.putBackToStationWithdrawIO(level, station, order.ioTag(), rem, opId);
                }
            }
            return true;
        }
        // 缺火把时优先尝试工作区自动合成一组火把
        CraftingBridgeService.CraftResult crafted = CraftingBridgeService.tryAutoSupplyMissing(
            level, station, maid, new ItemStack(Items.TORCH), 16, order.ioTag(), opId
        );
        if (crafted.producedNow()) {
            return HiddenJobSupport.consumeOneFromMaid(maid, s -> s.is(Items.TORCH))
                || !HiddenJobSupport.pullFromStationWithdrawIO(level, station, order.ioTag(), s -> s.is(Items.TORCH), 1, opId).isEmpty();
        }
        return false;
    }

    // ==================== 2. 战利品 / 掉落物清扫（LOOT_SWEEP） ====================

    public StepResult tickLootSweep(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        if (cooldownTicks > 0) {
            cooldownTicks--;
            return StepResult.CONTINUE;
        }
        BlockPos min = order.effectiveMin();
        BlockPos max = order.effectiveMax();
        AABB box = new AABB(
            min.getX() - 1.0, min.getY() - 2.0, min.getZ() - 1.0,
            max.getX() + 2.0, max.getY() + 4.0, max.getZ() + 2.0
        );
        List<ItemEntity> drops = level.getEntitiesOfClass(ItemEntity.class, box,
            e -> e.isAlive() && !e.getItem().isEmpty() && !e.isRemoved());

        if (drops.isEmpty()) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                doneCounter > 0
                    ? Component.translatable("message.biocomputer_maid_bridge.job.loot_sweep.done", doneCounter)
                    : Component.translatable("message.biocomputer_maid_bridge.job.loot_sweep.empty"),
                false
            );
            return StepResult.DONE;
        }

        if (WirelessIORouter.isMaidBackpackFull(maid)
            && WirelessIORouter.hasDepositableItem(level, station, maid, order.ioTag())) {
            return StepResult.NEED_TEMP_DEPOSIT;
        }

        drops.sort(Comparator.comparingDouble(e -> e.distanceToSqr(maid)));
        ItemEntity target = drops.get(0);
        if (!nav.walkTo(target.blockPosition(), 3.2)) {
            return StepResult.CONTINUE;
        }

        // 顺手把目标附近 2.5 格的掉落物一并收入背包
        List<ItemEntity> nearby = level.getEntitiesOfClass(ItemEntity.class, target.getBoundingBox().inflate(2.5),
            e -> e.isAlive() && !e.getItem().isEmpty() && !e.isRemoved());
        boolean pickedAny = false;
        for (ItemEntity itemEnt : nearby) {
            ItemStack st = itemEnt.getItem().copy();
            int before = st.getCount();
            ItemStack rem = HiddenJobSupport.insertIntoMaidBackpackRespectingProtection(level, station, maid, st);
            int picked = before - rem.getCount();
            if (picked > 0) {
                doneCounter += picked;
                pickedAny = true;
                if (rem.isEmpty()) {
                    itemEnt.discard();
                } else {
                    itemEnt.setItem(rem);
                }
            }
        }

        if (pickedAny) {
            maid.swing(InteractionHand.MAIN_HAND);
            level.playSound(null, maid.blockPosition(), SoundEvents.ITEM_PICKUP, SoundSource.NEUTRAL, 0.5f, 1.2f);
            cooldownTicks = 3;
            return StepResult.CONTINUE;
        }

        if (WirelessIORouter.hasDepositableItem(level, station, maid, order.ioTag())) {
            return StepResult.NEED_TEMP_DEPOSIT;
        }
        HiddenJobSupport.notifyPhone(
            level, station, order,
            Component.translatable("message.biocomputer_maid_bridge.job.loot_sweep.backpack_full", doneCounter),
            true
        );
        return StepResult.DONE;
    }

    // ==================== 3. 旧仓库搬家（CHEST_RELOCATE） ====================

    public StepResult tickChestRelocate(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        if (cooldownTicks > 0) {
            cooldownTicks--;
            return StepResult.CONTINUE;
        }
        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
        net.minecraft.server.level.ServerPlayer actor = HiddenJobSupport.resolveOnlineOrderActor(level, maid);
        if (actor == null) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.relocate.operator_offline"),
                true
            );
            return StepResult.FAILED;
        }
        if (!initialized) {
            initialized = true;
            scanSourceChestsForRelocate(level, stationLevel, station, order, actor);
            if (posQueue.isEmpty()) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable("message.biocomputer_maid_bridge.job.relocate.no_chests"),
                    true
                );
                return StepResult.FAILED;
            }
        }

        if (WirelessIORouter.isMaidBackpackFull(maid)
            && WirelessIORouter.hasDepositableItem(level, station, maid, order.ioTag())) {
            return StepResult.NEED_TEMP_DEPOSIT;
        }

        while (!posQueue.isEmpty()) {
            BlockPos chestPos = posQueue.peekFirst();
            if (!level.isLoaded(chestPos)) {
                posQueue.pollFirst();
                continue;
            }
            BlockPos chestHalf = WirelessIORouter.getConnectedChestHalf(level, chestPos);
            if (!level.mayInteract(actor, chestPos) || (chestHalf != null && !level.mayInteract(actor, chestHalf))) {
                posQueue.pollFirst();
                continue;
            }
            IItemHandler chest = WirelessIORouter.getBlockItemHandler(level, chestPos);
            if (chest == null || isHandlerEmpty(chest)) {
                posQueue.pollFirst();
                secondaryCounter++;
                continue;
            }

            if (!nav.walkTo(chestPos, 3.8)) {
                return StepResult.CONTINUE;
            }

            int movedThisStep = 0;
            for (int slot = 0; slot < chest.getSlots(); slot++) {
                ItemStack inChest = chest.getStackInSlot(slot);
                if (inChest.isEmpty()) continue;
                ItemStack sim = chest.extractItem(slot, inChest.getCount(), true);
                if (sim.isEmpty()) continue;
                ItemStack rem = WirelessIORouter.insertIntoMaidBackpackRespectingLocks(
                    maid.getAvailableBackpackInv(), sim, null, station
                );
                int moved = sim.getCount() - rem.getCount();
                if (moved > 0) {
                    chest.extractItem(slot, moved, false);
                    doneCounter += moved;
                    movedThisStep += moved;
                }
                if (!rem.isEmpty()) {
                    // 背包已满，先去卸货再回来续搬
                    maid.swing(InteractionHand.MAIN_HAND);
                    level.playSound(null, chestPos, SoundEvents.CHEST_CLOSE, SoundSource.BLOCKS, 0.6f, 1.05f);
                    return StepResult.NEED_TEMP_DEPOSIT;
                }
            }

            if (movedThisStep > 0) {
                maid.swing(InteractionHand.MAIN_HAND);
                level.playSound(null, chestPos, SoundEvents.CHEST_OPEN, SoundSource.BLOCKS, 0.5f, 1.0f);
            }
            if (isHandlerEmpty(chest)) {
                posQueue.pollFirst();
                secondaryCounter++;
                cooldownTicks = 4;
                return StepResult.CONTINUE;
            }
            // 未搬空且未满包，可能是全槽被保护或无法搬动，尝试先卸货
            if (WirelessIORouter.hasDepositableItem(level, station, maid, order.ioTag())) {
                return StepResult.NEED_TEMP_DEPOSIT;
            }
            posQueue.pollFirst();
        }

        HiddenJobSupport.notifyPhone(
            level, station, order,
            Component.translatable("message.biocomputer_maid_bridge.job.relocate.done", secondaryCounter, doneCounter),
            false
        );
        return StepResult.DONE;
    }

    private void scanSourceChestsForRelocate(
        ServerLevel level,
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        net.minecraft.server.level.ServerPlayer actor
    ) {
        // 排除目标存货隙间容器（含双箱另一半）和工作区公用箱，严防自己搬自己死循环
        Set<BlockPos> excludedDestinations = new HashSet<>();
        if (level == stationLevel) {
            for (WirelessIORouter.MatchedIO io : WirelessIORouter.resolveWirelessIOs(station, true, order.ioTag(), actor.getUUID(), false)) {
                if (io.chestPos() != null) {
                    excludedDestinations.add(io.chestPos().immutable());
                    BlockPos half = WirelessIORouter.getConnectedChestHalf(level, io.chestPos());
                    if (half != null) excludedDestinations.add(half);
                }
            }
            for (BlockPos wsChest : WirelessIORouter.resolveFreeWorkspaceStorageContainers(level, station, actor.getUUID())) {
                excludedDestinations.add(wsChest.immutable());
                BlockPos half = WirelessIORouter.getConnectedChestHalf(level, wsChest);
                if (half != null) excludedDestinations.add(half);
            }
        }

        BlockPos min = order.effectiveMin();
        BlockPos max = order.effectiveMax();
        Set<BlockPos> seen = new HashSet<>();
        List<BlockPos> found = new ArrayList<>();

        for (int x = min.getX(); x <= max.getX(); x++) {
            for (int y = min.getY(); y <= max.getY(); y++) {
                for (int z = min.getZ(); z <= max.getZ(); z++) {
                    BlockPos p = new BlockPos(x, y, z);
                    if (excludedDestinations.contains(p) || !seen.add(p)) continue;
                    if (!level.isLoaded(p) || !level.mayInteract(actor, p)) continue;
                    if (!WirelessIORouter.isPureStorageContainer(level, p, null)) continue;
                    BlockPos half = WirelessIORouter.getConnectedChestHalf(level, p);
                    if (half != null) {
                        if (excludedDestinations.contains(half) || !level.mayInteract(actor, half)) continue;
                        seen.add(half);
                    }
                    IItemHandler h = WirelessIORouter.getBlockItemHandler(level, p);
                    if (h != null && !isHandlerEmpty(h)) {
                        found.add(p.immutable());
                    }
                }
            }
        }
        found.sort(Comparator.comparingDouble(p -> p.distSqr(order.targetPos())));
        posQueue.addAll(found);
    }

    private static boolean isHandlerEmpty(IItemHandler handler) {
        for (int i = 0; i < handler.getSlots(); i++) {
            if (!handler.getStackInSlot(i).isEmpty()) return false;
        }
        return true;
    }

    // ==================== 4. 一键开荒耕地 + 可选中心水源灌溉 + 播种（FARM_SETUP） ====================

    public StepResult tickFarmSetup(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        Item preferredSeed = resolveSeedItem(level, order);
        List<Item> watchedSeeds = buildWatchedSeedList(preferredSeed);
        recordExternalSeedConsumption(maid, watchedSeeds);
        try {
            return tickFarmSetupInternal(level, maid, station, order, nav, preferredSeed);
        } finally {
            captureSeedSnapshot(maid, watchedSeeds);
        }
    }

    private StepResult tickFarmSetupInternal(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav,
        @Nullable Item preferredSeed
    ) {
        if (cooldownTicks > 0) {
            cooldownTicks--;
            return StepResult.CONTINUE;
        }
        boolean irrigate = wantsIrrigation(order);
        if (!initialized) {
            initialized = true;
            if (irrigate) {
                if (hasWaterBucketAvailable(level, station, maid, order)) {
                    planFarmWaterSpots(level, order);
                } else {
                    waterShortageNotified = true;
                    HiddenJobSupport.notifyPhone(
                        level, station, order,
                        Component.translatable("message.biocomputer_maid_bridge.job.farm.no_water_bucket"),
                        false
                    );
                }
            }
            scanTillableSpots(level, order);
            if (waterQueue.isEmpty() && posQueue.isEmpty()) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable("message.biocomputer_maid_bridge.job.farm.no_soil"),
                    false
                );
                return StepResult.DONE;
            }
        }

        // 阶段一：默认在有水桶时按每 9×9 网格中心挖坑并倒上水源
        while (!waterQueue.isEmpty()) {
            BlockPos waterSpot = waterQueue.peekFirst();
            if (!level.isLoaded(waterSpot)) {
                waterQueue.pollFirst();
                continue;
            }
            BlockState curState = level.getBlockState(waterSpot);
            if (curState.is(Blocks.WATER) && curState.getFluidState().isSource()) {
                waterQueue.pollFirst();
                continue;
            }
            if (!nav.walkTo(waterSpot, 4.0)) {
                return StepResult.CONTINUE;
            }
            ItemStack waterBucket = pullWaterBucketForIrrigation(level, station, maid, order);
            if (waterBucket.isEmpty()) {
                if (!waterShortageNotified) {
                    waterShortageNotified = true;
                    HiddenJobSupport.notifyPhone(
                        level, station, order,
                        Component.translatable("message.biocomputer_maid_bridge.job.farm.water_bucket_exhausted"),
                        false
                    );
                }
                // 无水桶时把尚未倒水的中心格重新补回待耕队列，避免正中心留下一格没种
                while (!waterQueue.isEmpty()) {
                    BlockPos skipped = waterQueue.pollFirst();
                    plannedWaterSet.remove(skipped);
                    if (level.isLoaded(skipped)) {
                        BlockState st = level.getBlockState(skipped);
                        if (isTillableSoil(st) || st.is(Blocks.FARMLAND)) {
                            posQueue.addFirst(skipped);
                        }
                    }
                }
                break;
            }
            // 先清理中心格上方杂草与该格方块，再安全放置水源方块（走统一权限与事件校验）
            BlockPos aboveWater = waterSpot.above();
            BlockState aboveState = level.getBlockState(aboveWater);
            if (!aboveState.isAir() && (aboveState.canBeReplaced() || aboveState.getBlock() instanceof BushBlock)) {
                HiddenJobSupport.breakBlockAndCollect(level, maid, aboveWater);
            }
            if (!curState.isAir()) {
                if (!HiddenJobSupport.breakBlockAndCollect(level, maid, waterSpot)) {
                    // 无权破坏中心格，直接原样退回尚未消耗的水桶，绝不提前生成空桶
                    HiddenJobSupport.refundItemSafely(level, station, maid, order.ioTag(), waterBucket);
                    waterQueue.pollFirst();
                    continue;
                }
            }
            if (HiddenJobSupport.placeBlockWithEffects(level, maid, waterSpot, Blocks.WATER.defaultBlockState())) {
                returnEmptyBucket(level, station, maid);
                level.playSound(null, waterSpot, SoundEvents.BUCKET_EMPTY, SoundSource.BLOCKS, 0.9F, 1.0F);
                waterPlacedCounter++;
            } else {
                HiddenJobSupport.refundItemSafely(level, station, maid, order.ioTag(), waterBucket);
            }
            waterQueue.pollFirst();
            cooldownTicks = 6;
            return StepResult.CONTINUE;
        }

        java.util.UUID opId = HiddenJobSupport.resolveOperatorId(maid, order);

        while (!posQueue.isEmpty()) {
            BlockPos ground = posQueue.peekFirst();
            if (!level.isLoaded(ground) || plannedWaterSet.contains(ground)) {
                posQueue.pollFirst();
                continue;
            }
            BlockState groundState = level.getBlockState(ground);
            BlockPos above = ground.above();
            BlockState aboveState = level.getBlockState(above);

            boolean alreadyFarmland = groundState.is(Blocks.FARMLAND);
            boolean aboveClearable = aboveState.isAir()
                || aboveState.canBeReplaced()
                || (aboveState.getBlock() instanceof BushBlock && !(aboveState.getBlock() instanceof CropBlock));
            boolean canTill = isTillableSoil(groundState) && aboveClearable;
            if (!alreadyFarmland && !canTill) {
                posQueue.pollFirst();
                continue;
            }
            if (alreadyFarmland && !aboveClearable) {
                posQueue.pollFirst();
                continue;
            }

            if (!nav.walkTo(ground, 4.0)) {
                return StepResult.CONTINUE;
            }

            // 无论地块原本是否已是耕地，先清理上方可替换雪层/矮草，确保后续正常播种
            if (!aboveState.isAir() && aboveClearable) {
                HiddenJobSupport.breakBlockAndCollect(level, maid, above);
                aboveState = level.getBlockState(above);
            }

            // 1) 若未成耕地：切锄头开荒（背包/仓库缺失时自动工作区合成，合成失败则放弃并告警）
            if (!alreadyFarmland) {
                if (!HiddenJobSupport.ensureUsableToolForBlock(
                    level, station, maid, order.ioTag(), HiddenJobSupport.ToolKind.HOE, groundState, false, opId
                )) {
                    HiddenJobSupport.triggerShortageAbort(
                        level, station, maid, order, HiddenJobSupport.ToolKind.HOE.displayComponent(),
                        Component.translatable("message.biocomputer_maid_bridge.job.farm.missing_hoe", doneCounter, secondaryCounter)
                    );
                    return StepResult.FAILED;
                }
                if (HiddenJobSupport.placeBlockWithEffects(level, maid, ground, Blocks.FARMLAND.defaultBlockState())) {
                    ItemStack hoe = maid.getMainHandItem();
                    if (hoe.isDamageableItem()) {
                        hoe.hurtAndBreak(1, maid, EquipmentSlot.MAINHAND);
                    }
                    level.playSound(null, ground, SoundEvents.HOE_TILL, SoundSource.BLOCKS, 0.8f, 1.0f);
                    doneCounter++;
                } else {
                    posQueue.pollFirst();
                    continue;
                }
            }

            // 2) 自动播种（区分「光照/环境不足无法存活」与「缺种子」，缺种子尝试自动合成失败则放弃任务并告警）
            if (level.getBlockState(above).isAir() && level.getBlockState(ground).is(Blocks.FARMLAND)) {
                boolean precheckUnplantable = (preferredSeed instanceof BlockItem prefBi)
                    ? !prefBi.getBlock().defaultBlockState().canSurvive(level, above)
                    : (preferredSeed == null && !Blocks.WHEAT.defaultBlockState().canSurvive(level, above));
                if (precheckUnplantable) {
                    unplantableLightCounter++;
                } else {
                    ItemStack seed = pullSeedForPlanting(level, station, maid, order, preferredSeed);
                    if (seed.isEmpty()) {
                        Component seedComp = preferredSeed != null
                            ? preferredSeed.getDescription()
                            : Component.translatable("message.biocomputer_maid_bridge.job.farm.any_seed");
                        HiddenJobSupport.triggerShortageAbort(
                            level, station, maid, order, seedComp,
                            Component.translatable(
                                "message.biocomputer_maid_bridge.job.farm.missing_seed",
                                seedComp, doneCounter, secondaryCounter
                            )
                        );
                        return StepResult.FAILED;
                    }
                    if (seed.getItem() instanceof BlockItem bi) {
                        BlockState cropState = bi.getBlock().defaultBlockState();
                        if (!cropState.canSurvive(level, above)) {
                            unplantableLightCounter++;
                            HiddenJobSupport.refundItemSafely(level, station, maid, order.ioTag(), seed);
                        } else if (HiddenJobSupport.placeBlockWithEffects(level, maid, above, cropState)) {
                            level.playSound(null, above, SoundEvents.CROP_PLANTED, SoundSource.BLOCKS, 0.7f, 1.1f);
                            secondaryCounter++;
                        } else {
                            HiddenJobSupport.refundItemSafely(level, station, maid, order.ioTag(), seed);
                        }
                    } else {
                        HiddenJobSupport.refundItemSafely(level, station, maid, order.ioTag(), seed);
                    }
                }
            }

            posQueue.pollFirst();
            cooldownTicks = 4;
            return StepResult.CONTINUE;
        }

        MutableComponent farmMsg = waterPlacedCounter > 0
            ? Component.translatable("message.biocomputer_maid_bridge.job.farm.done_with_water", waterPlacedCounter, doneCounter, secondaryCounter)
            : Component.translatable("message.biocomputer_maid_bridge.job.farm.done_base", doneCounter, secondaryCounter);
        if (unplantableLightCounter > 0) {
            farmMsg.append(Component.translatable("message.biocomputer_maid_bridge.job.farm.unplantable_light_note", unplantableLightCounter));
        }
        Component eatenPart = formatSeedEatenSuffix();
        if (eatenPart != null) {
            farmMsg.append(Component.literal(" ")).append(eatenPart);
        }
        HiddenJobSupport.notifyPhone(level, station, order, farmMsg, false);
        return StepResult.DONE;
    }

    private static List<Item> buildWatchedSeedList(@Nullable Item preferredSeed) {
        if (preferredSeed == null || DEFAULT_SEEDS.contains(preferredSeed)) {
            return DEFAULT_SEEDS;
        }
        List<Item> watched = new ArrayList<>(DEFAULT_SEEDS.size() + 1);
        watched.addAll(DEFAULT_SEEDS);
        watched.add(preferredSeed);
        return watched;
    }

    private void recordExternalSeedConsumption(EntityMaid maid, List<Item> watchedSeeds) {
        if (!seedSnapshotInitialized) {
            captureSeedSnapshot(maid, watchedSeeds);
            seedSnapshotInitialized = true;
            return;
        }
        for (Item seed : watchedSeeds) {
            int prev = lastSeedSnapshot.getOrDefault(seed, 0);
            int cur = HiddenJobSupport.countInMaid(maid, s -> s.is(seed));
            if (cur < prev) {
                seedEatenCounts.merge(seed, prev - cur, Integer::sum);
            }
        }
    }

    private void captureSeedSnapshot(EntityMaid maid, List<Item> watchedSeeds) {
        lastSeedSnapshot.clear();
        for (Item seed : watchedSeeds) {
            lastSeedSnapshot.put(seed, HiddenJobSupport.countInMaid(maid, s -> s.is(seed)));
        }
    }

    @Nullable
    private Component formatSeedEatenSuffix() {
        if (seedEatenCounts.isEmpty()) return null;
        List<Component> parts = new ArrayList<>();
        for (Map.Entry<Item, Integer> entry : seedEatenCounts.entrySet()) {
            int count = entry.getValue();
            if (count <= 0) continue;
            parts.add(Component.translatable(
                "message.biocomputer_maid_bridge.job.farm.seed_eaten_entry",
                count, entry.getKey().getDescription()
            ));
        }
        return parts.isEmpty() ? null : StationMessages.joinComponents(parts, Component.literal(" "));
    }

    /**
     * 默认开启自动灌溉（只要未显式关闭且背包/仓库/创造工作箱存在水桶，自动规划 9×9 中心水源格并倒水）。
     */
    private static boolean wantsIrrigation(StationTaskOrder order) {
        String arg = order.extraArg();
        if (arg == null || arg.isBlank()) return true;
        String lower = arg.toLowerCase(java.util.Locale.ROOT);
        return !(lower.contains("no_irrigate") || lower.contains("noirrigate") || lower.contains("dry"));
    }

    private static boolean hasWaterBucketAvailable(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        StationTaskOrder order
    ) {
        if (HiddenJobSupport.countInMaid(maid, s -> s.is(Items.WATER_BUCKET)) > 0) {
            return true;
        }
        java.util.UUID opId = HiddenJobSupport.resolveOperatorId(maid, order);
        return HiddenJobSupport.countInToolboxOrWithdrawIO(
            level, station, order.ioTag(), s -> s.is(Items.WATER_BUCKET), opId
        ) > 0;
    }

    /**
     * 规划农田中心水源格：
     * - 选区宽与长均 ≤ 9 格时，直接取水平正中心格（标准 9×9 水润农田中心）；
     * - 更大区域按每 9×9 块均匀规划 1 个中心水源，覆盖 Minecraft 耕地 4 格最大湿润半径。
     */
    private void planFarmWaterSpots(ServerLevel level, StationTaskOrder order) {
        BlockPos min = order.effectiveMin();
        BlockPos max = order.effectiveMax();
        int width = max.getX() - min.getX() + 1;
        int depth = max.getZ() - min.getZ() + 1;
        int cols = Math.max(1, (int) Math.ceil(width / 9.0));
        int rows = Math.max(1, (int) Math.ceil(depth / 9.0));

        for (int cx = 0; cx < cols; cx++) {
            int segMinX = min.getX() + (cx * width) / cols;
            int segMaxX = min.getX() + ((cx + 1) * width) / cols - 1;
            int midX = (segMinX + segMaxX) / 2;
            for (int cz = 0; cz < rows; cz++) {
                int segMinZ = min.getZ() + (cz * depth) / rows;
                int segMaxZ = min.getZ() + ((cz + 1) * depth) / rows - 1;
                int midZ = (segMinZ + segMaxZ) / 2;

                // 从顶向下找该中心柱的表层方块（优先土壤/耕地，也兼容任意可挖掘的实心表层）
                for (int y = max.getY(); y >= min.getY(); y--) {
                    BlockPos p = new BlockPos(midX, y, midZ);
                    if (!level.isLoaded(p)) continue;
                    BlockState st = level.getBlockState(p);
                    if (st.is(Blocks.WATER) && st.getFluidState().isSource()) {
                        plannedWaterSet.add(p.immutable());
                        break;
                    }
                    if (st.isAir() || st.canBeReplaced() || st.getBlock() instanceof BushBlock) {
                        continue;
                    }
                    BlockState up = level.getBlockState(p.above());
                    if ((up.isAir() || up.canBeReplaced() || up.getBlock() instanceof BushBlock)
                        && st.getDestroySpeed(level, p) >= 0.0F) {
                        BlockPos imm = p.immutable();
                        plannedWaterSet.add(imm);
                        waterQueue.addLast(imm);
                        break;
                    }
                }
            }
        }
    }

    /**
     * 抽取 1 桶水（优先背包，其次工具箱隙间，最后通用仓/工作区公用箱）；
     * 空桶仅在确认放水成功后返还，避免失败路径产生中间空桶导致刷桶。
     */
    private static ItemStack pullWaterBucketForIrrigation(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        StationTaskOrder order
    ) {
        ItemStack fromMaid = HiddenJobSupport.extractOneFromMaid(maid, s -> s.is(Items.WATER_BUCKET));
        if (!fromMaid.isEmpty()) {
            return fromMaid;
        }
        java.util.UUID opId = HiddenJobSupport.resolveOperatorId(maid, order);
        return HiddenJobSupport.pullFromToolboxOrWithdrawIO(
            level, station, order.ioTag(), s -> s.is(Items.WATER_BUCKET), 1, opId
        );
    }

    private static void returnEmptyBucket(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid) {
        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
        ItemStack bucket = new ItemStack(Items.BUCKET);
        java.util.UUID opId = HiddenJobSupport.resolveOperatorId(maid, null);
        // 优先直接退回「工具箱」隙间（满/未配置自动回退工作区自由公用箱），其次收入女仆背包，最后兜底交付，确保绝不吞桶
        ItemStack rem = WirelessIORouter.putBackToStationWithdrawStorage(stationLevel, station, WirelessIORouter.STANDARD_TAG_TOOLBOX, bucket, opId);
        if (!rem.isEmpty()) {
            rem = HiddenJobSupport.insertIntoMaidBackpackRespectingProtection(level, station, maid, rem);
        }
        if (!rem.isEmpty()) {
            CraftingBridgeService.deliverProduct(stationLevel, station, maid, rem);
        }
    }

    private void scanTillableSpots(ServerLevel level, StationTaskOrder order) {
        BlockPos min = order.effectiveMin();
        BlockPos max = order.effectiveMax();
        List<BlockPos> spots = new ArrayList<>();
        for (int x = min.getX(); x <= max.getX(); x++) {
            for (int z = min.getZ(); z <= max.getZ(); z++) {
                // 从顶向下找这一列最上面的可耕表层或未播种耕地
                for (int y = max.getY(); y >= min.getY(); y--) {
                    BlockPos p = new BlockPos(x, y, z);
                    if (!level.isLoaded(p)) continue;
                    if (plannedWaterSet.contains(p)) break;
                    BlockState st = level.getBlockState(p);
                    BlockState up = level.getBlockState(p.above());
                    if ((isTillableSoil(st) || st.is(Blocks.FARMLAND))
                        && (up.isAir() || up.canBeReplaced() || (up.getBlock() instanceof BushBlock && !(up.getBlock() instanceof CropBlock)))) {
                        spots.add(p.immutable());
                        break;
                    }
                }
            }
        }
        spots.sort(Comparator.comparingDouble(p -> p.distSqr(order.targetPos())));
        posQueue.addAll(spots);
    }

    private static boolean isTillableSoil(BlockState st) {
        return st.is(Blocks.GRASS_BLOCK)
            || st.is(Blocks.DIRT)
            || st.is(Blocks.DIRT_PATH)
            || st.is(Blocks.COARSE_DIRT)
            || st.is(Blocks.ROOTED_DIRT);
    }

    @Nullable
    private static Item resolveSeedItem(ServerLevel level, StationTaskOrder order) {
        CompoundTag tag = order.extraStackTag();
        if (tag != null && !tag.isEmpty()) {
            ItemStack parsed = ItemStack.parseOptional(level.registryAccess(), tag);
            if (!parsed.isEmpty() && parsed.getItem() instanceof BlockItem) {
                return parsed.getItem();
            }
        }
        String arg = order.extraArg();
        if (arg != null && !arg.isBlank()) {
            // 兼容 "irrigate|minecraft:potato" 与纯 "minecraft:potato" 两种格式
            for (String token : arg.split("\\|")) {
                String clean = token.trim();
                if (!clean.contains(":")) continue;
                ResourceLocation rl = ResourceLocation.tryParse(clean);
                if (rl != null && BuiltInRegistries.ITEM.containsKey(rl)) {
                    Item it = BuiltInRegistries.ITEM.get(rl);
                    if (it instanceof BlockItem) return it;
                }
            }
        }
        return null;
    }

    /**
     * 完整取种链（#4 + #15）：
     * 1. 先查女仆主副手与背包（玩家显式指定种子时放行默认 0 号食物专槽，防止指定胡萝卜/马铃薯取不到）；
     * 2. 再查工具箱/取货隙间/工作区公用仓与创造工作箱（全链路透传 order.operatorId()）；
     * 3. 最后尝试工作区自动合成（例如南瓜→南瓜种子、西瓜片→西瓜种子等）。
     */
    private static ItemStack pullSeedForPlanting(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        StationTaskOrder order,
        @Nullable Item preferred
    ) {
        java.util.UUID opId = HiddenJobSupport.resolveOperatorId(maid, order);
        if (preferred != null) {
            return extractOneSeedWithFullChain(level, station, maid, order.ioTag(), preferred, true, opId);
        }
        for (Item seed : DEFAULT_SEEDS) {
            ItemStack pulled = extractOneSeedWithFullChain(level, station, maid, order.ioTag(), seed, false, opId);
            if (!pulled.isEmpty()) return pulled;
        }
        return ItemStack.EMPTY;
    }

    private static ItemStack extractOneSeedWithFullChain(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        Item seedItem,
        boolean allowFoodSlot,
        @Nullable java.util.UUID operatorId
    ) {
        java.util.function.Predicate<ItemStack> matcher = s -> !s.isEmpty() && s.is(seedItem) && CraftingBridgeService.isPlainIngredientStack(s);

        // 1. 主手与副手
        ItemStack main = maid.getMainHandItem();
        if (matcher.test(main)) return main.split(1);
        ItemStack off = maid.getOffhandItem();
        if (matcher.test(off)) return off.split(1);

        // 2. 女仆背包（指定种子放行默认食物专槽）
        IItemHandler bp = maid.getAvailableBackpackInv();
        int foodSlot = station.getFoodSlotIndex();
        for (int i = 0; i < bp.getSlots(); i++) {
            boolean isFoodProtectionOnly = allowFoodSlot && i == foodSlot;
            if (station.isSlotProtected(i) && !isFoodProtectionOnly) continue;
            ItemStack st = bp.getStackInSlot(i);
            if (matcher.test(st)) {
                ItemStack ex = bp.extractItem(i, 1, false);
                if (!ex.isEmpty()) return ex;
            }
        }

        // 3. 通用取货隙间 / 工作区公用仓 / 创造工作箱（种子不走工具箱，透传 operatorId）
        ItemStack pulled = HiddenJobSupport.pullFromStationWithdrawIO(level, station, ioTag, matcher, 16, operatorId);
        if (!pulled.isEmpty()) {
            ItemStack single = pulled.split(1);
            if (!pulled.isEmpty()) {
                ItemStack rem = HiddenJobSupport.insertIntoMaidBackpackRespectingProtection(level, station, maid, pulled);
                if (!rem.isEmpty()) {
                    rem = HiddenJobSupport.putBackToStationWithdrawIO(level, station, ioTag, rem, operatorId);
                }
                if (!rem.isEmpty()) {
                    BiocomputerMaidBridge.LOGGER.warn(
                        "extractOneSeedWithFullChain fallback drop: item={} count={} pos=({}, {}, {})",
                        rem.getItem(),
                        rem.getCount(),
                        String.format(java.util.Locale.ROOT, "%.2f", maid.getX()),
                        String.format(java.util.Locale.ROOT, "%.2f", maid.getY() + 0.35),
                        String.format(java.util.Locale.ROOT, "%.2f", maid.getZ())
                    );
                    net.minecraft.world.Containers.dropItemStack(level, maid.getX(), maid.getY() + 0.35, maid.getZ(), rem);
                }
            }
            return single;
        }

        // 4. 工作区自动合成兜底（仅对有合法配方的种子生效，如西瓜/南瓜种子等）
        CraftingBridgeService.CraftResult crafted = CraftingBridgeService.tryAutoSupplyMissing(
            level, station, maid, new ItemStack(seedItem, 1), 16, ioTag, operatorId
        );
        if (crafted.producedNow()) {
            for (int i = 0; i < bp.getSlots(); i++) {
                ItemStack st = bp.getStackInSlot(i);
                if (matcher.test(st)) {
                    ItemStack ex = bp.extractItem(i, 1, false);
                    if (!ex.isEmpty()) return ex;
                }
            }
            ItemStack afterCraft = HiddenJobSupport.pullFromStationWithdrawIO(level, station, ioTag, matcher, 1, operatorId);
            if (!afterCraft.isEmpty()) return afterCraft.split(1);
        }
        return ItemStack.EMPTY;
    }
}
