package com.lingsan1225.maiddispatch.client.compat.sophisticated;

import com.lingsan1225.maiddispatch.compat.sophisticated.CourierUpgradeContainer;
import net.p3pp3rf1y.sophisticatedcore.client.gui.UpgradeGuiManager;

/**
 * 精妙背包软联动客户端注册实现（注册「快递升级」侧边标签页，仅在 Dist.CLIENT 下加载）。
 */
public final class SophisticatedClientCompatImpl {
    private SophisticatedClientCompatImpl() {}

    public static void onClientSetup() {
        UpgradeGuiManager.registerTab(CourierUpgradeContainer.TYPE, CourierUpgradeTab::new);
    }
}
