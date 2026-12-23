package com.biofrontier.maidbridge.maid;

import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import com.biofrontier.maidbridge.data.MaidTerminalData;
import com.github.tartaricacid.touhoulittlemaid.api.event.MaidTickEvent;
import com.github.tartaricacid.touhoulittlemaid.entity.chatbubble.implement.TextChatBubbleData;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.item.ItemWirelessIO;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.capabilities.Capabilities;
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

        if (!level.isClientSide()) {
            BackpackCourierBinding.unbind(held);
            ItemWirelessIO.setBindingPos(held, pos);
            BlockState state = level.getBlockState(pos);
            Component blockName = state.getBlock().getName();
            level.playSound(null, pos, SoundEvents.EXPERIENCE_ORB_PICKUP, SoundSource.PLAYERS, 0.5F, 1.2F);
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

            // 规则 2：每 20 tick 校验绑定的机械动力坐垫是否完好；若坐垫被敲掉则切 Idle 保 Home 并注销
            if (data.isBound() && maid.tickCount % 20 == 0) {
                BlockPos seatPos = data.getSeatPos();
                BlockPos stationPos = data.getStationPos();
                if (seatPos != null && level.isLoaded(seatPos)) {
                    boolean seatAlive = MaidRestStationBlockEntity.isCreateOriginalSeat(level, seatPos);
                    if (!seatAlive) {
                        if (stationPos != null && level.isLoaded(stationPos)
                            && level.getBlockEntity(stationPos) instanceof MaidRestStationBlockEntity station) {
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
            // 女仆已离开终端模式 -> 从原休息站解绑注销并清理数据
            BlockPos stationPos = data.getStationPos();
            if (stationPos != null && level.isLoaded(stationPos)
                && level.getBlockEntity(stationPos) instanceof MaidRestStationBlockEntity station) {
                station.unbindMaid(maid.getUUID());
            }
            data.unbind();
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
        }
    }
}
