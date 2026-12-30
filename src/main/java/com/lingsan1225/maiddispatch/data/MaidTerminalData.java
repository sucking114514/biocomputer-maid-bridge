package com.lingsan1225.maiddispatch.data;

import com.mojang.serialization.Codec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

/**
 * 绑定在每只女仆身上的「能工智人终端」持久化任务数据（通过车万女仆 TaskDataKey 存取）。
 * v2.1 Phase 5 扩展：记录老家休息站维度、武装支援状态、借出军械库装备与暂存原装备清单。
 */
public class MaidTerminalData {
    public static final Codec<MaidTerminalData> CODEC = CompoundTag.CODEC.xmap(
        MaidTerminalData::fromTag,
        MaidTerminalData::toTag
    );

    private boolean bound;
    private ResourceLocation stationDimension = Level.OVERWORLD.location();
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

    // Phase 5：女仆支援（武装空降）与军械库借还持久化字段
    private static final int MAX_LOST_ARMORY_AUDIT_ENTRIES = 64;
    private boolean inCombatSupport;
    private ListTag loanedArmoryGear = new ListTag();
    private ListTag stashedOriginalGear = new ListTag();
    private ListTag lostArmoryGear = new ListTag();

    // T6 区块采矿进度持久化（重进游戏后从原 resolvedStartY 与 spiralStep 无缝续挖，绝不再往下多切 1 格）
    private String miningProgressKey = "";
    private int miningChunkIdx = 0;
    private int miningResolvedStartY = Integer.MIN_VALUE;
    private int miningSpiralStep = 0;
    private int miningCurrentY = Integer.MIN_VALUE;
    private int miningChunksFinished = 0;

    // G-D 智能烧炼持久化账本（按订单稳定标识记录目标/已投/已收与炉子输出基线，重载/重入不重复投料）
    private String smeltLedgerToken = "";
    private CompoundTag smeltLedgerTag = new CompoundTag();

    // 工厂制造持久化账本（按订单稳定标识记录产线/投料剩余/收货进度，Brain 重建/重载不重复投料）
    private String factoryLedgerToken = "";
    private CompoundTag factoryLedgerTag = new CompoundTag();

    // 有跃迁升级时中途满包卸货的原地返程坐标（瞬移回站卸完货后再瞬移回原位）
    @Nullable
    private ResourceLocation tempDepositReturnDim;
    @Nullable
    private BlockPos tempDepositReturnPos;
    private boolean tempDepositWaitingReturn;

    public MaidTerminalData() {}

    public boolean isBound() {
        return bound && stationPos != null && seatPos != null;
    }

    public void bind(BlockPos stationPos, BlockPos seatPos) {
        bind(Level.OVERWORLD.location(), stationPos, seatPos);
    }

    public void bind(ResourceLocation stationDimension, BlockPos stationPos, BlockPos seatPos) {
        this.bound = true;
        this.stationDimension = stationDimension == null ? Level.OVERWORLD.location() : stationDimension;
        this.stationPos = stationPos.immutable();
        this.seatPos = seatPos.immutable();
    }

    public void unbind() {
        this.bound = false;
        this.stationDimension = Level.OVERWORLD.location();
        this.stationPos = null;
        this.seatPos = null;
        clearOrder();
        this.awaitingFullClear = false;
        this.inCombatSupport = false;
        this.loanedArmoryGear = new ListTag();
        this.stashedOriginalGear = new ListTag();
        this.lostArmoryGear = new ListTag();
        clearMiningProgress();
        clearSmeltLedger();
        clearFactoryLedger();
        clearTempDepositReturn();
    }

    public ResourceLocation getStationDimension() {
        return stationDimension == null ? Level.OVERWORLD.location() : stationDimension;
    }

    public ResourceKey<Level> getStationDimensionKey() {
        return ResourceKey.create(Registries.DIMENSION, getStationDimension());
    }

    public void setStationDimension(ResourceLocation dim) {
        this.stationDimension = dim == null ? Level.OVERWORLD.location() : dim;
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
        this.inCombatSupport = (order != null && order.kind() == StationTaskOrder.OrderKind.COMBAT_SUPPORT);
        clearMiningProgress();
        clearSmeltLedger();
        clearFactoryLedger();
        clearTempDepositReturn();
    }

    public void clearOrder() {
        this.activeOrder = null;
        this.orderStartTick = 0;
        this.idleWorkTicks = 0;
        this.pathStuckTicks = 0;
        this.tempDepositing = false;
        this.postTaskDepositing = false;
        this.hadMainHandToolAtStart = false;
        this.inCombatSupport = false;
        clearMiningProgress();
        clearSmeltLedger();
        clearFactoryLedger();
        clearTempDepositReturn();
    }

    public boolean hasTempDepositReturn() {
        return tempDepositReturnDim != null && tempDepositReturnPos != null;
    }

    @Nullable
    public ResourceLocation getTempDepositReturnDim() {
        return tempDepositReturnDim;
    }

    @Nullable
    public BlockPos getTempDepositReturnPos() {
        return tempDepositReturnPos;
    }

    public boolean isTempDepositWaitingReturn() {
        return tempDepositWaitingReturn;
    }

    public void setTempDepositWaitingReturn(boolean waiting) {
        this.tempDepositWaitingReturn = waiting;
    }

    public void setTempDepositReturn(ResourceLocation dim, BlockPos pos) {
        this.tempDepositReturnDim = dim;
        this.tempDepositReturnPos = pos.immutable();
    }

    public void clearTempDepositReturn() {
        this.tempDepositReturnDim = null;
        this.tempDepositReturnPos = null;
        this.tempDepositWaitingReturn = false;
    }

    public boolean hasMiningProgress() {
        return miningProgressKey != null && !miningProgressKey.isEmpty()
            && miningResolvedStartY != Integer.MIN_VALUE
            && miningCurrentY != Integer.MIN_VALUE;
    }

    public String getMiningProgressKey() {
        return miningProgressKey == null ? "" : miningProgressKey;
    }

    public int getMiningChunkIdx() {
        return miningChunkIdx;
    }

    public int getMiningResolvedStartY() {
        return miningResolvedStartY;
    }

    public int getMiningSpiralStep() {
        return miningSpiralStep;
    }

    public int getMiningCurrentY() {
        return miningCurrentY;
    }

    public int getMiningChunksFinished() {
        return miningChunksFinished;
    }

    public void saveMiningProgress(String key, int chunkIdx, int resolvedStartY, int spiralStep, int currentY, int chunksFinished) {
        this.miningProgressKey = key == null ? "" : key;
        this.miningChunkIdx = Math.max(0, chunkIdx);
        this.miningResolvedStartY = resolvedStartY;
        this.miningSpiralStep = Math.max(0, spiralStep);
        this.miningCurrentY = currentY;
        this.miningChunksFinished = Math.max(0, chunksFinished);
    }

    public void clearMiningProgress() {
        this.miningProgressKey = "";
        this.miningChunkIdx = 0;
        this.miningResolvedStartY = Integer.MIN_VALUE;
        this.miningSpiralStep = 0;
        this.miningCurrentY = Integer.MIN_VALUE;
        this.miningChunksFinished = 0;
    }

    public boolean hasSmeltLedger() {
        return smeltLedgerToken != null && !smeltLedgerToken.isEmpty()
            && smeltLedgerTag != null && !smeltLedgerTag.isEmpty();
    }

    public String getSmeltLedgerToken() {
        return smeltLedgerToken == null ? "" : smeltLedgerToken;
    }

    public CompoundTag getSmeltLedgerTag() {
        return smeltLedgerTag == null ? new CompoundTag() : smeltLedgerTag.copy();
    }

    public void saveSmeltLedger(String token, CompoundTag ledgerTag) {
        this.smeltLedgerToken = token == null ? "" : token;
        this.smeltLedgerTag = ledgerTag == null ? new CompoundTag() : ledgerTag.copy();
    }

    public void clearSmeltLedger() {
        this.smeltLedgerToken = "";
        this.smeltLedgerTag = new CompoundTag();
    }

    public boolean hasFactoryLedger() {
        return factoryLedgerToken != null && !factoryLedgerToken.isEmpty()
            && factoryLedgerTag != null && !factoryLedgerTag.isEmpty();
    }

    public String getFactoryLedgerToken() {
        return factoryLedgerToken == null ? "" : factoryLedgerToken;
    }

    public CompoundTag getFactoryLedgerTag() {
        return factoryLedgerTag == null ? new CompoundTag() : factoryLedgerTag.copy();
    }

    public void saveFactoryLedger(String token, CompoundTag ledgerTag) {
        this.factoryLedgerToken = token == null ? "" : token;
        this.factoryLedgerTag = ledgerTag == null ? new CompoundTag() : ledgerTag.copy();
    }

    public void clearFactoryLedger() {
        this.factoryLedgerToken = "";
        this.factoryLedgerTag = new CompoundTag();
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

    public boolean isInCombatSupport() {
        return inCombatSupport;
    }

    public void setInCombatSupport(boolean inCombatSupport) {
        this.inCombatSupport = inCombatSupport;
    }

    public ListTag getLoanedArmoryGear() {
        return loanedArmoryGear == null ? new ListTag() : loanedArmoryGear;
    }

    public void setLoanedArmoryGear(@Nullable ListTag loaned) {
        this.loanedArmoryGear = loaned == null ? new ListTag() : loaned.copy();
    }

    public boolean hasLoanedArmoryGear() {
        return loanedArmoryGear != null && !loanedArmoryGear.isEmpty();
    }

    public int getLoanedArmoryGearCount() {
        return loanedArmoryGear == null ? 0 : loanedArmoryGear.size();
    }

    public ListTag getStashedOriginalGear() {
        return stashedOriginalGear == null ? new ListTag() : stashedOriginalGear;
    }

    public void setStashedOriginalGear(@Nullable ListTag stashed) {
        this.stashedOriginalGear = stashed == null ? new ListTag() : stashed.copy();
    }

    public boolean hasStashedOriginalGear() {
        return stashedOriginalGear != null && !stashedOriginalGear.isEmpty();
    }

    public ListTag getLostArmoryGear() {
        return lostArmoryGear == null ? new ListTag() : lostArmoryGear;
    }

    public int getLostArmoryGearCount() {
        return lostArmoryGear == null ? 0 : lostArmoryGear.size();
    }

    public void setLostArmoryGear(@Nullable ListTag lost) {
        if (lost == null || lost.isEmpty()) {
            this.lostArmoryGear = new ListTag();
            return;
        }
        ListTag copied = lost.copy();
        while (copied.size() > MAX_LOST_ARMORY_AUDIT_ENTRIES) {
            copied.remove(0);
        }
        this.lostArmoryGear = copied;
    }

    public boolean hasLostArmoryGear() {
        return lostArmoryGear != null && !lostArmoryGear.isEmpty();
    }

    public void appendLostArmoryGear(@Nullable CompoundTag entry) {
        if (entry == null || entry.isEmpty()) return;
        if (this.lostArmoryGear == null) {
            this.lostArmoryGear = new ListTag();
        }
        this.lostArmoryGear.add(entry.copy());
        while (this.lostArmoryGear.size() > MAX_LOST_ARMORY_AUDIT_ENTRIES) {
            this.lostArmoryGear.remove(0);
        }
    }

    public void clearLostArmoryGear() {
        this.lostArmoryGear = new ListTag();
    }

    public CompoundTag toTag() {
        CompoundTag tag = new CompoundTag();
        tag.putBoolean("Bound", bound);
        tag.putString("StationDim", getStationDimension().toString());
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
        if (inCombatSupport) tag.putBoolean("InCombatSupport", true);
        if (loanedArmoryGear != null && !loanedArmoryGear.isEmpty()) tag.put("LoanedArmoryGear", loanedArmoryGear.copy());
        if (stashedOriginalGear != null && !stashedOriginalGear.isEmpty()) tag.put("StashedOriginalGear", stashedOriginalGear.copy());
        if (lostArmoryGear != null && !lostArmoryGear.isEmpty()) tag.put("LostArmoryGear", lostArmoryGear.copy());
        if (hasMiningProgress()) {
            CompoundTag mp = new CompoundTag();
            mp.putString("Key", miningProgressKey);
            mp.putInt("ChunkIdx", miningChunkIdx);
            mp.putInt("ResolvedStartY", miningResolvedStartY);
            mp.putInt("SpiralStep", miningSpiralStep);
            mp.putInt("CurrentY", miningCurrentY);
            mp.putInt("ChunksFinished", miningChunksFinished);
            tag.put("MiningProgress", mp);
        }
        if (hasSmeltLedger()) {
            CompoundTag sl = new CompoundTag();
            sl.putString("Token", smeltLedgerToken);
            sl.put("Data", smeltLedgerTag.copy());
            tag.put("SmeltLedger", sl);
        }
        if (hasFactoryLedger()) {
            CompoundTag fl = new CompoundTag();
            fl.putString("Token", factoryLedgerToken);
            fl.put("Data", factoryLedgerTag.copy());
            tag.put("FactoryLedger", fl);
        }
        if (hasTempDepositReturn()) {
            tag.putString("TempReturnDim", tempDepositReturnDim.toString());
            tag.putLong("TempReturnPos", tempDepositReturnPos.asLong());
        }
        if (tempDepositWaitingReturn) {
            tag.putBoolean("TempWaitingReturn", true);
        }
        return tag;
    }

    public static MaidTerminalData fromTag(CompoundTag tag) {
        MaidTerminalData d = new MaidTerminalData();
        d.bound = tag.getBoolean("Bound");
        if (tag.contains("StationDim", Tag.TAG_STRING)) {
            ResourceLocation parsed = ResourceLocation.tryParse(tag.getString("StationDim"));
            d.stationDimension = parsed != null ? parsed : Level.OVERWORLD.location();
        }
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
        d.inCombatSupport = tag.getBoolean("InCombatSupport");
        if (tag.contains("LoanedArmoryGear", Tag.TAG_LIST)) {
            d.loanedArmoryGear = tag.getList("LoanedArmoryGear", Tag.TAG_COMPOUND).copy();
        }
        if (tag.contains("StashedOriginalGear", Tag.TAG_LIST)) {
            d.stashedOriginalGear = tag.getList("StashedOriginalGear", Tag.TAG_COMPOUND).copy();
        }
        if (tag.contains("LostArmoryGear", Tag.TAG_LIST)) {
            d.setLostArmoryGear(tag.getList("LostArmoryGear", Tag.TAG_COMPOUND));
        }
        if (tag.contains("MiningProgress", Tag.TAG_COMPOUND)) {
            CompoundTag mp = tag.getCompound("MiningProgress");
            d.miningProgressKey = mp.getString("Key");
            d.miningChunkIdx = mp.getInt("ChunkIdx");
            d.miningResolvedStartY = mp.contains("ResolvedStartY") ? mp.getInt("ResolvedStartY") : Integer.MIN_VALUE;
            d.miningSpiralStep = mp.getInt("SpiralStep");
            d.miningCurrentY = mp.contains("CurrentY") ? mp.getInt("CurrentY") : Integer.MIN_VALUE;
            d.miningChunksFinished = mp.getInt("ChunksFinished");
        }
        if (tag.contains("SmeltLedger", Tag.TAG_COMPOUND)) {
            CompoundTag sl = tag.getCompound("SmeltLedger");
            d.smeltLedgerToken = sl.getString("Token");
            d.smeltLedgerTag = sl.contains("Data", Tag.TAG_COMPOUND) ? sl.getCompound("Data").copy() : new CompoundTag();
        }
        if (tag.contains("FactoryLedger", Tag.TAG_COMPOUND)) {
            CompoundTag fl = tag.getCompound("FactoryLedger");
            d.factoryLedgerToken = fl.getString("Token");
            d.factoryLedgerTag = fl.contains("Data", Tag.TAG_COMPOUND) ? fl.getCompound("Data").copy() : new CompoundTag();
        }
        if (tag.contains("TempReturnDim", Tag.TAG_STRING) && tag.contains("TempReturnPos")) {
            ResourceLocation parsed = ResourceLocation.tryParse(tag.getString("TempReturnDim"));
            if (parsed != null) {
                d.tempDepositReturnDim = parsed;
                d.tempDepositReturnPos = BlockPos.of(tag.getLong("TempReturnPos"));
            }
        }
        d.tempDepositWaitingReturn = tag.getBoolean("TempWaitingReturn");
        return d;
    }
}
