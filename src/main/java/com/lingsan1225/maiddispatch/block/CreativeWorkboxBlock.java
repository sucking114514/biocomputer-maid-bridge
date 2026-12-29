package com.lingsan1225.maiddispatch.block;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import org.jetbrains.annotations.Nullable;

/**
 * 创造工作箱（纯工作区后端无限取/存容器）：
 * <ul>
 *   <li>无玩家复杂右键 GUI，仅创造物品栏获取、无生存合成配方；</li>
 *   <li>放入女仆工作区或被女仆「隙间」绑定后，可供女仆无限按需取货/配装与无限兜底存货；</li>
 *   <li>支持漏斗/管道无限输入销毁，但常规抽货接口返回空，彻底杜绝整箱抽货或仓库搬家死循环。</li>
 * </ul>
 */
public class CreativeWorkboxBlock extends BaseEntityBlock {
    public static final MapCodec<CreativeWorkboxBlock> CODEC = simpleCodec(CreativeWorkboxBlock::new);

    public CreativeWorkboxBlock(Properties properties) {
        super(properties);
    }

    @Override
    protected MapCodec<? extends BaseEntityBlock> codec() {
        return CODEC;
    }

    @Override
    public RenderShape getRenderShape(BlockState state) {
        return RenderShape.MODEL;
    }

    @Nullable
    @Override
    public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return new CreativeWorkboxBlockEntity(pos, state);
    }

    @Override
    protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hitResult) {
        if (!level.isClientSide) {
            player.displayClientMessage(Component.translatable("message.biocomputer_maid_bridge.creative_workbox_hint"), true);
        }
        return InteractionResult.sidedSuccess(level.isClientSide);
    }
}
