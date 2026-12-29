package com.lingsan1225.maiddispatch.maid;

import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;

/**
 * 标准隙间标签共享定义（端侧安全，不引入客户端专用类）：
 * - 内部规范存储值固定沿用中文键（"" / "军械库" / "工具箱" / "玩家背包"），
 *   确保旧存档 IoTags / ArmoryIoTag、既有排队订单与能工智人脚本零迁移兼容；
 * - 客户端界面通过翻译键按当前语言展示本地化标准名（英文：Armory / Toolbox / Player Backpack），
 *   发往服务端前与路由匹配时对中英文标准名及常见别名双向归一为规范键；
 * - 自定义标签在任意语言下原样保留、不被误归一。
 */
public final class StandardIoTag {
    public static final String EMPTY = "";
    public static final String ARMORY = "军械库";
    public static final String TOOLBOX = "工具箱";
    public static final String PLAYER_BACKPACK = "玩家背包";

    public static final int MAX_TAG_LENGTH = 24;
    public static final List<String> PRESETS = List.of(EMPTY, ARMORY, TOOLBOX, PLAYER_BACKPACK);

    public static final String KEY_ARMORY = "gui.biocomputer_maid_bridge.io_tag.standard.armory";
    public static final String KEY_TOOLBOX = "gui.biocomputer_maid_bridge.io_tag.standard.toolbox";
    public static final String KEY_PLAYER_BACKPACK = "gui.biocomputer_maid_bridge.io_tag.standard.player_backpack";

    private StandardIoTag() {}

    /**
     * 将外部输入、订单标签或槽位标签归一为规范键（不强制 24 字符截断，以便兼容较长的自定义背包名称匹配）。
     */
    public static String normalize(@Nullable String raw) {
        if (raw == null) return EMPTY;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return EMPTY;
        if (ARMORY.equals(trimmed)) return ARMORY;
        if (TOOLBOX.equals(trimmed)) return TOOLBOX;
        if (PLAYER_BACKPACK.equals(trimmed)) return PLAYER_BACKPACK;

        String lower = trimmed.toLowerCase(Locale.ROOT);
        String collapsed = lower.replace('_', ' ').replace('-', ' ').replaceAll("\\s+", " ");
        if ("armory".equals(collapsed) || "armory tag".equals(collapsed)) {
            return ARMORY;
        }
        if ("toolbox".equals(collapsed) || "tool box".equals(collapsed)) {
            return TOOLBOX;
        }
        if ("player backpack".equals(collapsed) || "playerbackpack".equals(lower)) {
            return PLAYER_BACKPACK;
        }
        return trimmed;
    }

    /**
     * 服务端存储与界面发包前的规范化：先做标准别名归一，再按 24 字符上限截断自定义标签。
     */
    public static String normalizeForStorage(@Nullable String raw) {
        String normalized = normalize(raw);
        if (normalized.length() > MAX_TAG_LENGTH) {
            return normalized.substring(0, MAX_TAG_LENGTH);
        }
        return normalized;
    }

    public static boolean isStandard(@Nullable String raw) {
        String norm = normalize(raw);
        return ARMORY.equals(norm) || TOOLBOX.equals(norm) || PLAYER_BACKPACK.equals(norm);
    }

    public static boolean isPreset(@Nullable String raw) {
        String norm = normalize(raw);
        return norm.isEmpty() || isStandard(norm);
    }

    @Nullable
    public static String translationKey(@Nullable String storedTag) {
        String norm = normalize(storedTag);
        return switch (norm) {
            case ARMORY -> KEY_ARMORY;
            case TOOLBOX -> KEY_TOOLBOX;
            case PLAYER_BACKPACK -> KEY_PLAYER_BACKPACK;
            default -> null;
        };
    }

    /**
     * 将存储标签转换为当前语言的显示组件；标准标签走翻译键，留空返回空组件，自定义标签原样返回。
     */
    public static Component displayComponent(@Nullable String storedTag) {
        String norm = normalize(storedTag);
        if (norm.isEmpty()) return Component.empty();
        String key = translationKey(norm);
        return key != null ? Component.translatable(key) : Component.literal(norm);
    }

    /**
     * 将存储标签转换为当前语言的显示字符串；标准标签走翻译键，留空返回空串，自定义标签原样返回。
     */
    public static String displayLabel(@Nullable String storedTag) {
        String norm = normalize(storedTag);
        if (norm.isEmpty()) return EMPTY;
        String key = translationKey(norm);
        return key != null ? Component.translatable(key).getString() : norm;
    }
}
