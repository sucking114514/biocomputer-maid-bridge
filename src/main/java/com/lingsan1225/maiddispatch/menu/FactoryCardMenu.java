package com.lingsan1225.maiddispatch.menu;

import com.lingsan1225.maiddispatch.item.FactoryContractCardItem;
import com.lingsan1225.maiddispatch.registry.ModMenus;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;

/**
 * 「工厂标记卡」Create 剪贴板工艺单容器菜单：
 * 保持极简无背包槽布局，以便 Create 像素风剪贴板完整居中展示，同时天然兼容 JEI 的
 * IUniversalRecipeTransferHandler（点击 JEI 配方「+」一键导入合成配方）与 IGhostIngredientHandler。
 */
public class FactoryCardMenu extends AbstractContainerMenu {
    private final InteractionHand hand;

    public FactoryCardMenu(int containerId, Inventory playerInv, FriendlyByteBuf extraData) {
        this(containerId, playerInv, extraData.readEnum(InteractionHand.class));
    }

    public FactoryCardMenu(int containerId, Inventory playerInv, InteractionHand hand) {
        super(ModMenus.FACTORY_CARD.get(), containerId);
        this.hand = hand;
    }

    public InteractionHand getHand() {
        return hand;
    }

    public ItemStack getCardStack(Player player) {
        ItemStack st = player.getItemInHand(hand);
        if (st.getItem() instanceof FactoryContractCardItem) return st;
        ItemStack main = player.getMainHandItem();
        if (main.getItem() instanceof FactoryContractCardItem) return main;
        ItemStack off = player.getOffhandItem();
        if (off.getItem() instanceof FactoryContractCardItem) return off;
        return ItemStack.EMPTY;
    }

    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        return ItemStack.EMPTY;
    }

    @Override
    public boolean stillValid(Player player) {
        return !getCardStack(player).isEmpty();
    }
}
