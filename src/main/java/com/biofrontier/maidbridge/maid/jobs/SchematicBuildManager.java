package com.biofrontier.maidbridge.maid.jobs;

import com.biofrontier.maidbridge.BiocomputerMaidBridge;
import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import com.biofrontier.maidbridge.data.StationTaskOrder;
import com.biofrontier.maidbridge.maid.WirelessIORouter;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.simibubi.create.AllDataComponents;
import com.simibubi.create.content.schematics.SchematicPrinter;
import com.simibubi.create.content.schematics.requirement.ItemRequirement;
import com.simibubi.create.foundation.utility.CreatePaths;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * 多女仆协建 Create 蓝图管理器（防窒息 / 防困室内增强版）：
 * 1. 阶段一（清场）：自动挖除蓝图占地内挡路的杂草、花、泥土/多余非目标方块，掉落物收入背包并按隙间卸货；
 * 2. 阶段二（逐层协建）：征召空闲女仆的一半（最低 1 名）互不冲突地按层认领方块，优先站在蓝图外围 5 格内隔空摆放，
 *    放置前自动避让防止把自己封进方块窒息，完工时若滞留室内自动移出到蓝图外侧安全空地；
 * 3. 缺料处理：跳过当前缺料格继续建有料部分，同时在 Progravity OS 推送聚合缺料清单，每 2 秒巡检仓库自动续建。
 */
public final class SchematicBuildManager {
    public enum StepResult {
        CONTINUE,
        NEED_TEMP_DEPOSIT,
        DONE,
        FAILED
    }

    public static final class BuildBlockEntry {
        public final BlockPos worldPos;
        public final BlockState targetState;
        @Nullable
        public final CompoundTag blockEntityTag;
        public final List<ItemStack> requiredItems;
        public final boolean deferred;
        public boolean placed = false;
        public boolean missingMaterial = false;
        @Nullable
        public UUID claimedBy = null;

        public BuildBlockEntry(BlockPos worldPos, BlockState targetState, @Nullable CompoundTag beTag, List<ItemStack> requiredItems, boolean deferred) {
            this.worldPos = worldPos.immutable();
            this.targetState = targetState;
            this.blockEntityTag = beTag;
            this.requiredItems = requiredItems;
            this.deferred = deferred;
        }
    }

    public static final class BuildSession {
        public final UUID jobId;
        public final String schematicName;
        public final List<BlockPos> clearTargets = new ArrayList<>();
        public final Map<BlockPos, UUID> clearClaims = new HashMap<>();
        public final List<BuildBlockEntry> buildEntries = new ArrayList<>();
        public final Set<BlockPos> tempScaffolds = new LinkedHashSet<>();
        public int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        public int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        public String lastReportedMissingSig = "";
        public long lastMissingNotifyTick = -1000L;
        public long lastToolNotifyTick = -1000L;
        public String lastToolNotifySig = "";
        public long lastRecheckTick = 0L;
        public boolean completionNotified = false;
        public final Map<UUID, Integer> maidCooldowns = new ConcurrentHashMap<>();
        public final Map<UUID, HiddenJobSupport.BlockBreakTracker> maidBreakTrackers = new ConcurrentHashMap<>();

        public BuildSession(UUID jobId, String schematicName) {
            this.jobId = jobId;
            this.schematicName = schematicName;
        }

        public boolean isInsideHorizontalBounds(BlockPos p) {
            return p.getX() >= minX && p.getX() <= maxX && p.getZ() >= minZ && p.getZ() <= maxZ;
        }

        public synchronized void releaseClaimsFor(UUID maidUuid) {
            clearClaims.entrySet().removeIf(e -> maidUuid.equals(e.getValue()));
            for (BuildBlockEntry e : buildEntries) {
                if (maidUuid.equals(e.claimedBy)) {
                    e.claimedBy = null;
                }
            }
            HiddenJobSupport.BlockBreakTracker tracker = maidBreakTrackers.remove(maidUuid);
            if (tracker != null) {
                tracker.clear(null, null);
            }
        }

        public synchronized boolean isAllDone(ServerLevel level) {
            for (BlockPos p : clearTargets) {
                if (level.isLoaded(p) && !level.getBlockState(p).isAir()) {
                    if (!isAlreadyTargetBlock(level, p)) return false;
                }
            }
            for (BuildBlockEntry e : buildEntries) {
                if (!e.placed) return false;
            }
            return true;
        }

        private boolean isAlreadyTargetBlock(ServerLevel level, BlockPos p) {
            BlockState cur = level.getBlockState(p);
            for (BuildBlockEntry e : buildEntries) {
                if (e.worldPos.equals(p)) {
                    return cur.equals(e.targetState);
                }
            }
            return false;
        }
    }

    private static final Map<UUID, BuildSession> SESSIONS = new ConcurrentHashMap<>();

    private SchematicBuildManager() {}

    @Nullable
    public static BuildSession createSession(ServerLevel level, ItemStack schematicStack, BlockPos fallbackAnchor, String schematicName) {
        if (schematicStack.isEmpty()) return null;

        ItemStack copy = schematicStack.copy();
        if (!Boolean.TRUE.equals(copy.get(AllDataComponents.SCHEMATIC_DEPLOYED)) || copy.get(AllDataComponents.SCHEMATIC_ANCHOR) == null) {
            copy.set(AllDataComponents.SCHEMATIC_DEPLOYED, true);
            copy.set(AllDataComponents.SCHEMATIC_ANCHOR, fallbackAnchor);
        }
        ensureUploadedSchematicFallback(copy);

        SchematicPrinter printer = new SchematicPrinter();
        try {
            printer.loadSchematic(copy, level, false);
        } catch (Exception e) {
            BiocomputerMaidBridge.LOGGER.warn("Failed to load Create schematic for maid build: {}", e.getMessage());
            return null;
        }

        if (!printer.isLoaded() || printer.isErrored() || printer.isWorldEmpty()) {
            return null;
        }

        UUID jobId = UUID.randomUUID();
        BuildSession session = new BuildSession(jobId, schematicName == null || schematicName.isBlank() ? "蓝图" : schematicName);

        Map<BlockPos, BuildBlockEntry> byPos = new LinkedHashMap<>();
        int guard = 0;
        while (printer.advanceCurrentPos() && guard < 16384) {
            guard++;
            BlockPos targetPos = printer.getCurrentTarget();
            if (targetPos == null) continue;

            ItemRequirement req = printer.getCurrentRequirement();
            List<ItemStack> reqStacks = new ArrayList<>();
            if (req != null && !req.isEmpty() && !req.isInvalid()) {
                for (ItemRequirement.StackRequirement sr : req.getRequiredItems()) {
                    if (sr != null && sr.stack != null && !sr.stack.isEmpty()) {
                        reqStacks.add(sr.stack.copy());
                    }
                }
            }

            printer.handleCurrentTarget((pos, state, be) -> {
                if (state == null || state.isAir()) return;
                session.minX = Math.min(session.minX, pos.getX());
                session.minY = Math.min(session.minY, pos.getY());
                session.minZ = Math.min(session.minZ, pos.getZ());
                session.maxX = Math.max(session.maxX, pos.getX());
                session.maxY = Math.max(session.maxY, pos.getY());
                session.maxZ = Math.max(session.maxZ, pos.getZ());

                if (level.isLoaded(pos) && level.getBlockState(pos).equals(state)) return;

                CompoundTag beTag = null;
                if (be != null) {
                    try {
                        beTag = be.saveWithoutMetadata(level.registryAccess());
                    } catch (Exception ignored) {}
                }
                boolean deferred = SchematicPrinter.shouldDeferBlock(state);
                byPos.put(pos.immutable(), new BuildBlockEntry(pos, state, beTag, reqStacks, deferred));
            }, (pos, entity) -> {});
        }

        if (byPos.isEmpty()) {
            return null;
        }

        for (BuildBlockEntry entry : byPos.values()) {
            BlockPos p = entry.worldPos;
            if (level.isLoaded(p)) {
                BlockState cur = level.getBlockState(p);
                if (!cur.isAir() && cur.getFluidState().isEmpty() && cur.getDestroySpeed(level, p) >= 0.0F && !cur.equals(entry.targetState)) {
                    session.clearTargets.add(p);
                }
            }
        }
        session.clearTargets.sort(Comparator.comparingInt((BlockPos p) -> p.getY()).reversed());
        session.buildEntries.addAll(byPos.values());
        session.buildEntries.sort(Comparator
            .comparing((BuildBlockEntry e) -> e.deferred)
            .thenComparingInt(e -> e.worldPos.getY())
            .thenComparingInt(e -> e.worldPos.getX())
            .thenComparingInt(e -> e.worldPos.getZ()));

        SESSIONS.put(jobId, session);
        return session;
    }

    @Nullable
    public static BuildSession getSession(@Nullable UUID jobId) {
        return jobId == null ? null : SESSIONS.get(jobId);
    }

    public static void cleanupSession(ServerLevel level, @Nullable UUID jobId) {
        if (jobId == null) return;
        BuildSession session = SESSIONS.remove(jobId);
        if (session != null) {
            removeAllTempScaffolds(level, session);
        }
    }

    public static void releaseMaidClaims(@Nullable UUID jobId, UUID maidUuid) {
        BuildSession session = getSession(jobId);
        if (session != null) {
            session.releaseClaimsFor(maidUuid);
        }
    }

    public static void clearAll() {
        SESSIONS.clear();
    }

    /**
     * 单名参建女仆的每刻施工状态机（内置窒息自救 + 放置前避让 + 外围站位优先）。
     */
    public static StepResult tickMaidBuilder(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        BuildSession session = getSession(order.jobId());
        if (session == null) {
            return StepResult.DONE;
        }

        // 防窒息常驻自救：只要女仆卡进方块墙体，立刻挪到建筑外侧最近的安全空地
        if (maid.isInWall() || isBodyInsideSolid(level, maid)) {
            BlockPos rescue = findSafeExteriorSpot(level, session, maid.blockPosition(), null);
            if (rescue != null) {
                maid.teleportTo(rescue.getX() + 0.5, rescue.getY() + 0.05, rescue.getZ() + 0.5);
            }
        }

        UUID maidId = maid.getUUID();
        int cd = session.maidCooldowns.getOrDefault(maidId, 0);
        if (cd > 0) {
            session.maidCooldowns.put(maidId, cd - 1);
            return StepResult.CONTINUE;
        }

        // ==================== 阶段一：清理挡路障碍 ====================
        HiddenJobSupport.BlockBreakTracker breakTracker = session.maidBreakTrackers.computeIfAbsent(maidId, k -> new HiddenJobSupport.BlockBreakTracker());
        BlockPos clearPos = claimNextClearTarget(level, session, maidId, maid.blockPosition(), maid, station, order);
        if (clearPos != null) {
            BlockState cur = level.getBlockState(clearPos);
            if (cur.isAir() || !cur.getFluidState().isEmpty()) {
                breakTracker.clear(level, maid);
                synchronized (session) {
                    session.clearTargets.remove(clearPos);
                    session.clearClaims.remove(clearPos);
                }
                return StepResult.CONTINUE;
            }

            // 按方块类型与挖掘等级严格匹配工具：石头/矿物缺镐或挖掘等级不足时，绝不空手/低级镐硬挖！
            HiddenJobSupport.ToolPrepResult prep = HiddenJobSupport.prepareToolForBlock(level, station, maid, order, cur);
            if (!prep.ready()) {
                breakTracker.clear(level, maid);
                synchronized (session) {
                    session.clearClaims.remove(clearPos);
                }
                long nowTool = level.getGameTime();
                String toolName = prep.missingKind() != null ? prep.missingKind().displayName() : "对应工具";
                String blockName = cur.getBlock().getName().getString();
                String sig = (prep.insufficientTier() ? "tier:" : "miss:") + toolName + ":" + cur.getBlock().getDescriptionId();
                synchronized (session) {
                    if (!sig.equals(session.lastToolNotifySig) || (nowTool - session.lastToolNotifyTick) >= 600L) {
                        session.lastToolNotifySig = sig;
                        session.lastToolNotifyTick = nowTool;
                        String msg = prep.insufficientTier()
                            ? "蓝图「" + session.schematicName + "」清障遇到「" + blockName + "」，需要更高级别的" + toolName + "才能挖掘（补齐后自动继续）"
                            : "蓝图「" + session.schematicName + "」清障遇到需要" + toolName + "的方块，但女仆与取货隙间均缺少可用" + toolName + "（补齐后自动继续）";
                        HiddenJobSupport.notifyPhone(level, station, order, msg, true);
                    }
                }
                session.maidCooldowns.put(maidId, 20);
                return StepResult.CONTINUE;
            }

            // 阶段一清场也同样采用水平 5.2 格无限垂直臂展，不再因为高处挡路方块卡寻路
            double clearHorizSqr = Math.pow(maid.getX() - (clearPos.getX() + 0.5), 2)
                + Math.pow(maid.getZ() - (clearPos.getZ() + 0.5), 2);
            if (clearHorizSqr > 5.2 * 5.2) {
                breakTracker.clear(level, maid);
                BlockPos standClear = findPreferredStandSpot(level, session, clearPos, maid.blockPosition());
                if (!nav.walkTo(standClear, 4.8)) {
                    return StepResult.CONTINUE;
                }
            }

            // 走到位后再次确认方块和工具一致，防止途中状态变化
            cur = level.getBlockState(clearPos);
            if (cur.isAir() || !cur.getFluidState().isEmpty()) {
                breakTracker.clear(level, maid);
                synchronized (session) {
                    session.clearTargets.remove(clearPos);
                    session.clearClaims.remove(clearPos);
                }
                return StepResult.CONTINUE;
            }
            HiddenJobSupport.ToolPrepResult finalPrep = HiddenJobSupport.prepareToolForBlock(level, station, maid, order, cur);
            if (!finalPrep.ready()) {
                breakTracker.clear(level, maid);
                synchronized (session) {
                    session.clearClaims.remove(clearPos);
                }
                session.maidCooldowns.put(maidId, 20);
                return StepResult.CONTINUE;
            }

            int breakTicks = HiddenJobSupport.computeBreakIntervalTicks(level, clearPos, cur, maid.getMainHandItem());
            if (!breakTracker.tickBreak(level, maid, clearPos, cur, breakTicks)) {
                return StepResult.CONTINUE;
            }

            HiddenJobSupport.breakBlockAndCollect(level, maid, clearPos);
            synchronized (session) {
                session.clearTargets.remove(clearPos);
                session.clearClaims.remove(clearPos);
            }
            session.maidCooldowns.put(maidId, HiddenJobSupport.POST_BREAK_COOLDOWN_TICKS);

            if (WirelessIORouter.isMaidBackpackFull(maid)) {
                return StepResult.NEED_TEMP_DEPOSIT;
            }
            return StepResult.CONTINUE;
        }
        breakTracker.clear(level, maid);

        // 若仍有未清理的障碍（被其他女仆占用或需补工具），暂不提前跳入阶段二建造
        boolean hasRemainingClear;
        synchronized (session) {
            session.clearTargets.removeIf(p -> level.isLoaded(p) && (level.getBlockState(p).isAir() || !level.getBlockState(p).getFluidState().isEmpty()));
            hasRemainingClear = !session.clearTargets.isEmpty();
        }
        if (hasRemainingClear) {
            session.maidCooldowns.put(maidId, 15);
            return StepResult.CONTINUE;
        }

        // ==================== 阶段二：逐层协作建造 ====================
        long now = level.getGameTime();
        if (now - session.lastRecheckTick >= 40L) {
            synchronized (session) {
                session.lastRecheckTick = now;
                for (BuildBlockEntry e : session.buildEntries) {
                    if (!e.placed && e.missingMaterial) {
                        e.missingMaterial = false;
                    }
                }
            }
        }

        BuildBlockEntry entry = claimNextBuildEntry(level, session, maidId, maid.blockPosition());
        if (entry != null) {
            if (!hasAllMaterials(level, station, maid, order.ioTag(), entry.requiredItems)) {
                synchronized (session) {
                    entry.missingMaterial = true;
                    entry.claimedBy = null;
                }
                return StepResult.CONTINUE;
            }

            // 无限垂直臂展隔空施工（仿连锁砍树体验）：只需走到目标格水平 5.5 格内的地面（优先建筑外侧）即可直接摆放任意高度，彻底告别脚手架转圈！
            double horizSqr = Math.pow(maid.getX() - (entry.worldPos.getX() + 0.5), 2)
                + Math.pow(maid.getZ() - (entry.worldPos.getZ() + 0.5), 2);
            if (horizSqr > 5.5 * 5.5) {
                BlockPos standSpot = findPreferredStandSpot(level, session, entry.worldPos, maid.blockPosition());
                if (!nav.walkTo(standSpot, 4.8)) {
                    return StepResult.CONTINUE;
                }
            }

            // 放置前防自我封堵检查：如果目标方块碰撞箱与女仆身体重叠，先自动退步到安全空地再摆方块！
            if (!entry.targetState.getCollisionShape(level, entry.worldPos).isEmpty()) {
                AABB blockBox = new AABB(entry.worldPos).inflate(0.2);
                if (maid.getBoundingBox().intersects(blockBox)) {
                    BlockPos safeOut = findSafeExteriorSpot(level, session, maid.blockPosition(), entry.worldPos);
                    if (safeOut != null) {
                        maid.teleportTo(safeOut.getX() + 0.5, safeOut.getY() + 0.05, safeOut.getZ() + 0.5);
                    }
                }
            }

            if (!consumeAllMaterials(level, station, maid, order.ioTag(), entry.requiredItems)) {
                synchronized (session) {
                    entry.missingMaterial = true;
                    entry.claimedBy = null;
                }
                return StepResult.CONTINUE;
            }

            placeBuildEntryAtomically(level, maid, session, entry);

            synchronized (session) {
                entry.placed = true;
                entry.missingMaterial = false;
                entry.claimedBy = null;
            }
            session.maidCooldowns.put(maidId, HiddenJobSupport.PLACE_INTERVAL_TICKS);
            return StepResult.CONTINUE;
        }

        // ==================== 检查缺料清单或完工收尾 ====================
        Map<String, Integer> missingMap = collectMissingSummary(session);
        if (!missingMap.isEmpty()) {
            String sig = formatMissingList(missingMap);
            synchronized (session) {
                if (!sig.equals(session.lastReportedMissingSig) || (now - session.lastMissingNotifyTick) >= 600L) {
                    session.lastReportedMissingSig = sig;
                    session.lastMissingNotifyTick = now;
                    HiddenJobSupport.notifyPhone(
                        level,
                        station,
                        order,
                        "蓝图「" + session.schematicName + "」缺料待补：" + sig + "（仓库补齐后自动继续）",
                        true
                    );
                }
            }
            session.maidCooldowns.put(maidId, 20);
            return StepResult.CONTINUE;
        }

        boolean allDone;
        synchronized (session) {
            allDone = session.isAllDone(level);
            if (allDone && !session.completionNotified) {
                session.completionNotified = true;
                removeAllTempScaffolds(level, session);
                HiddenJobSupport.notifyPhone(level, station, order, "蓝图「" + session.schematicName + "」已全部建造完毕！");
            }
        }
        if (allDone) {
            // 完工后若女仆仍留在建筑内部（可能被屋顶和门围住），自动挪到建筑外侧安全空地再返航回座！
            if (session.isInsideHorizontalBounds(maid.blockPosition())) {
                BlockPos exitSpot = findSafeExteriorSpot(level, session, maid.blockPosition(), null);
                if (exitSpot != null) {
                    maid.teleportTo(exitSpot.getX() + 0.5, exitSpot.getY() + 0.05, exitSpot.getZ() + 0.5);
                }
            }
            return StepResult.DONE;
        }
        session.maidCooldowns.put(maidId, 10);
        return StepResult.CONTINUE;
    }

    private static boolean isBodyInsideSolid(ServerLevel level, EntityMaid maid) {
        BlockPos feet = maid.blockPosition();
        BlockPos head = feet.above();
        return (!level.getBlockState(feet).getCollisionShape(level, feet).isEmpty() && !level.getBlockState(feet).is(Blocks.SCAFFOLDING))
            || (!level.getBlockState(head).getCollisionShape(level, head).isEmpty() && !level.getBlockState(head).is(Blocks.SCAFFOLDING));
    }

    /**
     * 寻找不会卡窒息的站位：优先选蓝图外围 1~3 格内的安全空地，其次才是附近非目标空地。
     */
    @Nullable
    private static BlockPos findSafeExteriorSpot(ServerLevel level, BuildSession session, BlockPos origin, @Nullable BlockPos avoidPos) {
        BlockPos bestOutside = null;
        double bestOutsideDist = Double.MAX_VALUE;
        BlockPos bestAny = null;
        double bestAnyDist = Double.MAX_VALUE;

        int maxR = Math.min(12, Math.max(5, Math.max(session.maxX - session.minX, session.maxZ - session.minZ) + 2));
        for (int r = 1; r <= maxR; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    for (int dy = -2; dy <= 3; dy++) {
                        BlockPos cand = origin.offset(dx, dy, dz);
                        if (avoidPos != null && (cand.equals(avoidPos) || cand.above().equals(avoidPos))) continue;
                        if (!isStandableAirSpot(level, cand)) continue;
                        double d = cand.distSqr(origin);
                        if (!session.isInsideHorizontalBounds(cand)) {
                            if (d < bestOutsideDist) {
                                bestOutsideDist = d;
                                bestOutside = cand.immutable();
                            }
                        } else if (d < bestAnyDist) {
                            bestAnyDist = d;
                            bestAny = cand.immutable();
                        }
                    }
                }
            }
            if (bestOutside != null) return bestOutside;
        }
        return bestAny;
    }

    /**
     * 施工寻路首选站位：按地面实际高度在目标格水平 5 格内（优先建筑外侧）挑一格可站立空地，不强求爬高。
     */
    private static BlockPos findPreferredStandSpot(ServerLevel level, BuildSession session, BlockPos target, BlockPos maidPos) {
        BlockPos bestOutside = null;
        double bestScore = Double.MAX_VALUE;
        int baseY = Math.min(session.minY, maidPos.getY());
        for (int dx = -5; dx <= 5; dx++) {
            for (int dz = -5; dz <= 5; dz++) {
                if (dx * dx + dz * dz > 25) continue;
                int wx = target.getX() + dx;
                int wz = target.getZ() + dz;
                if (wx >= session.minX && wx <= session.maxX && wz >= session.minZ && wz <= session.maxZ) continue;
                for (int dy = -3; dy <= 4; dy++) {
                    BlockPos cand = new BlockPos(wx, baseY + dy, wz);
                    if (!isStandableAirSpot(level, cand)) continue;
                    double score = Math.sqrt((wx - target.getX()) * (wx - target.getX()) + (wz - target.getZ()) * (wz - target.getZ()))
                        + Math.sqrt(cand.distSqr(maidPos)) * 0.3;
                    if (score < bestScore) {
                        bestScore = score;
                        bestOutside = cand;
                    }
                }
            }
        }
        if (bestOutside != null) return bestOutside;

        BlockPos cur = new BlockPos(target.getX(), Math.max(baseY, target.getY()), target.getZ());
        for (int i = 0; i < 24 && cur.getY() > level.getMinBuildHeight() + 1; i++) {
            if (isStandableAirSpot(level, cur)) return cur;
            cur = cur.below();
        }
        return target;
    }

    private static boolean isStandableAirSpot(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return false;
        BlockState feet = level.getBlockState(pos);
        BlockState head = level.getBlockState(pos.above());
        BlockState floor = level.getBlockState(pos.below());
        return feet.getCollisionShape(level, pos).isEmpty()
            && head.getCollisionShape(level, pos.above()).isEmpty()
            && !floor.getCollisionShape(level, pos.below()).isEmpty()
            && feet.getFluidState().isEmpty();
    }

    @Nullable
    private static BlockPos claimNextClearTarget(
        ServerLevel level,
        BuildSession session,
        UUID maidId,
        BlockPos maidPos,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order
    ) {
        synchronized (session) {
            for (Map.Entry<BlockPos, UUID> e : session.clearClaims.entrySet()) {
                if (maidId.equals(e.getValue())) return e.getKey();
            }
            BlockPos bestReady = null;
            double bestReadyScore = Double.MAX_VALUE;
            BlockPos bestBlocked = null;
            double bestBlockedScore = Double.MAX_VALUE;
            for (BlockPos p : session.clearTargets) {
                if (session.clearClaims.containsKey(p)) continue;
                if (!level.isLoaded(p)) continue;
                BlockState st = level.getBlockState(p);
                if (st.isAir() || !st.getFluidState().isEmpty()) continue;

                double score = -p.getY() * 12.0 + Math.sqrt(p.distSqr(maidPos));
                HiddenJobSupport.ToolRequirement req = HiddenJobSupport.resolveToolRequirement(st, station.isShearFoliage());
                boolean canDigNow = !req.required()
                    || req.kind() == null
                    || hasAvailableToolFor(level, station, maid, order.ioTag(), req.kind(), st, st.requiresCorrectToolForDrops());

                if (canDigNow) {
                    if (score < bestReadyScore) {
                        bestReadyScore = score;
                        bestReady = p;
                    }
                } else {
                    if (score < bestBlockedScore) {
                        bestBlockedScore = score;
                        bestBlocked = p;
                    }
                }
            }
            BlockPos chosen = bestReady != null ? bestReady : bestBlocked;
            if (chosen != null) {
                session.clearClaims.put(chosen, maidId);
            }
            return chosen;
        }
    }

    private static boolean hasAvailableToolFor(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        HiddenJobSupport.ToolKind kind,
        BlockState state,
        boolean requireHarvestTier
    ) {
        if (HiddenJobSupport.matchesToolForBlock(maid.getMainHandItem(), kind, state, requireHarvestTier)) return true;
        if (HiddenJobSupport.countInMaid(maid, s -> HiddenJobSupport.matchesToolForBlock(s, kind, state, requireHarvestTier)) > 0) return true;
        return HiddenJobSupport.countInStationWithdrawIO(level, station, ioTag, s -> HiddenJobSupport.matchesToolForBlock(s, kind, state, requireHarvestTier)) > 0;
    }

    @Nullable
    private static BuildBlockEntry claimNextBuildEntry(ServerLevel level, BuildSession session, UUID maidId, BlockPos maidPos) {
        synchronized (session) {
            for (BuildBlockEntry e : session.buildEntries) {
                if (!e.placed && !e.missingMaterial && maidId.equals(e.claimedBy)) {
                    return e;
                }
            }
            BuildBlockEntry best = null;
            double bestScore = Double.MAX_VALUE;
            for (BuildBlockEntry e : session.buildEntries) {
                if (e.placed || e.missingMaterial || e.claimedBy != null) continue;
                if (!level.isLoaded(e.worldPos)) continue;
                if (level.getBlockState(e.worldPos).equals(e.targetState)) {
                    e.placed = true;
                    continue;
                }
                double score = (e.deferred ? 10000.0 : 0.0) + e.worldPos.getY() * 14.0 + Math.sqrt(e.worldPos.distSqr(maidPos));
                if (score < bestScore) {
                    bestScore = score;
                    best = e;
                }
            }
            if (best != null) {
                best.claimedBy = maidId;
            }
            return best;
        }
    }

    private static boolean hasAllMaterials(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, String ioTag, List<ItemStack> reqs) {
        if (reqs.isEmpty()) return true;
        for (ItemStack req : reqs) {
            Item item = req.getItem();
            int need = Math.max(1, req.getCount());
            int have = HiddenJobSupport.countInMaid(maid, s -> s.is(item))
                + HiddenJobSupport.countInStationWithdrawIO(level, station, ioTag, s -> s.is(item));
            if (have < need) return false;
        }
        return true;
    }

    private static boolean consumeAllMaterials(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, String ioTag, List<ItemStack> reqs) {
        if (reqs.isEmpty()) return true;
        if (!hasAllMaterials(level, station, maid, ioTag, reqs)) return false;
        for (ItemStack req : reqs) {
            Item item = req.getItem();
            int need = Math.max(1, req.getCount());
            Predicate<ItemStack> matcher = s -> s.is(item);
            for (int i = 0; i < need; i++) {
                if (!HiddenJobSupport.consumeOneMaterial(level, station, maid, ioTag, matcher)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static void placeTempScaffoldColumn(ServerLevel level, BuildSession session, BlockPos base, int topY) {
        synchronized (session) {
            for (int y = base.getY(); y <= topY && session.tempScaffolds.size() < 48; y++) {
                BlockPos p = new BlockPos(base.getX(), y, base.getZ());
                if (level.isLoaded(p) && level.getBlockState(p).isAir()) {
                    level.setBlock(p, Blocks.SCAFFOLDING.defaultBlockState(), Block.UPDATE_ALL);
                    session.tempScaffolds.add(p.immutable());
                }
            }
        }
    }

    /**
     * 服务端蓝图兜底：当新手直接领取预制蓝图（未经过蓝图桌上传）时，
     * 若 schematics/uploaded/<owner>/<file> 尚未生成而根目录 schematics/<file> 存在，
     * 自动同步一份到 uploaded 目录供 Create SchematicPrinter 直接加载！
     */
    private static void ensureUploadedSchematicFallback(ItemStack schematicStack) {
        String file = schematicStack.get(AllDataComponents.SCHEMATIC_FILE);
        if (file == null || file.isBlank() || containsPathSeparator(file)) return;
        String owner = schematicStack.get(AllDataComponents.SCHEMATIC_OWNER);
        if (owner == null || owner.isBlank()) {
            owner = "starter";
            schematicStack.set(AllDataComponents.SCHEMATIC_OWNER, owner);
        } else if (containsPathSeparator(owner)) {
            return;
        }
        try {
            Path uploaded = CreatePaths.UPLOADED_SCHEMATICS_DIR.resolve(owner).resolve(file).normalize();
            if (!uploaded.startsWith(CreatePaths.UPLOADED_SCHEMATICS_DIR.normalize())) return;
            if (Files.isRegularFile(uploaded)) return;

            Path localSrc = CreatePaths.SCHEMATICS_DIR.resolve(file).normalize();
            if (!localSrc.startsWith(CreatePaths.SCHEMATICS_DIR.normalize())) return;
            if (Files.isRegularFile(localSrc)) {
                Files.createDirectories(uploaded.getParent());
                Files.copy(localSrc, uploaded, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            BiocomputerMaidBridge.LOGGER.debug("Schematic uploaded fallback copy skipped for {}: {}", file, e.getMessage());
        }
    }

    private static boolean containsPathSeparator(String segment) {
        return segment.indexOf('/') >= 0
            || segment.indexOf('\\') >= 0
            || segment.indexOf('\0') >= 0
            || segment.contains("..");
    }

    /**
     * 安全摆放蓝图方块：对门（DoorBlock）与床（BedBlock）等双格联动方块采用成对原子写入，
     * 避免单半边触发相邻更新时直接弹出掉落。
     */
    private static void placeBuildEntryAtomically(
        ServerLevel level,
        EntityMaid maid,
        BuildSession session,
        BuildBlockEntry entry
    ) {
        BlockState state = entry.targetState;
        BlockPos pos = entry.worldPos;

        if (state.getBlock() instanceof DoorBlock && state.hasProperty(DoorBlock.HALF)) {
            DoubleBlockHalf half = state.getValue(DoorBlock.HALF);
            BlockPos partnerPos = half == DoubleBlockHalf.LOWER ? pos.above() : pos.below();
            BuildBlockEntry partner = findEntryAt(session, partnerPos);
            if (partner != null && partner.targetState.getBlock() == state.getBlock()) {
                level.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                level.setBlock(partnerPos, partner.targetState, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                level.blockUpdated(pos, state.getBlock());
                level.blockUpdated(partnerPos, partner.targetState.getBlock());
                maid.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                synchronized (session) {
                    partner.placed = true;
                    partner.missingMaterial = false;
                    partner.claimedBy = null;
                }
                return;
            }
        } else if (state.getBlock() instanceof BedBlock && state.hasProperty(BedBlock.PART) && state.hasProperty(BedBlock.FACING)) {
            BedPart part = state.getValue(BedBlock.PART);
            Direction facing = state.getValue(BedBlock.FACING);
            BlockPos partnerPos = part == BedPart.FOOT ? pos.relative(facing) : pos.relative(facing.getOpposite());
            BuildBlockEntry partner = findEntryAt(session, partnerPos);
            if (partner != null && partner.targetState.getBlock() == state.getBlock()) {
                level.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                level.setBlock(partnerPos, partner.targetState, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                level.blockUpdated(pos, state.getBlock());
                level.blockUpdated(partnerPos, partner.targetState.getBlock());
                maid.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                synchronized (session) {
                    partner.placed = true;
                    partner.missingMaterial = false;
                    partner.claimedBy = null;
                }
                return;
            }
        }

        HiddenJobSupport.placeBlockWithEffects(level, maid, pos, state);
        if (entry.blockEntityTag != null && !entry.blockEntityTag.isEmpty()) {
            var be = level.getBlockEntity(pos);
            if (be != null) {
                try {
                    be.loadWithComponents(entry.blockEntityTag, level.registryAccess());
                    be.setChanged();
                } catch (Exception ignored) {}
            }
        }
    }

    @Nullable
    private static BuildBlockEntry findEntryAt(BuildSession session, BlockPos pos) {
        synchronized (session) {
            for (BuildBlockEntry e : session.buildEntries) {
                if (e.worldPos.equals(pos)) return e;
            }
        }
        return null;
    }

    private static void removeAllTempScaffolds(ServerLevel level, BuildSession session) {
        synchronized (session) {
            for (BlockPos p : session.tempScaffolds) {
                if (level.isLoaded(p) && level.getBlockState(p).is(Blocks.SCAFFOLDING)) {
                    level.removeBlock(p, false);
                }
            }
            session.tempScaffolds.clear();
        }
    }

    private static Map<String, Integer> collectMissingSummary(BuildSession session) {
        Map<String, Integer> missing = new LinkedHashMap<>();
        synchronized (session) {
            for (BuildBlockEntry e : session.buildEntries) {
                if (!e.placed && e.missingMaterial) {
                    for (ItemStack req : e.requiredItems) {
                        String name = req.getHoverName().getString();
                        missing.merge(name, Math.max(1, req.getCount()), Integer::sum);
                    }
                }
            }
        }
        return missing;
    }

    private static String formatMissingList(Map<String, Integer> missing) {
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (Map.Entry<String, Integer> e : missing.entrySet()) {
            if (shown > 0) sb.append("、");
            if (shown >= 5) {
                sb.append("等 ").append(missing.size()).append(" 种");
                break;
            }
            sb.append(e.getKey()).append("×").append(e.getValue());
            shown++;
        }
        return sb.toString();
    }
}
