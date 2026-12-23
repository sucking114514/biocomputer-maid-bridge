package com.biofrontier.maidbridge.maid.jobs;

import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import com.biofrontier.maidbridge.data.StationTaskOrder;
import com.biofrontier.maidbridge.maid.WirelessIORouter;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;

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
    private int cooldownTicks = 0;
    private int dropSweepIdleTicks = 0;
    private int dropSweepTotalTicks = 0;
    private AABB dropSweepBox = null;

    public void reset() {
        treeQueue.clear();
        replantSpots.clear();
        breakTracker.clear(null, null);
        scanned = false;
        dropSweepDone = false;
        cooldownTicks = 0;
        dropSweepIdleTicks = 0;
        dropSweepTotalTicks = 0;
        dropSweepBox = null;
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
        while (!treeQueue.isEmpty()) {
            TreeCluster tree = treeQueue.peekFirst();
            BlockPos anchorLog = findActiveBaseLog(level, tree);
            if (anchorLog == null) {
                treeQueue.pollFirst();
                continue;
            }

            BlockState anchorState = level.getBlockState(anchorLog);
            // 优先切斧头砍树；没有可用斧头时自动切空手继续砍（空手速度较慢，不白耗其他工具耐久）
            HiddenJobSupport.prepareToolForBlock(level, station, maid, order, anchorState);

            double horizDistSqr = Math.pow(maid.getX() - (anchorLog.getX() + 0.5), 2)
                + Math.pow(maid.getZ() - (anchorLog.getZ() + 0.5), 2);
            if (horizDistSqr > 5.0 * 5.0) {
                breakTracker.clear(level, maid);
                BlockPos groundWalk = findGroundNear(level, anchorLog);
                if (!nav.walkTo(groundWalk, 4.5)) {
                    return StepResult.CONTINUE;
                }
            }

            // 按原版玩家砍树速度对树根蓄力（带裂纹与挥手，大树小幅加权上限 3 倍），树根一断整棵树连锁放倒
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

            treeQueue.pollFirst();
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
                ItemHandlerHelper.insertItemStacked(maid.getAvailableBackpackInv(), sapling, false);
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
                    HiddenJobSupport.placeBlockWithEffects(level, maid, spot, plantState);
                    maid.swing(InteractionHand.MAIN_HAND);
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

    private void scanTrees(ServerLevel level, EntityMaid maid, StationTaskOrder order) {
        BlockPos min = order.effectiveMin();
        BlockPos max = order.effectiveMax();

        int scanMinY = Math.max(level.getMinBuildHeight() + 1, min.getY() - 4);
        int scanMaxY = Math.min(level.getMaxBuildHeight() - 1, max.getY() + 16);

        int floodMinX = min.getX() - 8;
        int floodMaxX = max.getX() + 8;
        int floodMinZ = min.getZ() - 8;
        int floodMaxZ = max.getZ() + 8;
        int floodMinY = Math.max(level.getMinBuildHeight() + 1, scanMinY - 2);
        int floodMaxY = Math.min(level.getMaxBuildHeight() - 1, scanMaxY + 36);

        Set<BlockPos> visited = new HashSet<>();
        List<TreeCluster> clusters = new ArrayList<>();

        for (int y = scanMinY; y <= scanMaxY && visited.size() < MAX_TOTAL_LOGS; y++) {
            for (int x = min.getX(); x <= max.getX() && visited.size() < MAX_TOTAL_LOGS; x++) {
                for (int z = min.getZ(); z <= max.getZ() && visited.size() < MAX_TOTAL_LOGS; z++) {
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

    private static BlockPos findGroundNear(ServerLevel level, BlockPos target) {
        BlockPos cur = target;
        for (int i = 0; i < 32 && cur.getY() > level.getMinBuildHeight() + 1; i++) {
            if (!level.getBlockState(cur.below()).isAir() && !level.getBlockState(cur.below()).is(BlockTags.LOGS)) {
                return cur;
            }
            cur = cur.below();
        }
        return target;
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
