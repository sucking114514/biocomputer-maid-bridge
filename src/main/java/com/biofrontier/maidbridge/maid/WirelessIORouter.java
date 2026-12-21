package com.biofrontier.maidbridge.maid;

import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.item.ItemWirelessIO;
import com.simibubi.create.content.logistics.filter.FilterItemStack;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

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

    public record MatchedIO(int slotIndex, ItemStack ioStack, BlockPos chestPos, boolean maidToChest) {}

    /**
     * 按方向与蛙港式标签解析匹配的隙间列表（精确匹配优先，未命中降级走无标签隙间）。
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
            BlockPos bindingPos = ItemWirelessIO.getBindingPos(stack);
            if (bindingPos == null) continue;

            String slotTag = station.getIoTag(i).trim();
            MatchedIO entry = new MatchedIO(i, stack, bindingPos, wantMaidToChest);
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
     * 执行女仆 -> 箱子卸货：遍历所有匹配的隙间，把符合条件的物品分箱送入绑定容器。
     * 返回实际转移出去的物品总数。
     */
    public static int depositByStationIO(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, @Nullable String requestedTag) {
        List<MatchedIO> targets = resolveWirelessIOs(station, true, requestedTag);
        if (targets.isEmpty()) return 0;

        // 仅取背包 + 主副手（38格），永远不碰女仆专属饰品栏 / Curios / 护甲栏
        IItemHandler backpack = maid.getAvailableBackpackInv();
        IItemHandler hands = maid.getHandsInvWrapper();
        int totalMoved = 0;

        for (MatchedIO target : targets) {
            if (!level.isLoaded(target.chestPos())) continue;
            IItemHandler chest = level.getCapability(Capabilities.ItemHandler.BLOCK, target.chestPos(), null);
            if (chest == null) continue;

            List<Boolean> ioSlotConfig = ItemWirelessIO.getSlotConfig(target.ioStack());
            ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), target.ioStack());
            boolean ioBlacklist = ItemWirelessIO.isBlacklist(target.ioStack());

            // 1) 处理背包 0..35 格
            int bpSlots = Math.min(36, backpack.getSlots());
            for (int slot = 0; slot < bpSlots; slot++) {
                if (station.isSlotProtected(slot)) continue;
                if (isIoSlotBlocked(ioSlotConfig, slot)) continue;
                ItemStack inSlot = backpack.getStackInSlot(slot);
                if (inSlot.isEmpty()) continue;
                if (!passesStationDepositSafetyFilter(level, station, inSlot)) continue;
                if (!passesIoFilter(ioFilter, ioBlacklist, inSlot)) continue;

                ItemStack extracted = backpack.extractItem(slot, inSlot.getCount(), true);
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
                int matrixIdx = 36 + h;
                if (station.isSlotProtected(matrixIdx)) continue;
                if (isIoSlotBlocked(ioSlotConfig, matrixIdx)) continue;
                ItemStack inSlot = hands.getStackInSlot(h);
                if (inSlot.isEmpty()) continue;
                if (!passesStationDepositSafetyFilter(level, station, inSlot)) continue;
                if (!passesIoFilter(ioFilter, ioBlacklist, inSlot)) continue;

                ItemStack extracted = hands.extractItem(h, inSlot.getCount(), true);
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
     * 执行箱子 -> 女仆取货：遍历匹配的取货隙间，把符合条件的补给品装入女仆未锁定的背包格。
     * 返回实际取入的物品总数。
     */
    public static int withdrawByStationIO(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, @Nullable String requestedTag) {
        List<MatchedIO> targets = resolveWirelessIOs(station, false, requestedTag);
        if (targets.isEmpty()) return 0;

        IItemHandler backpack = maid.getAvailableBackpackInv();
        int totalMoved = 0;

        for (MatchedIO target : targets) {
            if (!level.isLoaded(target.chestPos())) continue;
            IItemHandler chest = level.getCapability(Capabilities.ItemHandler.BLOCK, target.chestPos(), null);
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

                ItemStack remaining = insertIntoMaidBackpackRespectingLocks(backpack, simulated, ioSlotConfig);
                int moved = simulated.getCount() - remaining.getCount();
                if (moved > 0) {
                    chest.extractItem(cSlot, moved, false);
                    totalMoved += moved;
                }
            }
        }
        return totalMoved;
    }

    private static ItemStack insertIntoMaidBackpackRespectingLocks(IItemHandler backpack, ItemStack stack, @Nullable List<Boolean> ioSlotConfig) {
        ItemStack remaining = stack.copy();
        int limit = Math.min(36, backpack.getSlots());
        // 先尝试堆叠到已有相同物品的未锁定槽
        for (int i = 0; i < limit && !remaining.isEmpty(); i++) {
            if (isIoSlotBlocked(ioSlotConfig, i)) continue;
            ItemStack existing = backpack.getStackInSlot(i);
            if (!existing.isEmpty() && ItemStack.isSameItemSameComponents(existing, remaining)) {
                remaining = backpack.insertItem(i, remaining, false);
            }
        }
        // 再尝试放入空槽
        for (int i = 0; i < limit && !remaining.isEmpty(); i++) {
            if (isIoSlotBlocked(ioSlotConfig, i)) continue;
            if (backpack.getStackInSlot(i).isEmpty()) {
                remaining = backpack.insertItem(i, remaining, false);
            }
        }
        return remaining;
    }

    private static boolean isIoSlotBlocked(@Nullable List<Boolean> slotConfig, int idx) {
        if (slotConfig == null || idx < 0 || idx >= slotConfig.size()) return false;
        return Boolean.TRUE.equals(slotConfig.get(idx));
    }

    /**
     * 休息站全局防误存 9 格过滤（兼容机械动力 Filter / AttributeFilter）：
     * - 9 格全空时直接放行（仅受 38 格红叉保护）；
     * - 黑名单模式：匹配到过滤项则禁止卸货；
     * - 白名单模式：必须匹配到至少一项才允许卸货。
     */
    private static boolean passesStationDepositSafetyFilter(ServerLevel level, MaidRestStationBlockEntity station, ItemStack candidate) {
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

    private static boolean passesIoFilter(ItemStackHandler ioFilter, boolean isBlacklist, ItemStack candidate) {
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
        if (!hasAny) return isBlacklist; // 隙间白名单为空时不匹配任何物品；黑名单为空时全放行
        return isBlacklist ? !matched : matched;
    }
}
