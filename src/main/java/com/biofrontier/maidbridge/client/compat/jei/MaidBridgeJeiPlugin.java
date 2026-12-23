package com.biofrontier.maidbridge.client.compat.jei;

import com.biofrontier.maidbridge.BiocomputerMaidBridge;
import com.biofrontier.maidbridge.client.ProgravityPhoneScreen;
import com.biofrontier.maidbridge.phone.ProgravityPhoneItem;
import mezz.jei.api.IModPlugin;
import mezz.jei.api.JeiPlugin;
import mezz.jei.api.gui.handlers.IGhostIngredientHandler;
import mezz.jei.api.ingredients.ITypedIngredient;
import mezz.jei.api.registration.IGuiHandlerRegistration;
import net.minecraft.client.renderer.Rect2i;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLEnvironment;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * JEI 客户端软联动插件（位于 client 包，并带 Dist.CLIENT 保护）：
 * 支持直接从 JEI 物品列表拖拽任意物品（包括背包里已耗尽的物资、TACZ 各口径子弹、药水等完整组件物品）
 * 到 Progravity OS 左下角的「物品」幽灵附件槽，以及 Create 剪贴板「补给单 / 套组编辑」右侧纸页中！
 * 未安装 JEI 或在专用服务端运行时完全安全跳过，零硬依赖。
 */
@JeiPlugin
public final class MaidBridgeJeiPlugin implements IModPlugin {
    private static final ResourceLocation UID =
        ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "jei_plugin");

    @Override
    public ResourceLocation getPluginUid() {
        return UID;
    }

    @Override
    public void registerGuiHandlers(IGuiHandlerRegistration registration) {
        if (FMLEnvironment.dist == Dist.CLIENT) {
            ClientHooks.register(registration);
        }
    }

    private static final class ClientHooks {
        private static void register(IGuiHandlerRegistration registration) {
            registration.addGhostIngredientHandler(ProgravityPhoneScreen.class, new PhoneGhostHandler());
        }
    }

    private static final class PhoneGhostHandler implements IGhostIngredientHandler<ProgravityPhoneScreen> {
        @Override
        @SuppressWarnings("unchecked")
        public <I> List<Target<I>> getTargetsTyped(
            ProgravityPhoneScreen gui,
            ITypedIngredient<I> ingredient,
            boolean doStart
        ) {
            Optional<ItemStack> stackOpt = ingredient.getItemStack();
            if (stackOpt.isEmpty()) return List.of();
            ItemStack st = stackOpt.get();
            if (st.isEmpty() || st.getItem() instanceof ProgravityPhoneItem) return List.of();

            List<Target<I>> targets = new ArrayList<>();
            Target<ItemStack> itemSlotTarget = new Target<>() {
                @Override
                public Rect2i getArea() {
                    return gui.getItemGhostSlotArea();
                }

                @Override
                public void accept(ItemStack dropped) {
                    gui.setAttachedItemFromExternal(dropped);
                }
            };
            targets.add((Target<I>) itemSlotTarget);

            if (gui.isClipboardOpen()) {
                Target<ItemStack> clipboardTarget = new Target<>() {
                    @Override
                    public Rect2i getArea() {
                        return gui.getClipboardDropArea();
                    }

                    @Override
                    public void accept(ItemStack dropped) {
                        gui.addClipboardItemFromExternal(dropped);
                    }
                };
                targets.add((Target<I>) clipboardTarget);
            }

            return targets;
        }

        @Override
        public void onComplete() {
            // no-op
        }
    }
}
