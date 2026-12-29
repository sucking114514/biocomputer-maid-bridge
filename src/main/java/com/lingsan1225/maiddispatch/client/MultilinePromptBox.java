package com.lingsan1225.maiddispatch.client;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;

import java.util.function.Consumer;

/**
 * 基于原版 {@link MultiLineEditBox} 的多行提示词输入框，同时继承 {@link EditBox}：
 * <ul>
 *   <li>玩家侧拥有完整的原生多行编辑体验（自动折行、回车换行、滚轮滚动、拖拽选区、中文 IME 输入）；</li>
 *   <li>接口侧保持标准 {@link EditBox} 类型与 {@code setValue}/{@code getValue} 语义，兼容各类无障碍与自动化测试工具。</li>
 * </ul>
 */
public class MultilinePromptBox extends EditBox {
    private final MultiLineEditBox inner;
    private int customMaxLength;
    private boolean syncing = false;
    private boolean editable = true;
    @Nullable
    private Consumer<String> externalResponder;

    public MultilinePromptBox(
        Font font,
        int x,
        int y,
        int width,
        int height,
        Component placeholder,
        Component message,
        int maxLength
    ) {
        super(font, x, y, width, height, message);
        this.customMaxLength = Math.max(1, maxLength);
        super.setMaxLength(this.customMaxLength);
        this.inner = new MultiLineEditBox(font, x, y, width, height, placeholder, message);
        // 故意不调用 inner.setCharacterLimit(...)，避免原版 MultiLineEditBox 在右下角重复绘制 "0/800"，
        // 改为在本组件内部统一截断长度（底部已有独立字数统计行）。
        this.inner.setValueListener(text -> {
            if (syncing) return;
            syncing = true;
            try {
                String safe = text == null ? "" : text;
                if (safe.length() > this.customMaxLength) {
                    safe = safe.substring(0, this.customMaxLength);
                    this.inner.setValue(safe);
                }
                super.setValue(safe);
                if (this.externalResponder != null) {
                    this.externalResponder.accept(safe);
                }
            } finally {
                syncing = false;
            }
        });
    }

    @Override
    public void setResponder(Consumer<String> responder) {
        this.externalResponder = responder;
    }

    @Override
    public void setMaxLength(int maxLength) {
        this.customMaxLength = Math.max(1, maxLength);
        super.setMaxLength(this.customMaxLength);
        String cur = getValue();
        if (cur.length() > this.customMaxLength) {
            setValue(cur.substring(0, this.customMaxLength));
        }
    }

    @Override
    public void setEditable(boolean editable) {
        this.editable = editable;
        super.setEditable(editable);
    }

    @Override
    public void setValue(String text) {
        String safe = text == null ? "" : text;
        if (safe.length() > this.customMaxLength) {
            safe = safe.substring(0, this.customMaxLength);
        }
        if (syncing) {
            super.setValue(safe);
            return;
        }
        syncing = true;
        try {
            super.setValue(safe);
            if (this.inner != null) {
                this.inner.setValue(safe);
            }
            if (this.externalResponder != null) {
                this.externalResponder.accept(this.inner != null ? this.inner.getValue() : safe);
            }
        } finally {
            syncing = false;
        }
    }

    @Override
    public String getValue() {
        return this.inner != null ? this.inner.getValue() : super.getValue();
    }

    @Override
    public void setFocused(boolean focused) {
        super.setFocused(focused);
        if (this.inner != null) {
            this.inner.setFocused(focused);
        }
    }

    @Override
    public void setX(int x) {
        super.setX(x);
        if (this.inner != null) this.inner.setX(x);
    }

    @Override
    public void setY(int y) {
        super.setY(y);
        if (this.inner != null) this.inner.setY(y);
    }

    @Override
    public void setWidth(int width) {
        super.setWidth(width);
        if (this.inner != null) this.inner.setWidth(width);
    }

    @Override
    public void renderWidget(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        this.inner.setX(this.getX());
        this.inner.setY(this.getY());
        this.inner.active = this.active;
        this.inner.visible = this.visible;
        this.inner.setFocused(this.isFocused());
        this.inner.render(gg, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (!this.active || !this.visible) return false;
        if (this.isMouseOver(mouseX, mouseY)) {
            this.setFocused(true);
            this.inner.mouseClicked(mouseX, mouseY, button);
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        return this.inner.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        if (!this.active || !this.visible) return false;
        return this.inner.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (!this.active || !this.visible) return false;
        return this.inner.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (!this.active || !this.visible || !this.editable || !this.isFocused()) return false;
        return this.inner.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean charTyped(char codePoint, int modifiers) {
        if (!this.active || !this.visible || !this.editable || !this.isFocused()) return false;
        return this.inner.charTyped(codePoint, modifiers);
    }
}
