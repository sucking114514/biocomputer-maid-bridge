package com.biofrontier.maidbridge;

import com.biofrontier.maidbridge.biocomputing.BridgeComputerOperations;
import com.biofrontier.maidbridge.block.StationDisplaySource;
import com.biofrontier.maidbridge.data.MaidBridgeTaskLoader;
import com.biofrontier.maidbridge.maid.MaidEventHandler;
import com.biofrontier.maidbridge.menu.StationSyncPayloads;
import com.biofrontier.maidbridge.registry.ModBlockEntities;
import com.biofrontier.maidbridge.registry.ModBlocks;
import com.biofrontier.maidbridge.registry.ModCreativeTabs;
import com.biofrontier.maidbridge.registry.ModItems;
import com.biofrontier.maidbridge.registry.ModMenus;
import com.mojang.logging.LogUtils;
import com.simibubi.create.api.behaviour.display.DisplaySource;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.AddReloadListenerEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import org.slf4j.Logger;

@Mod(BiocomputerMaidBridge.MOD_ID)
public class BiocomputerMaidBridge {
    public static final String MOD_ID = "biocomputer_maid_bridge";
    public static final Logger LOGGER = LogUtils.getLogger();

    public static final StationDisplaySource STATION_DISPLAY_SOURCE = new StationDisplaySource();

    public BiocomputerMaidBridge(IEventBus modEventBus, ModContainer modContainer) {
        ModBlocks.BLOCKS.register(modEventBus);
        ModItems.ITEMS.register(modEventBus);
        ModBlockEntities.BLOCK_ENTITIES.register(modEventBus);
        ModMenus.MENUS.register(modEventBus);
        ModCreativeTabs.TABS.register(modEventBus);

        modEventBus.addListener(this::onCommonSetup);
        modEventBus.addListener(StationSyncPayloads::register);

        NeoForge.EVENT_BUS.register(new MaidEventHandler());
        NeoForge.EVENT_BUS.addListener(this::onAddReloadListeners);
        NeoForge.EVENT_BUS.addListener(this::onLevelUnload);
        NeoForge.EVENT_BUS.addListener(this::onServerStopped);

        LOGGER.info("Biocomputer Maid Bridge initialized.");
    }

    private void onCommonSetup(FMLCommonSetupEvent event) {
        event.enqueueWork(() -> {
            // 1. 注册机械动力显示源（跑屏 / 显示板 / 辉光管零 Mixin 联动）
            DisplaySource.BY_BLOCK.add(ModBlocks.MAID_REST_STATION.get(), STATION_DISPLAY_SOURCE);
            // 2. 在首次数据重载 freeze 之前，向能工智人核心 API 注册全部指令与传感操作
            BridgeComputerOperations.registerAll();
            LOGGER.info("Registered Biocomputer Maid Bridge DisplaySource & ComputerOperations.");
        });
    }

    private void onAddReloadListeners(AddReloadListenerEvent event) {
        // 第三方车万女仆附属任务 JSON 扩展加载器
        event.addListener(new MaidBridgeTaskLoader());
    }

    private void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel sl) {
            BridgeComputerOperations.clearOptionsForLevel(sl.dimension().location());
        }
    }

    private void onServerStopped(ServerStoppedEvent event) {
        BridgeComputerOperations.clearAllOptions();
    }
}
