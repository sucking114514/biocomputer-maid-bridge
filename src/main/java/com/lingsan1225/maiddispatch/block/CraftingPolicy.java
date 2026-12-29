package com.lingsan1225.maiddispatch.block;

import net.minecraft.util.StringRepresentable;

/**
 * 休息站缺料自动合成策略（v2.1 Phase 2）：
 * - OFF：关闭自动合成，沿用缺料等待与告警；
 * - FACTORY_FIRST：优先使用可供女仆使用的工厂（Create 6.0 库存网/工厂仪表 + 多方块工厂标记卡），
 *   无产线或工厂不可用时按站内开关决定是否回退工作台手搓；
 * - HANDCRAFT_FIRST：优先在工作台 1~2 层递归手搓，原版工作台无法合成的再交由工厂生产。
 */
public enum CraftingPolicy implements StringRepresentable {
    OFF("off"),
    FACTORY_FIRST("factory_first"),
    HANDCRAFT_FIRST("handcraft_first");

    private final String serializedName;

    CraftingPolicy(String serializedName) {
        this.serializedName = serializedName;
    }

    @Override
    public String getSerializedName() {
        return serializedName;
    }

    public CraftingPolicy next() {
        CraftingPolicy[] vals = values();
        return vals[(ordinal() + 1) % vals.length];
    }

    public static CraftingPolicy byName(String name) {
        for (CraftingPolicy p : values()) {
            if (p.serializedName.equalsIgnoreCase(name)) return p;
        }
        return OFF;
    }
}
