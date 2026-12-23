package com.biofrontier.maidbridge.maid;

import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import com.biofrontier.maidbridge.compat.sophisticated.SophisticatedCompat;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.item.ItemWirelessIO;
import com.simibubi.create.content.logistics.filter.FilterItemStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * 隙间（WirelessIO）分流路由与防误存执行引擎：
 *
 * 1. 标签路由优先级（方案 B）：
 *    - 优先精确匹配休息站饰品栏里标签一致的隙间；
 *    - 若拼图未填标签或标签未命中任何已打标隙间，降级走所有未打标签（留空）的通用隙间。
 * 2. 防误存底线：
 *    - 仅操作女仆背包与主副手（38 格），绝对不碰女仆专属饰品栏（Bauble）、Curios 栏与护甲栏；
 *    - 严格遵守休息站 38 格红叉禁止卸货矩阵 + 隙间自带槽位配置；
 *    - 叠加休息站 9 格防误存过滤（兼容机械动力过滤器/属性过滤器）与隙间自身 9 格黑白名单。
 */
public final class WirelessIORouter {
    private WirelessIORouter() {}

    public record MatchedIO(
        int slotIndex,
        ItemStack ioStack,
        @Nullable BlockPos chestPos,
        boolean maidToChest,
        @Nullable BackpackCourierBinding backpackBinding
    ) {
        public boolean isBackpackCourier() {
            return backpackBinding != null;
        }

        /**
         * 女仆执行该隙间时的目标站位：普通箱子走到箱子旁，精妙背包快递隙间直接回休息站旁就地跨维度收发。
         */
        public BlockPos navigationTarget(BlockPos stationPos) {
            return (isBackpackCourier() || chestPos == null) ? stationPos : chestPos;
        }
    }

    /**
     * 按方向与蛙港式标签解析匹配的隙间列表（精确匹配优先，未命中降级走无标签隙间）。
     * 同时支持绑定世界容器坐标的普通隙间，以及绑定精妙背包 UUID 的跨维度快递隙间。
     */
    public static List<MatchedIO> resolveWirelessIOs(MaidRestStationBlockEntity station, boolean wantMaidToChest, @Nullable String requestedTag) {
        String tag = requestedTag == null ? "" : requestedTag.trim();
        List<MatchedIO> exact = new ArrayList<>();
        List<MatchedIO> fallbackUntagged = new ArrayList<>();

        ItemStackHandler ioHandler = station.getWirelessIoSlots();
        for (int i = 0; i < ioHandler.getSlots(); i++) {
            ItemStack stack = ioHandler.getStackInSlot(i);
            if (stack.isEmpty() || !(stack.getItem() instanceof ItemWirelessIO)) continue;
            if (ItemWirelessIO.isMaidToChest(stack) != wantMaidToChest) continue;

            BackpackCourierBinding bpBinding = SophisticatedCompat.isLoaded() ? BackpackCourierBinding.get(stack) : null;
            BlockPos bindingPos = ItemWirelessIO.getBindingPos(stack);
            if (bpBinding == null && bindingPos == null) continue;

            String slotTag = station.getIoTag(i).trim();
            MatchedIO entry = new MatchedIO(i, stack, bindingPos, wantMaidToChest, bpBinding);
            if (!tag.isEmpty() && slotTag.equalsIgnoreCase(tag)) {
                exact.add(entry);
            } else if (slotTag.isEmpty()) {
                fallbackUntagged.add(entry);
            }
        }
        return !exact.isEmpty() ? exact : fallbackUntagged;
    }

    /**
     * 判断女仆当前可用背包（不含主副手）是否已经塞满。
     */
    public static boolean isMaidBackpackFull(EntityMaid maid) {
        IItemHandler backpack = maid.getAvailableBackpackInv();
        for (int i = 0; i < backpack.getSlots(); i++) {
            if (backpack.getStackInSlot(i).isEmpty()) {
                return false;
            }
        }
        return backpack.getSlots() > 0;
    }

    /**
     * 判断女仆背包中是否至少还有 1 格未受休息站红叉保护且未被隙间锁定的空槽。
     */
    public static boolean hasFreeUsableMaidSlot(
        @Nullable MaidRestStationBlockEntity station,
        EntityMaid maid,
        @Nullable List<Boolean> ioSlotConfig
    ) {
        IItemHandler backpack = maid.getAvailableBackpackInv();
        int limit = Math.min(36, backpack.getSlots());
        for (int i = 0; i < limit; i++) {
            if (station != null && station.isSlotProtected(i)) continue;
            if (isIoSlotBlocked(ioSlotConfig, i)) continue;
            if (backpack.getStackInSlot(i).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 计算女仆背包占用格数与总格数，供休息站 GUI 显示。
     */
    public static int[] getBackpackUsage(EntityMaid maid) {
        IItemHandler backpack = maid.getAvailableBackpackInv();
        int total = backpack.getSlots();
        int used = 0;
        for (int i = 0; i < total; i++) {
            if (!backpack.getStackInSlot(i).isEmpty()) used++;
        }
        return new int[]{used, total};
    }

    /**
     * 检查女仆背包（含未保护主副手）里是否存在至少一件符合休息站隙间与防误存规则的可卸货物品。
     */
    public static boolean hasDepositableItem(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, @Nullable String requestedTag) {
        List<MatchedIO> targets = resolveWirelessIOs(station, true, requestedTag);
        if (targets.isEmpty()) return false;

        IItemHandler backpack = maid.getAvailableBackpackInv();
        IItemHandler hands = maid.getHandsInvWrapper();
        for (MatchedIO target : targets) {
            List<Boolean> ioSlotConfig = ItemWirelessIO.getSlotConfig(target.ioStack());
            ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), target.ioStack());
            boolean ioBlacklist = ItemWirelessIO.isBlacklist(target.ioStack());

            int bpSlots = Math.min(36, backpack.getSlots());
            for (int slot = 0; slot < bpSlots; slot++) {
                if (station.isSlotProtected(slot) || isIoSlotBlocked(ioSlotConfig, slot)) continue;
                ItemStack st = backpack.getStackInSlot(slot);
                if (!st.isEmpty() && passesStationDepositSafetyFilter(level, station, st) && passesIoFilter(ioFilter, ioBlacklist, st)) {
                    return true;
                }
            }
            for (int h = 0; h < Math.min(2, hands.getSlots()); h++) {
                int idx = 36 + h;
                if (station.isSlotProtected(idx) || isIoSlotBlocked(ioSlotConfig, idx)) continue;
                ItemStack st = hands.getStackInSlot(h);
                if (!st.isEmpty() && passesStationDepositSafetyFilter(level, station, st) && passesIoFilter(ioFilter, ioBlacklist, st)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 安全获取方块物品栏能力：优先 null（无方向限制），未命中时按六方向兜底，
     * 确保精妙存储箱子/木桶、机械动力保险库与各类仅对特定面暴露能力的容器均能正常存取。
     */
    @Nullable
    public static IItemHandler getBlockItemHandler(ServerLevel level, @Nullable BlockPos pos) {
        if (pos == null || !level.isLoaded(pos)) return null;
        IItemHandler direct = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, null);
        if (direct != null) return direct;
        for (Direction dir : Direction.values()) {
            IItemHandler sided = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, dir);
            if (sided != null) return sided;
        }
        return null;
    }

    /**
     * 执行女仆 -> 箱子 / 精妙背包卸货：遍历所有匹配的隙间，把符合条件的物品分箱送入绑定容器或跨维度空投至精妙背包。
     * 返回实际转移出去的物品总数。
     */
    public static int depositByStationIO(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, @Nullable String requestedTag) {
        return depositByStationIO(level, station, maid, requestedTag, null, null, 0);
    }

    public static int depositByStationIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        @Nullable String requestedTag,
        @Nullable String sourceComputerKey
    ) {
        return depositByStationIO(level, station, maid, requestedTag, sourceComputerKey, null, 0);
    }

    public static int depositByStationIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        @Nullable String requestedTag,
        @Nullable String sourceComputerKey,
        @Nullable Predicate<ItemStack> extraItemFilter,
        int maxTotalCount
    ) {
        return depositByStationIO(level, station, maid, requestedTag, sourceComputerKey, extraItemFilter, maxTotalCount, false);
    }

    /**
     * 支持可选精准物品过滤、最大投递总量与静默单趟回执的卸货入口。
     */
    public static int depositByStationIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        @Nullable String requestedTag,
        @Nullable String sourceComputerKey,
        @Nullable Predicate<ItemStack> extraItemFilter,
        int maxTotalCount,
        boolean suppressReceipt
    ) {
        List<MatchedIO> targets = resolveWirelessIOs(station, true, requestedTag);
        if (targets.isEmpty()) return 0;

        // 仅取背包 + 主副手（38格），永远不碰女仆专属饰品栏 / Curios / 护甲栏
        IItemHandler backpack = maid.getAvailableBackpackInv();
        IItemHandler hands = maid.getHandsInvWrapper();
        int totalMoved = 0;

        for (MatchedIO target : targets) {
            if (maxTotalCount > 0 && totalMoved >= maxTotalCount) break;
            int remainingCap = maxTotalCount > 0 ? (maxTotalCount - totalMoved) : 0;

            if (target.isBackpackCourier()) {
                totalMoved += SophisticatedCompat.depositToBackpack(
                    level, station, maid, target.ioStack(), target.backpackBinding(), sourceComputerKey,
                    extraItemFilter, remainingCap, suppressReceipt
                );
                continue;
            }
            IItemHandler chest = getBlockItemHandler(level, target.chestPos());
            if (chest == null) continue;

            List<Boolean> ioSlotConfig = ItemWirelessIO.getSlotConfig(target.ioStack());
            ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), target.ioStack());
            boolean ioBlacklist = ItemWirelessIO.isBlacklist(target.ioStack());

            // 1) 处理背包 0..35 格
            int bpSlots = Math.min(36, backpack.getSlots());
            for (int slot = 0; slot < bpSlots; slot++) {
                if (maxTotalCount > 0 && totalMoved >= maxTotalCount) break;
                if (station.isSlotProtected(slot)) continue;
                if (isIoSlotBlocked(ioSlotConfig, slot)) continue;
                ItemStack inSlot = backpack.getStackInSlot(slot);
                if (inSlot.isEmpty()) continue;
                if (extraItemFilter != null && !extraItemFilter.test(inSlot)) continue;
                if (extraItemFilter == null && !passesStationDepositSafetyFilter(level, station, inSlot)) continue;
                if (!passesIoFilter(ioFilter, ioBlacklist, inSlot)) continue;

                int want = maxTotalCount > 0 ? Math.min(inSlot.getCount(), maxTotalCount - totalMoved) : inSlot.getCount();
                ItemStack extracted = backpack.extractItem(slot, want, true);
                if (extracted.isEmpty()) continue;
                ItemStack remainder = ItemHandlerHelper.insertItemStacked(chest, extracted, false);
                int moved = extracted.getCount() - remainder.getCount();
                if (moved > 0) {
                    backpack.extractItem(slot, moved, false);
                    totalMoved += moved;
                }
            }

            // 2) 处理主手(36)与副手(37)（默认已被 38 格矩阵保护，仅当玩家主动取消红叉时才允许卸货）
            for (int h = 0; h < Math.min(2, hands.getSlots()); h++) {
                if (maxTotalCount > 0 && totalMoved >= maxTotalCount) break;
                int matrixIdx = 36 + h;
                if (station.isSlotProtected(matrixIdx)) continue;
                if (isIoSlotBlocked(ioSlotConfig, matrixIdx)) continue;
                ItemStack inSlot = hands.getStackInSlot(h);
                if (inSlot.isEmpty()) continue;
                if (extraItemFilter != null && !extraItemFilter.test(inSlot)) continue;
                if (extraItemFilter == null && !passesStationDepositSafetyFilter(level, station, inSlot)) continue;
                if (!passesIoFilter(ioFilter, ioBlacklist, inSlot)) continue;

                int want = maxTotalCount > 0 ? Math.min(inSlot.getCount(), maxTotalCount - totalMoved) : inSlot.getCount();
                ItemStack extracted = hands.extractItem(h, want, true);
                if (extracted.isEmpty()) continue;
                ItemStack remainder = ItemHandlerHelper.insertItemStacked(chest, extracted, false);
                int moved = extracted.getCount() - remainder.getCount();
                if (moved > 0) {
                    hands.extractItem(h, moved, false);
                    totalMoved += moved;
                }
            }
        }
        return totalMoved;
    }

    /**
     * 执行箱子 / 精妙背包 -> 女仆取货：遍历匹配的取货隙间，把符合条件的补给品装入女仆未锁定的背包格。
     * 返回实际取入的物品总数。
     */
    public static int withdrawByStationIO(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, @Nullable String requestedTag) {
        return withdrawByStationIO(level, station, maid, requestedTag, null);
    }

    public static int withdrawByStationIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        @Nullable String requestedTag,
        @Nullable String sourceComputerKey
    ) {
        return withdrawByStationIO(level, station, maid, requestedTag, sourceComputerKey, false);
    }

    public static int withdrawByStationIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        @Nullable String requestedTag,
        @Nullable String sourceComputerKey,
        boolean suppressReceipt
    ) {
        List<MatchedIO> targets = resolveWirelessIOs(station, false, requestedTag);
        if (targets.isEmpty()) return 0;

        IItemHandler backpack = maid.getAvailableBackpackInv();
        int totalMoved = 0;

        for (MatchedIO target : targets) {
            if (target.isBackpackCourier()) {
                totalMoved += SophisticatedCompat.withdrawFromBackpack(
                    level, station, maid, target.ioStack(), target.backpackBinding(), sourceComputerKey, suppressReceipt
                );
                continue;
            }
            IItemHandler chest = getBlockItemHandler(level, target.chestPos());
            if (chest == null) continue;

            List<Boolean> ioSlotConfig = ItemWirelessIO.getSlotConfig(target.ioStack());
            ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), target.ioStack());
            boolean ioBlacklist = ItemWirelessIO.isBlacklist(target.ioStack());

            for (int cSlot = 0; cSlot < chest.getSlots(); cSlot++) {
                ItemStack inChest = chest.getStackInSlot(cSlot);
                if (inChest.isEmpty()) continue;
                if (!passesIoFilter(ioFilter, ioBlacklist, inChest)) continue;

                ItemStack simulated = chest.extractItem(cSlot, inChest.getCount(), true);
                if (simulated.isEmpty()) continue;

                ItemStack remaining = insertIntoMaidBackpackRespectingLocks(backpack, simulated, ioSlotConfig, station);
                int moved = simulated.getCount() - remaining.getCount();
                if (moved > 0) {
                    chest.extractItem(cSlot, moved, false);
                    totalMoved += moved;
                }
            }
        }
        return totalMoved;
    }

    public static ItemStack insertIntoMaidBackpackRespectingLocks(IItemHandler backpack, ItemStack stack, @Nullable List<Boolean> ioSlotConfig) {
        return insertIntoMaidBackpackRespectingLocks(backpack, stack, ioSlotConfig, null);
    }

    public static ItemStack insertIntoMaidBackpackRespectingLocks(
        IItemHandler backpack,
        ItemStack stack,
        @Nullable List<Boolean> ioSlotConfig,
        @Nullable MaidRestStationBlockEntity station
    ) {
        ItemStack remaining = stack.copy();
        int limit = Math.min(36, backpack.getSlots());
        // 先尝试堆叠到已有相同物品的未锁定、未保护槽
        for (int i = 0; i < limit && !remaining.isEmpty(); i++) {
            if (station != null && station.isSlotProtected(i)) continue;
            if (isIoSlotBlocked(ioSlotConfig, i)) continue;
            ItemStack existing = backpack.getStackInSlot(i);
            if (!existing.isEmpty() && ItemStack.isSameItemSameComponents(existing, remaining)) {
                remaining = backpack.insertItem(i, remaining, false);
            }
        }
        // 再尝试放入未锁定、未保护空槽
        for (int i = 0; i < limit && !remaining.isEmpty(); i++) {
            if (station != null && station.isSlotProtected(i)) continue;
            if (isIoSlotBlocked(ioSlotConfig, i)) continue;
            if (backpack.getStackInSlot(i).isEmpty()) {
                remaining = backpack.insertItem(i, remaining, false);
            }
        }
        return remaining;
    }

    public static boolean isIoSlotBlocked(@Nullable List<Boolean> slotConfig, int idx) {
        if (slotConfig == null || idx < 0 || idx >= slotConfig.size()) return false;
        return Boolean.TRUE.equals(slotConfig.get(idx));
    }

    /**
     * 休息站全局防误存 9 格过滤（兼容机械动力 Filter / AttributeFilter）：
     * - 9 格全空时直接放行（仅受 38 格红叉保护）；
     * - 黑名单模式：匹配到过滤项则禁止卸货；
     * - 白名单模式：必须匹配到至少一项才允许卸货。
     */
    public static boolean passesStationDepositSafetyFilter(ServerLevel level, MaidRestStationBlockEntity station, ItemStack candidate) {
        ItemStackHandler filterInv = station.getFilterSlots();
        boolean hasAnyFilter = false;
        boolean matched = false;
        for (int i = 0; i < filterInv.getSlots(); i++) {
            ItemStack fStack = filterInv.getStackInSlot(i);
            if (fStack.isEmpty()) continue;
            hasAnyFilter = true;
            FilterItemStack createFilter = FilterItemStack.of(fStack);
            if (createFilter.test(level, candidate)) {
                matched = true;
                break;
            }
        }
        if (!hasAnyFilter) return true;
        return station.isFilterBlacklist() ? !matched : matched;
    }

    public static boolean passesIoFilter(ItemStackHandler ioFilter, boolean isBlacklist, ItemStack candidate) {
        boolean hasAny = false;
        boolean matched = false;
        for (int i = 0; i < ioFilter.getSlots(); i++) {
            ItemStack f = ioFilter.getStackInSlot(i);
            if (f.isEmpty()) continue;
            hasAny = true;
            if (ItemStack.isSameItem(f, candidate)) {
                matched = true;
                break;
            }
        }
        if (!hasAny) return true; // 隙间 9 格过滤全空时默认不过滤、全放行（避免新合成隙间默认白名单空槽静默拦截一切物品）
        return isBlacklist ? !matched : matched;
    }
}
