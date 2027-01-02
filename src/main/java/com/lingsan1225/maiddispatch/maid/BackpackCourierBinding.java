package com.lingsan1225.maiddispatch.maid;

import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * 车万女仆「隙间（ItemWirelessIO）」上的精妙背包跨维度快递绑定数据。
 * 本类仅依赖原版 DataComponents.CUSTOM_DATA，不引用任何 Sophisticated Backpacks 类，
 * 可在未安装精妙背包时安全加载。
 */
public record BackpackCourierBinding(
    UUID backpackUuid,
    String backpackName,
    @Nullable UUID ownerUuid,
    String ownerName,
    String backpackItemId,
    int inventorySlots,
    int upgradeSlots
) {
    public static final String ROOT_KEY = "MaidBridgeCourierBackpack";
    /** 未命名精妙背包 ASCII 规范标签 token（展示层按客户端语言翻译） */
    public static final String DEFAULT_BACKPACK_LABEL_TOKEN = "@sophisticated_backpack";

    public static void bind(
        ItemStack ioStack,
        UUID backpackUuid,
        String backpackName,
        @Nullable UUID ownerUuid,
        String ownerName,
        String backpackItemId,
        int inventorySlots,
        int upgradeSlots
    ) {
        if (ioStack.isEmpty() || backpackUuid == null) return;
        CompoundTag root = ioStack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag();
        root.remove(WirelessIORouter.BLOCK_BINDING_META_KEY);
        CompoundTag sub = new CompoundTag();
        sub.putUUID("BackpackUuid", backpackUuid);
        String safeName = com.lingsan1225.maiddispatch.phone.PhoneSyncPayloads.truncateForPacket(
            backpackName == null ? "" : backpackName.trim(), 64
        );
        sub.putString("BackpackName", safeName);
        if (ownerUuid != null) {
            sub.putUUID("OwnerUuid", ownerUuid);
        }
        sub.putString("OwnerName", ownerName == null ? "" : ownerName);
        sub.putString("BackpackItemId", backpackItemId == null ? "" : backpackItemId);
        sub.putInt("InventorySlots", Math.max(9, inventorySlots));
        sub.putInt("UpgradeSlots", Math.max(1, upgradeSlots));
        root.put(ROOT_KEY, sub);
        ioStack.set(DataComponents.CUSTOM_DATA, CustomData.of(root));
    }

    public static void unbind(ItemStack ioStack) {
        if (ioStack.isEmpty()) return;
        CustomData cd = ioStack.get(DataComponents.CUSTOM_DATA);
        if (cd == null) return;
        CompoundTag root = cd.copyTag();
        if (!root.contains(ROOT_KEY)) return;
        root.remove(ROOT_KEY);
        if (root.isEmpty()) {
            ioStack.remove(DataComponents.CUSTOM_DATA);
        } else {
            ioStack.set(DataComponents.CUSTOM_DATA, CustomData.of(root));
        }
    }

    @Nullable
    public static BackpackCourierBinding get(ItemStack ioStack) {
        if (ioStack.isEmpty()) return null;
        CustomData cd = ioStack.get(DataComponents.CUSTOM_DATA);
        if (cd == null) return null;
        CompoundTag root = cd.copyTag();
        if (!root.contains(ROOT_KEY, CompoundTag.TAG_COMPOUND)) return null;
        CompoundTag sub = root.getCompound(ROOT_KEY);
        if (!sub.hasUUID("BackpackUuid")) return null;
        UUID bpUuid = sub.getUUID("BackpackUuid");
        UUID ownerUuid = sub.hasUUID("OwnerUuid") ? sub.getUUID("OwnerUuid") : null;
        return new BackpackCourierBinding(
            bpUuid,
            sub.getString("BackpackName"),
            ownerUuid,
            sub.getString("OwnerName"),
            sub.getString("BackpackItemId"),
            Math.max(9, sub.getInt("InventorySlots")),
            Math.max(1, sub.getInt("UpgradeSlots"))
        );
    }

    public static boolean isBoundToBackpack(ItemStack ioStack) {
        return get(ioStack) != null;
    }

    public String displayBackpackLabel() {
        return (backpackName == null || backpackName.isBlank()) ? DEFAULT_BACKPACK_LABEL_TOKEN : backpackName;
    }

    public Component displayBackpackComponent() {
        return (backpackName == null || backpackName.isBlank())
            ? Component.translatable("message.biocomputer_maid_bridge.courier.default_backpack_name")
            : Component.literal(backpackName);
    }

    /**
     * 将存储/同步的背包隙间标签转换为本地化展示组件：
     * - 空值或 {@link #DEFAULT_BACKPACK_LABEL_TOKEN} 映射为默认背包名称翻译键；
     * - 其余标签交由 {@link StandardIoTag#displayComponent(String)} 处理标准隙间标签或原样保留。
     */
    public static Component displayLabelComponent(@Nullable String rawLabel) {
        if (rawLabel == null || rawLabel.isBlank() || DEFAULT_BACKPACK_LABEL_TOKEN.equals(rawLabel.trim())) {
            return Component.translatable("message.biocomputer_maid_bridge.courier.default_backpack_name");
        }
        return StandardIoTag.displayComponent(rawLabel);
    }
}
