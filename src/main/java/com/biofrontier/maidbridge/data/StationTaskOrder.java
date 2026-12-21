package com.biofrontier.maidbridge.data;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/**
 * 休息站队列和女仆执行器之间传递的单条任务指令。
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
    long createdGameTime
) {
    public enum OrderKind {
        MAID_TASK,      // 派遣女仆到目标区执行某类车万女仆任务模式（内置或第三方扩展）
        DEPOSIT,        // 主动按隙间标签卸货
        WITHDRAW,       // 主动按隙间标签取货
        MOVE_TO;        // 移动到指定位置并停留 N 秒

        public static OrderKind byName(String s) {
            for (OrderKind k : values()) {
                if (k.name().equalsIgnoreCase(s)) return k;
            }
            return MAID_TASK;
        }
    }

    /**
     * 用于 FIFO 队列队尾去重：若两条指令语义完全等价则不重复入队。
     */
    public boolean isEquivalentTo(StationTaskOrder other) {
        if (other == null) return false;
        return this.kind == other.kind
            && Objects.equals(this.modeKey, other.modeKey)
            && Objects.equals(this.externalTaskId, other.externalTaskId)
            && Objects.equals(this.targetPos, other.targetPos)
            && this.radius == other.radius
            && this.durationSeconds == other.durationSeconds
            && Objects.equals(this.ioTag, other.ioTag);
    }

    public CompoundTag save() {
        CompoundTag tag = new CompoundTag();
        tag.putString("Kind", kind.name());
        tag.putString("ModeKey", modeKey == null ? "" : modeKey);
        if (externalTaskId != null) {
            tag.putString("ExternalTaskId", externalTaskId.toString());
        }
        tag.putLong("TargetPos", targetPos.asLong());
        tag.putInt("Radius", radius);
        tag.putInt("DurationSeconds", durationSeconds);
        tag.putString("IoTag", ioTag == null ? "" : ioTag);
        if (operatorId != null) {
            tag.putUUID("OperatorId", operatorId);
        }
        tag.putLong("CreatedAt", createdGameTime);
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
        return new StationTaskOrder(kind, modeKey, extId, pos, radius, duration, ioTag, op, created);
    }
}
