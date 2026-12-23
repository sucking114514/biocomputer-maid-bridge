package com.biofrontier.maidbridge;

import com.biofrontier.maidbridge.biocomputing.BridgeComputerOperations;
import com.biofrontier.maidbridge.block.StationDisplaySource;
import com.biofrontier.maidbridge.compat.CarryOnCompat;
import com.biofrontier.maidbridge.compat.sophisticated.SophisticatedCompat;
import com.biofrontier.maidbridge.data.MaidBridgeTaskLoader;
import com.biofrontier.maidbridge.data.OrderTracker;
import com.biofrontier.maidbridge.data.ProgramPresetLoader;
import com.biofrontier.maidbridge.maid.MaidEventHandler;
import com.biofrontier.maidbridge.maid.jobs.SchematicBuildManager;
import com.biofrontier.maidbridge.menu.StationSyncPayloads;
import com.biofrontier.maidbridge.phone.PhoneWishData;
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
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;

@Mod(BiocomputerMaidBridge.MOD_ID)
public class BiocomputerMaidBridge {
    public static final String MOD_ID = "biocomputer_maid_bridge";
    public static final Logger LOGGER = LogUtils.getLogger();

    public static final StationDisplaySource STATION_DISPLAY_SOURCE = new StationDisplaySource();

    public BiocomputerMaidBridge(IEventBus modEventBus, ModContainer modContainer) {
        ModBlocks.BLOCKS.register(modEventBus);
        ModItems.ITEMS.register(modEventBus);
        SophisticatedCompat.registerModItems(modEventBus);
        ModBlockEntities.BLOCK_ENTITIES.register(modEventBus);
        ModMenus.MENUS.register(modEventBus);
        ModCreativeTabs.TABS.register(modEventBus);

        modEventBus.addListener(this::onCommonSetup);
        modEventBus.addListener(StationSyncPayloads::register);

        NeoForge.EVENT_BUS.register(new MaidEventHandler());
        NeoForge.EVENT_BUS.addListener(this::onAddReloadListeners);
        NeoForge.EVENT_BUS.addListener(this::onLevelUnload);
        NeoForge.EVENT_BUS.addListener(this::onServerStopped);
        NeoForge.EVENT_BUS.addListener(this::onServerTickPost);

        LOGGER.info("Biocomputer Maid Bridge initialized.");
    }

    private void onCommonSetup(FMLCommonSetupEvent event) {
        event.enqueueWork(() -> {
            // 1. 注册机械动力显示源（跑屏 / 显示板 / 辉光管零 Mixin 联动）
            DisplaySource.BY_BLOCK.add(ModBlocks.MAID_REST_STATION.get(), STATION_DISPLAY_SOURCE);
            // 2. 在首次数据重载 freeze 之前，向能工智人核心 API 注册全部指令与传感操作
            BridgeComputerOperations.registerAll();
            // 3. 若装有 Carry On，将多方块女仆休息站写入常驻黑名单防止抱坏
            CarryOnCompat.registerBlacklist();
            // 4. 若装有精妙背包，注册「快递升级」容器与跨维度背包快递软联动
            SophisticatedCompat.onCommonSetup();
            LOGGER.info("Registered Biocomputer Maid Bridge DisplaySource & ComputerOperations.");
        });
    }

    private void onAddReloadListeners(AddReloadListenerEvent event) {
        // 第三方车万女仆附属任务 JSON 扩展加载器
        event.addListener(new MaidBridgeTaskLoader());
        // 能工智人官方程序预设加载器
        event.addListener(new ProgramPresetLoader());
    }

    private void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel sl) {
            BridgeComputerOperations.clearOptionsForLevel(sl.dimension().location());
        }
    }

    private void onServerStopped(ServerStoppedEvent event) {
        BridgeComputerOperations.clearAllOptions();
        OrderTracker.clearAll();
        SchematicBuildManager.clearAll();
    }

    private void onServerTickPost(ServerTickEvent.Post event) {
        var server = event.getServer();
        // 1. 独立于能工智人单刻预算消费蓝图建造立项请求，根治单刻超时停机
        BridgeComputerOperations.flushPendingSchematicBuilds(server);
        // 2. 每 20 tick（1秒）监测绑定能工智人运行态，报错停机时即时推送给主人
        if ((server.getTickCount() % 20) == 0 && server.overworld() != null) {
            PhoneWishData.get(server.overworld()).tickMonitorComputers(server);
        }
    }
}
