package com.lingsan1225.maiddispatch.maid;

import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.compat.create.CreateCompat;
import com.lingsan1225.maiddispatch.data.MaidTerminalData;
import com.lingsan1225.maiddispatch.data.OrderTracker;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.util.BridgeSounds;
import com.github.tartaricacid.touhoulittlemaid.api.event.MaidTickEvent;
import com.github.tartaricacid.touhoulittlemaid.entity.chatbubble.implement.TextChatBubbleData;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.item.ItemWirelessIO;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.living.LivingIncomingDamageEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.items.IItemHandler;

/**
 * 车万女仆事件守卫：
 * 1. 当女仆处于「能工智人终端」模式时，禁止切换到非 Home 模式（被点击关闭则立即还原为 Home + 冒泡提示）；
 * 2. 当女仆被玩家切出「能工智人终端」模式时，及时通知原休息站注销其工位；
 * 3. 若女仆绑定的坐垫被敲掉，立即强制切为「休闲（Idle）」模式并保持 Home 模式，同时解绑注销；
 * 4. 零 Mixin 扩展车万女仆「隙间」：潜行右键任意拥有 IItemHandler 能力的模组容器（精妙存储箱子/木桶、
 *    机械动力保险库/储物箱等）即可一键绑定坐标！
 */
public class MaidEventHandler {

    /**
     * 友军误伤铁壁护栏：处于「能工智人终端」模式的女仆（含武装支援、弓箭/弹幕警戒流矢）
     * 绝对禁止伤害任何女仆、玩家或已驯服友军生物，并立即清空误锁定的 ATTACK_TARGET。
     */
    @SubscribeEvent
    public void onFriendlyFireGuard(LivingIncomingDamageEvent event) {
        LivingEntity victim = event.getEntity();
        if (victim == null || victim.level().isClientSide()) return;
        Entity attacker = event.getSource().getEntity();
        if (!(attacker instanceof EntityMaid maid)) return;
        if (!MaidBridgeExtension.TERMINAL_TASK_UID.equals(maid.getTask().getUid())) return;

        boolean friendly = (victim instanceof EntityMaid)
            || (victim instanceof Player)
            || (victim instanceof TamableAnimal tame && tame.getOwnerUUID() != null);
        if (friendly) {
            event.setCanceled(true);
            maid.setTarget(null);
            maid.getBrain().eraseMemory(MemoryModuleType.ATTACK_TARGET);
        }
    }

    /**
     * 女仆战死兜底：武装空降期间死亡时，立刻归还军械库借装并将暂存的原工程工具还原到身上/死亡点，
     * 绝不因女仆死亡而永久销毁原工程工具，同时及时结算在途批次与释放蓝图认领。
     */
    @SubscribeEvent
    public void onMaidDeath(LivingDeathEvent event) {
        if (!(event.getEntity() instanceof EntityMaid maid)) return;
        if (maid.level().isClientSide() || !(maid.level() instanceof ServerLevel level)) return;
        if (MaidBridgeExtension.TERMINAL_DATA_KEY == null) return;

        MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
        if (!data.isBound() && !data.hasLoanedArmoryGear() && !data.hasStashedOriginalGear()) return;

        StationTaskOrder oldOrder = data.getActiveOrder();
        ServerLevel stationLevel = data.isBound()
            ? StationWarpHelper.resolveLevel(level.getServer(), data.getStationDimension())
            : null;
        MaidRestStationBlockEntity station = data.isBound()
            ? StationWarpHelper.resolveStation(level.getServer(), data.getStationDimension(), data.getStationPos(), true)
            : null;
        if (oldOrder != null) {
            OrderTracker.markWorkerDone(oldOrder.batchId(), OrderTracker.STATUS_FAILED);
            if (oldOrder.jobId() != null) {
                CreateCompat.releaseSchematicClaims(oldOrder.jobId(), maid.getUUID());
                if (station == null || stationLevel == null
                    || !station.hasOtherWorkerOrQueuedForJob(stationLevel, oldOrder.jobId(), maid.getUUID())) {
                    ServerLevel targetLvl = StationWarpHelper.resolveLevel(level.getServer(), oldOrder.targetDimension());
                    CreateCompat.cleanupSchematicSession(targetLvl != null ? targetLvl : level, oldOrder.jobId());
                }
            }
            data.clearOrder();
        }
        if (data.hasLoanedArmoryGear() || data.hasStashedOriginalGear()) {
            CombatSupportService.onMaidDeathRecoverGear(level, maid, data);
        }
        if (station != null) {
            station.unbindMaid(maid.getUUID());
        }
        if (data.isBound()) {
            data.unbind();
        }
        maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
    }

    @SubscribeEvent
    public void onRightClickBlockWithWirelessIO(PlayerInteractEvent.RightClickBlock event) {
        if (event.getHand() != InteractionHand.MAIN_HAND) return;
        Player player = event.getEntity();
        if (player == null || !player.isShiftKeyDown()) return;

        ItemStack held = player.getMainHandItem();
        if (held.isEmpty() || !(held.getItem() instanceof ItemWirelessIO)) return;

        Level level = event.getLevel();
        BlockPos pos = event.getPos();
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null || be instanceof MaidRestStationBlockEntity) return;

        // 检查目标方块是否具备 NeoForge 物品栏能力（兼容精妙存储箱子/木桶、机械动力保险库等一切模组容器）
        IItemHandler handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, event.getFace());
        if (handler == null) {
            handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, null);
        }
        if (handler == null || handler.getSlots() <= 0) return;

        if (!level.mayInteract(player, pos)) {
            if (!level.isClientSide()) {
                player.displayClientMessage(Component.translatable("message.biocomputer_maid_bridge.no_permission"), true);
            }
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.FAIL);
            return;
        }

        if (!level.isClientSide()) {
            BackpackCourierBinding.unbind(held);
            ItemWirelessIO.setBindingPos(held, pos);
            WirelessIORouter.writeBlockBindingMeta(held, level.dimension().location(), pos, player.getUUID());
            BlockState state = level.getBlockState(pos);
            Component blockName = state.getBlock().getName();
            if (player instanceof ServerPlayer sp) {
                BridgeSounds.playPersonal(sp, SoundEvents.EXPERIENCE_ORB_PICKUP, SoundSource.PLAYERS, 0.5F, 1.2F);
            }
            player.displayClientMessage(
                Component.translatable(
                    "message.biocomputer_maid_bridge.wireless_io_bound_container",
                    blockName, pos.getX(), pos.getY(), pos.getZ()
                ),
                true
            );
        }
        event.setCanceled(true);
        event.setCancellationResult(InteractionResult.sidedSuccess(level.isClientSide()));
    }

    @SubscribeEvent
    public void onMaidTick(MaidTickEvent event) {
        EntityMaid maid = event.getMaid();
        if (maid.level().isClientSide || !(maid.level() instanceof ServerLevel level)) return;
        if (MaidBridgeExtension.TERMINAL_DATA_KEY == null) return;

        boolean isTerminal = MaidBridgeExtension.TERMINAL_TASK_UID.equals(maid.getTask().getUid());
        MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());

        if (isTerminal) {
            // 规则 1：处于能工智人终端任务时，严禁切回非 Home 模式
            if (!maid.isHomeModeEnable()) {
                maid.setHomeModeEnable(true);
                maid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                    Component.translatable("bubble.biocomputer_maid_bridge.home_locked")
                ));
            }

            // 规则 2：每 20 tick 校验绑定的机械动力坐垫是否完好（严格按老家休息站维度核验，绝不误伤跨维出勤女仆）
            if (data.isBound() && maid.tickCount % 20 == 0) {
                BlockPos seatPos = data.getSeatPos();
                BlockPos stationPos = data.getStationPos();
                ServerLevel stationLevel = StationWarpHelper.resolveLevel(level.getServer(), data.getStationDimension());
                if (stationLevel != null && seatPos != null && stationLevel.isLoaded(seatPos)) {
                    boolean seatAlive = MaidRestStationBlockEntity.isCreateOriginalSeat(stationLevel, seatPos);
                    if (!seatAlive) {
                        MaidRestStationBlockEntity station = StationWarpHelper.resolveStation(
                            level.getServer(), data.getStationDimension(), stationPos, true
                        );
                        StationTaskOrder oldOrder = data.getActiveOrder();
                        if (oldOrder != null) {
                            OrderTracker.markWorkerDone(oldOrder.batchId(), OrderTracker.STATUS_RECALLED);
                            if (oldOrder.jobId() != null) {
                                CreateCompat.releaseSchematicClaims(oldOrder.jobId(), maid.getUUID());
                                if (station == null || !station.hasOtherWorkerOrQueuedForJob(stationLevel, oldOrder.jobId(), maid.getUUID())) {
                                    ServerLevel targetLvl = StationWarpHelper.resolveLevel(level.getServer(), oldOrder.targetDimension());
                                    CreateCompat.cleanupSchematicSession(targetLvl != null ? targetLvl : level, oldOrder.jobId());
                                }
                            }
                        }
                        if (data.hasLoanedArmoryGear() || data.hasStashedOriginalGear()) {
                            CombatSupportService.returnGearAndRestore(station != null ? stationLevel : level, station, maid, data);
                        }
                        if (station != null) {
                            station.unbindMaid(maid.getUUID());
                        }
                        MaidRestStationBlockEntity.detachMaidToIdle(
                            maid,
                            Component.translatable("bubble.biocomputer_maid_bridge.seat_removed")
                        );
                    }
                }
            }
        } else if (data.isBound()) {
            // 女仆已离开终端模式 -> 按需短时加载原休息站注销工位、完结在途批次并归还借装/还原原装备
            BlockPos stationPos = data.getStationPos();
            ServerLevel stationLevel = StationWarpHelper.resolveLevel(level.getServer(), data.getStationDimension());
            MaidRestStationBlockEntity station = StationWarpHelper.resolveStation(
                level.getServer(), data.getStationDimension(), stationPos, true
            );
            StationTaskOrder oldOrder = data.getActiveOrder();
            if (oldOrder != null) {
                OrderTracker.markWorkerDone(oldOrder.batchId(), OrderTracker.STATUS_RECALLED);
                if (oldOrder.jobId() != null) {
                    CreateCompat.releaseSchematicClaims(oldOrder.jobId(), maid.getUUID());
                    if (station == null || stationLevel == null || !station.hasOtherWorkerOrQueuedForJob(stationLevel, oldOrder.jobId(), maid.getUUID())) {
                        ServerLevel targetLvl = StationWarpHelper.resolveLevel(level.getServer(), oldOrder.targetDimension());
                        CreateCompat.cleanupSchematicSession(targetLvl != null ? targetLvl : level, oldOrder.jobId());
                    }
                }
            }
            if (data.hasLoanedArmoryGear() || data.hasStashedOriginalGear()) {
                CombatSupportService.returnGearAndRestore(station != null ? stationLevel : level, station, maid, data);
            }
            if (station != null) {
                station.unbindMaid(maid.getUUID());
            }
            data.unbind();
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
        }
    }
}
