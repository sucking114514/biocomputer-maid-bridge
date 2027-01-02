package com.lingsan1225.maiddispatch.maid.jobs;

import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.maid.StationWarpHelper;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.github.tartaricacid.touhoulittlemaid.entity.chatbubble.implement.TextChatBubbleData;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.init.InitEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 隐藏工种：伐木造林工（三阶段严格顺序）：
 * 1. 第一步 · 逐棵树连锁砍伐：将选区内命中的树木按 26 邻域聚类为独立的树（TreeCluster），按距离逐棵砍伐；
 *    砍掉树根原木时自动连锁放倒该棵树全部相连原木并正确掉落原木与扣耐久，砍完一棵再砍下一棵；
 * 2. 第二步 · 拾取全部掉落物：扫光区域内地面全部掉落物（原木/树苗/苹果/木棍），确保女仆背包拿到刚掉落的树苗；
 * 3. 第三步 · 原树桩自动补种树苗：用刚刚拾取到的树苗（或取货隙间补充）在原树桩处补种，最后返回卸货归位！
 */
public final class LumberjackJob {
    public enum StepResult {
        CONTINUE,
        NEED_TEMP_DEPOSIT,
        DONE,
        FAILED
    }

    private record TreeCluster(BlockPos baseLog, List<BlockPos> logs) {}

    private static final int MAX_LOGS_PER_TREE = 192;
    private static final int MAX_TOTAL_LOGS = 1024;

    private final Deque<TreeCluster> treeQueue = new ArrayDeque<>();
    private final Set<BlockPos> replantSpots = new LinkedHashSet<>();
    private final HiddenJobSupport.BlockBreakTracker breakTracker = new HiddenJobSupport.BlockBreakTracker();
    private boolean scanned = false;
    private boolean dropSweepDone = false;
    private boolean noAxeNotified = false;
    private int cooldownTicks = 0;
    private int dropSweepIdleTicks = 0;
    private int dropSweepTotalTicks = 0;
    private AABB dropSweepBox = null;

    // #11 单树单调距离卡顿追踪与恢复状态
    @Nullable
    private BlockPos activeTreeAnchor = null;
    @Nullable
    private BlockPos activeStandSpot = null;
    private double bestTreeDistSqr = Double.MAX_VALUE;
    private int treeStallTicks = 0;
    private int treeRecoveryStage = 0;

    public void reset() {
        treeQueue.clear();
        replantSpots.clear();
        breakTracker.clear(null, null);
        scanned = false;
        dropSweepDone = false;
        noAxeNotified = false;
        cooldownTicks = 0;
        dropSweepIdleTicks = 0;
        dropSweepTotalTicks = 0;
        dropSweepBox = null;
        resetActiveTreeTracking();
    }

    private void resetActiveTreeTracking() {
        activeTreeAnchor = null;
        activeStandSpot = null;
        bestTreeDistSqr = Double.MAX_VALUE;
        treeStallTicks = 0;
        treeRecoveryStage = 0;
    }

    public StepResult tick(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        Navigator nav
    ) {
        if (!scanned) {
            scanTrees(level, maid, order);
            scanned = true;
        }

        if (cooldownTicks > 0) {
            cooldownTicks--;
            return StepResult.CONTINUE;
        }

        // ==================== 第一步：逐棵树连锁砍伐 ====================
        // 伐木主阶段严禁车万女仆原版 MaidPickupEntitiesTask 抢占 WALK_TARGET 往回捡上一棵树的掉落物！
        while (!treeQueue.isEmpty()) {
            maid.getBrain().eraseMemory(InitEntities.VISIBLE_PICKUP_ENTITIES.get());
            TreeCluster tree = treeQueue.peekFirst();
            BlockPos anchorLog = findActiveBaseLog(level, tree);
            if (anchorLog == null) {
                treeQueue.pollFirst();
                resetActiveTreeTracking();
                continue;
            }

            if (activeTreeAnchor == null || !activeTreeAnchor.equals(anchorLog)) {
                resetActiveTreeTracking();
                activeTreeAnchor = anchorLog.immutable();
            }

            BlockState anchorState = level.getBlockState(anchorLog);
            // #15 砍树缺斧头策略：优先切/领/工作区自动合成斧头；合不出时温和提示并继续徒手砍树，不放弃不报警
            HiddenJobSupport.prepareToolForBlock(level, station, maid, order, anchorState);
            if (!HiddenJobSupport.matchesTool(maid.getMainHandItem(), HiddenJobSupport.ToolKind.AXE)) {
                if (!noAxeNotified) {
                    noAxeNotified = true;
                    HiddenJobSupport.notifyPhone(
                        level, station, order,
                        Component.translatable("message.biocomputer_maid_bridge.job.lumberjack.no_axe"),
                        false
                    );
                    maid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                        Component.translatable("bubble.biocomputer_maid_bridge.lumberjack_no_axe")
                    ));
                }
            } else {
                noAxeNotified = false;
            }

            // #11 统一外层开砍判定与迟滞区间（未蓄力逼近至 4.2 格，蓄力后保持阈值放宽至 5.6 格）
            double dx = maid.getX() - (anchorLog.getX() + 0.5);
            double dz = maid.getZ() - (anchorLog.getZ() + 0.5);
            double horizDistSqr = dx * dx + dz * dz;
            double vertDelta = Math.abs(maid.getY() - anchorLog.getY());
            boolean breaking = breakTracker.isBreaking(anchorLog);
            double reachHoriz = breaking ? 5.6 : (treeRecoveryStage >= 2 ? 6.0 : 4.2);
            double reachVert = breaking ? 4.8 : (treeRecoveryStage >= 2 ? 5.2 : 3.6);
            boolean inReach = horizDistSqr <= reachHoriz * reachHoriz && vertDelta <= reachVert;

            if (!inReach) {
                if (breaking) {
                    breakTracker.clear(level, maid);
                }
                double totalDistSqr = horizDistSqr + vertDelta * vertDelta;
                double curDist = Math.sqrt(totalDistSqr);
                double prevBest = bestTreeDistSqr == Double.MAX_VALUE ? Double.MAX_VALUE : Math.sqrt(bestTreeDistSqr);
                if (curDist <= prevBest - 0.30) {
                    bestTreeDistSqr = totalDistSqr;
                    treeStallTicks = 0;
                } else {
                    if (bestTreeDistSqr == Double.MAX_VALUE) {
                        bestTreeDistSqr = totalDistSqr;
                    }
                    treeStallTicks++;
                }

                if (activeStandSpot == null || !isSafeStandSpotForTree(level, activeStandSpot)) {
                    activeStandSpot = findSafeStandNearLog(level, anchorLog, maid.blockPosition(), null);
                }

                // 单树卡顿分级脱困：先清挡路低矮树叶 → 再换邻近安全站位 → 最后放宽触及或跳过该树防整队卡死
                if (treeRecoveryStage == 0 && treeStallTicks >= 40) {
                    clearBlockingFoliageToward(level, maid, anchorLog);
                    treeRecoveryStage = 1;
                    treeStallTicks = 0;
                } else if (treeRecoveryStage == 1 && treeStallTicks >= 50) {
                    BlockPos alt = findSafeStandNearLog(level, anchorLog, maid.blockPosition(), activeStandSpot);
                    if (alt != null) {
                        activeStandSpot = alt;
                    }
                    treeRecoveryStage = 2;
                    treeStallTicks = 0;
                } else if (treeRecoveryStage >= 2 && treeStallTicks >= 60) {
                    if (horizDistSqr <= 6.8 * 6.8 && vertDelta <= 5.5) {
                        inReach = true;
                    } else {
                        treeQueue.pollFirst();
                        resetActiveTreeTracking();
                        continue;
                    }
                }

                if (!inReach) {
                    BlockPos walkTarget = activeStandSpot != null ? activeStandSpot : anchorLog;
                    boolean arrivedAtStand = nav.walkTo(walkTarget, 1.6);
                    if (!arrivedAtStand) {
                        return StepResult.CONTINUE;
                    }
                    // 已抵达候选站位但仍略超开砍半径时推进卡顿计数，触发下一级换点或放宽
                    double postDx = maid.getX() - (anchorLog.getX() + 0.5);
                    double postDz = maid.getZ() - (anchorLog.getZ() + 0.5);
                    double postHorizSqr = postDx * postDx + postDz * postDz;
                    if (postHorizSqr > reachHoriz * reachHoriz || Math.abs(maid.getY() - anchorLog.getY()) > reachVert) {
                        treeStallTicks += 5;
                        return StepResult.CONTINUE;
                    }
                }
            }
            treeStallTicks = 0;

            // 按原版玩家砍树速度对树根蓄力（带裂纹、挥手与稳态站定，大树小幅加权上限 3 倍），树根一断整棵树连锁放倒
            int singleLogTicks = HiddenJobSupport.computeBreakIntervalTicks(level, anchorLog, anchorState, maid.getMainHandItem());
            double treeScale = Math.min(3.0, 1.0 + Math.max(0, tree.logs().size() - 1) * 0.12);
            int fellTicks = Math.max(2, (int) Math.round(singleLogTicks * treeScale));
            if (!breakTracker.tickBreak(level, maid, anchorLog, anchorState, fellTicks)) {
                return StepResult.CONTINUE;
            }

            // 连锁放倒当前整棵树的所有相连原木（每格均按真实工具规则掉落原木并安全换新残血斧）
            int felledCount = 0;
            for (BlockPos logPos : tree.logs()) {
                if (!level.isLoaded(logPos)) continue;
                BlockState logState = level.getBlockState(logPos);
                if (!logState.is(BlockTags.LOGS)) continue;
                HiddenJobSupport.prepareToolForBlock(level, station, maid, order, logState);
                HiddenJobSupport.breakBlockAndCollect(level, maid, logPos);
                felledCount++;
            }

            // 顺手收入脚边 2.5 格内掉落物（绝不绕路折返，远距/后续落叶掉落物统一留给第二步清扫）
            if (!WirelessIORouter.isMaidBackpackFull(maid)) {
                collectImmediateNearbyDrops(level, maid, 2.5);
            }

            treeQueue.pollFirst();
            resetActiveTreeTracking();
            if (felledCount <= 0) {
                continue;
            }
            cooldownTicks = HiddenJobSupport.POST_BREAK_COOLDOWN_TICKS + 2;

            if (WirelessIORouter.isMaidBackpackFull(maid)) {
                return StepResult.NEED_TEMP_DEPOSIT;
            }
            return StepResult.CONTINUE;
        }
        breakTracker.clear(level, maid);

        // ==================== 第二步：先拾取区域内全部地面掉落物（拿到刚掉的树苗！） ====================
        if (!dropSweepDone && dropSweepBox != null && dropSweepTotalTicks < 260) {
            maid.getBrain().eraseMemory(InitEntities.VISIBLE_PICKUP_ENTITIES.get());
            dropSweepTotalTicks++;
            if (WirelessIORouter.isMaidBackpackFull(maid)) {
                return StepResult.NEED_TEMP_DEPOSIT;
            }
            List<ItemEntity> drops = level.getEntitiesOfClass(ItemEntity.class, dropSweepBox,
                e -> e.isAlive() && !e.getItem().isEmpty() && !e.hasPickUpDelay());
            if (!drops.isEmpty()) {
                dropSweepIdleTicks = 0;
                ItemEntity nearest = null;
                double bestD = Double.MAX_VALUE;
                for (ItemEntity d : drops) {
                    double dist = d.distanceToSqr(maid);
                    if (dist < bestD) {
                        bestD = dist;
                        nearest = d;
                    }
                }
                if (nearest != null) {
                    if (bestD <= 3.2 * 3.2) {
                        ItemStack rem = ItemHandlerHelper.insertItemStacked(maid.getAvailableBackpackInv(), nearest.getItem().copy(), false);
                        if (rem.isEmpty()) {
                            nearest.discard();
                        } else {
                            nearest.setItem(rem);
                            if (WirelessIORouter.isMaidBackpackFull(maid)) {
                                return StepResult.NEED_TEMP_DEPOSIT;
                            }
                        }
                        cooldownTicks = 2;
                    } else {
                        nav.walkTo(nearest.blockPosition(), 2.2);
                    }
                    return StepResult.CONTINUE;
                }
            } else {
                // 等 40 tick（2 秒）让衰减树叶多掉出一些树苗再进入补种阶段
                dropSweepIdleTicks++;
                if (dropSweepIdleTicks < 40) {
                    return StepResult.CONTINUE;
                }
            }
            dropSweepDone = true;
        }

        // ==================== 第三步：在原树桩处用刚捡到的树苗（或取货隙间补充）自动补种 ====================
        while (!replantSpots.isEmpty()) {
            BlockPos spot = replantSpots.iterator().next();
            if (!level.isLoaded(spot) || !level.getBlockState(spot).canBeReplaced() || !level.getBlockState(spot.below()).is(BlockTags.DIRT)) {
                replantSpots.remove(spot);
                continue;
            }

            ItemStack sapling = findSaplingInMaid(maid);
            if (sapling.isEmpty()) {
                sapling = HiddenJobSupport.pullFromStationWithdrawIO(level, station, order.ioTag(), s -> s.is(ItemTags.SAPLINGS), 8);
                if (sapling.isEmpty()) {
                    replantSpots.clear();
                    break;
                }
                ItemStack insertRem = ItemHandlerHelper.insertItemStacked(maid.getAvailableBackpackInv(), sapling, false);
                if (!insertRem.isEmpty()) {
                    HiddenJobSupport.refundItemSafely(level, station, maid, order.ioTag(), insertRem);
                }
                sapling = findSaplingInMaid(maid);
                if (sapling.isEmpty()) {
                    replantSpots.clear();
                    break;
                }
            }

            if (!nav.walkTo(spot, 4.5)) {
                return StepResult.CONTINUE;
            }

            if (sapling.getItem() instanceof BlockItem bi) {
                BlockState plantState = bi.getBlock().defaultBlockState();
                if (HiddenJobSupport.consumeOneFromMaid(maid, s -> s.is(bi))) {
                    if (!HiddenJobSupport.placeBlockWithEffects(level, maid, spot, plantState)) {
                        // 放置被保护或失败时全额退还树苗，绝不吞物
                        HiddenJobSupport.refundItemSafely(level, station, maid, order.ioTag(), new ItemStack(bi, 1));
                    }
                }
            }
            replantSpots.remove(spot);
            cooldownTicks = HiddenJobSupport.PLACE_INTERVAL_TICKS;
            return StepResult.CONTINUE;
        }

        return StepResult.DONE;
    }

    private static BlockPos findActiveBaseLog(ServerLevel level, TreeCluster tree) {
        if (level.isLoaded(tree.baseLog()) && level.getBlockState(tree.baseLog()).is(BlockTags.LOGS)) {
            return tree.baseLog();
        }
        for (BlockPos p : tree.logs()) {
            if (level.isLoaded(p) && level.getBlockState(p).is(BlockTags.LOGS)) {
                return p;
            }
        }
        return null;
    }

    private static final int MAX_TREE_SCAN_SPAN_XZ = 48;
    private static final int MAX_TREE_SCAN_SPAN_Y = 64;
    private static final int MAX_TREE_SCAN_STEPS = 65536;

    private void scanTrees(ServerLevel level, EntityMaid maid, StationTaskOrder order) {
        BlockPos min = order.effectiveMin();
        BlockPos max = order.effectiveMax();

        int scanMinX = min.getX();
        int scanMaxX = Math.min(max.getX(), scanMinX + MAX_TREE_SCAN_SPAN_XZ - 1);
        int scanMinZ = min.getZ();
        int scanMaxZ = Math.min(max.getZ(), scanMinZ + MAX_TREE_SCAN_SPAN_XZ - 1);
        int scanMinY = Math.max(level.getMinBuildHeight() + 1, min.getY() - 4);
        int scanMaxY = Math.min(Math.min(level.getMaxBuildHeight() - 1, max.getY() + 16), scanMinY + MAX_TREE_SCAN_SPAN_Y - 1);

        int floodMinX = scanMinX - 8;
        int floodMaxX = scanMaxX + 8;
        int floodMinZ = scanMinZ - 8;
        int floodMaxZ = scanMaxZ + 8;
        int floodMinY = Math.max(level.getMinBuildHeight() + 1, scanMinY - 2);
        int floodMaxY = Math.min(level.getMaxBuildHeight() - 1, scanMaxY + 36);

        Set<BlockPos> visited = new HashSet<>();
        List<TreeCluster> clusters = new ArrayList<>();
        int scanSteps = 0;

        outerScan:
        for (int y = scanMinY; y <= scanMaxY && visited.size() < MAX_TOTAL_LOGS; y++) {
            for (int x = scanMinX; x <= scanMaxX && visited.size() < MAX_TOTAL_LOGS; x++) {
                for (int z = scanMinZ; z <= scanMaxZ && visited.size() < MAX_TOTAL_LOGS; z++) {
                    if (++scanSteps > MAX_TREE_SCAN_STEPS) break outerScan;
                    BlockPos seed = new BlockPos(x, y, z);
                    if (!level.isLoaded(seed)) continue;
                    if (!level.getBlockState(seed).is(BlockTags.LOGS) || !visited.add(seed)) continue;

                    // 对这棵树独立做 26 邻域 BFS，确保整棵树聚类在一起
                    List<BlockPos> clusterLogs = new ArrayList<>();
                    Deque<BlockPos> flood = new ArrayDeque<>();
                    flood.add(seed);
                    clusterLogs.add(seed);
                    if (level.getBlockState(seed.below()).is(BlockTags.DIRT)) {
                        replantSpots.add(seed);
                    }

                    while (!flood.isEmpty() && clusterLogs.size() < MAX_LOGS_PER_TREE && visited.size() < MAX_TOTAL_LOGS) {
                        BlockPos cur = flood.poll();
                        for (int dy = -1; dy <= 1; dy++) {
                            for (int dx = -1; dx <= 1; dx++) {
                                for (int dz = -1; dz <= 1; dz++) {
                                    if (dx == 0 && dy == 0 && dz == 0) continue;
                                    BlockPos nb = cur.offset(dx, dy, dz);
                                    if (nb.getX() < floodMinX || nb.getX() > floodMaxX
                                        || nb.getZ() < floodMinZ || nb.getZ() > floodMaxZ
                                        || nb.getY() < floodMinY || nb.getY() > floodMaxY) continue;
                                    if (!level.isLoaded(nb)) continue;
                                    if (level.getBlockState(nb).is(BlockTags.LOGS) && visited.add(nb)) {
                                        flood.add(nb);
                                        clusterLogs.add(nb);
                                        if (level.getBlockState(nb.below()).is(BlockTags.DIRT)) {
                                            replantSpots.add(nb);
                                        }
                                        if (clusterLogs.size() >= MAX_LOGS_PER_TREE || visited.size() >= MAX_TOTAL_LOGS) {
                                            break;
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 同一棵树内从底向上排序，并把最底部的原木作为树根落脚锚点
                    clusterLogs.sort(Comparator.comparingInt((BlockPos p) -> p.getY())
                        .thenComparingInt(p -> p.getX())
                        .thenComparingInt(p -> p.getZ()));
                    clusters.add(new TreeCluster(clusterLogs.getFirst(), clusterLogs));
                }
            }
        }

        // 多棵树按距离女仆由近到远排序，逐棵砍完再砍下一棵
        BlockPos maidPos = maid.blockPosition();
        clusters.sort(Comparator.comparingDouble(c -> c.baseLog().distSqr(maidPos)));
        for (TreeCluster c : clusters) {
            treeQueue.addLast(c);
        }

        int bMinX = min.getX(), bMaxX = max.getX();
        int bMinY = scanMinY, bMaxY = scanMaxY;
        int bMinZ = min.getZ(), bMaxZ = max.getZ();
        for (BlockPos lp : visited) {
            bMinX = Math.min(bMinX, lp.getX());
            bMaxX = Math.max(bMaxX, lp.getX());
            bMinY = Math.min(bMinY, lp.getY());
            bMaxY = Math.max(bMaxY, lp.getY());
            bMinZ = Math.min(bMinZ, lp.getZ());
            bMaxZ = Math.max(bMaxZ, lp.getZ());
        }
        this.dropSweepBox = new AABB(bMinX - 5, bMinY - 2, bMinZ - 5, bMaxX + 6, bMaxY + 8, bMaxZ + 6);
    }

    private static void collectImmediateNearbyDrops(ServerLevel level, EntityMaid maid, double radius) {
        AABB box = maid.getBoundingBox().inflate(radius, 1.5, radius);
        List<ItemEntity> drops = level.getEntitiesOfClass(ItemEntity.class, box,
            e -> e.isAlive() && !e.getItem().isEmpty() && !e.hasPickUpDelay());
        IItemHandler inv = maid.getAvailableBackpackInv();
        for (ItemEntity drop : drops) {
            ItemStack rem = ItemHandlerHelper.insertItemStacked(inv, drop.getItem().copy(), false);
            if (rem.isEmpty()) {
                drop.discard();
            } else {
                drop.setItem(rem);
                if (WirelessIORouter.isMaidBackpackFull(maid)) {
                    break;
                }
            }
        }
    }

    /**
     * 围绕树根原木（水平 1~3 格、高度 -2..+2）搜寻非原木、头脚可通行的安全空气站位（兼容 1~4 层雪/杂草/地毯/半砖）。
     */
    @Nullable
    private static BlockPos findSafeStandNearLog(
        ServerLevel level,
        BlockPos anchorLog,
        BlockPos maidPos,
        @Nullable BlockPos excludeSpot
    ) {
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;

        for (int r = 1; r <= 3; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    for (int dy = -2; dy <= 2; dy++) {
                        BlockPos cand = anchorLog.offset(dx, dy, dz);
                        if (excludeSpot != null && cand.equals(excludeSpot)) continue;
                        if (!isSafeStandSpotForTree(level, cand)) continue;
                        double distToMaid = Math.sqrt(cand.distSqr(maidPos));
                        double score = r * 2.2 + Math.abs(dy) * 1.1 + distToMaid * 0.45;
                        if (score < bestScore) {
                            bestScore = score;
                            best = cand.immutable();
                        }
                    }
                }
            }
            if (best != null && r <= 2) {
                return best;
            }
        }
        return best;
    }

    private static boolean isSafeStandSpotForTree(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos) || !level.isLoaded(pos.above()) || !level.isLoaded(pos.below())) return false;
        BlockState feet = level.getBlockState(pos);
        BlockState head = level.getBlockState(pos.above());
        BlockState floor = level.getBlockState(pos.below());
        if (feet.is(BlockTags.LOGS) || head.is(BlockTags.LOGS)) return false;
        if (!feet.getFluidState().isEmpty() || !head.getFluidState().isEmpty() || !floor.getFluidState().isEmpty()) return false;
        if (!StationWarpHelper.isPassableStandFeet(level, pos)) return false;
        if (!StationWarpHelper.isPassableStandHead(level, pos.above())) return false;
        return !floor.getCollisionShape(level, pos.below()).isEmpty();
    }

    private static void clearBlockingFoliageToward(ServerLevel level, EntityMaid maid, BlockPos anchorLog) {
        BlockPos maidPos = maid.blockPosition();
        int cleared = 0;
        for (int dy = 0; dy <= 1 && cleared < 6; dy++) {
            for (int dx = -2; dx <= 2 && cleared < 6; dx++) {
                for (int dz = -2; dz <= 2 && cleared < 6; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    BlockPos p = maidPos.offset(dx, dy, dz);
                    if (!level.isLoaded(p)) continue;
                    if (p.distSqr(anchorLog) > maidPos.distSqr(anchorLog) + 4.0) continue;
                    BlockState st = level.getBlockState(p);
                    if (HiddenJobSupport.isShearableFoliage(st)) {
                        if (HiddenJobSupport.breakBlockAndCollect(level, maid, p)) {
                            cleared++;
                        }
                    }
                }
            }
        }
    }

    private static ItemStack findSaplingInMaid(EntityMaid maid) {
        IItemHandler bp = maid.getAvailableBackpackInv();
        for (int i = 0; i < bp.getSlots(); i++) {
            ItemStack st = bp.getStackInSlot(i);
            if (!st.isEmpty() && st.is(ItemTags.SAPLINGS)) return st;
        }
        if (maid.getMainHandItem().is(ItemTags.SAPLINGS)) return maid.getMainHandItem();
        if (maid.getOffhandItem().is(ItemTags.SAPLINGS)) return maid.getOffhandItem();
        return ItemStack.EMPTY;
    }

    @FunctionalInterface
    public interface Navigator {
        boolean walkTo(BlockPos target, double arriveDist);
    }
}
