package com.lingsan1225.maiddispatch.compat.create;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.block.StationDisplaySource;
import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.maid.jobs.CreateFactoryBridge;
import com.lingsan1225.maiddispatch.maid.jobs.LumberjackJob;
import com.lingsan1225.maiddispatch.maid.jobs.SchematicBuildManager;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.simibubi.create.api.behaviour.display.DisplaySource;
import com.simibubi.create.content.logistics.filter.FilterItemStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * 机械动力（Create）全功能懒加载桥接入口。
 * 核心类禁止直接 import 任何 {@code com.simibubi.create.*} 类型，统一通过本类（先检查 {@link ModCompat#isCreateLoaded()}）路由。
 */
public final class CreateCompat {
    private CreateCompat() {}

    public static void registerDisplaySource(Block stationBlock) {
        if (!ModCompat.isCreateLoaded()) return;
        DisplaySourceHolder.register(stationBlock);
    }

    public static boolean testFilterItem(ServerLevel level, ItemStack filterStack, ItemStack candidate) {
        if (!ModCompat.isCreateLoaded()) {
            return ItemStack.isSameItem(filterStack, candidate);
        }
        return FilterHolder.test(level, filterStack, candidate);
    }

    // ==================== 蓝图建造软隔离入口 ====================

    public static void ensureBuiltinSchematicsExtracted() {
        if (!ModCompat.isCreateLoaded()) return;
        SchematicHolder.ensureBuiltinSchematicsExtracted();
    }

    public static void clearAllSchematics() {
        if (!ModCompat.isCreateLoaded()) return;
        SchematicHolder.clearAll();
    }

    public static void cleanupSchematicSession(ServerLevel level, UUID jobId) {
        if (!ModCompat.isCreateLoaded() || jobId == null) return;
        SchematicHolder.cleanupSession(level, jobId);
    }

    public static void cleanupSchematicsForLevel(ServerLevel level) {
        if (!ModCompat.isCreateLoaded() || level == null) return;
        SchematicHolder.cleanupForLevel(level);
    }

    public static void releaseSchematicClaims(UUID jobId, UUID maidUuid) {
        if (!ModCompat.isCreateLoaded() || jobId == null || maidUuid == null) return;
        SchematicHolder.releaseMaidClaims(jobId, maidUuid);
    }

    public static int tickMaidSchematicBuilder(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        if (!ModCompat.isCreateLoaded()) {
            return 2; // FAILED
        }
        return SchematicHolder.tick(level, maid, station, order, nav);
    }

    @Nullable
    public static SchematicSessionInfo createSchematicSession(
        ServerLevel level,
        ItemStack schematicStack,
        BlockPos anchorPos,
        String schematicFile
    ) {
        if (!ModCompat.isCreateLoaded()) return null;
        return SchematicHolder.createSession(level, schematicStack, anchorPos, schematicFile);
    }

    public record SchematicSessionInfo(UUID jobId, String schematicName, int clearCount, int buildCount, BlockPos minPos, BlockPos maxPos) {}

    // ==================== Create 6.0 工厂仪表 & 库存网软隔离入口 ====================

    @Nullable
    public static UUID extractNetworkUuidAt(ServerLevel level, BlockPos pos) {
        if (!ModCompat.isCreateLoaded()) return null;
        return FactoryHolder.extractNetworkUuidAt(level, pos);
    }

    public static String extractFrogAddressAt(ServerLevel level, BlockPos pos) {
        if (!ModCompat.isCreateLoaded()) return "";
        return FactoryHolder.extractFrogAddressAt(level, pos);
    }

    public static ItemStack extractPanelFilterAt(ServerLevel level, BlockPos pos) {
        if (!ModCompat.isCreateLoaded()) return ItemStack.EMPTY;
        return FactoryHolder.extractPanelFilterAt(level, pos);
    }

    public static int extractPanelRecipeOutputAt(ServerLevel level, BlockPos pos) {
        if (!ModCompat.isCreateLoaded()) return 1;
        return FactoryHolder.extractPanelRecipeOutputAt(level, pos);
    }

    public record FactoryOrderOutcome(boolean ordered, Component detail) {}

    public static FactoryOrderOutcome tryOrderFromCreateNetwork(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        ItemStack wanted,
        int neededCount
    ) {
        if (!ModCompat.isCreateLoaded()) {
            return new FactoryOrderOutcome(false, Component.translatable("message.biocomputer_maid_bridge.job.craft.create_not_loaded"));
        }
        return FactoryHolder.tryOrder(stationLevel, station, wanted, neededCount);
    }

    // ==================== 延迟加载内部类（确保外层类加载时不触碰 Create 符号） ====================

    private static final class DisplaySourceHolder {
        private static final StationDisplaySource SOURCE = new StationDisplaySource();

        static void register(Block stationBlock) {
            DisplaySource.BY_BLOCK.add(stationBlock, SOURCE);
            BiocomputerMaidBridge.LOGGER.info("Registered Create DisplaySource for Maid Rest Station.");
        }
    }

    private static final class FilterHolder {
        static boolean test(ServerLevel level, ItemStack filterStack, ItemStack candidate) {
            FilterItemStack createFilter = FilterItemStack.of(filterStack);
            return createFilter.test(level, candidate);
        }
    }

    private static final class SchematicHolder {
        static void ensureBuiltinSchematicsExtracted() {
            SchematicBuildManager.ensureBuiltinSchematicsExtracted();
        }

        static void clearAll() {
            SchematicBuildManager.clearAll();
        }

        static void cleanupSession(ServerLevel level, UUID jobId) {
            SchematicBuildManager.cleanupSession(level, jobId);
        }

        static void cleanupForLevel(ServerLevel level) {
            SchematicBuildManager.cleanupSessionsForLevel(level);
        }

        static void releaseMaidClaims(UUID jobId, UUID maidUuid) {
            SchematicBuildManager.releaseMaidClaims(jobId, maidUuid);
        }

        static int tick(
            ServerLevel level,
            EntityMaid maid,
            MaidRestStationBlockEntity station,
            StationTaskOrder order,
            LumberjackJob.Navigator nav
        ) {
            SchematicBuildManager.StepResult r = SchematicBuildManager.tickMaidBuilder(level, maid, station, order, nav);
            return switch (r) {
                case CONTINUE -> 0;
                case NEED_TEMP_DEPOSIT -> 1;
                case DONE -> 3;
                case FAILED -> 2;
            };
        }

        @Nullable
        static SchematicSessionInfo createSession(
            ServerLevel level,
            ItemStack schematicStack,
            BlockPos anchorPos,
            String schematicFile
        ) {
            SchematicBuildManager.BuildSession session = SchematicBuildManager.createSession(
                level, schematicStack, anchorPos, schematicFile
            );
            if (session == null) return null;
            BlockPos minP = session.minX <= session.maxX
                ? new BlockPos(session.minX, session.minY, session.minZ)
                : anchorPos;
            BlockPos maxP = session.minX <= session.maxX
                ? new BlockPos(session.maxX, session.maxY, session.maxZ)
                : anchorPos;
            return new SchematicSessionInfo(session.jobId, session.schematicName, session.clearTargets.size(), session.buildEntries.size(), minP, maxP);
        }
    }

    private static final class FactoryHolder {
        @Nullable
        static UUID extractNetworkUuidAt(ServerLevel level, BlockPos pos) {
            return CreateFactoryBridge.extractNetworkUuidAt(level, pos);
        }

        static String extractFrogAddressAt(ServerLevel level, BlockPos pos) {
            return CreateFactoryBridge.extractFrogAddressAt(level, pos);
        }

        static ItemStack extractPanelFilterAt(ServerLevel level, BlockPos pos) {
            return CreateFactoryBridge.extractPanelFilterAt(level, pos);
        }

        static int extractPanelRecipeOutputAt(ServerLevel level, BlockPos pos) {
            return CreateFactoryBridge.extractPanelRecipeOutputAt(level, pos);
        }

        static FactoryOrderOutcome tryOrder(
            ServerLevel stationLevel,
            MaidRestStationBlockEntity station,
            ItemStack wanted,
            int neededCount
        ) {
            CreateFactoryBridge.OrderResult res = CreateFactoryBridge.tryOrderFromCreateNetwork(
                stationLevel, station, wanted, neededCount
            );
            return new FactoryOrderOutcome(res.ordered(), res.detail());
        }
    }
}
