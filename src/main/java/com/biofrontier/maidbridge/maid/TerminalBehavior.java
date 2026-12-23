package com.biofrontier.maidbridge.maid;

import com.biofrontier.maidbridge.api.MaidBridgeTaskRegistry;
import com.biofrontier.maidbridge.block.AlertState;
import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import com.biofrontier.maidbridge.data.MaidTerminalData;
import com.biofrontier.maidbridge.data.OrderTracker;
import com.biofrontier.maidbridge.data.StationRegistryData;
import com.biofrontier.maidbridge.data.StationTaskOrder;
import com.biofrontier.maidbridge.maid.jobs.BlockInteractJob;
import com.biofrontier.maidbridge.maid.jobs.CourierSortJob;
import com.biofrontier.maidbridge.maid.jobs.LumberjackJob;
import com.biofrontier.maidbridge.maid.jobs.SchematicBuildManager;
import com.biofrontier.maidbridge.maid.jobs.TerraformJob;
import com.github.tartaricacid.touhoulittlemaid.api.task.IMaidTask;
import com.github.tartaricacid.touhoulittlemaid.entity.chatbubble.implement.TextChatBubbleData;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.mojang.datafixers.util.Pair;
import com.simibubi.create.content.contraptions.actors.seat.SeatBlock;
import com.simibubi.create.content.contraptions.actors.seat.SeatEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.BehaviorUtils;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.schedule.Activity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ShearsItem;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.IShearable;
import net.neoforged.neoforge.items.IItemHandler;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * 女仆「能工智人终端」核心 Brain 行为状态机：
 * 1. 非工作时间（Activity != WORK）完全交还给原版女仆日程自由游玩/休息/睡觉；
 * 2. 工作时间未绑定时，自动寻找附近 32 格内有空坐垫的女仆休息站入座入队；
 * 3. 工作时间无指令时，回到专属机械动力坐垫坐下待命；
 * 4. 接到休息站派单后起身出发，委派执行对应原生或第三方 IMaidTask 的全部 Brain Behaviors；
 * 5. 支持连续 5s 无目标完工、持续 N 秒/工具损毁/召回结束、满包临时插单卸货或报警、25s 寻路超时告警。
 */
public class TerminalBehavior extends Behavior<EntityMaid> {
    private static final int PATH_TIMEOUT_TICKS = 500; // 25 秒寻路超时
    private static final int RETURN_TELEPORT_STUCK_TICKS = 60; // 返座寻路受阻 3 秒保底传送回坐垫
    private static final double SEAT_SIT_DIST_SQR = 2.6 * 2.6;

    /**
     * true 表示挂载在 RIDE_WORK（坐垫骑乘态）上的守卫实例：
     * 骑乘态绝不执行任何工种/配货逻辑，收到任务只负责安全脱座并交由地面 WORK 实例执行，
     * 彻底根除 RIDE_WORK 与 WORK 两个实例各跑一次 CourierSortJob 导致的双倍取货与满包死锁。
     */
    private final boolean rideOnly;

    @Nullable
    private IMaidTask activeDelegateTask;
    private final List<BehaviorControl<? super EntityMaid>> delegateBehaviors = new ArrayList<>();
    @Nullable
    private Vec3 lastProgressPos;
    @Nullable
    private Vec3 lastReturnProgressPos;
    private int returnStuckTicks = 0;
    private long moveArriveTick = -1L;
    private boolean arrivedAtWorkArea = false;
    private int looseDropChaseTicks = 0;
    private int lastDropCheckInvCount = -1;
    @Nullable
    private String activeOrderToken;

    // v2.0 隐藏工程工种每女仆实例（仅地面 WORK 实例使用）
    private final LumberjackJob lumberjackJob = new LumberjackJob();
    private final TerraformJob terraformJob = new TerraformJob();
    private final BlockInteractJob blockInteractJob = new BlockInteractJob();
    private final CourierSortJob courierSortJob = new CourierSortJob();

    public TerminalBehavior() {
        this(false);
    }

    public TerminalBehavior(boolean rideOnly) {
        super(Collections.emptyMap(), Integer.MAX_VALUE);
        this.rideOnly = rideOnly;
    }

    @Override
    protected boolean checkExtraStartConditions(ServerLevel level, EntityMaid maid) {
        return MaidBridgeExtension.TERMINAL_TASK_UID.equals(maid.getTask().getUid()) && maid.isHomeModeEnable();
    }

    @Override
    protected boolean canStillUse(ServerLevel level, EntityMaid maid, long gameTime) {
        return checkExtraStartConditions(level, maid);
    }

    @Override
    protected void stop(ServerLevel level, EntityMaid maid, long gameTime) {
        stopAllDelegates(level, maid, gameTime);
    }

    @Override
    protected void tick(ServerLevel level, EntityMaid maid, long gameTime) {
        if (MaidBridgeExtension.TERMINAL_DATA_KEY == null) return;
        MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());

        // 1. 严格遵循女仆作息日程表：非工作时间不受休息站管制，释放自由活动/睡觉
        if (maid.getScheduleDetail() != Activity.WORK) {
            stopAllDelegates(level, maid, gameTime);
            if (maid.isPassenger() && isSittingOnBoundSeat(maid, data)) {
                dismountFromSeat(level, maid, data.getSeatPos(), null);
            } else if (maid.isMaidInSittingPose()) {
                maid.setInSittingPose(false);
            }
            return;
        }

        // 2. 尚未绑定休息站 -> 自动寻找附近连通坐垫的休息站并坐上去入队
        if (!data.isBound()) {
            if (maid.tickCount % 10 == 0) {
                MaidRestStationBlockEntity station = StationRegistryData.get(level)
                    .findNearestStationWithFreeSeat(level, maid.blockPosition(), 32.0, maid.getOwnerUUID());
                if (station != null) {
                    BlockPos assignedSeat = station.tryBindMaid(level, maid);
                    if (assignedSeat != null) {
                        maid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                            Component.translatable("bubble.biocomputer_maid_bridge.bound_station", station.getStationName())
                        ));
                    }
                }
            }
            return;
        }

        // 获取绑定的休息站实体
        MaidRestStationBlockEntity station = getBoundStation(level, data);

        // 3. 当前无在途任务 -> 返回专属机械动力坐垫坐下待命
        if (!data.hasActiveOrder()) {
            if (activeOrderToken != null) {
                resetHiddenJobs();
                activeOrderToken = null;
            }
            stopAllDelegates(level, maid, gameTime);
            arrivedAtWorkArea = false;
            moveArriveTick = -1L;
            if (!rideOnly) {
                returnToSeatAndWait(level, maid, data);
            }
            return;
        }

        // 4. 正在执行指令
        StationTaskOrder order = data.getActiveOrder();
        if (order == null || station == null) {
            finishOrder(level, maid, data, null);
            return;
        }

        // 骑乘态守卫：收到任务或误踩坐垫进入 RIDE_WORK 时，只负责安全脱座，绝不执行工种状态机！
        if (rideOnly) {
            if (maid.isPassenger() || maid.isMaidInSittingPose()) {
                dismountFromSeat(level, maid, maid.blockPosition(), order.targetPos());
            }
            return;
        }

        // 防坐垫回吸持续守卫：地面任务期间只要被吸回坐垫或锁坐姿，立刻跨出坐垫并在下一刻继续执行
        if (maid.isPassenger() || maid.isMaidInSittingPose()) {
            dismountFromSeat(level, maid, maid.blockPosition(), order.targetPos());
            return;
        }

        // 检测是否为新订单（避免召回或外部清单后残留旧隐藏工种状态）
        String orderToken = buildOrderToken(order, data.getOrderStartTick());
        if (!orderToken.equals(activeOrderToken)) {
            resetHiddenJobs();
            activeOrderToken = orderToken;
            arrivedAtWorkArea = false;
            moveArriveTick = -1L;
            lastProgressPos = null;
            lastReturnProgressPos = null;
            returnStuckTicks = 0;
            looseDropChaseTicks = 0;
            lastDropCheckInvCount = -1;
        }

        // 若处于满包中途临时卸货 或 完工后自动顺路卸货，优先前往隙间箱卸货
        if (data.isTempDepositing() || data.isPostTaskDepositing()) {
            tickTempOrPostDeposit(level, maid, station, data, order, gameTime);
            return;
        }

        switch (order.kind()) {
            case DEPOSIT -> tickDirectIO(level, maid, station, data, order, true);
            case WITHDRAW -> tickDirectIO(level, maid, station, data, order, false);
            case MOVE_TO -> tickMoveTo(level, maid, station, data, order, gameTime);
            case MAID_TASK -> tickDelegateMaidTask(level, maid, station, data, order, gameTime);
            case BUILD_SCHEMATIC -> tickBuildSchematic(level, maid, station, data, order);
            case LUMBERJACK -> tickLumberjack(level, maid, station, data, order);
            case TERRAFORM_CLEAR -> tickTerraform(level, maid, station, data, order, true);
            case TERRAFORM_FILL -> tickTerraform(level, maid, station, data, order, false);
            case BLOCK_INTERACT -> tickBlockInteract(level, maid, station, data, order);
            case COURIER_SORT -> tickCourierSort(level, maid, station, data, order);
        }
    }

    // ==================== v2.0 五大隐藏工种执行路由 ====================

    private void tickBuildSchematic(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data, StationTaskOrder order) {
        LumberjackJob.Navigator nav = (pos, dist) -> navigateToPointWithTimeout(level, maid, station, data, pos, dist);
        SchematicBuildManager.StepResult res = SchematicBuildManager.tickMaidBuilder(level, maid, station, order, nav);
        switch (res) {
            case CONTINUE -> {}
            case NEED_TEMP_DEPOSIT -> {
                data.setTempDepositing(true);
                maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
                maid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                    Component.translatable("bubble.biocomputer_maid_bridge.temp_depositing")
                ));
            }
            case DONE -> completeMaidTaskWithOptionalDeposit(level, maid, station, data, order,
                Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
            case FAILED -> finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_FAILED,
                Component.translatable("bubble.biocomputer_maid_bridge.tool_broken"));
        }
    }

    private void tickLumberjack(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data, StationTaskOrder order) {
        LumberjackJob.Navigator nav = (pos, dist) -> navigateToPointWithTimeout(level, maid, station, data, pos, dist);
        LumberjackJob.StepResult res = lumberjackJob.tick(level, maid, station, order, nav);
        switch (res) {
            case CONTINUE -> {}
            case NEED_TEMP_DEPOSIT -> {
                data.setTempDepositing(true);
                maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
                maid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                    Component.translatable("bubble.biocomputer_maid_bridge.temp_depositing")
                ));
            }
            case DONE -> completeMaidTaskWithOptionalDeposit(level, maid, station, data, order,
                Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
            case FAILED -> finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_FAILED,
                Component.translatable("bubble.biocomputer_maid_bridge.tool_broken"));
        }
    }

    private void tickTerraform(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data, StationTaskOrder order, boolean isClear) {
        LumberjackJob.Navigator nav = (pos, dist) -> navigateToPointWithTimeout(level, maid, station, data, pos, dist);
        TerraformJob.StepResult res = isClear
            ? terraformJob.tickClear(level, maid, station, order, nav)
            : terraformJob.tickFill(level, maid, station, order, nav);
        switch (res) {
            case CONTINUE -> {}
            case NEED_TEMP_DEPOSIT -> {
                data.setTempDepositing(true);
                maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
                maid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                    Component.translatable("bubble.biocomputer_maid_bridge.temp_depositing")
                ));
            }
            case DONE -> {
                if (isClear) {
                    completeMaidTaskWithOptionalDeposit(level, maid, station, data, order,
                        Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
                } else {
                    finishOrder(level, maid, data, Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
                }
            }
            case FAILED -> finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_FAILED,
                Component.translatable("bubble.biocomputer_maid_bridge.tool_broken"));
        }
    }

    private void tickBlockInteract(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data, StationTaskOrder order) {
        LumberjackJob.Navigator nav = (pos, dist) -> navigateToPointWithTimeout(level, maid, station, data, pos, dist);
        BlockInteractJob.StepResult res = blockInteractJob.tick(level, maid, station, order, nav);
        switch (res) {
            case CONTINUE -> {}
            case DONE -> finishOrder(level, maid, data, Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
            case FAILED -> finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_FAILED,
                Component.translatable("bubble.biocomputer_maid_bridge.tool_broken"));
        }
    }

    private void tickCourierSort(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data, StationTaskOrder order) {
        LumberjackJob.Navigator nav = (pos, dist) -> navigateToPointWithTimeout(level, maid, station, data, pos, dist);
        CourierSortJob.StepResult res = courierSortJob.tick(level, maid, station, order, nav);
        switch (res) {
            case CONTINUE -> {}
            case DONE -> finishOrder(level, maid, data, Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
            case FAILED -> finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_FAILED,
                Component.translatable("bubble.biocomputer_maid_bridge.no_io_configured"));
        }
    }

    // ==================== 待命回座 ====================

    private void returnToSeatAndWait(ServerLevel level, EntityMaid maid, MaidTerminalData data) {
        BlockPos seatPos = data.getSeatPos();
        if (seatPos == null || !level.isLoaded(seatPos)) return;
        if (!MaidRestStationBlockEntity.isCreateOriginalSeat(level, seatPos)) return;

        // 已经坐在自己的坐垫上了，安稳待命
        if (isSittingOnBoundSeat(maid, data)) {
            returnStuckTicks = 0;
            lastReturnProgressPos = null;
            return;
        }
        if (maid.isPassenger()) {
            maid.stopRiding();
        }

        double distSqr = maid.distanceToSqr(seatPos.getX() + 0.5, seatPos.getY() + 0.3, seatPos.getZ() + 0.5);
        if (distSqr <= SEAT_SIT_DIST_SQR) {
            returnStuckTicks = 0;
            lastReturnProgressPos = null;
            maid.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
            maid.getNavigation().stop();
            maid.getSchedulePos().setWorkPos(seatPos);
            maid.restrictTo(seatPos, 32);
            if (!SeatBlock.isSeatOccupied(level, seatPos)) {
                SeatBlock.sitDown(level, seatPos, maid);
            }
        } else if (maid.tickCount % 10 == 0) {
            // 返航途中动态更新 workPos 为当前脚步或坐垫，避免超距被 SchedulePos.tick 紫粒子强行瞬移
            BlockPos anchor = distSqr <= 144.0 ? seatPos : maid.blockPosition();
            maid.getSchedulePos().setWorkPos(anchor);
            maid.restrictTo(anchor, 32);

            Vec3 cur = maid.position();
            boolean madeProgress = lastReturnProgressPos != null && cur.distanceToSqr(lastReturnProgressPos) >= 0.16;
            lastReturnProgressPos = cur;

            if (madeProgress) {
                returnStuckTicks = 0;
            } else {
                Path path = maid.getNavigation().createPath(seatPos, 1);
                boolean unreachable = (path == null || !path.canReach());
                // 原地无位移且寻路不可达时更快触发传送（约 2~3 秒），普通卡地形约 3~5 秒传送回坐垫
                returnStuckTicks += unreachable ? 20 : 10;
            }

            if (returnStuckTicks >= RETURN_TELEPORT_STUCK_TICKS) {
                teleportBackToSeat(level, maid, seatPos);
                returnStuckTicks = 0;
                lastReturnProgressPos = null;
                return;
            }

            walkToward(maid, seatPos, 0.65F, 1);
        }
    }

    private static void teleportBackToSeat(ServerLevel level, EntityMaid maid, BlockPos seatPos) {
        level.sendParticles(ParticleTypes.PORTAL, maid.getX(), maid.getY() + 0.8, maid.getZ(), 10, 0.3, 0.4, 0.3, 0.05);
        maid.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
        maid.getNavigation().stop();
        maid.setDeltaMovement(Vec3.ZERO);
        maid.teleportTo(seatPos.getX() + 0.5, seatPos.getY() + 0.5, seatPos.getZ() + 0.5);
        maid.getSchedulePos().setWorkPos(seatPos);
        maid.restrictTo(seatPos, 32);
        if (!SeatBlock.isSeatOccupied(level, seatPos)) {
            SeatBlock.sitDown(level, seatPos, maid);
        }
        level.sendParticles(ParticleTypes.PORTAL, seatPos.getX() + 0.5, seatPos.getY() + 0.8, seatPos.getZ() + 0.5, 10, 0.3, 0.4, 0.3, 0.05);
        level.playSound(null, seatPos, SoundEvents.ENDERMAN_TELEPORT, SoundSource.NEUTRAL, 0.45F, 1.25F);
    }

    private static void walkToward(EntityMaid maid, BlockPos target, float speed, int closeEnough) {
        BehaviorUtils.setWalkAndLookTargetMemories(maid, target, speed, closeEnough);
        maid.getNavigation().moveTo(target.getX() + 0.5, target.getY() + 0.2, target.getZ() + 0.5, speed);
    }

    /**
     * 安全脱离机械动力坐垫：
     * Create 的 SeatBlock.updateEntityAfterFallOn 会把落回坐垫上的非玩家生物重新吸回座位，
     * 因此下座时必须销毁旧 SeatEntity、解除坐姿，并让女仆直接跨出到周围 1~2 格的非坐垫安全空地上。
     */
    public static void dismountFromSeat(ServerLevel level, EntityMaid maid, @Nullable BlockPos seatPos, @Nullable BlockPos towardPos) {
        Entity vehicle = maid.getVehicle();
        BlockPos origin = seatPos != null ? seatPos : (vehicle != null ? vehicle.blockPosition() : maid.blockPosition());

        if (maid.isPassenger()) {
            maid.stopRiding();
        }
        if (vehicle instanceof SeatEntity) {
            vehicle.discard();
        }
        maid.setInSittingPose(false);
        maid.setOrderedToSit(false);

        BlockPos safePos = findSafeDismountPos(level, origin, towardPos);
        if (safePos != null) {
            maid.moveTo(safePos.getX() + 0.5, safePos.getY() + 0.05, safePos.getZ() + 0.5, maid.getYRot(), maid.getXRot());
            maid.setDeltaMovement(Vec3.ZERO);
        }
    }

    @Nullable
    private static BlockPos findSafeDismountPos(ServerLevel level, BlockPos origin, @Nullable BlockPos towardPos) {
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int r = 1; r <= 3; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    for (int dy = 0; dy <= 1; dy++) {
                        BlockPos cand = origin.offset(dx, dy, dz);
                        if (!isSafeStandableNonSeat(level, cand)) continue;
                        double score = r * 4.0 + (dy * 1.5);
                        if (towardPos != null) {
                            score += Math.sqrt(cand.distSqr(towardPos)) * 0.25;
                        }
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

    private static boolean isSafeStandableNonSeat(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return false;
        var feetState = level.getBlockState(pos);
        var headState = level.getBlockState(pos.above());
        var floorState = level.getBlockState(pos.below());
        if (feetState.getBlock() instanceof SeatBlock) return false;
        if (floorState.getBlock() instanceof SeatBlock) return false;
        if (!feetState.getCollisionShape(level, pos).isEmpty()) return false;
        if (!headState.getCollisionShape(level, pos.above()).isEmpty()) return false;
        return !floorState.getCollisionShape(level, pos.below()).isEmpty();
    }

    private static boolean isSittingOnBoundSeat(EntityMaid maid, MaidTerminalData data) {
        if (!maid.isPassenger() || data.getSeatPos() == null) return false;
        BlockPos vehPos = maid.getVehicle() != null ? maid.getVehicle().blockPosition() : maid.blockPosition();
        return vehPos.distManhattan(data.getSeatPos()) <= 1;
    }

    // ==================== 主动卸货 / 取货 / 移动 ====================

    private void tickDirectIO(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data, StationTaskOrder order, boolean isDeposit) {
        List<WirelessIORouter.MatchedIO> ios = WirelessIORouter.resolveWirelessIOs(station, isDeposit, order.ioTag());
        if (ios.isEmpty()) {
            if (isDeposit) {
                triggerFullBackpackAlert(level, maid, station, data);
            } else {
                finishOrder(level, maid, data, Component.translatable("bubble.biocomputer_maid_bridge.no_io_configured"));
            }
            return;
        }

        BlockPos targetPoint = ios.getFirst().navigationTarget(station.getBlockPos());
        if (navigateToPointWithTimeout(level, maid, station, data, targetPoint, 3.8)) {
            int moved = isDeposit
                ? WirelessIORouter.depositByStationIO(level, station, maid, order.ioTag(), order.sourceComputerKey())
                : WirelessIORouter.withdrawByStationIO(level, station, maid, order.ioTag(), order.sourceComputerKey());
            String key = isDeposit ? "bubble.biocomputer_maid_bridge.deposited" : "bubble.biocomputer_maid_bridge.withdrawn";
            finishOrder(level, maid, data, Component.translatable(key, moved));
        }
    }

    private void tickTempOrPostDeposit(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data, StationTaskOrder order, long gameTime) {
        stopAllDelegates(level, maid, gameTime);
        boolean isPostTask = data.isPostTaskDepositing();
        List<WirelessIORouter.MatchedIO> ios = WirelessIORouter.resolveWirelessIOs(station, true, order.ioTag());
        if (ios.isEmpty()) {
            if (isPostTask) {
                finishOrder(level, maid, data, Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
            } else {
                triggerFullBackpackAlert(level, maid, station, data);
            }
            return;
        }
        BlockPos targetPoint = ios.getFirst().navigationTarget(station.getBlockPos());
        if (navigateToPointWithTimeout(level, maid, station, data, targetPoint, 3.8)) {
            int moved = WirelessIORouter.depositByStationIO(level, station, maid, order.ioTag(), order.sourceComputerKey());
            if (isPostTask) {
                Component msg = moved > 0
                    ? Component.translatable("bubble.biocomputer_maid_bridge.deposited", moved)
                    : Component.translatable("bubble.biocomputer_maid_bridge.order_done");
                finishOrder(level, maid, data, msg);
                return;
            }
            // 中途满包插单卸货：若一件都没卸出且依然满包，才判定无法腾空并触发满包告警
            if (moved <= 0 && WirelessIORouter.isMaidBackpackFull(maid)) {
                triggerFullBackpackAlert(level, maid, station, data);
                return;
            }
            data.setTempDepositing(false);
            data.setPathStuckTicks(0);
            arrivedAtWorkArea = false;
            looseDropChaseTicks = 0;
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
            maid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                Component.translatable("bubble.biocomputer_maid_bridge.temp_deposit_done")
            ));
        }
    }

    private void tickMoveTo(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data, StationTaskOrder order, long gameTime) {
        if (moveArriveTick < 0) {
            if (navigateToPointWithTimeout(level, maid, station, data, order.targetPos(), 2.5)) {
                moveArriveTick = gameTime;
                maid.getNavigation().stop();
            }
        } else {
            long stayTicks = Math.max(20L, order.durationSeconds() * 20L);
            if (gameTime - moveArriveTick >= stayTicks) {
                finishOrder(level, maid, data, Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
            }
        }
    }

    // ==================== 委派执行内置与第三方车万女仆任务 ====================

    private void tickDelegateMaidTask(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data, StationTaskOrder order, long gameTime) {
        Optional<MaidBridgeTaskRegistry.TaskSpec> specOpt = MaidBridgeTaskRegistry.resolve(order.modeKey(), order.externalTaskId());
        if (specOpt.isEmpty()) {
            finishOrder(level, maid, data, Component.translatable("bubble.biocomputer_maid_bridge.unknown_task"));
            return;
        }
        MaidBridgeTaskRegistry.TaskSpec spec = specOpt.get();
        Optional<IMaidTask> maidTaskOpt = MaidBridgeTaskRegistry.resolveMaidTask(spec);
        if (maidTaskOpt.isEmpty()) {
            finishOrder(level, maid, data, Component.translatable("bubble.biocomputer_maid_bridge.unknown_task"));
            return;
        }
        IMaidTask targetTask = maidTaskOpt.get();

        // 1. 阶段一：真正赶赴目标作业区中心附近（收紧到 2.5 格内，确保走进羊圈/农田视野，不站在 6 格开外发呆）
        int workRadius = Math.max(3, order.radius());
        if (!arrivedAtWorkArea) {
            if (!navigateToPointWithTimeout(level, maid, station, data, order.targetPos(), 2.5)) {
                return;
            }
            arrivedAtWorkArea = true;
            data.setPathStuckTicks(0);
            // 确保把目标任务所需工具从背包装备到主手（例如剪刀、火把、鱼竿）
            targetTask.onFunctionCallSwitch(maid);
            // 同时把 SchedulePos.workPos 和 restrictTo 锚定到作业区中心，防止 SchedulePos.tick 每 40 tick 把限制改回坐垫
            maid.getSchedulePos().setWorkPos(order.targetPos());
            maid.restrictTo(order.targetPos(), workRadius);
            ensureDelegatesLoaded(maid, targetTask);
        } else {
            if (maid.tickCount % 20 == 0) {
                maid.getSchedulePos().setWorkPos(order.targetPos());
                maid.restrictTo(order.targetPos(), workRadius);
            }
            ensureDelegatesLoaded(maid, targetTask);
        }

        // 2. 满包检测（每 15 tick 一次）
        if (maid.tickCount % 15 == 0 && WirelessIORouter.isMaidBackpackFull(maid)) {
            List<WirelessIORouter.MatchedIO> depositIOs = WirelessIORouter.resolveWirelessIOs(station, true, order.ioTag());
            if (!depositIOs.isEmpty()) {
                // 有可用卸货隙间 -> 临时插入卸货任务，卸完后自动回现场继续干
                data.setTempDepositing(true);
                data.setPathStuckTicks(0);
                maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
                stopAllDelegates(level, maid, gameTime);
                maid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                    Component.translatable("bubble.biocomputer_maid_bridge.temp_depositing")
                ));
                return;
            } else {
                // 没有设定卸货点 -> 冒泡“背包装满啦”、回座并触发休息站布谷鸟/跑屏/比较器告警
                triggerFullBackpackAlert(level, maid, station, data);
                return;
            }
        }

        // 3. 持续型任务结束条件检查：持续秒数 / 工具耐久归零损坏
        if (order.durationSeconds() > 0) {
            long elapsed = gameTime - data.getOrderStartTick();
            if (elapsed >= order.durationSeconds() * 20L) {
                completeMaidTaskWithOptionalDeposit(level, maid, station, data, order, Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
                return;
            }
        }

        if (spec.completionKind() == MaidBridgeTaskRegistry.CompletionKind.CONTINUOUS) {
            if ((spec.requiresMainHandTool() || data.hadMainHandToolAtStart()) && maid.getMainHandItem().isEmpty()) {
                // 尝试从背包自动补充同类可损坏工具，实在没有则判定无法继续执行并自动回座
                if (!tryRefillToolFromBackpack(maid)) {
                    completeMaidTaskWithOptionalDeposit(level, maid, station, data, order, Component.translatable("bubble.biocomputer_maid_bridge.tool_broken"));
                    return;
                }
            }
        }

        // 4. 驱动目标 IMaidTask 的全部原生 Brain Behaviors
        //    注意：MaidCheckRateTask 每隔 12~23 tick 无论有无目标都会在 tryStart 返回 true，
        //    因此必须对比前后是否真的产生了实际动作（新 WALK_TARGET / 物品变动 / 工具耐久变动 / 持续 RUNNING），
        //    绝不能因为空转冷却把 5 秒完工计时器清零！
        boolean hadWalkBefore = maid.getBrain().hasMemoryValue(MemoryModuleType.WALK_TARGET);
        int invCountBefore = countMaidBackpackItems(maid);
        int toolDmgBefore = maid.getMainHandItem().getDamageValue();

        boolean anyBehaviorRunning = false;
        for (BehaviorControl<? super EntityMaid> ctrl : delegateBehaviors) {
            if (ctrl.getStatus() == Behavior.Status.STOPPED) {
                ctrl.tryStart(level, maid, gameTime);
            }
            if (ctrl.getStatus() == Behavior.Status.RUNNING) {
                ctrl.tickOrStop(level, maid, gameTime);
                if (ctrl.getStatus() == Behavior.Status.RUNNING) {
                    anyBehaviorRunning = true;
                }
            }
        }

        boolean hasWalkAfter = maid.getBrain().hasMemoryValue(MemoryModuleType.WALK_TARGET);
        int invCountAfter = countMaidBackpackItems(maid);
        int toolDmgAfter = maid.getMainHandItem().getDamageValue();
        boolean performedRealAction = anyBehaviorRunning
            || (!hadWalkBefore && hasWalkAfter)
            || (invCountAfter != invCountBefore)
            || (toolDmgAfter != toolDmgBefore);

        // 5. 有事可干型任务完工判定：连续 5 秒（idleTimeoutTicks = 100）无实际工作且无可达待捡掉落物 -> 自动顺路卸货并回座
        if (spec.completionKind() == MaidBridgeTaskRegistry.CompletionKind.WORK_UNTIL_IDLE) {
            boolean activelyMoving = hasWalkAfter || !maid.getNavigation().isDone();
            boolean customHasWork = spec.customHasWorkCheck() != null
                && spec.customHasWorkCheck().test(maid, new MaidBridgeTaskRegistry.WorkArea(order.targetPos(), workRadius));

            // 剪羊毛主动兜底：若作业区内仍有可剪羊但女仆未选中（比如被墙挡视野），主动引导她靠近未剪羊
            boolean guidedToWork = false;
            if (!performedRealAction && !activelyMoving && "shears".equals(spec.alias())) {
                LivingEntity nextSheep = findNearestShearableInArea(level, maid, order.targetPos(), workRadius);
                if (nextSheep != null) {
                    guidedToWork = true;
                    if (maid.tickCount % 10 == 0) {
                        BehaviorUtils.setWalkAndLookTargetMemories(maid, nextSheep, 0.65F, 1);
                    }
                }
            }

            // 掉落物清扫收尾（最多追 6 秒防墙外不可达掉落物造成死等）
            boolean chasingReachableDrop = false;
            if (!performedRealAction && !guidedToWork && !WirelessIORouter.isMaidBackpackFull(maid)) {
                ItemEntity drop = findNearestPickupItemInArea(level, order.targetPos(), workRadius + 1);
                if (drop != null) {
                    if (lastDropCheckInvCount != invCountAfter) {
                        lastDropCheckInvCount = invCountAfter;
                        looseDropChaseTicks = 0;
                    }
                    if (looseDropChaseTicks < 120) {
                        chasingReachableDrop = true;
                        looseDropChaseTicks++;
                        if (!activelyMoving && maid.tickCount % 8 == 0) {
                            BehaviorUtils.setWalkAndLookTargetMemories(maid, drop, 0.68F, 0);
                        }
                    }
                } else {
                    looseDropChaseTicks = 0;
                }
            } else {
                looseDropChaseTicks = 0;
            }

            if (performedRealAction || customHasWork || activelyMoving || guidedToWork || chasingReachableDrop) {
                data.setIdleWorkTicks(0);
            } else {
                data.incrementIdleWorkTicks(1);
                if (data.getIdleWorkTicks() >= spec.idleTimeoutTicks()) {
                    completeMaidTaskWithOptionalDeposit(level, maid, station, data, order, Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
                }
            }
        }
    }

    /**
     * 采集/作业任务正常完工时：若休息站配置了匹配卸货隙间且女仆身上有可卸战利品，
     * 自动先顺路去隙间箱卸一次货再回坐垫；否则直接回坐垫待命。
     */
    private void completeMaidTaskWithOptionalDeposit(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        MaidTerminalData data,
        StationTaskOrder order,
        Component fallbackDoneMsg
    ) {
        if (WirelessIORouter.hasDepositableItem(level, station, maid, order.ioTag())) {
            stopAllDelegates(level, maid, level.getGameTime());
            data.setPostTaskDepositing(true);
            data.setPathStuckTicks(0);
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
            maid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                Component.translatable("bubble.biocomputer_maid_bridge.post_depositing")
            ));
            return;
        }
        finishOrder(level, maid, data, fallbackDoneMsg);
    }

    private static int countMaidBackpackItems(EntityMaid maid) {
        IItemHandler bp = maid.getAvailableBackpackInv();
        int total = 0;
        for (int i = 0; i < bp.getSlots(); i++) {
            ItemStack st = bp.getStackInSlot(i);
            if (!st.isEmpty()) total += st.getCount();
        }
        return total;
    }

    @Nullable
    private static LivingEntity findNearestShearableInArea(ServerLevel level, EntityMaid maid, BlockPos center, int radius) {
        ItemStack mainHand = maid.getMainHandItem();
        if (!(mainHand.getItem() instanceof ShearsItem)) return null;
        AABB box = new AABB(center).inflate(radius, 3, radius);
        List<LivingEntity> list = level.getEntitiesOfClass(LivingEntity.class, box, e ->
            e.isAlive() && e instanceof IShearable sh && sh.isShearable(null, mainHand, level, e.blockPosition())
        );
        LivingEntity best = null;
        double bestDist = Double.MAX_VALUE;
        for (LivingEntity e : list) {
            double d = e.distanceToSqr(maid);
            if (d < bestDist) {
                bestDist = d;
                best = e;
            }
        }
        return best;
    }

    @Nullable
    private static ItemEntity findNearestPickupItemInArea(ServerLevel level, BlockPos center, int radius) {
        AABB box = new AABB(center).inflate(radius, 3, radius);
        List<ItemEntity> drops = level.getEntitiesOfClass(ItemEntity.class, box, e ->
            e.isAlive() && !e.hasPickUpDelay() && !e.getItem().isEmpty()
        );
        return drops.isEmpty() ? null : drops.getFirst();
    }

    private void ensureDelegatesLoaded(EntityMaid maid, IMaidTask targetTask) {
        if (activeDelegateTask == targetTask && !delegateBehaviors.isEmpty()) return;
        delegateBehaviors.clear();
        activeDelegateTask = targetTask;
        List<Pair<Integer, BehaviorControl<? super EntityMaid>>> pairs = targetTask.createBrainTasks(maid);
        if (pairs != null) {
            for (Pair<Integer, BehaviorControl<? super EntityMaid>> p : pairs) {
                if (p.getSecond() != null) {
                    delegateBehaviors.add(p.getSecond());
                }
            }
        }
    }

    private void stopAllDelegates(ServerLevel level, EntityMaid maid, long gameTime) {
        for (BehaviorControl<? super EntityMaid> ctrl : delegateBehaviors) {
            if (ctrl.getStatus() == Behavior.Status.RUNNING) {
                ctrl.doStop(level, maid, gameTime);
            }
        }
        delegateBehaviors.clear();
        activeDelegateTask = null;
    }

    private boolean tryRefillToolFromBackpack(EntityMaid maid) {
        IItemHandler bp = maid.getAvailableBackpackInv();
        for (int i = 0; i < bp.getSlots(); i++) {
            ItemStack st = bp.getStackInSlot(i);
            if (!st.isEmpty() && st.isDamageableItem()) {
                ItemStack pulled = bp.extractItem(i, 1, false);
                if (!pulled.isEmpty()) {
                    maid.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND, pulled);
                    return true;
                }
            }
        }
        return false;
    }

    // ==================== 寻路超时（25秒）与告警触发 ====================

    /**
     * 走向目标点；到达返回 true；若连续 25 秒受阻无法抵达，不瞬移、放弃指令并触发 UNREACHABLE 告警。
     */
    private boolean navigateToPointWithTimeout(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data, BlockPos target, double arriveDist) {
        double distSqr = maid.distanceToSqr(target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5);
        if (distSqr <= arriveDist * arriveDist) {
            maid.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
            lastProgressPos = null;
            data.setPathStuckTicks(0);
            return true;
        }

        if (maid.tickCount % 10 == 0) {
            // 赶路途中把 SchedulePos.workPos 紧贴女仆当前脚步，彻底避免 SchedulePos.tick 每 40 刻把她拉回或紫粒子传送回去！
            maid.getSchedulePos().setWorkPos(maid.blockPosition());
            maid.restrictTo(maid.blockPosition(), 32);
            walkToward(maid, target, 0.72F, Math.max(1, (int) Math.floor(arriveDist - 0.5)));
        }

        // 每 10 tick 检查一次位移进展
        if (maid.tickCount % 10 == 0) {
            Vec3 cur = maid.position();
            if (lastProgressPos != null && cur.distanceToSqr(lastProgressPos) < 0.12) {
                data.incrementPathStuckTicks(10);
            } else {
                data.setPathStuckTicks(0);
            }
            lastProgressPos = cur;

            if (data.getPathStuckTicks() >= PATH_TIMEOUT_TICKS) {
                // 不瞬移，放弃当前指令并通知休息站发出布谷鸟音 + 比较器信号 + 跑屏告警
                station.setAlertState(level, AlertState.UNREACHABLE, maid.getDisplayName().getString());
                finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_FAILED, Component.translatable("bubble.biocomputer_maid_bridge.unreachable"));
                return false;
            }
        }
        return false;
    }

    private void triggerFullBackpackAlert(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data) {
        StationTaskOrder oldOrder = data.getActiveOrder();
        if (oldOrder != null) {
            SchematicBuildManager.releaseMaidClaims(oldOrder.jobId(), maid.getUUID());
            OrderTracker.markWorkerDone(oldOrder.batchId(), OrderTracker.STATUS_FAILED);
        }
        resetHiddenJobs();
        activeOrderToken = null;
        stopAllDelegates(level, maid, level.getGameTime());
        data.clearOrder();
        data.setAwaitingFullClear(true);
        if (data.getSeatPos() != null) {
            // 刚结束任务时先以当前位置作为临时锚点走回坐垫，靠近坐垫后再切回坐垫，避免远距离完工瞬间被紫粒子传送
            BlockPos seat = data.getSeatPos();
            BlockPos anchor = maid.blockPosition().distSqr(seat) <= 144.0 ? seat : maid.blockPosition();
            maid.getSchedulePos().setWorkPos(anchor);
            maid.restrictTo(anchor, 32);
        }
        maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
        maid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
            Component.translatable("bubble.biocomputer_maid_bridge.backpack_full")
        ));
        station.setAlertState(level, AlertState.FULL, maid.getDisplayName().getString());
    }

    private void finishOrder(ServerLevel level, EntityMaid maid, MaidTerminalData data, @Nullable Component bubble) {
        finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_DONE, bubble);
    }

    private void finishOrderWithOutcome(ServerLevel level, EntityMaid maid, MaidTerminalData data, String outcome, @Nullable Component bubble) {
        StationTaskOrder oldOrder = data.getActiveOrder();
        if (oldOrder != null) {
            SchematicBuildManager.releaseMaidClaims(oldOrder.jobId(), maid.getUUID());
            OrderTracker.markWorkerDone(oldOrder.batchId(), outcome);
        }
        resetHiddenJobs();
        activeOrderToken = null;
        stopAllDelegates(level, maid, level.getGameTime());
        data.clearOrder();
        arrivedAtWorkArea = false;
        moveArriveTick = -1L;
        lastProgressPos = null;
        lastReturnProgressPos = null;
        returnStuckTicks = 0;
        looseDropChaseTicks = 0;
        lastDropCheckInvCount = -1;
        if (data.getSeatPos() != null) {
            // 刚结束任务时先以当前位置作为临时锚点走回坐垫，靠近坐垫后再切回坐垫，避免远距离完工瞬间被紫粒子传送
            BlockPos seat = data.getSeatPos();
            BlockPos anchor = maid.blockPosition().distSqr(seat) <= 144.0 ? seat : maid.blockPosition();
            maid.getSchedulePos().setWorkPos(anchor);
            maid.restrictTo(anchor, 32);
        }
        maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
        if (bubble != null) {
            maid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(bubble));
        }
    }

    private void resetHiddenJobs() {
        lumberjackJob.reset();
        terraformJob.reset();
        blockInteractJob.reset();
        courierSortJob.reset();
    }

    private static String buildOrderToken(StationTaskOrder order, long startTick) {
        return (order.batchId() != null ? order.batchId().toString() : "none")
            + ":" + order.createdGameTime()
            + ":" + startTick
            + ":" + order.kind().name();
    }

    @Nullable
    private static MaidRestStationBlockEntity getBoundStation(ServerLevel level, MaidTerminalData data) {
        BlockPos sp = data.getStationPos();
        if (sp == null || !level.isLoaded(sp)) return null;
        return level.getBlockEntity(sp) instanceof MaidRestStationBlockEntity be ? be : null;
    }
}
