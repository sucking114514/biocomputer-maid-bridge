package com.lingsan1225.maiddispatch.block;

import net.minecraft.util.StringRepresentable;

/**
 * 休息站派单策略：轮询 / 玩家指定顺序 / 随机。
 */
public enum DispatchPolicy implements StringRepresentable {
    ROUND_ROBIN("round_robin"),
    PRIORITY_ORDER("priority_order"),
    RANDOM("random");

    private final String serializedName;

    DispatchPolicy(String serializedName) {
        this.serializedName = serializedName;
    }

    @Override
    public String getSerializedName() {
        return serializedName;
    }

    public DispatchPolicy next() {
        DispatchPolicy[] vals = values();
        return vals[(ordinal() + 1) % vals.length];
    }

    public static DispatchPolicy byName(String name) {
        for (DispatchPolicy p : values()) {
            if (p.serializedName.equalsIgnoreCase(name)) return p;
        }
        return ROUND_ROBIN;
    }
}
