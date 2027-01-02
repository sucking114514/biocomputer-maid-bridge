package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.maid.BackpackCourierBinding;
import com.github.tartaricacid.touhoulittlemaid.item.ItemWirelessIO;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.ItemTooltipEvent;

/**
 * 为已绑定精妙背包快递升级的「隙间」追加清晰的 Tooltip 说明。
 */
@EventBusSubscriber(modid = BiocomputerMaidBridge.MOD_ID, value = Dist.CLIENT)
public final class CourierTooltipHandler {
    private CourierTooltipHandler() {}

    @SubscribeEvent
    public static void onItemTooltip(ItemTooltipEvent event) {
        ItemStack stack = event.getItemStack();
        if (stack.isEmpty() || !(stack.getItem() instanceof ItemWirelessIO)) return;
        BackpackCourierBinding binding = BackpackCourierBinding.get(stack);
        if (binding == null) return;

        Component targetComp = binding.displayBackpackComponent().copy();
        if (binding.ownerName() != null && !binding.ownerName().isBlank()) {
            targetComp = Component.empty().append(targetComp).append(Component.literal(" (" + binding.ownerName() + ")"));
        }
        event.getToolTip().add(
            Component.translatable(
                "tooltip.biocomputer_maid_bridge.wireless_io.courier_bound",
                targetComp
            ).withStyle(ChatFormatting.AQUA)
        );
        event.getToolTip().add(
            Component.translatable("tooltip.biocomputer_maid_bridge.wireless_io.courier_hint")
                .withStyle(ChatFormatting.GRAY)
        );
    }
}
