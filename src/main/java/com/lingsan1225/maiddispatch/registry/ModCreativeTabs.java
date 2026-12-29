package com.lingsan1225.maiddispatch.registry;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.compat.sophisticated.SophisticatedCompat;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

public final class ModCreativeTabs {
    public static final DeferredRegister<CreativeModeTab> TABS =
        DeferredRegister.create(Registries.CREATIVE_MODE_TAB, BiocomputerMaidBridge.MOD_ID);

    public static final DeferredHolder<CreativeModeTab, CreativeModeTab> MAIN_TAB = TABS.register(
        "main",
        () -> CreativeModeTab.builder()
            .title(Component.translatable("itemGroup.biocomputer_maid_bridge"))
            .icon(() -> new ItemStack(ModItems.MAID_REST_STATION.get()))
            .displayItems((params, output) -> {
                output.accept(ModItems.MAID_REST_STATION.get());
                output.accept(ModItems.CREATIVE_WORKBOX.get());
                output.accept(ModItems.PROGRAVITY_PHONE.get());
                output.accept(ModItems.WARP_DISPATCH_UPGRADE.get());
                output.accept(ModItems.FACTORY_CONTRACT_CARD.get());
                SophisticatedCompat.appendCreativeTabItems(output);
            })
            .build()
    );

    private ModCreativeTabs() {}
}
