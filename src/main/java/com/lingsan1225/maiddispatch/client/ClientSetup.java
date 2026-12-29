package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.compat.sophisticated.SophisticatedCompat;
import com.lingsan1225.maiddispatch.menu.StationSyncPayloads;
import com.lingsan1225.maiddispatch.registry.ModBlockEntities;
import com.lingsan1225.maiddispatch.registry.ModMenus;
import com.github.tartaricacid.touhoulittlemaid.client.gui.entity.maid.AbstractMaidContainerGui;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.EntityRenderersEvent;
import net.neoforged.neoforge.client.event.RegisterMenuScreensEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

@EventBusSubscriber(modid = BiocomputerMaidBridge.MOD_ID, value = Dist.CLIENT)
public final class ClientSetup {
    @Nullable
    private static BlockPos pendingReturnStationPos = null;
    private static boolean pendingReturnArmed = false;
    private static long pendingReturnSetTimeMs = 0L;
    private static int pendingNullTicks = 0;

    @Nullable
    private static Screen trackedMaidScreen = null;
    private static int trackedMaidEntityId = -1;
    private static boolean trackedMaidHomeMode = false;

    private ClientSetup() {}

    public static void markPendingStationReturn(BlockPos stationPos) {
        pendingReturnStationPos = stationPos != null ? stationPos.immutable() : null;
        pendingReturnArmed = false;
        pendingNullTicks = 0;
        pendingReturnSetTimeMs = System.currentTimeMillis();
    }

    @SubscribeEvent
    public static void onClientSetup(FMLClientSetupEvent event) {
        event.enqueueWork(SophisticatedCompat::onClientSetup);
        NeoForge.EVENT_BUS.addListener(ClientSetup::onClientTickPost);
        NeoForge.EVENT_BUS.addListener(ClientSetup::onClientLoggingOut);
    }

    private static void onClientLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        AiAssistantClient.clearClientSessionCache();
        PhoneClientHandlers.clearClientSessionCache();
        ProgravityPhoneScreen.clearClientSessionCache();
        pendingReturnStationPos = null;
        pendingReturnArmed = false;
        pendingNullTicks = 0;
        trackedMaidScreen = null;
        trackedMaidEntityId = -1;
    }

    @SubscribeEvent
    public static void onRegisterScreens(RegisterMenuScreensEvent event) {
        event.register(ModMenus.MAID_REST_STATION.get(), MaidRestStationScreen::new);
        event.register(ModMenus.PROGRAVITY_PHONE.get(), ProgravityPhoneScreen::new);
        event.register(ModMenus.FACTORY_CARD.get(), FactoryCardScreen::new);
    }

    @SubscribeEvent
    public static void onRegisterRenderers(EntityRenderersEvent.RegisterRenderers event) {
        event.registerBlockEntityRenderer(ModBlockEntities.MAID_REST_STATION.get(), MaidRestStationRenderer::new);
    }

    /**
     * 统一客户端帧末监听（零 Mixin）：
     * 1. 修复 #3：在车万女仆界面中切换 home 模式时，客户端同步后即时重建当前界面，使「受休息站调度」立即解锁；
     * 2. 修复 #7：从休息站「小队」页点击「背包」跳转到女仆界面后，当玩家按 ESC 关闭界面回到世界（连续 3 tick 为 null，
     *    避开 NeoForge 21.1.268 在 setScreen(null) 跳过 ScreenEvent.Opening 且不误伤女仆子页签切换），自动重开原休息站小队页。
     */
    private static void onClientTickPost(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            trackedMaidScreen = null;
            trackedMaidEntityId = -1;
            pendingReturnStationPos = null;
            pendingReturnArmed = false;
            pendingNullTicks = 0;
            return;
        }

        Screen cur = mc.screen;

        // ===== #7：ESC 关闭女仆界面后自动返回原休息站小队页 =====
        if (pendingReturnStationPos != null) {
            if (cur instanceof AbstractMaidContainerGui<?>) {
                pendingReturnArmed = true;
                pendingNullTicks = 0;
            } else if (!pendingReturnArmed) {
                if ((System.currentTimeMillis() - pendingReturnSetTimeMs) > 5000L) {
                    pendingReturnStationPos = null;
                    pendingNullTicks = 0;
                }
            } else if (cur == null) {
                // 连续 3 tick（约 0.15s）稳定回到世界画面，确认不是女仆界面内部切换子容器页签
                pendingNullTicks++;
                if (pendingNullTicks >= 3) {
                    BlockPos targetPos = pendingReturnStationPos;
                    pendingReturnStationPos = null;
                    pendingReturnArmed = false;
                    pendingNullTicks = 0;
                    if (mc.getConnection() != null) {
                        PacketDistributor.sendToServer(new StationSyncPayloads.StationActionPayload(
                            targetPos, StationSyncPayloads.Action.REOPEN_STATION, 0, "", ""
                        ));
                    }
                }
            } else if (cur instanceof MaidRestStationScreen) {
                pendingReturnStationPos = null;
                pendingReturnArmed = false;
                pendingNullTicks = 0;
            } else {
                // 女仆界面打开了内部子窗口（如 AI 聊天/设置页等），重置空窗计数等待返回
                pendingNullTicks = 0;
            }
        }

        // ===== #3：女仆界面切换 home 模式即时刷新任务解锁态 =====
        if (cur instanceof AbstractMaidContainerGui<?> maidGui) {
            EntityMaid maid = maidGui.getMenu() != null ? maidGui.getMenu().getMaid() : null;
            if (maid != null) {
                int id = maid.getId();
                boolean home = maid.isHomeModeEnable();
                if (trackedMaidScreen == maidGui && trackedMaidEntityId == id) {
                    if (home != trackedMaidHomeMode) {
                        trackedMaidHomeMode = home;
                        maidGui.init(mc, mc.getWindow().getGuiScaledWidth(), mc.getWindow().getGuiScaledHeight());
                    }
                } else {
                    trackedMaidScreen = maidGui;
                    trackedMaidEntityId = id;
                    trackedMaidHomeMode = home;
                }
                return;
            }
        }
        trackedMaidScreen = null;
        trackedMaidEntityId = -1;
    }
}
