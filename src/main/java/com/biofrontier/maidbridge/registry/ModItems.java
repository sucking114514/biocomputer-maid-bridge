package com.biofrontier.maidbridge.registry;

import com.biofrontier.maidbridge.BiocomputerMaidBridge;
import com.biofrontier.maidbridge.phone.ProgravityPhoneItem;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.neoforged.neoforge.registries.DeferredItem;
import net.neoforged.neoforge.registries.DeferredRegister;

public final class ModItems {
    public static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(BiocomputerMaidBridge.MOD_ID);

    public static final DeferredItem<BlockItem> MAID_REST_STATION = ITEMS.register(
        "maid_rest_station",
        () -> new BlockItem(ModBlocks.MAID_REST_STATION.get(), new Item.Properties())
    );

    public static final DeferredItem<ProgravityPhoneItem> PROGRAVITY_PHONE = ITEMS.register(
        "progravity_phone",
        () -> new ProgravityPhoneItem(new Item.Properties())
    );

    private ModItems() {}
}
