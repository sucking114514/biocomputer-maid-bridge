package com.lingsan1225.maiddispatch.compat.sophisticated;

import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.maid.BackpackCourierBinding;
import com.lingsan1225.maiddispatch.maid.CombatSupportService;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.lingsan1225.maiddispatch.phone.PhoneWishData;
import com.lingsan1225.maiddispatch.phone.StationMessages;
import com.lingsan1225.maiddispatch.util.BridgeSounds;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.item.ItemWirelessIO;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.p3pp3rf1y.sophisticatedbackpacks.backpack.BackpackStorage;
import net.p3pp3rf1y.sophisticatedbackpacks.backpack.wrapper.BackpackWrapper;
import net.p3pp3rf1y.sophisticatedbackpacks.backpack.wrapper.IBackpackWrapper;
import net.p3pp3rf1y.sophisticatedbackpacks.init.ModItems;
import net.p3pp3rf1y.sophisticatedbackpacks.util.PlayerInventoryProvider;
import net.p3pp3rf1y.sophisticatedcore.init.ModCoreDataComponents;
import net.p3pp3rf1y.sophisticatedcore.inventory.InventoryHandler;
import net.p3pp3rf1y.sophisticatedcore.settings.memory.MemorySettingsCategory;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * 精妙背包跨维度快递收发核心服务：
 * 1. 优先通过 PlayerInventoryProvider 扫描所有在线玩家背包/快捷栏/副手/护甲/Curios 背部槽，拿到实时 IBackpackWrapper；
 * 2. 若背包放在地上、箱子里或主人离线，则通过全局 BackpackStorage(UUID) 直接读写并落盘；
 * 3. 校验背包内是否安装了「快递升级」芯片；
 * 4. 抽货时严格跳过精妙背包的记忆锁定槽（MemorySettingsCategory）与隙间黑白名单，防误抽随身武器工具；
 * 5. 每次成功空投或收取后，向背包主人播放轻提示音并推送 Progravity OS 快递回执气泡。
 */
public final class BackpackCourierService {
    private BackpackCourierService() {}

    private record ResolvedBackpack(
        IBackpackWrapper wrapper,
        @Nullable ServerPlayer holderPlayer,
        boolean fromStorageFallback
    ) {}

    private static final class MovedItemEntry {
        final Component displayName;
        int count;

        MovedItemEntry(Component displayName, int count) {
            this.displayName = displayName;
            this.count = count;
        }
    }

    private static void recordMovedItem(Map<String, MovedItemEntry> summary, ItemStack stack, int moved) {
        if (moved <= 0 || stack.isEmpty()) return;
        ResourceLocation itemId = BuiltInRegistries.ITEM.getKey(stack.getItem());
        Component displayName = stack.getHoverName();
        String key = (itemId != null ? itemId.toString() : "unknown") + "|" + displayName.getString();
        MovedItemEntry entry = summary.get(key);
        if (entry == null) {
            summary.put(key, new MovedItemEntry(displayName.copy(), moved));
        } else {
            entry.count += moved;
        }
    }

    /**
     * 女仆 -> 玩家精妙背包（跨维度空投补货）。
     * 当指定了 extraItemFilter / maxTotalCount 时，严格只投递匹配的物品与数量，绝不夹带女仆自带食物或杂物。
     */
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
        ResolvedBackpack resolved = resolveBackpack(level, binding);
        if (resolved == null) return 0;

        IBackpackWrapper bpWrapper = resolved.wrapper();
        if (!hasCourierUpgradeInstalled(bpWrapper)) {
            notifyMissingUpgrade(level, station, binding, resolved.holderPlayer(), sourceComputerKey);
            return 0;
        }

        IItemHandler targetInv = bpWrapper.getInventoryForInputOutput();
        IItemHandler backpack = maid.getAvailableBackpackInv();
        IItemHandler hands = maid.getHandsInvWrapper();

        List<Boolean> ioSlotConfig = ItemWirelessIO.getSlotConfig(ioStack);
        ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), ioStack);
        boolean ioBlacklist = ItemWirelessIO.isBlacklist(ioStack);

        int totalMoved = 0;
        Map<String, MovedItemEntry> movedSummary = new LinkedHashMap<>();

        // 1) 女仆背包 0..35 格
        int bpSlots = Math.min(36, backpack.getSlots());
        for (int slot = 0; slot < bpSlots; slot++) {
            if (maxTotalCount > 0 && totalMoved >= maxTotalCount) break;
            if (station.isSlotProtected(slot)) continue;
            if (WirelessIORouter.isIoSlotBlocked(ioSlotConfig, slot)) continue;
            ItemStack inSlot = backpack.getStackInSlot(slot);
            if (inSlot.isEmpty()) continue;
            if (CombatSupportService.isArmoryProtectedStack(maid, inSlot)) continue;
            if (extraItemFilter != null && !extraItemFilter.test(inSlot)) continue;
            if (extraItemFilter == null && !WirelessIORouter.passesStationDepositSafetyFilter(level, station, inSlot)) continue;
            if (!WirelessIORouter.passesIoFilter(ioFilter, ioBlacklist, inSlot)) continue;

            int want = maxTotalCount > 0 ? Math.min(inSlot.getCount(), maxTotalCount - totalMoved) : inSlot.getCount();
            ItemStack extracted = backpack.extractItem(slot, want, true);
            if (extracted.isEmpty()) continue;
            ItemStack remainder = ItemHandlerHelper.insertItemStacked(targetInv, extracted, false);
            int moved = extracted.getCount() - remainder.getCount();
            if (moved > 0) {
                backpack.extractItem(slot, moved, false);
                totalMoved += moved;
                recordMovedItem(movedSummary, extracted, moved);
            }
        }

        // 2) 女仆主副手（仅当玩家取消默认红叉保护时）
        for (int h = 0; h < Math.min(2, hands.getSlots()); h++) {
            if (maxTotalCount > 0 && totalMoved >= maxTotalCount) break;
            int matrixIdx = 36 + h;
            if (station.isSlotProtected(matrixIdx)) continue;
            if (WirelessIORouter.isIoSlotBlocked(ioSlotConfig, matrixIdx)) continue;
            ItemStack inSlot = hands.getStackInSlot(h);
            if (inSlot.isEmpty()) continue;
            if (CombatSupportService.isArmoryProtectedStack(maid, inSlot)) continue;
            if (extraItemFilter != null && !extraItemFilter.test(inSlot)) continue;
            if (extraItemFilter == null && !WirelessIORouter.passesStationDepositSafetyFilter(level, station, inSlot)) continue;
            if (!WirelessIORouter.passesIoFilter(ioFilter, ioBlacklist, inSlot)) continue;

            int want = maxTotalCount > 0 ? Math.min(inSlot.getCount(), maxTotalCount - totalMoved) : inSlot.getCount();
            ItemStack extracted = hands.extractItem(h, want, true);
            if (extracted.isEmpty()) continue;
            ItemStack remainder = ItemHandlerHelper.insertItemStacked(targetInv, extracted, false);
            int moved = extracted.getCount() - remainder.getCount();
            if (moved > 0) {
                hands.extractItem(h, moved, false);
                totalMoved += moved;
                recordMovedItem(movedSummary, extracted, moved);
            }
        }

        if (totalMoved > 0) {
            commitBackpackChange(level, resolved);
            if (!suppressReceipt) {
                sendCourierReceipt(level, station, binding, resolved.holderPlayer(), sourceComputerKey, true, totalMoved, movedSummary);
            }
        }
        return totalMoved;
    }

    /**
     * 玩家精妙背包 -> 女仆（跨维度收取战利品回基地）。
     * 强制跳过精妙背包的记忆锁定槽（MemorySettingsCategory），绝不误抽随身武器与常用工具。
     */
    public static int withdrawFromBackpack(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        ItemStack ioStack,
        BackpackCourierBinding binding,
        @Nullable String sourceComputerKey,
        boolean suppressReceipt
    ) {
        ResolvedBackpack resolved = resolveBackpack(level, binding);
        if (resolved == null) return 0;

        IBackpackWrapper bpWrapper = resolved.wrapper();
        if (!hasCourierUpgradeInstalled(bpWrapper)) {
            notifyMissingUpgrade(level, station, binding, resolved.holderPlayer(), sourceComputerKey);
            return 0;
        }

        InventoryHandler bpInv = bpWrapper.getInventoryHandler();
        MemorySettingsCategory memory = bpWrapper.getSettingsHandler().getTypeCategory(MemorySettingsCategory.class);

        IItemHandler maidBackpack = maid.getAvailableBackpackInv();
        List<Boolean> ioSlotConfig = ItemWirelessIO.getSlotConfig(ioStack);
        ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), ioStack);
        boolean ioBlacklist = ItemWirelessIO.isBlacklist(ioStack);

        int totalMoved = 0;
        Map<String, MovedItemEntry> movedSummary = new LinkedHashMap<>();

        for (int slot = 0; slot < bpInv.getSlots(); slot++) {
            // 保护精妙背包的记忆锁定槽！
            if (memory != null && memory.isSlotSelected(slot)) continue;

            // 支持精妙背包堆叠升级（单格 > 64 件）：同格循环抽到装满女仆背包或该格清空
            int safety = 0;
            while (safety++ < 64) {
                ItemStack inBp = bpInv.getStackInSlot(slot);
                if (inBp.isEmpty()) break;
                if (!WirelessIORouter.passesIoFilter(ioFilter, ioBlacklist, inBp)) break;

                int ask = Math.min(inBp.getCount(), Math.max(1, inBp.getMaxStackSize()));
                ItemStack simulated = bpInv.extractItem(slot, ask, true);
                if (simulated.isEmpty()) break;

                ItemStack remaining = WirelessIORouter.insertIntoMaidBackpackRespectingLocks(maidBackpack, simulated, ioSlotConfig, station);
                int moved = simulated.getCount() - remaining.getCount();
                if (moved <= 0) break;

                bpInv.extractItem(slot, moved, false);
                totalMoved += moved;
                recordMovedItem(movedSummary, simulated, moved);
            }
        }

        if (totalMoved > 0) {
            commitBackpackChange(level, resolved);
            if (!suppressReceipt) {
                sendCourierReceipt(level, station, binding, resolved.holderPlayer(), sourceComputerKey, false, totalMoved, movedSummary);
            }
        }
        return totalMoved;
    }

    /**
     * 判断精妙背包中是否存在可直转至基地仓库的不可嵌套物品（如原版/精妙潜影盒或被女仆背包拒收的容器物品），
     * 严格遵守记忆锁定槽保护、隙间过滤与防误存过滤。
     */
    public static boolean hasNonNestableTransferableInBackpack(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        ItemStack ioStack,
        BackpackCourierBinding binding,
        @Nullable Predicate<ItemStack> extraItemFilter
    ) {
        ResolvedBackpack resolved = resolveBackpack(level, binding);
        if (resolved == null) return false;
        IBackpackWrapper bpWrapper = resolved.wrapper();
        if (!hasCourierUpgradeInstalled(bpWrapper)) return false;

        InventoryHandler bpInv = bpWrapper.getInventoryHandler();
        MemorySettingsCategory memory = bpWrapper.getSettingsHandler().getTypeCategory(MemorySettingsCategory.class);
        List<Boolean> ioSlotConfig = ItemWirelessIO.getSlotConfig(ioStack);
        ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), ioStack);
        boolean ioBlacklist = ItemWirelessIO.isBlacklist(ioStack);

        for (int slot = 0; slot < bpInv.getSlots(); slot++) {
            if (memory != null && memory.isSlotSelected(slot)) continue;
            ItemStack inBp = bpInv.getStackInSlot(slot);
            if (inBp.isEmpty()) continue;
            if (!WirelessIORouter.passesIoFilter(ioFilter, ioBlacklist, inBp)) continue;
            if (extraItemFilter != null && !extraItemFilter.test(inBp)) continue;
            if (extraItemFilter == null && !WirelessIORouter.passesStationDepositSafetyFilter(level, station, inBp)) continue;
            if (isNonNestableOrMaidRejected(station, maid, ioSlotConfig, inBp)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 精妙背包 -> 基地非潜影盒仓库直转通道（绕开女仆背包对 canFitInsideContainerItems() == false 物品的拒收限制）：
     * 1. 仅处理精妙背包中未记忆锁定、通过隙间/防误存过滤且不可嵌套（或女仆背包拒收）的物品；
     * 2. 先 simulate 探测基地非潜影盒存货隙间与工作区公用箱的可接收量，确认可接收后再原子提取并写入；
     * 3. 若实际写入出现任何余量，立即无损退回原精妙背包，绝不吞物品。
     */
    public static SophisticatedCompat.DirectTransferResult transferNonNestableFromBackpackToTargets(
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
        ResolvedBackpack resolved = resolveBackpack(level, binding);
        if (resolved == null) return SophisticatedCompat.DirectTransferResult.EMPTY;

        IBackpackWrapper bpWrapper = resolved.wrapper();
        if (!hasCourierUpgradeInstalled(bpWrapper)) {
            notifyMissingUpgrade(level, station, binding, resolved.holderPlayer(), sourceComputerKey);
            return SophisticatedCompat.DirectTransferResult.EMPTY;
        }

        InventoryHandler bpInv = bpWrapper.getInventoryHandler();
        MemorySettingsCategory memory = bpWrapper.getSettingsHandler().getTypeCategory(MemorySettingsCategory.class);
        List<Boolean> ioSlotConfig = ItemWirelessIO.getSlotConfig(ioStack);
        ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), ioStack);
        boolean ioBlacklist = ItemWirelessIO.isBlacklist(ioStack);
        boolean checkSafetyFilter = (extraItemFilter == null);

        int totalMoved = 0;
        boolean blockedByFullDest = false;
        Map<String, MovedItemEntry> movedSummary = new LinkedHashMap<>();

        for (int slot = 0; slot < bpInv.getSlots(); slot++) {
            if (maxTotalCount > 0 && totalMoved >= maxTotalCount) break;
            if (memory != null && memory.isSlotSelected(slot)) continue;

            int safety = 0;
            while (safety++ < 64) {
                if (maxTotalCount > 0 && totalMoved >= maxTotalCount) break;
                ItemStack inBp = bpInv.getStackInSlot(slot);
                if (inBp.isEmpty()) break;
                if (!WirelessIORouter.passesIoFilter(ioFilter, ioBlacklist, inBp)) break;
                if (extraItemFilter != null && !extraItemFilter.test(inBp)) break;
                if (checkSafetyFilter && !WirelessIORouter.passesStationDepositSafetyFilter(level, station, inBp)) break;
                if (!isNonNestableOrMaidRejected(station, maid, ioSlotConfig, inBp)) break;

                int want = maxTotalCount > 0
                    ? Math.min(inBp.getCount(), maxTotalCount - totalMoved)
                    : inBp.getCount();
                int ask = Math.min(want, Math.max(1, inBp.getMaxStackSize()));
                if (ask <= 0) break;

                ItemStack simExtract = bpInv.extractItem(slot, ask, true);
                if (simExtract.isEmpty()) break;

                ItemStack simRem = WirelessIORouter.insertStackIntoBaseDepositTargets(
                    level, station, depositIos, allowWorkspaceDeposit, operatorUuid, simExtract, checkSafetyFilter, true
                );
                int canAccept = simExtract.getCount() - simRem.getCount();
                if (canAccept <= 0) {
                    blockedByFullDest = true;
                    break;
                }

                ItemStack extracted = bpInv.extractItem(slot, canAccept, false);
                if (extracted.isEmpty()) break;

                ItemStack actualRem = WirelessIORouter.insertStackIntoBaseDepositTargets(
                    level, station, depositIos, allowWorkspaceDeposit, operatorUuid, extracted, checkSafetyFilter, false
                );
                int moved = extracted.getCount() - actualRem.getCount();
                if (!actualRem.isEmpty()) {
                    // 无损退回原精妙背包，防止仓库并发变动导致丢物品
                    ItemStack unreturned = ItemHandlerHelper.insertItemStacked(bpInv, actualRem, false);
                    if (!unreturned.isEmpty()) {
                        putBackToBackpack(level, binding, unreturned);
                    }
                    blockedByFullDest = true;
                }
                if (moved > 0) {
                    totalMoved += moved;
                    recordMovedItem(movedSummary, extracted, moved);
                } else {
                    break;
                }
            }
        }

        if (totalMoved > 0) {
            commitBackpackChange(level, resolved);
            if (!suppressReceipt) {
                sendCourierReceipt(level, station, binding, resolved.holderPlayer(), sourceComputerKey, false, totalMoved, movedSummary);
            }
        }
        return new SophisticatedCompat.DirectTransferResult(totalMoved, blockedByFullDest);
    }

    private static boolean isNonNestableOrMaidRejected(
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        @Nullable List<Boolean> ioSlotConfig,
        ItemStack candidate
    ) {
        if (candidate.isEmpty()) return false;
        if (WirelessIORouter.isItemNonNestable(candidate)) return true;
        IItemHandler maidBackpack = maid.getAvailableBackpackInv();
        int limit = Math.min(36, maidBackpack.getSlots());
        for (int i = 0; i < limit; i++) {
            if (station.isSlotProtected(i)) continue;
            if (WirelessIORouter.isIoSlotBlocked(ioSlotConfig, i)) continue;
            if (maidBackpack.getStackInSlot(i).isEmpty()) {
                ItemStack probe = candidate.copyWithCount(1);
                if (!maidBackpack.isItemValid(i, probe)) {
                    return true;
                }
                ItemStack simRem = maidBackpack.insertItem(i, probe, true);
                return simRem.getCount() >= probe.getCount();
            }
        }
        return false;
    }

    /**
     * 供 HiddenJobSupport / CourierSortJob 从绑定的精妙背包按条件跨维度抽取指定物品（同样保护记忆锁定槽）。
     * 透传 sourceComputerKey，确保回执绝不串台到其它能工智人！
     */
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
        ResolvedBackpack resolved = resolveBackpack(level, binding);
        if (resolved == null) return ItemStack.EMPTY;

        IBackpackWrapper bpWrapper = resolved.wrapper();
        if (!hasCourierUpgradeInstalled(bpWrapper)) return ItemStack.EMPTY;

        InventoryHandler bpInv = bpWrapper.getInventoryHandler();
        MemorySettingsCategory memory = bpWrapper.getSettingsHandler().getTypeCategory(MemorySettingsCategory.class);
        ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), ioStack);
        boolean ioBlacklist = ItemWirelessIO.isBlacklist(ioStack);

        for (int slot = 0; slot < bpInv.getSlots(); slot++) {
            if (memory != null && memory.isSlotSelected(slot)) continue;
            ItemStack st = bpInv.getStackInSlot(slot);
            if (st.isEmpty()) continue;
            if (!WirelessIORouter.passesIoFilter(ioFilter, ioBlacklist, st)) continue;
            if (!matcher.test(st)) continue;

            ItemStack extracted = bpInv.extractItem(slot, Math.min(maxCount, st.getCount()), false);
            if (!extracted.isEmpty()) {
                commitBackpackChange(level, resolved);
                if (!suppressReceipt) {
                    Map<String, MovedItemEntry> summary = new LinkedHashMap<>();
                    recordMovedItem(summary, extracted, extracted.getCount());
                    sendCourierReceipt(level, station, binding, resolved.holderPlayer(), sourceComputerKey, false, extracted.getCount(), summary);
                }
                return extracted;
            }
        }
        return ItemStack.EMPTY;
    }

    /**
     * 安全退回女仆背包放不下的余量到原精妙背包，防止多趟装货过程中吞物品。
     */
    public static ItemStack putBackToBackpack(
        ServerLevel level,
        BackpackCourierBinding binding,
        ItemStack stack
    ) {
        if (stack.isEmpty()) return ItemStack.EMPTY;
        ResolvedBackpack resolved = resolveBackpack(level, binding);
        if (resolved == null) return stack;
        ItemStack rem = ItemHandlerHelper.insertItemStacked(resolved.wrapper().getInventoryHandler(), stack.copy(), false);
        if (rem.getCount() < stack.getCount()) {
            commitBackpackChange(level, resolved);
        }
        return rem;
    }

    public static void playCourierChimeToOwner(
        ServerLevel level,
        BackpackCourierBinding binding,
        boolean isDeliveryToBackpack
    ) {
        ResolvedBackpack resolved = resolveBackpack(level, binding);
        ServerPlayer targetPlayer = (resolved != null && resolved.holderPlayer() != null)
            ? resolved.holderPlayer()
            : (binding.ownerUuid() != null ? level.getServer().getPlayerList().getPlayer(binding.ownerUuid()) : null);
        if (targetPlayer != null) {
            BridgeSounds.playPersonal(
                targetPlayer,
                SoundEvents.EXPERIENCE_ORB_PICKUP,
                SoundSource.PLAYERS,
                0.45F,
                isDeliveryToBackpack ? 1.35F : 1.1F
            );
        }
    }

    /**
     * 统计绑定精妙背包内满足条件且未锁定的物品总数。
     */
    public static int countMatchingInBackpack(
        ServerLevel level,
        ItemStack ioStack,
        BackpackCourierBinding binding,
        Predicate<ItemStack> matcher
    ) {
        ResolvedBackpack resolved = resolveBackpack(level, binding);
        if (resolved == null) return 0;

        IBackpackWrapper bpWrapper = resolved.wrapper();
        if (!hasCourierUpgradeInstalled(bpWrapper)) return 0;

        InventoryHandler bpInv = bpWrapper.getInventoryHandler();
        MemorySettingsCategory memory = bpWrapper.getSettingsHandler().getTypeCategory(MemorySettingsCategory.class);
        ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), ioStack);
        boolean ioBlacklist = ItemWirelessIO.isBlacklist(ioStack);

        int total = 0;
        for (int slot = 0; slot < bpInv.getSlots(); slot++) {
            if (memory != null && memory.isSlotSelected(slot)) continue;
            ItemStack st = bpInv.getStackInSlot(slot);
            if (st.isEmpty()) continue;
            if (!WirelessIORouter.passesIoFilter(ioFilter, ioBlacklist, st)) continue;
            if (matcher.test(st)) {
                total += st.getCount();
            }
        }
        return total;
    }

    /**
     * 检查目标精妙背包是否配置了匹配该物品的记忆槽（MemorySettingsCategory），
     * 供「全部背包」智能分流补货时优先将物资精准投递到对应用途的背包。
     */
    public static boolean hasMemorySlotFor(
        ServerLevel level,
        BackpackCourierBinding binding,
        Predicate<ItemStack> matcher
    ) {
        ResolvedBackpack resolved = resolveBackpack(level, binding);
        if (resolved == null) return false;
        IBackpackWrapper bpWrapper = resolved.wrapper();
        if (!hasCourierUpgradeInstalled(bpWrapper)) return false;
        MemorySettingsCategory memory = bpWrapper.getSettingsHandler().getTypeCategory(MemorySettingsCategory.class);
        if (memory == null) return false;

        InventoryHandler bpInv = bpWrapper.getInventoryHandler();
        for (int slot = 0; slot < bpInv.getSlots(); slot++) {
            if (!memory.isSlotSelected(slot)) continue;
            ItemStack cur = bpInv.getStackInSlot(slot);
            if (!cur.isEmpty() && matcher.test(cur)) {
                return true;
            }
            var memOpt = memory.getSlotFilterStack(slot, false);
            if (memOpt.isPresent() && !memOpt.get().isEmpty() && matcher.test(memOpt.get())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCourierUpgradeInstalled(IBackpackWrapper wrapper) {
        return !wrapper.getUpgradeHandler().getTypeWrappers(CourierUpgradeItem.TYPE).isEmpty();
    }

    @Nullable
    private static ResolvedBackpack resolveBackpack(ServerLevel level, BackpackCourierBinding binding) {
        UUID targetUuid = binding.backpackUuid();
        MinecraftServer server = level.getServer();

        // 1. 优先扫描全部在线玩家（覆盖主背包、快捷栏、副手、护甲及 Curios 背部槽），实时同步无需重载
        AtomicReference<ResolvedBackpack> liveFound = new AtomicReference<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            PlayerInventoryProvider.get().runOnBackpacks(player, (bpStack, invName, identifier, slot) -> {
                IBackpackWrapper wrapper = BackpackWrapper.fromStack(bpStack);
                if (wrapper.getContentsUuid().map(targetUuid::equals).orElse(false)) {
                    liveFound.set(new ResolvedBackpack(wrapper, player, false));
                    return true;
                }
                return false;
            });
            if (liveFound.get() != null) {
                return liveFound.get();
            }
        }

        // 2. 兜底：若背包放在世界地上、存进箱子里或主人离线，直接通过全局 BackpackStorage(UUID) 读写
        BackpackStorage storage = BackpackStorage.get(level);
        if (storage.getBackpackContents(targetUuid).isEmpty()) {
            return null;
        }

        Item bpItem = resolveBackpackItem(binding.backpackItemId());
        ItemStack virtualStack = new ItemStack(bpItem);
        virtualStack.set(ModCoreDataComponents.STORAGE_UUID.get(), targetUuid);
        virtualStack.set(ModCoreDataComponents.NUMBER_OF_INVENTORY_SLOTS.get(), Math.max(9, binding.inventorySlots()));
        virtualStack.set(ModCoreDataComponents.NUMBER_OF_UPGRADE_SLOTS.get(), Math.max(1, binding.upgradeSlots()));

        IBackpackWrapper offlineWrapper = BackpackWrapper.fromStack(virtualStack);
        ServerPlayer onlineOwner = binding.ownerUuid() != null
            ? server.getPlayerList().getPlayer(binding.ownerUuid())
            : null;
        return new ResolvedBackpack(offlineWrapper, onlineOwner, true);
    }

    private static Item resolveBackpackItem(String rawId) {
        if (rawId != null && !rawId.isBlank()) {
            ResourceLocation rl = ResourceLocation.tryParse(rawId);
            if (rl != null && BuiltInRegistries.ITEM.containsKey(rl)) {
                return BuiltInRegistries.ITEM.get(rl);
            }
        }
        return ModItems.BACKPACK.get();
    }

    private static void commitBackpackChange(ServerLevel level, ResolvedBackpack resolved) {
        resolved.wrapper().markBackpackContentsChanged();
        if (resolved.fromStorageFallback()) {
            BackpackStorage.get(level).setDirty();
        }
        if (resolved.holderPlayer() != null && resolved.holderPlayer().containerMenu != null) {
            resolved.holderPlayer().containerMenu.broadcastChanges();
        }
    }

    private static void sendCourierReceipt(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        BackpackCourierBinding binding,
        @Nullable ServerPlayer holderPlayer,
        @Nullable String sourceComputerKey,
        boolean isDeliveryToBackpack,
        int totalMoved,
        Map<String, MovedItemEntry> movedSummary
    ) {
        UUID notifyUuid = holderPlayer != null ? holderPlayer.getUUID() : binding.ownerUuid();
        ServerPlayer targetPlayer = holderPlayer != null
            ? holderPlayer
            : (notifyUuid != null ? level.getServer().getPlayerList().getPlayer(notifyUuid) : null);

        if (targetPlayer != null) {
            BridgeSounds.playPersonal(
                targetPlayer,
                SoundEvents.EXPERIENCE_ORB_PICKUP,
                SoundSource.PLAYERS,
                0.45F,
                isDeliveryToBackpack ? 1.35F : 1.1F
            );
        }

        Component itemsComp = formatItemSummaryComponent(movedSummary);
        Component msg = Component.translatable(
            isDeliveryToBackpack
                ? "message.biocomputer_maid_bridge.courier.delivered"
                : "message.biocomputer_maid_bridge.courier.collected",
            binding.displayBackpackComponent(),
            itemsComp,
            totalMoved
        );

        if (notifyUuid != null) {
            PhoneWishData.get(level).pushCourierReceipt(
                level,
                notifyUuid,
                sourceComputerKey,
                StationMessages.courierSender(station.getStationName()),
                msg,
                false
            );
        }
    }

    private static void notifyMissingUpgrade(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        BackpackCourierBinding binding,
        @Nullable ServerPlayer holderPlayer,
        @Nullable String sourceComputerKey
    ) {
        UUID notifyUuid = holderPlayer != null ? holderPlayer.getUUID() : binding.ownerUuid();
        if (notifyUuid == null) return;
        PhoneWishData.get(level).pushCourierReceipt(
            level,
            notifyUuid,
            sourceComputerKey,
            StationMessages.courierSender(station.getStationName()),
            Component.translatable(
                "message.biocomputer_maid_bridge.courier.missing_upgrade",
                binding.displayBackpackComponent()
            ),
            true
        );
    }

    private static Component formatItemSummaryComponent(Map<String, MovedItemEntry> map) {
        java.util.List<Component> parts = new java.util.ArrayList<>();
        boolean truncated = false;
        for (MovedItemEntry e : map.values()) {
            if (parts.size() >= 3) {
                truncated = true;
                break;
            }
            parts.add(Component.translatable(
                "message.biocomputer_maid_bridge.item_count",
                e.displayName.copy(),
                e.count
            ));
        }
        Component joined = StationMessages.joinList(parts);
        return truncated
            ? Component.translatable("message.biocomputer_maid_bridge.courier.items_more", joined)
            : joined;
    }
}
