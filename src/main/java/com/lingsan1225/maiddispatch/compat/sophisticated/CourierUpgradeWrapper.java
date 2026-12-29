package com.lingsan1225.maiddispatch.compat.sophisticated;

import com.lingsan1225.maiddispatch.maid.BackpackCourierBinding;
import com.lingsan1225.maiddispatch.util.BridgeSounds;
import com.github.tartaricacid.touhoulittlemaid.item.ItemWirelessIO;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.p3pp3rf1y.sophisticatedbackpacks.backpack.wrapper.IBackpackWrapper;
import net.p3pp3rf1y.sophisticatedcore.api.IStorageWrapper;
import net.p3pp3rf1y.sophisticatedcore.upgrades.UpgradeWrapperBase;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 快递升级数据包装器：
 * - 使用原版 DataComponents.CONTAINER 持久化 1 格「隙间」绑定槽，完整保留隙间的全部过滤/方向配置；
 * - 提供 bindWirelessIo / unbindWirelessIo 将当前精妙背包的全局 UUID 写入隙间。
 */
public class CourierUpgradeWrapper extends UpgradeWrapperBase<CourierUpgradeWrapper, CourierUpgradeItem> {
    private final ItemStackHandler ioSlot;

    public CourierUpgradeWrapper(IStorageWrapper storageWrapper, ItemStack upgrade, Consumer<ItemStack> upgradeSaveHandler) {
        super(storageWrapper, upgrade, upgradeSaveHandler);
        this.ioSlot = new ItemStackHandler(1) {
            @Override
            public boolean isItemValid(int slot, ItemStack stack) {
                return !stack.isEmpty() && stack.getItem() instanceof ItemWirelessIO;
            }

            @Override
            public int getSlotLimit(int slot) {
                return 1;
            }

            @Override
            protected void onContentsChanged(int slot) {
                super.onContentsChanged(slot);
                saveIoSlotToUpgradeStack();
            }
        };
        loadIoSlotFromUpgradeStack();
    }

    private void loadIoSlotFromUpgradeStack() {
        ItemContainerContents contents = upgrade.get(DataComponents.CONTAINER);
        if (contents == null) return;
        ItemStack first = contents.copyOne();
        if (!first.isEmpty() && first.getItem() instanceof ItemWirelessIO) {
            ioSlot.setStackInSlot(0, first);
        }
    }

    private void saveIoSlotToUpgradeStack() {
        ItemStack stack = ioSlot.getStackInSlot(0);
        if (stack.isEmpty()) {
            upgrade.remove(DataComponents.CONTAINER);
        } else {
            upgrade.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(stack.copy())));
        }
        save();
    }

    public ItemStackHandler getIoSlot() {
        return ioSlot;
    }

    @Override
    public boolean canBeDisabled() {
        return false;
    }

    @Nullable
    public UUID getCurrentBackpackUuid() {
        return storageWrapper.getContentsUuid().orElse(null);
    }

    public boolean isIoBoundToAnyBackpack() {
        return BackpackCourierBinding.isBoundToBackpack(ioSlot.getStackInSlot(0));
    }

    public boolean isIoBoundToThisBackpack() {
        ItemStack io = ioSlot.getStackInSlot(0);
        BackpackCourierBinding binding = BackpackCourierBinding.get(io);
        UUID current = getCurrentBackpackUuid();
        return binding != null && current != null && current.equals(binding.backpackUuid());
    }

    /**
     * 将槽位里的「隙间」绑定到当前精妙背包的全局 UUID。
     */
    public void bindWirelessIo(Player player) {
        ItemStack io = ioSlot.getStackInSlot(0);
        if (io.isEmpty() || !(io.getItem() instanceof ItemWirelessIO)) {
            if (!player.level().isClientSide()) {
                player.displayClientMessage(Component.translatable("message.biocomputer_maid_bridge.courier_bind_need_io"), true);
            }
            return;
        }
        if (!(storageWrapper instanceof IBackpackWrapper bpWrapper)) {
            return;
        }

        // 确保全新背包也已生成全局 UUID 并落盘 BackpackStorage
        Optional<UUID> uuidOpt = bpWrapper.getContentsUuid();
        if (uuidOpt.isEmpty()) {
            bpWrapper.getInventoryHandler();
            bpWrapper.markBackpackContentsChanged();
            uuidOpt = bpWrapper.getContentsUuid();
        }
        if (uuidOpt.isEmpty()) {
            UUID generated = UUID.randomUUID();
            bpWrapper.setContentsUuid(generated);
            bpWrapper.markBackpackContentsChanged();
            uuidOpt = bpWrapper.getContentsUuid();
        }
        if (uuidOpt.isEmpty()) return;

        UUID bpUuid = uuidOpt.get();
        ItemStack bpStack = bpWrapper.getBackpack();
        String bpItemId = bpStack.isEmpty()
            ? "sophisticatedbackpacks:backpack"
            : BuiltInRegistries.ITEM.getKey(bpStack.getItem()).toString();
        String bpName = com.lingsan1225.maiddispatch.phone.PhoneSyncPayloads.truncateForPacket(
            bpWrapper.getDisplayName().getString().trim(), 64
        );
        int invSlots = Math.max(9, bpWrapper.getInventoryHandler().getSlots());
        int upgSlots = Math.max(1, bpWrapper.getUpgradeHandler().getSlots());

        ItemStack updated = io.copy();
        BackpackCourierBinding.bind(
            updated,
            bpUuid,
            bpName,
            player.getUUID(),
            player.getGameProfile().getName(),
            bpItemId,
            invSlots,
            upgSlots
        );
        ioSlot.setStackInSlot(0, updated);
        bpWrapper.markBackpackContentsChanged();

        if (!player.level().isClientSide()) {
            if (player instanceof ServerPlayer sp) {
                BridgeSounds.playPersonal(sp, SoundEvents.EXPERIENCE_ORB_PICKUP, SoundSource.PLAYERS, 0.55F, 1.25F);
            }
            player.displayClientMessage(
                Component.translatable("message.biocomputer_maid_bridge.courier_bind_ok", bpName),
                true
            );
        }
    }

    /**
     * 解除槽位里「隙间」的背包绑定，使其恢复为普通箱子隙间。
     */
    public void unbindWirelessIo(Player player) {
        ItemStack io = ioSlot.getStackInSlot(0);
        if (io.isEmpty() || !BackpackCourierBinding.isBoundToBackpack(io)) return;

        ItemStack updated = io.copy();
        BackpackCourierBinding.unbind(updated);
        ioSlot.setStackInSlot(0, updated);

        if (!player.level().isClientSide()) {
            player.displayClientMessage(
                Component.translatable("message.biocomputer_maid_bridge.courier_unbind_ok"),
                true
            );
        }
    }
}
