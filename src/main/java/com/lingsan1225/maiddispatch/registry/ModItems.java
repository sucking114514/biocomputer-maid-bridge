package com.lingsan1225.maiddispatch.registry;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem;
import com.lingsan1225.maiddispatch.item.WarpDispatchUpgradeItem;
import com.lingsan1225.maiddispatch.phone.ProgravityPhoneItem;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.item.TooltipFlag;
import net.neoforged.neoforge.registries.DeferredItem;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.util.List;

public final class ModItems {
    public static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(BiocomputerMaidBridge.MOD_ID);

    public static final DeferredItem<BlockItem> MAID_REST_STATION = ITEMS.register(
        "maid_rest_station",
        () -> new BlockItem(ModBlocks.MAID_REST_STATION.get(), new Item.Properties())
    );

    public static final DeferredItem<BlockItem> CREATIVE_WORKBOX = ITEMS.register(
        "creative_workbox",
        () -> new BlockItem(ModBlocks.CREATIVE_WORKBOX.get(), new Item.Properties().rarity(Rarity.EPIC)) {
            @Override
            public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
                tooltip.add(Component.translatable("tooltip.biocomputer_maid_bridge.creative_workbox.line1").withStyle(ChatFormatting.LIGHT_PURPLE));
                tooltip.add(Component.translatable("tooltip.biocomputer_maid_bridge.creative_workbox.line2").withStyle(ChatFormatting.GRAY));
            }
        }
    );

    public static final DeferredItem<ProgravityPhoneItem> PROGRAVITY_PHONE = ITEMS.register(
        "progravity_phone",
        () -> new ProgravityPhoneItem(new Item.Properties())
    );

    public static final DeferredItem<WarpDispatchUpgradeItem> WARP_DISPATCH_UPGRADE = ITEMS.register(
        "warp_dispatch_upgrade",
        () -> new WarpDispatchUpgradeItem(new Item.Properties())
    );

    public static final DeferredItem<FactoryContractCardItem> FACTORY_CONTRACT_CARD = ITEMS.register(
        "factory_contract_card",
        () -> new FactoryContractCardItem(new Item.Properties())
    );

    private ModItems() {}
}
