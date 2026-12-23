package com.biofrontier.maidbridge.maid.jobs;

import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import com.biofrontier.maidbridge.data.StationTaskOrder;
import com.biofrontier.maidbridge.maid.WirelessIORouter;
import com.biofrontier.maidbridge.phone.PreciousBlockScanner;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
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

            // 按方块类型与挖掘等级严格切换对口主手工具（或空手）
            HiddenJobSupport.ToolPrepResult prep = HiddenJobSupport.prepareToolForBlock(level, station, maid, order, state);
            if (!prep.ready()) {
                breakTracker.clear(level, maid);
                if (prep.missingKind() == HiddenJobSupport.ToolKind.SHEARS) {
                    HiddenJobSupport.notifyPhone(level, station, order, "已开启「剪草叶」模式，但女仆与取货隙间均缺少可用剪刀，已停工回座！", true);
                } else if (prep.insufficientTier()) {
                    String toolName = prep.missingKind() != null ? prep.missingKind().displayName() : "对应工具";
                    String blockName = state.getBlock().getName().getString();
                    HiddenJobSupport.notifyPhone(level, station, order,
                        "整地女仆遇到「" + blockName + "」，需要更高级别的" + toolName + "才能挖掘，已停工回座！", true);
                } else {
                    String toolName = prep.missingKind() != null ? prep.missingKind().displayName() : "对应工具";
                    HiddenJobSupport.notifyPhone(level, station, order,
                        "整地女仆遇到石质/矿石方块，但背包与取货隙间均缺少可用" + toolName + "，已停工回座！", true);
                }
                return StepResult.FAILED;
            }

            if (!nav.walkTo(target, 4.8)) {
                breakTracker.clear(level, maid);
                return StepResult.CONTINUE;
            }

            // 按原版玩家挖掘公式逐刻蓄力（带裂纹与挥手），读满才破坏方块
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
        Item fillItem = resolveFillItem(order.extraArg());
        if (!(fillItem instanceof BlockItem blockItem)) {
            HiddenJobSupport.notifyPhone(level, station, order, "平铺填坑未指定有效的方块物品，请用「设派单物品」积木或手机底部附件栏指定方块！", true);
            return StepResult.FAILED;
        }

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

            // 材料消耗与隙间自动补货：
            // 1. 优先消耗女仆背包/主副手已有方块；
            // 2. 不足时检查是否满包杂物（若满包且有可卸货物品，先临时卸货腾空位）；
            // 3. 通过休息站「取货隙间（箱→仆 / 精妙背包快递隙间）」批量补货后继续填坑！
            if (!HiddenJobSupport.consumeOneFromMaid(maid, s -> s.is(fillItem))) {
                List<WirelessIORouter.MatchedIO> withdrawIOs = WirelessIORouter.resolveWirelessIOs(station, false, order.ioTag());
                if (withdrawIOs.isEmpty()) {
                    HiddenJobSupport.notifyPhone(level, station, order,
                        "平铺填坑材料不足（缺少 " + blockItem.getDescription().getString()
                            + "）：女仆背包已用完，且休息站未配置可用的「取货（箱→仆）」隙间，剩余 " + workQueue.size() + " 格未完成！", true);
                    return StepResult.FAILED;
                }

                // 若女仆背包已满杂物且休息站配了卸货隙间，先回去腾空背包再来拉料，防止补货方块撒一地
                if (WirelessIORouter.isMaidBackpackFull(maid)
                    && WirelessIORouter.hasDepositableItem(level, station, maid, order.ioTag())) {
                    return StepResult.NEED_TEMP_DEPOSIT;
                }

                int desiredPull = WirelessIORouter.isMaidBackpackFull(maid)
                    ? 1
                    : Math.min(64, Math.max(1, workQueue.size()));
                ItemStack pulled = HiddenJobSupport.pullFromStationWithdrawIO(level, station, order.ioTag(), s -> s.is(fillItem), desiredPull);
                if (pulled.isEmpty()) {
                    HiddenJobSupport.notifyPhone(level, station, order,
                        "平铺填坑材料不足（缺少 " + blockItem.getDescription().getString()
                            + "）：已尝试通过休息站取货隙间补货但容器内无库存，剩余 " + workQueue.size() + " 格未完成！", true);
                    return StepResult.FAILED;
                }

                // 扣掉当前要放的 1 个，余量安全塞进女仆背包（塞不下的退回隙间，绝不乱丢地上）
                pulled.shrink(1);
                if (!pulled.isEmpty()) {
                    ItemStack rem = ItemHandlerHelper.insertItemStacked(maid.getAvailableBackpackInv(), pulled, false);
                    if (!rem.isEmpty()) {
                        HiddenJobSupport.putBackToStationWithdrawIO(level, station, order.ioTag(), rem);
                    }
                }
            }

            HiddenJobSupport.placeBlockWithEffects(level, maid, target, placeState);
            workQueue.pollFirst();
            fillRetryCounts.remove(target);
            cooldownTicks = HiddenJobSupport.PLACE_INTERVAL_TICKS;
            return StepResult.CONTINUE;
        }
        return StepResult.DONE;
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

    private void scanClearArea(ServerLevel level, StationTaskOrder order) {
        BlockPos min = order.effectiveMin();
        BlockPos max = order.effectiveMax();
        for (int y = max.getY(); y >= min.getY(); y--) {
            for (int x = min.getX(); x <= max.getX(); x++) {
                for (int z = min.getZ(); z <= max.getZ(); z++) {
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
        for (int y = min.getY(); y <= max.getY(); y++) {
            for (int x = min.getX(); x <= max.getX(); x++) {
                for (int z = min.getZ(); z <= max.getZ(); z++) {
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
