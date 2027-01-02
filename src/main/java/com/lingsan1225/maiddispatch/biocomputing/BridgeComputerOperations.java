package com.lingsan1225.maiddispatch.biocomputing;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.block.AlertState;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.compat.MaidRestaurantCompat;
import com.lingsan1225.maiddispatch.data.OrderTracker;
import com.lingsan1225.maiddispatch.data.StationRegistryData;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.lingsan1225.maiddispatch.maid.jobs.ChunkMiningJob;
import com.lingsan1225.maiddispatch.maid.jobs.CraftingBridgeService;
import com.lingsan1225.maiddispatch.maid.jobs.SchematicBuildManager;
import com.lingsan1225.maiddispatch.phone.PhoneWishData;
import com.lingsan1225.maiddispatch.phone.StationMessages;
import com.lingsan1225.maiddispatch.phone.StationNames;
import com.nobodiiiii.createbiotech.api.biocomputing.ComputerOperations;
import com.nobodiiiii.createbiotech.api.biocomputing.ComputerOperations.Context;
import com.nobodiiiii.createbiotech.api.biocomputing.ComputerOperations.Type;
import com.nobodiiiii.createbiotech.api.biocomputing.ComputerOperations.Value;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 向 Create: Biotech 能工智人官方 API（ComputerOperations）注册全部指令与传感积木。
 * 必须在 FMLCommonSetupEvent（首次数据重载 freeze 之前）调用 {@link #registerAll()}，
 * 且所有操作 ID 严格使用 biocomputer_maid_bridge 命名空间。
 */
public final class BridgeComputerOperations {
    private static boolean registered = false;

    /**
     * 每台能工智人（按维度+坐标键）独立的派单可选参数上下文：
     * 让主派遣积木保持极简 3 槽清晰易读，半径/持续秒数/隙间标签由独立前置短积木按需设定。
     */
    private static final class DispatchOptions {
        int radius = 8;
        int durationSeconds = 0;
        String ioTag = "";
        String itemId = "";
        int itemCount = 0;
    }

    private static final Map<String, DispatchOptions> COMPUTER_OPTIONS = new ConcurrentHashMap<>();

    /**
     * 蓝图立项延迟队列：将磁盘读取 .nbt 与 SchematicPrinter 假世界扫描移出能工智人单刻执行预算，
     * 彻底根除「机组单刻执行时间超限，程序已停止」报错。
     */
    private record PendingSchematicBuild(
        ResourceKey<Level> dimension,
        BlockPos computerPos,
        String stationName,
        String effectiveIoTag,
        @Nullable UUID operator,
        PhoneWishData.WishEnvelope wishEnv
    ) {}

    private static final int MAX_PENDING_SCHEMATIC_BUILDS = 32;
    private static final Queue<PendingSchematicBuild> PENDING_SCHEMATIC_BUILDS = new ConcurrentLinkedQueue<>();

    /** 农田扫描短时缓存（10 tick），防止大范围选区频繁巡检挤爆单刻预算 */
    private record CropScanCacheEntry(long tick, int mature, int total) {}

    private static final Map<String, CropScanCacheEntry> CROP_SCAN_CACHE = new ConcurrentHashMap<>();

    private BridgeComputerOperations() {}

    private static DispatchOptions optionsOf(Context ctx) {
        String key = ctx.level().dimension().location() + "@" + ctx.position().asLong();
        return COMPUTER_OPTIONS.computeIfAbsent(key, k -> new DispatchOptions());
    }

    /**
     * 解析本次能工智人指令的有效鉴权操作者 UUID：
     * - 玩家手动拉杆/执行时，记录并沿用 ctx.operator()；
     * - 红石上升沿自动运行时（ctx.operator() == null），仅回退至本台能工智人显式绑定的所有者 UUID，
     *   未绑定时返回 null（将被已归属休息站的 canOperatorAccess(null) == false 严格拦截）。
     */
    @Nullable
    private static UUID resolveEffectiveOperator(Context ctx) {
        String compKey = PhoneWishData.computerKey(ctx.level().dimension().location(), ctx.position());
        UUID direct = ctx.operator();
        if (direct != null) {
            PhoneWishData.get(ctx.level()).setComputerOperator(compKey, direct);
            return direct;
        }
        return PhoneWishData.get(ctx.level()).getComputerOperator(compKey);
    }

    public static void clearOptionsForLevel(ResourceLocation dimensionId) {
        String prefix = dimensionId.toString() + "@";
        COMPUTER_OPTIONS.keySet().removeIf(k -> k.startsWith(prefix));
        CROP_SCAN_CACHE.keySet().removeIf(k -> k.startsWith(prefix));
    }

    public static void clearAllOptions() {
        COMPUTER_OPTIONS.clear();
        PENDING_SCHEMATIC_BUILDS.clear();
        CROP_SCAN_CACHE.clear();
    }

    /**
     * 在 ServerTickEvent.Post 独立消费蓝图立项请求（不占用能工智人单刻执行预算）。
     */
    public static void flushPendingSchematicBuilds(MinecraftServer server) {
        // 每刻最多立项 2 个蓝图，平滑分摊磁盘与假世界扫描耗时
        int processed = 0;
        while (processed < 2) {
            PendingSchematicBuild req = PENDING_SCHEMATIC_BUILDS.poll();
            if (req == null) break;
            processed++;

            ServerLevel level = server.getLevel(req.dimension());
            if (level == null) continue;

            PhoneWishData wishData = PhoneWishData.get(level);
            PhoneWishData.WishEnvelope env = req.wishEnv();
            String compKey = PhoneWishData.computerKey(level.dimension().location(), req.computerPos());

            // 跨维愿望维度核对：防止在另一维度发出的坐标误在能工智人所在维度错位施工
            if (env.senderDim() != null && !env.senderDim().equals(level.dimension().location())) {
                wishData.sendReplyToPhone(
                    level, req.computerPos(), StationMessages.biocomputerSender(),
                    Component.translatable("message.biocomputer_maid_bridge.biocomputer.schematic_dim_mismatch"), true
                );
                continue;
            }
            net.minecraft.server.level.ServerPlayer opSp = resolveOnlineOperator(level, req.operator(), env.senderUuid());
            if (opSp == null || !canPlayerModifyArea(level, opSp, env.targetPos(), env.boxMin(), env.boxMax())) {
                wishData.sendReplyToPhone(
                    level, req.computerPos(), StationMessages.biocomputerSender(),
                    Component.translatable("message.biocomputer_maid_bridge.biocomputer.schematic_no_op_permission"), true
                );
                continue;
            }

            ItemStack schStack = ItemStack.parseOptional(level.registryAccess(), env.schematicStackTag());
            if (schStack.isEmpty()) {
                wishData.sendReplyToPhone(
                    level, req.computerPos(), StationMessages.biocomputerSender(),
                    Component.translatable("message.biocomputer_maid_bridge.biocomputer.schematic_parse_failed"), true
                );
                continue;
            }

            MaidRestStationBlockEntity station = StationRegistryData.get(level)
                .pickBestStationForDispatch(level, req.stationName(), req.operator(), env.targetPos());
            if (station == null) {
                wishData.sendReplyToPhone(
                    level, req.computerPos(), StationMessages.biocomputerSender(),
                    Component.translatable(
                        "message.biocomputer_maid_bridge.biocomputer.station_not_found",
                        StationNames.displayComponent(req.stationName())
                    ),
                    true
                );
                continue;
            }

            if (!com.lingsan1225.maiddispatch.compat.ModCompat.isCreateLoaded()) {
                wishData.sendReplyToPhone(
                    level, req.computerPos(), StationMessages.biocomputerSender(),
                    Component.translatable("message.biocomputer_maid_bridge.biocomputer.schematic_no_create"), true
                );
                continue;
            }
            SchematicBuildManager.BuildSession session = SchematicBuildManager.createSession(
                level, schStack, env.targetPos(), env.schematicFile()
            );
            if (session == null) {
                wishData.sendReplyToPhone(
                    level, req.computerPos(), StationMessages.biocomputerSender(),
                    Component.translatable("message.biocomputer_maid_bridge.direct.schematic_load_failed", env.schematicFile()),
                    true
                );
                continue;
            }
            BlockPos schMin = session.minX <= session.maxX ? new BlockPos(session.minX, session.minY, session.minZ) : env.targetPos();
            BlockPos schMax = session.minX <= session.maxX ? new BlockPos(session.maxX, session.maxY, session.maxZ) : env.targetPos();
            if (!canPlayerModifyArea(level, opSp, env.targetPos(), schMin, schMax)) {
                SchematicBuildManager.cleanupSession(level, session.jobId);
                wishData.sendReplyToPhone(
                    level, req.computerPos(), StationMessages.biocomputerSender(),
                    Component.translatable("message.biocomputer_maid_bridge.biocomputer.schematic_area_no_permission"), true
                );
                continue;
            }

            StationTaskOrder baseOrder = new StationTaskOrder(
                StationTaskOrder.OrderKind.BUILD_SCHEMATIC,
                "build_schematic",
                null,
                env.targetPos(),
                8,
                0,
                req.effectiveIoTag(),
                req.operator(),
                level.getGameTime(),
                null,
                env.boxMin(),
                env.boxMax(),
                env.schematicFile(),
                0,
                env.forcePreciousOverride(),
                compKey,
                env.senderUuid(),
                session.jobId
            );
            int recruited = station.enqueueCollaborativeSchematicBuild(level, baseOrder, session.jobId);
            if (recruited <= 0) {
                SchematicBuildManager.cleanupSession(level, session.jobId);
            }
            wishData.sendReplyToPhone(
                level, req.computerPos(), StationMessages.stationSender(station.getStationName()),
                recruited > 0
                    ? Component.translatable(
                        "message.biocomputer_maid_bridge.biocomputer.schematic_started",
                        session.schematicName, recruited, session.clearTargets.size(), session.buildEntries.size()
                    )
                    : Component.translatable("message.biocomputer_maid_bridge.direct.schematic_queue_full", session.schematicName),
                recruited <= 0
            );
        }
    }

    public static synchronized void registerAll() {
        if (registered) return;
        registered = true;

        // ==================== 指令积木（Commands） ====================

        // 0a. 设置本机派单半径与持续时间（短积木：2 参）
        ComputerOperations.registerCommand(
            id("set_dispatch_range"),
            List.of(Type.NUMBER, Type.NUMBER),
            ctx -> {
                DispatchOptions opts = optionsOf(ctx);
                opts.radius = clampRadius((int) Math.round(numAt(ctx, 0, 8)));
                opts.durationSeconds = Math.max(0, (int) Math.round(numAt(ctx, 1, 0)));
            }
        );

        // 0b. 设置本机派单使用的隙间标签（短积木：1 参，留空为通用降级隙间）
        ComputerOperations.registerCommand(
            id("set_dispatch_io_tag"),
            List.of(Type.TEXT),
            ctx -> optionsOf(ctx).ioTag = textAt(ctx, 0)
        );

        // 1. 派遣休息站到指定中心坐标（或对角两点矩形区）执行内置女仆模式
        // inputs: [stationName, posOrBoxText]
        ComputerOperations.registerCommand(
            id("dispatch_task"),
            List.of(Type.TEXT, Type.TEXT),
            ctx -> {
                String stationName = textAt(ctx, 0);
                DispatchOptions opts = optionsOf(ctx);
                ParsedArea area = parseArea(textAt(ctx, 1), ctx.position(), opts.radius);
                String mode = ctx.parameters().getOrDefault("mode", "farm");

                if (area == null || stationName.isBlank()) return;
                UUID effectiveOp = resolveEffectiveOperator(ctx);
                MaidRestStationBlockEntity station = StationRegistryData.get(ctx.level())
                    .pickBestStationForDispatch(ctx.level(), stationName, effectiveOp, area.center());
                if (station == null) return;

                String compKey = PhoneWishData.computerKey(ctx.level().dimension().location(), ctx.position());
                net.minecraft.server.level.ServerPlayer opSp = resolveOnlineOperator(ctx.level(), effectiveOp, null);
                if (opSp == null || !canPlayerModifyArea(ctx.level(), opSp, area.center(), area.minPos(), area.maxPos())) {
                    if (effectiveOp != null) {
                        PhoneWishData.get(ctx.level()).pushDirectNotification(
                            ctx.level(), effectiveOp, compKey, StationMessages.stationSender(station.getStationName()),
                            Component.translatable("message.biocomputer_maid_bridge.biocomputer.dispatch_no_permission"), true
                        );
                    }
                    return;
                }

                StationTaskOrder order = new StationTaskOrder(
                    StationTaskOrder.OrderKind.MAID_TASK,
                    mode,
                    null,
                    area.center(),
                    area.radius(),
                    opts.durationSeconds,
                    opts.ioTag,
                    effectiveOp,
                    ctx.level().getGameTime(),
                    OrderTracker.startBatch(compKey, 1),
                    area.explicitBox() ? area.minPos() : null,
                    area.explicitBox() ? area.maxPos() : null,
                    "",
                    0,
                    false,
                    compKey,
                    effectiveOp,
                    null
                );
                if (!station.enqueueOrder(ctx.level(), order)) {
                    OrderTracker.markWorkerDone(order.batchId(), OrderTracker.STATUS_FAILED);
                }
            }
        );

        // 2. 派遣执行第三方车万女仆附属任务（支持单点或对角两点矩形区）
        // inputs: [stationName, posOrBoxText, taskIdText]
        ComputerOperations.registerCommand(
            id("dispatch_external_task"),
            List.of(Type.TEXT, Type.TEXT, Type.TEXT),
            ctx -> {
                String stationName = textAt(ctx, 0);
                DispatchOptions opts = optionsOf(ctx);
                ParsedArea area = parseArea(textAt(ctx, 1), ctx.position(), opts.radius);
                String rawTaskId = textAt(ctx, 2);

                if (area == null || stationName.isBlank() || rawTaskId.isBlank()) return;
                ResourceLocation extUid = ResourceLocation.tryParse(rawTaskId);
                UUID effectiveOp = resolveEffectiveOperator(ctx);
                MaidRestStationBlockEntity station = StationRegistryData.get(ctx.level())
                    .pickBestStationForDispatch(ctx.level(), stationName, effectiveOp, area.center());
                if (station == null) return;

                String compKey = PhoneWishData.computerKey(ctx.level().dimension().location(), ctx.position());
                net.minecraft.server.level.ServerPlayer opSp = resolveOnlineOperator(ctx.level(), effectiveOp, null);
                if (opSp == null || !canPlayerModifyArea(ctx.level(), opSp, area.center(), area.minPos(), area.maxPos())) {
                    if (effectiveOp != null) {
                        PhoneWishData.get(ctx.level()).pushDirectNotification(
                            ctx.level(), effectiveOp, compKey, StationMessages.stationSender(station.getStationName()),
                            Component.translatable("message.biocomputer_maid_bridge.biocomputer.dispatch_ext_no_permission"), true
                        );
                    }
                    return;
                }

                StationTaskOrder order = new StationTaskOrder(
                    StationTaskOrder.OrderKind.MAID_TASK,
                    rawTaskId,
                    extUid,
                    area.center(),
                    area.radius(),
                    opts.durationSeconds,
                    opts.ioTag,
                    effectiveOp,
                    ctx.level().getGameTime(),
                    OrderTracker.startBatch(compKey, 1),
                    area.explicitBox() ? area.minPos() : null,
                    area.explicitBox() ? area.maxPos() : null,
                    "",
                    0,
                    false,
                    compKey,
                    effectiveOp,
                    null
                );
                if (!station.enqueueOrder(ctx.level(), order)) {
                    OrderTracker.markWorkerDone(order.batchId(), OrderTracker.STATUS_FAILED);
                }
            }
        );

        // 3. 派遣按隙间标签执行卸货或取货（mode: deposit / withdraw）
        // inputs: [stationName, ioTag]
        ComputerOperations.registerCommand(
            id("dispatch_io"),
            List.of(Type.TEXT, Type.TEXT),
            ctx -> {
                String stationName = textAt(ctx, 0);
                String ioTag = textAt(ctx, 1);
                String action = ctx.parameters().getOrDefault("action", "deposit");
                StationTaskOrder.OrderKind kind = "withdraw".equalsIgnoreCase(action)
                    ? StationTaskOrder.OrderKind.WITHDRAW
                    : StationTaskOrder.OrderKind.DEPOSIT;

                if (stationName.isBlank()) return;
                UUID effectiveOp = resolveEffectiveOperator(ctx);
                MaidRestStationBlockEntity station = StationRegistryData.get(ctx.level())
                    .pickBestStationForDispatch(ctx.level(), stationName, effectiveOp, ctx.position());
                if (station == null) return;

                StationTaskOrder order = new StationTaskOrder(
                    kind,
                    action,
                    null,
                    station.getBlockPos(),
                    4,
                    0,
                    ioTag,
                    effectiveOp,
                    ctx.level().getGameTime(),
                    OrderTracker.startBatch(PhoneWishData.computerKey(ctx.level().dimension().location(), ctx.position()), 1),
                    null,
                    null,
                    "",
                    0,
                    false,
                    PhoneWishData.computerKey(ctx.level().dimension().location(), ctx.position()),
                    effectiveOp,
                    null
                );
                if (!station.enqueueOrder(ctx.level(), order)) {
                    OrderTracker.markWorkerDone(order.batchId(), OrderTracker.STATUS_FAILED);
                }
            }
        );

        // 4. 派遣移动到指定坐标并停留 N 秒
        // inputs: [stationName, posText, staySec]
        ComputerOperations.registerCommand(
            id("dispatch_move"),
            List.of(Type.TEXT, Type.TEXT, Type.NUMBER),
            ctx -> {
                String stationName = textAt(ctx, 0);
                BlockPos targetPos = parseCoord(textAt(ctx, 1), ctx.position());
                int staySec = Math.max(1, (int) Math.round(numAt(ctx, 2, 5)));
                if (targetPos == null || stationName.isBlank()) return;

                UUID effectiveOp = resolveEffectiveOperator(ctx);
                MaidRestStationBlockEntity station = StationRegistryData.get(ctx.level())
                    .pickBestStationForDispatch(ctx.level(), stationName, effectiveOp, targetPos);
                if (station == null) return;

                StationTaskOrder order = new StationTaskOrder(
                    StationTaskOrder.OrderKind.MOVE_TO,
                    "move",
                    null,
                    targetPos,
                    2,
                    staySec,
                    "",
                    effectiveOp,
                    ctx.level().getGameTime(),
                    OrderTracker.startBatch(PhoneWishData.computerKey(ctx.level().dimension().location(), ctx.position()), 1),
                    null,
                    null,
                    "",
                    0,
                    false,
                    PhoneWishData.computerKey(ctx.level().dimension().location(), ctx.position()),
                    effectiveOp,
                    null
                );
                if (!station.enqueueOrder(ctx.level(), order)) {
                    OrderTracker.markWorkerDone(order.batchId(), OrderTracker.STATUS_FAILED);
                }
            }
        );

        // 5. 召回同名休息站集群内的全部或指定模式女仆
        // inputs: [stationName, modeFilter]
        ComputerOperations.registerCommand(
            id("recall_station"),
            List.of(Type.TEXT, Type.TEXT),
            ctx -> {
                String stationName = textAt(ctx, 0);
                String modeFilter = textAt(ctx, 1);
                if (stationName.isBlank()) return;
                UUID effectiveOp = resolveEffectiveOperator(ctx);
                List<MaidRestStationBlockEntity> cluster = StationRegistryData.get(ctx.level())
                    .findAccessibleCluster(ctx.level(), stationName, effectiveOp);
                for (MaidRestStationBlockEntity station : cluster) {
                    station.recallMaids(ctx.level(), modeFilter);
                }
            }
        );

        // ==================== 传感积木（Reporters） ====================

        // 6. 区域成熟作物数量（NUMBER，同时支持单点+半径 或 对角线两点矩形区）
        ComputerOperations.registerReporter(
            id("mature_crop_count"),
            List.of(Type.TEXT, Type.NUMBER),
            Type.NUMBER,
            ctx -> {
                int fallbackR = clampRadius((int) Math.round(numAt(ctx, 1, 6)));
                ParsedArea area = parseArea(textAt(ctx, 0), ctx.position(), fallbackR);
                if (area == null) return Value.number(0);
                int[] stats = scanCrops(ctx.level(), area);
                return Value.number(stats[0]);
            }
        );

        // 7. 区域作物是否全部成熟（BOOLEAN，同时支持单点+半径 或 对角线两点矩形区）
        ComputerOperations.registerReporter(
            id("crops_all_mature"),
            List.of(Type.TEXT, Type.NUMBER),
            Type.BOOLEAN,
            ctx -> {
                int fallbackR = clampRadius((int) Math.round(numAt(ctx, 1, 6)));
                ParsedArea area = parseArea(textAt(ctx, 0), ctx.position(), fallbackR);
                if (area == null) return Value.bool(false);
                int[] stats = scanCrops(ctx.level(), area);
                return Value.bool(stats[1] > 0 && stats[0] == stats[1]);
            }
        );

        // 8. 休息站（同名集群汇总）空闲上班女仆数（NUMBER）
        ComputerOperations.registerReporter(
            id("station_idle_count"),
            List.of(Type.TEXT),
            Type.NUMBER,
            ctx -> {
                String stationName = textAt(ctx, 0);
                List<MaidRestStationBlockEntity> cluster = StationRegistryData.get(ctx.level())
                    .findAccessibleCluster(ctx.level(), stationName, resolveEffectiveOperator(ctx));
                int sum = 0;
                for (MaidRestStationBlockEntity s : cluster) {
                    sum += s.getIdleWorkingMaidCount(ctx.level());
                }
                return Value.number(sum);
            }
        );

        // 9. 休息站（同名集群汇总）排队任务数（NUMBER）
        ComputerOperations.registerReporter(
            id("station_queue_size"),
            List.of(Type.TEXT),
            Type.NUMBER,
            ctx -> {
                String stationName = textAt(ctx, 0);
                List<MaidRestStationBlockEntity> cluster = StationRegistryData.get(ctx.level())
                    .findAccessibleCluster(ctx.level(), stationName, resolveEffectiveOperator(ctx));
                int sum = 0;
                for (MaidRestStationBlockEntity s : cluster) {
                    sum += s.getQueueSize();
                }
                return Value.number(sum);
            }
        );

        // 10. 休息站是否处于告警状态（BOOLEAN，mode: any / full / missing_supply / unreachable）
        ComputerOperations.registerReporter(
            id("station_has_alert"),
            List.of(Type.TEXT),
            Type.BOOLEAN,
            ctx -> {
                String stationName = textAt(ctx, 0);
                String mode = ctx.parameters().getOrDefault("alert", "any");
                List<MaidRestStationBlockEntity> cluster = StationRegistryData.get(ctx.level())
                    .findAccessibleCluster(ctx.level(), stationName, resolveEffectiveOperator(ctx));
                for (MaidRestStationBlockEntity s : cluster) {
                    AlertState st = s.getAlertState();
                    if ("full".equalsIgnoreCase(mode) && st == AlertState.FULL) return Value.bool(true);
                    if ("missing_supply".equalsIgnoreCase(mode) && st == AlertState.MISSING_SUPPLY) return Value.bool(true);
                    if ("unreachable".equalsIgnoreCase(mode) && st == AlertState.UNREACHABLE) return Value.bool(true);
                    if ("any".equalsIgnoreCase(mode) && st.isAlerting()) return Value.bool(true);
                }
                return Value.bool(false);
            }
        );

        // 11. 容器内指定物品数量（NUMBER）
        ComputerOperations.registerReporter(
            id("container_item_count"),
            List.of(Type.TEXT, Type.ITEM),
            Type.NUMBER,
            ctx -> {
                BlockPos pos = parseCoord(textAt(ctx, 0), ctx.position());
                String itemIdStr = textAt(ctx, 1);
                if (pos == null || itemIdStr.isBlank() || !ctx.level().isLoaded(pos)) return Value.number(0);
                ResourceLocation itemRl = ResourceLocation.tryParse(itemIdStr);
                if (itemRl == null) return Value.number(0);
                Item targetItem = BuiltInRegistries.ITEM.get(itemRl);
                IItemHandler handler = WirelessIORouter.getBlockItemHandler(ctx.level(), pos);
                if (handler == null) return Value.number(0);

                int total = 0;
                for (int i = 0; i < handler.getSlots(); i++) {
                    ItemStack st = handler.getStackInSlot(i);
                    if (!st.isEmpty() && st.is(targetItem)) {
                        total += st.getCount();
                    }
                }
                return Value.number(total);
            }
        );

        // 12. 容器剩余空槽位数（NUMBER）
        ComputerOperations.registerReporter(
            id("container_free_slots"),
            List.of(Type.TEXT),
            Type.NUMBER,
            ctx -> {
                BlockPos pos = parseCoord(textAt(ctx, 0), ctx.position());
                if (pos == null || !ctx.level().isLoaded(pos)) return Value.number(0);
                IItemHandler handler = WirelessIORouter.getBlockItemHandler(ctx.level(), pos);
                if (handler == null) return Value.number(0);
                int free = 0;
                for (int i = 0; i < handler.getSlots(); i++) {
                    if (handler.getStackInSlot(i).isEmpty()) free++;
                }
                return Value.number(free);
            }
        );

        // 12b. 《女仆餐厅》待处理订单数（NUMBER，软兼容未装时返回 0；kind: all / cooking / serving）
        ComputerOperations.registerReporter(
            id("restaurant_pending_orders"),
            List.of(Type.TEXT),
            Type.NUMBER,
            ctx -> {
                String restaurantName = textAt(ctx, 0);
                String kind = ctx.parameters().getOrDefault("kind", "all");
                int count = MaidRestaurantCompat.countPendingOrders(ctx.level(), resolveEffectiveOperator(ctx), restaurantName, kind);
                return Value.number(count);
            }
        );

        // ==================== Progravity OS 手机愿望积木 ====================

        // 13. 收到手机愿望（BOOLEAN：同时自动把该愿望名注册到手机快捷指令按钮栏）
        ComputerOperations.registerReporter(
            id("wish_received"),
            List.of(Type.TEXT),
            Type.BOOLEAN,
            ctx -> {
                String wishName = textAt(ctx, 0);
                boolean hit = PhoneWishData.get(ctx.level()).pollMatchingWish(ctx.level(), ctx.position(), wishName);
                return Value.bool(hit);
            }
        );

        // 14. 向手机聊天窗口发送回复消息（触发客户端村民“哼~”提示音）
        ComputerOperations.registerCommand(
            id("reply_phone"),
            List.of(Type.TEXT),
            ctx -> {
                String msg = textAt(ctx, 0);
                if (!msg.isBlank()) {
                    PhoneWishData.get(ctx.level()).sendReplyToPhone(
                        ctx.level(), ctx.position(),
                        StationMessages.biocomputerSender(),
                        Component.literal(msg.trim()),
                        PhoneWishData.looksLikeErrorText(msg)
                    );
                }
            }
        );

        // 15. 最新愿望选区（若附带选区返回 "x1,y1,z1~x2,y2,z2"，否则返回 "x,y,z"；跨维愿望返回空串防错维坐标）
        ComputerOperations.registerReporter(
            id("wish_area"),
            List.of(),
            Type.TEXT,
            ctx -> {
                PhoneWishData.WishEnvelope env = PhoneWishData.get(ctx.level())
                    .getActiveWish(ctx.level().dimension().location(), ctx.position());
                if (env != null && env.senderDim() != null && !env.senderDim().equals(ctx.level().dimension().location())) {
                    return Value.text("");
                }
                return Value.text(env != null ? env.areaString() : "~0,~0,~0");
            }
        );

        // 16. 最新愿望中心坐标（"x,y,z"；跨维愿望返回空串防错维坐标）
        ComputerOperations.registerReporter(
            id("wish_pos"),
            List.of(),
            Type.TEXT,
            ctx -> {
                PhoneWishData.WishEnvelope env = PhoneWishData.get(ctx.level())
                    .getActiveWish(ctx.level().dimension().location(), ctx.position());
                if (env != null && env.senderDim() != null && !env.senderDim().equals(ctx.level().dimension().location())) {
                    return Value.text("");
                }
                return Value.text(env != null ? env.posString() : "~0,~0,~0");
            }
        );

        // 17. 最新愿望发起人玩家名
        ComputerOperations.registerReporter(
            id("wish_sender"),
            List.of(),
            Type.TEXT,
            ctx -> {
                PhoneWishData.WishEnvelope env = PhoneWishData.get(ctx.level())
                    .getActiveWish(ctx.level().dimension().location(), ctx.position());
                return Value.text(env != null ? env.senderName() : "");
            }
        );

        // 18. 最新愿望附带蓝图名称
        ComputerOperations.registerReporter(
            id("wish_schematic"),
            List.of(),
            Type.TEXT,
            ctx -> {
                PhoneWishData.WishEnvelope env = PhoneWishData.get(ctx.level())
                    .getActiveWish(ctx.level().dimension().location(), ctx.position());
                return Value.text(env != null ? env.schematicFile() : "");
            }
        );

        // 19. 最新愿望附带物品 ID
        ComputerOperations.registerReporter(
            id("wish_item"),
            List.of(),
            Type.TEXT,
            ctx -> {
                PhoneWishData.WishEnvelope env = PhoneWishData.get(ctx.level())
                    .getActiveWish(ctx.level().dimension().location(), ctx.position());
                return Value.text(env != null ? env.itemId() : "");
            }
        );

        // 20. 最新愿望附带物品数量
        ComputerOperations.registerReporter(
            id("wish_count"),
            List.of(),
            Type.NUMBER,
            ctx -> {
                PhoneWishData.WishEnvelope env = PhoneWishData.get(ctx.level())
                    .getActiveWish(ctx.level().dimension().location(), ctx.position());
                return Value.number(env != null ? env.itemCount() : 0);
            }
        );

        // ==================== M2：派单追踪 & 五大隐藏工程工种积木 ====================

        // 21. 上一次派单是否已完成（BOOLEAN：完美配合「等待直到 <上一次派单已完成> → 向手机回复」）
        ComputerOperations.registerReporter(
            id("last_order_done"),
            List.of(),
            Type.BOOLEAN,
            ctx -> {
                String compKey = PhoneWishData.computerKey(ctx.level().dimension().location(), ctx.position());
                return Value.bool(OrderTracker.isLastOrderDone(compKey));
            }
        );

        // 22. 上一次派单结果（TEXT："空闲" / "进行中" / "完成" / "失败" / "召回"）
        ComputerOperations.registerReporter(
            id("last_order_status"),
            List.of(),
            Type.TEXT,
            ctx -> {
                String compKey = PhoneWishData.computerKey(ctx.level().dimension().location(), ctx.position());
                return Value.text(OrderTracker.getLastOrderStatus(compKey));
            }
        );

        // 23. 设置本机工程派单目标物品与数量（使用 Type.ITEM，支持从能工智人右下角物品栏直接拖拽物品！）
        ComputerOperations.registerCommand(
            id("set_dispatch_item"),
            List.of(Type.ITEM, Type.NUMBER),
            ctx -> {
                DispatchOptions opts = optionsOf(ctx);
                opts.itemId = textAt(ctx, 0);
                opts.itemCount = Math.max(0, (int) Math.round(numAt(ctx, 1, 0)));
            }
        );

        // 24. 派遣女仆按手机愿望附带的机械动力蓝图协作建造（征召半数空闲女仆，最低 1 名）
        // inputs: [stationName, ioTag]
        // 注意：此处仅做轻量参数校验并入延迟队列，真正的 .nbt 读取与 SchematicPrinter 扫描放到 ServerTickEvent.Post，
        // 避免在 Create: Biotech 严苛的单刻执行时间预算内超限停机！
        ComputerOperations.registerCommand(
            id("dispatch_build_schematic"),
            List.of(Type.TEXT, Type.TEXT),
            ctx -> {
                String stationName = textAt(ctx, 0);
                String ioTag = textAt(ctx, 1);
                if (stationName.isBlank()) return;

                PhoneWishData wishData = PhoneWishData.get(ctx.level());
                PhoneWishData.WishEnvelope env = wishData.getActiveWish(ctx.level().dimension().location(), ctx.position());
                if (env == null || env.schematicStackTag() == null || env.schematicStackTag().isEmpty()) {
                    wishData.sendReplyToPhone(
                        ctx.level(), ctx.position(), StationMessages.biocomputerSender(),
                        Component.translatable("message.biocomputer_maid_bridge.biocomputer.schematic_missing"), true
                    );
                    return;
                }

                String effectiveTag = !ioTag.isBlank() ? ioTag : optionsOf(ctx).ioTag;
                BlockPos compPos = ctx.position().immutable();
                for (PendingSchematicBuild existing : PENDING_SCHEMATIC_BUILDS) {
                    if (existing.dimension().equals(ctx.level().dimension()) && existing.computerPos().equals(compPos)) {
                        return;
                    }
                }
                if (PENDING_SCHEMATIC_BUILDS.size() >= MAX_PENDING_SCHEMATIC_BUILDS) {
                    wishData.sendReplyToPhone(
                        ctx.level(), ctx.position(), StationMessages.biocomputerSender(),
                        Component.translatable("message.biocomputer_maid_bridge.biocomputer.schematic_queue_full"), true
                    );
                    return;
                }
                PENDING_SCHEMATIC_BUILDS.offer(new PendingSchematicBuild(
                    ctx.level().dimension(),
                    compPos,
                    stationName,
                    effectiveTag,
                    resolveEffectiveOperator(ctx),
                    env
                ));
            }
        );

        // 25. 派遣执行内置隐藏工程工种（伐木造林 / 整地推平 / 平铺填坑 / 方块右键 / 潜行右键 / 配货分拣）
        // inputs: [stationName, posOrBoxText]
        ComputerOperations.registerCommand(
            id("dispatch_hidden_job"),
            List.of(Type.TEXT, Type.TEXT),
            ctx -> {
                String stationName = textAt(ctx, 0);
                DispatchOptions opts = optionsOf(ctx);
                ParsedArea area = parseArea(textAt(ctx, 1), ctx.position(), opts.radius);
                String mode = ctx.parameters().getOrDefault("mode", "lumberjack");
                if (area == null || stationName.isBlank()) return;

                UUID effectiveOp = resolveEffectiveOperator(ctx);
                MaidRestStationBlockEntity station = StationRegistryData.get(ctx.level())
                    .pickBestStationForDispatch(ctx.level(), stationName, effectiveOp, area.center());
                if (station == null) return;

                String compKey = PhoneWishData.computerKey(ctx.level().dimension().location(), ctx.position());
                PhoneWishData.WishEnvelope env = PhoneWishData.get(ctx.level())
                    .getActiveWish(ctx.level().dimension().location(), ctx.position());

                // 跨维愿望核对：关联愿望若来自其他维度，拒绝在当前维度按原坐标错维执行
                if (env != null && env.senderDim() != null && !env.senderDim().equals(ctx.level().dimension().location())) {
                    if (env.senderUuid() != null) {
                        PhoneWishData.get(ctx.level()).pushDirectNotification(
                            ctx.level(), env.senderUuid(), compKey, StationMessages.stationSender(station.getStationName()),
                            Component.translatable("message.biocomputer_maid_bridge.biocomputer.job_dim_mismatch"), true
                        );
                    }
                    return;
                }

                String itemArg = !opts.itemId.isBlank() ? opts.itemId : (env != null ? env.itemId() : "");
                int countArg = opts.itemCount > 0 ? opts.itemCount : (env != null ? env.itemCount() : 0);
                net.minecraft.nbt.CompoundTag stackTagArg = (opts.itemId.isBlank() && env != null && env.itemStackTag() != null && !env.itemStackTag().isEmpty())
                    ? env.itemStackTag().copy()
                    : null;
                net.minecraft.nbt.CompoundTag itemListArg = (opts.itemId.isBlank() && env != null && env.extraItemListTag() != null && !env.extraItemListTag().isEmpty())
                    ? env.extraItemListTag().copy()
                    : null;
                boolean forcePrecious = env != null && env.forcePreciousOverride();
                java.util.UUID notifyPlayer = env != null ? env.senderUuid() : effectiveOp;

                StationTaskOrder.OrderKind kind = switch (mode) {
                    case "lumberjack" -> StationTaskOrder.OrderKind.LUMBERJACK;
                    case "terraform_clear" -> StationTaskOrder.OrderKind.TERRAFORM_CLEAR;
                    case "terraform_fill" -> StationTaskOrder.OrderKind.TERRAFORM_FILL;
                    case "block_interact", "block_sneak_interact" -> StationTaskOrder.OrderKind.BLOCK_INTERACT;
                    case "courier_sort" -> StationTaskOrder.OrderKind.COURIER_SORT;
                    case "chunk_mining" -> StationTaskOrder.OrderKind.CHUNK_MINING;
                    default -> StationTaskOrder.OrderKind.LUMBERJACK;
                };

                BlockPos boxMin = area.explicitBox() ? area.minPos() : null;
                BlockPos boxMax = area.explicitBox() ? area.maxPos() : null;
                int effectiveRadius = area.radius();
                if (kind != StationTaskOrder.OrderKind.COURIER_SORT) {
                    net.minecraft.server.level.ServerPlayer opSp = resolveOnlineOperator(ctx.level(), effectiveOp, notifyPlayer);
                    if (opSp == null || !canPlayerModifyArea(ctx.level(), opSp, area.center(), area.minPos(), area.maxPos())) {
                        if (notifyPlayer != null) {
                            PhoneWishData.get(ctx.level()).pushDirectNotification(
                                ctx.level(), notifyPlayer, compKey, StationMessages.stationSender(station.getStationName()),
                                Component.translatable("message.biocomputer_maid_bridge.biocomputer.job_no_permission"), true
                            );
                        }
                        return;
                    }
                }
                if (kind == StationTaskOrder.OrderKind.CHUNK_MINING) {
                    ChunkMiningJob.ChunkRange range = ChunkMiningJob.computeRange(boxMin, boxMax, area.center());
                    if (!range.withinLimit()) {
                        if (notifyPlayer != null) {
                            PhoneWishData.get(ctx.level()).pushDirectNotification(
                                ctx.level(), notifyPlayer, compKey, StationMessages.stationSender(station.getStationName()),
                                Component.translatable(
                                    "message.biocomputer_maid_bridge.biocomputer.mining_chunk_limit",
                                    range.spanX(), range.spanZ()
                                ),
                                true
                            );
                        }
                        return;
                    }
                    net.minecraft.server.level.ServerPlayer opSp = resolveOnlineOperator(ctx.level(), effectiveOp, notifyPlayer);
                    if (opSp == null || !canPlayerModifyChunks(ctx.level(), opSp, range, area.center().getY())) {
                        if (notifyPlayer != null) {
                            PhoneWishData.get(ctx.level()).pushDirectNotification(
                                ctx.level(), notifyPlayer, compKey, StationMessages.stationSender(station.getStationName()),
                                Component.translatable("message.biocomputer_maid_bridge.biocomputer.mining_no_permission"), true
                            );
                        }
                        return;
                    }
                    itemArg = range.encode();
                }
                // 若未框选对角线盒（仅单点），平铺填坑默认收缩至小范围半径 3，防止意外铺满 17x7x17 巨坑
                if (boxMin == null && kind == StationTaskOrder.OrderKind.TERRAFORM_FILL) {
                    effectiveRadius = Math.min(effectiveRadius, 3);
                }

                StationTaskOrder order = new StationTaskOrder(
                    kind,
                    mode,
                    null,
                    area.center(),
                    effectiveRadius,
                    opts.durationSeconds,
                    opts.ioTag,
                    effectiveOp,
                    ctx.level().getGameTime(),
                    OrderTracker.startBatch(compKey, 1),
                    boxMin,
                    boxMax,
                    itemArg,
                    countArg,
                    forcePrecious,
                    compKey,
                    notifyPlayer,
                    null,
                    stackTagArg,
                    itemListArg
                );
                if (!station.enqueueOrder(ctx.level(), order)) {
                    OrderTracker.markWorkerDone(order.batchId(), OrderTracker.STATUS_FAILED);
                }
            }
        );

        // 26. 传感：休息站是否正在缺料（BOOLEAN）
        ComputerOperations.registerReporter(
            id("station_missing_materials"),
            List.of(Type.TEXT),
            Type.BOOLEAN,
            ctx -> {
                String stationName = textAt(ctx, 0);
                if (stationName.isBlank()) return Value.bool(false);
                long now = ctx.level().getGameTime();
                for (MaidRestStationBlockEntity st : StationRegistryData.get(ctx.level()).findAccessibleCluster(ctx.level(), stationName, resolveEffectiveOperator(ctx))) {
                    if (st.isRecentlyMissingMaterials(now)) return Value.bool(true);
                }
                return Value.bool(false);
            }
        );

        // 27. 传感：休息站最近缺料物品 ID（TEXT）
        ComputerOperations.registerReporter(
            id("station_last_missing_item"),
            List.of(Type.TEXT),
            Type.TEXT,
            ctx -> {
                String stationName = textAt(ctx, 0);
                if (stationName.isBlank()) return Value.text("");
                for (MaidRestStationBlockEntity st : StationRegistryData.get(ctx.level()).findAccessibleCluster(ctx.level(), stationName, resolveEffectiveOperator(ctx))) {
                    if (!st.getLastMissingItemId().isBlank()) return Value.text(st.getLastMissingItemId());
                }
                return Value.text("");
            }
        );

        // 28. 传感：休息站最近缺料数量（NUMBER）
        ComputerOperations.registerReporter(
            id("station_last_missing_count"),
            List.of(Type.TEXT),
            Type.NUMBER,
            ctx -> {
                String stationName = textAt(ctx, 0);
                if (stationName.isBlank()) return Value.number(0);
                for (MaidRestStationBlockEntity st : StationRegistryData.get(ctx.level()).findAccessibleCluster(ctx.level(), stationName, resolveEffectiveOperator(ctx))) {
                    if (st.getLastMissingCount() > 0) return Value.number(st.getLastMissingCount());
                }
                return Value.number(0);
            }
        );

        // 29. 指令：向休息站请求按双轨策略（Create 6.0 库存网/工厂标记卡/工作台手搓）自动合成指定物品
        // inputs: [stationName, itemId, count]
        ComputerOperations.registerCommand(
            id("request_factory_craft"),
            List.of(Type.TEXT, Type.TEXT, Type.NUMBER),
            ctx -> {
                String stationName = textAt(ctx, 0);
                String rawItem = textAt(ctx, 1);
                int count = Math.max(1, Math.min(256, (int) Math.round(numAt(ctx, 2, 1))));
                if (stationName.isBlank() || rawItem.isBlank()) return;
                ResourceLocation itemRl = ResourceLocation.tryParse(rawItem);
                if (itemRl == null || !BuiltInRegistries.ITEM.containsKey(itemRl)) return;

                MaidRestStationBlockEntity station = StationRegistryData.get(ctx.level())
                    .pickBestStationForDispatch(ctx.level(), stationName, resolveEffectiveOperator(ctx), ctx.position());
                if (station == null) return;

                ItemStack wanted = new ItemStack(BuiltInRegistries.ITEM.get(itemRl), 1);
                DispatchOptions opts = optionsOf(ctx);
                CraftingBridgeService.CraftResult res = CraftingBridgeService.tryAutoSupplyMissing(
                    ctx.level(), station, null, wanted, count, opts.ioTag
                );
                if (res.outcome() == CraftingBridgeService.CraftOutcome.POLICY_OFF) {
                    // 能工智人显式调用合成积木时，即便站内策略为 OFF 也允许直接执行工厂轨道
                    CraftingBridgeService.tryFactoryTracks(ctx.level(), station, null, wanted, count, opts.ioTag);
                }
            }
        );
    }

    // ==================== 辅助工具方法 ====================

    private static ResourceLocation id(String path) {
        return ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, path);
    }

    private static String textAt(Context ctx, int idx) {
        if (idx < 0 || idx >= ctx.inputs().size()) return "";
        String t = ctx.inputs().get(idx).text();
        return t == null ? "" : t.trim();
    }

    private static double numAt(Context ctx, int idx, double fallback) {
        if (idx < 0 || idx >= ctx.inputs().size()) return fallback;
        try {
            return ctx.inputs().get(idx).asNumber();
        } catch (Exception e) {
            return fallback;
        }
    }

    private static int clampRadius(int r) {
        return Math.max(1, Math.min(24, r));
    }

    /**
     * 解析坐标文本：支持 "100,64,-20"、"100 64 -20" 以及相对能工智人的 "~5 ~0 ~-3"。
     */
    @Nullable
    public static BlockPos parseCoord(String raw, BlockPos origin) {
        if (raw == null || raw.isBlank()) return null;
        String[] parts = raw.trim().replace('，', ',').split("[,\\s]+");
        if (parts.length < 3) return null;
        try {
            int x = parseAxis(parts[0], origin.getX());
            int y = parseAxis(parts[1], origin.getY());
            int z = parseAxis(parts[2], origin.getZ());
            return new BlockPos(x, y, z);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static int parseAxis(String token, int base) {
        String t = token.trim();
        if (t.startsWith("~")) {
            String rest = t.substring(1).trim();
            return rest.isEmpty() ? base : base + (int) Math.round(Double.parseDouble(rest));
        }
        return (int) Math.round(Double.parseDouble(t));
    }

    @Nullable
    private static net.minecraft.server.level.ServerPlayer resolveOnlineOperator(
        ServerLevel level,
        @Nullable UUID operatorId,
        @Nullable UUID fallbackPlayerId
    ) {
        if (level.getServer() == null) return null;
        if (operatorId != null) {
            net.minecraft.server.level.ServerPlayer sp = level.getServer().getPlayerList().getPlayer(operatorId);
            if (sp != null) return sp;
        }
        if (fallbackPlayerId != null) {
            return level.getServer().getPlayerList().getPlayer(fallbackPlayerId);
        }
        return null;
    }

    private static boolean canPlayerModifyArea(
        ServerLevel level,
        net.minecraft.server.level.ServerPlayer sp,
        BlockPos center,
        @Nullable BlockPos boxMin,
        @Nullable BlockPos boxMax
    ) {
        if (!level.mayInteract(sp, center)) return false;
        if (boxMin != null && boxMax != null) {
            int minX = Math.min(boxMin.getX(), boxMax.getX());
            int minY = Math.min(boxMin.getY(), boxMax.getY());
            int minZ = Math.min(boxMin.getZ(), boxMax.getZ());
            int maxX = Math.max(boxMin.getX(), boxMax.getX());
            int maxY = Math.max(boxMin.getY(), boxMax.getY());
            int maxZ = Math.max(boxMin.getZ(), boxMax.getZ());
            BlockPos[] pts = {
                new BlockPos(minX, minY, minZ),
                new BlockPos(maxX, minY, minZ),
                new BlockPos(minX, minY, maxZ),
                new BlockPos(maxX, minY, maxZ),
                new BlockPos(minX, maxY, minZ),
                new BlockPos(maxX, maxY, minZ),
                new BlockPos(minX, maxY, maxZ),
                new BlockPos(maxX, maxY, maxZ)
            };
            for (BlockPos p : pts) {
                if (!level.mayInteract(sp, p)) return false;
            }
        }
        return true;
    }

    private static boolean canPlayerModifyChunks(
        ServerLevel level,
        net.minecraft.server.level.ServerPlayer sp,
        ChunkMiningJob.ChunkRange range,
        int refY
    ) {
        int y = Math.max(level.getMinBuildHeight() + 6, Math.min(level.getMaxBuildHeight() - 2, refY));
        for (int cx = range.minCx(); cx <= range.maxCx(); cx++) {
            for (int cz = range.minCz(); cz <= range.maxCz(); cz++) {
                int bx = cx << 4;
                int bz = cz << 4;
                if (!level.mayInteract(sp, new BlockPos(bx + 8, y, bz + 8))) return false;
                if (!level.mayInteract(sp, new BlockPos(bx + 1, y, bz + 1))) return false;
                if (!level.mayInteract(sp, new BlockPos(bx + 14, y, bz + 14))) return false;
            }
        }
        return true;
    }

    public static final int MAX_EXPLICIT_BOX_SPAN_XZ = 48;
    public static final int MAX_EXPLICIT_BOX_SPAN_Y = 64;
    public static final long MAX_EXPLICIT_BOX_VOLUME = 32768L;

    public record ParsedArea(BlockPos center, int radius, BlockPos minPos, BlockPos maxPos, boolean explicitBox) {}

    /**
     * 解析工作区：
     * - 对角线两点矩形：支持 "x1,y1,z1;x2,y2,z2"、"x1,y1,z1 -> x2,y2,z2"、"x1,y1,z1 to x2,y2,z2"（含相对坐标 ~）
     *   严格限制跨度（X/Z ≤ 48、Y ≤ 64）与总体积（≤ 32768 格），超限时拒绝返回 null 防止超大选区冻结主线程；
     * - 单点中心：支持 "x,y,z" / "x y z" / "~x,~y,~z"，半径沿用 fallbackRadius。
     */
    @Nullable
    public static ParsedArea parseArea(String raw, BlockPos origin, int fallbackRadius) {
        if (raw == null || raw.isBlank()) return null;
        String normalized = raw.trim().replace('；', ';').replace('，', ',');
        String[] pair = normalized.split("\\s*(?:;|->|\\bto\\b)\\s*");
        if (pair.length == 2) {
            BlockPos p1 = parseCoord(pair[0], origin);
            BlockPos p2 = parseCoord(pair[1], origin);
            if (p1 == null || p2 == null) return null;
            int minX = Math.min(p1.getX(), p2.getX());
            int minY = Math.min(p1.getY(), p2.getY());
            int minZ = Math.min(p1.getZ(), p2.getZ());
            int maxX = Math.max(p1.getX(), p2.getX());
            int maxY = Math.max(p1.getY(), p2.getY());
            int maxZ = Math.max(p1.getZ(), p2.getZ());
            long sx = (long) maxX - minX + 1L;
            long sy = (long) maxY - minY + 1L;
            long sz = (long) maxZ - minZ + 1L;
            if (sx <= 0 || sy <= 0 || sz <= 0
                || sx > MAX_EXPLICIT_BOX_SPAN_XZ || sz > MAX_EXPLICIT_BOX_SPAN_XZ || sy > MAX_EXPLICIT_BOX_SPAN_Y
                || (sx * sy * sz) > MAX_EXPLICIT_BOX_VOLUME) {
                return null;
            }
            BlockPos center = new BlockPos((minX + maxX) / 2, (minY + maxY) / 2, (minZ + maxZ) / 2);
            int halfSpan = Math.max((int) (sx / 2), (int) (sz / 2)) + 1;
            int radius = clampRadius(Math.max(2, halfSpan));
            return new ParsedArea(center, radius, new BlockPos(minX, minY, minZ), new BlockPos(maxX, maxY, maxZ), true);
        }
        BlockPos single = parseCoord(normalized, origin);
        if (single == null) return null;
        int r = clampRadius(fallbackRadius);
        return new ParsedArea(
            single,
            r,
            single.offset(-r, -2, -r),
            single.offset(r, 2, r),
            false
        );
    }

    /**
     * 扫描指定矩形或中心半径范围内的农作物，返回 [已成熟作物数, 总作物数]（带 10 tick 区域缓存，避免挤爆能工智人单刻预算）。
     */
    private static int[] scanCrops(ServerLevel level, ParsedArea area) {
        long now = level.getGameTime();
        String cacheKey = level.dimension().location() + "@" + area.minPos().asLong() + ":" + area.maxPos().asLong();
        CropScanCacheEntry cached = CROP_SCAN_CACHE.get(cacheKey);
        if (cached != null && (now - cached.tick()) <= 10L) {
            return new int[]{cached.mature(), cached.total()};
        }
        if (CROP_SCAN_CACHE.size() > 256) {
            CROP_SCAN_CACHE.clear();
        }

        int mature = 0;
        int total = 0;
        int minX = area.minPos().getX();
        int maxX = Math.min(minX + 48, area.maxPos().getX());
        int minY = area.minPos().getY();
        int maxY = Math.min(minY + 12, area.maxPos().getY());
        int minZ = area.minPos().getZ();
        int maxZ = Math.min(minZ + 48, area.maxPos().getZ());

        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int y = minY; y <= maxY; y++) {
                    cursor.set(x, y, z);
                    if (!level.isLoaded(cursor)) continue;
                    BlockState st = level.getBlockState(cursor);
                    Block block = st.getBlock();
                    if (block instanceof CropBlock crop) {
                        total++;
                        if (crop.isMaxAge(st)) mature++;
                    } else if (block instanceof NetherWartBlock) {
                        total++;
                        if (st.getValue(NetherWartBlock.AGE) >= 3) mature++;
                    } else if (block instanceof SweetBerryBushBlock) {
                        total++;
                        if (st.getValue(SweetBerryBushBlock.AGE) >= 3) mature++;
                    }
                }
            }
        }
        CROP_SCAN_CACHE.put(cacheKey, new CropScanCacheEntry(now, mature, total));
        return new int[]{mature, total};
    }
}
