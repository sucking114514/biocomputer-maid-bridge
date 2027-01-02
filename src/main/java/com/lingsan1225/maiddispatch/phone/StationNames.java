package com.lingsan1225.maiddispatch.phone;

import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;

/**
 * 女仆休息站名称共享工具（端侧安全，不引入客户端专用类）：
 * - 持久化、站点注册匹配、手机联系人 NBT、AI 上下文与数据包/预设 JSON 均固定保留规范默认值
 *   {@link #DEFAULT_STATION_NAME}（"默认休息站"），确保既有存档零迁移兼容；
 * - 所有面向玩家的展示边界统一通过 {@link #displayComponent(String)} / {@link #displayString(String)}
 *   将规范默认值映射为可翻译键 {@link #DEFAULT_NAME_KEY}，玩家自定义站名原样保留。
 */
public final class StationNames {
    public static final String DEFAULT_STATION_NAME = "默认休息站";
    public static final String DEFAULT_NAME_KEY = "station.biocomputer_maid_bridge.default_name";

    private StationNames() {}

    public static boolean isDefaultName(@Nullable String name) {
        return name == null || name.isBlank() || DEFAULT_STATION_NAME.equals(name.trim());
    }

    public static Component displayComponent(@Nullable String name) {
        if (isDefaultName(name)) {
            return Component.translatable(DEFAULT_NAME_KEY);
        }
        return Component.literal(name.trim());
    }

    public static String displayString(@Nullable String name) {
        return displayComponent(name).getString();
    }

    /**
     * 将客户端站名输入框的展示文本转换回发送给服务端的规范输入：
     * 若为空、等于规范默认值或等于当前客户端语言的默认展示文本，则返回空串由服务端归一化为 {@link #DEFAULT_STATION_NAME}；
     * 否则保留玩家自定义的站名文本。
     */
    public static String toCanonicalInput(@Nullable String displayInput) {
        if (displayInput == null) {
            return "";
        }
        String trimmed = displayInput.trim();
        if (trimmed.isEmpty() || DEFAULT_STATION_NAME.equals(trimmed)) {
            return "";
        }
        String localizedDefault = displayString(DEFAULT_STATION_NAME).trim();
        if (trimmed.equals(localizedDefault)) {
            return "";
        }
        return trimmed;
    }
}
