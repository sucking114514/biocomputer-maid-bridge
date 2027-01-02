package com.lingsan1225.maiddispatch.maid;

import com.lingsan1225.maiddispatch.api.MaidBridgeTaskRegistry;
import com.lingsan1225.maiddispatch.block.AlertState;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.compat.create.CreateCompat;
import com.lingsan1225.maiddispatch.data.MaidTerminalData;
import com.lingsan1225.maiddispatch.data.OrderTracker;
import com.lingsan1225.maiddispatch.data.StationRegistryData;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.maid.jobs.AreaUtilityJobs;
import com.lingsan1225.maiddispatch.maid.jobs.BlockInteractJob;
import com.lingsan1225.maiddispatch.maid.jobs.ChunkMiningJob;
import com.lingsan1225.maiddispatch.maid.jobs.CourierSortJob;
import com.lingsan1225.maiddispatch.maid.jobs.FactoryProduceJob;
import com.lingsan1225.maiddispatch.maid.jobs.FunctionalStationJobs;
import com.lingsan1225.maiddispatch.maid.jobs.HiddenJobSupport;
import com.lingsan1225.maiddispatch.maid.jobs.LumberjackJob;
import com.lingsan1225.maiddispatch.maid.jobs.TerraformJob;
import com.lingsan1225.maiddispatch.phone.PhoneWishData;
import com.lingsan1225.maiddispatch.phone.StationMessages;
import com.lingsan1225.maiddispatch.phone.StationNames;
import com.github.tartaricacid.touhoulittlemaid.api.task.IMaidTask;
import com.github.tartaricacid.touhoulittlemaid.api.task.IRangedAttackTask;
import com.github.tartaricacid.touhoulittlemaid.entity.chatbubble.implement.TextChatBubbleData;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.init.InitEntities;
import com.mojang.datafixers.util.Pair;
import com.mojang.logging.LogUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.BehaviorUtils;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.schedule.Activity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ShearsItem;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.IShearable;
import net.neoforged.neoforge.items.IItemHandler;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;

/**
 * 女仆「能工智人终端」核心 Brain 行为状态机：
 * 1. 非工作时间（Activity != WORK）完全交还给原版女仆日程自由游玩/休息/睡觉；
 * 2. 工作时间未绑定时，自动寻找附近 32 格内有空坐垫的女仆休息站入座入队；
 * 3. 工作时间无指令时，回到专属机械动力坐垫坐下待命；
 * 4. 接到休息站派单后起身出发，委派执行对应原生或第三方 IMaidTask 的全部 Brain Behaviors；
 * 5. 支持连续 5s 无目标完工、持续 N 秒/工具损毁/召回结束、满包临时插单卸货或报警、25s 寻路超时告警。
 */
public class TerminalBehavior extends Behavior<EntityMaid> {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int PATH_TIMEOUT_TICKS = 500; // 25 秒寻路超时
    private static final int RETURN_TELEPORT_STUCK_TICKS = 50; // 返座 2.5 秒未能拉近距坐垫距离时保底传送上座
    private static final double SEAT_SIT_DIST_SQR = 3.0 * 3.0;
    private static final int COMBAT_LEASH_RADIUS = 24;
    private static final int MELEE_COMBAT_LEASH_RADIUS = 18;
    private static final double COMBAT_LEASH_RETURN_MARGIN = 3.0;
    private static final double GUN_MIN_KEEP_DISTANCE = 8.0;
    private static final double GUN_IDEAL_KEEP_DISTANCE = 12.0;
    private static final double GUN_MAX_KEEP_DISTANCE = 24.0;
    private static final double EMERGENCY_BACKPEDAL_DISTANCE = 4.0;
    private static final int LOS_BLOCKED_DROP_TARGET_TICKS = 80;
    private static final boolean DEBUG_COMBAT_MOVE = Boolean.getBoolean("maiddispatch.debug.combat_move");

    private record KeepDistanceBand(double min, double ideal, double max) {}

    /**
     * true 表示挂载在 RIDE_WORK（坐垫骑乘态）上的守卫实例：
     * 骑乘态绝不执行任何工种/配货逻辑，收到任务只负责安全脱座并交由地面 WORK 实例执行，
     * 彻底根除 RIDE_WORK 与 WORK 两个实例各跑一次 CourierSortJob 导致的双倍取货与满包死锁。
     */
    private final boolean rideOnly;

    @Nullable
    private IMaidTask activeDelegateTask;
    private boolean activeDelegateSuppressRangedMove = false;
    private int activeDelegateSkippedMoveCount = 0;
    private final List<BehaviorControl<? super EntityMaid>> delegateBehaviors = new ArrayList<>();
    private boolean combatKitingActive = false;
    private int combatStrafeDir = 0;
    private long strafeChangeTick = 0L;
    private long lastCombatMoveTick = Long.MIN_VALUE;
    private long lastAllySeparationTick = Long.MIN_VALUE;
    private long combatNavFallbackUntilTick = 0L;
    private int combatLosBlockedTicks = 0;
    @Nullable
    private String loggedCombatProfileKey;
    @Nullable
    private Vec3 lastProgressPos;
    @Nullable
    private BlockPos lastNavTarget;
    @Nullable
    private Vec3 lastReturnProgressPos;
    private double bestReturnDistSqr = Double.MAX_VALUE;
    private int returnStuckTicks = 0;
    private long moveArriveTick = -1L;
    private boolean arrivedAtWorkArea = false;
    private int looseDropChaseTicks = 0;
    private int lastDropCheckInvCount = -1;
    private int warpReturnWaitTicks = 0;
    private long lastStationTicketRefreshTick = Long.MIN_VALUE;
    private long nextArmoryReturnRetryTick = 0L;
    private int armoryReturnFailStreak = 0;
    @Nullable
    private String activeOrderToken;

    // v2.0 隐藏工程工种 + v2.1 M3 工坊/基地杂活每女仆实例（仅地面 WORK 实例使用）
    private final LumberjackJob lumberjackJob = new LumberjackJob();
    private final TerraformJob terraformJob = new TerraformJob();
    private final BlockInteractJob blockInteractJob = new BlockInteractJob();
    private final CourierSortJob courierSortJob = new CourierSortJob();
    private final FunctionalStationJobs functionalStationJobs = new FunctionalStationJobs();
    private final FactoryProduceJob factoryProduceJob = new FactoryProduceJob();
    private final AreaUtilityJobs areaUtilityJobs = new AreaUtilityJobs();
    private final ChunkMiningJob chunkMiningJob = new ChunkMiningJob();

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

        // 1. 严格遵循女仆作息日程表：非工作时间不受休息站管制，释放自由活动/睡觉（武装支援期间紧急待命不中途睡着）
        if (maid.getScheduleDetail() != Activity.WORK && !data.isInCombatSupport()) {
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
                            Component.translatable("bubble.biocomputer_maid_bridge.bound_station", StationNames.displayComponent(station.getStationName()))
                        ));
                    }
                }
            }
            return;
        }

        // 获取绑定的休息站实体（日常只读已加载区块，避免每 tick 同步 getChunk 导致远程区块反复加载/卸载抖动；
        // 仅在缺失引用且超过冷却间隔时允许一次短时按需加载，若加载后确认休息站已拆除则立刻安全解绑）
        MaidRestStationBlockEntity resolvedStation = getBoundStation(level, data, false);
        if (data.hasActiveOrder()) {
            // P1 #1：作业中女仆的绑定老家站点维持自过期短周期区块票据（TicketType.PORTAL 300 tick 自动过期，零泄漏），
            // 防止长距离/跨维度作业因老家区块卸载导致 station == null 误中断任务
            ServerLevel stationLevel = StationWarpHelper.resolveLevel(level.getServer(), data.getStationDimension());
            BlockPos stPos = data.getStationPos();
            if (stationLevel != null && stPos != null
                && (resolvedStation == null || (gameTime - lastStationTicketRefreshTick) >= 200L)) {
                lastStationTicketRefreshTick = gameTime;
                stationLevel.getChunkSource().addRegionTicket(
                    net.minecraft.server.level.TicketType.PORTAL,
                    new net.minecraft.world.level.ChunkPos(stPos),
                    1,
                    stPos
                );
                if (resolvedStation == null) {
                    resolvedStation = getBoundStation(level, data, false);
                }
            }
        }
        if (resolvedStation == null && (gameTime - lastBriefStationLoadTick) >= BRIEF_STATION_LOAD_COOLDOWN_TICKS) {
            lastBriefStationLoadTick = gameTime;
            resolvedStation = getBoundStation(level, data, true);
            if (resolvedStation == null) {
                ServerLevel stationLevel = StationWarpHelper.resolveLevel(level.getServer(), data.getStationDimension());
                BlockPos stPos = data.getStationPos();
                if (stationLevel != null && stPos != null && stationLevel.isLoaded(stPos)) {
                    // 老家区块已加载但休息站方块已不存在 -> 还原暂存原装备并安全解绑，杜绝永久重复加载空区块
                    StationTaskOrder oldOrder = data.getActiveOrder();
                    if (oldOrder != null) {
                        OrderTracker.markWorkerDone(oldOrder.batchId(), OrderTracker.STATUS_RECALLED);
                        if (oldOrder.jobId() != null) {
                            CreateCompat.releaseSchematicClaims(oldOrder.jobId(), maid.getUUID());
                        }
                    }
                    if (data.hasLoanedArmoryGear() || data.hasStashedOriginalGear()) {
                        CombatSupportService.settleArmoryOnUnbind(level, null, maid, data, CombatSupportService.LOSS_REASON_UNBIND);
                    }
                    MaidRestStationBlockEntity.detachMaidToIdle(
                        maid, Component.translatable("bubble.biocomputer_maid_bridge.station_broken")
                    );
                    return;
                }
            }
        }
        final MaidRestStationBlockEntity station = resolvedStation;

        // 3. 当前无在途任务 -> 返回专属机械动力坐垫坐下待命（跨维度或超距时自动隙间跃迁回座）
        if (!data.hasActiveOrder()) {
            if (activeOrderToken != null) {
                resetHiddenJobs();
                activeOrderToken = null;
            }
            stopAllDelegates(level, maid, gameTime);
            arrivedAtWorkArea = false;
            moveArriveTick = -1L;
            if (!rideOnly) {
                returnToSeatAndWait(level, maid, station, data);
            }
            return;
        }

        // 4. 正在执行指令
        StationTaskOrder order = data.getActiveOrder();
        if (order == null) {
            finishOrder(level, maid, data, null);
            return;
        }
        // P1 #1：老家区块暂未加载时保留订单等待重试，绝不误判 STATUS_DONE 提前终止在途任务
        if (station == null) {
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

        // 若处于满包中途临时卸货 或 完工后自动顺路卸货，优先走卸货状态机：
        // 此时女仆可能正位于休息站维度而与任务目标维度不同，绝不能被下方“跨维度出发兜底”弹回任务目标点。
        if (data.isTempDepositing() || data.isPostTaskDepositing()) {
            tickTempOrPostDeposit(level, maid, station, data, order, gameTime);
            return;
        }

        // 跨维度/超远距出发兜底：若当前所在维度 != 任务目标维度（非纯老家仓储与老家工坊指令），自动触发隙间跃迁
        boolean isStationLocalIo = (order.kind() == StationTaskOrder.OrderKind.DEPOSIT
            || order.kind() == StationTaskOrder.OrderKind.WITHDRAW
            || order.kind() == StationTaskOrder.OrderKind.COURIER_SORT
            || order.kind() == StationTaskOrder.OrderKind.WORKBENCH_CRAFT
            || order.kind() == StationTaskOrder.OrderKind.FACTORY_PRODUCE
            || order.kind() == StationTaskOrder.OrderKind.SMART_SMELT
            || order.kind() == StationTaskOrder.OrderKind.STONECUT
            || order.kind() == StationTaskOrder.OrderKind.BREW_POTION
            || order.kind() == StationTaskOrder.OrderKind.GRIND_REPAIR
            || order.kind() == StationTaskOrder.OrderKind.COMPOST);
        if (!isStationLocalIo && order.kind() != StationTaskOrder.OrderKind.COMBAT_SUPPORT
            && !data.isTempDepositing() && !data.isPostTaskDepositing()) {
            ResourceLocation targetDim = order.resolveTargetDimension(data.getStationDimension());
            if (!level.dimension().location().equals(targetDim)) {
                if (station.hasWarpDispatchUpgrade()) {
                    ServerLevel targetLevel = StationWarpHelper.resolveLevel(level.getServer(), targetDim);
                    if (targetLevel != null) {
                        StationWarpHelper.warpMaid(maid, targetLevel, order.targetPos());
                        return;
                    }
                }
                finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_FAILED,
                    Component.translatable("bubble.biocomputer_maid_bridge.need_warp_upgrade"));
                return;
            }
        }

        // 检测是否为新订单（避免召回或外部清单后残留旧隐藏工种状态）
        String orderToken = buildOrderToken(order, data.getOrderStartTick());
        if (!orderToken.equals(activeOrderToken)) {
            resetHiddenJobs();
            resetRangedCombatMovement(maid);
            loggedCombatProfileKey = null;
            activeOrderToken = orderToken;
            arrivedAtWorkArea = false;
            moveArriveTick = -1L;
            lastProgressPos = null;
            lastNavTarget = null;
            lastReturnProgressPos = null;
            bestReturnDistSqr = Double.MAX_VALUE;
            returnStuckTicks = 0;
            looseDropChaseTicks = 0;
            lastDropCheckInvCount = -1;
            warpReturnWaitTicks = 0;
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
            case COMBAT_SUPPORT -> tickCombatSupport(level, maid, station, data, order, gameTime);
            case WORKBENCH_CRAFT -> tickFunctionalJob(level, maid, station, data, order,
                nav -> functionalStationJobs.tickWorkbenchCraft(level, maid, station, order, nav), true);
            case FACTORY_PRODUCE -> tickFactoryProduce(level, maid, station, data, order, orderToken);
            case SMART_SMELT -> tickFunctionalJob(level, maid, station, data, order,
                nav -> functionalStationJobs.tickSmartSmelt(level, maid, station, data, order, orderToken, nav), true);
            case STONECUT -> tickFunctionalJob(level, maid, station, data, order,
                nav -> functionalStationJobs.tickStonecut(level, maid, station, order, nav), true);
            case BREW_POTION -> tickFunctionalJob(level, maid, station, data, order,
                nav -> functionalStationJobs.tickBrewPotion(level, maid, station, order, nav), true);
            case GRIND_REPAIR -> tickFunctionalJob(level, maid, station, data, order,
                nav -> functionalStationJobs.tickGrindOrRepair(level, maid, station, order, nav), true);
            case COMPOST -> tickFunctionalJob(level, maid, station, data, order,
                nav -> functionalStationJobs.tickCompost(level, maid, station, order, nav), true);
            case LIGHT_AREA -> tickAreaUtilityJob(level, maid, station, data, order,
                nav -> areaUtilityJobs.tickLightArea(level, maid, station, order, nav), false);
            case LOOT_SWEEP -> tickAreaUtilityJob(level, maid, station, data, order,
                nav -> areaUtilityJobs.tickLootSweep(level, maid, station, order, nav), true);
            case CHEST_RELOCATE -> tickAreaUtilityJob(level, maid, station, data, order,
                nav -> areaUtilityJobs.tickChestRelocate(level, maid, station, order, nav), true);
            case FARM_SETUP -> tickAreaUtilityJob(level, maid, station, data, order,
                nav -> areaUtilityJobs.tickFarmSetup(level, maid, station, order, nav), false);
            case CHUNK_MINING -> tickChunkMining(level, maid, station, data, order);
        }
    }

    // ==================== v2.0 五大隐藏工种执行路由 ====================

    private void tickBuildSchematic(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data, StationTaskOrder order) {
        LumberjackJob.Navigator nav = (pos, dist) -> navigateToPointWithTimeout(level, maid, station, data, pos, dist);
        int res = CreateCompat.tickMaidSchematicBuilder(level, maid, station, order, nav);
        switch (res) {
            case 0 -> {}
            case 1 -> enterTempDeposit(level, maid, station, data, order);
            case 3 -> completeMaidTaskWithOptionalDeposit(level, maid, station, data, order,
                Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
            default -> finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_FAILED,
                Component.translatable("bubble.biocomputer_maid_bridge.tool_broken"));
        }
    }

    private void tickLumberjack(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data, StationTaskOrder order) {
        LumberjackJob.Navigator nav = (pos, dist) -> navigateToPointWithTimeout(level, maid, station, data, pos, dist);
        LumberjackJob.StepResult res = lumberjackJob.tick(level, maid, station, order, nav);
        switch (res) {
            case CONTINUE -> {}
            case NEED_TEMP_DEPOSIT -> enterTempDeposit(level, maid, station, data, order);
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
            case NEED_TEMP_DEPOSIT -> enterTempDeposit(level, maid, station, data, order);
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

    private void tickFactoryProduce(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        MaidTerminalData data,
        StationTaskOrder order,
        String orderToken
    ) {
        LumberjackJob.Navigator nav = (pos, dist) -> navigateToPointWithTimeout(level, maid, station, data, pos, dist);
        FactoryProduceJob.StepResult res = factoryProduceJob.tick(level, maid, station, data, order, orderToken, nav);
        switch (res) {
            case CONTINUE -> {}
            case DONE -> completeMaidTaskWithOptionalDeposit(level, maid, station, data, order,
                Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
            case FAILED -> finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_FAILED,
                Component.translatable("bubble.biocomputer_maid_bridge.order_failed"));
        }
    }

    private void tickFunctionalJob(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        MaidTerminalData data,
        StationTaskOrder order,
        java.util.function.Function<LumberjackJob.Navigator, FunctionalStationJobs.StepResult> runner,
        boolean depositOnDone
    ) {
        LumberjackJob.Navigator nav = (pos, dist) -> navigateToPointWithTimeout(level, maid, station, data, pos, dist);
        FunctionalStationJobs.StepResult res = runner.apply(nav);
        switch (res) {
            case CONTINUE -> {}
            case DONE -> {
                if (depositOnDone) {
                    completeMaidTaskWithOptionalDeposit(level, maid, station, data, order,
                        Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
                } else {
                    finishOrder(level, maid, data, Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
                }
            }
            case FAILED -> finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_FAILED,
                Component.translatable("bubble.biocomputer_maid_bridge.order_failed"));
        }
    }

    private void tickAreaUtilityJob(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        MaidTerminalData data,
        StationTaskOrder order,
        java.util.function.Function<LumberjackJob.Navigator, AreaUtilityJobs.StepResult> runner,
        boolean depositOnDone
    ) {
        LumberjackJob.Navigator nav = (pos, dist) -> navigateToPointWithTimeout(level, maid, station, data, pos, dist);
        AreaUtilityJobs.StepResult res = runner.apply(nav);
        switch (res) {
            case CONTINUE -> {}
            case NEED_TEMP_DEPOSIT -> enterTempDeposit(level, maid, station, data, order);
            case DONE -> {
                if (depositOnDone) {
                    completeMaidTaskWithOptionalDeposit(level, maid, station, data, order,
                        Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
                } else {
                    finishOrder(level, maid, data, Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
                }
            }
            case FAILED -> finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_FAILED,
                Component.translatable("bubble.biocomputer_maid_bridge.order_failed"));
        }
    }

    private void tickChunkMining(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data, StationTaskOrder order) {
        LumberjackJob.Navigator nav = (pos, dist) -> navigateToPointWithTimeout(level, maid, station, data, pos, dist);
        ChunkMiningJob.StepResult res = chunkMiningJob.tick(level, maid, station, data, order, nav);
        switch (res) {
            case CONTINUE -> {}
            case NEED_TEMP_DEPOSIT -> enterTempDeposit(level, maid, station, data, order);
            case EMERGENCY_RETREAT -> {
                BlockPos dangerPos = chunkMiningJob.getLastThreatPos() != null ? chunkMiningJob.getLastThreatPos() : maid.blockPosition();
                String threatName = chunkMiningJob.getLastThreatName();
                Component threatComp = (threatName == null || threatName.isBlank())
                    ? Component.translatable("message.biocomputer_maid_bridge.mining.unknown_hostile")
                    : Component.literal(threatName);
                String coord = dangerPos.getX() + "," + dangerPos.getY() + "," + dangerPos.getZ();
                Component alertComp = Component.translatable(
                    "message.biocomputer_maid_bridge.mining.emergency_retreat",
                    maid.getDisplayName(), coord, threatComp
                );
                if (order.notifyPlayerId() != null && order.sourceComputerKey() != null && !order.sourceComputerKey().isBlank()) {
                    PhoneWishData.get(level).pushDirectNotification(
                        level, order.notifyPlayerId(), order.sourceComputerKey(),
                        StationMessages.stationMiningSender(station.getStationName()), alertComp, true
                    );
                }
                ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
                depositBeforeEmergencyRetreat(stationLevel, station, maid, order);
                finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_RECALLED,
                    Component.translatable("bubble.biocomputer_maid_bridge.mining_emergency_retreat"));
            }
            case DONE -> completeMaidTaskWithOptionalDeposit(level, maid, station, data, order,
                Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
            case FAILED -> finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_FAILED,
                Component.translatable("bubble.biocomputer_maid_bridge.order_failed"));
        }
    }

    // ==================== Phase 5：开关式「女仆支援（武装空降）」持续作战与保护 ====================

    private void tickCombatSupport(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        MaidTerminalData data,
        StationTaskOrder order,
        long gameTime
    ) {
        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);

        // 1. 残血应急保护：血量跌破 35%（或 ≤ 6 点生命）时自动传回老家休息站回血、归还军械、卸货战利品并告警
        if (station.isSupportLowHpRetreat()
            && (maid.getHealth() / Math.max(1.0F, maid.getMaxHealth()) < 0.35F || maid.getHealth() <= 6.0F)) {
            stopAllDelegates(level, maid, gameTime);
            CombatSupportService.SelfHealResult retreatHeal = CombatSupportService.selfHealResidualArmoryLedger(
                stationLevel, station, maid, data, CombatSupportService.LOSS_REASON_MISSING_ON_MAID
            );
            if (retreatHeal.lostReleasedCount() > 0) {
                station.recordAutoHealedArmoryNotice(
                    maid.getUUID(),
                    maid.getDisplayName().getString(),
                    0,
                    retreatHeal.lostDetails()
                );
            }
            int depositedLoot = WirelessIORouter.depositByStationIO(stationLevel, station, maid, "", order.sourceComputerKey());
            OrderTracker.markWorkerDone(order.batchId(), OrderTracker.STATUS_RECALLED);
            data.clearOrder();
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
            EntityMaid homeMaid = StationWarpHelper.warpMaidHomeToSeat(maid, data);
            homeMaid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                Component.translatable("bubble.biocomputer_maid_bridge.combat_low_hp_retreat")
            ));
            if (order.notifyPlayerId() != null && order.sourceComputerKey() != null && !order.sourceComputerKey().isBlank()) {
                Component retreatMsg;
                boolean hasLoot = depositedLoot > 0;
                boolean hasLost = retreatHeal.lostReleasedCount() > 0;
                if (hasLoot && hasLost) {
                    retreatMsg = Component.translatable(
                        "message.biocomputer_maid_bridge.combat.low_hp_retreat_loot_lost",
                        maid.getDisplayName(),
                        depositedLoot,
                        retreatHeal.lostReleasedCount(),
                        StationMessages.joinList(retreatHeal.lostDetailComponents())
                    );
                } else if (hasLoot) {
                    retreatMsg = Component.translatable(
                        "message.biocomputer_maid_bridge.combat.low_hp_retreat_loot",
                        maid.getDisplayName(),
                        depositedLoot
                    );
                } else if (hasLost) {
                    retreatMsg = Component.translatable(
                        "message.biocomputer_maid_bridge.combat.low_hp_retreat_lost",
                        maid.getDisplayName(),
                        retreatHeal.lostReleasedCount(),
                        StationMessages.joinList(retreatHeal.lostDetailComponents())
                    );
                } else {
                    retreatMsg = Component.translatable(
                        "message.biocomputer_maid_bridge.combat.low_hp_retreat",
                        maid.getDisplayName()
                    );
                }
                PhoneWishData.get(level).pushDirectNotification(
                    level,
                    order.notifyPlayerId(),
                    order.sourceComputerKey(),
                    StationMessages.stationCombatSender(station.getStationName()),
                    retreatMsg,
                    true
                );
            }
            return;
        }

        // 2. 追踪被支援玩家：离线时安全撤回；跨维度或拉远 > 28 格时自动隙间跟传到玩家身边
        ServerPlayer targetPlayer = order.notifyPlayerId() != null
            ? level.getServer().getPlayerList().getPlayer(order.notifyPlayerId())
            : null;
        if (targetPlayer == null || !targetPlayer.isAlive()) {
            stopAllDelegates(level, maid, gameTime);
            CombatSupportService.SelfHealResult offlineHeal = CombatSupportService.selfHealResidualArmoryLedger(
                stationLevel, station, maid, data, CombatSupportService.LOSS_REASON_MISSING_ON_MAID
            );
            if (offlineHeal.lostReleasedCount() > 0) {
                station.recordAutoHealedArmoryNotice(
                    maid.getUUID(),
                    maid.getDisplayName().getString(),
                    0,
                    offlineHeal.lostDetails()
                );
            }
            WirelessIORouter.depositByStationIO(stationLevel, station, maid, "", order.sourceComputerKey());
            OrderTracker.markWorkerDone(order.batchId(), OrderTracker.STATUS_RECALLED);
            data.clearOrder();
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
            StationWarpHelper.warpMaidHomeToSeat(maid, data);
            return;
        }

        ServerLevel playerLevel = targetPlayer.serverLevel();
        if (!playerLevel.dimension().equals(level.dimension())) {
            stopAllDelegates(level, maid, gameTime);
            StationWarpHelper.warpMaid(maid, playerLevel, targetPlayer.blockPosition());
            return;
        }

        double distSqr = maid.distanceToSqr(targetPlayer);
        if (distSqr > 28.0 * 28.0) {
            resetRangedCombatMovement(maid);
            StationWarpHelper.warpMaid(maid, playerLevel, targetPlayer.blockPosition());
            return;
        }

        // 3. 解析支援模式对应的底层 TLM 战斗任务：将索敌半径（scanRadius）与移动活动圈（restrictRadius）彻底分离，
        // 避免高索敌半径（如枪械 64 格）污染限制圈语义并诱发原生贴脸追击。
        String mode = (order.modeKey() == null || order.modeKey().isBlank()) ? "attack" : order.modeKey();
        Optional<MaidBridgeTaskRegistry.TaskSpec> specOpt = MaidBridgeTaskRegistry.resolve(mode, order.externalTaskId());
        Optional<IMaidTask> maidTaskOpt = specOpt.flatMap(MaidBridgeTaskRegistry::resolveMaidTask);
        IMaidTask delegateTask = maidTaskOpt.orElse(null);

        boolean isGunMode = "gun_attack".equals(mode);
        if (isGunMode && !maid.getMainHandItem().isEmpty()) {
            StationWarpHelper.ensureMainHandEquipRefreshed(maid);
        }
        boolean isRangedMode = (delegateTask instanceof IRangedAttackTask)
            || isGunMode
            || "ranged_attack".equals(mode)
            || "crossbow_attack".equals(mode)
            || "danmaku_attack".equals(mode);
        if (!isRangedMode && combatKitingActive) {
            resetRangedCombatMovement(maid);
        }

        double scanRadius;
        double verticalRange;
        int restrictRadius;
        double dropTargetDist;
        if (isRangedMode) {
            float taskRadius = delegateTask != null ? delegateTask.searchRadius(maid) : (isGunMode ? 64.0F : 24.0F);
            double minRange = isGunMode ? 48.0 : 24.0;
            scanRadius = Math.max(minRange, Math.min(96.0, taskRadius));
            verticalRange = 24.0;
            restrictRadius = COMBAT_LEASH_RADIUS;
            dropTargetDist = Math.max(32.0, scanRadius + 8.0);
        } else {
            scanRadius = 16.0;
            verticalRange = 8.0;
            restrictRadius = MELEE_COMBAT_LEASH_RADIUS;
            dropTargetDist = 22.0;
        }

        // 锚定活动范围在玩家周围，首刻或限制圈半径不匹配时立即同步，防老家 32 格残余或偏移
        BlockPos anchor = targetPlayer.blockPosition();
        if (!maid.hasRestriction()
            || Math.round(maid.getRestrictRadius()) != restrictRadius
            || maid.getRestrictCenter().distSqr(anchor) > 9.0
            || maid.tickCount % 15 == 0) {
            maid.getSchedulePos().setDimension(level.dimension().location());
            maid.getSchedulePos().setWorkPos(anchor);
            maid.restrictTo(anchor, restrictRadius);
        }

        // 4. 主动索敌兜底（优先锁定 maid.canSee 为真的最近敌怪，远程模式绝不锁隔墙目标发呆；近战保留矮怪视线盲区兜底）
        LivingEntity curTarget = maid.getBrain().getMemory(MemoryModuleType.ATTACK_TARGET).orElse(null);
        if (curTarget != null && (!curTarget.isAlive() || !maid.canAttack(curTarget) || curTarget.distanceToSqr(maid) > dropTargetDist * dropTargetDist)) {
            maid.getBrain().eraseMemory(MemoryModuleType.ATTACK_TARGET);
            maid.setTarget(null);
            curTarget = null;
            resetRangedCombatMovement(maid);
        }
        if (curTarget == null && maid.tickCount % 5 == 0) {
            LivingEntity nearestHostile = findNearestCombatSupportTarget(level, maid, anchor, scanRadius, verticalRange, isRangedMode);
            if (nearestHostile != null) {
                maid.getBrain().setMemory(MemoryModuleType.ATTACK_TARGET, nearestHostile);
                maid.setTarget(nearestHostile);
                curTarget = nearestHostile;
            }
        }

        // 若没有锁定战斗目标且离玩家较远（> 10 格），自动小跑跟上玩家
        if (curTarget == null) {
            if (combatKitingActive) {
                resetRangedCombatMovement(maid);
            }
            if (distSqr > 10.0 * 10.0 && maid.tickCount % 10 == 0) {
                walkToward(maid, anchor, 0.72F, 4);
            }
        }

        // 5. 驱动车万女仆原生战斗任务（远程模式过滤 TLM 原生追击/侧移行为，仅保留索敌/停战/开火/持盾）
        if (delegateTask == null) {
            if (combatKitingActive) {
                resetRangedCombatMovement(maid);
            }
            return;
        }
        ensureDelegatesLoaded(level, maid, delegateTask, isRangedMode, gameTime);
        KeepDistanceBand keepBand = isRangedMode ? resolveKeepDistanceBand(mode, scanRadius) : null;
        logCombatSupportProfileOnce(maid, mode, isRangedMode, scanRadius, restrictRadius, keepBand);

        for (BehaviorControl<? super EntityMaid> ctrl : delegateBehaviors) {
            if (ctrl.getStatus() == Behavior.Status.STOPPED) {
                ctrl.tryStart(level, maid, gameTime);
            }
            if (ctrl.getStatus() == Behavior.Status.RUNNING) {
                ctrl.tickOrStop(level, maid, gameTime);
            }
        }

        // 重新读取经原生 StartAttacking/StopAttackingIfTargetInvalid 更新后的战斗目标
        LivingEntity activeTarget = maid.getBrain().getMemory(MemoryModuleType.ATTACK_TARGET).orElse(null);
        if (activeTarget != null && (!activeTarget.isAlive() || !maid.canAttack(activeTarget))) {
            maid.getBrain().eraseMemory(MemoryModuleType.ATTACK_TARGET);
            maid.setTarget(null);
            activeTarget = null;
        }

        // 5.5 远程/枪械支援保持距离走位控制器（接管移动，确保安全带风筝与防贴脸）
        if (isRangedMode) {
            if (activeTarget != null) {
                if (maid.getTarget() != activeTarget) {
                    maid.setTarget(activeTarget);
                }
                tickRangedKeepDistanceControl(
                    level, maid, targetPlayer, anchor, activeTarget, mode, keepBand, restrictRadius, gameTime
                );
            } else {
                resetRangedCombatMovement(maid);
            }
            return;
        }

        // 6. 近战矮怪兜底（洞穴蜘蛛/蠹虫/小僵尸碰撞箱低矮易触发原生视线盲区，且允许无武器自卫）
        LivingEntity meleeTarget = activeTarget != null ? activeTarget : curTarget;
        if ("attack".equals(mode) && meleeTarget != null && meleeTarget.isAlive() && maid.canAttack(meleeTarget)) {
            double targetDistSqr = maid.distanceToSqr(meleeTarget);
            double reach = Math.max(2.6, maid.getBbWidth() + meleeTarget.getBbWidth() + 1.1);
            if (targetDistSqr <= reach * reach) {
                if (maid.getBrain().getMemory(MemoryModuleType.ATTACK_COOLING_DOWN).isEmpty()) {
                    maid.getLookControl().setLookAt(meleeTarget, 30.0F, 30.0F);
                    maid.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                    maid.doHurtTarget(meleeTarget);
                    maid.getBrain().setMemoryWithExpiry(MemoryModuleType.ATTACK_COOLING_DOWN, true, 18L);
                }
            } else if (maid.tickCount % 8 == 0) {
                walkToward(maid, meleeTarget.blockPosition(), 0.75F, 1);
            }
        }
    }

    private static KeepDistanceBand resolveKeepDistanceBand(String mode, double scanRadius) {
        KeepDistanceBand base = switch (mode) {
            case "gun_attack" -> new KeepDistanceBand(GUN_MIN_KEEP_DISTANCE, GUN_IDEAL_KEEP_DISTANCE, GUN_MAX_KEEP_DISTANCE);
            case "danmaku_attack" -> new KeepDistanceBand(6.0, 10.0, 18.0);
            case "ranged_attack", "crossbow_attack" -> new KeepDistanceBand(7.0, 11.0, 20.0);
            default -> new KeepDistanceBand(GUN_MIN_KEEP_DISTANCE, GUN_IDEAL_KEEP_DISTANCE, GUN_MAX_KEEP_DISTANCE);
        };
        double maxKeep = Math.min(base.max(), Math.max(base.min() + 2.0, scanRadius - 2.0));
        double idealKeep = Math.max(base.min(), Math.min(base.ideal(), maxKeep - 1.0));
        return new KeepDistanceBand(base.min(), idealKeep, maxKeep);
    }

    private void logCombatSupportProfileOnce(
        EntityMaid maid,
        String mode,
        boolean isRangedMode,
        double scanRadius,
        int restrictRadius,
        @Nullable KeepDistanceBand keepBand
    ) {
        String key = (activeOrderToken != null ? activeOrderToken : "none") + ":" + mode + ":" + isRangedMode;
        if (key.equals(loggedCombatProfileKey)) return;
        loggedCombatProfileKey = key;
        if (isRangedMode && keepBand != null) {
            LOGGER.info(
                "[MaidBridge] CombatSupport ranged controller active: maid={} mode={} scanRadius={} leashRadius={} keepBand=[{}, {}, {}] skippedNativeMove={}",
                maid.getDisplayName().getString(),
                mode,
                String.format(java.util.Locale.ROOT, "%.1f", scanRadius),
                restrictRadius,
                String.format(java.util.Locale.ROOT, "%.1f", keepBand.min()),
                String.format(java.util.Locale.ROOT, "%.1f", keepBand.ideal()),
                String.format(java.util.Locale.ROOT, "%.1f", keepBand.max()),
                activeDelegateSkippedMoveCount
            );
        } else {
            LOGGER.info(
                "[MaidBridge] CombatSupport melee active: maid={} mode={} scanRadius={} leashRadius={}",
                maid.getDisplayName().getString(),
                mode,
                String.format(java.util.Locale.ROOT, "%.1f", scanRadius),
                restrictRadius
            );
        }
    }

    /**
     * 枪械/远程支援保持距离走位控制器：
     * - 过近（< min，重点覆盖贴脸与 <4 格紧急后撤）：清空 WALK_TARGET 与寻路，背离目标全速后撤并持续瞄准射击；
     * - 过远（> max）：在 24 格玩家活动圈内向目标前压；逼近活动圈边缘时优先向玩家收拢；
     * - 安全带内（min～max）：按理想距离微调前后并周期切换左右侧移，多女仆自动错开站位；
     * - 视线被挡：侧移换角或短时寻路绕开掩体，长期不可见则主动脱锁以便切回可见目标；
     * - 每次调用 MoveControl.strafe 前均校验原版 isWalkable 陷阱，杜绝遇墙/一格台阶时被原版反转为直冲目标。
     */
    private void tickRangedKeepDistanceControl(
        ServerLevel level,
        EntityMaid maid,
        ServerPlayer targetPlayer,
        BlockPos playerAnchor,
        LivingEntity target,
        String mode,
        KeepDistanceBand band,
        int restrictRadius,
        long gameTime
    ) {
        combatKitingActive = true;
        lastCombatMoveTick = gameTime;
        // 交火期间临时屏蔽地面掉落物拾取任务抢占 WALK_TARGET，防止女仆为捡战利品冲向敌怪脚下
        maid.getBrain().eraseMemory(InitEntities.VISIBLE_PICKUP_ENTITIES.get());

        if (combatStrafeDir == 0) {
            combatStrafeDir = (maid.getUUID().hashCode() & 1) == 0 ? 1 : -1;
            strafeChangeTick = gameTime + 20L + maid.getRandom().nextInt(21);
        }

        // 多名女仆彼此贴得过近时，按侧向矢量错开绕行方向，避免叠线或卡在同一格
        if (gameTime - lastAllySeparationTick >= 10L) {
            int sepSide = computeAllySeparationSide(level, maid, target);
            if (sepSide != 0 && sepSide != combatStrafeDir) {
                combatStrafeDir = sepSide;
                lastAllySeparationTick = gameTime;
                strafeChangeTick = gameTime + 20L + maid.getRandom().nextInt(21);
            }
        }

        double distToTarget = maid.distanceTo(target);
        double distToPlayer = maid.distanceTo(targetPlayer);
        double targetToPlayer = target.distanceTo(targetPlayer);
        boolean canSeeTarget = maid.canSee(target);
        double leashSoftLimit = Math.max(8.0, restrictRadius - COMBAT_LEASH_RETURN_MARGIN);

        // 持续保持目光锁定目标，确保 TLM 原生开火任务（枪械/弓/弩/弹幕）顺畅瞄准与射击
        maid.getLookControl().setLookAt(target, 30.0F, 30.0F);
        BehaviorUtils.lookAtEntity(maid, target);

        String moveAction;

        // 1. 过近（< min，重点覆盖贴脸）：最高优先级拉开安全距离
        if (distToTarget < band.min()) {
            combatLosBlockedTicks = 0;
            maid.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);

            // 若此前因墙角/一格台阶启动了短时脱离寻路且仍在推进中（且未恶化到 <4 格贴脸），允许完成该短段脱离
            if (distToTarget >= EMERGENCY_BACKPEDAL_DISTANCE
                && combatNavFallbackUntilTick > gameTime
                && !maid.getNavigation().isDone()) {
                moveAction = "retreat_nav_continue";
            } else {
                maid.getNavigation().stop();
                combatNavFallbackUntilTick = 0L;
                setBodyYawToward(maid, target);

                float desiredForward = -1.0F;
                float desiredSide = distToTarget < EMERGENCY_BACKPEDAL_DISTANCE
                    ? 0.0F
                    : (combatStrafeDir * 0.25F);

                // 若已贴近玩家 24 格活动圈外缘且直线后撤会继续远离玩家，改为朝玩家一侧斜后撤绕开，避免触发 28 格反复跟传
                if (distToPlayer > leashSoftLimit && isBackpedalMovingAwayFromPlayer(maid, target, targetPlayer)) {
                    int towardPlayerSide = computeTowardPlayerSide(maid, target, targetPlayer);
                    if (towardPlayerSide != 0) {
                        combatStrafeDir = towardPlayerSide;
                        desiredForward = distToTarget < EMERGENCY_BACKPEDAL_DISTANCE ? -0.70F : -0.45F;
                        desiredSide = towardPlayerSide * 0.85F;
                    }
                }

                if (tryApplyRetreatStrafe(level, maid, desiredForward, desiredSide)) {
                    moveAction = distToTarget < EMERGENCY_BACKPEDAL_DISTANCE ? "emergency_backpedal" : "backpedal";
                } else if (tryNavigateToTacticalPos(level, maid, target, playerAnchor, restrictRadius, band, true, gameTime)) {
                    moveAction = "retreat_nav_fallback";
                } else {
                    stopStrafeWithoutForwardFlip(maid);
                    moveAction = "retreat_blocked_hold";
                }
            }
        } else if (!canSeeTarget) {
            // 2. 视线被挡：先侧移换角，必要时短时寻路绕掩体；持续过久不可见则主动脱锁以便切回可见目标
            combatLosBlockedTicks++;
            if (combatLosBlockedTicks >= LOS_BLOCKED_DROP_TARGET_TICKS) {
                maid.getBrain().eraseMemory(MemoryModuleType.ATTACK_TARGET);
                maid.setTarget(null);
                resetRangedCombatMovement(maid);
                return;
            }
            if (combatLosBlockedTicks % 15 == 0) {
                combatStrafeDir = -combatStrafeDir;
            }
            maid.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);

            if (combatNavFallbackUntilTick > gameTime && !maid.getNavigation().isDone()) {
                moveAction = "los_nav_continue";
            } else if (distToPlayer > leashSoftLimit) {
                moveAction = applyLeashPullIn(level, maid, target, targetPlayer, playerAnchor, gameTime);
            } else if (combatLosBlockedTicks >= 20
                && tryNavigateToTacticalPos(level, maid, target, playerAnchor, restrictRadius, band, false, gameTime)) {
                moveAction = "los_reposition_nav";
            } else {
                maid.getNavigation().stop();
                combatNavFallbackUntilTick = 0L;
                setBodyYawToward(maid, target);
                float fwd = distToTarget > band.ideal() + 2.0 ? 0.35F : 0.0F;
                float side = combatStrafeDir * 0.70F;
                if (tryApplyTacticalStrafe(level, maid, fwd, side)) {
                    moveAction = "los_strafe";
                } else if (tryNavigateToTacticalPos(level, maid, target, playerAnchor, restrictRadius, band, false, gameTime)) {
                    moveAction = "los_strafe_blocked_nav";
                } else {
                    stopStrafeWithoutForwardFlip(maid);
                    moveAction = "los_blocked_hold";
                }
            }
        } else if (distToTarget > band.max()) {
            // 3. 过远（> max）：在 24 格活动圈内前压；超出活动圈软边界时优先向玩家收拢，绝不越界
            combatLosBlockedTicks = 0;
            maid.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);

            if (distToPlayer > leashSoftLimit) {
                moveAction = applyLeashPullIn(level, maid, target, targetPlayer, playerAnchor, gameTime);
            } else if (combatNavFallbackUntilTick > gameTime && !maid.getNavigation().isDone()) {
                moveAction = "advance_nav_continue";
            } else {
                maid.getNavigation().stop();
                combatNavFallbackUntilTick = 0L;
                setBodyYawToward(maid, target);
                float side = combatStrafeDir * 0.15F;
                if (tryApplyTacticalStrafe(level, maid, 1.0F, side)) {
                    moveAction = "advance_strafe";
                } else if (tryNavigateToTacticalPos(level, maid, target, playerAnchor, restrictRadius, band, false, gameTime)) {
                    moveAction = "advance_nav_fallback";
                } else {
                    stopStrafeWithoutForwardFlip(maid);
                    moveAction = "advance_blocked_hold";
                }
            }
        } else {
            // 4. 安全带内（min～max 且可见）：保持面向目标横向绕行，并围绕理想距离做轻微前后修正
            combatLosBlockedTicks = 0;
            maid.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
            maid.getNavigation().stop();
            combatNavFallbackUntilTick = 0L;

            if (distToPlayer > leashSoftLimit) {
                moveAction = applyLeashPullIn(level, maid, target, targetPlayer, playerAnchor, gameTime);
            } else {
                setBodyYawToward(maid, target);
                if (gameTime >= strafeChangeTick) {
                    if (maid.getRandom().nextFloat() < 0.35F) {
                        combatStrafeDir = -combatStrafeDir;
                    }
                    strafeChangeTick = gameTime + 20L + maid.getRandom().nextInt(21);
                }

                float forwardAdjust = 0.0F;
                if (distToTarget < band.ideal() - 1.5) {
                    forwardAdjust = -0.15F;
                } else if (distToTarget > band.ideal() + 2.5
                    && (targetToPlayer <= leashSoftLimit || distToPlayer < leashSoftLimit - 3.0)) {
                    forwardAdjust = 0.15F;
                }
                float side = combatStrafeDir * 0.45F;

                if (tryApplyTacticalStrafe(level, maid, forwardAdjust, side)) {
                    moveAction = "band_strafe";
                } else {
                    stopStrafeWithoutForwardFlip(maid);
                    moveAction = "band_hold";
                }
            }
        }

        if ((DEBUG_COMBAT_MOVE || LOGGER.isDebugEnabled()) && maid.tickCount % 20 == 0) {
            LOGGER.info(
                "[MaidBridge] CombatSupport move sample: maid={} mode={} target={} dist={} playerDist={} targetPlayerDist={} canSee={} action={}",
                maid.getDisplayName().getString(),
                mode,
                target.getDisplayName().getString(),
                String.format(java.util.Locale.ROOT, "%.2f", distToTarget),
                String.format(java.util.Locale.ROOT, "%.2f", distToPlayer),
                String.format(java.util.Locale.ROOT, "%.2f", targetToPlayer),
                canSeeTarget,
                moveAction
            );
        }
    }

    private String applyLeashPullIn(
        ServerLevel level,
        EntityMaid maid,
        LivingEntity target,
        ServerPlayer targetPlayer,
        BlockPos playerAnchor,
        long gameTime
    ) {
        setBodyYawToward(maid, target);
        double toPlayerX = targetPlayer.getX() - maid.getX();
        double toPlayerZ = targetPlayer.getZ() - maid.getZ();
        double len = Math.hypot(toPlayerX, toPlayerZ);
        if (len > 0.5) {
            double ux = toPlayerX / len;
            double uz = toPlayerZ / len;
            float yawRad = maid.getYRot() * ((float) Math.PI / 180.0F);
            double fwdX = -Mth.sin(yawRad);
            double fwdZ = Mth.cos(yawRad);
            double sideX = Mth.cos(yawRad);
            double sideZ = Mth.sin(yawRad);
            float localFwd = (float) Mth.clamp(ux * fwdX + uz * fwdZ, -0.85, 0.85);
            float localSide = (float) Mth.clamp(ux * sideX + uz * sideZ, -0.85, 0.85);
            if (isSafeStrafeStep(level, maid, localFwd, localSide)) {
                maid.getNavigation().stop();
                combatNavFallbackUntilTick = 0L;
                maid.getMoveControl().strafe(localFwd, localSide);
                return "leash_strafe_return";
            }
        }
        if (combatNavFallbackUntilTick <= gameTime || maid.getNavigation().isDone()) {
            Path path = maid.getNavigation().createPath(playerAnchor, 4);
            if (path != null) {
                maid.getNavigation().moveTo(path, 0.68);
                combatNavFallbackUntilTick = gameTime + 15L;
                return "leash_nav_return";
            }
        }
        return "leash_hold";
    }

    private boolean tryApplyRetreatStrafe(ServerLevel level, EntityMaid maid, float forward, float side) {
        if (isSafeStrafeStep(level, maid, forward, side)) {
            maid.getMoveControl().strafe(forward, side);
            return true;
        }
        if (Math.abs(side) > 0.05F && isSafeStrafeStep(level, maid, forward, -side)) {
            combatStrafeDir = -combatStrafeDir;
            maid.getMoveControl().strafe(forward, -side);
            return true;
        }
        float dir = combatStrafeDir != 0 ? combatStrafeDir : 1.0F;
        if (isSafeStrafeStep(level, maid, -0.5F, dir * 0.85F)) {
            maid.getMoveControl().strafe(-0.5F, dir * 0.85F);
            return true;
        }
        if (isSafeStrafeStep(level, maid, -0.5F, -dir * 0.85F)) {
            combatStrafeDir = -(int) dir;
            maid.getMoveControl().strafe(-0.5F, -dir * 0.85F);
            return true;
        }
        if (isSafeStrafeStep(level, maid, 0.0F, dir * 0.85F)) {
            maid.getMoveControl().strafe(0.0F, dir * 0.85F);
            return true;
        }
        if (isSafeStrafeStep(level, maid, 0.0F, -dir * 0.85F)) {
            combatStrafeDir = -(int) dir;
            maid.getMoveControl().strafe(0.0F, -dir * 0.85F);
            return true;
        }
        return false;
    }

    private boolean tryApplyTacticalStrafe(ServerLevel level, EntityMaid maid, float forward, float side) {
        if (isSafeStrafeStep(level, maid, forward, side)) {
            maid.getMoveControl().strafe(forward, side);
            return true;
        }
        if (Math.abs(side) > 0.05F && isSafeStrafeStep(level, maid, forward, -side)) {
            combatStrafeDir = -combatStrafeDir;
            maid.getMoveControl().strafe(forward, -side);
            return true;
        }
        if (Math.abs(forward) > 0.05F && isSafeStrafeStep(level, maid, 0.0F, side)) {
            maid.getMoveControl().strafe(0.0F, side);
            return true;
        }
        if (Math.abs(forward) > 0.05F && Math.abs(side) > 0.05F && isSafeStrafeStep(level, maid, 0.0F, -side)) {
            combatStrafeDir = -combatStrafeDir;
            maid.getMoveControl().strafe(0.0F, -side);
            return true;
        }
        return false;
    }

    /**
     * 校验给定 (forward, side) 在当前朝向下：
     * 1. 必须通过原版 MoveControl.tick() 同口径的 isWalkable 检查（否则原版会强制改为 strafeForwards=+1 直冲敌怪）；
     * 2. 实际位移方向前方 0.85 格内必须可通行、无岩浆/危险方块且脚下非深坑悬崖。
     */
    private static boolean isSafeStrafeStep(ServerLevel level, EntityMaid maid, float forward, float side) {
        if (!isVanillaStrafeWalkable(maid, forward, side)) {
            return false;
        }
        float mag = Mth.sqrt(forward * forward + side * side);
        if (mag < 1.0E-4F) {
            return true;
        }
        float yawRad = maid.getYRot() * ((float) Math.PI / 180.0F);
        float sin = Mth.sin(yawRad);
        float cos = Mth.cos(yawRad);
        // 与 Entity.getInputVector 保持一致：dx = xxa * cos - zza * sin, dz = zza * cos + xxa * sin
        double worldDx = (side * cos - forward * sin) / mag;
        double worldDz = (forward * cos + side * sin) / mag;
        BlockPos stepPos = BlockPos.containing(
            maid.getX() + worldDx * 0.85,
            maid.getBlockY(),
            maid.getZ() + worldDz * 0.85
        );
        if (stepPos.equals(maid.blockPosition())) {
            return true;
        }
        if (!level.isLoaded(stepPos)) {
            return false;
        }
        if (!level.getBlockState(stepPos).getCollisionShape(level, stepPos).isEmpty()) {
            return false;
        }
        if (!level.getBlockState(stepPos.above()).getCollisionShape(level, stepPos.above()).isEmpty()) {
            return false;
        }
        boolean hasGround = !level.getBlockState(stepPos.below()).getCollisionShape(level, stepPos.below()).isEmpty()
            || !level.getBlockState(stepPos.below(2)).getCollisionShape(level, stepPos.below(2)).isEmpty();
        if (!hasGround) {
            return false;
        }
        if (!level.getFluidState(stepPos).isEmpty() || !level.getFluidState(stepPos.below()).isEmpty()) {
            return false;
        }
        PathNavigation nav = maid.getNavigation();
        NodeEvaluator evaluator = nav != null ? nav.getNodeEvaluator() : null;
        if (evaluator != null) {
            PathType pt = evaluator.getPathType(maid, stepPos);
            if (pt == PathType.BLOCKED || pt == PathType.FENCE || pt == PathType.LAVA
                || pt == PathType.DANGER_FIRE || pt == PathType.DAMAGE_FIRE
                || pt == PathType.DANGER_OTHER || pt == PathType.DAMAGE_OTHER
                || pt == PathType.DANGER_POWDER_SNOW) {
                return false;
            }
        }
        return true;
    }

    private static boolean isVanillaStrafeWalkable(EntityMaid maid, float forward, float side) {
        PathNavigation nav = maid.getNavigation();
        if (nav == null) return true;
        NodeEvaluator evaluator = nav.getNodeEvaluator();
        if (evaluator == null) return true;
        float moveSpeed = (float) maid.getAttributeValue(Attributes.MOVEMENT_SPEED);
        float f1 = 0.25F * moveSpeed;
        float f2 = forward;
        float f3 = side;
        float f4 = Mth.sqrt(f2 * f2 + f3 * f3);
        if (f4 < 1.0F) {
            f4 = 1.0F;
        }
        f4 = f1 / f4;
        f2 *= f4;
        f3 *= f4;
        float yawRad = maid.getYRot() * ((float) Math.PI / 180.0F);
        float f5 = Mth.sin(yawRad);
        float f6 = Mth.cos(yawRad);
        float f7 = f2 * f6 - f3 * f5;
        float f8 = f3 * f6 + f2 * f5;
        BlockPos checkPos = BlockPos.containing(maid.getX() + f7, maid.getBlockY(), maid.getZ() + f8);
        return evaluator.getPathType(maid, checkPos) == PathType.WALKABLE;
    }

    private boolean tryNavigateToTacticalPos(
        ServerLevel level,
        EntityMaid maid,
        LivingEntity target,
        BlockPos playerAnchor,
        int restrictRadius,
        KeepDistanceBand band,
        boolean retreating,
        long gameTime
    ) {
        double awayX = maid.getX() - target.getX();
        double awayZ = maid.getZ() - target.getZ();
        double awayLen = Math.hypot(awayX, awayZ);
        if (awayLen < 1.0E-3) {
            awayX = playerAnchor.getX() + 0.5 - maid.getX();
            awayZ = playerAnchor.getZ() + 0.5 - maid.getZ();
            awayLen = Math.hypot(awayX, awayZ);
            if (awayLen < 1.0E-3) {
                awayX = 1.0;
                awayZ = 0.0;
                awayLen = 1.0;
            }
        }
        awayX /= awayLen;
        awayZ /= awayLen;

        double dirSign = combatStrafeDir >= 0 ? 1.0 : -1.0;
        double curTargetDist = maid.distanceTo(target);
        double maxPlayerDistSqr = Math.pow(Math.max(6.0, restrictRadius - 2.0), 2);
        Vec3 targetEye = target.getEyePosition();

        double[] angleDegs;
        double[] radii;
        if (retreating) {
            angleDegs = new double[]{0.0, 35.0 * dirSign, -35.0 * dirSign, 70.0 * dirSign, -70.0 * dirSign, 105.0 * dirSign, -105.0 * dirSign};
            radii = new double[]{6.0, 9.0};
        } else if (curTargetDist > band.max()) {
            // 前压（相对 away 取反即朝向目标方向）
            angleDegs = new double[]{180.0, 150.0 * dirSign, -150.0 * dirSign, 120.0 * dirSign, -120.0 * dirSign};
            radii = new double[]{6.0, 9.0};
        } else {
            // 视线被挡时横向换角
            angleDegs = new double[]{60.0 * dirSign, 95.0 * dirSign, -60.0 * dirSign, -95.0 * dirSign, 125.0 * dirSign, -125.0 * dirSign};
            radii = new double[]{4.5, 7.5};
        }

        List<Pair<Double, BlockPos>> scoredCandidates = new ArrayList<>();
        for (double radius : radii) {
            for (double deg : angleDegs) {
                double rad = Math.toRadians(deg);
                double cos = Math.cos(rad);
                double sin = Math.sin(rad);
                double dirX = awayX * cos - awayZ * sin;
                double dirZ = awayX * sin + awayZ * cos;
                int cx = Mth.floor(maid.getX() + dirX * radius);
                int cz = Mth.floor(maid.getZ() + dirZ * radius);
                BlockPos standPos = findNearbyStandableCombatPos(level, maid, cx, maid.getBlockY(), cz);
                if (standPos == null) continue;

                double px = standPos.getX() + 0.5;
                double py = standPos.getY();
                double pz = standPos.getZ() + 0.5;
                double playerDistSqr = playerAnchor.distToCenterSqr(px, py, pz);
                if (playerDistSqr > maxPlayerDistSqr) continue;

                double newTargetDist = Math.sqrt(target.distanceToSqr(px, py, pz));
                if (retreating) {
                    if (newTargetDist <= curTargetDist + 1.0) continue;
                } else if (newTargetDist < band.min()) {
                    continue;
                }

                double score = -Math.abs(newTargetDist - band.ideal());
                if (retreating) {
                    score += Math.min(newTargetDist - curTargetDist, band.ideal()) * 2.0;
                }
                Vec3 candEye = new Vec3(px, py + maid.getEyeHeight(), pz);
                HitResult hit = level.clip(new ClipContext(
                    candEye, targetEye, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, maid
                ));
                if (hit.getType() == HitResult.Type.MISS) {
                    score += 6.0;
                }
                score -= Math.sqrt(playerDistSqr) * 0.12;
                scoredCandidates.add(Pair.of(score, standPos));
            }
        }

        if (!scoredCandidates.isEmpty()) {
            scoredCandidates.sort((a, b) -> Double.compare(b.getFirst(), a.getFirst()));
            int maxChecks = Math.min(3, scoredCandidates.size());
            for (int i = 0; i < maxChecks; i++) {
                Path path = maid.getNavigation().createPath(scoredCandidates.get(i).getSecond(), 1);
                if (path != null && path.canReach()) {
                    maid.getNavigation().moveTo(path, 0.68);
                    combatNavFallbackUntilTick = gameTime + 15L;
                    return true;
                }
            }
        }
        return false;
    }

    @Nullable
    private static BlockPos findNearbyStandableCombatPos(ServerLevel level, EntityMaid maid, int x, int baseY, int z) {
        PathNavigation nav = maid.getNavigation();
        NodeEvaluator evaluator = nav != null ? nav.getNodeEvaluator() : null;
        int[] dyOrder = {0, 1, -1, 2, -2};
        for (int dy : dyOrder) {
            BlockPos cand = new BlockPos(x, baseY + dy, z);
            if (!level.isLoaded(cand)) continue;
            if (!level.getBlockState(cand).getCollisionShape(level, cand).isEmpty()) continue;
            if (!level.getBlockState(cand.above()).getCollisionShape(level, cand.above()).isEmpty()) continue;
            if (level.getBlockState(cand.below()).getCollisionShape(level, cand.below()).isEmpty()) continue;
            if (!level.getFluidState(cand).isEmpty() || !level.getFluidState(cand.below()).isEmpty()) continue;
            if (evaluator != null) {
                PathType pt = evaluator.getPathType(maid, cand);
                if (pt != PathType.WALKABLE && pt != PathType.OPEN) continue;
            }
            return cand;
        }
        return null;
    }

    private static void setBodyYawToward(EntityMaid maid, LivingEntity target) {
        double dx = target.getX() - maid.getX();
        double dz = target.getZ() - maid.getZ();
        if (dx * dx + dz * dz > 1.0E-4) {
            float targetYaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0F;
            maid.setYRot(targetYaw);
            maid.setYHeadRot(targetYaw);
            maid.yBodyRot = targetYaw;
        }
    }

    private static boolean isBackpedalMovingAwayFromPlayer(EntityMaid maid, LivingEntity target, ServerPlayer player) {
        double backX = maid.getX() - target.getX();
        double backZ = maid.getZ() - target.getZ();
        double toPlayerX = player.getX() - maid.getX();
        double toPlayerZ = player.getZ() - maid.getZ();
        double backLen = Math.hypot(backX, backZ);
        double playerLen = Math.hypot(toPlayerX, toPlayerZ);
        if (backLen < 1.0E-3 || playerLen < 1.0E-3) return false;
        double dot = (backX * toPlayerX + backZ * toPlayerZ) / (backLen * playerLen);
        return dot < -0.2;
    }

    private static int computeTowardPlayerSide(EntityMaid maid, LivingEntity target, ServerPlayer player) {
        double toTargetX = target.getX() - maid.getX();
        double toTargetZ = target.getZ() - maid.getZ();
        double len = Math.hypot(toTargetX, toTargetZ);
        if (len < 1.0E-3) return 0;
        // 对应朝向 target 时的本地 +xxa 侧向量（与 Entity.getInputVector 一致：side = (cos, sin) = (toTargetZ/len, -toTargetX/len)）
        double sideX = toTargetZ / len;
        double sideZ = -toTargetX / len;
        double toPlayerX = player.getX() - maid.getX();
        double toPlayerZ = player.getZ() - maid.getZ();
        double dot = toPlayerX * sideX + toPlayerZ * sideZ;
        if (Math.abs(dot) < 0.25) return 0;
        return dot > 0.0 ? 1 : -1;
    }

    private static int computeAllySeparationSide(ServerLevel level, EntityMaid maid, LivingEntity target) {
        double toTargetX = target.getX() - maid.getX();
        double toTargetZ = target.getZ() - maid.getZ();
        double len = Math.hypot(toTargetX, toTargetZ);
        if (len < 1.0E-3) return 0;
        double sideX = toTargetZ / len;
        double sideZ = -toTargetX / len;

        AABB box = maid.getBoundingBox().inflate(2.4, 2.0, 2.4);
        List<EntityMaid> nearby = level.getEntitiesOfClass(EntityMaid.class, box,
            other -> other != maid && other.isAlive() && MaidBridgeExtension.TERMINAL_TASK_UID.equals(other.getTask().getUid()));
        if (nearby.isEmpty()) return 0;

        EntityMaid closest = null;
        double closestDistSqr = Double.MAX_VALUE;
        for (EntityMaid other : nearby) {
            double d = other.distanceToSqr(maid);
            if (d < closestDistSqr) {
                closestDistSqr = d;
                closest = other;
            }
        }
        if (closest == null) return 0;

        double dx = closest.getX() - maid.getX();
        double dz = closest.getZ() - maid.getZ();
        double dot = dx * sideX + dz * sideZ;
        if (Math.abs(dot) <= 0.15) {
            return maid.getUUID().compareTo(closest.getUUID()) < 0 ? 1 : -1;
        }
        return dot > 0.0 ? -1 : 1;
    }

    private void resetRangedCombatMovement(EntityMaid maid) {
        if (combatKitingActive) {
            stopStrafeWithoutForwardFlip(maid);
        }
        combatKitingActive = false;
        combatStrafeDir = 0;
        strafeChangeTick = 0L;
        lastCombatMoveTick = Long.MIN_VALUE;
        lastAllySeparationTick = Long.MIN_VALUE;
        combatNavFallbackUntilTick = 0L;
        combatLosBlockedTicks = 0;
    }

    private static void stopStrafeWithoutForwardFlip(EntityMaid maid) {
        if (isVanillaStrafeWalkable(maid, 0.0F, 0.0F)) {
            maid.getMoveControl().strafe(0.0F, 0.0F);
        }
        maid.setXxa(0.0F);
        maid.setZza(0.0F);
    }

    /**
     * 供外部事件（如解绑、坐垫拆除、切离终端任务）立即清理武装支援残留的侧移输入。
     */
    public static void stopResidualCombatStrafe(EntityMaid maid) {
        if (maid == null) return;
        stopStrafeWithoutForwardFlip(maid);
    }

    @Nullable
    private static LivingEntity findNearestCombatSupportTarget(
        ServerLevel level,
        EntityMaid maid,
        BlockPos anchor,
        double radius,
        double verticalRange,
        boolean requireLineOfSight
    ) {
        AABB box = new AABB(anchor).inflate(radius, verticalRange, radius);
        List<LivingEntity> list = level.getEntitiesOfClass(LivingEntity.class, box,
            e -> e.isAlive() && !e.isSpectator() && maid.canAttack(e));
        if (list.isEmpty()) return null;
        LivingEntity bestVisible = null;
        double bestVisibleDist = Double.MAX_VALUE;
        LivingEntity bestFallback = null;
        double bestFallbackDist = Double.MAX_VALUE;
        for (LivingEntity e : list) {
            double d = maid.distanceToSqr(e);
            if (maid.canSee(e)) {
                if (d < bestVisibleDist) {
                    bestVisibleDist = d;
                    bestVisible = e;
                }
            } else if (!requireLineOfSight && d < bestFallbackDist) {
                bestFallbackDist = d;
                bestFallback = e;
            }
        }
        return bestVisible != null ? bestVisible : bestFallback;
    }

    // ==================== 待命回座 ====================

    private void returnToSeatAndWait(ServerLevel level, EntityMaid maid, @Nullable MaidRestStationBlockEntity station, MaidTerminalData data) {
        BlockPos seatPos = data.getSeatPos();
        if (seatPos == null) return;

        // 归还意外残留的军械借出装备（首刻一次性自愈：找回即归还，确认遗失即转入 LostArmoryGear 审计并清账，绝不清空 StashedOriginalGear）
        if (data.hasLoanedArmoryGear() || data.hasStashedOriginalGear()) {
            long now = level.getGameTime();
            if (station != null
                && now >= nextArmoryReturnRetryTick
                && !CombatSupportService.wasReturnAttemptedRecently(maid.getUUID(), now, 20L)) {
                ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
                CombatSupportService.SelfHealResult heal = CombatSupportService.selfHealResidualArmoryLedger(
                    stationLevel, station, maid, data, CombatSupportService.LOSS_REASON_MISSING_ON_MAID
                );
                if (heal.returnedItems() > 0 || heal.lostReleasedCount() > 0) {
                    station.recordAutoHealedArmoryNotice(
                        maid.getUUID(),
                        maid.getDisplayName().getString(),
                        heal.returnedItems(),
                        heal.lostDetails()
                    );
                }
                if (data.hasLoanedArmoryGear() || data.hasStashedOriginalGear()) {
                    armoryReturnFailStreak++;
                    long backoff = Math.min(1200L, 40L * (1L << Math.min(5, armoryReturnFailStreak - 1)));
                    nextArmoryReturnRetryTick = now + backoff;
                } else {
                    armoryReturnFailStreak = 0;
                    nextArmoryReturnRetryTick = 0L;
                }
            }
        } else {
            armoryReturnFailStreak = 0;
            nextArmoryReturnRetryTick = 0L;
        }

        // 跨维度返航 或 同维超距 (>80 格) 且休息站装有跃迁升级：直接紫金隙间跃迁回老家坐垫！
        boolean differentDim = !level.dimension().location().equals(data.getStationDimension());
        double distSqrToSeat = differentDim
            ? Double.MAX_VALUE
            : maid.distanceToSqr(seatPos.getX() + 0.5, seatPos.getY() + 0.3, seatPos.getZ() + 0.5);
        if (differentDim || (station != null && station.hasWarpDispatchUpgrade()
            && (distSqrToSeat > StationWarpHelper.WALK_MAX_DISTANCE_SQR || !level.isLoaded(seatPos)))) {
            returnStuckTicks = 0;
            lastReturnProgressPos = null;
            StationWarpHelper.warpMaidHomeToSeat(maid, data);
            return;
        }

        if (!level.isLoaded(seatPos)) return;
        if (!MaidRestStationBlockEntity.isCreateOriginalSeat(level, seatPos)) return;

        // 已经坐在自己的坐垫上了，安稳待命
        if (isSittingOnBoundSeat(maid, data)) {
            returnStuckTicks = 0;
            lastReturnProgressPos = null;
            bestReturnDistSqr = Double.MAX_VALUE;
            return;
        }
        // 返座途中若路过被别人空坐垫吸住，必须安全跨出坐垫，避免原地 stopRiding 后又立刻被 Create 坐垫吸回
        if (maid.isPassenger() || maid.isMaidInSittingPose()) {
            dismountFromSeat(level, maid, maid.blockPosition(), seatPos);
            return;
        }

        // 返座期间屏蔽车万女仆自带拾取任务抢占 WALK_TARGET，防止在休息站与坐垫间反复拉扯
        maid.getBrain().eraseMemory(InitEntities.VISIBLE_PICKUP_ENTITIES.get());

        double dx = maid.getX() - (seatPos.getX() + 0.5);
        double dy = Math.abs(maid.getY() - seatPos.getY());
        double dz = maid.getZ() - (seatPos.getZ() + 0.5);
        double horizDistSqr = dx * dx + dz * dz;
        double distSqr = distSqrToSeat;
        if (distSqr <= SEAT_SIT_DIST_SQR || (horizDistSqr <= 2.85 * 2.85 && dy <= 1.5)) {
            returnStuckTicks = 0;
            lastReturnProgressPos = null;
            bestReturnDistSqr = Double.MAX_VALUE;
            maid.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
            maid.getNavigation().stop();
            maid.getSchedulePos().setWorkPos(seatPos);
            maid.restrictTo(seatPos, 32);
            if (!StationSeatHelper.isSeatOccupied(level, seatPos)) {
                StationSeatHelper.sitMaidDown(level, seatPos, maid);
            }
        } else if (maid.tickCount % 10 == 0) {
            // 返航途中动态更新 workPos 为当前脚步或坐垫，避免超距被 SchedulePos.tick 紫粒子强行瞬移
            BlockPos anchor = distSqr <= 144.0 ? seatPos : maid.blockPosition();
            maid.getSchedulePos().setWorkPos(anchor);
            maid.restrictTo(anchor, 32);

            Vec3 cur = maid.position();
            double curDist = Math.sqrt(distSqr);
            double prevBest = bestReturnDistSqr == Double.MAX_VALUE ? Double.MAX_VALUE : Math.sqrt(bestReturnDistSqr);
            // 必须实质缩短到目标坐垫的距离（≥0.35格）才算进展，彻底根治在座位与休息站之间来回走却清零卡死计时的问题
            boolean madeCloserProgress = curDist <= (prevBest - 0.35);
            lastReturnProgressPos = cur;

            if (madeCloserProgress) {
                bestReturnDistSqr = distSqr;
                returnStuckTicks = 0;
            } else {
                if (bestReturnDistSqr == Double.MAX_VALUE) {
                    bestReturnDistSqr = distSqr;
                }
                Path path = maid.getNavigation().createPath(seatPos, 1);
                boolean unreachable = (path == null || !path.canReach());
                // 原地无进展、来回折返或寻路被相邻坐垫/同伴堵死时，2~2.5 秒直接平滑传送上座
                returnStuckTicks += unreachable ? 20 : 10;
            }

            if (returnStuckTicks >= RETURN_TELEPORT_STUCK_TICKS) {
                teleportBackToSeat(level, maid, seatPos);
                returnStuckTicks = 0;
                lastReturnProgressPos = null;
                bestReturnDistSqr = Double.MAX_VALUE;
                return;
            }

            walkToward(maid, seatPos, 0.70F, 1);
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
        if (!StationSeatHelper.isSeatOccupied(level, seatPos)) {
            StationSeatHelper.sitMaidDown(level, seatPos, maid);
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
        StationSeatHelper.cleanupVehicleAfterDismount(vehicle);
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
        if (StationSeatHelper.isAnySeatAt(level, pos)) return false;
        if (StationSeatHelper.isAnySeatAt(level, pos.below())) return false;
        if (!feetState.getCollisionShape(level, pos).isEmpty()) return false;
        if (!headState.getCollisionShape(level, pos.above()).isEmpty()) return false;
        return !floorState.getCollisionShape(level, pos.below()).isEmpty();
    }

    private static boolean isSittingOnBoundSeat(EntityMaid maid, MaidTerminalData data) {
        return StationSeatHelper.isSittingOnBoundSeat(maid, data.getSeatPos());
    }

    // ==================== 主动卸货 / 取货 / 移动 ====================

    private void tickDirectIO(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data, StationTaskOrder order, boolean isDeposit) {
        java.util.UUID routeOp = order.operatorId() != null ? order.operatorId() : maid.getOwnerUUID();
        BlockPos targetPoint = WirelessIORouter.resolveRouteNavigationTarget(level, station, isDeposit, order.ioTag(), routeOp, true);
        if (targetPoint == null) {
            if (isDeposit) {
                triggerFullBackpackAlert(level, maid, station, data);
            } else {
                finishOrder(level, maid, data, Component.translatable("bubble.biocomputer_maid_bridge.no_io_configured"));
            }
            return;
        }

        if (navigateToPointWithTimeout(level, maid, station, data, targetPoint, 3.8)) {
            ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
            int moved = isDeposit
                ? WirelessIORouter.depositByStationIO(stationLevel, station, maid, order.ioTag(), order.sourceComputerKey())
                : WirelessIORouter.withdrawByStationIO(stationLevel, station, maid, order.ioTag(), order.sourceComputerKey());
            if (isDeposit) {
                if (moved <= 0 && WirelessIORouter.isMaidBackpackFull(maid)) {
                    triggerFullBackpackAlert(level, maid, station, data);
                    return;
                }
                data.setAwaitingFullClear(false);
                String key = "bubble.biocomputer_maid_bridge.deposited";
                finishOrder(level, maid, data, Component.translatable(key, moved));
                station.refreshFullAlertState(stationLevel);
                return;
            }
            finishOrder(level, maid, data, Component.translatable("bubble.biocomputer_maid_bridge.withdrawn", moved));
        }
    }

    /**
     * 统一进入中途满包临时卸货流程：
     * - 有跃迁升级：记录女仆当前精确维度与坐标，立即瞬移至老家休息站卸货点，卸完短停后瞬移回原位续作；
     * - 无跃迁升级：默认步行往返卸货；若整地女仆困于深坑底无法寻路到达卸货点，也自动瞬移往返卸货防卡死。
     */
    private void enterTempDeposit(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        MaidTerminalData data,
        StationTaskOrder order
    ) {
        data.setTempDepositing(true);
        data.setTempDepositWaitingReturn(false);
        data.setPathStuckTicks(0);
        warpReturnWaitTicks = 0;

        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
        java.util.UUID routeOp = order.operatorId() != null ? order.operatorId() : maid.getOwnerUUID();
        BlockPos targetPoint = WirelessIORouter.resolveRouteNavigationTarget(stationLevel, station, true, order.ioTag(), routeOp, true);
        boolean useInstantWarp = station.hasWarpDispatchUpgrade();
        if (!useInstantWarp && (order.kind() == StationTaskOrder.OrderKind.TERRAFORM_CLEAR
            || order.kind() == StationTaskOrder.OrderKind.TERRAFORM_FILL) && targetPoint != null) {
            if (!level.dimension().equals(stationLevel.dimension())) {
                useInstantWarp = true;
            } else {
                Path path = maid.getNavigation().createPath(targetPoint, 3);
                if (path == null || !path.canReach()) {
                    useInstantWarp = true;
                }
            }
        }

        EntityMaid activeMaid = maid;
        if (useInstantWarp) {
            BlockPos returnPos = maid.blockPosition().immutable();
            data.setTempDepositReturn(level.dimension().location(), returnPos);
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);

            if (targetPoint != null) {
                LOGGER.info(
                    "[MaidBridge] Temp deposit warp to station: maid={} order={} from={} ({}) -> to={} ({})",
                    maid.getDisplayName().getString(),
                    order.kind().name(),
                    level.dimension().location(),
                    returnPos.toShortString(),
                    stationLevel.dimension().location(),
                    targetPoint.toShortString()
                );
                activeMaid = StationWarpHelper.warpMaid(maid, stationLevel, targetPoint);
            }
        } else {
            data.clearTempDepositReturn();
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
            LOGGER.info(
                "[MaidBridge] Temp deposit walk to station: maid={} order={} dim={} pos=({}) target=({})",
                maid.getDisplayName().getString(),
                order.kind().name(),
                level.dimension().location(),
                maid.blockPosition().toShortString(),
                targetPoint != null ? targetPoint.toShortString() : "null"
            );
        }
        activeMaid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
            Component.translatable("bubble.biocomputer_maid_bridge.temp_depositing")
        ));
    }

    private void tickTempOrPostDeposit(ServerLevel level, EntityMaid maid, MaidRestStationBlockEntity station, MaidTerminalData data, StationTaskOrder order, long gameTime) {
        stopAllDelegates(level, maid, gameTime);
        boolean isPostTask = data.isPostTaskDepositing();

        // 瞬移中途卸货完成后的短暂展示停顿（10 tick ≈ 0.5 秒），随后精准瞬移回满包原位续作
        if (!isPostTask && data.isTempDepositWaitingReturn()) {
            warpReturnWaitTicks++;
            if (warpReturnWaitTicks < 10) {
                return;
            }
            warpReturnWaitTicks = 0;
            ResourceLocation retDim = data.getTempDepositReturnDim();
            BlockPos retPos = data.getTempDepositReturnPos();
            data.setTempDepositing(false);
            data.setTempDepositWaitingReturn(false);
            data.clearTempDepositReturn();
            data.setPathStuckTicks(0);
            arrivedAtWorkArea = false;
            looseDropChaseTicks = 0;
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);

            if (retDim != null && retPos != null) {
                ServerLevel retLevel = StationWarpHelper.resolveLevel(level.getServer(), retDim);
                if (retLevel != null) {
                    LOGGER.info(
                        "[MaidBridge] Temp deposit returning to work pos: maid={} order={} from={} ({}) -> to={} ({})",
                        maid.getDisplayName().getString(),
                        order.kind().name(),
                        level.dimension().location(),
                        maid.blockPosition().toShortString(),
                        retDim,
                        retPos.toShortString()
                    );
                    retLevel.getChunk(retPos);
                    StationWarpHelper.warpMaid(maid, retLevel, retPos);
                } else {
                    LOGGER.warn(
                        "[MaidBridge] Temp deposit return level unresolved: maid={} order={} targetDim={} targetPos=({})",
                        maid.getDisplayName().getString(),
                        order.kind().name(),
                        retDim,
                        retPos.toShortString()
                    );
                }
            }
            return;
        }

        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
        java.util.UUID routeOp = order.operatorId() != null ? order.operatorId() : maid.getOwnerUUID();
        BlockPos targetPoint = WirelessIORouter.resolveRouteNavigationTarget(stationLevel, station, true, order.ioTag(), routeOp, true);
        if (targetPoint == null) {
            if (isPostTask) {
                finishOrder(level, maid, data, Component.translatable("bubble.biocomputer_maid_bridge.order_done"));
            } else {
                LOGGER.warn(
                    "[MaidBridge] Temp deposit failed (no IO target): maid={} order={} dim={} pos=({}) moved=0",
                    maid.getDisplayName().getString(),
                    order.kind().name(),
                    level.dimension().location(),
                    maid.blockPosition().toShortString()
                );
                triggerFullBackpackAlert(level, maid, station, data);
            }
            return;
        }
        // 区块采矿在卸货途中同样守护遇险逃离（补齐卸货空窗期）
        if (order.kind() == StationTaskOrder.OrderKind.CHUNK_MINING
            && chunkMiningJob.checkThreatDuringDeposit(level, maid)) {
            BlockPos dangerPos = chunkMiningJob.getLastThreatPos() != null ? chunkMiningJob.getLastThreatPos() : maid.blockPosition();
            String threatName = chunkMiningJob.getLastThreatName();
            Component threatComp = (threatName == null || threatName.isBlank())
                ? Component.translatable("message.biocomputer_maid_bridge.mining.unknown_hostile")
                : Component.literal(threatName);
            String coord = dangerPos.getX() + "," + dangerPos.getY() + "," + dangerPos.getZ();
            Component alertComp = Component.translatable(
                "message.biocomputer_maid_bridge.mining.deposit_emergency_retreat",
                maid.getDisplayName(), coord, threatComp
            );
            if (order.notifyPlayerId() != null && order.sourceComputerKey() != null && !order.sourceComputerKey().isBlank()) {
                PhoneWishData.get(level).pushDirectNotification(
                    level, order.notifyPlayerId(), order.sourceComputerKey(),
                    StationMessages.stationMiningSender(station.getStationName()), alertComp, true
                );
            }
            depositBeforeEmergencyRetreat(stationLevel, station, maid, order);
            finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_RECALLED,
                Component.translatable("bubble.biocomputer_maid_bridge.mining_emergency_retreat"));
            return;
        }
        // 完工后顺路卸货（isPostTask）：无论是否安装跃迁升级，直接完成卸货并传送回坐垫；
        // 中途临时卸货（!isPostTask）若记录了瞬移返航坐标但因障碍尚未靠近老家卸货点，保底补传一次
        boolean remoteWarpLink = isPostTask;
        if (!isPostTask && data.hasTempDepositReturn()
            && (!level.dimension().equals(stationLevel.dimension())
                || maid.distanceToSqr(targetPoint.getX() + 0.5, targetPoint.getY() + 0.5, targetPoint.getZ() + 0.5) > 12.0 * 12.0)) {
            LOGGER.info(
                "[MaidBridge] Temp deposit fallback warp to station: maid={} order={} from={} ({}) -> to={} ({})",
                maid.getDisplayName().getString(),
                order.kind().name(),
                level.dimension().location(),
                maid.blockPosition().toShortString(),
                stationLevel.dimension().location(),
                targetPoint.toShortString()
            );
            StationWarpHelper.warpMaid(maid, stationLevel, targetPoint);
            return;
        }
        if (remoteWarpLink || navigateToPointWithTimeout(level, maid, station, data, targetPoint, 4.2)) {
            // 区块采矿中途卸货：固定保留最多 1 组（64 个）圆石或深板岩圆石在身上当垫脚石，其余全部卸出
            List<ItemStack> reservedSteppingStones = (!isPostTask && order.kind() == StationTaskOrder.OrderKind.CHUNK_MINING)
                ? ChunkMiningJob.extractReservedSteppingStones(maid)
                : List.of();
            int moved = WirelessIORouter.depositByStationIO(stationLevel, station, maid, order.ioTag(), order.sourceComputerKey());
            if (!reservedSteppingStones.isEmpty()) {
                ChunkMiningJob.restoreReservedSteppingStones(level, maid, reservedSteppingStones);
            }
            if (!isPostTask && order.kind() == StationTaskOrder.OrderKind.CHUNK_MINING) {
                ChunkMiningJob.replenishMiningSupplies(stationLevel, station, maid, order.ioTag());
            }
            if (isPostTask) {
                LOGGER.info(
                    "[MaidBridge] Post-task deposit completed: maid={} order={} dim={} pos=({}) moved={}",
                    maid.getDisplayName().getString(),
                    order.kind().name(),
                    level.dimension().location(),
                    maid.blockPosition().toShortString(),
                    moved
                );
                Component msg = moved > 0
                    ? Component.translatable("bubble.biocomputer_maid_bridge.deposited", moved)
                    : Component.translatable("bubble.biocomputer_maid_bridge.order_done");
                finishOrder(level, maid, data, msg);
                return;
            }
            // 中途满包插单卸货：若一件都没卸出且依然满包，留在休息站原地触发满包告警，绝不传回作业区死循环
            if (moved <= 0 && WirelessIORouter.isMaidBackpackFull(maid)) {
                LOGGER.warn(
                    "[MaidBridge] Temp deposit failed (backpack still full): maid={} order={} dim={} pos=({}) moved={}",
                    maid.getDisplayName().getString(),
                    order.kind().name(),
                    level.dimension().location(),
                    maid.blockPosition().toShortString(),
                    moved
                );
                triggerFullBackpackAlert(level, maid, station, data);
                return;
            }
            LOGGER.info(
                "[MaidBridge] Temp deposit completed: maid={} order={} dim={} pos=({}) moved={} waitingReturn={}",
                maid.getDisplayName().getString(),
                order.kind().name(),
                level.dimension().location(),
                maid.blockPosition().toShortString(),
                moved,
                data.hasTempDepositReturn()
            );
            if (data.hasTempDepositReturn()) {
                // 瞬移卸货模式：在休息站展示 0.5 秒卸货完成气泡后，自动精准瞬移回刚才记录的原地坐标！
                data.setTempDepositWaitingReturn(true);
                warpReturnWaitTicks = 0;
                maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
                maid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                    Component.translatable("bubble.biocomputer_maid_bridge.temp_deposit_done")
                ));
                return;
            }
            data.setTempDepositing(false);
            data.clearTempDepositReturn();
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
            ensureDelegatesLoaded(level, maid, targetTask, false, gameTime);
        } else {
            if (maid.tickCount % 20 == 0) {
                maid.getSchedulePos().setWorkPos(order.targetPos());
                maid.restrictTo(order.targetPos(), workRadius);
            }
            ensureDelegatesLoaded(level, maid, targetTask, false, gameTime);
        }

        // 2. 满包检测（每 15 tick 一次）
        if (maid.tickCount % 15 == 0 && WirelessIORouter.isMaidBackpackFull(maid)) {
            ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
            java.util.UUID routeOp = order.operatorId() != null ? order.operatorId() : maid.getOwnerUUID();
            if (WirelessIORouter.resolveRouteNavigationTarget(stationLevel, station, true, order.ioTag(), routeOp, true) != null
                && WirelessIORouter.hasDepositableItem(stationLevel, station, maid, order.ioTag())) {
                // 有可用卸货隙间或工作区同类公用箱 -> 临时插入卸货任务，卸完后自动回现场继续干
                stopAllDelegates(level, maid, gameTime);
                enterTempDeposit(level, maid, station, data, order);
                return;
            } else {
                // 没有设定可用卸货点 -> 冒泡“背包装满啦”、回座并触发休息站布谷鸟/跑屏/比较器告警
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
     * 直接把战利品卸入休息站隙间，随后一步传送回专属坐垫待命（不依赖跃迁升级、不再步行返程）。
     */
    private void completeMaidTaskWithOptionalDeposit(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        MaidTerminalData data,
        StationTaskOrder order,
        Component fallbackDoneMsg
    ) {
        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
        Component finalMsg = fallbackDoneMsg;
        java.util.UUID routeOp = order.operatorId() != null ? order.operatorId() : maid.getOwnerUUID();
        if (WirelessIORouter.resolveRouteNavigationTarget(stationLevel, station, true, order.ioTag(), routeOp, true) != null
            && WirelessIORouter.hasDepositableItem(stationLevel, station, maid, order.ioTag())) {
            int moved = WirelessIORouter.depositByStationIO(stationLevel, station, maid, order.ioTag(), order.sourceComputerKey());
            if (moved > 0) {
                finalMsg = Component.translatable("bubble.biocomputer_maid_bridge.deposited", moved);
            }
        }
        finishOrder(level, maid, data, finalMsg);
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

    private void ensureDelegatesLoaded(
        ServerLevel level,
        EntityMaid maid,
        IMaidTask targetTask,
        boolean suppressRangedMove,
        long gameTime
    ) {
        if (activeDelegateTask == targetTask
            && activeDelegateSuppressRangedMove == suppressRangedMove
            && !delegateBehaviors.isEmpty()) {
            return;
        }
        stopAllDelegates(level, maid, gameTime);
        activeDelegateTask = targetTask;
        activeDelegateSuppressRangedMove = suppressRangedMove;
        activeDelegateSkippedMoveCount = 0;
        List<Pair<Integer, BehaviorControl<? super EntityMaid>>> pairs = targetTask.createBrainTasks(maid);
        if (pairs != null) {
            for (Pair<Integer, BehaviorControl<? super EntityMaid>> p : pairs) {
                BehaviorControl<? super EntityMaid> ctrl = p.getSecond();
                if (ctrl == null) continue;
                if (suppressRangedMove && isNativeRangedMovementBehavior(ctrl)) {
                    activeDelegateSkippedMoveCount++;
                    continue;
                }
                delegateBehaviors.add(ctrl);
            }
        }
    }

    /**
     * 软识别 TLM 远程战斗中会抢占 WALK_TARGET 或 MoveControl.strafe 的原生走位行为：
     * - 同时检查类名与 debugString()，因为 MaidRangedWalkToTarget.create(...) 返回 BehaviorBuilder 匿名 OneShot；
     * - 未命中则照旧保留，避免编译期硬依赖 TLM 内部实现类并兼容未知第三方远程任务。
     */
    private static boolean isNativeRangedMovementBehavior(BehaviorControl<? super EntityMaid> ctrl) {
        if (matchesNativeRangedMovementName(ctrl.getClass().getName())) {
            return true;
        }
        return matchesNativeRangedMovementName(ctrl.debugString());
    }

    private static boolean matchesNativeRangedMovementName(@Nullable String name) {
        if (name == null || name.isEmpty()) return false;
        return name.contains("MaidRangedWalkToTarget")
            || name.contains("GunAttackStrafingTask")
            || name.contains("MaidAttackStrafingTask")
            || name.contains("MaidAttackStrafingAnyItemTask")
            || name.contains("SetWalkTargetFromAttackTargetIfTargetOutOfReach");
    }

    private void stopAllDelegates(ServerLevel level, EntityMaid maid, long gameTime) {
        for (BehaviorControl<? super EntityMaid> ctrl : delegateBehaviors) {
            if (ctrl.getStatus() == Behavior.Status.RUNNING) {
                ctrl.doStop(level, maid, gameTime);
            }
        }
        delegateBehaviors.clear();
        activeDelegateTask = null;
        activeDelegateSuppressRangedMove = false;
        activeDelegateSkippedMoveCount = 0;
        loggedCombatProfileKey = null;
        resetRangedCombatMovement(maid);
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
            HiddenJobSupport.stabilizeMaidForWork(maid, target);
            lastProgressPos = null;
            lastNavTarget = null;
            data.setPathStuckTicks(0);
            return true;
        }

        // 目标坐标一旦切换，立即清零卡顿计数，防止上一个目标残留的 pathStuckTicks 造成新目标提前超时
        boolean targetChanged = (lastNavTarget == null || !lastNavTarget.equals(target));
        if (targetChanged) {
            lastNavTarget = target.immutable();
            lastProgressPos = null;
            data.setPathStuckTicks(0);
        }

        // 赶路期间屏蔽车万女仆内置 MaidPickupEntitiesTask 抢占 WALK_TARGET（彻底消除跨树/返程与地面掉落物的来回拉扯）
        maid.getBrain().eraseMemory(InitEntities.VISIBLE_PICKUP_ENTITIES.get());

        // 每 10 tick 仅刷新 SchedulePos 锚点防拉回，不再无条件打断正在顺畅行走的寻路路径（根治转角 A↔B 来回徘徊）
        if (maid.tickCount % 10 == 0) {
            maid.getSchedulePos().setWorkPos(maid.blockPosition());
            maid.restrictTo(maid.blockPosition(), 32);
        }
        boolean needRepath = targetChanged
            || !maid.getBrain().hasMemoryValue(MemoryModuleType.WALK_TARGET)
            || maid.getNavigation().isDone();
        if (needRepath) {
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
                StationTaskOrder curOrder = data.getActiveOrder();
                String kindStr = curOrder != null ? curOrder.kind().name() : "NONE";
                String extraDiag = (curOrder != null && curOrder.kind() == StationTaskOrder.OrderKind.CHUNK_MINING)
                    ? (" | " + chunkMiningJob.describeState())
                    : "";
                LOGGER.warn(
                    "[MaidBridge] UNREACHABLE timeout (stuck={}t): maid={} pos=({},{},{}) target=({},{},{}) block={} dist={} arriveDist={} order={}{}",
                    data.getPathStuckTicks(),
                    maid.getDisplayName().getString(),
                    maid.getBlockX(), maid.getBlockY(), maid.getBlockZ(),
                    target.getX(), target.getY(), target.getZ(),
                    level.isLoaded(target) ? level.getBlockState(target).getBlock().getDescriptionId() : "UNLOADED",
                    String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(distSqr)),
                    String.format(java.util.Locale.ROOT, "%.2f", arriveDist),
                    kindStr,
                    extraDiag
                );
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
            releaseOrCleanupSchematicOrder(level, maid, data, oldOrder);
            OrderTracker.markWorkerDone(oldOrder.batchId(), OrderTracker.STATUS_FAILED);
        }
        chunkMiningJob.clearBreakProgress(level, maid);
        resetHiddenJobs();
        activeOrderToken = null;
        stopAllDelegates(level, maid, level.getGameTime());
        data.clearOrder();
        data.setAwaitingFullClear(true);
        maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
        EntityMaid homeMaid = warpHomeToSeatIfAway(level, maid, data);
        homeMaid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
            Component.translatable("bubble.biocomputer_maid_bridge.backpack_full")
        ));
        station.setAlertState(level, AlertState.FULL, homeMaid.getDisplayName().getString());
    }

    /**
     * 采矿遇险紧急撤回结算前自动安全卸货（在 finishOrderWithOutcome 清空订单前调用以保留 operatorId 权限）。
     */
    private static void depositBeforeEmergencyRetreat(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        StationTaskOrder order
    ) {
        String orderTag = order.ioTag() == null ? "" : order.ioTag().trim();
        if (!orderTag.isEmpty()) {
            WirelessIORouter.depositByStationIO(stationLevel, station, maid, orderTag, order.sourceComputerKey());
        }
        WirelessIORouter.depositByStationIO(stationLevel, station, maid, "", order.sourceComputerKey());
    }

    private void finishOrder(ServerLevel level, EntityMaid maid, MaidTerminalData data, @Nullable Component bubble) {
        finishOrderWithOutcome(level, maid, data, OrderTracker.STATUS_DONE, bubble);
    }

    private void finishOrderWithOutcome(ServerLevel level, EntityMaid maid, MaidTerminalData data, String outcome, @Nullable Component bubble) {
        StationTaskOrder oldOrder = data.getActiveOrder();
        String shortageItem = HiddenJobSupport.consumePendingShortageAbort(maid.getUUID());
        Component effectiveBubble = bubble;
        if (shortageItem != null) {
            if (oldOrder != null) {
                MaidRestStationBlockEntity station = getBoundStation(level, data, true);
                if (station != null) {
                    ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
                    depositBeforeEmergencyRetreat(stationLevel, station, maid, oldOrder);
                }
            }
            effectiveBubble = Component.translatable("bubble.biocomputer_maid_bridge.missing_supply", shortageItem);
        }
        if (oldOrder != null) {
            releaseOrCleanupSchematicOrder(level, maid, data, oldOrder);
            OrderTracker.markWorkerDone(oldOrder.batchId(), outcome);
        }
        chunkMiningJob.clearBreakProgress(level, maid);
        resetHiddenJobs();
        activeOrderToken = null;
        stopAllDelegates(level, maid, level.getGameTime());
        data.clearOrder();
        arrivedAtWorkArea = false;
        moveArriveTick = -1L;
        lastProgressPos = null;
        lastNavTarget = null;
        lastReturnProgressPos = null;
        bestReturnDistSqr = Double.MAX_VALUE;
        returnStuckTicks = 0;
        looseDropChaseTicks = 0;
        lastDropCheckInvCount = -1;
        maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
        // 无论何种任务、是否安装跃迁升级，任务完成后直接传送回休息站专属坐垫（已在坐垫旁 3 格内则直接落座）
        EntityMaid homeMaid = warpHomeToSeatIfAway(level, maid, data);
        if (effectiveBubble != null) {
            homeMaid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(effectiveBubble));
        }
    }

    /**
     * 任务结束返程直达坐垫：
     * - 跨维度或距离坐垫 > 3 格时，直接紫金传送回休息站坐垫并自动落座；
     * - 已在坐垫 3 格内时直接平稳落座，避免近在咫尺时重复播放传送音效。
     */
    private static EntityMaid warpHomeToSeatIfAway(ServerLevel level, EntityMaid maid, MaidTerminalData data) {
        BlockPos seatPos = data.getSeatPos();
        if (seatPos == null) return maid;

        boolean differentDim = data.getStationDimension() != null
            && !level.dimension().location().equals(data.getStationDimension());
        double distSqr = differentDim
            ? Double.MAX_VALUE
            : maid.distanceToSqr(seatPos.getX() + 0.5, seatPos.getY() + 0.5, seatPos.getZ() + 0.5);
        if (differentDim || distSqr > 9.0) {
            return StationWarpHelper.warpMaidHomeToSeat(maid, data);
        }
        maid.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
        maid.getNavigation().stop();
        maid.getSchedulePos().setWorkPos(seatPos);
        maid.restrictTo(seatPos, 32);
        if (StationSeatHelper.isValidStationSeat(level, seatPos)
            && !StationSeatHelper.isSeatOccupied(level, seatPos)) {
            StationSeatHelper.sitMaidDown(level, seatPos, maid);
        }
        return maid;
    }

    /**
     * 释放当前女仆的蓝图方块认领；按需短时加载休息站核对是否仍有其他协同参建女仆或排队同 jobId 订单，
     * 确认已无其他参建者时再销毁 BuildSession 并清理临时脚手架（休息站无法解析时仅释放认领，避免误清队友会话）。
     */
    private static void releaseOrCleanupSchematicOrder(ServerLevel level, EntityMaid maid, MaidTerminalData data, StationTaskOrder oldOrder) {
        if (oldOrder.jobId() == null) return;
        CreateCompat.releaseSchematicClaims(oldOrder.jobId(), maid.getUUID());
        ServerLevel stationLevel = StationWarpHelper.resolveLevel(level.getServer(), data.getStationDimension());
        MaidRestStationBlockEntity station = StationWarpHelper.resolveStation(
            level.getServer(), data.getStationDimension(), data.getStationPos(), true
        );
        if (station != null && stationLevel != null && !station.hasOtherWorkerOrQueuedForJob(stationLevel, oldOrder.jobId(), maid.getUUID())) {
            ServerLevel targetLvl = StationWarpHelper.resolveLevel(level.getServer(), oldOrder.targetDimension());
            CreateCompat.cleanupSchematicSession(targetLvl != null ? targetLvl : level, oldOrder.jobId());
        }
    }

    private void resetHiddenJobs() {
        lumberjackJob.reset();
        terraformJob.reset();
        blockInteractJob.reset();
        courierSortJob.reset();
        functionalStationJobs.reset();
        factoryProduceJob.reset();
        areaUtilityJobs.reset();
        chunkMiningJob.reset();
    }

    private static String buildOrderToken(StationTaskOrder order, long startTick) {
        return (order.batchId() != null ? order.batchId().toString() : "none")
            + ":" + order.createdGameTime()
            + ":" + startTick
            + ":" + order.kind().name();
    }

    private static final long BRIEF_STATION_LOAD_COOLDOWN_TICKS = 60L;
    private long lastBriefStationLoadTick = -1000L;

    @Nullable
    private static MaidRestStationBlockEntity getBoundStation(ServerLevel level, MaidTerminalData data, boolean allowBriefLoad) {
        return StationWarpHelper.resolveStation(level.getServer(), data.getStationDimension(), data.getStationPos(), allowBriefLoad);
    }
}
