package com.lingsan1225.maiddispatch.block;

import com.lingsan1225.maiddispatch.phone.StationNames;
import com.simibubi.create.content.redstone.displayLink.DisplayLinkContext;
import com.simibubi.create.content.redstone.displayLink.source.SingleLineDisplaySource;
import com.simibubi.create.content.redstone.displayLink.target.DisplayTargetStats;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 机械动力显示链（Display Link）显示源：
 * 支持直接贴在休息站底层任意一格（左下主格或右下从格），实时输出状态与告警文本到跑屏/显示板/辉光管。
 */
public class StationDisplaySource extends SingleLineDisplaySource {

    @Override
    protected MutableComponent provideLine(DisplayLinkContext context, DisplayTargetStats stats) {
        Level level = context.level();
        BlockPos sourcePos = context.getSourcePos();
        if (level == null || sourcePos == null) {
            return EMPTY_LINE;
        }
        BlockState state = level.getBlockState(sourcePos);
        if (!(state.getBlock() instanceof MaidRestStationBlock)) {
            return EMPTY_LINE;
        }
        BlockPos masterPos = MaidRestStationBlock.getMasterPos(sourcePos, state);
        if (!(level.getBlockEntity(masterPos) instanceof MaidRestStationBlockEntity be)) {
            return EMPTY_LINE;
        }

        Component name = StationNames.displayComponent(be.getStationName());
        return switch (be.getAlertState()) {
            case FULL -> Component.translatable("display.biocomputer_maid_bridge.alert_full", name);
            case MISSING_SUPPLY -> Component.translatable("display.biocomputer_maid_bridge.alert_missing_supply", name);
            case UNREACHABLE -> Component.translatable("display.biocomputer_maid_bridge.alert_unreachable", name);
            case NONE -> {
                int total = be.getBoundMaids().size();
                int idle = (level instanceof ServerLevel sl) ? be.getIdleWorkingMaidCount(sl) : 0;
                int queued = be.getQueueSize();
                yield Component.translatable("display.biocomputer_maid_bridge.status_ok", name, idle, total, queued);
            }
        };
    }

    @Override
    protected boolean allowsLabeling(DisplayLinkContext context) {
        return true;
    }

    @Override
    protected String getTranslationKey() {
        return "maid_rest_station_status";
    }
}
