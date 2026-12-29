package com.lingsan1225.maiddispatch.block;

import net.minecraft.util.StringRepresentable;

/**
 * 2x1x2 多方块「女仆休息站」的 4 个子格位置。
 * BOTTOM_LEFT 为主格（承载 BlockEntity），其余三格为代理从格。
 */
public enum StationPart implements StringRepresentable {
    BOTTOM_LEFT("bottom_left", 0, 0),
    BOTTOM_RIGHT("bottom_right", 1, 0),
    TOP_LEFT("top_left", 0, 1),
    TOP_RIGHT("top_right", 1, 1);

    private final String serializedName;
    private final int rightOffset;
    private final int upOffset;

    StationPart(String serializedName, int rightOffset, int upOffset) {
        this.serializedName = serializedName;
        this.rightOffset = rightOffset;
        this.upOffset = upOffset;
    }

    @Override
    public String getSerializedName() {
        return serializedName;
    }

    public int rightOffset() {
        return rightOffset;
    }

    public int upOffset() {
        return upOffset;
    }

    public boolean isMaster() {
        return this == BOTTOM_LEFT;
    }

    public boolean isBottom() {
        return upOffset == 0;
    }
}
