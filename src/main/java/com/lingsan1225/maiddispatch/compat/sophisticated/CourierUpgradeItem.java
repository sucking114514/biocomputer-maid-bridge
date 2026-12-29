package com.lingsan1225.maiddispatch.compat.sophisticated;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.p3pp3rf1y.sophisticatedbackpacks.backpack.wrapper.IBackpackWrapper;
import net.p3pp3rf1y.sophisticatedcore.api.IStorageWrapper;
import net.p3pp3rf1y.sophisticatedcore.upgrades.IUpgradeCountLimitConfig;
import net.p3pp3rf1y.sophisticatedcore.upgrades.UpgradeGroup;
import net.p3pp3rf1y.sophisticatedcore.upgrades.UpgradeItemBase;
import net.p3pp3rf1y.sophisticatedcore.upgrades.UpgradeType;

import java.util.List;

/**
 * 精妙背包「快递升级（Courier Upgrade）」芯片：
 * 插进精妙背包升级槽后，可在侧边升级页将车万女仆「隙间」绑定到本背包的全局 UUID，
 * 令女仆休息站支持跨维度直接向本背包空投补货或收取战利品。
 */
public class CourierUpgradeItem extends UpgradeItemBase<CourierUpgradeWrapper> {
    public static final UpgradeType<CourierUpgradeWrapper> TYPE = new UpgradeType<>(CourierUpgradeWrapper::new);
    public static final UpgradeGroup GROUP = new UpgradeGroup(
        BiocomputerMaidBridge.MOD_ID + ":courier_upgrade",
        "item.biocomputer_maid_bridge.courier_upgrade"
    );

    private static final IUpgradeCountLimitConfig SINGLE_PER_STORAGE = new IUpgradeCountLimitConfig() {
        @Override
        public int getMaxUpgradesPerStorage(String storageType, ResourceLocation upgradeName) {
            return 1;
        }

        @Override
        public int getMaxUpgradesInGroupPerStorage(String storageType, UpgradeGroup upgradeGroup) {
            return 1;
        }
    };

    public CourierUpgradeItem() {
        super(SINGLE_PER_STORAGE);
    }

    @Override
    public UpgradeType<CourierUpgradeWrapper> getType() {
        return TYPE;
    }

    @Override
    public UpgradeGroup getUpgradeGroup() {
        return GROUP;
    }

    @Override
    public boolean isCompatibleWith(IStorageWrapper storageWrapper) {
        return storageWrapper instanceof IBackpackWrapper;
    }

    @Override
    public List<UpgradeConflictDefinition> getUpgradeConflicts() {
        return List.of();
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> tooltipComponents, TooltipFlag tooltipFlag) {
        super.appendHoverText(stack, context, tooltipComponents, tooltipFlag);
        tooltipComponents.add(Component.translatable("tooltip.biocomputer_maid_bridge.courier_upgrade.line1").withStyle(ChatFormatting.AQUA));
        tooltipComponents.add(Component.translatable("tooltip.biocomputer_maid_bridge.courier_upgrade.line2").withStyle(ChatFormatting.GRAY));
    }
}
