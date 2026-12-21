package com.biofrontier.maidbridge.data;

import com.mojang.serialization.Codec;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import org.jetbrains.annotations.Nullable;

/**
 * 绑定在每只女仆身上的「能工智人终端」持久化任务数据（通过车万女仆 TaskDataKey 存取）。
 */
public class MaidTerminalData {
    public static final Codec<MaidTerminalData> CODEC = CompoundTag.CODEC.xmap(
        MaidTerminalData::fromTag,
        MaidTerminalData::toTag
    );

    private boolean bound;
    @Nullable
    private BlockPos stationPos;
    @Nullable
    private BlockPos seatPos;
    @Nullable
    private StationTaskOrder activeOrder;
    private long orderStartTick;
    private int idleWorkTicks;
    private int pathStuckTicks;
    private boolean tempDepositing;
    private boolean postTaskDepositing;
    private boolean awaitingFullClear;
    private boolean hadMainHandToolAtStart;

    public MaidTerminalData() {}

    public boolean isBound() {
        return bound && stationPos != null && seatPos != null;
    }

    public void bind(BlockPos stationPos, BlockPos seatPos) {
        this.bound = true;
        this.stationPos = stationPos.immutable();
        this.seatPos = seatPos.immutable();
    }

    public void unbind() {
        this.bound = false;
        this.stationPos = null;
        this.seatPos = null;
        clearOrder();
        this.awaitingFullClear = false;
    }

    @Nullable
    public BlockPos getStationPos() {
        return stationPos;
    }

    @Nullable
    public BlockPos getSeatPos() {
        return seatPos;
    }

    @Nullable
    public StationTaskOrder getActiveOrder() {
        return activeOrder;
    }

    public boolean hasActiveOrder() {
        return activeOrder != null;
    }

    public void startOrder(StationTaskOrder order, long gameTime, boolean hasTool) {
        this.activeOrder = order;
        this.orderStartTick = gameTime;
        this.idleWorkTicks = 0;
        this.pathStuckTicks = 0;
        this.tempDepositing = false;
        this.postTaskDepositing = false;
        this.awaitingFullClear = false;
        this.hadMainHandToolAtStart = hasTool;
    }

    public void clearOrder() {
        this.activeOrder = null;
        this.orderStartTick = 0;
        this.idleWorkTicks = 0;
        this.pathStuckTicks = 0;
        this.tempDepositing = false;
        this.postTaskDepositing = false;
        this.hadMainHandToolAtStart = false;
    }

    public long getOrderStartTick() {
        return orderStartTick;
    }

    public int getIdleWorkTicks() {
        return idleWorkTicks;
    }

    public void setIdleWorkTicks(int idleWorkTicks) {
        this.idleWorkTicks = idleWorkTicks;
    }

    public void incrementIdleWorkTicks(int delta) {
        this.idleWorkTicks += delta;
    }

    public int getPathStuckTicks() {
        return pathStuckTicks;
    }

    public void setPathStuckTicks(int pathStuckTicks) {
        this.pathStuckTicks = pathStuckTicks;
    }

    public void incrementPathStuckTicks(int delta) {
        this.pathStuckTicks += delta;
    }

    public boolean isTempDepositing() {
        return tempDepositing;
    }

    public void setTempDepositing(boolean tempDepositing) {
        this.tempDepositing = tempDepositing;
    }

    public boolean isPostTaskDepositing() {
        return postTaskDepositing;
    }

    public void setPostTaskDepositing(boolean postTaskDepositing) {
        this.postTaskDepositing = postTaskDepositing;
    }

    public boolean isAwaitingFullClear() {
        return awaitingFullClear;
    }

    public void setAwaitingFullClear(boolean awaitingFullClear) {
        this.awaitingFullClear = awaitingFullClear;
    }

    public boolean hadMainHandToolAtStart() {
        return hadMainHandToolAtStart;
    }

    public CompoundTag toTag() {
        CompoundTag tag = new CompoundTag();
        tag.putBoolean("Bound", bound);
        if (stationPos != null) tag.putLong("StationPos", stationPos.asLong());
        if (seatPos != null) tag.putLong("SeatPos", seatPos.asLong());
        if (activeOrder != null) tag.put("ActiveOrder", activeOrder.save());
        tag.putLong("OrderStart", orderStartTick);
        tag.putInt("IdleWorkTicks", idleWorkTicks);
        tag.putInt("PathStuckTicks", pathStuckTicks);
        tag.putBoolean("TempDepositing", tempDepositing);
        tag.putBoolean("PostTaskDepositing", postTaskDepositing);
        tag.putBoolean("AwaitingFullClear", awaitingFullClear);
        tag.putBoolean("HadTool", hadMainHandToolAtStart);
        return tag;
    }

    public static MaidTerminalData fromTag(CompoundTag tag) {
        MaidTerminalData d = new MaidTerminalData();
        d.bound = tag.getBoolean("Bound");
        if (tag.contains("StationPos")) d.stationPos = BlockPos.of(tag.getLong("StationPos"));
        if (tag.contains("SeatPos")) d.seatPos = BlockPos.of(tag.getLong("SeatPos"));
        if (tag.contains("ActiveOrder")) d.activeOrder = StationTaskOrder.load(tag.getCompound("ActiveOrder"));
        d.orderStartTick = tag.getLong("OrderStart");
        d.idleWorkTicks = tag.getInt("IdleWorkTicks");
        d.pathStuckTicks = tag.getInt("PathStuckTicks");
        d.tempDepositing = tag.getBoolean("TempDepositing");
        d.postTaskDepositing = tag.getBoolean("PostTaskDepositing");
        d.awaitingFullClear = tag.getBoolean("AwaitingFullClear");
        d.hadMainHandToolAtStart = tag.getBoolean("HadTool");
        return d;
    }
}
