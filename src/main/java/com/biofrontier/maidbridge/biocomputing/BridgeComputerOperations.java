package com.biofrontier.maidbridge.biocomputing;

import com.biofrontier.maidbridge.BiocomputerMaidBridge;
import com.biofrontier.maidbridge.block.AlertState;
import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import com.biofrontier.maidbridge.data.StationRegistryData;
import com.biofrontier.maidbridge.data.StationTaskOrder;
import com.nobodiiiii.createbiotech.api.biocomputing.ComputerOperations;
import com.nobodiiiii.createbiotech.api.biocomputing.ComputerOperations.Context;
import com.nobodiiiii.createbiotech.api.biocomputing.ComputerOperations.Type;
import com.nobodiiiii.createbiotech.api.biocomputing.ComputerOperations.Value;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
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
import java.util.concurrent.ConcurrentHashMap;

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
    }

    private static final Map<String, DispatchOptions> COMPUTER_OPTIONS = new ConcurrentHashMap<>();

    private BridgeComputerOperations() {}

    private static DispatchOptions optionsOf(Context ctx) {
        String key = ctx.level().dimension().location() + "@" + ctx.position().asLong();
        return COMPUTER_OPTIONS.computeIfAbsent(key, k -> new DispatchOptions());
    }

    public static void clearOptionsForLevel(ResourceLocation dimensionId) {
        String prefix = dimensionId.toString() + "@";
        COMPUTER_OPTIONS.keySet().removeIf(k -> k.startsWith(prefix));
    }

    public static void clearAllOptions() {
        COMPUTER_OPTIONS.clear();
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
                MaidRestStationBlockEntity station = StationRegistryData.get(ctx.level())
                    .pickBestStationForDispatch(ctx.level(), stationName, ctx.operator(), area.center());
                if (station == null) return;

                StationTaskOrder order = new StationTaskOrder(
                    StationTaskOrder.OrderKind.MAID_TASK,
                    mode,
                    null,
                    area.center(),
                    area.radius(),
                    opts.durationSeconds,
                    opts.ioTag,
                    ctx.operator(),
                    ctx.level().getGameTime()
                );
                station.enqueueOrder(ctx.level(), order);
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
                MaidRestStationBlockEntity station = StationRegistryData.get(ctx.level())
                    .pickBestStationForDispatch(ctx.level(), stationName, ctx.operator(), area.center());
                if (station == null) return;

                StationTaskOrder order = new StationTaskOrder(
                    StationTaskOrder.OrderKind.MAID_TASK,
                    rawTaskId,
                    extUid,
                    area.center(),
                    area.radius(),
                    opts.durationSeconds,
                    opts.ioTag,
                    ctx.operator(),
                    ctx.level().getGameTime()
                );
                station.enqueueOrder(ctx.level(), order);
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
                MaidRestStationBlockEntity station = StationRegistryData.get(ctx.level())
                    .pickBestStationForDispatch(ctx.level(), stationName, ctx.operator(), ctx.position());
                if (station == null) return;

                StationTaskOrder order = new StationTaskOrder(
                    kind,
                    action,
                    null,
                    station.getBlockPos(),
                    4,
                    0,
                    ioTag,
                    ctx.operator(),
                    ctx.level().getGameTime()
                );
                station.enqueueOrder(ctx.level(), order);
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

                MaidRestStationBlockEntity station = StationRegistryData.get(ctx.level())
                    .pickBestStationForDispatch(ctx.level(), stationName, ctx.operator(), targetPos);
                if (station == null) return;

                StationTaskOrder order = new StationTaskOrder(
                    StationTaskOrder.OrderKind.MOVE_TO,
                    "move",
                    null,
                    targetPos,
                    2,
                    staySec,
                    "",
                    ctx.operator(),
                    ctx.level().getGameTime()
                );
                station.enqueueOrder(ctx.level(), order);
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
                List<MaidRestStationBlockEntity> cluster = StationRegistryData.get(ctx.level())
                    .findAccessibleCluster(ctx.level(), stationName, ctx.operator());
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
                    .findAccessibleCluster(ctx.level(), stationName, ctx.operator());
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
                    .findAccessibleCluster(ctx.level(), stationName, ctx.operator());
                int sum = 0;
                for (MaidRestStationBlockEntity s : cluster) {
                    sum += s.getQueueSize();
                }
                return Value.number(sum);
            }
        );

        // 10. 休息站是否处于告警状态（BOOLEAN，mode: any / full / unreachable）
        ComputerOperations.registerReporter(
            id("station_has_alert"),
            List.of(Type.TEXT),
            Type.BOOLEAN,
            ctx -> {
                String stationName = textAt(ctx, 0);
                String mode = ctx.parameters().getOrDefault("alert", "any");
                List<MaidRestStationBlockEntity> cluster = StationRegistryData.get(ctx.level())
                    .findAccessibleCluster(ctx.level(), stationName, ctx.operator());
                for (MaidRestStationBlockEntity s : cluster) {
                    AlertState st = s.getAlertState();
                    if ("full".equalsIgnoreCase(mode) && st == AlertState.FULL) return Value.bool(true);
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
                IItemHandler handler = ctx.level().getCapability(Capabilities.ItemHandler.BLOCK, pos, null);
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
                IItemHandler handler = ctx.level().getCapability(Capabilities.ItemHandler.BLOCK, pos, null);
                if (handler == null) return Value.number(0);
                int free = 0;
                for (int i = 0; i < handler.getSlots(); i++) {
                    if (handler.getStackInSlot(i).isEmpty()) free++;
                }
                return Value.number(free);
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

    public record ParsedArea(BlockPos center, int radius, BlockPos minPos, BlockPos maxPos, boolean explicitBox) {}

    /**
     * 解析工作区：
     * - 对角线两点矩形：支持 "x1,y1,z1;x2,y2,z2"、"x1,y1,z1 -> x2,y2,z2"、"x1,y1,z1 to x2,y2,z2"（含相对坐标 ~）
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
            BlockPos center = new BlockPos((minX + maxX) / 2, (minY + maxY) / 2, (minZ + maxZ) / 2);
            int halfSpan = Math.max((maxX - minX + 1) / 2, (maxZ - minZ + 1) / 2) + 1;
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
     * 扫描指定矩形或中心半径范围内的农作物，返回 [已成熟作物数, 总作物数]。
     */
    private static int[] scanCrops(ServerLevel level, ParsedArea area) {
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
        return new int[]{mature, total};
    }
}
