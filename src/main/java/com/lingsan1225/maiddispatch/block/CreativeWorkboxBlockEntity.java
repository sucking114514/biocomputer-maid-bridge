package com.lingsan1225.maiddispatch.block;

import com.lingsan1225.maiddispatch.registry.ModBlockEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.items.IItemHandler;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 创造工作箱方块实体：
 * 暴露只进不出的无限吸收 {@link IItemHandler}（防死循环与整型溢出），
 * 并由女仆工作区路由、合成引擎与军械库识别为无限按需补给源。
 */
public class CreativeWorkboxBlockEntity extends BlockEntity {
    private final IItemHandler itemHandler = new CreativeSinkItemHandler();

    public CreativeWorkboxBlockEntity(BlockPos pos, BlockState state) {
        super(ModBlockEntities.CREATIVE_WORKBOX.get(), pos, state);
    }

    public IItemHandler getItemHandler() {
        return itemHandler;
    }

    public static boolean isCreativeHandler(@Nullable IItemHandler handler) {
        return handler instanceof CreativeSinkItemHandler;
    }

    public static boolean isCreativeWorkbox(@Nullable ServerLevel level, @Nullable BlockPos pos) {
        return level != null && pos != null && level.isLoaded(pos)
            && level.getBlockEntity(pos) instanceof CreativeWorkboxBlockEntity;
    }

    /**
     * 安全无限吸收处理器：
     * - getSlots() = 1，getStackInSlot(0) 恒为空，extractItem 恒返回空（防漏斗/管道/整箱搬家/库存扫描陷入死循环或溢出）；
     * - isItemValid 恒为 true，insertItem 恒返回空（无限吸收任意物品）。
     */
    public static final class CreativeSinkItemHandler implements IItemHandler {
        @Override
        public int getSlots() {
            return 1;
        }

        @Override
        public @NotNull ItemStack getStackInSlot(int slot) {
            return ItemStack.EMPTY;
        }

        @Override
        public @NotNull ItemStack insertItem(int slot, @NotNull ItemStack stack, boolean simulate) {
            return ItemStack.EMPTY;
        }

        @Override
        public @NotNull ItemStack extractItem(int slot, int amount, boolean simulate) {
            return ItemStack.EMPTY;
        }

        @Override
        public int getSlotLimit(int slot) {
            return 64;
        }

        @Override
        public boolean isItemValid(int slot, @NotNull ItemStack stack) {
            return true;
        }
    }
}
