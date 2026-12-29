package com.lingsan1225.maiddispatch;

import com.lingsan1225.maiddispatch.block.MaidRestStationBlock;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.compat.CarryOnCompat;
import net.minecraft.core.BlockPos;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import com.lingsan1225.maiddispatch.compat.MaidRestaurantCompat;
import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.lingsan1225.maiddispatch.compat.PatchouliGuideCompat;
import com.lingsan1225.maiddispatch.compat.biotech.BiotechCompat;
import com.lingsan1225.maiddispatch.compat.create.CreateCompat;
import com.lingsan1225.maiddispatch.compat.sophisticated.SophisticatedCompat;
import com.lingsan1225.maiddispatch.config.AiClientConfig;
import com.lingsan1225.maiddispatch.data.MaidBridgeTaskLoader;
import com.lingsan1225.maiddispatch.data.OrderTracker;
import com.lingsan1225.maiddispatch.data.ProgramPresetLoader;
import com.lingsan1225.maiddispatch.maid.MaidEventHandler;
import com.lingsan1225.maiddispatch.maid.jobs.ChunkMiningJob;
import com.lingsan1225.maiddispatch.maid.jobs.CraftingBridgeService;
import com.lingsan1225.maiddispatch.menu.StationSyncPayloads;
import com.lingsan1225.maiddispatch.phone.PhoneWishData;
import com.lingsan1225.maiddispatch.registry.ModBlockEntities;
import com.lingsan1225.maiddispatch.registry.ModBlocks;
import com.lingsan1225.maiddispatch.registry.ModCreativeTabs;
import com.lingsan1225.maiddispatch.registry.ModItems;
import com.lingsan1225.maiddispatch.registry.ModMenus;
import com.lingsan1225.maiddispatch.workspace.WorkspaceIndex;
import com.mojang.logging.LogUtils;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.config.ModConfigEvent;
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

    public BiocomputerMaidBridge(IEventBus modEventBus, ModContainer modContainer) {
        ModBlocks.BLOCKS.register(modEventBus);
        ModItems.ITEMS.register(modEventBus);
        SophisticatedCompat.registerModItems(modEventBus);
        ModBlockEntities.BLOCK_ENTITIES.register(modEventBus);
        ModMenus.MENUS.register(modEventBus);
        ModCreativeTabs.TABS.register(modEventBus);
        modContainer.registerConfig(ModConfig.Type.CLIENT, AiClientConfig.SPEC);

        modEventBus.addListener(this::onCommonSetup);
        modEventBus.addListener(this::onRegisterCapabilities);
        modEventBus.addListener(this::onModConfigLoaded);
        modEventBus.addListener(this::onModConfigReloaded);
        modEventBus.addListener(StationSyncPayloads::register);

        NeoForge.EVENT_BUS.register(new MaidEventHandler());
        NeoForge.EVENT_BUS.addListener(PatchouliGuideCompat::onPlayerLoggedIn);
        NeoForge.EVENT_BUS.addListener(this::onAddReloadListeners);
        NeoForge.EVENT_BUS.addListener(this::onLevelUnload);
        NeoForge.EVENT_BUS.addListener(this::onServerStopped);
        NeoForge.EVENT_BUS.addListener(this::onServerTickPost);

        LOGGER.info("Maid Dispatch Hub initialized.");
    }

    private void onRegisterCapabilities(RegisterCapabilitiesEvent event) {
        // 允许漏斗/机械手从休息站 2x2 任意格向食堂槽自动补粮（只进不出）
        event.registerBlock(
            Capabilities.ItemHandler.BLOCK,
            (level, pos, state, be, side) -> {
                if (state.getBlock() instanceof MaidRestStationBlock) {
                    BlockPos masterPos = MaidRestStationBlock.getMasterPos(pos, state);
                    if (level.getBlockEntity(masterPos) instanceof MaidRestStationBlockEntity master) {
                        return master.getExternalCanteenInputHandler();
                    }
                }
                return null;
            },
            ModBlocks.MAID_REST_STATION.get()
        );

        // 创造工作箱：注册只进不出的安全无限吸收 IItemHandler（供漏斗/管道/工作区使用）
        event.registerBlockEntity(
            Capabilities.ItemHandler.BLOCK,
            ModBlockEntities.CREATIVE_WORKBOX.get(),
            (be, side) -> be.getItemHandler()
        );
    }

    private void onModConfigLoaded(ModConfigEvent.Loading event) {
        if (event.getConfig().getSpec() == AiClientConfig.SPEC) {
            AiClientConfig.onConfigLoaded();
        }
    }

    private void onModConfigReloaded(ModConfigEvent.Reloading event) {
        if (event.getConfig().getSpec() == AiClientConfig.SPEC) {
            AiClientConfig.onConfigLoaded();
        }
    }

    private void onCommonSetup(FMLCommonSetupEvent event) {
        event.enqueueWork(() -> {
            // 1. 若装有机械动力，注册跑屏 / 显示板 / 辉光管显示源并按需释放内置预设安全屋蓝图（零 Mixin 软联动）
            CreateCompat.registerDisplaySource(ModBlocks.MAID_REST_STATION.get());
            CreateCompat.ensureBuiltinSchematicsExtracted();
            // 2. 若装有 Create: Biotech，向能工智人核心 API 注册全部指令与传感操作
            BiotechCompat.registerOperations();
            // 3. 若装有 Carry On，将多方块女仆休息站写入常驻黑名单防止抱坏
            CarryOnCompat.registerBlacklist();
            // 4. 若装有精妙背包，注册「快递升级」容器与跨维度背包快递软联动
            SophisticatedCompat.onCommonSetup();
            // 5. 若装有《女仆餐厅》，挂载大厨与侍者任务的精准订单检测软联动
            MaidRestaurantCompat.registerTasks();
            LOGGER.info("Maid Dispatch Hub common setup complete (create={}, create_biotech={}).",
                ModCompat.isCreateLoaded(), ModCompat.isBiotechLoaded());
        });
    }

    private void onAddReloadListeners(AddReloadListenerEvent event) {
        // 第三方车万女仆附属任务 JSON 扩展加载器
        event.addListener(new MaidBridgeTaskLoader());
        // 若装有 Create: Biotech，加载能工智人官方程序预设
        if (ModCompat.isBiotechLoaded()) {
            event.addListener(new ProgramPresetLoader());
        }
    }

    private void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel sl) {
            BiotechCompat.clearOptionsForLevel(sl.dimension().location());
            WorkspaceIndex.cancelScansForLevel(sl.dimension());
            ChunkMiningJob.cancelScansForLevel(sl.dimension());
            CreateCompat.cleanupSchematicsForLevel(sl);
        }
    }

    private void onServerStopped(ServerStoppedEvent event) {
        BiotechCompat.clearAllOptions();
        OrderTracker.clearAll();
        CreateCompat.clearAllSchematics();
        WorkspaceIndex.clearAllPendingScans();
        ChunkMiningJob.clearAllPendingScans();
        CraftingBridgeService.clearRecentFactoryOrders();
        com.lingsan1225.maiddispatch.maid.WirelessIORouter.clearRuntimeCaches();
        com.lingsan1225.maiddispatch.phone.PhoneSyncPayloads.clearServerRateLimits();
        BiotechCompat.clearAiBackups();
    }

    private void onServerTickPost(ServerTickEvent.Post event) {
        var server = event.getServer();
        // 1. 独立于能工智人单刻预算消费蓝图建造立项请求，根治单刻超时停机
        BiotechCompat.flushPendingSchematicBuilds(server);
        // 2. 分片异步推进女仆工作区静态无 BE 功能方块扫描 & 区块挖矿单层矿物扫描（零卡服）
        WorkspaceIndex.tickPendingScans(server);
        ChunkMiningJob.tickPendingOreScans(server);
        // 3. 每 20 tick（1秒）监测绑定能工智人运行态，报错停机时即时推送给主人
        if (ModCompat.isBiotechLoaded() && (server.getTickCount() % 20) == 0 && server.overworld() != null) {
            PhoneWishData.get(server.overworld()).tickMonitorComputers(server);
        }
    }
}
