package com.lingsan1225.maiddispatch.block;

import net.minecraft.util.StringRepresentable;

/**
 * 休息站告警状态，驱动方块状态灯光、红石比较器信号、布谷鸟时钟音效与 Create 跑屏文本。
 */
public enum AlertState implements StringRepresentable {
    NONE("none", 0),
    FULL("full", 8),
    MISSING_SUPPLY("missing_supply", 12),
    UNREACHABLE("unreachable", 15);

    private final String serializedName;
    private final int comparatorSignal;

    AlertState(String serializedName, int comparatorSignal) {
        this.serializedName = serializedName;
        this.comparatorSignal = comparatorSignal;
    }

    @Override
    public String getSerializedName() {
        return serializedName;
    }

    public int comparatorSignal() {
        return comparatorSignal;
    }

    public boolean isAlerting() {
        return this != NONE;
    }
}
