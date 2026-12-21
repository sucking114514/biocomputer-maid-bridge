package com.biofrontier.maidbridge.maid;

import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import com.biofrontier.maidbridge.data.MaidTerminalData;
import com.github.tartaricacid.touhoulittlemaid.api.event.MaidTickEvent;
import com.github.tartaricacid.touhoulittlemaid.entity.chatbubble.implement.TextChatBubbleData;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.bus.api.SubscribeEvent;

/**
 * 车万女仆事件守卫：
 * 1. 当女仆处于「能工智人终端」模式时，禁止切换到非 Home 模式（被点击关闭则立即还原为 Home + 冒泡提示）；
 * 2. 当女仆被玩家切出「能工智人终端」模式时，及时通知原休息站注销其工位；
 * 3. 若女仆绑定的坐垫被敲掉，立即强制切为「休闲（Idle）」模式并保持 Home 模式，同时解绑注销。
 */
public class MaidEventHandler {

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
