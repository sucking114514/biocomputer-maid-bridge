package com.lingsan1225.maiddispatch.item;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.item.TooltipFlag;

import java.util.List;

/**
 * 休息站「隙间跃迁升级（Warp Dispatch Upgrade）」：
 * 插入女仆休息站「跃迁支援」页签升级槽后，解锁：
 * 1. 跨维度 / 超远距（>80 格或隔未加载区块）隙间跃迁部署与跨维仓储/返航；
 * 2. Progravity OS 许愿终端开关式「女仆支援（军械库武装空降）」。
 */
public class WarpDispatchUpgradeItem extends Item {
    public WarpDispatchUpgradeItem(Properties properties) {
        super(properties.stacksTo(1).rarity(Rarity.RARE));
    }

    @Override
    public boolean isFoil(ItemStack stack) {
        return true;
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
        tooltip.add(Component.translatable("tooltip.biocomputer_maid_bridge.warp_upgrade.line1").withStyle(ChatFormatting.LIGHT_PURPLE));
        tooltip.add(Component.translatable("tooltip.biocomputer_maid_bridge.warp_upgrade.line2").withStyle(ChatFormatting.GRAY));
        tooltip.add(Component.translatable("tooltip.biocomputer_maid_bridge.warp_upgrade.line3").withStyle(ChatFormatting.AQUA));
    }
}
