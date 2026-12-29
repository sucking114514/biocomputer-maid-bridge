package com.lingsan1225.maiddispatch.maid;

import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.data.MaidTerminalData;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.portal.DimensionTransition;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * 休息站「隙间跃迁升级」跨维度 & 超远距调度工具（100% 原生 API，零 Mixin）：
 * - 近走远传：同维度、≤80 格且沿途区块已加载 → 步行出勤；否则触发紫金隙间跃迁；
 * - 跨维度传送：调用 MC 1.21.1 原生 {@link Entity#changeDimension(DimensionTransition)}，
 *   并在传送后把 {@link MaidTerminalData} 与 SchedulePos 完整续挂到返回的新 {@link EntityMaid} 实例；
 * - 短时区块加载保底：当老家休息站区块暂时休眠时，按需短时读取区块完成查站/返航归位，避免永久强制加载泄漏。
 */
public final class StationWarpHelper {
    public static final double WALK_MAX_DISTANCE = 80.0;
    public static final double WALK_MAX_DISTANCE_SQR = WALK_MAX_DISTANCE * WALK_MAX_DISTANCE;
    private static final Map<EntityMaid, WeakReference<EntityMaid>> MAIN_HAND_EQUIP_REFRESHED = new WeakHashMap<>();

    private StationWarpHelper() {}

    /**
     * 服务端重触发女仆主手装备通知（触发 TLM MaidEquipEvent）：
     * 跨维实体重建（restoreFrom）或区块/存档重载后，TaCZ 等模组依赖该事件初始化 ShooterDataHolder.currentGunId；
     * 仅通过原版/TLM 公开 API 重写主手物品副本，零硬依赖、零 Mixin。
     */
    public static void refreshMainHandEquip(@Nullable EntityMaid maid) {
        if (maid == null || maid.level().isClientSide()) return;
        ItemStack mainHand = maid.getMainHandItem();
        if (mainHand.isEmpty()) return;
        maid.setItemSlot(EquipmentSlot.MAINHAND, mainHand.copy());
        synchronized (MAIN_HAND_EQUIP_REFRESHED) {
            MAIN_HAND_EQUIP_REFRESHED.put(maid, new WeakReference<>(maid));
        }
    }

    /**
     * 按实体实例去重地确保主手装备事件至少触发过一次（用于区块卸载重载或重新进入存档后的枪械模式兜底）。
     */
    public static void ensureMainHandEquipRefreshed(@Nullable EntityMaid maid) {
        if (maid == null || maid.level().isClientSide() || maid.getMainHandItem().isEmpty()) return;
        synchronized (MAIN_HAND_EQUIP_REFRESHED) {
            WeakReference<EntityMaid> ref = MAIN_HAND_EQUIP_REFRESHED.get(maid);
            if (ref != null && ref.get() == maid) {
                return;
            }
        }
        refreshMainHandEquip(maid);
    }

    /**
     * 跨维度按 UUID 查找女仆实体（优先查 preferredLevel，再遍历全服所有已加载维度）。
     */
    @Nullable
    public static EntityMaid findMaidAcrossDimensions(@Nullable MinecraftServer server, @Nullable UUID maidUuid, @Nullable ServerLevel preferredLevel) {
        if (maidUuid == null) return null;
        if (preferredLevel != null) {
            Entity e = preferredLevel.getEntity(maidUuid);
            if (e instanceof EntityMaid m) return m;
        }
        if (server == null) return null;
        for (ServerLevel lvl : server.getAllLevels()) {
            if (lvl == preferredLevel) continue;
            Entity e = lvl.getEntity(maidUuid);
            if (e instanceof EntityMaid m) return m;
        }
        return null;
    }

    /**
     * 解析指定维度与坐标上的女仆休息站；当 {@code allowBriefLoad} 为 true 且区块暂未加载时，短时触达区块加载以完成跨维出单或返航。
     */
    @Nullable
    public static MaidRestStationBlockEntity resolveStation(
        @Nullable MinecraftServer server,
        @Nullable ResourceLocation dimId,
        @Nullable BlockPos stationPos,
        boolean allowBriefLoad
    ) {
        if (server == null || dimId == null || stationPos == null) return null;
        ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
        if (level == null) return null;
        if (!level.isLoaded(stationPos)) {
            if (!allowBriefLoad) return null;
            // 短时按需触发单区块加载，不注册永久强制加载 ticket
            level.getChunk(stationPos);
        }
        return level.getBlockEntity(stationPos) instanceof MaidRestStationBlockEntity be ? be : null;
    }

    @Nullable
    public static ServerLevel resolveLevel(@Nullable MinecraftServer server, @Nullable ResourceLocation dimId) {
        if (server == null || dimId == null) return null;
        return server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
    }

    /**
     * 判定是否需要触发「隙间跃迁」：
     * - 不同维度 → true；
     * - 同维度距离 > 80 格 → true；
     * - 同维度目标格或中点所在区块未加载 → true；
     * - 否则返回 false（保持步行出勤沉浸感）。
     */
    public static boolean shouldWarpToTarget(ServerLevel maidLevel, EntityMaid maid, ServerLevel targetLevel, BlockPos targetPos) {
        if (!maidLevel.dimension().equals(targetLevel.dimension())) {
            return true;
        }
        double distSqr = maid.distanceToSqr(targetPos.getX() + 0.5, targetPos.getY() + 0.5, targetPos.getZ() + 0.5);
        if (distSqr > WALK_MAX_DISTANCE_SQR) {
            return true;
        }
        if (!targetLevel.isLoaded(targetPos)) {
            return true;
        }
        BlockPos mid = new BlockPos(
            (maid.getBlockX() + targetPos.getX()) / 2,
            (maid.getBlockY() + targetPos.getY()) / 2,
            (maid.getBlockZ() + targetPos.getZ()) / 2
        );
        return !targetLevel.isLoaded(mid);
    }

    /**
     * 在目标点附近搜寻一个 2 格净空、脚下可承重、远离岩浆/虚空的安全落脚点；
     * 局部搜寻失败后会在允许边界内向下探测实心安全地面，若仍无安全落点返回 null（绝不把女仆传至空中或岩浆上方）。
     */
    @Nullable
    public static BlockPos findSafeWarpPos(ServerLevel targetLevel, BlockPos preferred) {
        targetLevel.getChunk(preferred);
        int minY = targetLevel.getMinBuildHeight() + 1;
        int maxY = targetLevel.getMaxBuildHeight() - 3;
        BlockPos clamped = new BlockPos(preferred.getX(), Math.max(minY, Math.min(maxY, preferred.getY())), preferred.getZ());

        if (isSafeWarpStandPos(targetLevel, clamped)) {
            return clamped;
        }
        for (int r = 1; r <= 5; r++) {
            for (int dy = 0; dy <= 3; dy++) {
                int[] yOffsets = dy == 0 ? new int[]{0} : new int[]{dy, -dy};
                for (int yOff : yOffsets) {
                    for (int dx = -r; dx <= r; dx++) {
                        for (int dz = -r; dz <= r; dz++) {
                            if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                            BlockPos cand = clamped.offset(dx, yOff, dz);
                            if (cand.getY() < minY || cand.getY() > maxY) continue;
                            if (isSafeWarpStandPos(targetLevel, cand)) {
                                return cand.immutable();
                            }
                        }
                    }
                }
            }
        }
        // 局部失败（如玩家飞行/悬停高空）：向下探测最多 32 格寻找安全实心地面
        int probeMinY = Math.max(minY, clamped.getY() - 32);
        for (int r = 0; r <= 3; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    for (int y = clamped.getY() - 1; y >= probeMinY; y--) {
                        BlockPos cand = new BlockPos(clamped.getX() + dx, y, clamped.getZ() + dz);
                        if (isSafeWarpStandPos(targetLevel, cand)) {
                            return cand.immutable();
                        }
                    }
                }
            }
        }
        return null;
    }

    /**
     * 判断脚部格是否允许女仆安全站立（放行空气、可替换草花、≤4 层积雪、地毯与下半砖，防止雪地误判窒息或坠崖）。
     */
    public static boolean isPassableStandFeet(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return false;
        BlockState st = level.getBlockState(pos);
        if (st.getFluidState().is(Fluids.LAVA) || st.getFluidState().is(Fluids.FLOWING_LAVA)) return false;
        if (st.getCollisionShape(level, pos).isEmpty()) return true;
        if (st.getBlock() instanceof SnowLayerBlock && st.hasProperty(SnowLayerBlock.LAYERS)) {
            return st.getValue(SnowLayerBlock.LAYERS) <= 4;
        }
        if (st.getBlock() instanceof CarpetBlock) return true;
        if (st.getBlock() instanceof SlabBlock && st.hasProperty(SlabBlock.TYPE)) {
            return st.getValue(SlabBlock.TYPE) == SlabType.BOTTOM;
        }
        return false;
    }

    /**
     * 判断头部格是否通畅不窒息（无碰撞体且非岩浆）。
     */
    public static boolean isPassableStandHead(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return false;
        BlockState st = level.getBlockState(pos);
        if (st.getFluidState().is(Fluids.LAVA) || st.getFluidState().is(Fluids.FLOWING_LAVA)) return false;
        return st.getCollisionShape(level, pos).isEmpty();
    }

    public static boolean isSafeWarpStandPos(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos) || !level.isLoaded(pos.above()) || !level.isLoaded(pos.below())) return false;
        BlockState floor = level.getBlockState(pos.below());
        if (StationSeatHelper.isAnySeatAt(level, pos) || StationSeatHelper.isAnySeatAt(level, pos.below())) return false;
        if (!isPassableStandFeet(level, pos)) return false;
        if (!isPassableStandHead(level, pos.above())) return false;
        if (floor.getFluidState().is(Fluids.LAVA) || floor.getFluidState().is(Fluids.FLOWING_LAVA)) return false;
        return !floor.getCollisionShape(level, pos.below()).isEmpty();
    }

    /**
     * 将女仆通过隙间跃迁传送至目标维度与坐标，返回传送后的有效 {@link EntityMaid} 实例（跨维时会是新实例）；
     * 若目标附近无任何安全落脚点（如高空/岩浆/虚空上方），中止本次跃迁并原样返回原实体以防女仆坠亡。
     */
    public static EntityMaid warpMaid(EntityMaid maid, ServerLevel targetLevel, BlockPos rawTargetPos) {
        EntityMaid moved = tryWarpMaid(maid, targetLevel, rawTargetPos);
        return moved != null ? moved : maid;
    }

    @Nullable
    public static EntityMaid tryWarpMaid(EntityMaid maid, ServerLevel targetLevel, BlockPos rawTargetPos) {
        ServerLevel srcLevel = (ServerLevel) maid.level();
        BlockPos safePos = findSafeWarpPos(targetLevel, rawTargetPos);
        if (safePos == null) {
            com.lingsan1225.maiddispatch.BiocomputerMaidBridge.LOGGER.warn(
                "[MaidDispatchHub] Aborted warp for maid {}: no safe landing position near {} in {}",
                maid.getDisplayName().getString(), rawTargetPos.toShortString(), targetLevel.dimension().location()
            );
            return null;
        }
        Vec3 dest = new Vec3(safePos.getX() + 0.5, safePos.getY() + 0.05, safePos.getZ() + 0.5);

        // 先保存当前终端数据快照，确保跨维重建实体后状态丝毫不丢
        MaidTerminalData dataSnapshot = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
        var dataTag = dataSnapshot.toTag();

        // 若正在骑乘，先安全脱座
        if (maid.isPassenger() || maid.isMaidInSittingPose()) {
            TerminalBehavior.dismountFromSeat(srcLevel, maid, maid.blockPosition(), safePos);
        }

        // 出发紫金隙间粒子与音效
        spawnWarpEffect(srcLevel, maid.getX(), maid.getY() + 0.9, maid.getZ());

        maid.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
        maid.getNavigation().stop();
        maid.setDeltaMovement(Vec3.ZERO);

        EntityMaid resultMaid = maid;
        if (srcLevel.dimension().equals(targetLevel.dimension())) {
            maid.teleportTo(dest.x, dest.y, dest.z);
        } else {
            // 车万女仆 1.5.4 重写了 EntityMaid.changeDimension(DimensionTransition) 为同维随机传送并恒返回 null；
            // 此处使用原版公开 API（create + restoreFrom + remove(CHANGED_DIMENSION) + addDuringTeleport）实现零 Mixin 无损跨维迁移。
            maid.unRide();
            Entity created = maid.getType().create(targetLevel);
            if (created instanceof EntityMaid newMaid) {
                newMaid.restoreFrom(maid);
                newMaid.moveTo(dest.x, dest.y, dest.z, maid.getYRot(), maid.getXRot());
                newMaid.setYHeadRot(maid.getYHeadRot());
                newMaid.setDeltaMovement(Vec3.ZERO);
                newMaid.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
                newMaid.getNavigation().stop();
                // 先按 CHANGED_DIMENSION 安全移出源维度（不触发死亡/掉落），再以原 UUID 加入目标维度
                maid.remove(Entity.RemovalReason.CHANGED_DIMENSION);
                targetLevel.addDuringTeleport(newMaid);
                MaidTerminalData restored = MaidTerminalData.fromTag(dataTag);
                newMaid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, restored);
                refreshMainHandEquip(newMaid);
                resultMaid = newMaid;
            }
        }

        resultMaid.getSchedulePos().setDimension(targetLevel.dimension().location());
        resultMaid.getSchedulePos().setWorkPos(safePos);
        resultMaid.restrictTo(safePos, 32);
        resultMaid.fallDistance = 0.0F;

        // 落点紫金隙间粒子与音效
        spawnWarpEffect(targetLevel, dest.x, dest.y + 0.9, dest.z);
        return resultMaid;
    }

    /**
     * 将女仆跨维度/远距跃迁回老家休息站专属坐垫旁并自动落座。
     */
    public static EntityMaid warpMaidHomeToSeat(EntityMaid maid, MaidTerminalData data) {
        MinecraftServer server = maid.getServer();
        ServerLevel stationLevel = resolveLevel(server, data.getStationDimension());
        BlockPos seatPos = data.getSeatPos();
        if (stationLevel == null || seatPos == null) return maid;

        stationLevel.getChunk(seatPos);
        EntityMaid returned = warpMaid(maid, stationLevel, seatPos);
        returned.getSchedulePos().setDimension(stationLevel.dimension().location());
        returned.getSchedulePos().setWorkPos(seatPos);
        returned.restrictTo(seatPos, 32);

        if (StationSeatHelper.isValidStationSeat(stationLevel, seatPos)
            && !StationSeatHelper.isSeatOccupied(stationLevel, seatPos)) {
            returned.teleportTo(seatPos.getX() + 0.5, seatPos.getY() + 0.5, seatPos.getZ() + 0.5);
            StationSeatHelper.sitMaidDown(stationLevel, seatPos, returned);
        }
        return returned;
    }

    public static void spawnWarpEffect(ServerLevel level, double x, double y, double z) {
        level.sendParticles(ParticleTypes.PORTAL, x, y, z, 20, 0.35, 0.5, 0.35, 0.12);
        level.sendParticles(ParticleTypes.REVERSE_PORTAL, x, y, z, 12, 0.3, 0.45, 0.3, 0.06);
        level.sendParticles(ParticleTypes.END_ROD, x, y, z, 6, 0.25, 0.4, 0.25, 0.03);
        level.playSound(null, x, y, z, SoundEvents.ENDERMAN_TELEPORT, SoundSource.NEUTRAL, 0.65F, 1.15F);
        level.playSound(null, x, y, z, SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.NEUTRAL, 0.55F, 1.35F);
    }
}
