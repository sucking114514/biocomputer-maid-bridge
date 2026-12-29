package com.lingsan1225.maiddispatch.phone;

import com.lingsan1225.maiddispatch.registry.ModMenus;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/**
 * Progravity OS 4:3 大屏平板电脑容器菜单（520×390）：
 * 在右下角嵌入真实 36 格玩家物品栏，左侧配套宽敞的幽灵附件槽（蓝图/物品），支持拖放或 Shift+左键快捷绑定。
 */
public class ProgravityPhoneMenu extends AbstractContainerMenu {
    public static final int GUI_WIDTH = 520;
    public static final int GUI_HEIGHT = 390;

    public static final int INV_LEFT = 344;
    public static final int INV_MAIN_TOP = 300;
    public static final int INV_HOTBAR_TOP = 358;

    public ProgravityPhoneMenu(int containerId, Inventory playerInv, FriendlyByteBuf extraData) {
        this(containerId, playerInv);
    }

    public ProgravityPhoneMenu(int containerId, Inventory playerInv) {
        super(ModMenus.PROGRAVITY_PHONE.get(), containerId);

        // 3×9 主背包（槽位 9..35）
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                this.addSlot(new Slot(playerInv, col + row * 9 + 9, INV_LEFT + col * 18, INV_MAIN_TOP + row * 18));
            }
        }
        // 1×9 快捷栏（槽位 0..8）
        for (int col = 0; col < 9; col++) {
            this.addSlot(new Slot(playerInv, col, INV_LEFT + col * 18, INV_HOTBAR_TOP));
        }
    }

    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        return ItemStack.EMPTY;
    }

    @Override
    public boolean stillValid(Player player) {
        return player.isAlive();
    }
}
