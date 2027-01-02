package com.lingsan1225.maiddispatch.maid.jobs;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.maid.StationWarpHelper;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.simibubi.create.AllDataComponents;
import com.simibubi.create.content.schematics.SchematicPrinter;
import com.simibubi.create.content.schematics.requirement.ItemRequirement;
import com.simibubi.create.foundation.utility.BlockHelper;
import com.simibubi.create.foundation.utility.CreatePaths;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Containers;
import net.minecraft.world.level.Level;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.BarrierBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CommandBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.JigsawBlock;
import net.minecraft.world.level.block.LightBlock;
import net.minecraft.world.level.block.SpawnerBlock;
import net.minecraft.world.level.block.StructureBlock;
import net.minecraft.world.level.block.TrialSpawnerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * 多女仆协建 Create 蓝图管理器（安全站桩 + 无限触及距离施工 + 缺料自动合成/即时告警版）：
 * 1. 预计算全部蓝图待清与待建占用格（occupiedBuildPositions），为每名参建女仆一次性挑选不重叠的安全站桩点；
 * 2. 女仆就位后原地站定（停导航、屏蔽拾取 AI、仅朝向目标方块挥手），无限触及距离按序完成清障与逐层建造；
 * 3. 清障缺工具或建造缺材料时优先工作区自动合成，合成失败立即放弃任务并触发休息站统一告警，不再无限挂起。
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
        public final List<ItemRequirement.StackRequirement> requiredItems;
        public final boolean deferred;
        public boolean placed = false;
        public boolean skipped = false;
        public boolean missingMaterial = false;
        @Nullable
        public UUID claimedBy = null;

        public BuildBlockEntry(BlockPos worldPos, BlockState targetState, @Nullable CompoundTag beTag, List<ItemRequirement.StackRequirement> requiredItems, boolean deferred) {
            this.worldPos = worldPos.immutable();
            this.targetState = targetState;
            this.blockEntityTag = beTag;
            this.requiredItems = requiredItems;
            this.deferred = deferred;
        }
    }

    public static final class BuildSession {
        public final UUID jobId;
        public final ResourceKey<Level> dimension;
        public final String schematicName;
        public final List<BlockPos> clearTargets = new ArrayList<>();
        public final Map<BlockPos, UUID> clearClaims = new HashMap<>();
        public final List<BuildBlockEntry> buildEntries = new ArrayList<>();
        public final Set<BlockPos> occupiedBuildPositions = new HashSet<>();
        public final Set<BlockPos> tempScaffolds = new LinkedHashSet<>();
        public final Map<UUID, BlockPos> maidStandSpots = new ConcurrentHashMap<>();
        public final Set<UUID> maidAnchoredSet = ConcurrentHashMap.newKeySet();
        public int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        public int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        public String lastReportedMissingSig = "";
        public long lastMissingNotifyTick = -1000L;
        public long lastToolNotifyTick = -1000L;
        public String lastToolNotifySig = "";
        public long lastRecheckTick = 0L;
        public int asyncFactoryWaitTicks = 0;
        public int skippedCount = 0;
        public volatile boolean abortedForShortage = false;
        public boolean completionNotified = false;
        public boolean cleanedUp = false;
        public final Map<UUID, Integer> maidCooldowns = new ConcurrentHashMap<>();
        public final Map<UUID, HiddenJobSupport.BlockBreakTracker> maidBreakTrackers = new ConcurrentHashMap<>();

        public BuildSession(UUID jobId, ResourceKey<Level> dimension, String schematicName) {
            this.jobId = jobId;
            this.dimension = dimension;
            this.schematicName = schematicName;
        }

        public Component displayNameComponent() {
            if (schematicName == null || schematicName.isBlank() || "schematic".equals(schematicName)) {
                return Component.translatable("message.biocomputer_maid_bridge.job.schematic.default_name");
            }
            return Component.literal(schematicName);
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
            maidStandSpots.remove(maidUuid);
            maidAnchoredSet.remove(maidUuid);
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
                if (!e.placed && !e.skipped) return false;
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

    private static final int MAX_SCHEMATIC_ANCHOR_SPAN = 64;
    private static final String BUILTIN_SHELTER_SCHEMATIC = "first_night_shelter.nbt";
    private static final String BUILTIN_SCHEMATIC_RESOURCE_PREFIX = "/assets/" + BiocomputerMaidBridge.MOD_ID + "/schematics/";
    private static final Set<String> FORBIDDEN_BE_NBT_KEYS = Set.of(
        "Items", "Inventory", "Container", "Slots", "SlotItems", "StoredItems",
        "InputItems", "OutputItems", "InputInventory", "OutputInventory",
        "Buffer", "InputBuffer", "OutputBuffer", "HeldItem", "HeldItems",
        "WirelessIO", "WirelessIoSlots", "ArmoryLoadouts", "CanteenItems", "CanteenSlots",
        "FactoryCards", "FactoryCardSlots", "FilterItems", "FilterSlots", "UpgradeSlots", "Upgrades",
        "Backpack", "Backpacks", "InventoryHandler", "ItemHandler", "Item",
        "ForgeCaps", "neoforge:attachments", "Attachments",
        "LootTable", "LootTableSeed", "SpawnData", "SpawnPotentials", "Command"
    );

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
        BlockPos anchor = copy.get(AllDataComponents.SCHEMATIC_ANCHOR);
        if (anchor == null) anchor = fallbackAnchor;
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
        BuildSession session = new BuildSession(
            jobId,
            level.dimension(),
            schematicName == null || schematicName.isBlank() ? "schematic" : schematicName
        );
        final BlockPos effectiveAnchor = anchor.immutable();

        Map<BlockPos, BuildBlockEntry> byPos = new LinkedHashMap<>();
        int guard = 0;
        while (printer.advanceCurrentPos() && guard < 16384) {
            guard++;
            BlockPos targetPos = printer.getCurrentTarget();
            if (targetPos == null) continue;

            // 限制蓝图相对锚点单轴跨度，防止超远外扩绕过选区与权限边界
            if (Math.abs(targetPos.getX() - effectiveAnchor.getX()) > MAX_SCHEMATIC_ANCHOR_SPAN
                || Math.abs(targetPos.getY() - effectiveAnchor.getY()) > MAX_SCHEMATIC_ANCHOR_SPAN
                || Math.abs(targetPos.getZ() - effectiveAnchor.getZ()) > MAX_SCHEMATIC_ANCHOR_SPAN) {
                continue;
            }

            // 严禁收录无有效材料需求（INVALID / 空）的方块，防止免费放置基岩/屏障/命令方块等
            ItemRequirement req = printer.getCurrentRequirement();
            if (req == null || req.isEmpty() || req.isInvalid()) {
                continue;
            }
            List<ItemRequirement.StackRequirement> reqStacks = new ArrayList<>();
            for (ItemRequirement.StackRequirement sr : req.getRequiredItems()) {
                if (sr != null && sr.stack != null && !sr.stack.isEmpty()) {
                    // 保留 Create 原生 StackRequirement / StrictNbtStackRequirement 匹配语义（复制 stack 防外部修改）
                    if (sr instanceof ItemRequirement.StrictNbtStackRequirement) {
                        reqStacks.add(new ItemRequirement.StrictNbtStackRequirement(sr.stack.copy(), sr.usage));
                    } else {
                        reqStacks.add(new ItemRequirement.StackRequirement(sr.stack.copy(), sr.usage));
                    }
                }
            }
            if (reqStacks.isEmpty()) {
                continue;
            }

            printer.handleCurrentTarget((pos, state, be) -> {
                if (state == null || state.isAir()) return;
                if (isForbiddenSchematicBlock(level, pos, state)) return;
                if (Math.abs(pos.getX() - effectiveAnchor.getX()) > MAX_SCHEMATIC_ANCHOR_SPAN
                    || Math.abs(pos.getY() - effectiveAnchor.getY()) > MAX_SCHEMATIC_ANCHOR_SPAN
                    || Math.abs(pos.getZ() - effectiveAnchor.getZ()) > MAX_SCHEMATIC_ANCHOR_SPAN) {
                    return;
                }
                session.minX = Math.min(session.minX, pos.getX());
                session.minY = Math.min(session.minY, pos.getY());
                session.minZ = Math.min(session.minZ, pos.getZ());
                session.maxX = Math.max(session.maxX, pos.getX());
                session.maxY = Math.max(session.maxY, pos.getY());
                session.maxZ = Math.max(session.maxZ, pos.getZ());
                session.occupiedBuildPositions.add(pos.immutable());

                if (level.isLoaded(pos) && level.getBlockState(pos).equals(state)) return;

                CompoundTag beTag = null;
                if (be != null) {
                    try {
                        CompoundTag prepared = BlockHelper.prepareBlockEntityData(level, state, be);
                        beTag = sanitizeSchematicBlockEntityTag(prepared);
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
            session.occupiedBuildPositions.add(p);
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

    private static boolean isForbiddenSchematicBlock(ServerLevel level, BlockPos pos, BlockState state) {
        if (state.getDestroySpeed(level, pos) < 0.0F) return true;
        Block b = state.getBlock();
        return b instanceof CommandBlock
            || b instanceof StructureBlock
            || b instanceof JigsawBlock
            || b instanceof BarrierBlock
            || b instanceof LightBlock
            || b instanceof SpawnerBlock
            || b instanceof TrialSpawnerBlock
            || state.is(Blocks.BEDROCK)
            || state.is(Blocks.END_PORTAL_FRAME)
            || state.is(Blocks.END_PORTAL)
            || state.is(Blocks.NETHER_PORTAL)
            || state.is(Blocks.REINFORCED_DEEPSLATE);
    }

    /**
     * 递归剥离蓝图 BlockEntity NBT 中的所有物品栏/容器/扩展附件/刷怪笼/命令字段，彻底杜绝放置空容器刷物品。
     */
    @Nullable
    private static CompoundTag sanitizeSchematicBlockEntityTag(@Nullable CompoundTag raw) {
        if (raw == null || raw.isEmpty()) return null;
        CompoundTag clean = raw.copy();
        stripForbiddenKeysRecursive(clean);
        return clean.isEmpty() ? null : clean;
    }

    private static void stripForbiddenKeysRecursive(CompoundTag tag) {
        List<String> keys = new ArrayList<>(tag.getAllKeys());
        for (String key : keys) {
            if (FORBIDDEN_BE_NBT_KEYS.contains(key)) {
                tag.remove(key);
                continue;
            }
            Tag child = tag.get(key);
            if (child instanceof CompoundTag ct) {
                stripForbiddenKeysRecursive(ct);
            } else if (child instanceof ListTag lt) {
                for (int i = 0; i < lt.size(); i++) {
                    if (lt.get(i) instanceof CompoundTag elem) {
                        stripForbiddenKeysRecursive(elem);
                    }
                }
            }
        }
    }

    @Nullable
    public static BuildSession getSession(@Nullable UUID jobId) {
        return jobId == null ? null : SESSIONS.get(jobId);
    }

    public static void cleanupSession(@Nullable ServerLevel level, @Nullable UUID jobId) {
        if (jobId == null) return;
        BuildSession session = SESSIONS.remove(jobId);
        if (session != null) {
            cleanupSessionInternal(level, session);
        }
    }

    public static void cleanupSessionsForLevel(ServerLevel level) {
        if (level == null) return;
        ResourceKey<Level> dim = level.dimension();
        List<UUID> toRemove = new ArrayList<>();
        for (Map.Entry<UUID, BuildSession> e : SESSIONS.entrySet()) {
            if (dim.equals(e.getValue().dimension)) {
                toRemove.add(e.getKey());
            }
        }
        for (UUID id : toRemove) {
            BuildSession session = SESSIONS.remove(id);
            if (session != null) {
                cleanupSessionInternal(level, session);
            }
        }
    }

    private static void cleanupSessionInternal(@Nullable ServerLevel level, BuildSession session) {
        synchronized (session) {
            if (session.cleanedUp) return;
            session.cleanedUp = true;
            if (level != null) {
                removeAllTempScaffolds(level, session);
            } else {
                session.tempScaffolds.clear();
            }
            session.clearClaims.clear();
            for (BuildBlockEntry entry : session.buildEntries) {
                entry.claimedBy = null;
            }
            for (HiddenJobSupport.BlockBreakTracker tracker : session.maidBreakTrackers.values()) {
                tracker.clear(level, null);
            }
            session.maidBreakTrackers.clear();
            session.maidCooldowns.clear();
            session.maidStandSpots.clear();
            session.maidAnchoredSet.clear();
        }
    }

    public static void releaseMaidClaims(@Nullable UUID jobId, UUID maidUuid) {
        BuildSession session = getSession(jobId);
        if (session != null) {
            session.releaseClaimsFor(maidUuid);
        }
    }

    public static void clearAll() {
        List<BuildSession> all = new ArrayList<>(SESSIONS.values());
        SESSIONS.clear();
        for (BuildSession s : all) {
            cleanupSessionInternal(null, s);
        }
    }

    /**
     * 单名参建女仆的每刻施工状态机（#13 蓝图安全站桩 + 无限触及距离施工 + #15 缺料自动合成/即时告警）。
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

        UUID maidId = maid.getUUID();
        if (session.abortedForShortage) {
            session.releaseClaimsFor(maidId);
            return StepResult.FAILED;
        }

        // 极小范围头部窒息脱困：仅在女仆真正 isInWall() 窒息时触发，移除每 tick 激进外推传送
        if (maid.isInWall()) {
            BlockPos rescue = findTinySuffocationRescueSpot(level, session, maid.blockPosition());
            if (rescue != null) {
                maid.teleportTo(rescue.getX() + 0.5, rescue.getY() + 0.05, rescue.getZ() + 0.5);
                session.maidStandSpots.put(maidId, rescue);
            }
        }

        // 一次性安全站桩就位：优先在蓝图内部不与任何 occupiedBuildPositions 冲突的安全格站定，无空位则选紧贴蓝图外缘 1~3 格
        BlockPos anchorSpot = session.maidStandSpots.computeIfAbsent(
            maidId,
            k -> findSafeBuilderAnchorSpot(level, session, maid.blockPosition(), maidId)
        );
        if (!session.maidAnchoredSet.contains(maidId)) {
            double anchorDistSqr = maid.distanceToSqr(anchorSpot.getX() + 0.5, anchorSpot.getY() + 0.5, anchorSpot.getZ() + 0.5);
            if (anchorDistSqr > 1.8 * 1.8) {
                if (!nav.walkTo(anchorSpot, 1.5)) {
                    return StepResult.CONTINUE;
                }
            }
            session.maidAnchoredSet.add(maidId);
            HiddenJobSupport.stabilizeMaidForWork(maid, null);
        }

        int cd = session.maidCooldowns.getOrDefault(maidId, 0);
        if (cd > 0) {
            HiddenJobSupport.stabilizeMaidForWork(maid, null);
            session.maidCooldowns.put(maidId, cd - 1);
            return StepResult.CONTINUE;
        }

        UUID opId = HiddenJobSupport.resolveOperatorId(maid, order);

        // ==================== 阶段一：无限触及距离清理挡路障碍 ====================
        HiddenJobSupport.BlockBreakTracker breakTracker = session.maidBreakTrackers.computeIfAbsent(maidId, k -> new HiddenJobSupport.BlockBreakTracker());
        BlockPos clearPos = claimNextClearTarget(level, session, maidId, maid.blockPosition(), maid, station, order, opId);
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

            HiddenJobSupport.stabilizeMaidForWork(maid, clearPos);

            // 按方块类型与挖掘等级匹配/自动合成工具；合成失败立即放弃任务并触发统一告警
            HiddenJobSupport.ToolPrepResult prep = HiddenJobSupport.prepareToolForBlock(level, station, maid, order, cur);
            if (!prep.ready()) {
                breakTracker.clear(level, maid);
                synchronized (session) {
                    session.clearClaims.remove(clearPos);
                    if (!session.abortedForShortage) {
                        session.abortedForShortage = true;
                        Component toolComp = HiddenJobSupport.ToolKind.displayComponentOrGeneric(prep.missingKind());
                        Component blockComp = cur.getBlock().getName();
                        Component msg = prep.insufficientTier()
                            ? Component.translatable("message.biocomputer_maid_bridge.job.schematic.clear_low_tier_tool",
                                session.displayNameComponent(), blockComp, toolComp)
                            : Component.translatable("message.biocomputer_maid_bridge.job.schematic.clear_missing_tool",
                                session.displayNameComponent(), toolComp);
                        HiddenJobSupport.triggerShortageAbort(level, station, maid, order, toolComp, msg);
                    }
                }
                return StepResult.FAILED;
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

        // 若仍有未清理的障碍（被其他协建女仆占用），等待清障阶段全部完成后再进入建造阶段
        boolean hasRemainingClear;
        synchronized (session) {
            session.clearTargets.removeIf(p -> level.isLoaded(p) && (level.getBlockState(p).isAir() || !level.getBlockState(p).getFluidState().isEmpty()));
            hasRemainingClear = !session.clearTargets.isEmpty();
        }
        if (hasRemainingClear) {
            HiddenJobSupport.stabilizeMaidForWork(maid, null);
            session.maidCooldowns.put(maidId, 10);
            return StepResult.CONTINUE;
        }

        // ==================== 阶段二：原地站桩无限触及按序建造 ====================
        BuildBlockEntry entry = claimNextBuildEntry(level, session, maidId, maid.blockPosition());
        if (entry != null) {
            HiddenJobSupport.stabilizeMaidForWork(maid, entry.worldPos);

            if (!hasAllMaterials(level, station, maid, order.ioTag(), entry.requiredItems, opId)) {
                // #15：缺料优先尝试工作区自动合成（支持 2×2 免工作台与 3×3 递归手搓及工厂轨道）
                boolean anyOrderedAsync = false;
                if (station.getCraftingPolicy() != com.lingsan1225.maiddispatch.block.CraftingPolicy.OFF) {
                    for (ItemRequirement.StackRequirement req : entry.requiredItems) {
                        if (req.stack.isEmpty() || req instanceof ItemRequirement.StrictNbtStackRequirement) continue;
                        Predicate<ItemStack> matcher = s -> matchesRequirement(req, s);
                        int have = HiddenJobSupport.countInMaid(maid, matcher)
                            + HiddenJobSupport.countInStationWithdrawIO(level, station, order.ioTag(), matcher, opId);
                        int deficit = req.stack.getCount() - have;
                        if (deficit > 0) {
                            CraftingBridgeService.CraftResult cr = CraftingBridgeService.tryAutoSupplyMissing(
                                level, station, maid, req.stack, Math.min(64, Math.max(deficit, req.stack.getCount() * 4)), order.ioTag(), opId
                            );
                            if (cr.orderedAsync()) {
                                anyOrderedAsync = true;
                            }
                        }
                    }
                } else {
                    for (ItemRequirement.StackRequirement req : entry.requiredItems) {
                        if (!req.stack.isEmpty()) {
                            station.recordMissingMaterial(req.stack, req.stack.getCount(), level.getGameTime());
                            break;
                        }
                    }
                }

                if (!hasAllMaterials(level, station, maid, order.ioTag(), entry.requiredItems, opId)) {
                    if (anyOrderedAsync && session.asyncFactoryWaitTicks < 120) {
                        session.asyncFactoryWaitTicks += 20;
                        synchronized (session) {
                            entry.claimedBy = null;
                        }
                        session.maidCooldowns.put(maidId, 20);
                        return StepResult.CONTINUE;
                    }
                    // 合成失败（或异步工厂超时未出货）：立即放弃任务并触发统一告警，不再无限挂起
                    Component missingItem = resolveFirstMissingItemComponent(level, station, maid, order.ioTag(), entry.requiredItems, opId);
                    synchronized (session) {
                        entry.claimedBy = null;
                        if (!session.abortedForShortage) {
                            session.abortedForShortage = true;
                            HiddenJobSupport.triggerShortageAbort(
                                level, station, maid, order, missingItem,
                                Component.translatable(
                                    "message.biocomputer_maid_bridge.job.schematic.missing_material",
                                    session.displayNameComponent(), missingItem
                                )
                            );
                        }
                    }
                    return StepResult.FAILED;
                }
            }
            session.asyncFactoryWaitTicks = 0;

            List<ItemStack> consumedMaterials = consumeAllMaterials(level, station, maid, order.ioTag(), entry.requiredItems, opId);
            if (consumedMaterials == null) {
                Component missingItem = resolveFirstMissingItemComponent(level, station, maid, order.ioTag(), entry.requiredItems, opId);
                synchronized (session) {
                    entry.claimedBy = null;
                    if (!session.abortedForShortage) {
                        session.abortedForShortage = true;
                        HiddenJobSupport.triggerShortageAbort(
                            level, station, maid, order, missingItem,
                            Component.translatable(
                                "message.biocomputer_maid_bridge.job.schematic.missing_material",
                                session.displayNameComponent(), missingItem
                            )
                        );
                    }
                }
                return StepResult.FAILED;
            }

            boolean placedOk = placeBuildEntryAtomically(level, maid, session, entry);
            if (!placedOk) {
                for (ItemStack consumed : consumedMaterials) {
                    if (consumed.isEmpty()) continue;
                    HiddenJobSupport.refundItemSafely(level, station, maid, order.ioTag(), consumed);
                }
            }

            synchronized (session) {
                if (placedOk) {
                    entry.placed = true;
                    entry.skipped = false;
                } else if (!entry.skipped) {
                    entry.skipped = true;
                    session.skippedCount++;
                }
                entry.missingMaterial = false;
                entry.claimedBy = null;
            }
            session.maidCooldowns.put(maidId, HiddenJobSupport.PLACE_INTERVAL_TICKS);
            return StepResult.CONTINUE;
        }

        // ==================== 完工收尾 ====================
        boolean allDone;
        synchronized (session) {
            allDone = session.isAllDone(level);
            if (allDone && !session.completionNotified) {
                session.completionNotified = true;
                removeAllTempScaffolds(level, session);
                if (session.skippedCount > 0) {
                    int totalEntries = session.buildEntries.size();
                    int placedCount = 0;
                    for (BuildBlockEntry e : session.buildEntries) {
                        if (e.placed) placedCount++;
                    }
                    HiddenJobSupport.notifyPhone(
                        level,
                        station,
                        order,
                        Component.translatable(
                            "message.biocomputer_maid_bridge.job.schematic.done_with_skipped",
                            session.displayNameComponent(), placedCount, totalEntries, session.skippedCount
                        ),
                        true
                    );
                } else {
                    HiddenJobSupport.notifyPhone(
                        level,
                        station,
                        order,
                        Component.translatable("message.biocomputer_maid_bridge.job.schematic.done", session.displayNameComponent()),
                        false
                    );
                }
            }
        }
        if (allDone) {
            return StepResult.DONE;
        }
        HiddenJobSupport.stabilizeMaidForWork(maid, null);
        session.maidCooldowns.put(maidId, 10);
        return StepResult.CONTINUE;
    }

    /**
     * 安全站桩选点算法（#13）：
     * 1. 优先在蓝图内部不与任何 occupiedBuildPositions 冲突（脚、头均不重叠且脚下非待清格）的格子里，
     *    挑选脚下非流体实心、头顶不窒息、非悬崖的安全落脚点（放行 ≤4 层雪/地毯/下半砖）；
     * 2. 若蓝图全实心无空位，则回退紧贴蓝图外缘 1~3 格（必要时扩至 5 格）内的安全点。
     */
    private static BlockPos findSafeBuilderAnchorSpot(
        ServerLevel level,
        BuildSession session,
        BlockPos maidPos,
        UUID maidId
    ) {
        Set<BlockPos> usedByOthers = new HashSet<>();
        for (Map.Entry<UUID, BlockPos> e : session.maidStandSpots.entrySet()) {
            if (!maidId.equals(e.getKey()) && e.getValue() != null) {
                usedByOthers.add(e.getValue());
            }
        }
        Set<BlockPos> clearSet;
        synchronized (session) {
            clearSet = new HashSet<>(session.clearTargets);
        }

        double centerX = (session.minX + session.maxX) * 0.5;
        double centerZ = (session.minZ + session.maxZ) * 0.5;

        // 阶段 1：优先在蓝图内部寻找不与待清/待建重叠的安全站桩点
        BlockPos bestInside = null;
        double bestInsideScore = Double.MAX_VALUE;
        int minScanY = Math.max(level.getMinBuildHeight() + 1, session.minY - 1);
        int maxScanY = Math.min(level.getMaxBuildHeight() - 3, session.maxY + 1);
        for (int y = minScanY; y <= maxScanY; y++) {
            for (int x = session.minX; x <= session.maxX; x++) {
                for (int z = session.minZ; z <= session.maxZ; z++) {
                    BlockPos cand = new BlockPos(x, y, z);
                    if (isOverlappingBlueprint(session, clearSet, cand)) continue;
                    if (!isSafeBuilderStandSpot(level, cand)) continue;
                    double cliffPenalty = computeCliffPenalty(level, cand);
                    double crowdPenalty = usedByOthers.contains(cand) ? 25.0 : 0.0;
                    double distCenter = Math.hypot(x - centerX, z - centerZ);
                    double distMaid = Math.sqrt(cand.distSqr(maidPos));
                    double heightBias = Math.abs(y - session.minY) * 1.5;
                    double score = distCenter * 0.8 + distMaid * 0.35 + heightBias + cliffPenalty + crowdPenalty;
                    if (score < bestInsideScore) {
                        bestInsideScore = score;
                        bestInside = cand.immutable();
                    }
                }
            }
        }
        if (bestInside != null) {
            return bestInside;
        }

        // 阶段 2：蓝图全实心无空位时，紧贴蓝图外缘 1~3 格（必要时扩至 5 格）找安全站桩点
        BlockPos bestOutside = null;
        double bestOutsideScore = Double.MAX_VALUE;
        for (int margin = 1; margin <= 5; margin++) {
            int oMinX = session.minX - margin;
            int oMaxX = session.maxX + margin;
            int oMinZ = session.minZ - margin;
            int oMaxZ = session.maxZ + margin;
            for (int x = oMinX; x <= oMaxX; x++) {
                for (int z = oMinZ; z <= oMaxZ; z++) {
                    boolean onRing = (x == oMinX || x == oMaxX || z == oMinZ || z == oMaxZ);
                    if (!onRing) continue;
                    for (int y = minScanY - 2; y <= maxScanY + 1; y++) {
                        if (y < level.getMinBuildHeight() + 1 || y > level.getMaxBuildHeight() - 3) continue;
                        BlockPos cand = new BlockPos(x, y, z);
                        if (isOverlappingBlueprint(session, clearSet, cand)) continue;
                        if (!isSafeBuilderStandSpot(level, cand)) continue;
                        double cliffPenalty = computeCliffPenalty(level, cand);
                        double crowdPenalty = usedByOthers.contains(cand) ? 25.0 : 0.0;
                        double distMaid = Math.sqrt(cand.distSqr(maidPos));
                        double score = margin * 3.0 + distMaid * 0.4 + Math.abs(y - session.minY) * 1.2 + cliffPenalty + crowdPenalty;
                        if (score < bestOutsideScore) {
                            bestOutsideScore = score;
                            bestOutside = cand.immutable();
                        }
                    }
                }
            }
            if (bestOutside != null && margin <= 3) {
                return bestOutside;
            }
        }
        if (bestOutside != null) {
            return bestOutside;
        }

        BlockPos fallback = StationWarpHelper.findSafeWarpPos(level, maidPos);
        return fallback != null ? fallback : maidPos.immutable();
    }

    /**
     * 仅在女仆真正 isInWall() 头部窒息时的极小范围（1~3 格）脱困选点。
     */
    @Nullable
    private static BlockPos findTinySuffocationRescueSpot(ServerLevel level, BuildSession session, BlockPos origin) {
        Set<BlockPos> clearSet;
        synchronized (session) {
            clearSet = new HashSet<>(session.clearTargets);
        }
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int r = 1; r <= 3; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    for (int dy = -1; dy <= 2; dy++) {
                        BlockPos cand = origin.offset(dx, dy, dz);
                        if (isOverlappingBlueprint(session, clearSet, cand)) continue;
                        if (!isSafeBuilderStandSpot(level, cand)) continue;
                        double d = cand.distSqr(origin);
                        if (d < bestDist) {
                            bestDist = d;
                            best = cand.immutable();
                        }
                    }
                }
            }
            if (best != null) return best;
        }
        return null;
    }

    private static boolean isOverlappingBlueprint(BuildSession session, Set<BlockPos> clearSet, BlockPos feetPos) {
        return session.occupiedBuildPositions.contains(feetPos)
            || session.occupiedBuildPositions.contains(feetPos.above())
            || clearSet.contains(feetPos.below());
    }

    /**
     * 蓝图安全落脚点校验（放行 ≤4 层积雪、地毯、下半砖等合法可站表面，排除流体与伤害方块）。
     */
    private static boolean isSafeBuilderStandSpot(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos) || !level.isLoaded(pos.above()) || !level.isLoaded(pos.below())) return false;
        BlockState feet = level.getBlockState(pos);
        BlockState head = level.getBlockState(pos.above());
        BlockState floor = level.getBlockState(pos.below());
        if (!feet.getFluidState().isEmpty() || !head.getFluidState().isEmpty() || !floor.getFluidState().isEmpty()) {
            return false;
        }
        if (!StationWarpHelper.isPassableStandFeet(level, pos)) return false;
        if (!StationWarpHelper.isPassableStandHead(level, pos.above())) return false;
        if (floor.getCollisionShape(level, pos.below()).isEmpty()) return false;
        return !floor.is(Blocks.MAGMA_BLOCK)
            && !floor.is(Blocks.CACTUS)
            && !floor.is(Blocks.CAMPFIRE)
            && !floor.is(Blocks.SOUL_CAMPFIRE)
            && !floor.is(Blocks.SWEET_BERRY_BUSH);
    }

    private static double computeCliffPenalty(ServerLevel level, BlockPos pos) {
        int solidNeighbors = 0;
        BlockPos floorPos = pos.below();
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos nbFloor = floorPos.relative(dir);
            if (level.isLoaded(nbFloor)
                && !level.getBlockState(nbFloor).getCollisionShape(level, nbFloor).isEmpty()
                && level.getBlockState(nbFloor).getFluidState().isEmpty()) {
                solidNeighbors++;
            } else if (level.isLoaded(nbFloor.below())
                && !level.getBlockState(nbFloor.below()).getCollisionShape(level, nbFloor.below()).isEmpty()
                && level.getBlockState(nbFloor.below()).getFluidState().isEmpty()) {
                solidNeighbors++;
            }
        }
        if (solidNeighbors >= 3) return 0.0;
        if (solidNeighbors == 2) return 4.0;
        if (solidNeighbors == 1) return 14.0;
        return 32.0;
    }

    private static Component resolveFirstMissingItemComponent(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        List<ItemRequirement.StackRequirement> reqs,
        @Nullable UUID operatorId
    ) {
        for (ItemRequirement.StackRequirement req : reqs) {
            if (req.stack.isEmpty()) continue;
            int need = Math.max(1, req.stack.getCount());
            Predicate<ItemStack> matcher = s -> matchesRequirement(req, s);
            int have = HiddenJobSupport.countInMaid(maid, matcher)
                + HiddenJobSupport.countInStationWithdrawIO(level, station, ioTag, matcher, operatorId);
            if (have < need) {
                return req.stack.getHoverName();
            }
        }
        return reqs.isEmpty()
            ? Component.translatable("message.biocomputer_maid_bridge.job.schematic.building_material")
            : reqs.getFirst().stack.getHoverName();
    }

    @Nullable
    private static BlockPos claimNextClearTarget(
        ServerLevel level,
        BuildSession session,
        UUID maidId,
        BlockPos maidPos,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        @Nullable UUID operatorId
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
                    || hasAvailableToolFor(level, station, maid, order.ioTag(), req.kind(), st, st.requiresCorrectToolForDrops(), operatorId);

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
        boolean requireHarvestTier,
        @Nullable UUID operatorId
    ) {
        if (HiddenJobSupport.matchesToolForBlock(maid.getMainHandItem(), kind, state, requireHarvestTier)) return true;
        if (HiddenJobSupport.countInMaid(maid, s -> HiddenJobSupport.matchesToolForBlock(s, kind, state, requireHarvestTier)) > 0) return true;
        return HiddenJobSupport.countInToolboxOrWithdrawIO(level, station, ioTag, s -> HiddenJobSupport.matchesToolForBlock(s, kind, state, requireHarvestTier), operatorId) > 0;
    }

    @Nullable
    private static BuildBlockEntry claimNextBuildEntry(ServerLevel level, BuildSession session, UUID maidId, BlockPos maidPos) {
        synchronized (session) {
            for (BuildBlockEntry e : session.buildEntries) {
                if (!e.placed && !e.skipped && !e.missingMaterial && maidId.equals(e.claimedBy)) {
                    return e;
                }
            }
            BuildBlockEntry best = null;
            double bestScore = Double.MAX_VALUE;
            for (BuildBlockEntry e : session.buildEntries) {
                if (e.placed || e.skipped || e.missingMaterial || e.claimedBy != null) continue;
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

    private static boolean matchesRequirement(ItemRequirement.StackRequirement req, ItemStack candidate) {
        if (candidate == null || candidate.isEmpty()) return false;
        // 严禁消耗带非空容器内容物的方块物品（如装满物品的潜影盒/收纳袋）充当建筑材料
        if (HiddenJobSupport.hasNonEmptyContainerContents(candidate)) return false;
        if (req instanceof ItemRequirement.StrictNbtStackRequirement) {
            return req.matches(candidate);
        }
        // 普通建筑材料需求仅匹配纯默认栈，防止误扣带图案旗帜/受损装备/附魔或定制组件物品
        if (!CraftingBridgeService.isPlainIngredientStack(candidate)) {
            return false;
        }
        return req.matches(candidate);
    }

    private static boolean hasAllMaterials(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        List<ItemRequirement.StackRequirement> reqs,
        @Nullable UUID operatorId
    ) {
        if (reqs.isEmpty()) return true;
        for (ItemRequirement.StackRequirement req : reqs) {
            int need = Math.max(1, req.stack.getCount());
            Predicate<ItemStack> matcher = s -> matchesRequirement(req, s);
            int have = HiddenJobSupport.countInMaid(maid, matcher)
                + HiddenJobSupport.countInStationWithdrawIO(level, station, ioTag, matcher, operatorId);
            if (have < need) return false;
        }
        return true;
    }

    @Nullable
    private static List<ItemStack> consumeAllMaterials(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        List<ItemRequirement.StackRequirement> reqs,
        @Nullable UUID operatorId
    ) {
        if (reqs.isEmpty()) return List.of();
        if (!hasAllMaterials(level, station, maid, ioTag, reqs, operatorId)) return null;
        List<ItemStack> consumed = new ArrayList<>();
        for (ItemRequirement.StackRequirement req : reqs) {
            int need = Math.max(1, req.stack.getCount());
            Predicate<ItemStack> matcher = s -> matchesRequirement(req, s);
            for (int i = 0; i < need; i++) {
                ItemStack pulled = HiddenJobSupport.extractOneMaterial(level, station, maid, ioTag, matcher, null, operatorId);
                if (pulled.isEmpty()) {
                    // 半途扣料失败时全额回滚已扣材料
                    for (ItemStack prev : consumed) {
                        HiddenJobSupport.refundItemSafely(level, station, maid, ioTag, prev);
                    }
                    return null;
                }
                consumed.add(pulled);
            }
        }
        return consumed;
    }

    /**
     * 启动时自动释放内置预设蓝图（仅缺失时补齐，已有文件绝不覆盖）：
     * 防止 PCL2 导出整合包默认忽略 schematics/ 目录后导致预设安全屋蓝图丢失。
     */
    public static void ensureBuiltinSchematicsExtracted() {
        extractBuiltinSchematicIfMissing(
            BUILTIN_SHELTER_SCHEMATIC,
            CreatePaths.SCHEMATICS_DIR.resolve(BUILTIN_SHELTER_SCHEMATIC)
        );
        extractBuiltinSchematicIfMissing(
            BUILTIN_SHELTER_SCHEMATIC,
            CreatePaths.UPLOADED_SCHEMATICS_DIR.resolve("starter").resolve(BUILTIN_SHELTER_SCHEMATIC)
        );
    }

    private static boolean extractBuiltinSchematicIfMissing(String resourceFileName, Path targetPath) {
        if (resourceFileName == null || resourceFileName.isBlank() || containsPathSeparator(resourceFileName)) {
            return false;
        }
        try {
            Path normalized = targetPath.normalize();
            if (Files.isRegularFile(normalized)) {
                return true;
            }
            String classpathLocation = BUILTIN_SCHEMATIC_RESOURCE_PREFIX + resourceFileName;
            try (InputStream in = SchematicBuildManager.class.getResourceAsStream(classpathLocation)) {
                if (in == null) {
                    return false;
                }
                Path parent = normalized.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.copy(in, normalized, StandardCopyOption.REPLACE_EXISTING);
                BiocomputerMaidBridge.LOGGER.info("Extracted builtin schematic {} -> {}", resourceFileName, normalized);
                return true;
            }
        } catch (Exception e) {
            BiocomputerMaidBridge.LOGGER.warn("Failed to extract builtin schematic {} to {}: {}", resourceFileName, targetPath, e.getMessage());
            return false;
        }
    }

    /**
     * 服务端蓝图兜底：当新手直接领取预制蓝图（未经过蓝图桌上传）或运行中 schematics/ 被误删时，
     * 优先从根目录 schematics/<file> 复制到 uploaded/<owner>/<file>；若根目录也缺失，则从 jar 内置资源流释放兜底！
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
                return;
            }

            // 根目录 schematics/ 缺失时，尝试从模组内置 classpath 资源释放兜底
            if (extractBuiltinSchematicIfMissing(file, localSrc) && Files.isRegularFile(localSrc)) {
                Files.createDirectories(uploaded.getParent());
                Files.copy(localSrc, uploaded, StandardCopyOption.REPLACE_EXISTING);
            } else {
                extractBuiltinSchematicIfMissing(file, uploaded);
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
    private static boolean placeBuildEntryAtomically(
        ServerLevel level,
        EntityMaid maid,
        BuildSession session,
        BuildBlockEntry entry
    ) {
        BlockState state = entry.targetState;
        BlockPos pos = entry.worldPos;
        net.minecraft.server.level.ServerPlayer actor = HiddenJobSupport.resolveOnlineOrderActor(level, maid);

        if (state.getBlock() instanceof DoorBlock && state.hasProperty(DoorBlock.HALF)) {
            DoubleBlockHalf half = state.getValue(DoorBlock.HALF);
            BlockPos partnerPos = half == DoubleBlockHalf.LOWER ? pos.above() : pos.below();
            BuildBlockEntry partner = findEntryAt(session, partnerPos);
            if (partner != null && partner.targetState.getBlock() == state.getBlock()) {
                if (!level.isLoaded(pos) || !level.isLoaded(partnerPos)) return false;
                if (actor == null || !level.mayInteract(actor, pos) || !level.mayInteract(actor, partnerPos)) {
                    return false;
                }
                var snapMain = net.neoforged.neoforge.common.util.BlockSnapshot.create(level.dimension(), level, pos);
                var snapPartner = net.neoforged.neoforge.common.util.BlockSnapshot.create(level.dimension(), level, partnerPos);
                BlockState againstMain = level.getBlockState(pos.below());
                BlockState againstPartner = level.getBlockState(partnerPos.below());
                if (!level.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE)) {
                    return false;
                }
                if (!level.setBlock(partnerPos, partner.targetState, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE)) {
                    snapMain.restore(Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                    return false;
                }
                var eventActor = HiddenJobSupport.createSyntheticEventActor(level, maid, actor);
                var evtMain = new net.neoforged.neoforge.event.level.BlockEvent.EntityPlaceEvent(snapMain, againstMain, eventActor);
                var evtPartner = new net.neoforged.neoforge.event.level.BlockEvent.EntityPlaceEvent(snapPartner, againstPartner, eventActor);
                net.neoforged.neoforge.common.NeoForge.EVENT_BUS.post(evtMain);
                net.neoforged.neoforge.common.NeoForge.EVENT_BUS.post(evtPartner);
                if (evtMain.isCanceled() || evtPartner.isCanceled()) {
                    snapPartner.restore(Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                    snapMain.restore(Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                    return false;
                }
                level.blockUpdated(pos, state.getBlock());
                level.blockUpdated(partnerPos, partner.targetState.getBlock());
                maid.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                synchronized (session) {
                    partner.placed = true;
                    partner.missingMaterial = false;
                    partner.claimedBy = null;
                }
                return true;
            }
        } else if (state.getBlock() instanceof BedBlock && state.hasProperty(BedBlock.PART) && state.hasProperty(BedBlock.FACING)) {
            BedPart part = state.getValue(BedBlock.PART);
            Direction facing = state.getValue(BedBlock.FACING);
            BlockPos partnerPos = part == BedPart.FOOT ? pos.relative(facing) : pos.relative(facing.getOpposite());
            BuildBlockEntry partner = findEntryAt(session, partnerPos);
            if (partner != null && partner.targetState.getBlock() == state.getBlock()) {
                if (!level.isLoaded(pos) || !level.isLoaded(partnerPos)) return false;
                if (actor == null || !level.mayInteract(actor, pos) || !level.mayInteract(actor, partnerPos)) {
                    return false;
                }
                var snapMain = net.neoforged.neoforge.common.util.BlockSnapshot.create(level.dimension(), level, pos);
                var snapPartner = net.neoforged.neoforge.common.util.BlockSnapshot.create(level.dimension(), level, partnerPos);
                BlockState againstMain = level.getBlockState(pos.below());
                BlockState againstPartner = level.getBlockState(partnerPos.below());
                if (!level.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE)) {
                    return false;
                }
                if (!level.setBlock(partnerPos, partner.targetState, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE)) {
                    snapMain.restore(Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                    return false;
                }
                var eventActor = HiddenJobSupport.createSyntheticEventActor(level, maid, actor);
                var evtMain = new net.neoforged.neoforge.event.level.BlockEvent.EntityPlaceEvent(snapMain, againstMain, eventActor);
                var evtPartner = new net.neoforged.neoforge.event.level.BlockEvent.EntityPlaceEvent(snapPartner, againstPartner, eventActor);
                net.neoforged.neoforge.common.NeoForge.EVENT_BUS.post(evtMain);
                net.neoforged.neoforge.common.NeoForge.EVENT_BUS.post(evtPartner);
                if (evtMain.isCanceled() || evtPartner.isCanceled()) {
                    snapPartner.restore(Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                    snapMain.restore(Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                    return false;
                }
                level.blockUpdated(pos, state.getBlock());
                level.blockUpdated(partnerPos, partner.targetState.getBlock());
                maid.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                synchronized (session) {
                    partner.placed = true;
                    partner.missingMaterial = false;
                    partner.claimedBy = null;
                }
                return true;
            }
        }

        if (!HiddenJobSupport.placeBlockWithEffects(level, maid, pos, state)) {
            return false;
        }
        if (entry.blockEntityTag != null && !entry.blockEntityTag.isEmpty()) {
            var be = level.getBlockEntity(pos);
            if (be != null) {
                try {
                    be.loadWithComponents(entry.blockEntityTag, level.registryAccess());
                    be.setChanged();
                } catch (Exception ignored) {}
            }
        }
        return true;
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
}
