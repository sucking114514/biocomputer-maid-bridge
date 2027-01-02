package com.lingsan1225.maiddispatch.client;

import net.minecraft.Util;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.WidgetSprites;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

/**
 * 支持未聚焦慢速往复「跑屏」的单行输入框（继承原版 {@link EditBox}）：
 * <ul>
 *   <li>聚焦编辑时 100% 委托原版 {@link EditBox} 渲染，保留原生光标、选区、左右滚屏与输入法体验；</li>
 *   <li>未聚焦时对实际值与占位提示（hint）统一做内框 Scissor 裁切，绝不溢出遮挡相邻按钮；若文本宽度超出内宽，则平滑往复跑屏展示全文；</li>
 *   <li>绝不改写底层 {@link #getValue()}，保持无障碍与自动化控件树读写值 100% 一致。</li>
 * </ul>
 */
public class ScrollingEditBox extends EditBox {
    private static final WidgetSprites TEXT_FIELD_SPRITES = new WidgetSprites(
        ResourceLocation.withDefaultNamespace("widget/text_field"),
        ResourceLocation.withDefaultNamespace("widget/text_field_highlighted")
    );
    private static final int DEFAULT_HINT_COLOR = 0xFFA8A8A8;

    private final Font scrollingFont;
    @Nullable
    private Component scrollingHint;
    private int scrollingTextColor = 0xE0E0E0;
    private int scrollingTextColorUneditable = 0x707070;
    private boolean scrollingEditable = true;
    private long scrollStartMs;

    public ScrollingEditBox(Font font, int x, int y, int width, int height, Component message) {
        super(font, x, y, width, height, message);
        this.scrollingFont = font;
        this.scrollStartMs = Util.getMillis();
    }

    public void setScrollStartMs(long scrollStartMs) {
        this.scrollStartMs = scrollStartMs;
    }

    public int getInnerTextWidth() {
        return this.isBordered() ? Math.max(0, this.getWidth() - 8) : Math.max(0, this.getWidth());
    }

    public boolean isTextOverflowing() {
        int innerW = getInnerTextWidth();
        if (innerW <= 0) return false;
        String val = this.getValue();
        if (!val.isEmpty()) {
            return this.scrollingFont.width(val) > innerW;
        }
        return this.scrollingHint != null && this.scrollingFont.width(this.scrollingHint) > innerW;
    }

    @Override
    public void setHint(Component hint) {
        this.scrollingHint = hint;
        super.setHint(hint);
    }

    @Override
    public void setTextColor(int color) {
        this.scrollingTextColor = color;
        super.setTextColor(color);
    }

    @Override
    public void setTextColorUneditable(int color) {
        this.scrollingTextColorUneditable = color;
        super.setTextColorUneditable(color);
    }

    @Override
    public void setEditable(boolean editable) {
        this.scrollingEditable = editable;
        super.setEditable(editable);
    }

    @Override
    public void setValue(String text) {
        String prev = this.getValue();
        super.setValue(text);
        if (!this.isFocused() && !this.getValue().equals(prev)) {
            this.scrollStartMs = Util.getMillis();
        }
    }

    @Override
    public void setFocused(boolean focused) {
        boolean wasFocused = this.isFocused();
        super.setFocused(focused);
        if (wasFocused && !focused) {
            this.scrollStartMs = Util.getMillis();
        }
    }

    @Override
    public void renderWidget(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        if (!this.isVisible()) return;
        if (this.isFocused()) {
            super.renderWidget(g, mouseX, mouseY, partialTick);
            return;
        }

        boolean bordered = this.isBordered();
        if (bordered) {
            g.blitSprite(
                TEXT_FIELD_SPRITES.get(this.isActive(), false),
                this.getX(),
                this.getY(),
                this.getWidth(),
                this.getHeight()
            );
        }

        int innerX = bordered ? this.getX() + 4 : this.getX();
        int innerY = bordered ? this.getY() + (this.getHeight() - 8) / 2 : this.getY();
        int innerW = getInnerTextWidth();
        if (innerW <= 0) return;

        String val = this.getValue();
        if (!val.isEmpty()) {
            int color = this.scrollingEditable ? this.scrollingTextColor : this.scrollingTextColorUneditable;
            ScrollingText.draw(g, this.scrollingFont, val, innerX, innerY, innerW, color, true, this.scrollStartMs);
        } else if (this.scrollingHint != null) {
            ScrollingText.draw(g, this.scrollingFont, this.scrollingHint, innerX, innerY, innerW, DEFAULT_HINT_COLOR, true, this.scrollStartMs);
        }
    }
}
