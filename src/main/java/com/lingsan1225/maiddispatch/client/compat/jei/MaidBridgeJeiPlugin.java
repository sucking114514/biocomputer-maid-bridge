package com.lingsan1225.maiddispatch.client.compat.jei;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.client.FactoryCardScreen;
import com.lingsan1225.maiddispatch.client.MaidRestStationScreen;
import com.lingsan1225.maiddispatch.client.ProgravityPhoneScreen;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem;
import com.lingsan1225.maiddispatch.maid.CombatSupportService;
import com.lingsan1225.maiddispatch.menu.FactoryCardMenu;
import com.lingsan1225.maiddispatch.phone.ProgravityPhoneItem;
import mezz.jei.api.IModPlugin;
import mezz.jei.api.JeiPlugin;
import mezz.jei.api.gui.handlers.IGhostIngredientHandler;
import mezz.jei.api.gui.ingredient.IRecipeSlotView;
import mezz.jei.api.gui.ingredient.IRecipeSlotsView;
import mezz.jei.api.ingredients.ITypedIngredient;
import mezz.jei.api.recipe.RecipeIngredientRole;
import mezz.jei.api.recipe.transfer.IRecipeTransferError;
import mezz.jei.api.recipe.transfer.IUniversalRecipeTransferHandler;
import mezz.jei.api.registration.IGuiHandlerRegistration;
import mezz.jei.api.registration.IRecipeTransferRegistration;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Rect2i;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLEnvironment;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * JEI 客户端软联动插件（位于 client 包，并带 Dist.CLIENT 保护）：
 * 1. Progravity OS 手机物品槽与补给单幽灵拖拽；
 * 2. 女仆休息站支援配装幽灵槽与防误存 9 格幽灵过滤槽拖拽；
 * 3. 工厂标记卡剪贴板 GUI：
 *    - 通用配方转移（点击 JEI 任意原版/机械动力/模组配方的「+」直接导入底部「合成配方」栏）；
 *    - 幽灵拖拽（直接从 JEI 拖物品到上方 A~Z 原料/产物槽位）。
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
            ClientHooks.registerGui(registration);
        }
    }

    @Override
    public void registerRecipeTransferHandlers(IRecipeTransferRegistration registration) {
        if (FMLEnvironment.dist == Dist.CLIENT) {
            ClientHooks.registerTransfer(registration);
        }
    }

    private static final class ClientHooks {
        private static void registerGui(IGuiHandlerRegistration registration) {
            registration.addGhostIngredientHandler(ProgravityPhoneScreen.class, new PhoneGhostHandler());
            registration.addGhostIngredientHandler(MaidRestStationScreen.class, new StationArmoryGhostHandler());
            registration.addGhostIngredientHandler(FactoryCardScreen.class, new FactoryCardGhostHandler());
        }

        private static void registerTransfer(IRecipeTransferRegistration registration) {
            registration.addUniversalRecipeTransferHandler(new FactoryCardRecipeTransferHandler());
        }
    }

    /**
     * 工厂标记卡通用 JEI 配方导入处理器：
     * 兼容原版与所有模组配方（包括机械动力搅拌/压片/动力合成/装配等），点「+」即可将完整原料与产物数量导入底栏「合成配方」。
     */
    private static final class FactoryCardRecipeTransferHandler implements IUniversalRecipeTransferHandler<FactoryCardMenu> {
        @Override
        public Class<? extends FactoryCardMenu> getContainerClass() {
            return FactoryCardMenu.class;
        }

        @Override
        public Optional<MenuType<FactoryCardMenu>> getMenuType() {
            return Optional.of(com.lingsan1225.maiddispatch.registry.ModMenus.FACTORY_CARD.get());
        }

        @Override
        @Nullable
        public IRecipeTransferError transferRecipe(
            FactoryCardMenu container,
            Object recipe,
            IRecipeSlotsView recipeSlots,
            Player player,
            boolean maxTransfer,
            boolean doTransfer
        ) {
            if (!doTransfer) {
                return null;
            }

            List<FactoryContractCardItem.FormulaEntry> inputs = collectMergedRoleItems(recipeSlots, RecipeIngredientRole.INPUT);
            List<FactoryContractCardItem.FormulaEntry> outputs = collectMergedRoleItems(recipeSlots, RecipeIngredientRole.OUTPUT);
            if (inputs.isEmpty() && outputs.isEmpty()) {
                return null;
            }

            // 注意：点 JEI 配方的「+」时当前顶层屏幕是 JEI 的 RecipesGui，而非 FactoryCardScreen！
            // 因此直接通过 container 读写玩家手持卡片 NBT 并立刻同步服务端，JEI 关窗切回剪贴板时 init() 会自动展示。
            ItemStack card = container.getCardStack(player);
            if (!card.isEmpty() && player.level() != null) {
                FactoryContractCardItem.ContractSpec cur = FactoryContractCardItem.readSpec(card, player.level().registryAccess());
                FactoryContractCardItem.ContractSpec updated = new FactoryContractCardItem.ContractSpec(
                    cur.dimension(),
                    cur.inputPorts(),
                    cur.outputPorts(),
                    inputs,
                    outputs,
                    cur.networkId(),
                    cur.frogAddress(),
                    cur.label()
                );
                net.minecraft.nbt.CompoundTag root = FactoryContractCardItem.toRootTag(updated, player.level().registryAccess());
                FactoryContractCardItem.writeRawRootTag(card, root);
                net.neoforged.neoforge.network.PacketDistributor.sendToServer(
                    new com.lingsan1225.maiddispatch.menu.StationSyncPayloads.FactoryCardUpdateSpecPayload(
                        container.getHand() == net.minecraft.world.InteractionHand.OFF_HAND ? 1 : 0,
                        root
                    )
                );
                player.playNotifySound(net.minecraft.sounds.SoundEvents.UI_BUTTON_CLICK.value(),
                    net.minecraft.sounds.SoundSource.PLAYERS, 0.5F, 1.25F);
            }
            if (Minecraft.getInstance().screen instanceof FactoryCardScreen screen) {
                screen.reloadFromCard();
            }
            return null;
        }

        private static List<FactoryContractCardItem.FormulaEntry> collectMergedRoleItems(
            IRecipeSlotsView slotsView,
            RecipeIngredientRole role
        ) {
            Map<String, ItemStack> templateByKey = new LinkedHashMap<>();
            Map<String, Integer> countByKey = new LinkedHashMap<>();

            for (IRecipeSlotView slot : slotsView.getSlotViews(role)) {
                Optional<ItemStack> shown = slot.getDisplayedItemStack();
                if (shown.isEmpty()) {
                    shown = slot.getItemStacks().findFirst();
                }
                if (shown.isEmpty() || shown.get().isEmpty()) continue;
                ItemStack st = shown.get();
                String key = st.getItem().toString() + "#" + st.getComponentsPatch().hashCode();
                templateByKey.putIfAbsent(key, st.copyWithCount(1));
                countByKey.merge(key, Math.max(1, st.getCount()), Integer::sum);
            }

            List<FactoryContractCardItem.FormulaEntry> out = new ArrayList<>();
            for (Map.Entry<String, ItemStack> e : templateByKey.entrySet()) {
                out.add(new FactoryContractCardItem.FormulaEntry(e.getValue(), countByKey.getOrDefault(e.getKey(), 1)));
            }
            return out;
        }
    }

    private static final class FactoryCardGhostHandler implements IGhostIngredientHandler<FactoryCardScreen> {
        @Override
        @SuppressWarnings("unchecked")
        public <I> List<Target<I>> getTargetsTyped(
            FactoryCardScreen gui,
            ITypedIngredient<I> ingredient,
            boolean doStart
        ) {
            Optional<ItemStack> stackOpt = ingredient.getItemStack();
            if (stackOpt.isEmpty() || stackOpt.get().isEmpty()) return List.of();
            ItemStack st = stackOpt.get();
            if (st.getItem() instanceof FactoryContractCardItem) return List.of();

            List<Target<I>> targets = new ArrayList<>();
            for (FactoryCardScreen.GhostSlotTarget slot : gui.getVisibleGhostSlots()) {
                Target<ItemStack> t = new Target<>() {
                    @Override
                    public Rect2i getArea() {
                        return slot.area();
                    }

                    @Override
                    public void accept(ItemStack dropped) {
                        gui.setSlotFromExternal(slot.isOutput(), slot.portIndex(), slot.itemIndex(), dropped, Math.max(1, dropped.getCount()));
                    }
                };
                targets.add((Target<I>) t);
            }
            return targets;
        }

        @Override
        public void onComplete() {}
    }

    private static final class StationArmoryGhostHandler implements IGhostIngredientHandler<MaidRestStationScreen> {
        @Override
        @SuppressWarnings("unchecked")
        public <I> List<Target<I>> getTargetsTyped(
            MaidRestStationScreen gui,
            ITypedIngredient<I> ingredient,
            boolean doStart
        ) {
            boolean isArmory = gui.isWarpSupportTabActive();
            boolean isFilter = gui.isFilterTabActive();
            if (!isArmory && !isFilter) return List.of();
            Optional<ItemStack> stackOpt = ingredient.getItemStack();
            if (stackOpt.isEmpty() || stackOpt.get().isEmpty()) return List.of();

            List<Target<I>> targets = new ArrayList<>();
            if (isArmory) {
                ItemStack dragged = stackOpt.get();
                String mode = gui.getCurrentSupportMode();
                for (int i = 0; i < CombatSupportService.TEMPLATE_SLOT_COUNT; i++) {
                    if (!CombatSupportService.validateTemplateSlot(i, mode, dragged).valid()) continue;
                    final int slotIdx = i;
                    Target<ItemStack> t = new Target<>() {
                        @Override
                        public Rect2i getArea() {
                            return gui.getArmoryTemplateArea(slotIdx);
                        }

                        @Override
                        public void accept(ItemStack dropped) {
                            gui.setArmoryTemplateFromExternal(slotIdx, dropped);
                        }
                    };
                    targets.add((Target<I>) t);
                }
            }
            if (isFilter) {
                for (int i = 0; i < MaidRestStationBlockEntity.FILTER_SLOT_COUNT; i++) {
                    final int slotIdx = i;
                    Target<ItemStack> t = new Target<>() {
                        @Override
                        public Rect2i getArea() {
                            return gui.getFilterTemplateArea(slotIdx);
                        }

                        @Override
                        public void accept(ItemStack dropped) {
                            gui.setFilterTemplateFromExternal(slotIdx, dropped);
                        }
                    };
                    targets.add((Target<I>) t);
                }
            }
            return targets;
        }

        @Override
        public void onComplete() {}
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
