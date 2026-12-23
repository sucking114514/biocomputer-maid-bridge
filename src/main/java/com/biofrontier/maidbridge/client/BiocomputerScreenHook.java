package com.biofrontier.maidbridge.client;

import com.biofrontier.maidbridge.BiocomputerMaidBridge;
import com.nobodiiiii.createbiotech.content.biocomputing.client.ComputerScratchScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ScreenEvent;

/**
 * 零 Mixin 挂接 Create: Biotech 的能工智人编程界面：
 * 将「预设库」按钮精准放置在「创造能工智人」顶部深棕色标题栏内部右侧，醒目且彻底避开 JEI。
 */
@EventBusSubscriber(modid = BiocomputerMaidBridge.MOD_ID, value = Dist.CLIENT)
public final class BiocomputerScreenHook {
    private BiocomputerScreenHook() {}

    @SubscribeEvent
    public static void onScreenInitPost(ScreenEvent.Init.Post event) {
        if (!(event.getScreen() instanceof ComputerScratchScreen screen)) return;
        int btnW = 54;
        int btnH = 14;
        // 精准贴合「创造能工智人」主窗口右上角标题栏内侧（绝不与右侧 JEI 物品栏重叠）
        int guiRight = screen.getGuiLeft() + screen.getXSize();
        int x = Math.max(screen.getGuiLeft() + 80, guiRight - btnW - 8);
        int y = Math.max(4, screen.getGuiTop() + 4);
        Button presetBtn = Button.builder(
            Component.translatable("gui.biocomputer_maid_bridge.preset_btn"),
            b -> Minecraft.getInstance().setScreen(new ProgramPresetScreen(screen, screen.getMenu()))
        ).bounds(x, y, btnW, btnH).build();
        event.addListener(presetBtn);
    }
}
