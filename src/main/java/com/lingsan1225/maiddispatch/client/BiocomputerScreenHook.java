package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.lingsan1225.maiddispatch.compat.biotech.BiotechClientCompat;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ScreenEvent;

/**
 * 零 Mixin 挂接 Create: Biotech 的能工智人编程界面（完全软依赖隔离，未安装 Create: Biotech 时不触碰任何能工智人类）：
 * 将「预设库」按钮精准放置在「创造能工智人」顶部深棕色标题栏内部右侧，醒目且彻底避开 JEI。
 */
@EventBusSubscriber(modid = BiocomputerMaidBridge.MOD_ID, value = Dist.CLIENT)
public final class BiocomputerScreenHook {
    private BiocomputerScreenHook() {}

    @SubscribeEvent
    public static void onScreenInitPost(ScreenEvent.Init.Post event) {
        if (!ModCompat.isBiotechLoaded()) return;
        BiotechClientCompat.handleScreenInitPost(event);
    }
}
