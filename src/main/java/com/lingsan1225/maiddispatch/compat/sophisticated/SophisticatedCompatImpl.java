package com.lingsan1225.maiddispatch.compat.sophisticated;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.CreativeModeTab;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredItem;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.p3pp3rf1y.sophisticatedcore.common.gui.UpgradeContainerRegistry;

/**
 * 精妙背包软联动注册实现（仅在 sophisticatedbackpacks 已加载时由 SophisticatedCompat 调用）。
 */
final class SophisticatedCompatImpl {
    static final ResourceLocation COURIER_UPGRADE_ID =
        ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "courier_upgrade");

    private static final DeferredRegister.Items COMPAT_ITEMS =
        DeferredRegister.createItems(BiocomputerMaidBridge.MOD_ID);

    static final DeferredItem<CourierUpgradeItem> COURIER_UPGRADE =
        COMPAT_ITEMS.register("courier_upgrade", CourierUpgradeItem::new);

    private SophisticatedCompatImpl() {}

    static void register(IEventBus modEventBus) {
        COMPAT_ITEMS.register(modEventBus);
    }

    static void appendCreativeTabItems(CreativeModeTab.Output output) {
        output.accept(COURIER_UPGRADE.get());
    }

    static void onCommonSetup() {
        UpgradeContainerRegistry.register(COURIER_UPGRADE_ID, CourierUpgradeContainer.TYPE);
        BiocomputerMaidBridge.LOGGER.info("Registered Sophisticated Backpacks Courier Upgrade soft-compat.");
    }
}
