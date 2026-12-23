package com.biofrontier.maidbridge.compat.sophisticated;

import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import com.biofrontier.maidbridge.maid.BackpackCourierBinding;
import com.biofrontier.maidbridge.maid.WirelessIORouter;
import com.biofrontier.maidbridge.phone.PhoneWishData;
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
        Map<String, Integer> movedSummary = new LinkedHashMap<>();

        // 1) 女仆背包 0..35 格
        int bpSlots = Math.min(36, backpack.getSlots());
        for (int slot = 0; slot < bpSlots; slot++) {
            if (maxTotalCount > 0 && totalMoved >= maxTotalCount) break;
            if (station.isSlotProtected(slot)) continue;
            if (WirelessIORouter.isIoSlotBlocked(ioSlotConfig, slot)) continue;
            ItemStack inSlot = backpack.getStackInSlot(slot);
            if (inSlot.isEmpty()) continue;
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
                movedSummary.merge(extracted.getHoverName().getString(), moved, Integer::sum);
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
                movedSummary.merge(extracted.getHoverName().getString(), moved, Integer::sum);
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
        Map<String, Integer> movedSummary = new LinkedHashMap<>();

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
                movedSummary.merge(simulated.getHoverName().getString(), moved, Integer::sum);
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
                    Map<String, Integer> summary = new LinkedHashMap<>();
                    summary.put(extracted.getHoverName().getString(), extracted.getCount());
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
            targetPlayer.level().playSound(
                null,
                targetPlayer.blockPosition(),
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
        Map<String, Integer> movedSummary
    ) {
        UUID notifyUuid = holderPlayer != null ? holderPlayer.getUUID() : binding.ownerUuid();
        ServerPlayer targetPlayer = holderPlayer != null
            ? holderPlayer
            : (notifyUuid != null ? level.getServer().getPlayerList().getPlayer(notifyUuid) : null);

        if (targetPlayer != null) {
            targetPlayer.level().playSound(
                null,
                targetPlayer.blockPosition(),
                SoundEvents.EXPERIENCE_ORB_PICKUP,
                SoundSource.PLAYERS,
                0.45F,
                isDeliveryToBackpack ? 1.35F : 1.1F
            );
        }

        String itemsText = formatItemSummary(movedSummary);
        String msg = isDeliveryToBackpack
            ? "跨维度快递已送达「" + binding.displayBackpackLabel() + "」：" + itemsText + "（共 " + totalMoved + " 件）"
            : "已从「" + binding.displayBackpackLabel() + "」跨维度收件回库：" + itemsText + "（共 " + totalMoved + " 件）";

        if (notifyUuid != null) {
            PhoneWishData.get(level).pushCourierReceipt(
                level,
                notifyUuid,
                sourceComputerKey,
                "【快递·" + station.getStationName() + "】",
                msg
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
            "【快递·" + station.getStationName() + "】",
            "无法投递：目标「" + binding.displayBackpackLabel() + "」未安装「快递升级」芯片！"
        );
    }

    private static String formatItemSummary(Map<String, Integer> map) {
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (Map.Entry<String, Integer> e : map.entrySet()) {
            if (shown >= 3) {
                sb.append(" 等");
                break;
            }
            if (shown > 0) sb.append("、");
            sb.append(e.getKey()).append("×").append(e.getValue());
            shown++;
        }
        return sb.toString();
    }
}
