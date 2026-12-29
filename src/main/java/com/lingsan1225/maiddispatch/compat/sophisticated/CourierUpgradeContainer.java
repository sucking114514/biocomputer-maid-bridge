package com.lingsan1225.maiddispatch.compat.sophisticated;

import com.lingsan1225.maiddispatch.maid.BackpackCourierBinding;
import com.github.tartaricacid.touhoulittlemaid.item.ItemWirelessIO;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.p3pp3rf1y.sophisticatedcore.common.gui.SlotSuppliedHandler;
import net.p3pp3rf1y.sophisticatedcore.common.gui.UpgradeContainerBase;
import net.p3pp3rf1y.sophisticatedcore.common.gui.UpgradeContainerType;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * 快递升级容器：向精妙背包 GUI 注入 1 格「隙间」绑定槽，并处理绑定/解绑操作包。
 * 注意：SlotSuppliedHandler 必须通过 () -> this.upgradeWrapper.getIoSlot() 动态获取，
 * 防止精妙核心调用 setUpgradeWrapper 替换包装器实例后槽位与按钮状态脱节。
 */
public class CourierUpgradeContainer extends UpgradeContainerBase<CourierUpgradeWrapper, CourierUpgradeContainer> {
    public static final UpgradeContainerType<CourierUpgradeWrapper, CourierUpgradeContainer> TYPE =
        new UpgradeContainerType<>(CourierUpgradeContainer::new);

    private static final String ACTION_KEY = "action";
    private static final String ACTION_BIND = "bind";
    private static final String ACTION_UNBIND = "unbind";

    public CourierUpgradeContainer(
        Player player,
        int upgradeContainerId,
        CourierUpgradeWrapper upgradeWrapper,
        UpgradeContainerType<CourierUpgradeWrapper, CourierUpgradeContainer> type
    ) {
        super(player, upgradeContainerId, upgradeWrapper, type);
        this.slots.add(new SlotSuppliedHandler(() -> this.getUpgradeWrapper().getIoSlot(), 0, -100, -100));
    }

    @Override
    public void handlePacket(CompoundTag data) {
        if (!data.contains(ACTION_KEY)) return;
        String action = data.getString(ACTION_KEY);
        if (ACTION_BIND.equals(action)) {
            this.upgradeWrapper.bindWirelessIo(player);
            if (!this.slots.isEmpty()) {
                this.slots.getFirst().setChanged();
            }
            if (player.containerMenu != null) {
                player.containerMenu.broadcastChanges();
            }
        } else if (ACTION_UNBIND.equals(action)) {
            this.upgradeWrapper.unbindWirelessIo(player);
            if (!this.slots.isEmpty()) {
                this.slots.getFirst().setChanged();
            }
            if (player.containerMenu != null) {
                player.containerMenu.broadcastChanges();
            }
        }
    }

    public void requestBind() {
        sendDataToServer(() -> {
            CompoundTag tag = new CompoundTag();
            tag.putString(ACTION_KEY, ACTION_BIND);
            return tag;
        });
    }

    public void requestUnbind() {
        sendDataToServer(() -> {
            CompoundTag tag = new CompoundTag();
            tag.putString(ACTION_KEY, ACTION_UNBIND);
            return tag;
        });
    }

    /**
     * 直接读取实时同步的容器槽位物品，避免客户端放进隙间后按钮与状态条滞后。
     */
    public ItemStack getIoStack() {
        if (!this.slots.isEmpty()) {
            return this.slots.getFirst().getItem();
        }
        return this.upgradeWrapper.getIoSlot().getStackInSlot(0);
    }

    public boolean hasIoInSlot() {
        ItemStack st = getIoStack();
        return !st.isEmpty() && st.getItem() instanceof ItemWirelessIO;
    }

    public boolean isBoundToThisBackpack() {
        ItemStack io = getIoStack();
        BackpackCourierBinding binding = BackpackCourierBinding.get(io);
        UUID current = getCurrentBackpackUuid();
        return binding != null && current != null && current.equals(binding.backpackUuid());
    }

    public boolean isBoundToAnyBackpack() {
        return BackpackCourierBinding.isBoundToBackpack(getIoStack());
    }

    @Nullable
    public UUID getCurrentBackpackUuid() {
        return this.upgradeWrapper.getCurrentBackpackUuid();
    }
}
