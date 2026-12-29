package com.lingsan1225.maiddispatch.block;

import com.lingsan1225.maiddispatch.registry.ModBlockEntities;
import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import java.util.HashSet;
import java.util.Set;
import org.jetbrains.annotations.Nullable;

/**
 * 2宽 × 1深 × 2高「女仆休息站」一体多方块。
 * 正面视角：
 * - 左上：复古尖顶布谷鸟时钟小屋
 * - 右上：轻薄黄铜电子显示屏 + 紫晶天线
 * - 下两格：樱花木色精装矮柜（左双抽屉、右单开门 + 探出台面）
 */
public class MaidRestStationBlock extends BaseEntityBlock {
    public static final MapCodec<MaidRestStationBlock> CODEC = simpleCodec(MaidRestStationBlock::new);
    public static final DirectionProperty FACING = HorizontalDirectionalBlock.FACING;
    public static final EnumProperty<StationPart> PART = EnumProperty.create("part", StationPart.class);
    public static final EnumProperty<AlertState> ALERT = EnumProperty.create("alert", AlertState.class);

    // 精致非满格碰撞箱（按 SOUTH 朝向定义，再旋转到四向）
    private static final VoxelShape SHAPE_BOTTOM_CABINET = Shapes.or(
        Block.box(0.5, 0, 1.5, 15.5, 14, 14.5),   // 樱花木柜体
        Block.box(0, 14, 0.5, 16, 16, 15.5)       // 探出立体台面
    );
    private static final VoxelShape SHAPE_TOP_CLOCK = Shapes.or(
        Block.box(3, 0, 3.5, 13, 11, 12.5),       // 布谷鸟钟塔主体
        Block.box(1.5, 10.5, 2.5, 14.5, 15.5, 13.5) // 斜坡尖顶屋檐外框
    );
    private static final VoxelShape SHAPE_TOP_SCREEN_NS = Shapes.or(
        Block.box(2, 0, 6, 14, 2, 10),            // 黄铜双支脚底座
        Block.box(1.5, 2, 5.5, 14.5, 13.5, 10.5), // 轻薄黄铜电子屏
        Block.box(12.5, 13.5, 7.5, 13.5, 16, 8.5) // 紫晶小天线
    );
    private static final VoxelShape SHAPE_TOP_SCREEN_EW = Shapes.or(
        Block.box(6, 0, 2, 10, 2, 14),
        Block.box(5.5, 2, 1.5, 10.5, 13.5, 14.5),
        Block.box(7.5, 13.5, 12.5, 8.5, 16, 13.5)
    );

    public MaidRestStationBlock(Properties properties) {
        super(properties);
        this.registerDefaultState(this.stateDefinition.any()
            .setValue(FACING, Direction.SOUTH)
            .setValue(PART, StationPart.BOTTOM_LEFT)
            .setValue(ALERT, AlertState.NONE));
    }

    @Override
    protected MapCodec<? extends BaseEntityBlock> codec() {
        return CODEC;
    }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACING, PART, ALERT);
    }

    @Override
    public RenderShape getRenderShape(BlockState state) {
        return RenderShape.MODEL;
    }

    @Override
    protected VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        StationPart part = state.getValue(PART);
        Direction facing = state.getValue(FACING);
        return switch (part) {
            case BOTTOM_LEFT, BOTTOM_RIGHT -> SHAPE_BOTTOM_CABINET;
            case TOP_LEFT -> SHAPE_TOP_CLOCK;
            case TOP_RIGHT -> (facing.getAxis() == Direction.Axis.Z) ? SHAPE_TOP_SCREEN_NS : SHAPE_TOP_SCREEN_EW;
        };
    }

    /**
     * 从正面看休息站时，向左->右的水平方向。
     */
    public static Direction getRightDirection(Direction facing) {
        return facing.getCounterClockWise();
    }

    /**
     * 给定 4 个子格中的任意一格坐标与状态，推算主格（BOTTOM_LEFT）坐标。
     */
    public static BlockPos getMasterPos(BlockPos pos, BlockState state) {
        StationPart part = state.getValue(PART);
        if (part.isMaster()) return pos;
        Direction right = getRightDirection(state.getValue(FACING));
        return pos.relative(right.getOpposite(), part.rightOffset()).below(part.upOffset());
    }

    /**
     * 给定主格坐标与正面朝向，推算指定子格坐标。
     */
    public static BlockPos getPartPos(BlockPos masterPos, Direction facing, StationPart part) {
        Direction right = getRightDirection(facing);
        return masterPos.relative(right, part.rightOffset()).above(part.upOffset());
    }

    @Nullable
    @Override
    public BlockState getStateForPlacement(BlockPlaceContext ctx) {
        Direction facing = ctx.getHorizontalDirection().getOpposite();
        BlockPos masterPos = ctx.getClickedPos();
        Level level = ctx.getLevel();

        for (StationPart part : StationPart.values()) {
            BlockPos target = getPartPos(masterPos, facing, part);
            if (!level.isInWorldBounds(target)) return null;
            if (!level.getBlockState(target).canBeReplaced(ctx)) return null;
        }
        return this.defaultBlockState()
            .setValue(FACING, facing)
            .setValue(PART, StationPart.BOTTOM_LEFT)
            .setValue(ALERT, AlertState.NONE);
    }

    @Override
    public void setPlacedBy(Level level, BlockPos pos, BlockState state, @Nullable LivingEntity placer, ItemStack stack) {
        super.setPlacedBy(level, pos, state, placer, stack);
        if (level.isClientSide) return;

        Direction facing = state.getValue(FACING);
        for (StationPart part : StationPart.values()) {
            if (part.isMaster()) continue;
            BlockPos target = getPartPos(pos, facing, part);
            level.setBlock(target, state.setValue(PART, part), Block.UPDATE_ALL);
        }

        if (level.getBlockEntity(pos) instanceof MaidRestStationBlockEntity be) {
            if (placer instanceof Player player) {
                be.setOwner(player.getUUID(), player.getGameProfile().getName());
            }
            if (level instanceof ServerLevel sl) {
                be.onStationInitialized(sl);
            }
        }
    }

    /** 正在连带清理其余子格的主格坐标集合，防止 playerWillDestroy / onRemove 相互触发重复掉落 */
    private static final ThreadLocal<Set<BlockPos>> CLEARING_MASTERS = ThreadLocal.withInitial(HashSet::new);

    @Override
    public BlockState playerWillDestroy(Level level, BlockPos pos, BlockState state, Player player) {
        if (!level.isClientSide) {
            BlockPos masterPos = getMasterPos(pos, state);
            BlockState masterState = level.getBlockState(masterPos);
            if (masterState.getBlock() instanceof MaidRestStationBlock) {
                Direction facing = masterState.getValue(FACING);
                // 生存模式破坏任意从格时，手动把主格掉落物生成出来；破坏主格则交由原版 playerDestroy 走掉落表
                boolean dropLoot = !player.isCreative();
                if (dropLoot && !state.getValue(PART).isMaster()) {
                    Block.dropResources(masterState, level, masterPos, level.getBlockEntity(masterPos), player, player.getMainHandItem());
                }
                Set<BlockPos> clearing = CLEARING_MASTERS.get();
                clearing.add(masterPos);
                try {
                    for (StationPart part : StationPart.values()) {
                        BlockPos p = getPartPos(masterPos, facing, part);
                        if (!p.equals(pos) && level.getBlockState(p).getBlock() instanceof MaidRestStationBlock) {
                            level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL | Block.UPDATE_SUPPRESS_DROPS);
                        }
                    }
                } finally {
                    clearing.remove(masterPos);
                }
            }
        }
        return super.playerWillDestroy(level, pos, state, player);
    }

    @Override
    protected void onRemove(BlockState state, Level level, BlockPos pos, BlockState newState, boolean movedByPiston) {
        if (!state.is(newState.getBlock())) {
            if (!level.isClientSide) {
                BlockPos masterPos = getMasterPos(pos, state);
                if (state.getValue(PART).isMaster()) {
                    if (level.getBlockEntity(pos) instanceof MaidRestStationBlockEntity be && level instanceof ServerLevel sl) {
                        be.onStationBroken(sl);
                    }
                    // 主格被拆除时，在保护锁下静默清理其余 3 个从格
                    Set<BlockPos> clearing = CLEARING_MASTERS.get();
                    if (clearing.add(masterPos)) {
                        try {
                            Direction facing = state.getValue(FACING);
                            for (StationPart part : StationPart.values()) {
                                BlockPos p = getPartPos(masterPos, facing, part);
                                if (!p.equals(pos) && level.getBlockState(p).getBlock() instanceof MaidRestStationBlock) {
                                    level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL | Block.UPDATE_SUPPRESS_DROPS);
                                }
                            }
                        } finally {
                            clearing.remove(masterPos);
                        }
                    }
                } else {
                    // 非玩家途径（如钻头/部署器/爆炸/第三方模组）直接破坏从格时：
                    // 通过 destroyBlock(masterPos, true) 触发主格正常掉落 1 个本体并联动清理其余残格，彻底防止本体蒸发
                    Set<BlockPos> clearing = CLEARING_MASTERS.get();
                    if (!clearing.contains(masterPos)
                        && level.getBlockState(masterPos).getBlock() instanceof MaidRestStationBlock) {
                        level.destroyBlock(masterPos, true);
                    }
                }
            }
            super.onRemove(state, level, pos, newState, movedByPiston);
        }
    }

    @Override
    protected void neighborChanged(BlockState state, Level level, BlockPos pos, Block neighborBlock, BlockPos neighborPos, boolean movedByPiston) {
        super.neighborChanged(state, level, pos, neighborBlock, neighborPos, movedByPiston);
        if (!level.isClientSide && state.getValue(PART).isBottom()) {
            BlockPos masterPos = getMasterPos(pos, state);
            if (level.getBlockEntity(masterPos) instanceof MaidRestStationBlockEntity be && level instanceof ServerLevel sl) {
                be.scheduleSeatRescan(sl);
            }
        }
    }

    @Override
    protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hitResult) {
        if (level.isClientSide) {
            return InteractionResult.SUCCESS;
        }
        BlockPos masterPos = getMasterPos(pos, state);
        if (level.getBlockEntity(masterPos) instanceof MaidRestStationBlockEntity be && player instanceof ServerPlayer sp) {
            if (!be.canOperatorAccess(sp.getUUID())) {
                sp.displayClientMessage(Component.translatable("message.biocomputer_maid_bridge.no_permission"), true);
                return InteractionResult.CONSUME;
            }
            be.openGuiFor(sp);
            return InteractionResult.CONSUME;
        }
        return InteractionResult.PASS;
    }

    @Override
    protected boolean hasAnalogOutputSignal(BlockState state) {
        return state.getValue(PART).isBottom();
    }

    @Override
    protected int getAnalogOutputSignal(BlockState state, Level level, BlockPos pos) {
        if (!state.getValue(PART).isBottom()) return 0;
        BlockPos masterPos = getMasterPos(pos, state);
        if (level.getBlockEntity(masterPos) instanceof MaidRestStationBlockEntity be) {
            return be.getAlertState().comparatorSignal();
        }
        return 0;
    }

    @Nullable
    @Override
    public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return state.getValue(PART).isMaster() ? new MaidRestStationBlockEntity(pos, state) : null;
    }

    @Nullable
    @Override
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(Level level, BlockState state, BlockEntityType<T> type) {
        if (level.isClientSide || !state.getValue(PART).isMaster()) return null;
        return createTickerHelper(type, ModBlockEntities.MAID_REST_STATION.get(), MaidRestStationBlockEntity::serverTick);
    }

    @Override
    protected BlockState rotate(BlockState state, Rotation rotation) {
        return state.setValue(FACING, rotation.rotate(state.getValue(FACING)));
    }

    @Override
    protected BlockState mirror(BlockState state, Mirror mirror) {
        return state.rotate(mirror.getRotation(state.getValue(FACING)));
    }
}
