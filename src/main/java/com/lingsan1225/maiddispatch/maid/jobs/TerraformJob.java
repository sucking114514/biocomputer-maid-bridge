package com.lingsan1225.maiddispatch.maid.jobs;

import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.maid.StationWarpHelper;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.lingsan1225.maiddispatch.phone.PreciousBlockScanner;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.init.InitEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.items.ItemHandlerHelper;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 隐藏工种：整地挖填工（TERRAFORM_CLEAR 推平挖空 / TERRAFORM_FILL 平铺填坑）。
 * 严格工具切换规则：
 * - 草与树叶：休息站开启「剪草叶」时必须切剪刀（缺剪刀停工汇报），关闭时切空手打碎；
 * - 石质/矿石（#mineable/pickaxe 或 requiresCorrectToolForDrops）：必须切镐子（缺镐不挖，尝试隙间补货，仍缺则停工汇报）；
 * - 泥土/沙砾（#mineable/shovel）：优先切铲子，缺铲子切空手挖；
 * - 木质（#mineable/axe）：优先切斧头，缺斧头切空手挖；
 * - 其他柔软方块：切空手挖，绝不拿锄头或其他错误工具乱挖！
 */
public final class TerraformJob {
    public enum StepResult {
        CONTINUE,
        NEED_TEMP_DEPOSIT,
        DONE,
        FAILED
    }

    private final Deque<BlockPos> workQueue = new ArrayDeque<>();
    private final Map<BlockPos, Integer> fillRetryCounts = new HashMap<>();
    private final HiddenJobSupport.BlockBreakTracker breakTracker = new HiddenJobSupport.BlockBreakTracker();
    private boolean scanned = false;
    private int cooldownTicks = 0;

    public void reset() {
        workQueue.clear();
        fillRetryCounts.clear();
        breakTracker.clear(null, null);
        scanned = false;
        cooldownTicks = 0;
    }

    public StepResult tickClear(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        if (!scanned) {
            scanClearArea(level, order);
            scanned = true;
        }
        if (cooldownTicks > 0) {
            cooldownTicks--;
            return StepResult.CONTINUE;
        }

        while (!workQueue.isEmpty()) {
            // 整地挖掘全程屏蔽车万女仆自带拾取 AI 抢占 WALK_TARGET，避免拉出界导致裂纹反复归零
            maid.getBrain().eraseMemory(InitEntities.VISIBLE_PICKUP_ENTITIES.get());
            BlockPos target = workQueue.peekFirst();
            if (!level.isLoaded(target)) {
                workQueue.pollFirst();
                continue;
            }
            BlockState state = level.getBlockState(target);
            if (state.isAir() || !state.getFluidState().isEmpty() || state.getDestroySpeed(level, target) < 0.0F) {
                workQueue.pollFirst();
                continue;
            }
            if (!order.forcePrecious() && PreciousBlockScanner.isPrecious(level, target, state)) {
                workQueue.pollFirst();
                continue;
            }

            // 按方块类型与挖掘等级严格切换/自动合成对口主手工具（或空手）；必需工具合不出则立即放弃并触发统一告警
            HiddenJobSupport.ToolPrepResult prep = HiddenJobSupport.prepareToolForBlock(level, station, maid, order, state);
            if (!prep.ready()) {
                breakTracker.clear(level, maid);
                Component toolComp = HiddenJobSupport.ToolKind.displayComponentOrGeneric(prep.missingKind());
                Component blockComp = state.getBlock().getName();
                Component msg;
                if (prep.missingKind() == HiddenJobSupport.ToolKind.SHEARS) {
                    msg = Component.translatable("message.biocomputer_maid_bridge.job.terraform.missing_shears");
                } else if (prep.insufficientTier()) {
                    msg = Component.translatable("message.biocomputer_maid_bridge.job.terraform.low_tier_tool", blockComp, toolComp);
                } else {
                    msg = Component.translatable("message.biocomputer_maid_bridge.job.terraform.missing_tool", toolComp, blockComp);
                }
                HiddenJobSupport.triggerShortageAbort(level, station, maid, order, toolComp, msg);
                return StepResult.FAILED;
            }

            // #12 迟滞区间：未蓄力逼近至水平 <= 4.0 格（垂直容忍 <= 5.0 格）；蓄力开始后保持阈值放宽至水平 <= 5.8 格（垂直 <= 6.5 格）
            double dx = maid.getX() - (target.getX() + 0.5);
            double dz = maid.getZ() - (target.getZ() + 0.5);
            double horizDistSqr = dx * dx + dz * dz;
            double vertDelta = Math.abs((maid.getY() + 0.8) - (target.getY() + 0.5));
            boolean breaking = breakTracker.isBreaking(target);
            double limitHoriz = breaking ? 5.8 : 4.0;
            double limitVert = breaking ? 6.5 : 5.0;

            if (horizDistSqr > limitHoriz * limitHoriz || vertDelta > limitVert) {
                if (breaking) {
                    breakTracker.clear(level, maid);
                }
                BlockPos approachSpot = findClearApproachSpot(level, target, maid.blockPosition());
                if (!nav.walkTo(approachSpot, 3.8)) {
                    return StepResult.CONTINUE;
                }
                // 到达地面落点后若仍略大于 4.0 格则再逼近一步
                double postDx = maid.getX() - (target.getX() + 0.5);
                double postDz = maid.getZ() - (target.getZ() + 0.5);
                if (postDx * postDx + postDz * postDz > 4.2 * 4.2) {
                    if (!nav.walkTo(approachSpot, 1.8)) {
                        return StepResult.CONTINUE;
                    }
                }
            }

            // 按原版玩家挖掘公式逐刻蓄力（带裂纹、挥手与稳态站定），读满才破坏方块
            int breakTicks = HiddenJobSupport.computeBreakIntervalTicks(level, target, state, maid.getMainHandItem());
            if (!breakTracker.tickBreak(level, maid, target, state, breakTicks)) {
                return StepResult.CONTINUE;
            }

            HiddenJobSupport.breakBlockAndCollect(level, maid, target);
            workQueue.pollFirst();
            cooldownTicks = HiddenJobSupport.POST_BREAK_COOLDOWN_TICKS;

            if (WirelessIORouter.isMaidBackpackFull(maid)) {
                return StepResult.NEED_TEMP_DEPOSIT;
            }
            return StepResult.CONTINUE;
        }
        breakTracker.clear(level, maid);
        return StepResult.DONE;
    }

    public StepResult tickFill(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        ItemStack fillTemplate = resolveFillTemplate(level, order);
        if (fillTemplate.isEmpty() || !(fillTemplate.getItem() instanceof BlockItem blockItem)) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.terraform.fill_invalid_block"),
                true
            );
            return StepResult.FAILED;
        }
        if (!CraftingBridgeService.isPlainIngredientStack(fillTemplate)) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.terraform.fill_plain_only", fillTemplate.getHoverName()),
                true
            );
            return StepResult.FAILED;
        }
        Item fillItem = blockItem;
        java.util.function.Predicate<ItemStack> fillMatcher = s -> s.is(fillItem) && CraftingBridgeService.isPlainIngredientStack(s);

        if (!scanned) {
            scanFillArea(level, order);
            scanned = true;
        }
        if (cooldownTicks > 0) {
            cooldownTicks--;
            return StepResult.CONTINUE;
        }

        BlockState placeState = blockItem.getBlock().defaultBlockState();
        while (!workQueue.isEmpty()) {
            BlockPos target = workQueue.peekFirst();
            if (!level.isLoaded(target) || !level.getBlockState(target).canBeReplaced()) {
                workQueue.pollFirst();
                fillRetryCounts.remove(target);
                continue;
            }

            if (!nav.walkTo(target, 5.0)) {
                return StepResult.CONTINUE;
            }

            // 若女仆自身正占着当前待放置格，不跳过！自动挪到附近安全空位（或垫脚站到上方）后重试放置
            if (isMaidOccupyingBlock(maid, target)) {
                BlockPos dodgePos = findSafeDodgeSpotForFill(level, maid, target, order);
                if (dodgePos != null) {
                    maid.getNavigation().stop();
                    maid.setDeltaMovement(Vec3.ZERO);
                    maid.teleportTo(dodgePos.getX() + 0.5, dodgePos.getY() + 0.05, dodgePos.getZ() + 0.5);
                    if (isMaidOccupyingBlock(maid, target)) {
                        cooldownTicks = 2;
                        return StepResult.CONTINUE;
                    }
                } else {
                    int retries = fillRetryCounts.merge(target, 1, Integer::sum);
                    if (retries <= 6 && workQueue.size() > 1) {
                        // 先放到队尾，等挪去填其他格后再回来补这格
                        workQueue.pollFirst();
                        workQueue.addLast(target);
                        cooldownTicks = 2;
                        return StepResult.CONTINUE;
                    }
                    // 极端封闭地形：只要头顶两格不窒息，允许像玩家一样原地垫脚站在目标格正上方放置
                    if (canStandOnTopOfTarget(level, target)) {
                        maid.getNavigation().stop();
                        maid.setDeltaMovement(Vec3.ZERO);
                        maid.teleportTo(target.getX() + 0.5, target.getY() + 1.05, target.getZ() + 0.5);
                    } else {
                        // 实在四面封死且无顶空可站，才避免无限死循环
                        workQueue.pollFirst();
                        fillRetryCounts.remove(target);
                        continue;
                    }
                }
            }

            // 材料消耗与隙间/工作区自动补货 + 自动合成（仅匹配纯普通建筑方块，全链路透传 operatorId）：
            java.util.UUID opId = HiddenJobSupport.resolveOperatorId(maid, order);
            ItemStack consumedBlock = HiddenJobSupport.extractOneFromMaid(maid, fillMatcher);
            if (consumedBlock.isEmpty()) {
                // 若女仆背包已满杂物且休息站配了卸货隙间，先回去腾空背包再来拉料，防止补货方块撒一地
                if (WirelessIORouter.isMaidBackpackFull(maid)
                    && WirelessIORouter.hasDepositableItem(level, station, maid, order.ioTag())) {
                    return StepResult.NEED_TEMP_DEPOSIT;
                }

                int desiredPull = WirelessIORouter.isMaidBackpackFull(maid)
                    ? 1
                    : Math.min(64, Math.max(1, workQueue.size()));
                ItemStack pulled = HiddenJobSupport.pullFromStationWithdrawIO(
                    level, station, order.ioTag(), fillMatcher, desiredPull, null, false, opId
                );
                if (pulled.isEmpty()) {
                    // #15：缺料时优先工作区自动合成（支持 2×2 免工作台与 3×3 工作台递归手搓及工厂轨道）
                    CraftingBridgeService.CraftResult craftRes = CraftingBridgeService.tryAutoSupplyMissing(
                        level, station, maid, fillTemplate.copyWithCount(1), Math.min(64, Math.max(1, workQueue.size())), order.ioTag(), opId
                    );
                    if (craftRes.producedNow()) {
                        consumedBlock = HiddenJobSupport.extractOneFromMaid(maid, fillMatcher);
                        if (consumedBlock.isEmpty()) {
                            pulled = HiddenJobSupport.pullFromStationWithdrawIO(
                                level, station, order.ioTag(), fillMatcher, desiredPull, null, false, opId
                            );
                        }
                    } else if (craftRes.orderedAsync()) {
                        cooldownTicks = 20;
                        return StepResult.CONTINUE;
                    }
                }
                if (consumedBlock.isEmpty()) {
                    if (pulled.isEmpty()) {
                        Component blockComp = blockItem.getDescription();
                        HiddenJobSupport.triggerShortageAbort(
                            level, station, maid, order, blockComp,
                            Component.translatable(
                                "message.biocomputer_maid_bridge.job.terraform.fill_missing_block",
                                blockComp, workQueue.size()
                            )
                        );
                        return StepResult.FAILED;
                    }
                    consumedBlock = pulled.split(1);
                    if (!pulled.isEmpty()) {
                        ItemStack rem = ItemHandlerHelper.insertItemStacked(maid.getAvailableBackpackInv(), pulled, false);
                        if (!rem.isEmpty()) {
                            HiddenJobSupport.putBackToStationWithdrawIO(level, station, order.ioTag(), rem, opId);
                        }
                    }
                }
            }

            if (!HiddenJobSupport.placeBlockWithEffects(level, maid, target, placeState)) {
                HiddenJobSupport.refundItemSafely(level, station, maid, order.ioTag(), consumedBlock);
            }
            workQueue.pollFirst();
            fillRetryCounts.remove(target);
            cooldownTicks = HiddenJobSupport.PLACE_INTERVAL_TICKS;
            return StepResult.CONTINUE;
        }
        return StepResult.DONE;
    }

    private static ItemStack resolveFillTemplate(ServerLevel level, StationTaskOrder order) {
        net.minecraft.nbt.CompoundTag tag = order.extraStackTag();
        if (tag != null && !tag.isEmpty()) {
            ItemStack parsed = ItemStack.parseOptional(level.registryAccess(), tag);
            if (!parsed.isEmpty()) {
                return parsed.copyWithCount(1);
            }
        }
        Item item = resolveFillItem(order.extraArg());
        return item != null ? new ItemStack(item, 1) : ItemStack.EMPTY;
    }

    private static boolean isMaidOccupyingBlock(EntityMaid maid, BlockPos target) {
        BlockPos maidPos = maid.blockPosition();
        if (target.equals(maidPos) || target.equals(maidPos.above())) {
            return true;
        }
        return maid.getBoundingBox().intersects(new AABB(target).inflate(0.02));
    }

    private static boolean canStandOnTopOfTarget(ServerLevel level, BlockPos target) {
        BlockPos above1 = target.above();
        BlockPos above2 = target.above(2);
        return level.isLoaded(above1) && level.isLoaded(above2)
            && level.getBlockState(above1).getCollisionShape(level, above1).isEmpty()
            && level.getBlockState(above2).getCollisionShape(level, above2).isEmpty()
            && level.getBlockState(above1).getFluidState().isEmpty();
    }

    private static BlockPos findSafeDodgeSpotForFill(ServerLevel level, EntityMaid maid, BlockPos target, StationTaskOrder order) {
        BlockPos min = order.effectiveMin();
        BlockPos max = order.effectiveMax();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;

        for (int r = 1; r <= 4; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    for (int dy = -1; dy <= 2; dy++) {
                        BlockPos cand = target.offset(dx, dy, dz);
                        if (cand.equals(target) || cand.above().equals(target)) continue;
                        if (!isStandableEmptySpot(level, cand)) continue;
                        boolean outsideArea = cand.getX() < min.getX() || cand.getX() > max.getX()
                            || cand.getZ() < min.getZ() || cand.getZ() > max.getZ()
                            || cand.getY() > max.getY();
                        // 优先挪到选区外侧或高于待填层的实地上，避免连续挡住后续待填格
                        double score = r * 3.0 + Math.abs(dy) * 1.2 + (outsideArea ? 0.0 : 4.0)
                            + Math.sqrt(cand.distSqr(maid.blockPosition())) * 0.25;
                        if (score < bestScore) {
                            bestScore = score;
                            best = cand.immutable();
                        }
                    }
                }
            }
            if (best != null) return best;
        }
        return null;
    }

    /**
     * 为高处待挖掘方块寻找地面安全逼近落点，避免直接向悬空方块寻路导致停滞。
     */
    private static BlockPos findClearApproachSpot(ServerLevel level, BlockPos target, BlockPos maidPos) {
        if (Math.abs(target.getY() - maidPos.getY()) <= 2) {
            return target;
        }
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int r = 0; r <= 3; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    for (int dy = -2; dy <= 2; dy++) {
                        BlockPos cand = new BlockPos(target.getX() + dx, maidPos.getY() + dy, target.getZ() + dz);
                        if (!level.isLoaded(cand) || !level.isLoaded(cand.below()) || !level.isLoaded(cand.above())) continue;
                        if (StationWarpHelper.isPassableStandFeet(level, cand)
                            && StationWarpHelper.isPassableStandHead(level, cand.above())
                            && !level.getBlockState(cand.below()).getCollisionShape(level, cand.below()).isEmpty()
                            && level.getBlockState(cand).getFluidState().isEmpty()) {
                            double score = r * 2.0 + Math.sqrt(cand.distSqr(maidPos)) * 0.35;
                            if (score < bestScore) {
                                bestScore = score;
                                best = cand.immutable();
                            }
                        }
                    }
                }
            }
            if (best != null) return best;
        }
        return target;
    }

    private static boolean isStandableEmptySpot(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return false;
        BlockState feet = level.getBlockState(pos);
        BlockState head = level.getBlockState(pos.above());
        BlockState floor = level.getBlockState(pos.below());
        return feet.getCollisionShape(level, pos).isEmpty()
            && head.getCollisionShape(level, pos.above()).isEmpty()
            && !floor.getCollisionShape(level, pos.below()).isEmpty()
            && feet.getFluidState().isEmpty();
    }

    private static final int MAX_SCAN_SPAN_XZ = 48;
    private static final int MAX_SCAN_SPAN_Y = 64;
    private static final int MAX_SCAN_STEPS = 65536;

    private void scanClearArea(ServerLevel level, StationTaskOrder order) {
        BlockPos min = order.effectiveMin();
        BlockPos max = order.effectiveMax();
        int minX = min.getX();
        int maxX = Math.min(max.getX(), minX + MAX_SCAN_SPAN_XZ - 1);
        int minY = Math.max(level.getMinBuildHeight(), min.getY());
        int maxY = Math.min(Math.min(level.getMaxBuildHeight() - 1, max.getY()), minY + MAX_SCAN_SPAN_Y - 1);
        int minZ = min.getZ();
        int maxZ = Math.min(max.getZ(), minZ + MAX_SCAN_SPAN_XZ - 1);
        int steps = 0;
        for (int y = maxY; y >= minY; y--) {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    if (++steps > MAX_SCAN_STEPS) return;
                    BlockPos p = new BlockPos(x, y, z);
                    if (!level.isLoaded(p)) continue;
                    BlockState st = level.getBlockState(p);
                    if (st.isAir() || !st.getFluidState().isEmpty() || st.getDestroySpeed(level, p) < 0.0F) continue;
                    if (!order.forcePrecious() && PreciousBlockScanner.isPrecious(level, p, st)) continue;
                    workQueue.addLast(p);
                    if (workQueue.size() >= 8192) return;
                }
            }
        }
    }

    private void scanFillArea(ServerLevel level, StationTaskOrder order) {
        BlockPos min = order.effectiveMin();
        BlockPos max = order.effectiveMax();
        int minX = min.getX();
        int maxX = Math.min(max.getX(), minX + MAX_SCAN_SPAN_XZ - 1);
        int minY = Math.max(level.getMinBuildHeight(), min.getY());
        int maxY = Math.min(Math.min(level.getMaxBuildHeight() - 1, max.getY()), minY + MAX_SCAN_SPAN_Y - 1);
        int minZ = min.getZ();
        int maxZ = Math.min(max.getZ(), minZ + MAX_SCAN_SPAN_XZ - 1);
        int steps = 0;
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    if (++steps > MAX_SCAN_STEPS) return;
                    BlockPos p = new BlockPos(x, y, z);
                    if (!level.isLoaded(p)) continue;
                    if (level.getBlockState(p).canBeReplaced()) {
                        workQueue.addLast(p);
                        if (workQueue.size() >= 8192) return;
                    }
                }
            }
        }
    }

    private static Item resolveFillItem(String rawId) {
        if (rawId == null || rawId.isBlank()) return null;
        ResourceLocation rl = ResourceLocation.tryParse(rawId.trim());
        if (rl == null || !BuiltInRegistries.ITEM.containsKey(rl)) return null;
        return BuiltInRegistries.ITEM.get(rl);
    }
}
