package com.lingsan1225.maiddispatch.compat.sophisticated;

import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.maid.BackpackCourierBinding;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.ItemStack;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLEnvironment;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * 精妙背包（Sophisticated Backpacks）软联动门面。
 * 本类不直接 import 任何 net.p3pp3rf1y.* 类，未安装精妙背包时完全安全跳过。
 */
public final class SophisticatedCompat {
    public static final String MOD_ID = "sophisticatedbackpacks";

    private SophisticatedCompat() {}

    public static boolean isLoaded() {
        return ModList.get().isLoaded(MOD_ID);
    }

    public static void registerModItems(IEventBus modEventBus) {
        if (!isLoaded()) return;
        SophisticatedCompatImpl.register(modEventBus);
    }

    public static void appendCreativeTabItems(CreativeModeTab.Output output) {
        if (!isLoaded()) return;
        SophisticatedCompatImpl.appendCreativeTabItems(output);
    }

    public static void onCommonSetup() {
        if (!isLoaded()) return;
        SophisticatedCompatImpl.onCommonSetup();
    }

    public static void onClientSetup() {
        if (!isLoaded() || FMLEnvironment.dist != Dist.CLIENT) return;
        com.lingsan1225.maiddispatch.client.compat.sophisticated.SophisticatedClientCompatImpl.onClientSetup();
    }

    public static int depositToBackpack(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        ItemStack ioStack,
        BackpackCourierBinding binding,
        @Nullable String sourceComputerKey,
        @Nullable Predicate<ItemStack> extraItemFilter,
        int maxTotalCount,
        boolean suppressReceipt
    ) {
        if (!isLoaded()) return 0;
        return BackpackCourierService.depositToBackpack(
            level, station, maid, ioStack, binding, sourceComputerKey, extraItemFilter, maxTotalCount, suppressReceipt
        );
    }

    public static int withdrawFromBackpack(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        ItemStack ioStack,
        BackpackCourierBinding binding,
        @Nullable String sourceComputerKey,
        boolean suppressReceipt
    ) {
        if (!isLoaded()) return 0;
        return BackpackCourierService.withdrawFromBackpack(
            level, station, maid, ioStack, binding, sourceComputerKey, suppressReceipt
        );
    }

    public static ItemStack pullMatchingFromBackpack(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        ItemStack ioStack,
        BackpackCourierBinding binding,
        Predicate<ItemStack> matcher,
        int maxCount,
        @Nullable String sourceComputerKey,
        boolean suppressReceipt
    ) {
        if (!isLoaded()) return ItemStack.EMPTY;
        return BackpackCourierService.pullMatchingFromBackpack(
            level, station, ioStack, binding, matcher, maxCount, sourceComputerKey, suppressReceipt
        );
    }

    public static ItemStack putBackToBackpack(
        ServerLevel level,
        BackpackCourierBinding binding,
        ItemStack stack
    ) {
        if (!isLoaded()) return stack;
        return BackpackCourierService.putBackToBackpack(level, binding, stack);
    }

    public static void playCourierChimeToOwner(
        ServerLevel level,
        BackpackCourierBinding binding,
        boolean isDeliveryToBackpack
    ) {
        if (!isLoaded()) return;
        BackpackCourierService.playCourierChimeToOwner(level, binding, isDeliveryToBackpack);
    }

    public static int countMatchingInBackpack(
        ServerLevel level,
        ItemStack ioStack,
        BackpackCourierBinding binding,
        Predicate<ItemStack> matcher
    ) {
        if (!isLoaded()) return 0;
        return BackpackCourierService.countMatchingInBackpack(level, ioStack, binding, matcher);
    }

    public record DirectTransferResult(int movedCount, boolean blockedByFullDest) {
        public static final DirectTransferResult EMPTY = new DirectTransferResult(0, false);
    }

    public static boolean hasNonNestableTransferableInBackpack(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        ItemStack ioStack,
        BackpackCourierBinding binding,
        @Nullable Predicate<ItemStack> extraItemFilter
    ) {
        if (!isLoaded()) return false;
        return BackpackCourierService.hasNonNestableTransferableInBackpack(
            level, station, maid, ioStack, binding, extraItemFilter
        );
    }

    public static DirectTransferResult transferNonNestableFromBackpackToTargets(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        ItemStack ioStack,
        BackpackCourierBinding binding,
        List<WirelessIORouter.MatchedIO> depositIos,
        boolean allowWorkspaceDeposit,
        @Nullable UUID operatorUuid,
        @Nullable String sourceComputerKey,
        @Nullable Predicate<ItemStack> extraItemFilter,
        int maxTotalCount,
        boolean suppressReceipt
    ) {
        if (!isLoaded()) return DirectTransferResult.EMPTY;
        return BackpackCourierService.transferNonNestableFromBackpackToTargets(
            level, station, maid, ioStack, binding, depositIos, allowWorkspaceDeposit,
            operatorUuid, sourceComputerKey, extraItemFilter, maxTotalCount, suppressReceipt
        );
    }

    public static boolean hasMemorySlotFor(
        ServerLevel level,
        BackpackCourierBinding binding,
        Predicate<ItemStack> matcher
    ) {
        if (!isLoaded()) return false;
        return BackpackCourierService.hasMemorySlotFor(level, binding, matcher);
    }
}
