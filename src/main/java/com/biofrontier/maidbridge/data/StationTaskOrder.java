package com.biofrontier.maidbridge.data;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/**
 * 休息站队列和女仆执行器之间传递的单条任务指令（兼容 v1.0 基础模式与 v2.0 隐藏工程工种）。
 */
public record StationTaskOrder(
    OrderKind kind,
    String modeKey,
    @Nullable ResourceLocation externalTaskId,
    BlockPos targetPos,
    int radius,
    int durationSeconds,
    String ioTag,
    @Nullable UUID operatorId,
    long createdGameTime,
    @Nullable UUID batchId,
    @Nullable BlockPos boxMin,
    @Nullable BlockPos boxMax,
    String extraArg,
    int extraCount,
    boolean forcePrecious,
    String sourceComputerKey,
    @Nullable UUID notifyPlayerId,
    @Nullable UUID jobId,
    @Nullable CompoundTag extraStackTag,
    @Nullable CompoundTag extraItemListTag
) {
    public enum OrderKind {
        MAID_TASK,        // 派遣女仆到目标区执行某类车万女仆任务模式（内置或第三方扩展）
        DEPOSIT,          // 主动按隙间标签卸货
        WITHDRAW,         // 主动按隙间标签取货
        MOVE_TO,          // 移动到指定位置并停留 N 秒
        BUILD_SCHEMATIC,  // v2 隐藏工种：蓝图建造工（多女仆协建 + 清场 + 缺料续建）
        LUMBERJACK,       // v2 隐藏工种：伐木造林工（砍树 + 自动补种）
        TERRAFORM_CLEAR,  // v2 隐藏工种：整地推平工（挖空清场）
        TERRAFORM_FILL,   // v2 隐藏工种：整地平铺/填坑工
        BLOCK_INTERACT,   // v2 隐藏工种：通用方块右键/潜行右键交互工
        COURIER_SORT;     // v2 隐藏工种：通用配货/分拣工

        public static OrderKind byName(String s) {
            for (OrderKind k : values()) {
                if (k.name().equalsIgnoreCase(s)) return k;
            }
            return MAID_TASK;
        }
    }

    /** 向后兼容 v1.0 构造器 */
    public StationTaskOrder(
        OrderKind kind,
        String modeKey,
        @Nullable ResourceLocation externalTaskId,
        BlockPos targetPos,
        int radius,
        int durationSeconds,
        String ioTag,
        @Nullable UUID operatorId,
        long createdGameTime
    ) {
        this(kind, modeKey, externalTaskId, targetPos, radius, durationSeconds, ioTag, operatorId, createdGameTime,
            null, null, null, "", 0, false, "", operatorId, null, null, null);
    }

    /** 向后兼容 v2.0 18参数构造器 */
    public StationTaskOrder(
        OrderKind kind,
        String modeKey,
        @Nullable ResourceLocation externalTaskId,
        BlockPos targetPos,
        int radius,
        int durationSeconds,
        String ioTag,
        @Nullable UUID operatorId,
        long createdGameTime,
        @Nullable UUID batchId,
        @Nullable BlockPos boxMin,
        @Nullable BlockPos boxMax,
        String extraArg,
        int extraCount,
        boolean forcePrecious,
        String sourceComputerKey,
        @Nullable UUID notifyPlayerId,
        @Nullable UUID jobId
    ) {
        this(kind, modeKey, externalTaskId, targetPos, radius, durationSeconds, ioTag, operatorId, createdGameTime,
            batchId, boxMin, boxMax, extraArg, extraCount, forcePrecious, sourceComputerKey, notifyPlayerId, jobId, null, null);
    }

    public StationTaskOrder withBatchAndJob(@Nullable UUID newBatchId, @Nullable UUID newJobId) {
        return new StationTaskOrder(
            kind, modeKey, externalTaskId, targetPos, radius, durationSeconds, ioTag, operatorId, createdGameTime,
            newBatchId != null ? newBatchId : batchId,
            boxMin, boxMax, extraArg, extraCount, forcePrecious, sourceComputerKey, notifyPlayerId,
            newJobId != null ? newJobId : jobId,
            extraStackTag,
            extraItemListTag
        );
    }

    public BlockPos effectiveMin() {
        if (boxMin != null && boxMax != null) {
            return new BlockPos(Math.min(boxMin.getX(), boxMax.getX()), Math.min(boxMin.getY(), boxMax.getY()), Math.min(boxMin.getZ(), boxMax.getZ()));
        }
        int r = Math.max(1, radius);
        return targetPos.offset(-r, -2, -r);
    }

    public BlockPos effectiveMax() {
        if (boxMin != null && boxMax != null) {
            return new BlockPos(Math.max(boxMin.getX(), boxMax.getX()), Math.max(boxMin.getY(), boxMax.getY()), Math.max(boxMin.getZ(), boxMax.getZ()));
        }
        int r = Math.max(1, radius);
        return targetPos.offset(r, 4, r);
    }

    /**
     * 用于 FIFO 队列队尾去重：若两条指令语义完全等价则不重复入队（多女仆协建同一 jobId 允许并存）。
     */
    public boolean isEquivalentTo(StationTaskOrder other) {
        if (other == null) return false;
        if (this.kind == OrderKind.BUILD_SCHEMATIC && this.jobId != null && Objects.equals(this.jobId, other.jobId)) {
            return false; // 同一蓝图的多女仆协建分单不得互相去重
        }
        return this.kind == other.kind
            && Objects.equals(this.modeKey, other.modeKey)
            && Objects.equals(this.externalTaskId, other.externalTaskId)
            && Objects.equals(this.targetPos, other.targetPos)
            && this.radius == other.radius
            && this.durationSeconds == other.durationSeconds
            && Objects.equals(this.ioTag, other.ioTag)
            && Objects.equals(this.boxMin, other.boxMin)
            && Objects.equals(this.boxMax, other.boxMax)
            && Objects.equals(this.extraArg, other.extraArg)
            && this.extraCount == other.extraCount
            && Objects.equals(this.extraStackTag, other.extraStackTag)
            && Objects.equals(this.extraItemListTag, other.extraItemListTag);
    }

    public CompoundTag save() {
        CompoundTag tag = new CompoundTag();
        tag.putString("Kind", kind.name());
        tag.putString("ModeKey", modeKey == null ? "" : modeKey);
        if (externalTaskId != null) tag.putString("ExternalTaskId", externalTaskId.toString());
        tag.putLong("TargetPos", targetPos.asLong());
        tag.putInt("Radius", radius);
        tag.putInt("DurationSeconds", durationSeconds);
        tag.putString("IoTag", ioTag == null ? "" : ioTag);
        if (operatorId != null) tag.putUUID("OperatorId", operatorId);
        tag.putLong("CreatedAt", createdGameTime);
        if (batchId != null) tag.putUUID("BatchId", batchId);
        if (boxMin != null && boxMax != null) {
            tag.putLong("BoxMin", boxMin.asLong());
            tag.putLong("BoxMax", boxMax.asLong());
        }
        if (extraArg != null && !extraArg.isEmpty()) tag.putString("ExtraArg", extraArg);
        if (extraCount != 0) tag.putInt("ExtraCount", extraCount);
        if (forcePrecious) tag.putBoolean("ForcePrecious", true);
        if (sourceComputerKey != null && !sourceComputerKey.isEmpty()) tag.putString("SourceComp", sourceComputerKey);
        if (notifyPlayerId != null) tag.putUUID("NotifyPlayer", notifyPlayerId);
        if (jobId != null) tag.putUUID("JobId", jobId);
        if (extraStackTag != null && !extraStackTag.isEmpty()) tag.put("ExtraStack", extraStackTag.copy());
        if (extraItemListTag != null && !extraItemListTag.isEmpty()) tag.put("ExtraItemList", extraItemListTag.copy());
        return tag;
    }

    public static StationTaskOrder load(CompoundTag tag) {
        OrderKind kind = OrderKind.byName(tag.getString("Kind"));
        String modeKey = tag.getString("ModeKey");
        ResourceLocation extId = tag.contains("ExternalTaskId")
            ? ResourceLocation.tryParse(tag.getString("ExternalTaskId"))
            : null;
        BlockPos pos = BlockPos.of(tag.getLong("TargetPos"));
        int radius = Math.max(1, tag.getInt("Radius"));
        int duration = Math.max(0, tag.getInt("DurationSeconds"));
        String ioTag = tag.getString("IoTag");
        UUID op = tag.hasUUID("OperatorId") ? tag.getUUID("OperatorId") : null;
        long created = tag.getLong("CreatedAt");
        UUID batch = tag.hasUUID("BatchId") ? tag.getUUID("BatchId") : null;
        BlockPos bMin = tag.contains("BoxMin") ? BlockPos.of(tag.getLong("BoxMin")) : null;
        BlockPos bMax = tag.contains("BoxMax") ? BlockPos.of(tag.getLong("BoxMax")) : null;
        String extra = tag.getString("ExtraArg");
        int extraCnt = tag.getInt("ExtraCount");
        boolean forceP = tag.getBoolean("ForcePrecious");
        String srcComp = tag.getString("SourceComp");
        UUID notifyP = tag.hasUUID("NotifyPlayer") ? tag.getUUID("NotifyPlayer") : op;
        UUID job = tag.hasUUID("JobId") ? tag.getUUID("JobId") : null;
        CompoundTag extraStack = tag.contains("ExtraStack", CompoundTag.TAG_COMPOUND) ? tag.getCompound("ExtraStack").copy() : null;
        CompoundTag extraList = tag.contains("ExtraItemList", CompoundTag.TAG_COMPOUND) ? tag.getCompound("ExtraItemList").copy() : null;
        return new StationTaskOrder(kind, modeKey, extId, pos, radius, duration, ioTag, op, created,
            batch, bMin, bMax, extra, extraCnt, forceP, srcComp, notifyP, job, extraStack, extraList);
    }
}
