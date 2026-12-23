package com.biofrontier.maidbridge.registry;

import com.biofrontier.maidbridge.BiocomputerMaidBridge;
import com.biofrontier.maidbridge.menu.MaidRestStationMenu;
import com.biofrontier.maidbridge.phone.ProgravityPhoneMenu;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.inventory.MenuType;
import net.neoforged.neoforge.common.extensions.IMenuTypeExtension;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

public final class ModMenus {
    public static final DeferredRegister<MenuType<?>> MENUS =
        DeferredRegister.create(Registries.MENU, BiocomputerMaidBridge.MOD_ID);

    public static final DeferredHolder<MenuType<?>, MenuType<MaidRestStationMenu>> MAID_REST_STATION =
        MENUS.register(
            "maid_rest_station",
            () -> IMenuTypeExtension.create(MaidRestStationMenu::new)
        );

    public static final DeferredHolder<MenuType<?>, MenuType<ProgravityPhoneMenu>> PROGRAVITY_PHONE =
        MENUS.register(
            "progravity_phone",
            () -> IMenuTypeExtension.create(ProgravityPhoneMenu::new)
        );

    private ModMenus() {}
}
