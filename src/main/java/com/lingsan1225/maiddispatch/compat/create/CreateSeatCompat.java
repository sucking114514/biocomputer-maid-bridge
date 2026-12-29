package com.lingsan1225.maiddispatch.compat.create;

import com.simibubi.create.content.contraptions.actors.seat.SeatBlock;
import com.simibubi.create.content.contraptions.actors.seat.SeatEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;

/**
 * 机械动力（Create）坐垫软兼容桥接类。
 * 仅在 {@code ModCompat.isCreateLoaded() == true} 时才允许调用，避免未安装 Create 时触发类加载。
 */
public final class CreateSeatCompat {
    private CreateSeatCompat() {}

    /**
     * 严格仅限机械动力原版 16 色坐垫（排除 Create: Interiors 等子类椅子）。
     */
    public static boolean isCreateOriginalSeat(Level level, BlockPos pos) {
        if (!level.isLoaded(pos)) return false;
        Block b = level.getBlockState(pos).getBlock();
        return b instanceof SeatBlock && "create".equals(BuiltInRegistries.BLOCK.getKey(b).getNamespace());
    }

    public static boolean isAnyCreateSeatBlock(Block block) {
        return block instanceof SeatBlock;
    }

    public static boolean isSeatOccupied(ServerLevel level, BlockPos pos) {
        return SeatBlock.isSeatOccupied(level, pos);
    }

    public static void sitDown(ServerLevel level, BlockPos pos, Entity entity) {
        SeatBlock.sitDown(level, pos, entity);
    }

    public static boolean isCreateSeatEntity(Entity entity) {
        return entity instanceof SeatEntity;
    }

    public static boolean isSittingOnCreateSeat(Entity passenger, BlockPos seatPos) {
        Entity vehicle = passenger.getVehicle();
        return vehicle instanceof SeatEntity && seatPos.equals(vehicle.blockPosition());
    }

    public static void discardIfCreateSeatEntity(Entity vehicle) {
        if (vehicle instanceof SeatEntity) {
            vehicle.discard();
        }
    }
}
