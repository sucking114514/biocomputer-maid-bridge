package com.lingsan1225.maiddispatch.maid;

import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.lingsan1225.maiddispatch.compat.create.CreateSeatCompat;
import com.github.tartaricacid.touhoulittlemaid.entity.item.EntityChair;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * 女仆休息站统一双坐垫引擎（零 Create 硬依赖）：
 * <ul>
 *   <li>当安装机械动力（Create）时，支持机械动力原版 16 色坐垫（{@code create:SeatBlock}）；</li>
 *   <li>无论是否安装 Create，始终支持车万女仆自带坐垫实体（{@code touhou_little_maid:chair} / {@link EntityChair}），
 *       且两者可自由混铺，互不冲突；</li>
 *   <li>被休息站纳入工位的 {@link EntityChair} 会自动关闭 {@code tameableCanRide} 防止路过的女仆被自动吸回卡死，
 *       统一由休息站与 {@link TerminalBehavior} 显式控制上座与离座。</li>
 * </ul>
 */
public final class StationSeatHelper {
    private StationSeatHelper() {}

    /**
     * 判断给定坐标是否存在有效休息站工位（机械动力原版坐垫 OR 车万女仆坐垫实体）。
     */
    public static boolean isValidStationSeat(Level level, BlockPos pos) {
        if (!level.isLoaded(pos)) return false;
        if (ModCompat.isCreateLoaded() && CreateSeatCompat.isCreateOriginalSeat(level, pos)) {
            return true;
        }
        return findTouhouChairAt(level, pos) != null;
    }

    /**
     * 判断坐标是否处于任意坐垫方块或车万女仆坐垫上（供下座/跃迁避让安全点使用）。
     */
    public static boolean isAnySeatAt(Level level, BlockPos pos) {
        if (!level.isLoaded(pos)) return false;
        Block b = level.getBlockState(pos).getBlock();
        if (ModCompat.isCreateLoaded() && CreateSeatCompat.isAnyCreateSeatBlock(b)) {
            return true;
        }
        return findTouhouChairAt(level, pos) != null;
    }

    /**
     * 查找落在给定方块坐标上的车万女仆坐垫实体（{@link EntityChair}）。
     */
    @Nullable
    public static EntityChair findTouhouChairAt(Level level, BlockPos pos) {
        if (!level.isLoaded(pos)) return null;
        AABB box = new AABB(pos).inflate(0.12, 0.35, 0.12);
        List<EntityChair> chairs = level.getEntitiesOfClass(EntityChair.class, box, c ->
            c.isAlive() && c.blockPosition().equals(pos)
        );
        if (!chairs.isEmpty()) {
            return chairs.getFirst();
        }
        // 兼容玩家未对齐格心微偏放置的坐垫（中心落在本格 X/Z 范围内且 Y 接近）
        List<EntityChair> nearby = level.getEntitiesOfClass(EntityChair.class, box, c ->
            c.isAlive()
                && Math.floor(c.getX()) == pos.getX()
                && Math.floor(c.getZ()) == pos.getZ()
                && Math.abs(c.getY() - pos.getY()) <= 0.65
        );
        return nearby.isEmpty() ? null : nearby.getFirst();
    }

    /**
     * 休息站扫描接管该工位的车万女仆坐垫：关闭其自动吸人属性，防止女仆出勤路过时被强制吸回去。
     */
    public static void claimSeatIfTouhouChair(ServerLevel level, BlockPos seatPos) {
        EntityChair chair = findTouhouChairAt(level, seatPos);
        if (chair != null && chair.isTameableCanRide()) {
            chair.setTameableCanRide(false);
        }
    }

    public static boolean isSeatOccupied(ServerLevel level, BlockPos seatPos) {
        if (ModCompat.isCreateLoaded() && CreateSeatCompat.isCreateOriginalSeat(level, seatPos)) {
            return CreateSeatCompat.isSeatOccupied(level, seatPos);
        }
        EntityChair chair = findTouhouChairAt(level, seatPos);
        return chair != null && chair.hasPassenger();
    }

    public static boolean sitMaidDown(ServerLevel level, BlockPos seatPos, EntityMaid maid) {
        if (ModCompat.isCreateLoaded() && CreateSeatCompat.isCreateOriginalSeat(level, seatPos)) {
            if (!CreateSeatCompat.isSeatOccupied(level, seatPos)) {
                CreateSeatCompat.sitDown(level, seatPos, maid);
                return true;
            }
            return false;
        }
        EntityChair chair = findTouhouChairAt(level, seatPos);
        if (chair != null && !chair.hasPassenger()) {
            if (chair.isTameableCanRide()) {
                chair.setTameableCanRide(false);
            }
            maid.teleportTo(chair.getX(), chair.getY() + 0.1, chair.getZ());
            return maid.startRiding(chair, true);
        }
        return false;
    }

    public static boolean isSittingOnBoundSeat(EntityMaid maid, @Nullable BlockPos seatPos) {
        if (seatPos == null || !maid.isPassenger()) return false;
        Entity vehicle = maid.getVehicle();
        if (vehicle == null) return false;
        if (ModCompat.isCreateLoaded() && CreateSeatCompat.isSittingOnCreateSeat(maid, seatPos)) {
            return true;
        }
        if (vehicle instanceof EntityChair chair) {
            return chair.blockPosition().equals(seatPos)
                || chair.distanceToSqr(seatPos.getX() + 0.5, seatPos.getY() + 0.2, seatPos.getZ() + 0.5) <= 1.25;
        }
        return false;
    }

    /**
     * 下座清理骑乘载体：
     * - Create 临时 {@code SeatEntity} 需 discard 销毁；
     * - 车万女仆 {@link EntityChair} 是玩家放置的实体坐垫，绝不销毁！
     */
    public static void cleanupVehicleAfterDismount(@Nullable Entity vehicle) {
        if (vehicle == null) return;
        if (ModCompat.isCreateLoaded()) {
            CreateSeatCompat.discardIfCreateSeatEntity(vehicle);
        }
    }
}
