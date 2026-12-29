package com.lingsan1225.maiddispatch.compat;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;

/**
 * Patchouli 图文指导书软兼容（零 Patchouli 编译依赖）。
 * <p>
 * 仅在安装 {@code patchouli} 时生效：玩家首次进入世界自动发放 1 本
 * {@code biocomputer_maid_bridge:maid_bridge_guide} 指导书，并记录在持久 NBT 中避免重复发放。
 */
public final class PatchouliGuideCompat {
    public static final ResourceLocation GUIDE_BOOK_ID =
        ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "maid_bridge_guide");

    private static final ResourceLocation PATCHOULI_ITEM_ID =
        ResourceLocation.fromNamespaceAndPath("patchouli", "guide_book");
    private static final ResourceLocation PATCHOULI_BOOK_COMPONENT_ID =
        ResourceLocation.fromNamespaceAndPath("patchouli", "book");
    private static final String GIVEN_TAG = "biocomputer_maid_bridge_guide_given";

    private PatchouliGuideCompat() {}

    public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (!ModCompat.isPatchouliLoaded()) {
            return;
        }
        if (!(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        CompoundTag root = player.getPersistentData();
        CompoundTag persisted = root.getCompound(Player.PERSISTED_NBT_TAG);
        if (persisted.getBoolean(GIVEN_TAG) || root.getBoolean(GIVEN_TAG)) {
            return;
        }

        ItemStack book = createGuideBookStack();
        if (book.isEmpty()) {
            return;
        }

        persisted.putBoolean(GIVEN_TAG, true);
        root.put(Player.PERSISTED_NBT_TAG, persisted);

        if (!player.getInventory().add(book)) {
            player.drop(book, false);
        }
    }

    @SuppressWarnings("unchecked")
    public static ItemStack createGuideBookStack() {
        if (!ModCompat.isPatchouliLoaded()) {
            return ItemStack.EMPTY;
        }
        Item item = BuiltInRegistries.ITEM.getOptional(PATCHOULI_ITEM_ID).orElse(null);
        if (item == null) {
            return ItemStack.EMPTY;
        }
        DataComponentType<?> rawType =
            BuiltInRegistries.DATA_COMPONENT_TYPE.getOptional(PATCHOULI_BOOK_COMPONENT_ID).orElse(null);
        if (rawType == null) {
            return ItemStack.EMPTY;
        }
        try {
            DataComponentType<ResourceLocation> bookComponent = (DataComponentType<ResourceLocation>) rawType;
            ItemStack stack = new ItemStack(item);
            stack.set(bookComponent, GUIDE_BOOK_ID);
            return stack;
        } catch (ClassCastException ex) {
            BiocomputerMaidBridge.LOGGER.warn("Failed to set patchouli:book component on guide book", ex);
            return ItemStack.EMPTY;
        }
    }
}
